# Issue #24 — ban recheck after profile switch: code-read analysis

- Date: 2026-12-12
- HEAD: fix/chunk3-medium @ ce9c028 (plus the #10 commit in the same series)
- Type: code-read only. No code change in this document. **#24 must not be closed from local evidence.**
- Verdict: **BLOCKED on live Paper 1.21.11 verification** (see §5–§6).

## 1. Premise recap (issue #24, re-verified at HEAD)

Issue #24 claims the ban recheck that runs after this plugin switches the
pre-login profile UUID applies only to verified-premium logins. If Paper
1.21.11 evaluates its ban list against the pre-switch (name-derived) UUID,
a player whose *stable* (stored) UUID is banned can reconnect under a
claimed cracked name, have the profile switched to the banned stable UUID
at LOWEST priority, join, and then authenticate as the banned identity via
`/login`.

Re-verification at HEAD (all in
`src/main/java/com/hizeric/logincore/auth/LoginListener.java`):

- **Profile switch, LOWEST** — `onAsyncPreLoginProfile` (:235) →
  `resolveLoginProfile` (:252–312):
  - verified-premium pending session + `use-premium-uuid` → Mojang UUID
    profile (:260–264);
  - verified-premium rename, `use-premium-uuid: false` → stable offline
    UUID of the linked old name (:274–285);
  - offline / cracked path → persistent stable offline identity UUID
    (:287–311), gated on `stable-offline-uuid` (default `true`,
    `LoginListener.java:164`, `config.yml:13`);
  - Bedrock keeps Floodgate's profile (:255–257); failures disallow
    fail-closed (:241–249, :300–310).
- **Ban recheck, HIGHEST** — `onAsyncPreLogin` (:319–445). The
  `KICK_BANNED` disallow (`isBanned.test(name, address) ||
  isUuidBanned(event.getUniqueId())`, :347–352) sits **inside the
  pending-present (verified) branch only**, after the
  `getLoginResult() != ALLOWED` check (:342–346).
- **Pending-empty branch** (:322–340): duplicate-name refusal, then
  `tryIpSessionRestore(event)`, then a plain `return` (:338–339) with no
  ban evaluation and no disallow. The login proceeds unauthenticated
  (restricted) and `/login` is answered by
  `AuthService.login` / `LoginListener.onPasswordLogin` (:749–778), neither
  of which performs any ban check (pending-empty `onPasswordLogin`
  returns `true` at :754–758 after a verified password).
- **IP-session restore** (`tryIpSessionRestore`, :454–504): *does* evaluate
  the same ban predicate (:459–461) but only as a grant gate — a banned
  result makes it return `false` (no auto-authentication), after which the
  caller falls through to the plain pending-empty `return`. It never
  disallows the join. So the retriage shorthand "IP-restore path lacks a
  ban check" is imprecise at HEAD: it lacks a ban *disallow*; the grant
  suppression is present.
- Ban predicate: name/IP via `bukkitBanCheck` (:194–201); UUID bans are
  Bukkit NAME-ban-list entries keyed by UUID string (`isUuidBanned`,
  :203–210).
- Tests (`src/test/java/com/hizeric/logincore/auth/CommitBeforeGrantTest.java`):
  the ban tests — `bannedPreLoginDoesNotRegister` (:616),
  `defaultBanCheckRejectsIpBannedPlayerBeforeRegistration` (:641),
  `defaultBanCheckRejectsUuidBannedPlayerBeforeRegistration` (:667) — all
  seed a verified pending session and construct the event with the banned
  UUID directly (`event("Notch", uuid)`, :679). None drive the
  pending-empty path, and none simulate a LOWEST-priority profile switch
  followed by a HIGHEST ban read, so they pin the verified branch only.

So the code-side half of the premise is confirmed at HEAD: exactly one
pre-login completion path (verified-premium) ban-disallows on the final
UUID; the cracked pending-empty path does not ban-check at all, and the
IP-restore path suppresses only its own grant.

## 2. What the repo does and does not establish about Paper 1.21.11 timing

Established by repo code/docs (and relied on by existing code):

- `AsyncPlayerPreLoginEvent.getUniqueId()` returns the UUID of the
  event's *mutable* player profile, so replacing the profile at LOWEST is
  visible to later handlers — this is the stated rationale for the LOWEST
  switch (`LoginListener.java:227–233`, written for the LuckPerms
  pre-load interaction). The HIGHEST verified-path ban check (:347)
  depends on this same visibility.
- `AsyncPlayerPreLoginEvent` fires before Paper's `PlayerLoginEvent`
  ban/whitelist/server-full checks (`PLAN.md:615`, describing the
  predecessor listener; the current code still assumes this ordering —
  e.g. orphan-account cleanup on a non-`ALLOWED` `PlayerLoginEvent`,
  `LoginListener.java:711–723`).

**Not established anywhere in the repo** — the unresolvable empirical
question, stated precisely:

> On Paper 1.21.11, at which stage is the NAME/UUID ban list evaluated
> for a connection, and against which UUID — the profile UUID captured
> when `AsyncPlayerPreLoginEvent` dispatch begins, or the final mutated
> profile UUID visible at `PlayerLoginEvent`? Equivalently: if a
> LOWEST-priority handler replaces the profile with a banned UUID and no
> HIGHEST handler disallows, does Paper itself kick the connection before
> join, or does the player load restricted and reach `/login`?

Why this cannot be settled locally:

- The repo's Paper dependency is the API jar only (compile-time); no
  1.21.11 server implementation is present to inspect or run.
- The local dev lane is Leaf 26.3, which the project explicitly records
  as **not** Paper 1.21.11 E2E (`AGENTS.md`); a Leaf result would not
  answer the 1.21.11 question.
- MockBukkit unit tests supply the event UUID directly; there is no
  Paper dispatch, so they cannot observe ban-evaluation timing.

Both outcomes are consistent with everything in the repo: if Paper
ban-checks the final profile at `PlayerLoginEvent`, the pending-empty
path is safe by construction; if Paper snapshots the UUID (or evaluates
bans) before LOWEST handlers run, the bypass in §1 is real.

## 3. Exact live verification procedure (when Paper 1.21.11 exists)

Prerequisites: a real Paper 1.21.11 server (record exact build), this
plugin built from HEAD deployed, `stable-offline-uuid: true` (default),
offline-mode server (`online-mode=false`) so a cracked client can claim
the name. PacketEvents is not needed for the cracked-path steps.

1. **Seed the identity.** Join cracked as `ClaimedName`, complete
   `/register`, log in. Record the stable UUID: `offline_player_identities.stable_uuid`
   for `claimedname` in `logincore.db` (must equal the UUID the
   LOWEST handler installs via `resolveOfflineIdentity`).
2. **Ban the stable UUID only.** Stop the server and add an entry to
   `banned-players.json` with `uuid` = the stable UUID from step 1 and
   `name` = `ClaimedName` (prefer this over `/ban <name>`, which would
   ban by the name-derived identity and defeat the experiment). Restart.
3. **Test case (the premise).** Join cracked as `ClaimedName` from a
   non-banned IP.
   - *Premise refuted:* kicked during login (banned message) before
     spawning — Paper evaluated the final UUID itself.
   - *Premise confirmed:* spawns restricted/unauthenticated. Then run
     `/login` with the correct password and record whether full
     authentication is granted. (Granted = eviction bypass confirmed.)
4. **Control A — unbanned control.** A second registered cracked name
   (not banned) joins and logs in normally, proving the flow in step 3
   is otherwise intact.
5. **Control B — name-ban control.** Ban `ClaimedName` *by name string*
   with a deliberately different UUID in `banned-players.json`. Joining
   as `ClaimedName` should be kicked (name/IP predicate and/or Paper
   name ban), distinguishing name-list evaluation from UUID-list
   evaluation.
6. **Control C — verified-premium control** (needs PacketEvents +
   a premium account whose Mojang UUID is banned): verified join should
   be kicked at pre-login by the :347 recheck, proving the existing
   verified branch works live as the unit tests assert.
7. **Control D — IP-restore control** (only if Phase-C IP sessions are
   enabled): create a session for `ClaimedName`, ban the stable UUID as
   in step 2, rejoin from the same IP/name. Expected from code: no
   auto-authentication (`tryIpSessionRestore` gate, :459–461); record
   whether the join is nevertheless kicked or merely restricted, and
   whether `/login` then grants.

Record for each case: join outcome and stage of any kick, chat/log
evidence, server + plugin versions. Only step 3 decides the premise;
controls exist to attribute the result to the UUID timing rather than to
name bans, session grants, or a broken login flow.

## 4. Conditional fix sketch (only if §3 step 3 confirms the premise)

Not implemented. Smallest change, in `LoginListener.onAsyncPreLogin`:

- Hoist the ban evaluation (:347) so it runs on **every** pre-login
  completion path at HIGHEST — concretely, in the pending-empty branch
  before `tryIpSessionRestore`/return (:322–340), disallow with
  `KICK_BANNED` + `authState.logout(event.getUniqueId())`, mirroring
  :347–352. With the hoist, `tryIpSessionRestore`'s own gate (:459–461)
  becomes redundant (harmless to keep as defense-in-depth) — its
  return-`false`-only semantics must not be the sole barrier.
- Keep the existing verified-branch behaviour byte-identical (result
  : pending session consumed, logout, `KICK_BANNED`).
- Accompanying tests (MockBukkit, following
  `CommitBeforeGrantTest` patterns): pending-empty event whose final
  UUID is banned → `KICK_BANNED`, no grant; IP-restore case banned →
  disallowed, not silent fallthrough to restricted join.
- Decision point contingent on §3: if the live result is "join allowed
  but restricted, `/login` grants", the pre-login disallow alone closes
  the bypass. A ban check inside `onPasswordLogin`/`AuthService.login`
  would be defense-in-depth only, and should be added only with its own
  failing test — not bundled silently into the §3-triggered fix.

## 5. Conclusion

**BLOCKED on live Paper 1.21.11 verification.** The code-read confirms
the structural premise at HEAD (ban disallow only on the verified path;
pending-empty unchecked; IP-restore grant-gated but not disallowed), but
whether that structure is exploitable depends entirely on Paper
1.21.11's ban-evaluation timing/UUID choice, which no repo artifact,
API jar, unit test, or the Leaf 26.3 dev lane can answer. #24 must not
be closed — and the §4 fix must not be landed blind — until the §3
procedure is run on a real Paper 1.21.11 server.
