# Plan: Phase 4 — Session/Restore Token Hardening

Scope: harden the account-restore cookie/token path, VerifiedSessions consume atomicity, and AuthState lifecycle. **No source changes in this plan doc; implementation follows.**

## 1. AccountCookie token redesign (H5)

Current: `AccountCookie` is a thin UTF-8 codec over a raw token string; the token is the evicted-account row token and is trusted on read. Redesign:

- **Entropy**: mint tokens with `SecureRandom` (≥32 bytes, base64url). Never reuse UUID-style/low-entropy identifiers. Store only a SHA-256 hash server-side.
- **Server-side record**: new table `restore_tokens(token_hash, name_lower, remote_ip, created_at, expires_at, consumed_at, replaced_by)`. `evicted_accounts.token` becomes a foreign-ish key into this table (or is migrated). Cookie carries the raw token only.
- **Binding**: record binds token to original account name + remote IP (and optionally server secret HMAC). On restore, joining player's normalized name + IP must match; mismatch fails closed (no restore, login still proceeds as password).
- **TTL**: configurable, default 7 days (restore is cross-session). Expired records are purged; expired cookie yields no restore.
- **Verification**: `findEvicted(token)` first hashes and looks up `restore_tokens`; requires `consumed_at IS NULL`, `expires_at > now`, name/IP match. `restoreEvicted` sets `consumed_at` in the same transaction as the account insert + evicted delete (one-shot).
- **One-shot consume**: a token cannot restore twice; replay returns `NOT_FOUND`.

`AccountCookie` keeps encode/decode (tests), but add `generate()` and `hash()` helpers; `store`/`read` unchanged signature.

## 2. Remove blocking `.join()` in `restoreAndPrompt`

`PreAuthRestrictionListener.restoreAndPrompt` currently calls `.join()` inside the async callback (worker thread), risking blocking and deadlock if executors overlap. Rewrite as a chained pipeline:

```
accountCookie.read(player)
  .thenComposeAsync(token -> (blank) ? completedFuture(Optional.empty())
        : storage.findEvicted(token), workers)
  .thenComposeAsync(found -> found.isPresent()
        ? storage.restoreEvicted(found.get().token(), name) : completedFuture(NOT_FOUND), workers)
  .thenComposeAsync(result -> storage.isRegistered(name), workers)
  .thenAcceptAsync(registered -> showPrompt(...), workers)
  .exceptionally(ex -> { log; return null; });
```

Each stage re-checks `player.isOnline()`, `joinedAt.containsKey(name)`, `!authState.isAuthenticated(name)`; all storage calls stay async; no `.join()` on the join/main thread. `showPrompt` already marshals to main via `onMain`.

## 3. VerifiedSessions atomic put/consume (H4)

Current two-map design (`byConnection`, `connectionByNameAndIp`) races on put/consume/remove. Fix:

- Add a single `ReentrantLock lock` (or synchronize on a private monitor) guarding every read/write of both maps.
- `put`: under lock, check live alias, insert both maps; return false on collision.
- `find`/`hasLiveAlias`: under lock (or volatile snapshot) with expiry purge.
- `consume`: under lock, look up, `remove` both maps atomically, return the session (remove-and-return). Second concurrent consume returns empty.
- `remove`/`purgeExpired`: under lock.

Keep public API and tests' reflective access to `byConnection` working (field name unchanged). Optionally collapse to a single map keyed by session key with connectionId inside `Entry`; the lock approach is the smaller change and satisfies "single map or lock."

Tests: concurrent double-consume asserts exactly one caller gets the session; expired entries not consumable.

## 4. AuthState logout on quit/timeout/kick

- `PreAuthRestrictionListener` already logs out on quit and timeout. Add `PlayerKickEvent` handler performing the same cleanup (`joinedAt`, `premiumNames`, `moveWarned`, `authState.logout`, cancel timeout task if empty).
- Extract a private `cleanup(String name)` used by quit/kick/timeout to avoid drift.
- Ensure kick during pending pre-auth clears authenticated state; add test.

## 5. Tests

- `VerifiedSessionsConcurrencyTest`: 2 threads consume same session; assert one `Optional` present, other empty; maps empty afterward.
- `PreAuthRestrictionListenerRestoreTest` (or extend existing): stolen/invalid token → `findEvicted` empty → no restore, prompt still shown; valid token restores once; replay returns `NOT_FOUND`.
- `AuthStateTest`: add kick/logout case (already covered partially) — optional.
- Keep existing tests green; reflective `expire()` helper still valid.

## 6. Migration/compat considerations

- Existing cookies contain legacy tokens (evicted row tokens, often UUID/low entropy). During transition:
  - `findEvicted` treats a token with no `restore_tokens` record as legacy: accept if row exists, but issue a new high-entropy token on next successful auth and mark legacy consumed after first restore.
  - Legacy tokens have no IP binding and no expiry for one release cycle; log a warning when used.
  - After the grace window (one release), reject legacy tokens without a server record.
- Schema migration: add `restore_tokens` table and `consumed_at` to `evicted_accounts` (or new table) idempotently via `CREATE TABLE IF NOT EXISTS` + `ALTER TABLE ... ADD COLUMN` guarded by column existence check.
- Backup before migration; log counts.
- Cookie format unchanged (raw string), so clients keep working; only server-side validation tightens.

## Files touched (planned)

- `session/AccountCookie.java` — add generate/hash helpers.
- `session/PreAuthRestrictionListener.java` — chain restore; add kick handler; cleanup helper.
- `session/VerifiedSessions.java` — lock-guarded atomic operations.
- `storage/Storage.java` — token record verification, consumed tracking, migration.
- Tests under `src/test/java/...`.

## Risks

- IP binding may block legitimate restore after IP change; consider "soft bind" (warn + require password) if product wants. Default: fail closed.
- Concurrency lock must not be held across async storage calls (only around in-memory maps), to avoid stalling VerifiedSessions during DB work.
- Legacy grace window delays full hardening; document cutoff.