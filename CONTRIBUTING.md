# Contributing to login-core

## Build setup

- **JDK 25** is required to build and at runtime. Locally, Zulu 25 is installed under `C:\Tools\Java`; CI uses Temurin 25. If no JDK 25 is installed, the foojay toolchain resolver in `settings.gradle.kts` auto-provisions one on first build. The toolchain sets no release flag, so the jar emits Java 25 bytecode and needs a Java 25 runtime even on Paper 1.21.11.
- Build and test with the Gradle wrapper from the repository root:

```powershell
.\gradlew.bat build
.\gradlew.bat test
.\gradlew.bat check
```

`build` depends on `jar` and `check`; the jar (nothing is shaded — SQLite arrives via `plugin.yml libraries:`) is written to `build/libs/login-core-<version>.jar` (`<version>` from `gradle.properties`, `login-core` from `rootProject.name` in `settings.gradle.kts`). `check` and `jar` also run the `checkSourceEncoding` guard (every main/test source and resource file must be valid UTF-8 or the build fails), so keep sources UTF-8. The jar's `MANIFEST.MF` carries a `Git-Sha` attribute with the HEAD commit (`unknown` outside a git checkout), so a deployed jar can be matched to its source commit.

## Test lanes

- Unit tests use JUnit 6.1.3 with MockBukkit (`mockbukkit-v26.3`) and run via `./gradlew test`. The shipped plugin compiles against the Paper 1.21.11 floor (the timestamped `paperApiVersion` pin in `gradle.properties`); the test classpath compiles and runs against Paper 26.3 paired with `mockbukkit-v26.3`. There is deliberately no Paper 1.21.11 boot lane in CI (no local 1.21.11 server exists; see README "Known limitations") — a 1.21.11-only regression can pass CI and break production, so treat floor-API changes (newer-API-only classes/methods) with care.
- CI runs `./gradlew build` on Ubuntu as the primary job, plus a `windows-compat` job on `windows-latest` that runs the test suite only. The Windows lane proves that the test-runtime SQLite driver (`testRuntimeOnly org.xerial:sqlite-jdbc`) loads and that `Storage` initializes fresh temp databases **on Windows**; it does **not** prove Paper's `libraries:` download/resolution or plugin enable on a clean Windows Paper server.
- The `runServer` (Paper 26.3) and `runServer264` (Paper 26.4) tasks start local/dev smoke-test servers only — they are **not CI** and are not Paper 1.21.11 end-to-end proof.

## Dependency coordinates (known limitations)

- Compile classpath: `paper-api:1.21.11-R0.1-20260511.115010-91` (the exact timestamped `paperApiVersion` pin in `gradle.properties`; bump it by re-reading that file's comment). Test classpath: `paper-api:26.3.build.273-stable` paired with `mockbukkit-v26.3`. The local `runServer`/`runServer264` lanes float to the latest patch build of 26.3/26.4 at download time and are not pinned — they are dev smoke servers, not baselines.
- SQLite is **not shaded**: `plugin.yml` declares it under `libraries:` so Paper downloads the driver and natives. The version is single-sourced as `sqliteVersion` in `gradle.properties` (`${sqliteVersion}` in `plugin.yml` is expanded into the jar by `processResources`; the same property drives `testRuntimeOnly`). Never relocate `org.sqlite` (its JNI natives load by class name).

## Dependency updates

Dependabot is configured in `.github/dependabot.yml` (Gradle and GitHub Actions ecosystems, weekly on Mondays, minor/patch updates grouped). Prefer letting Dependabot open the update PRs; bump the paired test coordinates above in the same change. Action updates keep the SHA pins in the workflows' `# vX.Y.Z` comments in sync.

## Pull requests

- Keep changes scoped; update docs (especially command/permission tables and the shipped `config.yml` defaults) when behavior changes.
- Run `./gradlew build` locally and note the result in the PR.
