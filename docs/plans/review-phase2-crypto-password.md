# Phase 2 Plan: Crypto & Password Hardening

Scope: `com.hizeric.logincore.authme.BCrypt` and `com.hizeric.logincore.authme.AuthMePasswords` only. No source changes in this plan; it specifies edits and tests for a follow-up implementation pass.

## 1. Cap accepted bcrypt rounds (≤15) in AuthMePasswords (H1)

**Constant:** `AuthMePasswords.MAX_ACCEPTED_ROUNDS = 15` (private static final int).

**Where/how:**
- Add a package-private helper `static int roundsOf(String hash)` that parses the two round digits from a BCrypt hash: `Integer.parseInt(hash.substring(4, 6))` (prefix `$2x$` is 4 chars for all three variants). Return `-1` on any parse failure.
- Gate in `isSupported`: reject if `roundsOf(hash) < 4 || > MAX_ACCEPTED_ROUNDS`.
- Gate in `verify`: the `isSupported` check already covers it; keep an explicit early `return false` when rounds exceed the cap so a crafted over-limit hash never reaches `BCrypt.checkpw` (DoS guard, since `crypt_raw` will otherwise run 2^rounds iterations).

**Behavior on over-limit hash:** fail closed — `isSupported` returns `false`, `verify` returns `false`, no exception, no hashing work performed. Existing accounts whose stored hash uses 16–30 rounds cannot authenticate until remediated (see §6).

## 2. Fix char64 boundary (>=) + structure check in isSupported (H2)

**BCrypt.char64** (`src/.../authme/BCrypt.java`, currently `private static`): change
```
if ((int)x < 0 || (int)x > index_64.length)
```
to
```
if ((int)x < 0 || (int)x >= index_64.length)
```
and widen visibility to package-private (`static byte char64(char x)`) so `AuthMePasswords` can reuse it without duplicating the table.

**Structure check in `AuthMePasswords.isSupported`:** validate the full shape, not just the prefix:
- `hash != null`
- `hash.length() == 60`
- prefix is `$2a$` / `$2b$` / `$2y$`
- chars at indices 4–5 are digits and parse to rounds in `[4, MAX_ACCEPTED_ROUNDS]`
- char at index 6 is `$`
- every char in `hash.substring(7)` returns `>= 0` from `BCrypt.char64`

This makes malformed/truncated/crafted hashes report unsupported instead of reaching the parser.

## 3. Make BCrypt.checkpw catch RuntimeException internally (H3)

**Signature unchanged:** `public static boolean checkpw(String plaintext, String hashed)`.

**Contract change:** `checkpw` must never throw for a malformed/malicious `hashed` value. Wrap the entire body in `try { ... } catch (RuntimeException ex) { return false; }`, retaining the existing `UnsupportedEncodingException` handling (either folded into a broader `catch (Exception ex)` or kept as-is with RuntimeException added). `AuthMePasswords.verify` keeps its own fail-closed catch as defense in depth; optionally simplify to rely on `checkpw`, but no behavior change either way.

## 4. 72-byte truncation documentation (H14-related) — note only

BCrypt silently truncates passwords to 72 bytes. `PasswordPolicy` already rejects passwords whose UTF-8 byte length exceeds 72 on registration/change, so new passwords cannot rely on bytes beyond 72. Legacy stored hashes created from longer passwords still verify (truncated) and cannot be distinguished; two passwords sharing a 72-byte prefix collide.

**Documentation actions (no code unless minimal):**
- Add a one-line note to `BCrypt` class javadoc and to `PasswordPolicy` explaining the truncation and the 72-byte policy.
- Migration note: on a successful login of an account whose hash uses ≤15 rounds, optionally rehash with the current default (12) using the full (already ≤72-byte) password; accounts with over-limit rounds cannot be verified and require reset. No automatic migration code in this phase.

## 5. Tests to add

In `src/test/java/com/hizeric/logincore/AuthMeCompatTest.java` (or a new `BCryptHardeningTest` in the same package):

- **Crafted/valid hash:** existing upstream vectors still verify; wrong password returns `false`.
- **Tampered hash:** flip a char in a valid hash → `verify` returns `false`, no exception.
- **High rounds:** construct `$2a$30$` + 53 base64 chars; assert `isSupported` is `false` and `verify` is `false` and completes quickly (no 2^30 work).
- **Rounds below minimum:** `$2a$03$...` → unsupported.
- **Malformed hashes:** `null`, wrong length, bad version char, missing `$`, non-base64 chars, empty → `isSupported`/`verify` `false`.
- **BCrypt.checkpw direct:** malformed `hashed` returns `false` instead of throwing (e.g. `"$2a$10$!!!"`).
- **char64 boundary:** package-private unit test that `BCrypt.char64((char)128)` returns `-1` (and `127` is in-range/not OOB).

## 6. Risks / compatibility

- **Over-limit stored hashes (rounds 16–30):** after the cap these accounts fail closed and cannot log in. There is no way to verify them cheaply; remediation is admin password reset or user recovery. Document this in release notes; consider a one-time migration script only if an offline tool can enumerate affected rows (it cannot recover passwords).
- **Below-minimum rounds (<4):** rejected; such hashes were never produced by this codebase but may exist in legacy data — same remediation.
- **Stricter `isSupported`:** previously-"supported" malformed hashes become unsupported. Login behavior was already fail-closed via `verify`'s catch, so no regression in outcomes, but callers that branch on `isSupported` (none known beyond `verify`) are unaffected.
- **checkpw no-throw:** callers that relied on exceptions to detect malformed hashes must switch to the boolean result; audit callers (Storage uses `AuthMePasswords.verify`, so unaffected).
- **72-byte truncation:** accounts created with passwords longer than 72 bytes under older AuthMe still verify truncated; `PasswordPolicy` prevents new long passwords. Document collision risk for migrated accounts.
- **Timing:** rejecting high-round hashes before hashing avoids the DoS; ensure the rounds parse happens before any `BCrypt` call (§1).