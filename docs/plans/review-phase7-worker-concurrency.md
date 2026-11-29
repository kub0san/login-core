# Plan: Phase 7 — Worker pool & concurrency polish

Status: planning only (no source changes). Target repo: `C:\Projects\login-core`.

## Scope

Polish the executor, shutdown, cache-leader, and throttle concurrency primitives so that
shutdown is safe, worker threads are identifiable, rejected work is handled deliberately,
and storage futures cannot leak or run after channel close. No behavior change to
authentication outcomes.

## 1. Worker thread unique names (AtomicInteger thread factory)

**Location:** `LoginCore.onEnable()` — `ThreadPoolExecutor` construction (lines 72-77).

Current factory names every thread `"login-core-Worker"`, so stack traces and thread dumps
cannot distinguish them. Replace with an `AtomicInteger`-backed `ThreadFactory`:

- Name pattern `login-core-worker-<n>` (1-based, monotonic, never reused).
- Daemon + default priority, uncaught exception handler logging via plugin logger.
- Keep pool params (2 core / 4 max / 30s keepalive / 256 bounded queue) unless §2 changes.

**Files:** `LoginCore.java`. **Tests:** name matches `login-core-worker-\d+`; distinct across
threads; factory survives rejection.

## 2. AbortPolicy reconsideration + RejectedExecution handling

**Location:** same executor (`AbortPolicy`) and call sites that `workers.execute/submit`:
`PremiumLoginListener.handleLoginStart`, `AuthMeLoginListener` (storage calls), commands,
`PreAuthRestrictionListener`.

Options evaluated:

- Keep `AbortPolicy` but ensure every submission site catches `RejectedExecutionException`
  and fails closed (disconnect/throttled or user-facing error). Already done in
  `handleLoginStart`; commands use `workers.execute(...)` without guard → add guard or
  switch to `CallerRunsPolicy`.
- Prefer `CallerRunsPolicy` for the bounded queue: backpressure propagates to the
  submitting thread (Netty event loop / command thread) instead of dropping work; avoids
  silent failures. Trade-off: can stall Netty; mitigate by keeping queue + core sizing
  and only submitting lightweight storage work.

Decision (plan): switch to `CallerRunsPolicy`, keep bounded queue 256, and add a
`RejectedExecutionException` fallback at the two unguarded command paths
(`LoginCommand.onCommand`, `RegisterCommand`, `ChangepasswordCommand`, `AdminCommand`)
that reports "server busy" instead of throwing. Document the policy in a code comment.

**Tests:** queue saturation test (mock executor) asserts policy behavior; command tests assert
graceful message.

## 3. Cancel storage futures on channel close; active-channel checks at whenComplete

**Location:** `PremiumLoginListener.handleLoginStart` storage chain (lines 116-135) and
`verifyEncryptionResponse` (lines 277-284).

Current `storage.isRegistered/classification/account` futures are not cancelled when the
channel closes; `runOnChannel` checks `isActive()` but the worker keeps running and
`whenComplete` may still call `disconnect`. Add:

- Track the root `CompletableFuture` per attempt (new field `storageFuture` on `Attempt`).
- On `release()` / channel `closeFuture`, call `storageFuture.cancel(true)` (best-effort;
  storage executor is separate, so cancellation is cooperative).
- In every `whenComplete`/`thenApplyAsync`, first check `attempt.channel.isActive() &&
  attempts.get(channelId) == attempt`; if not, release and return (no disconnect).
- `runOnChannel` already does an active check; keep it as the final gate.

**Tests:** `PremiumLoginListenerCleanupTest` extended: cancelled future does not invoke
`disconnect`; stale attempt's `whenComplete` is a no-op.

## 4. LookupCache leader timeout/cancellation; always complete exceptionally

**Location:** `MojangClient.lookupName` (lines 73-116) and `LookupCache` in-flight map.

Current followers call `existingFlight.join()` / `other.join()` with no timeout; if the
leader never completes (thread death, interruption), followers block forever. Fix:

- Leader wraps work in try/catch/finally and always calls `inFlight.complete(...)` or
  `inFlight.completeExceptionally(...)`. On `InterruptedException`, restore interrupt and
  complete exceptionally.
- Add a configurable leader timeout (default 10s) via `orTimeout` on the in-flight future;
  on timeout, complete exceptionally with `TimeoutException` and evict from `inFlight`.
- Followers should use `join()` but the future is guaranteed to complete (exceptionally on
  failure), so no indefinite block. Optionally expose `get(timeout)` for callers that want
  to bound; keep `lookupName` sync semantics (propagates via `CompletionException`).
- `removeInFlight` in `finally` must run after completion (already does).

**Files:** `MojangClient.java`, `LookupCache.java`. **Tests:** leader timeout completes
exceptionally; follower receives `CompletionException`; in-flight evicted after completion.

## 5. PendingHandshakeThrottle re-reservation semantics documentation/fix

**Location:** `PendingHandshakeThrottle` (lines 17-42) and `PremiumLoginListener`
`beginHandshake`/`removeAttempt` pairing.

Current `reserve` returns `true` if the name is already present (idempotent re-reservation)
without adjusting counts; `release` removes the name unconditionally. With two concurrent
attempts for the same name/IP, the first release evicts the name while the second is still
pending (premature release → under-counting / over-admission).

Fix: reference-count per `(ip, name)`:

- `reserve`: if name present, increment count and return `true` (no limit re-check, since
  distinct-name count unchanged). If new name and distinct count >= limit, return `false`.
  Otherwise add with count 1.
- `release`: decrement; remove entry when count reaches 0; drop empty IP map.
- Preserve public API signatures.

Also document in class Javadoc: reserve/release must be paired per attempt; re-reservation
is idempotent and reference-counted; limit applies to distinct names, not connections.

**Tests:** `PendingHandshakeThrottleTest` extended: two reserves same name → two releases
required before re-admission; count reflects distinct names not connections.

## 6. shutdown() inline cleanup off-thread safety

**Location:** `PremiumLoginListener.shutdown()` (lines 492-512).

Current code iterates `attempts.values()` and, on `RejectedExecutionException`, runs
`cleanup.run()` inline on the caller (disable) thread, touching `verifiedSessions`,
`removeAttempt`, and `channel.close()` from a non-event-loop thread.

Fix:

- Snapshot `new ArrayList<>(attempts.values())` before iteration.
- Do not mutate inline: schedule cleanup on the channel event loop when possible; if the
  event loop is shutting down (`RejectedExecutionException`), close the channel and rely on
  its `closeFuture` listener (`release(connectionId, true)`) for cleanup rather than
  running `removeAttempt` inline.
- Guard `removeAttempt`/`verifiedSessions` mutations with the existing locks/maps; they
  are already `ConcurrentHashMap`/synchronized throttle, but `verifiedSessions.remove`
  must be safe off-thread (verify; if not, move to closeFuture listener).
- Log and continue on any exception per attempt; never abort the whole shutdown.

**Tests:** shutdown with a rejecting event loop closes channels and releases via closeFuture;
no inline `removeAttempt` invocation off-thread (assert via mock).

## 7. onMain inline-when-disabled concern

**Location:** `onMain` in `LoginCommand`, `ChangepasswordCommand`, `RegisterCommand`,
`AdminCommand`, `PreAuthRestrictionListener`, and `AuthMeLoginListener.mainThreadExecutor`.

Current `if (!plugin.isEnabled()) action.run();` runs Bukkit-touching work inline on a worker
thread during disable, which can touch stopped Bukkit scheduler/API.

Fix (consistent across all sites):

- If plugin disabled, do **not** run inline. Instead log at fine level and drop the
  callback (or, for storage callbacks, skip UI). For command paths, the player-facing
  message is already lost during shutdown; dropping is acceptable.
- If plugin enabled, schedule via `Bukkit.getScheduler().runTask` as today.
- Optionally centralize in a shared `MainThread` helper (static utility) to avoid drift;
  but minimal change: edit each `onMain`/`mainThreadExecutor` identically.

**Tests:** with plugin disabled, `onMain` does not invoke the action; with enabled, schedules.

## 8. Tests

New/updated test files (JUnit 5):

- `WorkerThreadNamingTest` — thread names unique and match pattern.
- `RejectedExecutionPolicyTest` — CallerRunsPolicy backpressure + graceful command message.
- `PremiumLoginListenerStorageFutureTest` — cancellation on close; stale whenComplete no-op.
- `LookupCacheLeaderTimeoutTest` — leader timeout completes exceptionally; follower receives it.
- `PendingHandshakeThrottleTest` — extend for reference counting.
- `PremiumLoginListenerShutdownTest` — off-thread safety (extend cleanup test).
- `OnMainDisabledTest` — disabled path does not run inline.

Existing tests must remain green: `PremiumLoginListenerCleanupTest`, `PendingHandshakeThrottleTest`,
`MojangClientTest`.

## Acceptance

- `./gradlew test` green.
- No source behavior regression in handshake/storage tests.
- Thread dump shows unique worker names.
- Shutdown completes without `IllegalStateException`/Netty `RejectedExecutionException` leaking.

## Risks / non-goals

- Switching to `CallerRunsPolicy` may slow Netty under load; queue size stays 256.
- Storage future cancellation is cooperative (storage uses its own executor); `cancel(true)`
  only interrupts if the storage thread honors interruption.
- No change to authentication decisions or schema.