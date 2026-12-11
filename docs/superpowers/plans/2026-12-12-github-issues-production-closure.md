# GitHub Issues Production Closure Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development
> (recommended, one fresh subagent per task with review between tasks) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Close all 32 open GitHub issues (#3 and #10-#40) for a production-ready 1.0.0 on the
premium-enforced fresh-install profile, by verifying local Phase A-E work at HEAD `d4a441b` first
and fixing only the confirmed residue.

**Architecture:** This is a gated, verify-first program in five chunks (spec Sec. 5): Chunk 0
produces an evidence map of every issue against HEAD, and only the residue it confirms is fixed, in
criticality order, in atomic chunks. No push happens before the Chunk 0 owner gate, and no GitHub
issue is closed from a local-only commit.

**Tech Stack:** Java 25 (toolchain/bytecode); Paper 1.21.11 API (`paper-api:1.21.11-R0.1-SNAPSHOT`,
`api-version: '1.21.11'`) as production baseline, Leaf 26.3 lane (`runServer`, pinned
`minecraftVersion("26.3")`) as local/dev test lane only; JUnit 5 + MockBukkit under `src/test/java`;
PacketEvents 2.15.0 (spigot), optional `softdepend`.

**Spec:** `docs/superpowers/specs/2026-12-12-github-issues-production-closure-design.md` (approved
design — follow it exactly; where this plan and the spec differ, the spec wins and the discrepancy
must be flagged to the owner).

**Scope note:** This is a gated multi-chunk program; Chunk 0 (Task 1, detailed fully below) produces
the evidence that finalizes Chunks 1-4 task detail via a separate plan refresh, per design Sec. 5.
Tasks 2-5 are therefore cluster-level with an explicit refresh precondition — do not treat them as
final detail until Chunk 0 verdicts land.

## Global Constraints

Copied from the spec (Sec. 3) and `AGENTS.md`; these bind every task:

- Production baseline Paper **1.21.11+** (`paper-api:1.21.11-R0.1-SNAPSHOT`, `api-version:
'1.21.11'`); Java 25 toolchain/bytecode (Java 25 runtime required even on Paper 1.21.11).
- No live 1.21.11 E2E claim: no local 1.21.11 server and no premium account exist, so live
premium-handshake and 1.21.11 E2E remain unverified. The Leaf 26.3 global test server
(`C:\Tools\global-test-server-26.3`, port 25566) is dev-only evidence, never 1.21.11 E2E.
- **NO PUSH without explicit owner approval.** The Chunk 0 gate is the first push decision point;
later pushes each need their own explicit approval.
- No GitHub issue closure from local-only commits: a `(closes #N)` trailer or GitHub close happens
only after the fix is pushed and verified, with an evidence link (commit and/or test) on the issue.
- Atomic conventional commits per chunk (`feat:`/`fix:`/`chore:`/`docs:`/`refactor:`/`test:`),
referencing issue numbers, created only once the chunk is verified.
- `./gradlew test` must stay green for the whole suite at every chunk boundary (spec Sec. 1 baseline
at HEAD: 437 tests, 0 failures, 1 skipped; Task 1 re-confirms fresh).
- UTF-8 safe edits only: use dedicated edit/write tools, never PowerShell default encoding (it
corrupts characters such as the section sign into `?`).
- PacketEvents 2.15.0 is optional/soft: without it password auth works, ENFORCE-mode new names
require a PacketEvents-free Mojang lookup (NOT_PREMIUM only), stored PREMIUM identities fail closed
(kick, no password fallback). A PacketEvents failure must never silently downgrade premium
enforcement (#27).

## Review Focus

Reviewers check these five lines first, before general correctness. Each names its owning task and
the proving test/verification step.

1. **Saturated executor still running auth/SQL on the main/Netty thread (#11/#12)** — Task 2.
Verify: saturation test fills the bounded queue and asserts no caller-runs main-thread execution,
plus rejection/timeout behaviour under load.
2. **PacketEvents present-but-failed silently downgrading ENFORCE (#27)** — Task 3 (checked early in
chunk). Verify: test with PacketEvents present but failing asserts enforcement fails closed/loudly,
never silently downgrades to password/NOT_PREMIUM acceptance.
3. **Classification-only OFFLINE row permanently locking the premium owner with no admin recourse
(#14+#23)** — Task 2, incl. minimal #23 slice if Chunk 0 shows #14/#15 open. Verify: test that a
classification-only OFFLINE row can be reclassified/recovered by an admin path (or is never written
as a lockout) and the premium owner can log in.
4. **Leaked legacy restore token used from the wrong IP/name forever (#22)** — Task 3. Verify: tests
for token expiry and IP/name binding — wrong-IP, wrong-name, and expired presentations are all
rejected.
5. **Cancelled/timed-out login attempt still writing squat/registration rows (#12)** — Task 2.
Verify: test cancels/times out an in-flight attempt and asserts no squat/registration row (and no
partial row state) is written for it.

## File Structure

Cluster-level only, from grepping `src/main/java` at HEAD `d4a441b` (packages `auth`, `command`,
`decision`, `handshake`, `migration`, `mojang`, `session`, `storage`; tests under `src/test/java`).
**Chunk 1-4 file lists are "confirm/refresh after Chunk 0"** — the Task 1 evidence map decides
actual residue and the post-Chunk-0 plan refresh finalizes these lists. No precise line numbers are
asserted; none were verified.

- **Task 1 (Chunk 0):** creates `docs/reports/2026-12-12-issue-retriage-vs-d4a441b.md`; reads
`LoginCore.java`, `auth/*`, `command/*`, `decision/LoginDecisionEngine.java`, `handshake/*`,
`mojang/*` (`RateBudget`, `MojangClient`, `LookupCache`), `storage/*` (`Db`, `Storage`), `config/*`
(`Settings`, `ConfigUpdater`, `LegacyAccountImport`), `session/*`, `pearls/*`, plus matching tests.
- **Task 2 (Chunk 1):** confirm/refresh after Chunk 0. Likely `LoginCore.java`,
`storage/Db.java`/`Storage.java` (#11/#12/#18 queue/timeouts); `mojang/RateBudget.java`,
`MojangClient.java`, `LookupCache.java`, `handshake/PendingHandshakeThrottle.java`,
`PremiumLoginListener.java` (#18); `handshake/OfflineClassification.java`,
`decision/LoginDecisionEngine.java`, `auth/AuthService.java`, `auth/LoginListener.java`,
`command/ClaimCommand.java` (#14/#15/#16); `command/FailureTracker.java`,
`command/LoginCommand.java` (#13); `command/AdminCommand.java` only for the pulled-forward #23
slice.
- **Task 3 (Chunk 2):** confirm/refresh after Chunk 0. Likely `command/ChangepasswordCommand.java`,
`command/ClaimCommand.java`, `auth/AuthService.java` (#19); legacy restore-token path in
`config/LegacyAccountImport.java`/`auth/AuthService.java` (#22, exact owner confirmed in Chunk 0);
`handshake/PremiumSupportFactory.java`, `PremiumHandshakeSupport.java`, `NoOpPremiumSupport.java`,
`PremiumSupport.java` (#27); `storage/Db.java`/`Storage.java` (#30). `migration` files only if owner
declares migration in scope (#17/#20/#21).
- **Task 4 (Chunk 3):** confirm/refresh after Chunk 0. Likely `command/AdminCommand.java` (#23, #25
via `decision/LoginDecisionEngine.java`); `config/Settings.java`, `LoginCore.java` (#26);
`README.md` + tracked evidence files (#28, exact paths from Chunk 0);
`storage/Storage.java`/`Db.java` (#29); `auth/PasswordHasher.java` (#32); `command/*` `inFlight`
guards (#37); `config/ConfigUpdater.java` only if #26/#28 residue lands there.
- **Task 5 (Chunk 4):** confirm/refresh after Chunk 0. Likely `command/AdminCommand.java` status
(#10 unless Task 4 took it); `pearls/EnderPearlPersistence.java`/`EnderPearlListener.java` (#31);
test sources/boot smoke (#33); `build.gradle.kts`/CI files (#34/#35, paths confirmed in Chunk 0);
Chunk-0-named dead code (#36); `logging/PasswordCommandLogFilter.java`, `command/AdminCommand.java`
(#38); `config/ConfigUpdater.java` (#39).

## Task 1: Chunk 0 — Re-triage all 32 issues against HEAD `d4a441b`

Detailed in full (the only task detailed beyond cluster level, since its output finalizes Tasks
2-5). The "test" for this task is the report table from step (c), self-checked in step (d).

**Files:** Create `docs/reports/2026-12-12-issue-retriage-vs-d4a441b.md`. Read-only:
`src/main/java`, `src/test/java`, git history, GitHub issues.

- [ ] **(a1) DoS #11/#12/#18:** spawn/assign per-cluster evidence collection. For each: `gh issue
  view N` (record premise in one line); grep/read code at HEAD (likely `LoginCore.java`,
  `storage/Db.java`, `storage/Storage.java`, `mojang/RateBudget.java`, `mojang/MojangClient.java`,
  `handshake/PendingHandshakeThrottle.java`); find fixing commit in `git log --oneline
  origin/master..HEAD` if any; find covering test under `src/test/java`.
- [ ] **(a2) Premium-name #14/#15/#16/#17:** same procedure per issue (likely
  `handshake/OfflineClassification.java`, `decision/LoginDecisionEngine.java`,
  `auth/AuthService.java`, `auth/LoginListener.java`, `command/ClaimCommand.java`,
  `storage/Storage.java`).
- [ ] **(a3) Brute-force/commands #13/#37:** same procedure (likely `command/FailureTracker.java`,
  `auth/AuthService.java`, `command/LoginCommand.java`, `command/RegisterCommand.java`,
  `command/ClaimCommand.java`, `command/ChangepasswordCommand.java`).
- [ ] **(a4) TOCTOU/tokens #19/#22:** same procedure (likely `command/ChangepasswordCommand.java`,
  `command/ClaimCommand.java`, `auth/AuthService.java`, legacy restore-token handling).
- [ ] **(a5) Migration #20/#21:** same procedure (likely `config/LegacyAccountImport.java`, any
  `migration` code at HEAD). Note #17/#20/#21 deferred under fresh-install profile unless owner
  declares migration in scope — still record verdicts.
- [ ] **(a6) Storage #29/#30:** same procedure (likely `storage/Db.java`, `storage/Storage.java`,
  `session/SessionStore.java`).
- [ ] **(a7) Config/docs/PacketEvents #26/#27/#28:** same procedure (likely `config/Settings.java`,
  `config/ConfigUpdater.java`, `LoginCore.java` PacketEvents wiring,
  `handshake/PremiumSupportFactory.java`, `PremiumHandshakeSupport.java`, `NoOpPremiumSupport.java`,
  `README.md`, tracked evidence files). For #27 explicitly answer: can a PacketEvents failure
  silently downgrade ENFORCE at HEAD? (Spec Sec. 7: yes promotes #27 ahead of other Chunk 2 items.)
- [ ] **(a8) Mediums #23/#25/#32/#40:** same procedure (likely `command/AdminCommand.java`,
  `decision/LoginDecisionEngine.java`, `auth/AuthService.java`, `auth/PasswordHasher.java`,
  `storage/Storage.java`). For #40 record SHADOW caveat: storage-error pass-through is
  conditional-critical only in SHADOW, not premium-enforced ENFORCE.
- [ ] **(a9) Hygiene #10/#31/#33/#34/#35/#36/#38/#39:** same procedure (likely
  `command/AdminCommand.java` status #10,
  `pearls/EnderPearlPersistence.java`/`EnderPearlListener.java` #31, test coverage #33,
  `build.gradle.kts`/CI #34/#35, dead code #36, `logging/PasswordCommandLogFilter.java` #38,
  `config/ConfigUpdater.java` #39).
- [ ] **(a10) Umbrella #3 + blocked #24:** same procedure for both. #3's verdict derives from all
  children. #24: premise unconfirmed, proof needs live Paper 1.21.11 (unavailable) — verdict at most
  `open`/blocked with code-read note, never `fixed` from this task.
- [ ] **(b) Confirm HEAD green fresh:** run `./gradlew test` at `d4a441b`; record totals
  (tests/failures/skipped) in the report header. Spec baseline is 437/0/1 — record any deviation, do
  not claim green from stale artifacts.
- [ ] **(c) Write the report:** create `docs/reports/2026-12-12-issue-retriage-vs-d4a441b.md`, one
  row per issue (#3, #10-#40 = 32 rows), columns exactly `Issue | Evidence | Verdict | Remaining
  work` (Evidence = file(s)/test(s)/commit(s) at HEAD; Verdict = `fixed`/`partial`/`open`; Remaining
  work = concrete residue, or `none` for `fixed`). Header records HEAD, fresh test counts from (b),
  date, and that no push has occurred.
- [ ] **(d) Self-check:** all 32 present exactly once; each `fixed` verdict cites a commit
  (`origin/master..HEAD`) or covering test (or both); each `partial`/`open` names concrete remaining
  work; #24 not fixed; #17/#20/#21 carry the deferred note. Fix failing rows before presenting.
- [ ] **(e) STOP gate:** present the map (verdict counts + per-chunk residue summary) to the owner
  and stop. Await explicit approval (or deferral) of the Phase A-E push. **No push and no GitHub
  closure in this task**, even for `fixed` verdicts.
- [ ] **(f) Commit (only after owner review):** commit only the report file as `docs: retriage
  GitHub issues vs d4a441b` (subject may be adjusted to house style, keeping `docs:`). Explicitly
  **no push in this task**; closures happen only after the approved push.

## Task 2: Chunk 1 — Critical (premium-enforced fresh installs)

Covers #11, #12, #18 (together — shared executor/queue surface), #14, #15, #16, #13, plus minimal
#23 slice if Chunk 0 shows #14/#15 open. Owns Review Focus lines 1, 3, 5.

**Precondition:** Refresh this task from Chunk 0 verdicts before starting — rewrite each step below
into bite-sized steps naming exact files/tests, shrink `fixed` clusters to verification/closure
only, and confirm this chunk's File Structure list against the report.

- [ ] Refresh from Chunk 0 verdicts (files, test names, residue per issue); decide the minimal #23
  slice (add explicit step + failing test only if #14/#15 are open, else record the skip for Task
  4).
- [ ] #11: failing saturation test first (Review Focus 1: no auth/SQL on main/Netty thread under
  saturation), then minimal executor fix; run targeted test.
- [ ] #12 (land with #11/#18): failing tests first for bounded queue, SQL timeouts, cancelled-write
  handling, incl. Review Focus 5 (cancelled/timed-out attempt writes no squat/registration row);
  minimal fix; run targeted tests.
- [ ] #18: failing test first showing fake handshakes cannot exhaust the Mojang lookup budget;
  minimal fix at Chunk-0-named throttle/budget surface; run targeted test.
- [ ] #14: failing test first for classification-only OFFLINE lockout of a premium name (Review
  Focus 3); minimal fix so classification alone cannot permanently lock the owner; run targeted
  test.
- [ ] #15: failing test first for `/claim` squatting on an unclaimed premium name; minimal fix; run
  targeted test. Coordinate `inFlight` test overlap with #37 (Task 4) so guards are not duplicated.
- [ ] #16: failing test first for evicted-squatter restorability per Chunk 0 verdict
  (verification-only if `fixed`); minimal fix if residue; run targeted test.
- [ ] #13: failing test first that lockout is checked before password verify (and `/claim` attempt
  counter per Chunk 0 residue); minimal fix; run targeted test.
- [ ] Minimal #23 slice (conditional, see refresh): failing test first for admin recovery of the
  locked-out premium owner (Review Focus 3); minimal fix; run targeted test.
- [ ] Run full `./gradlew test` green (record counts); atomic conventional commit(s) referencing
  issue numbers (`(closes #N)` only where fix fully lands).
- [ ] Push only with explicit owner approval; close on GitHub only after that push, with evidence
  comment (commit + test) per issue — including Chunk-0-`fixed` issues closed with their existing
  commit/test as evidence.

## Task 3: Chunk 2 — High (P2 security/data)

Covers #19, #22, #27, #30. Owns Review Focus lines 2, 4. #27 is checked early (spec Sec. 7:
silent-downgrade finding promotes #27 ahead of the rest of the chunk).

**Precondition:** Refresh this task from Chunk 0 verdicts before starting (exact files/tests; shrink
`fixed` clusters to verification/closure). **#17/#20/#21 deferred unless the owner declares
migration in scope** — until then they stay open with that stated reason and get no code steps.

- [ ] Refresh from Chunk 0 verdicts; confirm with owner whether migration is in scope (if not,
  record #17/#20/#21 deferred-open and proceed without them).
- [ ] #27 (first): failing test first, PacketEvents present-but-failed, asserting ENFORCE never
  silently downgrades (Review Focus 2); minimal fail-closed/loud fix; run targeted test. If Chunk 0
  proved no silent downgrade, shrink to regression test + verification.
- [ ] #19: failing test first reproducing changepassword/claim TOCTOU at Chunk-0-named surface;
  minimal atomic check-and-set fix at owning layer; run targeted test (concurrent-attempt case if
  Chunk 0 residue calls for one).
- [ ] #22: failing tests first for restore-token expiry + IP/name binding (Review Focus 4: wrong-IP,
  wrong-name, expired all rejected); minimal fix; run targeted tests.
- [ ] #30: failing test first for storage-lifecycle residue Chunk 0 confirms; minimal fix; run
  targeted test.
- [ ] #17/#20/#21: no code unless owner declared migration in scope at refresh; otherwise verify
  deferred-with-reason notes stand (issue-comment update only after approved push, if owner wants
  it).
- [ ] Run full `./gradlew test` green (record counts); atomic conventional commit(s) referencing
  issue numbers (`(closes #N)` only where fix fully lands and is pushed).
- [ ] Push only with explicit owner approval; close on GitHub only after that push, with evidence
  comment (commit + test) per issue.

## Task 4: Chunk 3 — Medium (ops/security)

Covers #23 (full slice unless Task 2 pulled a minimal slice forward), #25, #26, #28, #29, #40, #32,
#37, #10 (conditional — exactly one of Task 4/Task 5 owns its fix), #24 code-read only. Per spec
Sec. 5, #40 SHADOW pass-through is conditional-critical only in SHADOW — sequence here, do not
inflate to Chunk 1.

**Precondition:** Refresh this task from Chunk 0 verdicts before starting (exact files/tests; shrink
`fixed` clusters). Settle in writing at refresh: #23 split vs Task 2, and #10 ownership (this task
vs Task 5).

- [ ] Refresh from Chunk 0 verdicts; record #23 split and #10 ownership decisions before coding.
- [ ] #23: failing test first for admin-recovery residue (completing any Task 2 minimal slice; DoD:
  Review Focus 3 recovery path covered end-to-end here if not already); minimal fix; run targeted
  test.
- [ ] #25: failing test first for squatter-eviction kick behaviour per Chunk 0; minimal fix; run
  targeted test.
- [ ] #26: failing test first for config-validation residue (invalid values rejected/named, not
  silently accepted); minimal fix; run targeted test.
- [ ] #28: fix docs drift + tracked evidence secrets exactly as Chunk 0 enumerates (paths from
  report, not invented); DoD: no tracked secret remains, docs match first-run behaviour — verify by
  grep/read recorded in evidence comment (test only if Chunk 0 names a pinnable behaviour).
- [ ] #29: failing test first for storage-scaling residue Chunk 0 confirms; minimal fix; run
  targeted test.
- [ ] #40: failing test first for residual-hardening item Chunk 0 confirms (respecting SHADOW-only
  caveat); minimal fix; run targeted test.
- [ ] #32: failing test first for existence-oracle / rehash-on-login residue Chunk 0 confirms;
  minimal fix; run targeted test.
- [ ] #37: failing tests first for command consistency / `inFlight` guards, reconciled with Task 2
  #13/#15 overlap (guards tested once at owning layer); minimal fix; run targeted tests.
- [ ] #10 (only if this task owns it): failing test first for `Registered: false` status diagnostic;
  minimal fix; run targeted test. Else record skip (Task 5 owns it).
- [ ] #24: **code-read only.** Re-read ban-recheck path at HEAD, record analysis (premise
  confirmed/refuted/unresolvable locally) for owner; mark **blocked** on live Paper 1.21.11
  verification. DoD: **never close #24** — no fix commit, no `(closes #24)`, no GitHub close.
- [ ] Run full `./gradlew test` green (record counts); atomic conventional commit(s) referencing
  issue numbers (`(closes #N)` only where fix fully lands and is pushed; #24 excluded always).
- [ ] Push only with explicit owner approval; close on GitHub only after that push, with evidence
  comment (commit + test) per issue. #24 gets at most a blocked-status comment.

## Task 5: Chunk 4 — Low / hygiene + closure

Covers #10 (if not taken by Task 4), #31, #33, #34, #35, #36, #38, #39; ends with #3 umbrella
closure/re-triage. Final state required (spec Sec. 2): every issue fixed-and-verified, partial with
named residue, open with reason, or explicitly deferred/blocked.

**Precondition:** Refresh this task from Chunk 0 verdicts before starting (exact files/tests; shrink
`fixed` clusters to verification/closure). Confirm #10 ownership with Task 4 so it is fixed exactly
once.

- [ ] Refresh from Chunk 0 verdicts; confirm #10 ownership before coding.
- [ ] #10 (only if this task owns it): failing test first for `Registered: false` status diagnostic;
  minimal fix; run targeted test. Else verify Task 4's fix/test here and record that.
- [ ] #31: failing test first for pearl-persistence residue Chunk 0 confirms; minimal fix; run
  targeted test.
- [ ] #33: add the test-gap / boot-smoke items Chunk 0 enumerates (no speculative coverage); run new
  tests + full suite.
- [ ] #34: apply reproducibility fixes Chunk 0 confirms (exact paths from report); DoD: named
  build/dev commands reproduce from documented setup — record commands run.
- [ ] #35: apply CI/provenance fixes Chunk 0 confirms; DoD: CI config validates/runs as documented
  (local validation if CI cannot run here, stated honestly in evidence comment).
- [ ] #36: delete only dead code Chunk 0 names (no drive-by cleanup); DoD: full `./gradlew test`
  still green after deletion.
- [ ] #38: failing test first where behaviour is pinnable (logging/AdminCommand hygiene per Chunk
  0); minimal fix; run targeted tests.
- [ ] #39: failing test first showing `ConfigUpdater` preserves comments per Chunk 0; minimal fix;
  run targeted test.
- [ ] Run full `./gradlew test` green (record counts) — program-level gate before any closure push;
  atomic conventional commit(s) referencing issue numbers (`(closes #N)` only where fix fully lands
  and is pushed).
- [ ] Push only with explicit owner approval; close on GitHub only after that push, with evidence
  comment (commit + test) per issue.
- [ ] #3 umbrella (final step): re-triage #3 against final state of every child; close #3 only once
  each child is resolved, re-triaged `fixed`, or explicitly deferred/blocked with stated reason
  (#17/#20/#21 deferred unless migration in scope; #24 blocked; any `partial` residue named). DoD:
  closing comment (after approved push) enumerates final state of all 31 children; if any child
  unaccounted for, #3 stays open saying why.

## Program Done Criteria

- All 32 issues end in exactly one state: fixed and verified, partially fixed with named residue,
still open with a reason, or explicitly deferred/blocked (#24 blocked; #17/#20/#21 deferred unless
migration declared in scope).
- Every chunk: targeted tests added/updated and passing, full `./gradlew test` green, atomic
conventional commit(s) referencing issue numbers, GitHub closures only after approved push with
evidence comments (spec Sec. 6).
- No claim of live Paper 1.21.11 E2E anywhere; Leaf 26.3 results reported as dev-lane evidence only.
