# Phase 6 Plan — Restriction coverage & rate limiting

Status: planning only; no source changes.

## Scope

Harden the pre-auth restriction surface and per-IP/global throttles so unauthenticated players cannot bypass the login gate, and Mojang/account lookups cannot be flooded. Six work items.

## 1. Missing restriction handlers (or broader guard)

**Current state** — `PreAuthRestrictionListener` cancels a broad set of events but the issue list calls out gaps:
- Teleport (`PlayerTeleportEvent`)
- Bucket empty/fill (`PlayerBucketEmptyEvent`, `PlayerBucketFillEvent`)
- Bed enter (`PlayerBedEnterEvent`)
- Fish (`PlayerFishEvent`)
- Pickup item already handled via `PlayerPickupItemEvent` + `PlayerAttemptPickupItemEvent`, but verify both
- Hanging break (`HangingBreakByEntityEvent`)

**Approach** — add explicit handlers for the listed events, each delegating to `cancelIfRestricted(player, event)`. Alternatively, add a single `EventPriority.LOWEST` generic guard via a common base? Paper has no single "all events" hook; the explicit-handler pattern is the house style (see existing `on*` methods). Prefer explicit handlers for testability and to match `allPreAuthHandlersAreRegistered` reflection test.

**Files**
- `src/main/java/com/hizeric/logincore/session/PreAuthRestrictionListener.java` — add imports + `@EventHandler` methods.
- `src/test/java/com/hizeric/logincore/session/PreAuthRestrictionListenerTest.java` — extend `required` set in `allPreAuthHandlersAreRegistered`; add per-event cancel tests.

**Acceptance**
- Reflection test asserts each new handler registered at `LOWEST` with `ignoreCancelled=true`.
- Restricted player cannot teleport, empty/fill bucket, enter bed, fish, or break hanging entity; authenticated player unaffected.

## 2. ALLOWED_COMMANDS audit — admin subcommands permission-gated independently

**Current state** — `ALLOWED_COMMANDS = {login, register, changepassword, logincore}`. `/logincore` is allowed pre-auth, but `AdminCommand.onCommand` checks `logincore.admin` itself. Risk: a restricted (non-op) player can invoke `/logincore status` and is denied inside the command — OK, but the denial path still runs on the main thread and leaks the existence of the command. Also `/logincore` with no args falls through to `usage`.

**Audit tasks**
- Confirm every `/logincore` subcommand (`status`, and any future `migrate`) re-checks `logincore.admin` before touching storage/workers. Currently `onCommand` gates the whole command at line 45 — good; verify no subcommand path bypasses it (none today).
- Confirm `isCommandAllowed` does not accidentally allow `/logincorefoo` (already tested: `/loginanything` false). Add test for `/logincoreX`.
- Confirm pre-auth `/logincore` invoked by restricted player returns the permission-denied message and does not schedule storage work. Add test at the listener level (mock command preprocess) OR note that AdminCommand's own guard is the boundary; listener allows the command through, AdminCommand denies. Document as accepted: permission gate lives in AdminCommand, restriction listener only controls command *allowance*.

**Acceptance**
- No change to listener allowlist semantics; document the split responsibility.
- Add regression test: restricted player sending `/logincore status` is not cancelled by listener (command allowed through) but AdminCommand returns permission message.

## 3. Per-IP / global rate limits for login, register, password-change; old-password probing throttle

**Current state**
- `LoginCommand` has per-name failure counter (5 in 60s) but no per-IP or global budget; a single IP can rotate usernames.
- `RegisterCommand` has no throttle.
- `ChangepasswordCommand` has no throttle on wrong old password (probing).
- `RateBudget` exists (global + per-IP) but is only used by `MojangClient`, not by auth commands.

**Approach**
- Inject a `RateBudget` (or a small `AuthRateLimiter`) into each command constructor. Reuse `RateBudget` rather than adding a dependency.
- Login: gate on `tryConsumeForIp(remoteIp)` before scheduling worker; on global exhaustion return "throttled" message. Keep existing per-name counter for kicks.
- Register: same IP/global gate; additionally cap registrations per IP (reuse per-IP window).
- Changepassword: throttle wrong-old-password attempts per name AND per IP; after N failures, kick or lockout (mirror login's 5/60s). Reuse `Failures` record pattern.

**Files**
- `LoginCommand`, `RegisterCommand`, `ChangepasswordCommand` — add `RateBudget` field + constructor param; wire in `LoginCore`.
- `RateBudget` — see item 4 for LRU fix first.
- `LoginCore.java` — construct budgets.

**Acceptance**
- Unit tests for each command's throttle (IP rotation blocked, global exhaustion blocked).
- Old-password probing: 5 wrong attempts → kick.

## 4. RateBudget LRU/eviction under IP flood (or document hard-deny)

**Current state** — `tryConsumeForIp` returns `false` (hard-deny) when tracked IPs reach 10,000 and pruning empties nothing. Under an IP flood this denies *all* new IPs, including legitimate ones — a self-DoS.

**Options**
- (A) LRU eviction: track last-access time; when full, evict the least-recently-used entry instead of hard-deny. Requires changing `Map<String, Deque<Long>>` to an access-ordered structure (LinkedHashMap with accessOrder=true, or a separate LRU). This is the recommended fix.
- (B) Document hard-deny as intentional (fail-closed) and size `MAX_TRACKED_IPS` appropriately. Simpler but retains DoS.

**Recommendation** — implement (A): switch `perIpTimestamps` to `LinkedHashMap<String, Deque<Long>>(..., true)` (accessOrder) and, when full after pruning, remove the eldest entry (`iterator().next()`) instead of returning false. Keep `MAX_TRACKED_IPS` as the cap. Add a test for eviction under flood.

**Files**
- `src/main/java/com/hizeric/logincore/mojang/RateBudget.java`
- tests in `MojangClientTest`/new `RateBudgetTest`.

**Acceptance**
- Under 10,001 distinct IPs, the first IP's bucket is evicted and a request from it is treated as fresh (allowed), not hard-denied.
- Existing tests still pass.

## 5. Integration tests for restriction bypass

**Current state** — unit tests cover handler registration and `cancelIfRestricted`, but no end-to-end bypass suite (e.g., restricted player sending a disallowed command, moving, interacting).

**Approach**
- Add a test class `PreAuthRestrictionBypassTest` that constructs a restricted player (no auth, no premium classification) and asserts each event type is cancelled and each allowed command is not.
- Cover the new handlers from item 1.
- Use MockBukkit where event construction requires a server (bucket/bed/fish/hanging events need Bukkit). Otherwise proxy-based like existing tests.

**Files**
- `src/test/java/com/hizeric/logincore/session/PreAuthRestrictionBypassTest.java`

**Acceptance**
- All restriction event types cancelled for restricted player; none cancelled for authenticated player.

## 6. LoginDecisionEngine ownership verification note (H-ish)

**Current state** — `AuthMeLoginListener.onAsyncPreLogin` already calls `commitIdentity(session)` before any grant on auto-login paths, and `onPasswordLogin` commits before releasing on REQUIRE_PASSWORD_ONCE. Tests in `CommitBeforeGrantTest` verify commit-before-grant.

**Verification task**
- Audit every grant site (`authState.authenticate`, `grant.accept`, `onVerifiedLogin.accept`) and confirm each is reached only after `commitIdentity` returned `COMMITTED`/`MIGRATED` (auto-login) or after `onPasswordLogin` returned true (password-once). No code change expected; document the invariant.
- Specifically check `decidePostVerify` with `REGISTER_AND_AUTO_LOGIN` (squatted rename): confirm `commitIdentity` runs before registration (already: line 216 before registration at 226). Note in plan.
- Add a test asserting `REGISTER_AND_AUTO_LOGIN` path commits before `register.test` is invoked (already exists: `registrationAndGrantFollowSuccessfulCommit`). Mark as covered; no new code.

**Acceptance**
- Plan documents the invariant and points to existing tests; no source modification.

## Out of scope

- No changes to `Storage`, `AuthMeLoginListener` grant logic, or `LoginDecisionEngine`.
- No new dependencies.

## Verification

- `./gradlew test` must pass after implementation.
- New tests added per item; reflection test updated for new handlers.