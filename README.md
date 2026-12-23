# Collie - The Signal Fork

<p align="center">
  <img src="docs/assets/collie-icon.svg" alt="Collie icon" width="240">
</p>

<p align="center">
  <a href="https://collie.im/obtainium/"><img src="docs/assets/badge_obtainium.png" alt="Get it on Obtainium" height="80"></a> <a href="https://repo.collie.im/" title="Our custom F-Droid repository"><img src="docs/assets/badge_fdroid.svg" alt="Our F-Droid repository" height="80"></a> <a href="https://liberapay.com/Collie/">
  <img src="https://raw.githubusercontent.com/aha999/DonateButtons/master/LiberaPay.png" alt="Donate via Liberapay" height="80">
</a>
</p>

<p align="center">
<a href="https://matrix.to/#/#collieim:worldethicaldataforum.org">
  <img height="50" alt="matrix-banner" src="docs/assets/collie-matrix-invite.svg">
</a>
</p>

<p align="center">
  <a href="https://github.com/0cwa/collieim-android/releases/latest"><img src="https://img.shields.io/github/downloads/0cwa/collieim-android/total?style=flat&amp;label=release%20downloads&amp;color=687E59&amp;labelColor=5A4033" alt="Total release asset downloads"></a>
  <a href="https://github.com/0cwa/collieim-android/releases/tag/v8.35.1-1-rc1"><img src="https://img.shields.io/badge/Android-8.1%2B-2F4F3A?style=flat&amp;labelColor=5A4033" alt="Android 8.1 or newer"></a>
  <a href="https://github.com/0cwa/collieim-android/blob/main/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--only-687E59?style=flat&amp;labelColor=5A4033" alt="AGPL 3.0 only"></a>
  <a href="https://hosted.weblate.org/engage/collie-im/?utm_source=widget"><img src="https://hosted.weblate.org/widget/collie-im/svg-badge.svg" alt="Translation status"></a>
</p>

Welcome!  Collie is an independent Android messenger built on [Signal](https://signal.org/) and [Molly](https://molly.im/). It uses the Signal network for private messages and calls, with Molly's protections for data stored on your device.  [We contribute](https://github.com/mollyim/mollyim-android/pull/852) [back upstream](https://github.com/mollyim/mollyim-android/pull/853).

<b>🌟 Stars! 🧡</b>

<a href="https://www.star-history.com/?repos=0cwa%2Fcollieim-android&type=date&releases=&legend=bottom-right">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=0cwa/collieim-android&type=date&theme=dark&legend=bottom-right" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=0cwa/collieim-android&type=date&legend=bottom-right" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=0cwa/collieim-android&type=date&legend=bottom-right" width="600" />
 </picture>
</a>

Collie builds on the work of [Molly](https://github.com/mollyim-android), supporting newer Signal releases, and develops new functionality independently.

## Download

Use the Obtainium link above to stay updated.  Our apk `collie.apk` is on the [Releases page](https://github.com/0cwa/collieim-android/releases)  The Stable APKs (`collie.apk` and the older profile filenames) contain the same FOSS app with package `im.collie.app`; the older names remain for existing Obtainium filters. Stable can be installed alongside Signal or Molly. A separately named Beta APK uses the TrailBlazer package described in [the update profiles](docs/APP-UPDATES.md#product-identities).  Our custom F-Droid repository, [repo.collie.im](https://repo.collie.im/), distributes the signed Collie and Collie TrailBlazer APKs in one feed. Add it from there by link, F-Droid link or QR code.

In current direct APK releases, **Settings → App updates** checks for recommended releases using Collie's signed repository through your configured app connection and notifies you when a newer compatible release is available. The published `v8.35.1-3-rc2` APK uses the legacy updater instead of these signed-repository checks; use Obtainium or F-Droid to update that release. Opening the official release page uses your browser and its connection settings; you choose when to download and install. See [how update checks are verified](docs/APP-UPDATES.md).

_[Throw the dog a bone? 🐶🦴](https://liberapay.com/Collie)_ - It helps me speed up development - I want to work on a desktop client too.

## Features

The releases retain Signal's messaging and calling features and Molly's additions, including:

- Passphrase encryption for the local message database and automatic locking.
- Clearing sensitive data from memory and the option to disable debug logging.
- Blocking messages and calls from unknown contacts.
- Scheduled local backups.
- Proxy and Tor support.
- WebSocket and [UnifiedPush](#free-and-open-source) notifications as alternatives to Google's push service, with encrypted push for linked Android devices.
- Opt-in controls that require your current PIN to change recovery PIN settings and phone authentication to access or rotate your backup recovery key.
- Color palettes, Pure black, and outgoing bubble colors that follow your palette or photo wallpaper.
- Your phone number hidden on the Settings screen until you tap it, and a confirmation when you change Privacy settings so that everyone can see or find it.
- A Links tab that lists a chat's shared links even when previews are off.
- A setup checklist, delivery alerts, and an offline release history under **Settings → Collie** and **Settings → Help**.

> [!CAUTION]
> ***If you use legacy UnifiedPush enrollment with MollySocket, only do so with a server you entrust your entire account and all the metadata of your account.*** (I found, reported, and verified this new major security risk to the Mollysocket developer - more details will be disclosed at a later date.)

### TrailBlazer Beta

Try these features in [Collie TrailBlazer](https://github.com/0cwa/collieim-android/releases/tag/trailblazer-v8.39.5-1-beta1).

- Translate incoming messages offline with Collieglot.
- Sort chats into tabs with your own rules, and filter messages that contain words you choose.
- Remove selected local attachments while keeping their messages.
- Choose whose group additions Collie accepts automatically.

## Free and open source

Collie is free and open-source software. Optional FCM notifications use an open-source client and Google's FCM service; WebSocket and [UnifiedPush](https://unifiedpush.org/) are alternatives.

UnifiedPush lets you choose a notification provider. With a compatible Collie Pack relay, you can pair by scanning a QR code and receive encrypted push on linked Android devices. Existing [MollySocket](https://github.com/mollyim/mollysocket) setups can keep using their current relay. Android battery restrictions can affect notification delivery. [See what shipped in Stable 8.36.3-3](https://github.com/0cwa/collieim-android/releases/tag/v8.36.3-3).

## Compatibility with Signal

Collie connects to Signal's servers and can communicate with Signal contacts. You can install Collie alongside Signal or Molly.

To use the same Signal account in two apps, one must be linked as a secondary device. Registering the same phone number independently in a second app will disconnect the first. You can also use separate numbers for separate accounts.

Signal's [Terms and Privacy Policy](https://signal.org/legal/) apply when using its service.

## Security
Collie's native libraries (including libringrtc and libsignal) combine Signal sources, all of Molly's proxy protections, plus Collie adaptations. [Release-engineering PR #17 documents their origins and testing.](https://github.com/0cwa/collie-release-engineering/pull/17)
See the [source verification guide](docs/security/VERIFY.md) to verify the source used for a build.

## Backups

Collie supports local Signal-format backups. Restoring a backup requires an app version that supports the version of the backup being imported.

Uploading encrypted on-device backups to a paired Collie Pack server is planned for a future TrailBlazer Beta. [Follow the remote backup work](https://github.com/0cwa/collieim-android/pull/318).

## Feedback

<p align="left">
  <a href="https://github.com/0cwa/collieim-android/commits/main/"><img src="https://img.shields.io/github/last-commit/0cwa/collieim-android?style=flat&amp;labelColor=5A4033&amp;label=last%20commit" alt="Last commit on main"></a>
  <a href="https://github.com/0cwa/collieim-android/issues"><img src="https://img.shields.io/github/issues/0cwa/collieim-android?style=flat&amp;labelColor=5A4033&amp;label=issues" alt="Open GitHub issues"></a>
  <a href="https://github.com/0cwa/collieim-android/pulls"><img src="https://img.shields.io/github/issues-pr/0cwa/collieim-android?style=flat&amp;labelColor=5A4033&amp;label=PRs" alt="Open pull requests"></a>
  <a href="https://github.com/0cwa/collieim-android/security/advisories/new"><img src="https://img.shields.io/badge/security-report%20privately-687E59?style=flat&amp;labelColor=5A4033" alt="Report vulnerabilities privately"></a>
</p>

[Report bugs or suggest changes](https://github.com/0cwa/collieim-android/issues) in this repository.

## Contributing

Fork pull requests are welcome. The [contributor guide](.github/CONTRIBUTING.md) covers local setup, builds, and submitting a pull request.

### Translations

Help translate Collie's strings on [Collie IM on Hosted Weblate](https://hosted.weblate.org/engage/collie-im/). Shared upstream Molly strings still come from Molly's translations.

### Related repositories

- [Collie Desktop](https://github.com/0cwa/Collie-Desktop) — Desktop messenger client for Windows, macOS, and Linux
- [Collieglot](https://github.com/0cwa/Collieglot) — On-device offline translation for Android
- [SpeechDog](https://github.com/0cwa/SpeechDog) — On-device offline speech-to-text and voice-note transcription for Android
- [CollieSocket](https://github.com/0cwa/colliesocket) — UnifiedPush notification bridge for Collie and Molly
- [Collie Pack](https://github.com/0cwa/collie-pack) — Self-hosted UnifiedPush and Mollysocket bundle
- [Collie Whistle](https://github.com/0cwa/collie-whistle) — Self-hosted ntfy-compatible UnifiedPush server
- [Collie Barkup](https://github.com/0cwa/collie-barkup) — Encrypted V2 backup sidecar and wire contract
- [Collie Howl](https://github.com/0cwa/collie-howl) — Encrypted debug-log drop box and wire contract
- [Collie Release Engineering](https://github.com/0cwa/collie-release-engineering) — Public source reconstruction and release engineering

## License

Licensed under the GNU Affero General Public License, version 3 only ([AGPL-3.0-only](LICENSE)). See [LEGAL.md](docs/LEGAL.md) for legal and copyright information.

## Acknowledgements

Collie is independent of Signal and Molly and builds on the work of their contributors.
