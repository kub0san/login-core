# Review Phase 1 — Handshake capacity / impersonation hardening

Scope: `handshake/PremiumLoginListener.java` (and its `Attempt` inner class), plus `handshake/PendingHandshakeThrottle.java` (unchanged API). No source edits in this plan; implementation to follow.

## 1. C1 — Early per-IP / per-name reservation before the async chain

**Problem.** `handleLoginStart` (line 92) stores the attempt and kicks off storage/Mojang async work *before* any capacity reservation. Reservations happen only in `beginHandshake` (lines 193-204), after the async chain completes. Two concurrent `LOGIN_START` for the same name from two IPs both pass the async chain and race into `beginHandshake`; the second can be admitted or impersonate. Per-IP pending capacity is also unbounded during lookup.

**Change.** Move the reservations from `beginHandshake` into `handleLoginStart`, so they gate entry to the async chain.

Insertion point in `handleLoginStart` (current lines 98-111):

```java
Channel channel = channel(event.getChannel());
if (channel == null || !channel.isActive()) { return; }
User user = event.getUser();
InetSocketAddress address = user.getAddress();
String remoteIp = address.getAddress() == null ? address.getHostString() : address.getAddress().getHostAddress();
String connectionId = channel.id().asLongText() + ":" + System.nanoTime();
Attempt attempt = new Attempt(connectionId, channel.id().asLongText(), name, remoteIp,
    packet.getPlayerUUID().orElse(null), packet.getSignatureData().orElse(null),
    user.getClientVersion(), user, channel);

// C2: clean up any previous attempt on this channel before overwrite
Attempt previous = attempts.get(attempt.channelId);
if (previous != null && previous != attempt) {
    removeAttempt(previous, true);
}

// C1: reserve name + per-IP capacity BEFORE async work
if (!activeNames.add(attempt.normalizedName)) {
    disconnect(attempt, "throttled");
    return;
}
attempt.nameReserved = true;
if (!pendingByIp.reserve(attempt.remoteIp, attempt.normalizedName,
        getConfigInt("throttle.max-pending-handshakes-per-ip", 2))) {
    disconnect(attempt, "throttled");
    return;
}
attempt.ipCounted = true;

event.setCancelled(true);
attempts.put(attempt.channelId, attempt);
channel.closeFuture().addListener(ignored -> release(connectionId, true));
...
```

Notes:
- `activeNames` (line 57, `ConcurrentHashMap.newKeySet()`) and `pendingByIp` (line 58) are already concurrency-safe; `add`/`reserve` are atomic.
- `attempt.nameReserved` / `attempt.ipCounted` flags (Attempt lines 583-584) drive `removeAttempt` (lines 463-482) and `release` (lines 423-439), so early-set flags ensure cleanup on every exit path (`disconnect`, `release`, `removeAttempt`, `shutdown`).
- Remove the now-redundant reservation block from `beginHandshake` (current lines 193-204) to avoid a second `activeNames.add` that would always fail for an already-reserved name. Keep the remaining `beginHandshake` body (token generation, handshake timeout, encryption request).
- Config read uses existing key `throttle.max-pending-handshakes-per-ip` (config.yml line 23); no new config key required.

## 2. C2 — Cleanup of previous attempt before overwrite in `attempts.put`

**Problem.** `attempts.put(attempt.channelId, attempt)` (line 110) silently overwrites a prior attempt sharing the same channel id (channel reuse / reconnect). The overwritten attempt keeps its `activeNames` entry, per-IP throttle slot, verified session, and scheduled `timeout`/`expiry` futures — a leak and an impersonation window.

**Change.** Before `attempts.put`, call `removeAttempt(previous, true)` when a different attempt is already stored under that channel id (see snippet above). `removeAttempt` (lines 463-482) already:
- cancels `timeout` and `expiry` (lines 465-470),
- removes from `activeNames` when `nameReserved` (lines 471-474),
- releases the per-IP slot when `ipCounted` (lines 475-478),
- removes the verified session when `removeVerified` (lines 479-481).

`removeAttempt` also calls `attempts.remove(attempt.channelId, attempt)` (line 464), which removes the *old* entry; the subsequent `attempts.put` then installs the new one. Order matters: cleanup first, then put.

## 3. H11 — Tighten canonical-name equality

**Location.** `completeSessionVerification`, line 296:

```java
|| !attempt.name.equalsIgnoreCase(result.canonicalName())
```

**Change.** Replace case-insensitive comparison with exact equality, with a null guard:

```java
|| result.canonicalName() == null
|| !attempt.name.equals(result.canonicalName())
```

Rationale: Mojang's canonical name is authoritative; accepting a case variant lets a premium name collide with an offline account whose name differs only in case. Exact (or normalized-canonical) equality closes that. Keep `attempt.expectedUuid.equals(result.uuid())` (line 297) unchanged.

## 4. Concurrency tests to add

New/extended tests under `src/test/java/com/hizeric/logincore/handshake/`:

- `PremiumLoginListenerConcurrencyTest` (reflection-based, like `PremiumLoginListenerCleanupTest`):
  1. **Simultaneous LOGIN_START, same name, two IPs.** Build two `Attempt`s with distinct channel ids, pre-seed `activeNames` via the first reservation, then assert the second's `activeNames.add(normalizedName)` returns `false` and that calling the early-reservation path results in `removeAttempt`/throttled disconnect. Assert `activeNames` size stays 1 and `pendingByIp.count(ip2) == 0` for the rejected one.
  2. **Channel reuse / reconnect.** Seed `attempts` with an old attempt under `channelId` (nameReserved + ipCounted + verified session). Invoke the C2 cleanup, then assert: `attempts` empty for that channel, `activeNames` no longer contains the name, `pendingByIp.count(ip) == 0`, verified session removed, and `timeout`/`expiry` cancelled.
- Extend `PendingHandshakeThrottleTest` with a concurrency case: N threads calling `reserve`/`release` on the same IP must not exceed the limit or corrupt the set (use `ExecutorService` + `CountDownLatch`).

## 5. Risks, rollback, ordering, estimated diff

**Risks.**
- Moving reservation earlier means a lookup failure / `RejectedExecutionException` path must still release; `disconnect` calls `removeAttempt`, which releases based on flags — verify flags are set before any early `return` that skips cleanup. Shadow-mode path (`reinjectOriginal` → `removeAttempt(attempt, false)`) also releases.
- `removeAttempt(previous, true)` during channel reuse removes the verified session of the *old* connection; ensure no live player still depends on it (old connection is being replaced, so acceptable).
- H11 exact equality may reject legitimate logins where the player typed a different case than Mojang's canonical casing. This is intended (security) but may surface as "verify-failed" for case-variant input; monitor.

**Rollback.** Revert the three hunks (handleLoginStart reservation move, beginHandshake de-dup, line 296 comparison). No schema/config changes, so rollback is a pure code revert.

**Ordering of implementation.** C2 cleanup first (smallest, enables safe overwrite), then C1 reservation move, then H11, then tests.

**Estimated diff size.** ~60-90 lines changed in `PremiumLoginListener.java` (mostly moving an existing block + a 4-line cleanup guard), 1 line in the equality check, ~80-120 lines of new tests. No new production classes. No dependency or config changes.