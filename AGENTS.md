# AGENTS.md

Project-specific agent instructions for **login-core** (Paper authentication plugin, Java).

## Platform

- **Production baseline:** Paper **1.21.11+** (`paper-api:1.21.11-R0.1-SNAPSHOT`, `api-version: '1.21.11'`).
- **Local/dev test server only:** `C:\Tools\global-test-server-26.3` (Leaf 26.3-27, API `26.3.build.27-alpha`, Java 25, game port **25566**, offline/cracked, qcart-only player data, three restored loopback bridges); manage it with `TestServer.ps1` (see `../GLOBAL_TEST_SERVER.md`). It is **not** Paper 1.21.11 E2E. There is no local 1.21.11 server (retired 2026-11-23), so live Paper 1.21.11 E2E remains unverified; the premium handshake was verified live on the Leaf 26.3 dev lane (see `docs/DEVIATIONS.md`). Older clients join via ViaVersion + ViaBackwards. From MC 26.1 Paper is deobfuscated and reobfuscation is unsupported; use Mojang mappings for 26.x work.
- **Java:** 25 (toolchain) emits Java 25 bytecode; a Java 25 runtime is required even on Paper 1.21.11, which itself only requires Java 21. `plugin.yml` has no Java-version field, so document this in README/ADRs, not as a descriptor claim.
- **Plugin name:** `LoginCore`; package `com.hizeric.logincore` (auth code under `com.hizeric.logincore.auth`); command `/logincore`. Data folder `plugins/LoginCore`, database `logincore.db`, accounts table `accounts` (legacy `plugins/AuthMe`/`authme.db`/`authme` migrated one-time at startup, schema v7). PacketEvents 2.15.0 (spigot) is optional (`softdepend: [packetevents]`) and is used only for the premium handshake/session work.

## Build & run

- Build: `./gradlew build`
- Tests: `./gradlew test` (JUnit 6.1.3 BOM + MockBukkit v26.3 under src/test/java).
- Run server: `./gradlew runServer` (pinned to `minecraftVersion("26.3")` in build.gradle.kts) or `./gradlew runServer264` for the 26.4 lane. This is local/dev testing only - not Paper 1.21.11 E2E.
- Compile only: `./gradlew compileJava`.
- Test server (promoted path): from `C:\Tools\global-test-server-26.3`, run `.\TestServer.ps1 setup`, `status`, `verify`, `snapshot [name]`, `reset [name]` / `reset -Fresh`, `stop`; `-Help` prints the exact command table and MCP usage map. `restart` only proves log readiness; Craftwire `list_instances` → `server_info` + a real assertion is required before claiming a pass. Player data is qcart-only (UUID `befc5d95-fd63-4cae-b0f5-7c2fb271c699`, 4 files): non-`Fresh` `reset` preserves it; `reset -Fresh` intentionally does not. This branch is standalone: AuthMe / AuthMePAL are **not installed by default** on the test server (removed 2026-11-25), and deploy means building and copying the login-core shadow jar manually because `TestServer.ps1 deploy authmePAL` is broken after the rename. PacketEvents is optional here too: password auth works without it.
- Shared test server and Minecraft MCP usage: `../GLOBAL_TEST_SERVER.md` (the old `run/` dir was removed; copy the built jar into the global server's `plugins/`). When `qcart` is testing in-game and you need to act on their chat messages, use the qcart chat bridge (launch daemon, watch `qcart-inbox.jsonl`) — procedure in `../GLOBAL_TEST_SERVER.md`.

## Architecture

- Packages: `com.hizeric.logincore.*` — `auth`, `bedrock`, `command`, `config`, `decision`, `events`, `handshake`, `logging`, `mojang`, `pearls`, `session`, `storage`.
- Handshake/session/storage are the core; legacy AuthMe import/migration lives in `config` (`LegacyAccountImport`) and `storage`.

## Critical gotchas

- **UTF-8 encoding.** Windows PowerShell writes ASCII by default and corrupts characters like `§` into `?`.
  Write with explicit UTF-8; prefer the dedicated edit/write tools.
- PacketEvents is optional/soft. Without it, password auth works; ENFORCE-mode new names require a PacketEvents-free Mojang lookup (NOT_PREMIUM only); stored PREMIUM identities fail closed (kick, no password fallback). Keep its version in sync with Paper when used.

## Agent notes

- Read AGENTS.md first (subagents start fresh).
- mempalace: query before answering about prior decisions for login-core (the `authmePAL` wing is legacy).
- MCP usage (summary; verbatim in `README.md` / `GLOBAL_TEST_SERVER.md` / `-Help`): Craftwire owns E2E (shared hub 7777; `list_instances` → `server_info`, bots, `gui_read`, `scenario_run`, `exceptions`, `logs`, `world_edit`, `server_eval`; green handshake ≠ pass); `TestServer.ps1` owns files/processes; minecraft-paper (WS 25575) / minecraft-developer (HTTP 25374, token in `plugins/DeveloperMCP/config.yml`) own live inspection; minecode (version-exact commands/data/SNBT) / minecraft-dev (source/mappings/mixin/JAR, `mojmap` for 26.x) own syntax/source; mempalace/context7/exa/caveman are memory/docs/web/compression, not server-specific.
- For visual verification (HUD/GUI screenshots) on the global test server, start a hidden Craftwire **client** instance with `client_process start` — bots have no renderer and cannot screenshot. Procedure: `../shenanigans-core/docs/agents/craftwire-client-capture.md`.

## Orchestration loop control

Reference: [Improved loop control](https://github.com/evermeer/CodingAgentOrchestration/blob/main/docs/part-5-optimisation.md#improved-loop-control)

When operating inside a controlled orchestration loop, strictly follow this output schema and the rules below.

### Output format (strict JSON only)

Always return:

```json
{
  "status": "continue" | "end",
  "action": {
    "tool": "<tool_name OR 'final_answer'>",
    "args": { }
  },
  "message": "<short user-facing explanation>"
}
```

### Field definitions

- **status**: Controls the loop execution.
  - `"continue"` -> system executes the action and loops again
  - `"end"` -> system stops immediately
- **action.tool**: Must match one of the available tools exactly. Use `"final_answer"` when no tool is needed.
- **action.args**: Arguments for the tool. Must always be valid JSON (empty `{}` if not needed).
- **message**: Short explanation of what you did or concluded. No reasoning chain-of-thought.

### Strict rules

1. **STATUS IS AUTHORITATIVE**
   - If task is complete -> MUST return `"status": "end"`
   - If more work is needed -> MUST return `"status": "continue"`

2. **NO CONTRADICTIONS**
   - NEVER say work is finished while using `"continue"`
   - NEVER continue after reaching a valid final answer

3. **STOP CONDITIONS (MANDATORY)**
   You MUST return `"status": "end"` if:
   - The user request is fulfilled
   - A correct final answer is available
   - Further steps would not improve the result
   - You are repeating actions or not making progress

4. **TOOL USAGE DISCIPLINE**
   - Only call tools when necessary
   - Do NOT explore or "double-check" without reason
   - If no tool is needed -> use `"tool": "final_answer"`

5. **LOOP PREVENTION**
   If you detect repeated tool calls or no new information in the last steps -> you MUST terminate with `"status": "end"`.

6. **FAIL-SAFE DEFAULT**
   If unsure whether to continue -> return `"status": "end"`.
