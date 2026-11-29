# Plan: Phase 5 — Input/Encoding & Injection Hardening

Scope: harden user-controlled input across Mojang lookups, commands, and dialog templates so that
special characters cannot corrupt URLs/paths, MiniMessage text cannot inject formatting, and
remote-IP nulls cannot break rate buckets. Source-only planning; no edits in this pass.

## 1. Proper Mojang path percent-encoding (H6)

**Files:** `mojang/MojangClient.java` (`encodePath`, `requestLookup`, `hasJoined`).

Problem: `encodePath` only escapes `%`, space, `/`, `?`. Minecraft names are validated elsewhere
(`^[A-Za-z0-9_]{3,16}$`), but `lookupName` normalizes arbitrary input and a malformed/legacy
caller can pass names with other reserved characters (`#`, `&`, `=`, `+`, non-ASCII). The current
encoder leaves these in the URL path, risking path injection / mis-parsed requests.

Plan:
- Introduce a shared encoder util, e.g. `mojang/MojangEncoder` (static `encodePath(String)` and
  `encodeQuery(String)`), so `MojangClient` and any future caller use one implementation.
- Replace `encodePath` body with `java.net.URLEncoder.encode(value, UTF_8)` followed by
  `+` -> `%20` (path semantics, not form semantics), matching the query encoder's charset.
  Keep `%` first-escape ordering by delegating to URLEncoder (which already escapes `%`).
- Keep `encodeQuery` delegating to the same util (no behavior change for hasJoined).
- Make `encodePath`/`encodeQuery` package-visible or public static on `MojangClient` (or the util)
  so tests can call them directly; preserve the private method names as thin delegates for callers.
- Guard: `encodePath(null)` -> `""` (or throw NPE consistently with `Objects.requireNonNull`); document.

Tests:
- `MojangClientTest`: lookup URL for name containing `a/b?c d%e` resolves to a single request
  path with all reserved chars escaped; server receives the encoded path and returns 404/200.
- Unit test of the util: round-trip reserved set `/% ?#&=+` plus non-ASCII (`NotchÜ`) and empty.

## 2. Null/blank remoteIp handling (H7)

**Files:** `mojang/MojangClient.java` (`lookupName`), `command/RegisterCommand.java` (`remoteIp`),
`handshake/PremiumLoginListener.java` (remoteIp derivation).

Problem: `lookupName` skips the per-IP rate budget when `remoteIp == null`, so a null IP bypasses
throttling. `RegisterCommand.remoteIp` can return null (player address null). `VerifiedSessions.key`
concatenates `remoteIp` and would NPE on null in some paths.

Plan:
- Define a sentinel bucket constant `RateBudget.GLOBAL_IP_BUCKET` (or `"__unknown__"`) used when
  `remoteIp` is null/blank. In `lookupName`, normalize: `String bucket = (remoteIp == null || remoteIp.isBlank())
  ? UNKNOWN_IP_BUCKET : remoteIp;` then always call `rateBudget.tryConsumeForIp(bucket)`.
- Apply the same normalization in `PremiumLoginListener` remoteIp derivation (null -> sentinel) and
  in `RegisterCommand.remoteIp` (return sentinel instead of null) so callers never see null.
- `VerifiedSessions.key`: assert/normalize remoteIp to sentinel; never concatenate null.
- Document that the sentinel shares one bucket across all unknown-IP callers (conservative).

Tests:
- `MojangClientTest`: `lookupName("name", null)` and `lookupName("name", "  ")` consume the
  unknown bucket and are rate-limited after the configured per-IP limit.
- `RegisterCommandTest`: registration with a player whose `getAddress()` is null still runs the
  lookup and does not NPE; uses sentinel bucket.
- `VerifiedSessionTest`: session key with null remoteIp does not throw; sentinel used.

## 3. Login hook rollback on exception (H10)

**Files:** `command/LoginCommand.java` (`login`).

Problem: `onPasswordLogin.test(player)` runs off-main; if it throws (not just returns false), the
exception propagates out of `login()` into the worker, the catch block sends "Login failed" but the
DB flag (`setLoggedIn`) was already set and is never rolled back — account left logged-in in DB
while in-memory unauthenticated.

Plan:
- Wrap `onPasswordLogin.test(player)` in try/catch inside `login`. On any Throwable:
  - schedule `storage.setLoggedOut(name)` on workers (same rollback as the false-return path),
  - log a warning with name + exception,
  - show a generic failure message on main,
  - do not call `authState.authenticate`.
- Reuse the existing rollback runnable; extract a small `rollbackLoginFlag(name)` helper to avoid
  duplication. Keep error handling that prevents data loss.
- Do not swallow InterruptedException specially beyond logging; restore interrupt if needed.

Tests:
- `LoginCommandTest`: hook that throws leaves DB `isLogged=0`, state unauthenticated, and shows a
  failure message (no success). Add a case mirroring `rejectedPasswordHookSkipsGrantAndSuccessMessage`
  but with a throwing hook.

## 4. MiniMessage escape of exception text (command files)

**Files:** `LoginCommand.java`, `RegisterCommand.java`, `ChangepasswordCommand.java`, `AdminCommand.java`.

Problem: `ex.getMessage()` / `cause.getMessage()` is interpolated directly into MiniMessage-tagged
strings (`"<red>Login failed: " + ex.getMessage()`). A message containing `<...>` or `[...]` can
inject formatting or, worse, deserialize tags. Same for `AdminCommand.reportError` echoing
`cause.getMessage()` to the sender.

Plan:
- Add a small helper `escapeMiniMessage(String)` (or reuse Kyori `MiniMessage.escape`? none; use
  `net.kyori.adventure.text.serializer.legacy...`? no). Simplest: replace `<` with `\<` and `>`
  with `\>`? MiniMessage escape uses backslash for special chars. Use `text.replace("\\", "\\\\")
  .replace("<", "\\<").replace(">", "\\>")` before interpolation. Or better, stop building tagged
  strings and use `Component.text(...)` with color via `NamedTextColor` for error lines. But to
  keep diff small and consistent with codebase, escape.
- Apply to all four command files' catch blocks and `reportError`.
- AdminCommand also echoes raw `name` in `showPlayerStatus` success line (`sender.sendMessage(ChatColor.GOLD + name + ...)`). Validate/sanitize name before echo (length + charset) and escape for MiniMessage if migrated; for now keep ChatColor but strip control chars. Actually AdminCommand uses ChatColor (not MiniMessage); injection risk is lower but raw args still echoed. Handle under §5.

Tests:
- `LoginCommandTest`/`RegisterCommandTest`/`ChangepasswordCommandTest`: message containing
  `<red>INJECTED</red>` is shown literally (no color injection) — assert transcript contains the
  escaped text or that no extra tags apply. Given test recorder captures serialized? Check
  `PasswordCommandTestSupport` to see how messages are captured. If recorder captures raw MiniMessage
  deserialized Component text, assert contains literal `<red>`.
- `AdminCommandTest`: `reportError` with an exception whose message contains tags does not inject.

## 5. Admin input validation

**Files:** `command/AdminCommand.java` (`onCommand`, `showPlayerStatus`, `reportError`).

Plan:
- Validate the name argument: length 1..16 (Minecraft max) and charset `^[A-Za-z0-9_]+$` (same as
  `VALID_NAME` in PremiumLoginListener; possibly extract a shared `NameValidator` util). Reject
  invalid names with a usage/error message without touching storage or Mojang.
- Do not echo raw args in error messages; echo only the validated name (or a generic "invalid name").
- Guard the Mojang lookup: `mojang` may be null (tests construct `new AdminCommand(null,null,null,null,null)`).
  In `showPlayerStatus`, if `mojang == null`, skip the uuidLink future (treat as empty) instead of NPE.
  Also null-check `storage`.
- `reportError`: escape exception message (§4) and avoid logging full stack to sender.

Tests:
- `AdminCommandTest`: invalid name (too long, bad charset, empty) returns usage and performs no
  storage calls; null mojang does not throw during status (skip uuid link); valid name path unchanged.

## 6. Premium check casing consistency

**Files:** `command/ChangepasswordCommand.java` (`changePassword`).

Problem: uses `"PREMIUM".equals(...)` (case-sensitive) while `RegisterCommand` uses
`"PREMIUM".equalsIgnoreCase(...)`. A stored classification `"premium"` (lowercase) would bypass the
premium guard in changepassword.

Plan:
- Change to `"PREMIUM".equalsIgnoreCase(...)` for consistency with RegisterCommand and LoginCommand?
  LoginCommand uses `"PREMIUM".equals(...)` too (line 66). For consistency across all three, make
  all three use `equalsIgnoreCase`. Actually LoginCommand should match too. Update both LoginCommand
  and ChangepasswordCommand to `equalsIgnoreCase` (RegisterCommand already is). Keep `storage.classification`
  canonicalization in mind; but defensive.

Tests:
- `ChangepasswordCommandTest`: classification stored as `"premium"` (lowercase) rejects password
  change. Add (or parametrize) a case.
- `LoginCommandTest`: lowercase `"premium"` classification rejects password login. (optional, mirrors.)

## 7. AccountDialogs command template input sanitization

**Files:** `session/AccountDialogs.java` (`buildRegisterDialog`, `buildLoginDialog`, command templates).

Problem: dialog command templates `register $(password) $(confirm)` and `login $(password)` pass raw
dialog input into commands. MiniMessage/command parsing could be confused by input containing
spaces or special chars; also password with spaces is a single arg? `$(password)` substitution by
Paper likely quotes? Need verify. Hardening: ensure passwords cannot contain characters that break
the command (newlines, control chars) and that the template does not allow injection of additional
command args.

Plan:
- Keep `DialogInput.text(...).maxLength(100)` but add a pattern/validator if Paper's API supports
  `DialogInput.text(...).pattern(...)` or input validation; otherwise rely on command-side
  `PasswordPolicy`/argument parsing. Since `/register` expects exactly 2 args, a password containing
  a space would split into more args and be rejected by `args.length != 2` — safe (fail closed).
- Ensure newline/CR stripped: `DialogInput` may not allow; if not, command-side guard: reject args
  containing control characters (`\r`, `\n`, `\0`) in `onCommand` before processing. Add a shared
  `InputSanitizer.hasControlChars` check in Login/Register/Changepassword onCommand (early reject).
- Document the fail-closed behavior: any input that does not parse as the expected arg count is
  rejected.

Tests:
- `AccountDialogsTest`: dialog builds without throwing (existing); add assertion that templates are
  exactly `"register $(password) $(confirm)"` and `"login $(password)"` (no extra). Plus a unit test
  for control-char rejection in commands.

## 8. Cross-cutting tests & verification

- Run `./gradlew test` after implementation; target the new/updated tests.
- Add a small self-check test for the encoder util and name validator.
- Manual: build dialog on Paper runtime (already optional).

## Implementation order (suggested)

1. Encoder util + MojangClient (§1, §2) — foundation.
2. Name validator + AdminCommand (§5).
3. Command catch-block escaping + hook rollback (§4, §3).
4. Casing consistency (§6).
5. Control-char guards + dialog (§7).
6. Tests for each (§8).

## Non-goals / skipped

- No new dependencies.
- No changes to PacketEvents or handshake crypto.
- No rework of MiniMessage usage to Component-based coloring (kept escaping approach for minimal diff).
- No changes to storage schema.

## Risks

- URLEncoder path semantics: `%20` vs `+`; must replace `+` with `%20` to avoid Mojang treating
  `+` literally in path. Test carefully.
- Sentinel IP bucket concentrates throttling; acceptable conservative default.
- Escaping must not double-escape already-safe text; tests should verify plain messages unchanged.
