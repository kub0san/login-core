# Changelog

This file tracks notable changes to **login-core**. This project follows [Keep a Changelog](https://keepachangelog.com/) formatting and [Semantic Versioning](https://semver.org/); pre-1.0 history before the entries below lives in `git log`.

## [Unreleased]

### Added

- Standardized GitHub workflows and templates (CI with Ubuntu primary and Windows compat lanes, gated release, Dependabot, dependency review, CodeQL), plus community health files (`SECURITY.md`, this changelog, `CONTRIBUTING.md`).

### Changed

- README corrected against `plugin.yml`/`config.yml`/the build script: command/permission table, shipped `ENFORCE` default, `runServer`/`runServer264`/`checkSourceEncoding` build tasks, and the project layout (including the `events` package).
