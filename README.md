# login-core

login-core securely verifies Mojang account ownership on offline-mode Paper servers and handles password login/registration itself. Verified premium players are auto-authenticated without a password prompt; cracked-name collisions are blocked, while other cracked accounts use `/register` and `/login`. AuthMe is not required as a separate server plugin.

[![CI](https://github.com/kub0san/login-core/actions/workflows/ci.yml/badge.svg)](https://github.com/kub0san/login-core/actions/workflows/ci.yml)
[![License: GPLv3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Java 25 runtime](https://img.shields.io/badge/Java-25%20runtime-blue.svg)](https://adoptium.net/)
![Minecraft: Paper 1.21.11+ (26.3 / 26.4 lanes)](https://img.shields.io/badge/Minecraft-Paper%201.21.11%2B%20%2F%2026.3%2B26.4%20lanes-blue.svg)

## Overview

login-core is for a direct Paper server, not a proxy network. An offline-mode server accepts unverified names for accounts that are not linked to premium identities; restrict network access appropriately and do not expose an offline-mode backend to untrusted clients.

**login-core v1 is for a direct Paper server, no proxy support.** Do not run it behind Velocity/BungeeCord or similar proxies in v1: IP-keyed identity/session checks use the socket address the server sees (see the proxy warning under persistent sessions), so a proxy breaks them.

**Author:** hizeric

## Features

- **Premium auto-login:** with PacketEvents installed, verified premium players are authenticated through the premium handshake without a password prompt. Cracked-name collisions with a premium identity are blocked.
- **Password login/registration:** cracked accounts register and log in with `/register` and `/login`; password login/registration also works without PacketEvents.
- **Stable offline identities:** an offline player's first Paper-generated offline UUID is kept as their persistent identity, and `/claim` transfers the account to a new username after password proof, preserving UUID-keyed data.
- **Legacy AuthMe migration:** existing AuthMe SQLite `authme` rows are imported into the `accounts` table and read for password verification on first start.
- **API events:** `com.hizeric.logincore.events.LoginEvent` fires after successful password login and premium auto-login; `RegisterEvent` fires after `/register` and premium auto-registration.

## Requirements

- Paper 1.21.11+ (`api-version: '1.21.11'` in `plugin.yml`) and a **Java 25 runtime**. The jar emits Java 25 bytecode, so Java 25 is required even on Paper 1.21.11 (which on its own would allow Java 21). `plugin.yml` has no Java-version field; the requirement is documented here and in the ADRs.
- PacketEvents is genuinely optional (`softdepend: [packetevents]` in `plugin.yml`; 2.15.0 as pinned in `build.gradle.kts`). Password login/registration works without it; only the premium-client handshake needs it.
- `online-mode=false` in `server.properties`.
- SQLite is **not shaded**: `plugin.yml` declares `libraries: [org.xerial:sqlite-jdbc:3.54.1.0]`, so Paper downloads the driver and its natives at runtime. The version is single-sourced as `sqliteVersion` in `gradle.properties` (the `${sqliteVersion}` token in `plugin.yml` is expanded by `processResources` into the jar, and the same property drives the `testRuntimeOnly` dependency).

## Installation

1. Back up the server and any existing `plugins/LoginCore` data (and legacy `plugins/AuthMe` data, if present).
2. Remove any old jar and place `login-core-<version>.jar` (where `<version>` is the `version=` value in `gradle.properties`) in the server's `plugins` directory. AuthMe does not need to be installed. Install PacketEvents only if you want automatic premium handshakes.
3. Set `online-mode=false`.
4. Start the server once to create `plugins/LoginCore/config.yml`. Very old dev installs that still have `data.db` (plus `-wal`/`-shm` siblings) must rename those files to `authme.db` in the legacy `plugins/AuthMe` folder before the first start; from there the one-time migrations below take over automatically. The database file is `logincore.db`.

### Upgrading to 1.0.0

1.0.0 is the first production release (see [CHANGELOG.md](./CHANGELOG.md) for the full migration notes). In short: `config.yml` moves to config version 2 — your existing file gains the new `registration`/`passwords`/`login`/`restrictions`/`backups` keys at startup with every value kept, and the shipped defaults preserve the previous behaviour. Two things to know before upgrading: the shipped `on-lookup-failure` key is gone (unknown lookups are always denied; a legacy `ALLOW` key is pruned by ConfigUpdater at startup — deprecated and ignored if ever read), and the new `passwords.forbidden` list refuses passwords like `123456` on register/password change. The database moves to schema v7 (`login_sessions` added after a backup, kept to `backups.keep: 5`). Back up `plugins/LoginCore` before upgrading.

### Upgrading from the AuthMe-named build

On the first start, login-core performs these one-time migrations automatically (back up first; files whose target already exists are never overwritten, so an interrupted migration can simply be retried):

1. **Data folder:** files are moved from `plugins/AuthMe` into `plugins/LoginCore`, including `config.yml` and the `migration/` folder.
2. **Database file:** `authme.db` is renamed to `logincore.db`, together with its `-wal`/`-shm` siblings.
3. **Accounts table:** at schema v5 the legacy `authme` table is renamed to `accounts` (columns unchanged), after the existing pre-migration database backup is taken.

A legacy AuthMe-shaped `config.yml` carried over by the folder move is converted in place (original saved as `config.yml.legacy-<timestamp>`), and a legacy SQLite database named by its `DataSource` settings is imported as `logincore.db` if none exists yet. Previous `AuthMePAL` configuration (the `plugins/AuthMePAL` folder) is not automatically imported.

The runtime plugin name is `LoginCore` (see ADR 0002/0008 supersession notes), so this build uses the `plugins/LoginCore` data folder and `logincore.db`. Legacy AuthMe `premiumUUID` identities are imported once at startup into the classification/link tables; conflicts are skipped and reported, never overwritten. See [docs/DEVIATIONS.md](./docs/DEVIATIONS.md).

Breaking change: downstream plugins that declared `depend: [AuthMe]` no longer resolve against this build — update the dependency to `LoginCore`. login-core provides no `AuthMeApi` façade and no binary compatibility with `fr.xephi.authme.events.*`; plugins using the AuthMe API or events must be rebuilt against login-core.

## Configuration

The generated `plugins/LoginCore/config.yml` controls Mojang lookup endpoints, existing-account policy, throttles, premium UUID mode, timeouts, and kick messages (`invalid-name`, `name-reserved`, `verify-failed`, `lookup-unavailable`, `account-conflict`, `identity-conflict`, `throttled`). Skin forwarding is intentionally not provided; use a dedicated skin-restoration plugin.

The shipped `config.yml` sets `mode: ENFORCE` — that is the first-run default on a fresh install, so enforcement starts as soon as the plugin first enables. `SHADOW` is an opt-in config value: it performs name lookups and logs decisions but does not start the premium handshake or block the login, so an operator can set `mode: SHADOW` to observe decisions before switching back to `ENFORCE`.

Notable shipped defaults include `existing-account-policy: REQUIRE_PASSWORD_ONCE`, `use-premium-uuid: true`, `stable-offline-uuid: true`, `migration-enabled: true`, and `cookie-enabled: true`; see `src/main/resources/config.yml` for the full set, including the `rate-limit:`, `throttle:`, `security:` and `persistence.ender-pearls:` sections. Lookup failures (`UNKNOWN` with no stored link) are always denied — there is no allow option; a legacy `on-lookup-failure: ALLOW` key in an old config is pruned by ConfigUpdater at startup (and, if ever read, is deprecated and ignored — lookups are still denied). A login whose name is already held by an online player is refused at pre-login (always on; the premium-rename migration still evicts its squatter first).

### AuthMe-style settings, reload, and messages (`registration:`, `passwords:`, `login:`, `restrictions:`)

Config version 2 adds these sections; old files gain the new keys at startup and keep every existing value (the pre-Phase-D `restrictions.cancel-teleport-events` / `allow-ender-pearl-teleport` keys still work). Shipped defaults preserve the historical behaviour exactly:

- `registration.enabled: true` — set `false` to refuse `/register`. `max-per-ip: 0` means no extra cap (the shared `rate-limit.ip-attempts-per-minute` budget of 20/min already throttles register attempts); a positive value caps successful registrations per IP per runtime (the counter resets on restart). `require-confirm` (shipped `false`) has no confirm flow in this build — `true` warns at startup and is ignored. `allow-unregister` is reserved: there is no `/unregister` command in this build.
- `passwords:` — `min-length: 6` / `max-length: 72` are **UTF-8 byte** counts (BCrypt truncates at 72 bytes), exactly as enforced before. `forbidden: [password, 123456, qwerty]` is a tightening: those exact passwords (case-insensitive) are now refused on register and password change. `regex: ""` means no extra rule; a non-empty Java regex must full-match the password (an invalid regex refuses startup).
- `login:` — `timeout: 60s` kicks unauthenticated players; `max-failures: 5` / `failure-window: 60s` is the shared per-name budget for `/login`, `/changepassword` and `/claim`. `on-max-failures: KICK` is today's behaviour (attempts refused during the window; the unauthenticated-timeout kick is unchanged). `TEMPBAN` is parsed but unavailable in this build — startup warns and falls back to `KICK`. Durations accept `45s`/`10m`/`12h`/`7d`.
- `restrictions:` — `allow-chat: false`, `allow-move: false`, `allow-commands: [login, register, claim]`, `hide-join-quit: false` (join/quit messages are broadcast, as before), `hide-chat: true` (with chat blocked, cancelling already hides it), `allow-teleport-when-unauth: false`, plus the existing `cancel-teleport-events` / `allow-ender-pearl-teleport` keys.
- `backups.keep: 5` bounds migration database backups: after each new backup the oldest are pruned (`0` keeps all).

`/logincore reload` (permission `logincore.admin`) re-reads `config.yml`, validates it with the same rules as startup, and swaps the settings only if validation passes **and** no restart-only key changed (restart-only: mode/policy/premium-UUID/stable-UUID/migration/cookie/debug/handshake-timeout, `security.bcrypt-threads` and `cookie-ttl`, all `mojang.*`, `throttle.*`, `rate-limit.*`, `bedrock.*`, `session.*`, `persistence.ender-pearls.*`, and `messages.*` overrides — those components are built once at startup). A restart-only change refuses the whole reload and lists the changed keys; an invalid file keeps the running settings.

`messages.language: en` loads overrides from `plugins/LoginCore/messages/<language>.yml` for the seven kick keys only (`invalid-name`, `name-reserved`, `verify-failed`, `lookup-unavailable`, `account-conflict`, `identity-conflict`, `throttled`); a missing file or key falls back to the inline `config.yml` strings. Hardcoded player-facing strings elsewhere are not translated. Because the handshake listeners snapshot kick messages at construction, language/override changes require a restart (reload refuses them).

### Passwords in the server log

Paper logs every executed command, so typed `/login`, `/register`, `/changepassword` and `/claim` arguments can end up in `logs/latest.log`. Java dialog submissions no longer dispatch a command — they call the auth service directly via a dialog callback — but typed commands still can. login-core installs a Log4j2 filter that masks those arguments (`/login ***`) when Paper's bundled log4j-core is present. This is best-effort mitigation, verified by unit tests of the masking logic rather than on a live 1.21.11 server: still treat server logs and their backups as secret-bearing, restrict access to them, and rotate/shred old logs accordingly.

### Premium UUID mode

`use-premium-uuid` defaults to `true`. Successfully verified premium players use their Mojang UUID; cracked logins use the stable offline identity below (initially Paper's offline UUID). This does not move existing player data between a premium player's Mojang UUID and offline UUID: inventories and other plugin state stored under the other UUID may appear missing. Back up the server and plan any needed data conversion before deployment.

### Stable offline UUIDs (`stable-offline-uuid`, default true)

An offline player's first Paper-generated offline UUID is recorded as their persistent identity (`offline_player_identities`, schema v6), so existing player data is preserved with no file migration. If a cracked player changes username, they join under the new name (with a temporary UUID and pre-auth restrictions), run `/claim <old-username> <password>` to prove ownership of the old account, and reconnect; the account and stable UUID transfer in one transaction, so the reconnect loads their original inventory, position, advancements, and UUID-keyed plugin data. The old name stops resolving to that identity. Verified premium players with `use-premium-uuid: true` are unaffected (Mojang UUID wins); premium players with it `false` resolve through the same offline identity. No automatic merging between premium and offline identities is performed.

Without PacketEvents there is no premium-client handshake: stored PREMIUM identities fail closed (the player is kicked, with no password fallback). In ENFORCE mode a new, unclassified name can only be registered after a PacketEvents-free Mojang lookup returns NOT_PREMIUM; a premium or unavailable lookup is refused.

### Bedrock players (Geyser + Floodgate)

With [Geyser](https://geysermc.org/) and [Floodgate](https://github.com/GeyserMC/Floodgate) installed, Bedrock players can join an offline-mode server through login-core's password flow. Floodgate is a soft dependency (`softdepend: [packetevents, floodgate]` in `plugin.yml`): Java-only servers never load it, and login-core never links Floodgate or Cumulus at compile time (upstream publishes no release `floodgate:api` artifact, so the seam calls the API reflectively when the plugin is present).

Bedrock support is **disabled by default** (`bedrock.enabled: false`) and stays off until you opt in: the LOGIN_START bypass trusts Floodgate's word about a connection, so it must be deliberately enabled. When enabled, a Bedrock login is let past the Java name/premium checks only when **all three** hold: Floodgate confirms the exact UUID + prefixed-name pair (`matchesLogin`), the connection's remote address is in `bedrock.trusted-addresses`, and `bedrock.enabled` is true. Anything else takes the normal path — a forged Bedrock UUID paired with a premium name, or a dotted name from a Java client, gets no bypass. Keep `trusted-addresses` tight: loopback only (`127.0.0.1`, `::1`) is the default for a same-host Geyser; for a standalone Geyser list exactly its host address. Never expose the bypass to untrusted hosts.

Bedrock accounts keep their Floodgate UUID/profile as the account key, classify as OFFLINE, and use the password flow. Registered players get a Cumulus login form, new players a register form (config `bedrock.forms`, default true; closing the form reshows it up to `bedrock.reshow-limit` times, then a text `/login`/`/register` prompt). **Cumulus password inputs are plain text and are not masked on Bedrock clients** — anyone looking at the screen can read the password while it is typed; set `forms: false` if that is unacceptable. The Java login/register dialogs share that limitation: Paper's dialog API has no masked input, so the password is visible while typed there too. `bedrock.auth-mode` defaults to `PASSWORD`. `TRUSTED` (Floodgate-linked players skip the password prompt) is honoured only with `bedrock.linked-only: true`, warns at startup whenever it is in effect, and is a deliberate security trade-off — read the warning before enabling it. TRUSTED still requires an existing registered account for that name (an unregistered linked name gets the register prompt, never an auto-grant). Bedrock behaviour is not yet verified on a live Geyser lane (see `docs/SPIKE_RESULTS.md` V1–V4/V9 and the manual runbook there).

### Persistent sessions ("stay logged in")

Optional and **disabled by default** (`session.enabled: false`). When enabled, a successful password login (or registration) issues a session: a high-entropy client cookie (only its SHA-256 hash is stored, in the `login_sessions` table, schema v7) bound to the account name and an IP key. On reconnect the session can authenticate the player without the password prompt, subject to an idle timeout (`session.timeout`, default 10m, clamped to at least 30s) and an absolute lifetime (`session.max-lifetime`, default 7d) that is fixed at issuance — cookie rotation on restore never extends that cap.

Modes (`session.mode`):

- `IP_AND_COOKIE` (default): cookie presented after join **and** IP key must match. Cookie restore is atomic: the presented session is consumed and rotated in one transaction, so a replayed or raced cookie cannot restore twice.
- `COOKIE_ONLY`: cookie only; the IP is not checked (roaming players).
- `IP`: name + IP only, no cookie secret — the weak AuthMe-style mode. It requires `session.allow-ip-only: true`; without it startup warns and downgrades to `IP_AND_COOKIE`. IP matching is `EXACT` or `SUBNET` (`/24` IPv4, `/64` IPv6) via `session.ip-match`.

Safety rules: PREMIUM-classified accounts and Bedrock players never get sessions issued or restored (premium identity is the Mojang handshake's job; Bedrock session IPs are unverified, see spike V8). Sessions are revoked on password change, `/claim` transfer, premium-rename migration, IP change (when `session.revoke-on-ip-change` is true, the default), and by an admin (`/logincore sessions revoke <name>`, permission `logincore.admin`); `/logincore sessions <name>` lists live sessions (ids, IP keys and timestamps — never tokens). At most `session.max-sessions-per-account` (default 3) live sessions are kept per account, evicting the least recent.

**Proxy warning:** do not rely on IP-based sessions behind Velocity/Bungee or similar proxies. The IP key comes from the socket address the server sees today (inheriting the known K-1 defect), so behind a proxy every player may present the proxy's address. login-core is a direct-Paper plugin, not a proxy-network plugin — see `docs/DEVIATIONS.md`.

### Existing legacy accounts

`existing-account-policy` controls a verified premium owner whose username already has an account row but no premium link:

- `REQUIRE_PASSWORD_ONCE` (default): the owner must complete one `/login` with their existing password; login-core saves the link only after that succeeds.
- `DENY`: reject the verified premium login until an administrator resolves the account.

Newly encountered premium identities are registered locally in `plugins/LoginCore/logincore.db` and auto-logged-in using an automatically generated password the player does not know. If Mojang verification is unavailable they have no password fallback, and administrators must resolve the account locally — use `/logincore reset <name>` (permission `logincore.admin`): it deletes every row bound to that name in one transaction, revokes live sessions, logs out and kicks an online target, and writes an audit entry, so the player can reconnect and register again. Reset each known name: evicted archives recorded under a different old name survive a single-name reset (they are that other account's recovery path) and expire on their TTL, so repeat the reset for each name the account is known under. Manual database editing (only with a backup) remains a last resort.

## Commands & Permissions

Only `/logincore` is gated by `logincore.admin` (default: operators); `/login`, `/register`, `/logout`, `/changepassword` and `/claim` have no permission gate in `plugin.yml`.

| Command | Permission | Description |
|---|---|---|
| `/logincore status [name]` | `logincore.admin` (default: op) | login-core administration; show status, optionally for one player |
| `/logincore sessions <name>` | `logincore.admin` (default: op) | List live persistent sessions for an account (no tokens) |
| `/logincore sessions revoke <name>` | `logincore.admin` (default: op) | Revoke all persistent sessions for an account |
| `/logincore reload` | `logincore.admin` (default: op) | Re-read config.yml and swap reloadable settings (refuses restart-only changes) |
| `/logincore reset <name>` | `logincore.admin` (default: op) | Delete every row bound to `<name>` (account, link, classification, identity, restore tokens, same-name evicted archives; live sessions revoked) so the player can register again — reset each known name separately |
| `/logincore status json` | `logincore.admin` (default: op) | Single-line JSON status with counts only (no names/IPs/tokens) |
| `/login <password>` | — | Log in to an offline account |
| `/register <password> <password>` | — | Register an offline account |
| `/changepassword <old> <new>` | — | Change your offline account password |
| `/claim <old-username> <password>` | — | Move your offline account and data to your current (new) username |
| `/logout` | — | Log out; revokes your persistent sessions |

Tab completion for `/logincore` offers `status`, `sessions`, `reload` and `reset` as the first argument and, after them, online player names (`status` also offers `json`). Admin actions (session revoke, reload success/refusals, account reset) are appended to `plugins/LoginCore/admin-audit.log` (actor, action, target name, outcome, timestamp — no IPs or tokens); the file is unbounded and is the operator's to rotate. Audit failures only log a warning and never break the command.

login-core stores links, classifications and account state in `plugins/LoginCore/logincore.db`. Exemptions and the grandfather bypass are gone: there is no exemption command, table, or report field.

## Building from Source

Requires JDK 25 (locally under `C:\Tools\Java`, Zulu 25 on Windows; CI installs Temurin 25). If no JDK 25 is installed, the foojay toolchain resolver in `settings.gradle.kts` auto-provisions one on first build. See [CONTRIBUTING.md](CONTRIBUTING.md) for lanes and limitations.

```powershell
.\gradlew.bat build        # check (encoding + tests) plus the plugin jar
.\gradlew.bat test         # JUnit 6.1.3 tests only
.\gradlew.bat check        # includes the checkSourceEncoding UTF-8 guard
.\gradlew.bat runServer    # local Paper 26.3 test server (not CI)
.\gradlew.bat runServer264 # local Paper 26.4 test server (not CI)
.\gradlew.bat runServer2641 # local Paper 26.4.1 test server (not CI)
```

On Linux/macOS use `./gradlew build` / `./gradlew test` / `./gradlew check` etc. The jar is written to `build/libs/login-core-<version>.jar` (`<version>` from `gradle.properties`); nothing is shaded (SQLite arrives via `plugin.yml libraries:`). `check` and `jar` (the shipped artifact; there is no `shadowJar`) depend on `checkSourceEncoding`, which fails the build if any main/test source or resource file is not valid UTF-8 or contains the replacement character. The `runServer` (26.3), `runServer264` (26.4) and `runServer2641` (26.4.1) tasks start local/dev test servers only — they are not CI and are not Paper 1.21.11 end-to-end proof. The automated suite covers the decision engine, Mojang lookup/session parsing, cache/rate-budget behavior, and SQLite persistence.

## Documentation

Project documentation lives in place under [`docs/`](docs/): [DEVIATIONS.md](docs/DEVIATIONS.md), [SPIKE_RESULTS.md](docs/SPIKE_RESULTS.md), the `docs/adr/` decision records, and the issue/plan/report records under `docs/issues/`, `docs/plans/` and `docs/reports/`. See also [CONTRIBUTING.md](CONTRIBUTING.md), [SECURITY.md](SECURITY.md), [CHANGELOG.md](CHANGELOG.md) and [CREDITS.md](CREDITS.md).

Project layout:

- `src/main/java/com/hizeric/logincore/` — `LoginCore` plus the `auth`, `bedrock`, `command`, `config`, `decision`, `events`, `handshake`, `logging`, `mojang`, `pearls`, `session` and `storage` packages.
- `src/main/resources/` — `plugin.yml` and `config.yml`.
- `src/test/java/` — JUnit 6.1.3 tests (MockBukkit v26.3) for the decision engine, Mojang lookup/session parsing, cache/rate-budget behaviour and SQLite persistence.
- `docs/` — project notes and the `adr/`, `issues/`, `plans/` and `reports/` subdirectories.
- `gradle/` — Gradle wrapper; root build files (`build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradlew` / `gradlew.bat`), `LICENSE`, `NOTICE`, `CREDITS.md` and the historical `PLAN.md`.

## Compatibility

- **Minecraft / Paper:** Paper 1.21.11+ (`api-version: '1.21.11'` in `plugin.yml`). The shipped plugin compiles against the Paper 1.21.11 floor; the test lane compiles and runs against Paper 26.3 with MockBukkit v26.3.
- **Java:** a Java 25 runtime is required (JDK 25 toolchain, no release flag, so the jar emits Java 25 bytecode).
- **PacketEvents:** genuinely optional (`softdepend: [packetevents]`). It is used only for the reflective premium handshake; password login/registration works without it. PacketEvents 2.15.0 is the tested version; the descriptor enforces no version floor (`softdepend` carries no version constraint), so pin PacketEvents yourself. The premium handshake speaks the pre-26.4 RSA flow and the 26.4/26.4.1 (778/779) X25519 flow; mixed client/server protocol versions (for example through ViaVersion) are refused with a clear kick because the 26.4 key derivation mixes in each side's protocol version.
- **SQLite:** storage is SQLite via the `plugin.yml` `libraries:` entry (`org.xerial:sqlite-jdbc:3.54.1.0` as committed); the driver is not shaded or relocated, and Paper downloads it (and its natives) at runtime.

### Known limitations

Automated verification for the hardening pass is recorded in [docs/reports/2026-11-27-hardening-verification.md](./docs/reports/2026-11-27-hardening-verification.md). The **premium-client handshake was verified live on the Leaf 26.3 dev lane** (see [docs/DEVIATIONS.md](./docs/DEVIATIONS.md)); **live Paper 1.21.11 end-to-end testing remains unverified** (no local 1.21.11 server; the floating 26.3 `runServer` / 26.4 `runServer264` / 26.4.1 `runServer2641` lanes are local/dev test servers only). PacketEvents **2.15.0 is the tested version; `plugin.yml` enforces no version floor** (`softdepend` has no version mechanism) — pin PacketEvents 2.15.0 yourself. Server baselines: compile floor is the timestamped `paperApiVersion=1.21.11-R0.1-20260511.115010-91` and the test lane is `paperTestApiVersion=26.3.build.273-stable` (both in `gradle.properties`), while the local `runServer` (26.3) / `runServer264` (26.4) / `runServer2641` (26.4.1) lanes float to the latest patch build of their Minecraft version at download time and are not pinned; the jar's `MANIFEST.MF` `Git-Sha` attribute stamps the code commit. The fresh-machine JDK 25 toolchain auto-provisions via the foojay resolver plugin in `settings.gradle.kts`. Paper profile propagation and compatibility with UUID-keyed plugins are likewise not covered by automated tests. The **26.4 premium handshake** is covered by unit and integration tests against golden vectors generated from the decompiled vanilla 26.4 classes, and a live 26.4 premium-client join was verified on 2026-12-19 on the `runServer264` lane (qcart's account auto-authenticated, real Mojang UUID logged, classification PREMIUM); the 26.4.1 premium-client join was confirmed by the owner (2026-12-19) and 779 server protocol detection is confirmed on `runServer2641` (both lanes are local/dev only). CI now runs boot-smoke jobs for Paper 26.4 and 26.4.1 (merged 2026-12-18, PR #67) and asserts `Done (` plus `Enabling LoginCore`; local runs confirmed 778/779 boot and enable. Live cracked/mixed-client and 26.3 regression checks with a 778/779 client remain unverified because no such client instances are available. See [docs/SPIKE_RESULTS.md](./docs/SPIKE_RESULTS.md) and [docs/DEVIATIONS.md](./docs/DEVIATIONS.md).

- **Secure (signed) chat and profile UUIDs:** signed chat is bound to the UUID the client authenticated with. If LoginCore assigns a different profile UUID — premium clients with `use-premium-uuid: false`, or premium-launcher clients when PacketEvents verification is unavailable so the join is treated as cracked — Paper can reject the chat-session update ("Chat disabled due to broken chain"); signing clients then cannot chat, and reconnecting does not help in these deterministic cases.
- To align the profile UUID with the authenticated UUID, install PacketEvents (so premium joins verify) and use `use-premium-uuid: true` (the default), noting the offline-UUID player-data orphaning trade-off described under [Premium UUID mode](#premium-uuid-mode) when flipping it.
- `enforce-secure-profile: false` in `server.properties` prevents the related kicks and lets unsigned clients chat, but does not repair a signing client's broken chain.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Dependencies are proposed by Dependabot on a weekly (Monday) cadence for the Gradle and GitHub Actions ecosystems; run the test suite after any bump.

## License

login-core (plugin name `LoginCore`, author hizeric) is licensed under the GNU General Public License v3.0 (GPL-3.0), inherited from AuthMeReloaded. See [LICENSE](./LICENSE) for the full text and [NOTICE](./NOTICE) for provenance; dependency versions and licences are in [CREDITS.md](./CREDITS.md).
