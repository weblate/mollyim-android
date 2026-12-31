# Security Policy

## Reporting a vulnerability

Report suspected security vulnerabilities privately through GitHub Private Vulnerability Reporting:

**<https://github.com/0cwa/collieim-android/security/advisories/new>**

Please do **not** open public GitHub issues, discussions, pull requests, or Matrix messages for suspected security vulnerabilities.

`0cwa/collieim-android` serves as the shared private security reporting hub for the Collie suite, including the public sibling repositories listed in [Related repositories](../README.md#related-repositories):

- [Collie Desktop](https://github.com/0cwa/Collie-Desktop)
- [Collieglot](https://github.com/0cwa/Collieglot)
- [SpeechDog](https://github.com/0cwa/SpeechDog)
- [CollieSocket](https://github.com/0cwa/colliesocket)
- [Collie Pack](https://github.com/0cwa/collie-pack)
- [Collie Whistle](https://github.com/0cwa/collie-whistle)
- [Collie Barkup](https://github.com/0cwa/collie-barkup)
- [Collie Howl](https://github.com/0cwa/collie-howl)
- [Collie Release Engineering](https://github.com/0cwa/collie-release-engineering)

### What to include

- Affected repository, app/component, and edition (for example, Collie Stable or Collie TrailBlazer Beta)
- Exact version, release tag, or commit SHA
- Platform, Android version, and relevant configuration (for example, WebSocket vs. UnifiedPush, proxy, or local backup settings)
- Steps to reproduce or a minimal proof of concept
- Expected versus actual behavior, security impact, and any suggested mitigation

## Upstream issues

Collie builds on Signal and Molly. If you believe an issue originates in upstream Signal or Molly code rather than Collie's changes, you may also report it directly under their respective security policies. If the issue affects Collie's defaults, build, or integrations—or if you are unsure—report it privately here first.

## Supported versions

Security fixes target:

- The latest published **Collie Stable** release on [Releases](https://github.com/0cwa/collieim-android/releases) (also distributed via [repo.collie.im](https://repo.collie.im/) and Obtainium)
- Current `main` and the latest **Collie TrailBlazer Beta** pre-release when a vulnerability affects Beta-gated features

Older releases are not maintained with backports. Please update to the latest release to receive security fixes.

## Source verification

To verify the source commit and provenance of a Collie build, see [docs/security/VERIFY.md](../docs/security/VERIFY.md).
