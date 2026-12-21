# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

### Changed

- Skills: `build()` now fails when resources are turned off, because skills are served as resources.

### Added

- Extensions: `ServerExtension.requiresResources()`.

### Fixed

- Skills: a server with an empty skills catalog now advertises the `resources` capability.
