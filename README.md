# login-core

login-core securely verifies Mojang account ownership on offline-mode Paper servers and handles password login/registration itself. Verified premium players are auto-authenticated without a password prompt; cracked-name collisions are blocked, while other cracked accounts use `/register` and `/login`. AuthMe is not required as a separate server plugin.

**Author:** hizeric

## Project Layout

- `src/main/java/` — `com.hizeric.logincore` plus the `auth`, `command`, `decision`,
  `handshake`, `migration`, `mojang`, `session` and `storage` packages.
- `src/main/resources/` — `plugin.yml` and `config.yml`.
- `src/test/java/` — JUnit 5 tests for the decision engine, Mojang lookup/session
  parsing, cache/rate-budget behaviour and SQLite persistence.
- `docs/` — project notes (`DEVIATIONS.md`, `SPIKE_RESULTS.md`) and the `adr/`,
  `agents/` and `superpowers/` subdirectories.
- `gradle/` — Gradle wrapper.
- `.planning/`, `.scratch/` and `.snapshots/` — agent-managed planning, issues/specs
  and local snapshots; gitignored.
- `AuthMeReloaded-ref/` — gitignored, read-only clone of the upstream project used
  as a behavioural reference; no source from it is copied into `src/`.
- Root files — `AGENTS.md` and `GLOSSARY.md` (local-only agent guidance),
  `mempalace.yaml` (local-only memory config), `PLAN.md`, `CREDITS.md`,
  `LICENSE`, `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`,
  `gradlew` / `gradlew.bat`.

## Requirements

- Paper 1.21.11+ and a Java 25 runtime. The jar emits Java 25 bytecode, so Java 25 is required even on Paper 1.21.11 (which on its own would allow Java 21). `plugin.yml` has no Java-version field; the requirement is documented here and in the ADRs.
- PacketEvents 2.15.0 is optional (`softdepend: [packetevents]`). Password login/registration works without it; only the premium-client handshake needs it.
- `online-mode=false` in `server.properties`
- Existing AuthMe SQLite `authme` rows are migrated into the `accounts` table and read for password verification; Argon2 hashes are rejected with a reset-password message

login-core is for a direct Paper server, not a proxy network. An offline-mode server accepts unverified names for accounts that are not linked to premium identities; restrict network access appropriately and do not expose an offline-mode backend to untrusted clients.

## Install and configure

1. Back up the server and any existing `plugins/LoginCore` data (and legacy `plugins/AuthMe` data, if present).
2. Remove any old jar and place `login-core-1.0-SNAPSHOT.jar` in the server's `plugins` directory. AuthMe does not need to be installed. Install PacketEvents 2.15.0 only if you want automatic premium handshakes.
3. Set `online-mode=false`.
4. Start the server once to create `plugins/LoginCore/config.yml`. Very old dev installs that still have `data.db` (plus `-wal`/`-shm` siblings) must rename those files to `authme.db` in the legacy `plugins/AuthMe` folder before the first start; from there the one-time migrations below take over automatically. The database file is `logincore.db`.
5. Start with `mode: SHADOW` and review the server log before enabling enforcement. SHADOW performs name lookups and logs decisions but does not start the premium handshake or block the login.
6. After checking the intended behavior, change `mode` to `ENFORCE` and restart.

The runtime plugin name is `LoginCore` (see ADR 0002/0008 supersession notes), so this build uses the `plugins/LoginCore` data folder and `logincore.db`. Legacy AuthMe `premiumUUID` identities are imported once at startup into the classification/link tables; conflicts are skipped and reported, never overwritten. See [docs/DEVIATIONS.md](./docs/DEVIATIONS.md).

### Upgrading from the AuthMe-named build

On the first start, login-core performs these one-time migrations automatically (back up first; files whose target already exists are never overwritten, so an interrupted migration can simply be retried):

1. **Data folder:** files are moved from `plugins/AuthMe` into `plugins/LoginCore`, including `config.yml` and the `migration/` folder.
2. **Database file:** `authme.db` is renamed to `logincore.db`, together with its `-wal`/`-shm` siblings.
3. **Accounts table:** at schema v5 the legacy `authme` table is renamed to `accounts` (columns unchanged), after the existing pre-migration database backup is taken.

A legacy AuthMe-shaped `config.yml` carried over by the folder move is converted in place (original saved as `config.yml.legacy-<timestamp>`), and a legacy SQLite database named by its `DataSource` settings is imported as `logincore.db` if none exists yet. Previous `AuthMePAL` configuration (the `plugins/AuthMePAL` folder) is not automatically imported.

Breaking change: downstream plugins that declared `depend: [AuthMe]` no longer resolve against this build — update the dependency to `LoginCore`. login-core provides no `AuthMeApi` façade and no binary compatibility with `fr.xephi.authme.events.*`; plugins using the AuthMe API or events must be rebuilt against login-core. `com.hizeric.logincore.events.LoginEvent` fires after successful password login and premium auto-login; `RegisterEvent` fires after `/register` and premium auto-registration.

The generated config controls Mojang lookup endpoints, lookup-failure behavior, existing-account policy, throttles, premium UUID mode, timeouts, and kick messages (`name-reserved`, `verify-failed`, `lookup-unavailable`, `account-conflict`, `rename-conflict`, `throttled`). `rename-conflict` tells a renamed premium player that their UUID is linked under another name and that an administrator must resolve it when automatic premium-rename migration does not apply (for example, when `migration-enabled` is off). Skin forwarding is intentionally not provided; use a dedicated skin-restoration plugin.

### Premium UUID mode

`use-premium-uuid` defaults to `true`. Successfully verified premium players use their Mojang UUID; cracked logins use the stable offline identity below (initially Paper's offline UUID). This does not migrate existing player data between a premium player's Mojang UUID and offline UUID: inventories and other plugin state stored under the other UUID may appear missing. Back up the server and plan any needed data conversion before deployment.

### Stable offline UUIDs (`stable-offline-uuid`, default true)

An offline player's first Paper-generated offline UUID is recorded as their persistent identity (`offline_player_identities`, schema v6), so existing player data is preserved with no file migration. If a cracked player changes username, they join under the new name (with a temporary UUID and pre-auth restrictions), run `/claim <old-username> <password>` to prove ownership of the old account, and reconnect; the account and stable UUID transfer in one transaction, so the reconnect loads their original inventory, position, advancements, and UUID-keyed plugin data. The old name stops resolving to that identity. Verified premium players with `use-premium-uuid: true` are unaffected (Mojang UUID wins); premium players with it `false` resolve through the same offline identity. No automatic merging between premium and offline identities is performed.

Without PacketEvents there is no premium-client handshake: stored PREMIUM identities fail closed (the player is kicked, with no password fallback). In ENFORCE mode a new, unclassified name can only be registered after a PacketEvents-free Mojang lookup returns NOT_PREMIUM; a premium or unavailable lookup is refused.

### Existing legacy accounts

`existing-account-policy` controls a verified premium owner whose username already has an account row but no premium link:

- `REQUIRE_PASSWORD_ONCE` (default): the owner must complete one `/login` with their existing password; login-core saves the link only after that succeeds.
- `DENY`: reject the verified premium login until an administrator resolves the account.

Newly encountered premium identities are registered locally in `plugins/LoginCore/logincore.db` and auto-logged-in using an automatically generated password the player does not know. If Mojang verification is unavailable they have no password fallback, and administrators must resolve the account locally — for example, by editing the database only with a backup, or by removing the account row and letting the player re-register through the supported flow where applicable.

## Administration

All commands require `logincore.admin` (default: operators). The command is `/logincore`; tab completion is available for subcommands, options, and online player names.

```text
/logincore status [name]
/logincore migrate audit
/logincore migrate classify
```

`migrate audit` checks registered names from the local `accounts` table and writes a CSV under `plugins/LoginCore/migration/`; `migrate classify` applies legacy classification from existing links. Neither command writes an exemption, and actual migration of player UUID-keyed server data is not performed. Review the audit and keep a backup before using either command.

login-core stores links, classifications and account state in `plugins/LoginCore/logincore.db`. Exemptions and the grandfather bypass are gone: there is no exemption command, table, or report field.

## Build and tests

```powershell
.\gradlew.bat test
.\gradlew.bat build
```

The built plugin jar is in `build/libs/`. The automated suite covers the decision engine, Mojang lookup/session parsing, cache/rate-budget behavior, and SQLite persistence.

## Verification limits

Automated verification for the hardening pass is recorded in [docs/reports/2026-11-27-hardening-verification.md](./docs/reports/2026-11-27-hardening-verification.md). A **live premium-client handshake is unverified** (no premium account available), and **live Paper 1.21.11 end-to-end testing is unverified** (no local 1.21.11 server; the pinned 26.3 `runServer` / 26.4 `runServer264` lanes are local/dev test servers only). Paper profile propagation and compatibility with UUID-keyed plugins are likewise not covered by automated tests. See [docs/SPIKE_RESULTS.md](./docs/SPIKE_RESULTS.md) and [docs/DEVIATIONS.md](./docs/DEVIATIONS.md).

## Credits

login-core's login flow design was adapted from [FastLogin](https://github.com/games647/FastLogin) (MIT) and [AuthMeReloaded](https://github.com/AuthMe/AuthMeReloaded) (GPL-3.0), implemented against Mojang's public session protocol. The GPL-3.0 licence is inherited from AuthMeReloaded; upstream provenance and any vendored files are recorded in [NOTICE](./NOTICE). Dependency versions and licences are in [CREDITS.md](./CREDITS.md).

## License

login-core (plugin name `LoginCore`) is licensed under the GNU General Public License v3.0 (GPL-3.0), inherited from AuthMeReloaded. See [LICENSE](./LICENSE) for the full text and [NOTICE](./NOTICE) for provenance.
