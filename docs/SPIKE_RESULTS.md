# Spike results

> Historical spike record (2026-11). Plugin/class names below predate the `LoginCore` rename and the standalone cutover (S4/S6 describe the since-removed AuthMe integration); kept as evidence, not current branding or behaviour. See `README.md`.

These results distinguish compile-time/source inspection from live Paper/client verification. The user reports that the previously delivered login features worked on their server. The premium UUID mode added afterward has not yet received a live-server test.

## S1: PacketEvents 2.13.0 interception
- **Status**: ⚠️ API verified; live packet test pending
- **Evidence**: The project compiles against PacketEvents 2.13.0. Its `PacketReceiveEvent` inherits `setCancelled(boolean)`, `getConnectionState()`, `getPacketType()`, `getUser()`, and `getSocketAddress()` from `ProtocolPacketEvent`; login wrappers are used by `PremiumLoginListener`.
- **Not yet verified**: Receiving and cancelling LOGIN_START and ENCRYPTION_RESPONSE from a real 26.2 client.

## S2: LOGIN_START re-injection
- **Status**: ✅ User-reported runtime test passed
- **Implementation**: Uses `User.receivePacketSilently(...)` so reinjected packets do not re-enter the PacketEvents listener.
- **Evidence**: The user reports successful end-to-end operation of the prior build.

## S3: Netty pipeline handler names and order
- **Status**: ✅ Functionally exercised by the user-reported successful handshake; exact pipeline names not recorded
- **Implementation assumption**: `CipherInstaller` inserts decryption before `splitter` and encryption before `prepender`.
- **Not yet verified**: A pipeline dump was not recorded, and the new premium UUID profile override has not been tested live.

## S4: AuthMe 6.0.1 API
- **Status**: ✅ API/source analysis complete
- **Evidence**: The installed AuthMe API/source exposes `AuthMeApi#getInstance`, `isRegistered`, `registerPlayer(String, String)`, `forceLogin(Player)`, `forceLoginFromProxy(String)`, `getRegisteredNames`, and `getPlayerInfo`; `LoginEvent` and cancellable `RestoreSessionEvent` are used by the bridge/listener.
- **Reference**: FastLogin's AuthMe hook informed the session-restore suppression and force-login flow. No upstream implementation code was copied.
- **Not yet verified**: Runtime scheduling/TTL behavior for `forceLoginFromProxy`, or actual event ordering on a live server.

## S5: Cracked-launcher UUID behavior
- **Status**: User reports the prior login features worked; launcher/version matrix not recorded
- **Not yet verified**: UUID hints from at least two identified cracked clients versus a real premium client.

## S6: AuthMe premium-listener conflict
- **Status**: Source/config requirement recorded; live conflict test pending
- **Requirement**: Keep AuthMe's `settings.enablePremium: false`; AuthMePAL refuses startup when this option is enabled.
- **Not yet verified**: Listener registration behavior with both plugins enabled on the target server.

## S7: Paper profile and SQLite behavior
- **Status**: Profile API compiles and SQLite unit tests pass; premium UUID propagation and live server tests pending
- **Evidence**: AuthMePAL sets the pre-login player profile UUID only for a verified session when `use-premium-uuid` is enabled (enabled by default). SQLite persistence is covered by unit tests. The descriptor declares the SQLite JDBC library for runtime resolution.
- **Not yet verified**: A real join receives the Mojang UUID on Paper 26.2; the declared JDBC library loads correctly from a production server; secure-profile interaction. Skin restoration is delegated to another plugin.

## Automated verification
- `.\gradlew.bat test build --console=plain` — **passed** after the latest code changes.
- Build/test success does not verify the pending live-server spikes above.

## V1-V9 (production pass, Phase A stub; V1-V4/V9 updated in Phase B, 2026-12-12)

V1, V3 and V4 are resolved at jar/source level. V2/V9 remain runtime-unverified (no local
Geyser/Floodgate lane exists); the evidence below is the basis for the fail-closed design.

- **V1 RESOLVED (name + coordinates)** — Floodgate's Bukkit plugin name is `floodgate` (lowercase):
  Floodgate's build-logic expands `plugin.yml` with `name: "floodgate"`, and published plugin jars
  show `name: floodgate`. Coordinates: `org.geysermc.floodgate:api` has **no release version** —
  OpenCollab `main` metadata lists only `*-SNAPSHOT` versions (latest `2.2.5-SNAPSHOT`) and Maven
  Central returns 404 for the artifact. `org.geysermc.cumulus:cumulus` **does** have releases
  (`1.1.2` is `<release>` in OpenCollab metadata). Because the project never pins `-SNAPSHOT`,
  Phase B adds no compile-time Floodgate dependency; `FloodgateBedrockSupport` calls the API
  reflectively (see DEVIATIONS). Evidence: maven-metadata fetched from
  `repo.opencollab.dev/main` and Maven Central, 2026-12-12.
- **V2 SOURCE-REASONED, runtime UNVERIFIED** — PacketEvents installs its decoder ahead of
  Floodgate's `SpigotDataHandler` (PacketEvents' `SpigotChannelInjector` registers after
  `floodgate-init`; the Minekube Connect integration docs describe the same ordering), so a
  PacketEvents LOGIN_START listener runs before Floodgate processes that packet. However,
  Floodgate registers the player while handling the earlier HANDSHAKE packet on the same channel
  (`SpigotDataHandler.handle` → handshake handler), so `isFloodgatePlayer(uuid)` /
  `getPlayer(uuid)` are expected to be populated by LOGIN_START time. All Floodgate seam calls
  fail closed, so a wrong answer degrades to the normal Java path, never to a grant.
- **V3 RESOLVED at API level, runtime UNVERIFIED** — `FloodgatePlayer.getCorrectUsername()` returns
  the server-visible (prefixed) name, e.g. `.Steve` with the default `username-prefix`, while
  `getUsername()` returns the bare Bedrock name (javap of the published api jar; Context7 Floodgate
  docs show the same example). `matchesLogin` compares the packet name to `getCorrectUsername()`;
  the prefix itself is never trusted as an identity signal. Annotation (AuthMe validation pass,
  2026-12-12): AuthMe's default username regex likewise rejects prefixed names, independently
  confirming that login-core's invalid-name kick needs an explicit Floodgate bypass for Bedrock
  prefixed names. No V-item is closed by AuthMe evidence; V3 stays runtime-UNVERIFIED.
- **V4 RESOLVED (jar-verified), runtime UNVERIFIED** — Verified with `javap` against the published
  `cumulus-1.1.2.jar` (release) and `api-2.2.5-SNAPSHOT.jar` downloaded from OpenCollab:
  `org.geysermc.cumulus.form.CustomForm.builder()`; builder `title`/`label`/`input(String,String,String)`;
  `closedOrInvalidResultHandler(Runnable)` overload exists; `validResultHandler(Consumer<CustomFormResponse>)`;
  `FloodgateApi.sendForm(UUID, org.geysermc.cumulus.form.util.FormBuilder)` exists (the draft's builder
  resolves to this overload, not the deprecated Cumulus 1.0 one). `CustomFormResponse` has both
  sequential `asInput()` and indexed `asInput(int)`; the draft's indexed reads assumed the leading
  label is not entry 0, which the jar cannot confirm, so the implementation uses sequential
  `asInput()` reads (labels are not visible entries). Cumulus inputs are plain text and cannot be
  masked. Form thread semantics remain runtime-unverified; submissions hop to the worker pool.
- **V5 OPEN/UNVERIFIED** — jar inspection of the pinned 1.21.11 paper-api shows no `Player#showDialog` method (reflection retained in `AccountDialogs` per A10); live-server confirmation still pending.
- **V6 PARTIAL (Phase C, 2026-12-12)** — no pre-login cookie event is used: session cookies are read/written
  post-join via `Player#retrieveCookie`/`storeCookie` (`session/AccountCookie.java:45,49-50` for the
  `session` key; the older `acct` restore-token key at `:36,40`). The restore chain runs one tick after
  `PlayerJoinEvent` (`session/PreAuthRestrictionListener.java:163` scheduling, session read at `:246`),
  so cookie-mode restore is necessarily post-join while the player is restricted — exactly the guide C3
  design. The same post-join cookie mechanism already carries the live-verified evicted-account restore
  (see DEVIATIONS schema-v6 bullet); live timing of the new session-cookie read/rotate on a real
  1.21.11 client remains UNVERIFIED (no local 1.21.11 server). Annotation (AuthMe validation pass,
  2026-12-12): AuthMe checks its session flag post-join like this design, and additionally peeks
  side-effect-free before/at configuration to skip dialogs (`hasValidSession` in
  `PaperDialogFlowListener.shouldSkipDialogs`) — a peek-vs-consume precedent on a different
  transport. It closes no part of V6; live 1.21.11 timing remains UNVERIFIED.
- **V7 PARTIAL** — logger name for `issued server command:` lines unconfirmed on the 1.21.11 lane; the Phase A Log4j2 filter therefore attaches to the root logger config and matches on the formatted message, denying and re-logging masked (unit-tested masking; live-server verification pending).
- **V8 OPEN/UNVERIFIED** — `Player#getAddress()` for Geyser/Floodgate sessions not tested live. Phase C
  therefore excludes Bedrock players from session issuance and restore entirely (V8 exclusion in
  `SessionStore.eligibleForSession` callers) until a Geyser lane answers it.
- **V9 SOURCE-REASONED, runtime UNVERIFIED** — same evidence as V2: registration happens at
  Floodgate's HANDSHAKE handling, before LOGIN_START; the remote address PacketEvents sees is the
  Geyser socket address (which is why the B3 bypass also requires `bedrock.trusted-addresses`).
  A live Geyser lane must confirm both before `bedrock.enabled: true` is used anywhere real.
- **Manual Geyser lane (UNVERIFIED-runbook, Phase B)** — cases still to run on a real
  Geyser+Floodgate lane: (1) Bedrock join with `.Name` reaches the Cumulus form when enabled and
  the Geyser host is trusted; (2) forged UUID + premium name is kicked on the normal path;
  (3) correct pair from an untrusted address is kicked; (4) register via form, relog, login via
  form; (5) wrong password counts against the failure tracker; (6) closing the form reshows it
  up to `reshow-limit`, then the text prompt appears; (7) `forms: false` shows only the text
  prompt; (8) `TRUSTED` + `linked-only` authenticates a Floodgate-linked player with no password,
  and `TRUSTED` without `linked-only` falls back to PASSWORD with the startup warning;
  (9) Floodgate absent: the plugin starts, `bedrock.enabled: true` logs the not-detected warning,
  and Bedrock joins keep the old behaviour; (10) `bedrock.enabled: false` restores the old
  invalid-name kick under PacketEvents.

## S8: 26.4 login key exchange (2026-12-16)

- **Status**: ✅ 778 (26.4) and 779 (26.4.1) both supported; 26.4 premium join verified live with qcart's account on the `runServer264` lane (2026-12-19); 779 server protocol detection verified on `runServer2641` ("Detected server protocol version 779"); live 26.4.1 premium client join still pending (owner deferred, no 26.4.1 client instance).
- **S8a packet order (26.4, login state, protocol 778)**: clientbound `key` (id 1; PE
  `PacketType.Login.Server.ENCRYPTION_REQUEST`) -> serverbound `key` (id 1; PE
  `PacketType.Login.Client.ENCRYPTION_RESPONSE`) -> clientbound `apply_options` (id 6; PE
  `PacketType.Login.Server.APPLY_OPTIONS`) -> serverbound `options_applied` (id 5; PE
  `PacketType.Login.Client.OPTIONS_APPLIED`) -> clientbound `login_compression` (id 3; announces the
  threshold only) -> clientbound `login_finished` (id 2; game profile + session UUID + options byte)
  -> serverbound `login_acknowledged` (id 3).
- **S8b `login_finished` options byte**: `requestedCompressionThreshold.isPresent() ? 2 : 0`
  (`ServerLoginPacketListenerImpl#loginFinishedPacketEnableOptions`). The client applies it and
  answers `login_acknowledged` (`ClientHandshakePacketListenerImpl#handleLoginFinished`). Encryption
  is never set in this byte after the `apply_options` stage: applying encryption options clears the
  client's `pendingSessionKeys`.
- **S8c offline-mode compression**: offline Paper never sends `apply_options(2)`; compression is
  enabled by the `login_finished` options byte plus `login_acknowledged` on the server. Paper sends
  its own `apply_options(1)` only on its encryption path, which LoginCore intercepts before Paper
  sees LOGIN_START (offline-mode-server constraint, unchanged from pre-26.4).
- **S8d between `options_applied` and `login_acknowledged`**: the client sends nothing else.
- **S8e golden vectors**: generated by a scratch harness built from the decompiled vanilla 26.4
  classes (`SessionKeyExchange`, `SessionKeys`, `PublicPeerInfo`, `SessionCommonInfo`,
  `StreamCryptoUtils`) with fixed keys, salt, `protocol=778`, `nameA="server"`, `nameB="TestName"`.
  Fixture: `src/test/resources/golden/session-key-26-4.properties`.
- **S8f PacketEvents 2.15.0 shape**: `WrapperLoginClientEncryptionResponse#getClientKeyBytes()`
  returns `byte[]`; `#getSignature()` returns `byte[]` (`javap`).
- **Not yet verified**: a live 26.4.1 premium-client join (no 26.4.1 client instance available; owner
  deferred it); cracked-client regression on 26.4/26.4.1; live mixed-version refusal; 26.3 dev-lane
  regression with the same jar.
