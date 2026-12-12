# Contributing to login-core

## Build setup

- **JDK 25** is required to build and at runtime. Locally, Zulu 25 is installed under `C:\Tools\Java`; CI uses Temurin 25. The toolchain sets no release flag, so the jar emits Java 25 bytecode and needs a Java 25 runtime even on Paper 1.21.11.
- Build and test with the Gradle wrapper from the repository root:

```powershell
.\gradlew.bat build
.\gradlew.bat test
.\gradlew.bat check
```

`build` depends on `jar` and `check`; the jar (nothing is shaded — SQLite arrives via `plugin.yml libraries:`) is written to `build/libs/login-core-<version>.jar` (`<version>` from `gradle.properties`, `login-core` from `rootProject.name` in `settings.gradle.kts`). `check` also runs the `checkSourceEncoding` guard (every main/test source and resource file must be valid UTF-8), so keep sources UTF-8.

## Test lanes

- Unit tests use JUnit 5 with MockBukkit (`mockbukkit-v26.3`) and run via `./gradlew test`. The shipped plugin compiles against the Paper 1.21.11 floor (`paper-api:1.21.11-R0.1-SNAPSHOT`); the test classpath compiles and runs against Paper 26.3 paired with `mockbukkit-v26.3`.
- CI runs `./gradlew build` on Ubuntu as the primary job, plus a `windows-compat` job on `windows-latest` that runs the test suite only. The Windows lane proves that the test-runtime SQLite driver (`testRuntimeOnly org.xerial:sqlite-jdbc`) loads and that `Storage` initializes fresh temp databases **on Windows**; it does **not** prove Paper's `libraries:` download/resolution or plugin enable on a clean Windows Paper server.
- The `runServer` (Paper 26.3) and `runServer264` (Paper 26.4) tasks start local/dev smoke-test servers only — they are **not CI** and are not Paper 1.21.11 end-to-end proof.

## Dependency coordinates (known limitations)

- Compile classpath: `paper-api:1.21.11-R0.1-SNAPSHOT`. Test classpath: `paper-api:26.3.build.200-stable` paired with `mockbukkit-v26.3`. These snapshot/stable coordinates must be bumped together when either changes.
- SQLite is **not shaded**: `plugin.yml` declares it under `libraries:` (`org.xerial:sqlite-jdbc:3.54.1.0` as committed) so Paper downloads the driver and natives, and the same version string is duplicated as `testRuntimeOnly` in `build.gradle.kts`. That duplication is Dependabot-invisible drift — documented here, not fixed by tooling — so bump both strings together manually. Never relocate `org.sqlite` (its JNI natives load by class name).

## Dependency updates

Dependabot is configured in `.github/dependabot.yml` (Gradle and GitHub Actions ecosystems, weekly on Mondays, minor/patch updates grouped). Prefer letting Dependabot open the update PRs; bump the paired test coordinates above (and the duplicated SQLite version string) in the same change.

## Pull requests

- Keep changes scoped; update docs (especially command/permission tables and the shipped `config.yml` defaults) when behavior changes.
- Run `./gradlew build` locally and note the result in the PR.
