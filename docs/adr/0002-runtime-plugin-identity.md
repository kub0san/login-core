# 0002 — Runtime plugin identity

- **Status:** accepted (2026-11-26); **superseded 2026-12-09** by the hardening pass — the runtime plugin was renamed to `LoginCore` (`plugins/LoginCore` data folder, `logincore.db`, `accounts` table at schema v5), with one-time automatic migration from the legacy `plugins/AuthMe` layout. See the upgrade notes in `README.md`. The decision text below is kept as history.
- **Related:** `docs/adr/0001-project-structure-and-github.md`

## Context

login-core is a derivative fork of AuthMeReloaded. AuthMe's runtime plugin identity (`name: AuthMe` in `plugin.yml`) drives its data folder (`plugins/AuthMe/authme.db`), its public API singleton (`fr.xephi.authme.api.v3.AuthMeApi.getInstance()`), and the `depend: [AuthMe]` declarations of downstream plugins.

Agent F compatibility audit: renaming the runtime plugin to `login-core` would orphan all existing `plugins/AuthMe` data and break every downstream `depend: [AuthMe]`. The repository, artifact, and development project are consistently `login-core`; only the runtime plugin identity stays `AuthMe` for compatibility.

## Decision

- Keep `plugin.yml` `name: AuthMe` (runtime identity unchanged) so the `plugins/AuthMe` data folder and downstream `depend: [AuthMe]` resolution continue to work (per ADR 0008).
- Rename repository, artifact, group, and development project to `login-core` / `com.hizeric.logincore`.
- Preserve runtime identity and the `authme` database shape; login-core provides its own `com.hizeric.logincore.events.LoginEvent`/`RegisterEvent` for source-level consumers compiled against login-core, but precompiled listeners registered for `fr.xephi.authme.events.*` use a different HandlerList and will NOT receive them. The `AuthMeApi` singleton façade is not provided — login-core handles password auth itself and does not require an AuthMe installation.

## Consequences

- Existing servers upgrading from AuthMe keep their `plugins/AuthMe/authme.db`.
- Downstream plugins depending on `AuthMe` continue to load.
- Downstream plugins compiled against `fr.xephi.authme.api.v3.AuthMeApi` or precompiled `fr.xephi.authme.events.*` listeners will not work with login-core and must be rebuilt against login-core.
- Repository/artifact naming is `login-core`; runtime plugin name remains `AuthMe`. Document this distinction clearly in README.
- If a clean break is ever desired, it requires a separate migration ADR.
