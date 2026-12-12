# Changelog

This file tracks notable changes to **login-core**. This project follows [Keep a Changelog](https://keepachangelog.com/) formatting and [Semantic Versioning](https://semver.org/); pre-1.0 history before the entries below lives in `git log`.

## [1.0.0] - 2026-12-12

First production release: the production-hardening pass (Phases A–E) on top of the AuthMePAL-era code.

### Added

- Standardized GitHub workflows and templates (CI with Ubuntu primary and Windows compat lanes, gated release, Dependabot, dependency review, CodeQL), plus community health files (`SECURITY.md`, this changelog, `CONTRIBUTING.md`). CI now runs on push and pull requests on all branches.
- Bedrock (Geyser + Floodgate) support, **disabled by default** (`bedrock.enabled: false`): Floodgate-verified LOGIN_START bypass gated on exact UUID+prefixed-name match and trusted Geyser addresses, Cumulus register/login forms (unmasked text inputs — see README), `bedrock.auth-mode: PASSWORD` (default) or `TRUSTED` with `linked-only`. The Floodgate/Cumulus seam is reflective (upstream publishes no release `floodgate:api` artifact); every seam failure fails closed. Live Geyser behaviour remains unverified (see `docs/SPIKE_RESULTS.md` V1–V9).
- Persistent sessions ("stay logged in"), **disabled by default** (`session.enabled: false`): hashed cookie (`login_sessions`, schema v7), `IP_AND_COOKIE` / `COOKIE_ONLY` / gated `IP` modes, idle timeout + absolute lifetime, atomic consume-and-rotate restore, revocation on password change, `/claim`, premium rename, IP change, and admin revoke (`/logincore sessions`). PREMIUM-classified accounts and Bedrock players never get sessions.
- AuthMe-style configurability (config version 2): `registration:` (enabled, max-per-ip, reserved require-confirm/allow-unregister), `passwords:` (byte-length bounds, forbidden list, optional full-match regex), `login:` (timeout, max-failures/failure-window, on-max-failures, tempban-duration), `restrictions:` (allow-chat/move/commands, hide-join-quit, hide-chat, allow-teleport-when-unauth; existing teleport keys kept), `backups.keep`, and `messages.language` with `messages/<language>.yml` overrides for the seven kick messages. Shipped defaults preserve the previous behaviour (see Migration notes).
- `/logincore reload`: validates the edited `config.yml` and swaps reloadable settings atomically; refuses the whole reload (listing the changed keys) when a restart-only key changed, and keeps the running settings when the file is invalid.
- `/logincore status json`: single-line JSON status (version, schema version, modes, account/session/online/unauthenticated counts — counts only, no names/IPs/tokens). No telemetry/bStats is included.
- Admin audit log: `admin-audit.log` in the data folder records session revokes and reloads (actor, action, target name, outcome, timestamp; no IPs/tokens), written asynchronously; failures only warn. The file is unbounded — rotate it yourself.

### Changed

- Production fixes (Phase A): worker pool uses `AbortPolicy` (saturated queue rejects `SERVER_BUSY` instead of running BCrypt on the main thread); `/claim` and `/changepassword` share the per-name failure lockout with `/login` (generic claim failure message); the Log4j2 filter masks typed password-command arguments; Java dialogs use `DialogAction.customClick` calling the auth service directly (falling back to command-template dialogs where the callback API cannot be linked); whitelist/ban/full-server rejected joins no longer leave orphan account rows (token-matched deletion).
- README corrected against `plugin.yml`/`config.yml`/the build script: command/permission table, shipped `ENFORCE` default, `runServer`/`runServer264`/`checkSourceEncoding` build tasks, and the project layout (including the `events` package).

### Migration notes (1.0.0)

- **Config (version 1 → 2):** existing `config.yml` files gain the new `registration`/`passwords`/`login`/`backups` sections and the new `restrictions.*` / `messages.language` keys at startup; every existing value is kept. Shipped defaults match the previous hardcoded behaviour (60s login timeout, 5 failures/60s lockout, 6–72 **byte** password bounds, chat/move blocked, teleports cancelled, join/quit broadcast), so no behaviour changes unless you edit the new keys — with two deliberate tightenings/reservations below.
- **Removed key:** the shipped config no longer carries `on-lookup-failure`. UNKNOWN Mojang lookups with no stored link are always denied; a legacy `ALLOW` in an existing config is pruned by ConfigUpdater at startup (deprecated and ignored if ever read).
- **Password tightening:** the shipped `passwords.forbidden` list (`password`, `123456`, `qwerty`, case-insensitive exact match) now refuses those passwords on register/password change, including ones that were previously accepted.
- **Reserved settings:** `registration.require-confirm: true` warns and is ignored (no confirm flow exists); `registration.allow-unregister` is parsed but there is no `/unregister` command in this build; `login.on-max-failures: TEMPBAN` warns and falls back to `KICK` (no ban storage in this build). See `docs/DEVIATIONS.md`.
- **Schema:** v7 adds the `login_sessions` table (a pre-migration backup is taken first and pruned to `backups.keep: 5`). No account/link data changes.
- **Version:** `1.0-SNAPSHOT` → `1.0.0`. The one deliberate `-SNAPSHOT` dependency exception is Paper's own `1.21.11-R0.1-SNAPSHOT` coordinate for the production baseline; PacketEvents remains pinned at release `2.15.0`.
