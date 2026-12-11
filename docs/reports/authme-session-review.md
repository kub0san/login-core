# AuthMeReloaded session review + login-core session/Bedrock draft audit

- Reference clone: `https://github.com/AuthMe/AuthMeReloaded`, checked out at
  `56e9a66b694b33219662d5c7eb6527243413c07b` (`git cat-file -t 56e9a66b` = commit; full hash from `rev-parse HEAD`).
- Date: 2026-12-12.
- Evidence legend: **[code]** = confirmed in cited source. **UNVERIFIED** = could not confirm in the files read (needs live test or a caller outside the searched files); not inferred. Draft paths below are under the temp `login-core-additions/src/main/java/com/hizeric/logincore/` tree unless prefixed `src/main/java/...` (current login-core). AuthMe paths are relative to the clone root. AuthMe is a behavioural reference only; no AuthMe source was copied into `src/`.

Search-term outcome (brief terms, grep over the clone): `sessions`, `SESSIONS_ENABLED`, `SESSIONS_TIMEOUT`,
`hasSession`, `isLogged`, `lastIp`, `lastLogin`, `ForceSingleSession`, `PlayerCache`, `LimboService` all found.
`SESSIONS_EXPIRE_ON_IP_CHANGE`: **nothing found**. `forceSingleSession` (exact camelCase): **nothing found**
(the config key is `ForceSingleSession`, constant `FORCE_SINGLE_SESSION`). `sessionExpireOnIpChange`: found
only as a deprecated legacy key (`authme-core/src/main/java/fr/xephi/authme/settings/SettingsMigrationService.java:165`)
and in test YAML fixtures.

## 1. Summary

AuthMe's session is **not safe by default against same-IP attackers**: it is name + exact-IP + recent-timestamp
only, with no client-held secret, and enabling it is opt-in (`settings.sessions.enabled`, default false)
[code]. The login-core draft is **at least as safe in design** (hashed cookie bound to the joining name, idle +
absolute expiry, revoke-on-IP-change, gated IP-only mode), but two Phase-C wiring duties are not enforced by the
draft code itself: token rotation on restore and the PREMIUM-caller refusal, plus one real race in the
multi-step restore sequence. Phase C should not ship until those are closed in the caller/atomic consume step.

## 2. Answers A and B (AuthMe, commit above)

### A. Mechanism

**A1. Creation / stored state / secret?** [code] After every successful login (password, session-force, or
premium-force all funnel through `doPerformLogin`), AuthMe stamps `lastLogin = now` and `lastIp = <player IP>`,
persists them (`updateSession`), marks logged-in, and calls `grantSession(name)`:
`authme-core/src/main/java/fr/xephi/authme/process/login/AsynchronousLogin.java:320-354`. `grantSession` only sets
the account row's `hasSession` flag to 1 when sessions are enabled:
`authme-core/src/main/java/fr/xephi/authme/service/SessionService.java:106-110`;
`authme-core/src/main/java/fr/xephi/authme/datasource/AbstractSqlDataSource.java:138-140`. Exactly stored: the
account/name row key, `hasSession` ∈ {0,1}, `lastIp` string, `lastLogin` epoch-ms (the columns are
`authme-core/src/main/java/fr/xephi/authme/settings/properties/DatabaseSettings.java:86-103`).
**No token/secret exists**: the resume check compares only name, IP equality and elapsed time
(`SessionService.java:93-98`), matching the config comment "his IP and his nickname is saved"
(`PluginSettings.java:12-21`). There is no client-presented credential of any kind.

**A2. Where checked on join; before/after entity?** [code] The normal path is **after the Bukkit player entity
exists**: `PlayerListener.onPlayerJoin` → `management.performJoin(player)`
(`authme-core/src/main/java/fr/xephi/authme/listener/PlayerListener.java:190-205`;
`authme-core/src/main/java/fr/xephi/authme/process/Management.java:107-109`) → `AsynchronousJoin.processJoin`,
which calls `sessionService.canResumeSession(player)`; on true it sends the reconnection message, runs
session-login commands and `forceLogin`, and returns without creating a limbo player
(`authme-core/src/main/java/fr/xephi/authme/process/join/AsynchronousJoin.java:237-244`). A second,
side-effect-free variant `hasValidSession(name, ip)` exists whose Javadoc says it "can be used before a Bukkit
Player instance exists" (`SessionService.java:61-75`); **who calls it was UNVERIFIED** in the files read.
Note `canResumeSession` is only reached after the premium-bypass branch returns (A/B9 below).

**A3. Timeout measured from? Is 0 allowed?** [code] From the stored `lastLogin` timestamp:
`now - lastLogin` must be `> 0` and `< SESSIONS_TIMEOUT` minutes, else OUTDATED (`SessionService.java:93-103`).
`lastLogin` is refreshed **at login** (`AsynchronousLogin.java:327`) and again **at authenticated quit**
(`authme-core/src/main/java/fr/xephi/authme/process/quit/AsynchronousQuit.java:133-140`), so for a normal
reconnect the window effectively starts at disconnect — but it is not idle/activity based, and there is no
absolute cap. `SESSIONS_TIMEOUT` defaults to 10 (minutes), sessions default disabled
(`PluginSettings.java:20-28`). `0`/negative does not error: the predicate can never be VALID, and a startup
warning says the timeout "needs to be positive"
(`authme-core/src/main/java/fr/xephi/authme/settings/SettingsWarner.java:47-51`); effectively `0` = sessions
never resume.

**A4. IP change behaviour; configurable?** [code] On a resume attempt the session is **revoked before the
verdict is even computed** (`SessionService.java:46-49`: `setUnlogged` + `revokeSession`, then fetch/compare).
Within the time window, an IP mismatch yields `IP_CHANGED`, a `SESSION_EXPIRED` message to the player, and
`false` — the player then falls through to the normal limbo/login flow (`SessionService.java:54-58,99-101`;
`AsynchronousJoin.java:237-277`). Outside the window it is silently OUTDATED — but already revoked either way.
**Not configurable at this commit**: the only session properties are `enabled` and `timeout`
(`PluginSettings.java:20-28`); `sessionExpireOnIpChange` survives solely in the deprecated-keys list
(`SettingsMigrationService.java:165`) and the `SESSIONS_EXPIRE_ON_IP_CHANGE` term found nothing. So: silently
erased on any attempted resume, never a kick.

**A5. IP source; proxy behaviour?** [code] `PlayerUtils.getPlayerIp` returns
`player.getAddress().getAddress().getHostAddress()` (`authme-core/src/main/java/fr/xephi/authme/util/PlayerUtils.java:20-22`)
— i.e. whatever the Bukkit/proxy layer presents as the socket address; there is no forwarded-for parsing in
this method. Pre-login, a null event address is kicked outright
(`PlayerListener.java:122-127`). Whether that address is the real client IP behind a given Velocity/Bungee/
Geyser setup is **UNVERIFIED** from these files (no proxy IP-forwarding code was in the searched set) — this is
exactly guide spike V8. The side-effect-free `hasValidSession` trusts its `ipAddress` argument completely
(`SessionService.java:69-75`); its caller's source is UNVERIFIED (see A2).

**A6. Persistence; restart/crash/unregister?** [code] Persisted in the account row in the database:
`hasSession` read/write (`AbstractSqlDataSource.java:62-65,138-145`), `lastIp`/`lastLogin` written by
`updateSession` (`AbstractSqlDataSource.java:73-75`), column names configurable (`DatabaseSettings.java:86-103`).
The caching decorator does **not** cache `hasSession` — it delegates (`CacheDataSource.java:247-249`), and the
in-memory `PlayerCache` is only the currently-authenticated set (`data/auth/PlayerCache.java:13,52-54`).
Consequences: on clean quit the flag stays 1 (only cleared if sessions are disabled at quit) and timestamps
refresh (`AsynchronousQuit.java:99-109`); on `/logout` it is revoked (`process/logout/AsynchronousLogout.java:72-75`);
`purgeLogged` touches only `isLogged`, never `hasSession` (`AbstractSqlDataSource.java:148-150`) — its startup
caller was UNVERIFIED. So a restart/crash **does not clear a resumable session**: after restart the DB flag +
IP + timestamp survive and can resume within the window (crash window runs from last login, since the quit
refresh never ran). On unregister the whole account row is deleted (`process/unregister/AsynchronousUnregister.java:77,99,125`),
which removes the session state with it; no separate `revokeSession` call exists there.

### B. Security behaviour

**B7. Same-IP attacker (NAT/school/carrier)?** [code] Yes — by design anyone who joins with the victim's name
from the victim's exact IP inside the window is auto-logged-in with no password and no secret
(`SessionService.java:44-58,93-98`; `AsynchronousJoin.java:237-243`). The session code itself contains **no
mitigation**. Generic per-IP join/login caps exist but default to 0/unlimited and are not session-specific
(`RestrictionSettings.java:158-164`). This is the central AuthMe weakness the draft's cookie fixes.

**B8. `ForceSingleSession` interaction?** [code] **Correction (validation pass, 2026-12-12): this section
previously described only the kick-cancel half. `ForceSingleSession` (default true,
`RestrictionSettings.java:50-51`; startup warning if disabled) does two things:** (1) pre-emptive duplicate
refusal — `OnJoinVerifier.checkSingleSession(name)` (`OnJoinVerifier.java:231-232`) is called from both the
Paper login/configuration-phase listener and `LegacyPlayerLoginListener.java:32`, and refuses a newcomer
whose name is already online before any session check; and (2) kick-cancel — when the setting is on, the
vanilla "You logged in from another location" kick is cancelled (`PlayerListener.java:297-300`). So with the
default on, the B7/B8 attack sequence below never reaches `canResumeSession`: the duplicate attacker is
refused at login. The consume-then-fail DoS (attacker joins as the online victim from a different IP →
`canResumeSession` consumes/revokes the victim's session before checking, then fails on IP mismatch →
victim keeps playing but loses the resumable session) mainly applies with the setting **off** — and then
the victim is kicked by vanilla instead, while the attacker's session outcome is unchanged. Takeover still
requires IP equality (B7).

**B9. Invalidation on password change / unregister / admin / failed-login kick?** [code, mixed]
- Password change (self or admin): **no revocation**. `AsyncChangePassword` only calls `updatePassword`
  (`authme-core/src/main/java/fr/xephi/authme/process/changepassword/AsyncChangePassword.java:51-64,88-97`) —
  `hasSession`, `lastIp`, `lastLogin` untouched, so a pre-change session from the same IP remains resumable.
- Unregister (self or admin): account row deleted, so session state goes with it
  (`AsynchronousUnregister.java:77,99,120-125`).
- Admin generally: **UNVERIFIED** beyond those two flows; no session-revoke admin path was found in files read.
- Failed-login kick: `handleWrongPassword` kicks/tempbans but never revokes (`AsynchronousLogin.java:260-281`).
  In practice a password prompt only happens after the join-time attempt already consumed the session
  (`SessionService.java:47-48`), so there is normally nothing left to revoke — but the kick itself is not an
  invalidation point.

**B10. Floodgate/Bedrock special handling; real IP?** **UNVERIFIED.** In the session/join files read
(`SessionService`, `AsynchronousJoin`, `AsynchronousLogin`, `AsynchronousQuit`, `PlayerUtils`) there is no
Floodgate/Bedrock branch; Bedrock players would go through the same name+IP check with
`Player.getAddress()` (`PlayerUtils.java:20-22`). Whether that address is the Bedrock client's real IP behind
Geyser/Floodgate cannot be confirmed from code alone (guide V8) and needs a live Geyser lane.

**B11. Session logging; secrets in logs?** [code] Session-relevant lines log only names (and, at FINE level,
the IP): missing-auth warning with player name (`SessionService.java:88`), auto-login info with name
(`AsynchronousJoin.java:228-229`), "`<name>` logged in `<ip>`" at fine level (`AsynchronousLogin.java:349`),
wrong-password name only (`AsynchronousLogin.java:261`). No token exists to leak. Whether Bukkit's own
command logging records `/login <password>` arguments is server-layer behaviour, **UNVERIFIED** in AuthMe
code read (no masking seen in these files; cf. guide A5).

## 3. Comparison (C12) and adopt/adapt/reject (C13)

| Property | AuthMe (cite) | login-core draft (cite) | Gap or risk |
|---|---|---|---|
| Client-held secret required | No — name + exact IP + timestamp only (`SessionService.java:93-98`; `PluginSettings.java:12-21`) | Yes (cookie modes): 32-byte random token, only SHA-256 hash stored (`session/SessionStore.java:33-36,56-71`; current `session/AccountCookie.java:39-71`) | AuthMe: same-IP name-join = takeover (B7). Draft: stolen cookie is a bearer credential until rotation/revoke/expiry — rotation is caller duty (audit #2). |
| Name bound to the session | Trivially: session is a flag on the named account row (`AbstractSqlDataSource.java:62-65,138-145`) | Explicit: lookup requires token hash **and** joining name (`session/SessionStore.java:80-95`) | Draft's explicit binding prevents cross-account cookie use; AuthMe has nothing to cross-bind because there is no secret. |
| IP binding and match modes | EXACT string equality only (`SessionService.java:97`); source `PlayerUtils.java:20-22`; no subnet mode setting exists (`PluginSettings.java:20-28`) | EXACT / SUBNET (`/24`, `/64`) keys (`session/IpNormalizer.java:15-47`; `session/SessionSettings.java:17,56`); mode mismatch = NONE (`session/SessionPolicy.java:39-41`) | AuthMe exact-only breaks on mobile/NAT rotation. Draft SUBNET relaxes binding — keep EXACT default (guide C7). |
| Idle timeout and absolute cap | Single minutes-timeout from `lastLogin`, refreshed at login **and** quit; no absolute cap (`SessionService.java:93-103`; `AsynchronousLogin.java:327`; `AsynchronousQuit.java:138-140`) | Dual: idle from `last_seen_at` (`session/SessionPolicy.java:52-54`) **and** absolute `expires_at` (`:49-51`), timeout clamped 30s…max-lifetime (`session/SessionSettings.java:48-55`) | AuthMe windows self-extend forever across quit/reconnect cycles. Draft cap is a real improvement; keep. |
| Revoke on IP change / password change | IP change: revoked on attempt (`SessionService.java:47-48,99-100`), not configurable (A4). Password change: **no revoke** (`AsyncChangePassword.java:55`) | IP: policy `IP_CHANGED` verdict (`session/SessionPolicy.java:46-48`), configurable (`session/SessionSettings.java:58`). Password change: guide mandates `revokeAll` (guide C5); store primitive exists (`session/SessionStore.java:137-149`), caller wiring is Phase C work | AuthMe leaves a live session after password change — draft design is ahead, but only once C5 wiring lands. |
| Token rotation on restore | N/A (no token); flag is consumed at attempt then re-granted on login (`SessionService.java:47-48`; `AsynchronousLogin.java:354`) — effectively one-shot per join | Guide C3 mandates rotate-on-restore: create new + revoke old (guide C3). Draft primitives `create`/`revoke` exist, but `touch()` (`session/SessionStore.java:117-127`) permits a non-rotating sliding restore | One-shot-consumption *idea* is worth adapting atomically (audit #2/#8); draft must not ship a touch-only restore. |
| Max sessions per account | Exactly 1 (single flag on the account row) (`AbstractSqlDataSource.java:138-145`) | Configurable, default 3, LRU eviction in one transaction (`session/SessionSettings.java:57-59`; `session/SessionStore.java:52-55`) | AuthMe simplicity vs draft multi-device. Configurable cap is fine; consider default 1 documented. |
| Premium names excluded | Premium bypass takes precedence and skips session entirely **when premium verification succeeds** (`AsynchronousJoin.java:202-213`); if premium is disabled/unverified the session check still runs (`AsynchronousJoin.java:237,432-435`) | No premium concept in `SessionPolicy.decide` (`session/SessionPolicy.java:30-31`); guide C4 mandates caller refusal for PREMIUM names (guide C4) | Both depend on caller/precedence; draft guide intent (categorical refusal) is stronger than AuthMe, but unenforced in draft code (audit #5). |
| Single-session protection | **Correction (validation pass, 2026-12-12):** `ForceSingleSession` default true does both — pre-emptive duplicate-name refusal at login/configuration phases (`OnJoinVerifier.checkSingleSession`, `RestrictionSettings.java:50-51`) **and** duplicate-location kick-cancel (`PlayerListener.java:297-300`) | Duplicate-name refusal at pre-login was added by the validation pass (always on; premium-rename migration still evicts its squatter first); the Phase-A/B squatter-eviction work remains for that migration case | AuthMe's eviction-plus-kick-cancel still lets the kicked entity linger; login-core's pre-login refusal (newcomer refused, holder untouched, except the deliberate premium-rename eviction) is the safer shape. |

### C13. Adopt / adapt / reject

AuthMe behaviours the draft lacks:
- **Adapt — consume-on-attempt:** AuthMe revokes before verdict (`SessionService.java:47-48`); draft should make restore an atomic consume/rotate (single `UPDATE … WHERE revoked_at IS NULL` rowcount check) so probing and concurrent double-restore cannot both win. See audit #8.
- **Adopt — tell the player:** AuthMe sends `SESSION_EXPIRED` on IP change (`SessionService.java:55`); draft's `IP_CHANGED` verdict should likewise prompt a normal login with a message, not silent NONE (except the deliberate non-revoke config).
- **Adapt — quit-time window start:** AuthMe refreshes on quit (`AsynchronousQuit.java:138`); draft should define `last_seen_at` updates explicitly (authenticated quit and/or restore) so idle semantics match server-owner expectations.
- **Reject — kick-cancel as single-session protection:** cancelling the duplicate-location kick (`PlayerListener.java:297-300`) preserves attackers in limbo alongside victims; keep the main-thread squatter-eviction approach instead. **Correction (validation pass, 2026-12-12):** AuthMe also has the pre-emptive half — `OnJoinVerifier.checkSingleSession` refuses the duplicate newcomer at login (login + configuration phases, and the legacy login listener) when `ForceSingleSession` is on (default true). login-core now adopts that pre-emptive refusal (always on, no config key); the kick-cancel half remains rejected. See the B8 correction.
- **Reject — precedence-only premium handling:** AuthMe falls through to session when premium verification fails/disabled (`AsynchronousJoin.java:237`); draft guide C4 categorical refusal is correct — implement it in the caller.

Draft behaviours AuthMe lacks (keep/adopt in Phase C):
- **Adopt — hashed client cookie bound to name:** fixes B7 outright; AuthMe has no equivalent.
- **Adopt — idle + absolute expiry:** closes AuthMe's self-extending window.
- **Adopt — `revokeAll` on password change/claim/unregister:** AuthMe demonstrably misses password-change (B9).
- **Adopt — gated IP-only mode:** `session.allow-ip-only` downgrade (`session/SessionSettings.java:40-44`) is the right guardrail for a name+IP-only mode.
- **Reject — `touch()`-only restore:** sliding without rotation re-creates AuthMe-style reusable sessions behind nicer plumbing; rotation must be mandatory in cookie modes.

## 4. Draft audit (brief §Second task) — FAIL/UNVERIFIED first

Drafts audited: `session/{SessionPolicy,SessionStore,SessionSettings,IpNormalizer}.java`,
`bedrock/{BedrockSupport,FloodgateBedrockSupport}.java`, `storage/Db.java` (temp additions tree).
Items 9, 10 (current-src seam) and 12 were audited against **current `src/`** as instructed (Phase B is implemented).

**#8 Races — FAIL.** All SQL serialises on the one SQLite thread *per call* (`storage/Db.java:8-10`), and
`create()`'s evict+insert is one transaction (`session/SessionStore.java:37-72`). But restore is a multi-call
sequence — `findByCookie` (`:80-96`) → pure `decide` (`session/SessionPolicy.java:30-56`) → `touch`/`revoke`/
`create` as separate `db.run` calls — with no atomic consume. Two concurrent joins presenting one cookie can
both pass `decide` RESTORE and both be granted (with rotation, both creates succeed; the `revoked_at IS NULL`
guard in `revokeRow`, `:168`, only makes the second revoke a no-op). Also `touch` (`:117-127`) has no
`revoked_at IS NULL`/expiry guard, so it happily updates revoked/expired rows (harmless to the verdict, which
checks revoked first at `session/SessionPolicy.java:32`, but sloppy).
*Smallest fix:* add `consume(id, now)` = one `UPDATE … SET revoked_at=?, revoke_reason='rotated' WHERE id=? AND
revoked_at IS NULL AND expires_at>?`; grant RESTORE only when rowcount==1, in the same transaction as the
replacement `create`. Add the revoked/expiry guard to `touch` (or delete `touch` if rotation is mandatory).

**#2 Reuse after restore/revoke — UNVERIFIED (revoke half PASS, restore half not enforced in drafts).**
Revoked reuse is properly dead: policy returns NONE for revoked candidates (`session/SessionPolicy.java:32-34`),
rows keep `revoked_at` (`session/SessionStore.java:181-188`), `revokeRow` is idempotent-guarded (`:165-175`).
But nothing in the drafts rotates or consumes on restore; guide C3 mandates rotation by the caller, and the
provided `touch()` (`session/SessionStore.java:117-127`) implements exactly the non-rotating sliding restore
that would leave the same cookie reusable until idle/absolute expiry.
*Smallest fix:* implement guide-C3 rotation via the atomic consume above; delete or repurpose `touch` so the
only restore path rotates.

**#5 PREMIUM restore — UNVERIFIED.** The drafts contain no account-classification input at all:
`decide(settings, candidate, cookiePresented, presentedIpKey, now)` (`session/SessionPolicy.java:30-31`).
Guide C4 covers it ("Do not issue or restore sessions for PREMIUM-classified names", guide C4), so the design
intent exists, but enforcement is entirely caller-side and unwritten.
*Smallest fix:* Phase-C caller must refuse `create`/`decide`-RESTORE when the account classification is
PREMIUM (fail closed on unknown classification), before any cookie/IP lookup grants.

**#1 Cookie for another name — PASS.** `findByCookie` hashes the token, rejects null hash / null-or-blank
name, and the SQL requires both `token_hash = ? AND account_name_lower = ?`
(`session/SessionStore.java:80-95`). Caveat (fail-closed, usability only): the store does not normalise case;
the caller must pass the lower-cased joining name.

**#3 Null/unresolved IP — PASS.** `IpNormalizer` returns null for null/unresolved addresses
(`session/IpNormalizer.java:15-29`); policy fails closed to NONE when IP is checked and the presented key is
null (`session/SessionPolicy.java:42-45`), and a null stored `ip_key` can never equal a non-null presented key
(`:46-48`). `COOKIE_ONLY` mode intentionally skips IP (`session/SessionSettings.java:30-32`). Note `create`
accepts a null `ipKey` (`session/SessionStore.java:33-36,63`) — guide C4 makes the null-IP creation guard a
caller duty; even if violated, IP-checked restores still fail closed per above.

**#4 EXACT↔SUBNET config change — PASS.** Policy returns NONE when the candidate's stored match mode differs
from current settings in IP-checking modes (`session/SessionPolicy.java:38-41`), and IP-only lookup filters
`ip_match = ?` in SQL (`session/SessionStore.java:99-115`). In `COOKIE_ONLY` the mode is irrelevant by design.

**#6 SQL injection / unbounded input — PASS (with hardening note).** Every query is a `PreparedStatement`
with bound parameters; the only concatenation is the constant `SELECT_COLUMNS`
(`session/SessionStore.java:39-69,85-95,101-114,139-162,177-179`). No user string reaches SQL text. Note:
token length is unbounded before hashing (`findByCookie`, `:81` — bounded in practice by client cookie
transport) and `nameLower`/`ipKey` have no length/blank validation in `create`/`findByNameAndIp` (`:33,99-100`;
blank-name check exists only in `findByCookie`, `:82`); `read()` will throw on a corrupt `ip_match` value
(`:184`), failing the future closed provided the caller does not swallow it into a grant.
*Hardening (not a FAIL):* cap token/name lengths at the caller seam; map unknown `ip_match` to "no restore".

**#7 Token in log/exception/toString — PASS.** Drafts never log tokens: stored/returned candidate records
carry id/name/IP/timestamps only (`session/SessionStore.java:20,181-189`); the raw token exists only as
`create`'s return value (`:35-36,71`); no `toString` overrides; the one warning in the bedrock draft logs
player name + exception (`bedrock/FloodgateBedrockSupport.java:83` draft). Caveat: `BedrockSupport.Submission`
is a record holding the password (`bedrock/BedrockSupport.java:19` draft; same in current src `:19`) — its
auto-`toString` would print the password if anyone ever logs a submission; no such logging exists in code read.

**#9 LOGIN_START forgery (B3) — PASS in current src; live Floodgate timing UNVERIFIED.**
`PremiumLoginListener.bedrockLoginAccepted` requires **all three**: settings enabled (and non-null
uuid/name/remote), trusted remote address, and `matchesLogin`
(`src/main/java/com/hizeric/logincore/handshake/PremiumLoginListener.java:143-149,215-225`), checked before
name validation (`:150-155`). Forgery matrix: Bedrock UUID + premium name "Notch" → `matchesLogin` false
(name must equal Floodgate's corrected username) → normal Mojang/premium path, no bypass
(`src/main/java/com/hizeric/logincore/bedrock/FloodgateBedrockSupport.java:104-115`); correct pair from an
untrusted address → `isTrustedAddress` false (`bedrock/BedrockSettings.java:102-104`, unparseable trusted
entries dropped fail-closed `:85-91`); Java client with Floodgate prefix → bypass fails, then the dotted name
fails `VALID_NAME` and is disconnected (`PremiumLoginListener.java:53,150-155`). Remote-IP extraction fails
closed to null on null/error (`PremiumLoginListener.java:227-239`). UNVERIFIED residue: whether
`FloodgateApi.getPlayer(uuid)` is populated at LOGIN_START and `getCorrectUsername()` semantics (guide
V2/V9; current impl itself flags runtime UNVERIFIED, `FloodgateBedrockSupport.java:18-19`) — needs a Geyser lane.

**#10 `isBedrock`/`matchesLogin` throw-or-true — PASS.** Draft: null-guards and `RuntimeException → false`
(`bedrock/FloodgateBedrockSupport.java:33-57` draft). Current src is stronger: reflective calls wrapped,
`Boolean.TRUE.equals(...)` (no unboxing NPE / no truthy coercion), `ReflectiveOperationException |
RuntimeException → false`, null-API → false (`src/main/java/com/hizeric/logincore/bedrock/FloodgateBedrockSupport.java:78-126`);
`DISABLED` returns false everywhere (`bedrock/BedrockSupport.java:47-73` current). Residual note: `Error`
(e.g. `LinkageError`) is not caught in either version, but at the call sites read (`PremiumLoginListener.java:215-225`,
`session/PreAuthRestrictionListener.java:215`) a throw denies the bypass/prompt rather than granting — fail-closed
in effect; class-resolution failures are pre-empted by the `api == null` guard (`FloodgateBedrockSupport.java:58-69,79,118`).

**#11 Floodgate/Cumulus classloading without Floodgate — PASS.** `BedrockSupport.load` returns `DISABLED`
before any `Class.forName` when the `floodgate` plugin is absent, and catches `ReflectiveOperationException |
LinkageError` → `DISABLED` (`bedrock/BedrockSupport.java:66-78` draft; identical current src `:76-88`).
Caveat: correctness hinges on the exact plugin name `"floodgate"` (draft VERIFY comment `:67`; current src
asserts it verified, `:77`) — a wrong name fails closed (feature off), never loads classes. Current src goes
further: the impl has **no Floodgate/Cumulus imports at all** (fully reflective, `FloodgateBedrockSupport.java:3-8`
current), so even class-loading the impl cannot pull Floodgate types. The draft impl's direct imports
(`bedrock/FloodgateBedrockSupport.java:5,7` draft) are safe only because of the load() gate.

**#12 Form close/timeout leaves player unprompted — PASS in current src; Cumulus callback reliability UNVERIFIED.**
Current `PreAuthRestrictionListener`: form-close → reshow via scheduler (20 ticks) up to `reshowLimit`, then
text prompt (`session/PreAuthRestrictionListener.java:325-361`); send-failure/exception → text prompt
(`:298-308`); the pre-auth timeout sweeps and kicks restricted players (`:444-464`), so a player is never left
restricted-and-unprompted. The draft sets `closedOrInvalidResultHandler(onClosed)` (`bedrock/FloodgateBedrockSupport.java:72` draft);
current src wires the same via reflection (`FloodgateBedrockSupport.java:144-145` current). UNVERIFIED: that
Cumulus reliably fires the closed/invalid handler on client close, timeout and kick (guide V4) — live-lane item.

Counts: **PASS 9** (#1,#3,#4,#6,#7,#9,#10,#11,#12 — #9/#12 judged on current src, with live-lane residues noted),
**FAIL 1** (#8), **UNVERIFIED 2** (#2 restore-rotation half, #5). Total 12.

## 5. Open questions needing a live Paper + Geyser test

1. V2/V9: is `FloodgateApi.getPlayer(uuid)` populated (and `isFloodgatePlayer` true) when PacketEvents sees
   LOGIN_START, and what remote address does the Geyser connection present? (B3/item #9; decides whether the
   bypass ever fires legitimately and whether `trusted-addresses` must list the Geyser host.)
2. V8: behind Geyser/Floodgate, what does `Player#getAddress()` return — Bedrock client IP or Geyser host?
   (Decides whether Phase C may issue IP-bound sessions to Bedrock players at all; guide C4 currently forbids.)
3. V3: does Floodgate's `username-prefix` (default `.`) survive PacketEvents `LOGIN_START` name reading, and
   does `getCorrectUsername()` return exactly that prefixed string? (Item #9 equality check.)
4. V4: Cumulus form semantics — does `closedOrInvalidResultHandler` fire on close/timeout/kick, do the two
   inputs keep distinct identities (both are built with placeholder `"password"`), and what does
   `response.asInput(...)` return positionally? (Item #12; draft used indexed `asInput(0/1)`, current src
   sequential no-arg reads — both VERIFY-flagged.)
5. Mojang lane: session restore must never trigger for PREMIUM-classified names even when the Mojang lookup is
   slow/failing — needs an online-mode (or PacketEvents-verified) lane unavailable locally; confirm the Phase-C
   caller refuses before `decide` (audit #5).
6. Race lane: two simultaneous joins presenting one cookie (duplicate-session) — confirm atomic consume allows
   exactly one RESTORE once implemented (audit #8), and duplicate-name join behaviour with squatter eviction.
7. Proxy lane (if sessions ever allowed behind Velocity/Bungee): confirm the IP key source is the forwarded
   real IP, not the proxy (guide K-1; AuthMe A5 shows the naive `Player#getAddress()` dependency).

## Corrections (validation pass, 2026-12-12)

Behaviour facts re-checked against the validation reference tree; no upstream code copied. B8, the
C12 single-session row and the C13 kick-cancel bullet are corrected in place above. The remaining
UNVERIFIED items from A2/A5/A6/B10 resolve as follows:

- **A2/A5 — `hasValidSession` caller resolved:** the side-effect-free peek is called by
  `PaperDialogFlowListener.shouldSkipDialogs` (paper-common `PaperDialogFlowListener.java:506-526`, peek at
  `:521`) to decide whether to skip pre-join dialogs. It is dialog-gated and side-effect-free (it does not
  consume the session); the consuming join path remains `canResumeSession` (A2). The peek's IP argument is
  the configuration connection's client address (`:519-520`), i.e. the same socket-address source as A5.
- **A6 — `purgeLogged` startup call resolved:** on enable, when no players are online (fresh start),
  `database.purgeLogged()` runs (`AuthMe.java:241-244`) and clears only `isLogged` — never `hasSession` —
  so the A6 conclusion stands unchanged: a restart/crash does not clear a resumable session.
- **B9 addendum — quit-during-login revoke:** a player who quits mid-login has the just-granted session
  revoked (`AsynchronousLogin.java:356-362`: offline check after `grantSession`, then
  `setUnlogged` + `revokeSession`). This was missing from §B9's invalidation list.
- **B10 — no Floodgate support upstream:** zero Floodgate/Bedrock references exist anywhere in the
  reference tree (all modules searched), so there is no upstream Bedrock session behaviour to compare
  against; the V8 question (what address Geyser presents) remains a live-lane question for login-core only.
