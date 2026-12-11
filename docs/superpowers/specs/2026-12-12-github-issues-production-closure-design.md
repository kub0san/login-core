# GitHub Issues Production Closure - Design

- Date: 2026-12-12
- Status: Draft, pending owner approval (no push without explicit approval)
- Baseline HEAD: local `master` at `d4a441b`, 8 commits ahead of `origin/master`
- Scope: open GitHub issues #3 and #10-#40 (32 issues, filed 2026-12-10,
  `[P1]`/`[P2]`/`[P3]` in titles, no severity labels on GitHub)

## 1. Intent / why

Close the 32 open issues for a production-ready 1.0.0 without duplicating or
regressing work that is already done locally but not yet pushed. Local master
contains Phase A-E (`4f04b25` hardening, `d4ff306` bedrock seam, `1c7164b`
config/reload, `9e29c0e` persistent sessions, `1ffe165` production 1.0.0,
`30a83eb` trusted-mode/session fixes, `d4a441b` duplicate-name main-thread hop)
that may already fix much of the backlog. Fixing blind would waste effort and
risk regressions; pushing first would publish unverified work. So: verify
first, then fix what remains, in criticality order, in atomic chunks.

At HEAD (existing artifacts, not re-run for this doc): 437 tests, 0 failures,
1 skipped.

## 2. Goals / non-goals / anti-goals

### Goals

- Every one of the 32 issues ends in exactly one state: fixed and verified,
  partially fixed with named residue, still open with a reason, or explicitly
  deferred/blocked (e.g. #24, migration cluster).
- Production profile is **fresh installs, premium-enforced**. Critical means:
  freeze/DoS, premium-name lockout/squat, and brute-force resistance.
- No issue is closed on GitHub from a local-only commit alone; closure
  requires a pushed, verified fix with evidence linked.

### Non-goals

- Bedrock/proxy support beyond the existing disabled-by-default seams.
- Live Paper 1.21.11 end-to-end verification (unavailable locally; see Sec. 3).
- AuthMe migration fidelity (deferred; see Chunk 2).
- Unrelated cleanup, refactors, or new features.

### Anti-goals

- Publishing Phase A-E to GitHub before Chunk 0 verification.
- Closing issues to make counts look good while the fix is local-only,
  untested, or only partially landed.
- Treating the local Leaf 26.3 test server as 1.21.11 E2E evidence.

## 3. Constraints

- Production baseline: Paper **1.21.11+** (`paper-api:1.21.11-R0.1-SNAPSHOT`,
  `api-version: '1.21.11'`). Java 25 toolchain/bytecode (Java 25 runtime
  required even on Paper 1.21.11).
- No local 1.21.11 server and no premium account: live premium-handshake and
  live 1.21.11 E2E remain unverified. Local E2E is the Leaf 26.3 global test
  server only, which does not prove 1.21.11 behavior.
- PacketEvents 2.15.0 (spigot) is optional (`softdepend`). Without it,
  password auth works; ENFORCE-mode new names require a PacketEvents-free
  Mojang lookup (NOT_PREMIUM only); stored PREMIUM identities fail closed.
  The premium-enforced fresh profile assumes PacketEvents present and
  working, so **#27 (silent downgrade) must be checked explicitly**: a
  PacketEvents failure must never silently weaken premium enforcement.
- Git rule: no push without explicit owner approval. Atomic conventional
  commits per chunk once verified.

## 4. Approaches considered

1. **Push Phase A-E first, then triage on GitHub.** Rejected: publishes
   unverified work; if Chunk 0 finds regressions, they are already public.
2. **Fix P1s blind from issue text.** Rejected: duplicates/regresses the
   unpushed Phase A-E work; issue text predates `d4a441b`.
3. **Verify-first, chunked (chosen).** Chunk 0 maps every issue against HEAD
   with evidence; only the residue is fixed, in criticality chunks; push
   happens after Chunk 0, only with explicit owner approval.

## 5. Chosen approach - chunk plan

Chunk order is by production-profile criticality, not GitHub number order.
Chunk 0 decides the actual size of Chunks 1-4; chunks with no residue after
Chunk 0 shrink to verification/closure only.

### Chunk 0 - Re-triage map vs `d4a441b` (gate: owner approves push)

For every issue (#3 and #10-#40), record:

| Field | Meaning |
|---|---|
| Evidence | File(s), test(s), and/or commit(s) at HEAD that bear on the issue |
| Verdict | `fixed` / `partial` / `open` |
| Remaining work | Concrete residue for `partial`/`open`; `none` for `fixed` |

Includes #3 (umbrella) and #10. Output: mapping table committed at
`docs/reports/2026-12-12-issue-retriage-vs-d4a441b.md` (chosen over
`.planning/` so it stays discoverable next to other reports).

Gate: owner reviews the map and explicitly approves (or defers) the push of
Phase A-E. No push before this gate.

### Chunk 1 - Critical (premium-enforced fresh installs)

Freeze/DoS cluster (do together - shared executor/queue surface):

- #11 `CallerRunsPolicy` blocks main thread under load.
- #12 unbounded SQL queue, no timeouts, cancelled writes lost.
- #18 fake-handshake requests exhaust the Mojang lookup budget.

Premium-name cluster:

- #14 classification-only OFFLINE lockout of a premium name.
- #15 `/claim` squatting on an unclaimed premium name.
- #16 evicted squatters are unrestorable.

Brute-force:

- #13 lockout checked only after password verify; `/claim` attempt counter.

Interdependencies: #11 + #12 + #18 must land together (fixing one executor
without the others just moves the freeze). #14/#15 harm is worsened by #23
(no admin recovery, Chunk 3); if Chunk 0 shows #14/#15 fully open, pull a
minimal admin-recovery slice forward into this chunk.

### Chunk 2 - High (P2 security/data)

- #19 changepassword/claim TOCTOU race.
- #22 legacy restore-token expiry/binding.
- #27 PacketEvents silent downgrade (see Sec. 3; check early within chunk).
- #30 storage lifecycle.

Migration cluster #17/#20/#21: **deferred** under the fresh-install profile.
Only pulled in if a migration is later explicitly declared in scope by the
owner; until then these issues stay open with that stated reason.

### Chunk 3 - Medium (ops/security)

- #23 admin recovery (may be pulled forward per Chunk 1 note).
- #25 squatter-eviction kick behavior.
- #26 config validation.
- #28 first-run/docs drift, including tracked evidence secrets.
- #29 storage scaling.
- #40 residual hardening. Note: SHADOW storage-error pass-through is
  conditional-critical only in SHADOW mode, not in premium-enforced ENFORCE;
  sequence accordingly, do not inflate it into Chunk 1.
- #32 existence oracle / rehash-on-login.
- #37 command consistency / `inFlight` guards (test overlap with #13/#15).
- #24 ban-recheck: **NEEDS VERIFICATION, blocked.** Premise unconfirmed and
  proof needs live Paper 1.21.11, unavailable locally. This plan may only do
  code-read analysis and mark it blocked; it must not be closed from here.

#10 (`Registered: false` status diagnostic) is a cheap ops win: fix here if
Chunk 0 leaves it open and it is not already taken in Chunk 4.

### Chunk 4 - Low / hygiene + closure

- #10 status `Registered: false` (here only if not pulled into Chunk 3).
- #31 pearl persistence.
- #33 test gaps / boot smoke.
- #34 reproducibility.
- #35 CI / provenance.
- #36 dead code.
- #38 logging / AdminCommand hygiene.
- #39 ConfigUpdater comment loss.

Last step of this chunk: close #3 (umbrella) once every child is resolved,
re-triaged as fixed, or explicitly deferred/blocked with a stated reason.

## 6. Definition of done (every chunk)

- Targeted tests for the changed behavior added/updated and passing.
- `./gradlew test` green for the whole suite.
- Atomic conventional commit(s) per chunk, referencing issue numbers, e.g.
  `fix: bound SQL executor queue (closes #12)`. A `(closes #N)` trailer is
  used only when the fix is pushed and verified; local-only commits never
  auto-close anything.
- GitHub issues closed only after push, with an evidence link (commit and/or
  test) on the issue.
- Chunk 0 gate respected: no push without explicit owner approval.

## 7. Risks / open questions

- Phase A-E may already fix much of Chunk 1; Chunk 0 decides actual scope.
  Estimates in this doc are ceilings, not commitments.
- Premium handshake is live-unverified on 1.21.11; Chunk 1 premium-name
  fixes can be unit-tested locally but not E2E-proven for 1.21.11.
- #24 premise is unconfirmed; treat as blocked-on-verification, not as work
  to schedule.
- #27: if a PacketEvents failure can silently downgrade enforcement, that
  finding promotes #27 ahead of other Chunk 2 items regardless of sequencing.
