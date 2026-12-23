# collie.im website

The homepage and Obtainium handoff live in this folder.
[`tooling/site/build.py`](../../tooling/site/build.py) builds them and the
[reviewed patch and release pages](../../tooling/site/receipt/README.md).
[Website CI](../../.github/workflows/site.yml) deploys the result to GitHub Pages
at https://collie.im.

## Build and preview locally

```sh
python3 tooling/site/build.py --out /path/to/out              # uses the latest GitHub release
python3 tooling/site/build.py --out /path/to/out --tag v8.35.1-3-rc2 --roadmap-json /path/to/discussions.json  # offline
cd /path/to/out && python3 -m http.server 8000
```

The build copies this folder (except Markdown files), fills release, roadmap,
donation and handoff placeholders, and fails if a placeholder or a local file is
missing. The patch and release pages use the committed reviewed source receipt. No Python packages are needed.

The output directory is replaced on each build, so use a disposable location.
Inside this checkout, only `_site`, `build`, and their subdirectories are allowed;
external output directories such as `/tmp/collie-site` are also supported. The
builder rejects the website source, its parents and descendants, and other
checkout paths before removing or copying files. Both the requested path and its
symlink-resolved destination must pass these checks.

## When it deploys

- Every push to `main` that changes `docs/site/`, `tooling/site/` or the workflow.
- Daily at 06:17 UTC, so the "Latest release" line follows new releases.
- By hand: Actions → Website → Run workflow.

Pull requests only build. The APK button always points at
`releases/latest/download/collie.apk`, so it never lags behind a release.

## One-time setup (repository owner)

1. DNS for `collie.im`: apex `A` records `185.199.108.153`, `185.199.109.153`,
   `185.199.110.153`, `185.199.111.153`; apex `AAAA` records `2606:50c0:8000::153`,
   `2606:50c0:8001::153`, `2606:50c0:8002::153`, `2606:50c0:8003::153`;
   `www` `CNAME` `0cwa.github.io`.
2. Pages: Settings → Pages → Source "GitHub Actions", custom domain `collie.im`,
   then tick "Enforce HTTPS" once the certificate is issued.

## Design

Palette roles, fonts and responsive styling are defined in
[`assets/site.css`](assets/site.css). Dark mode follows the visitor's system setting.

## Assets and where they come from

| File | Source |
|---|---|
| `assets/fonts/manrope.ttf`, `sora.ttf` and their `OFL.txt` | google/fonts at commit `b31870aff700ab7a1d74fa0c6887d95beb9e0037`, the same files repo.collie.im pins |
| `assets/collie-icon.svg`, `collie-foreground.svg` | `docs/assets/` unchanged |
| `assets/og.png` | `docs/assets/collie-feature-graphic.svg` rendered at 1200 px wide with `rsvg-convert` |
| `assets/screens/conversation.webp` | Native API35 offline demo with fictional Alex/fourteen-message ongoing thread, now Fastlane 1.png; 1080×2160 resized to 540×1080 with `cwebp -q 82`; [capture provenance](https://github.com/0cwa/collieim-android/blob/bb234a79e905d0b513ea6a693de3aaa685b0e1a0/docs/screenshots/pr-95/conversation-capture.md) |
| `assets/screens/encryption.webp` | Original corrected 1080×2400 API35 capture in immutable `555fff83a6b7e8f5b8de89f522859f250a166b5f`, resized to 540×1200; current Fastlane 3.png is a separate native 1080×2160 capture for its 2:1 limit |
| `tooling/site/qrcodegen.py` | Project Nayuki's QR Code generator, Python, tag `v1.8.0`, unchanged (MIT, licence in the file header); SHA-256 `b089855caf16185c61421ea4927c1b213cf9468940d71fa8ab11ef83662dcc84` |
| `assets/screens/locked.webp`, `proxy.webp` | Existing Fastlane locked (formerly 4.png, now 2.png) and proxy (6.png) captures, resized to 540 px wide with `cwebp -q 82`; proxy retained but no longer a hero phone |
| `assets/apps/pack-icon.webp` | `0cwa/collie-pack` tag `v0.5.0` (`6f3ad993a3e7cbf43f5e64201d64980244cc4c53`), `desktop/ui/assets/collie-icon.png` (256×256) converted with `cwebp -q 90 -alpha_q 100` |
| `assets/apps/collieglot-icon.webp` | `0cwa/Collieglot` tag `collieglot-v0.3.1` (`6855b85f9bd2653c35ef7e9dabedb5b381d089b2`), `fastlane/metadata/android/en-US/images/icon.png` (512×512) resized to 256×256 with `cwebp -q 88` |
| `assets/apps/desktop-chat.webp`, `desktop-details.webp`, `desktop-starred.webp` | `0cwa/Collie-Desktop` tag `v8.40.0-alpha.4` (`7957b1ec1ab781657c6c4fca33c08e76eefc899c`), `docs/evidence/workstream-5/after-timeline-dm-desktop-dark.png`, `after-details-dm-collie-desktop-pure-black.png`, and `after-starred-global-desktop-light.png` (fictional Alice Smith / Synthetic book club test data, 1200×800), resized to 960×640 with `cwebp -q 82` |
| `assets/apps/collieglot-translate.webp`, `collieglot-translate-dark.webp`, `collieglot-languages.webp` | `0cwa/Collieglot` tag `collieglot-v0.3.1` (`6855b85f9bd2653c35ef7e9dabedb5b381d089b2`), `fastlane/metadata/android/en-US/images/phoneScreenshots/01_translate.png`, `02_translate_dark.png`, and `03_languages.png` (1080×1920), resized to 540×960 with `cwebp -q 82` |

## Upcoming features

The page is generated from the repository's **Upcoming/Planned Features**
Discussion category (`upcoming-planned-features`). Maintain titles and plans in
those discussions. Moving a discussion into or out of that category adds or
removes it on the next build. Discussions labelled `priority` appear first.
Feature requests in other categories do not appear as promised work.

The daily build reads GitHub's Discussions API with `discussions: read`. A failed
API request fails the build and leaves the last deployed site intact. Local
builds use `GITHUB_TOKEN` (or `GH_TOKEN`), or `--roadmap-json` for an offline JSON
array of discussion nodes with `number`, `title`, `category.slug`, and optional
`labels.nodes` fields. Titles are escaped before rendering. The site links to the
source discussions and makes clear that planned features are not yet available.

Run `python3 -m unittest discover -s tooling/site -p 'test_*.py' -v` to check
category filtering, priority ordering, title escaping, API pagination/failures,
output-directory safety and the built page.

## Translations

The build makes a copy of every page for each language in `tooling/site/i18n/`,
for example `/de/features/`, and lists the languages at the bottom of each page.
The English pages in this folder stay the source. Text without a translation is
shown in English, and the reviewed patch and release pages are English only.

After you change English text, run:

```sh
python3 tooling/site/i18n.py --write   # updates tooling/site/i18n/en.json
```

The tests fail when `en.json` is out of date, or when a translation has lost a
link or a placeholder. In the JSON files a link or bold word is written as
`<1>…</1>`. A new language needs its JSON file and its name in `LANGUAGES` in
`tooling/site/i18n.py`. [How to translate Collie](../translation/TRANSLATING.md)
explains the tone and the words that are easy to get wrong.

A language model wrote the first translations and no native speaker has checked
them. A person's correction always wins over them.

The drawing on the Apps page that shows how the apps fit together is plain HTML
and CSS (`.suite` in `apps/index.html` and `assets/apps.css`), so its text is
translated like the rest. Update it when an app or a connection changes.

## Crypto donation

The Donate row can offer one cryptocurrency, set in `tooling/site/donation.json`
(currently Monero). The build fills the name, address and `monero:` link into
the page and draws the QR code from that same address, so the text, the link
and the code cannot disagree. With an empty `address` the build leaves the whole
block out (everything between `<!-- donation:start -->` and `<!-- donation:end -->`).
The optional `recipient_name` is added to the link and the QR code
(`?recipient_name=Collie`) so the sender's wallet can label the payment; it is
not written into the transaction and does not change the fee. Copy still gives
the bare address.

To set or change the address, copy it from the receiving wallet into
`address`, build, then scan the QR code on the built page with a wallet and
check that it shows the same address. The build only checks the address
format, not its checksum. Use a primary (`4…`) or subaddress (`8…`), not an
integrated address. To switch currency, change `name`, `ticker` and
`uri_scheme`, and add an address pattern for the new scheme to
`DONATION_ADDRESS_RE` in `build.py`. Use `--donation-json` to build with
other settings without editing the file.

The QR code is an opaque black-on-white PNG with its quiet zone inside the
image. Dark mode, forced colours and page-recolouring extensions change the
page around it but not the code, so it stays scannable.

## Obtainium links

Use `https://collie.im/obtainium/` for the website button and README badge.
The Collie-hosted handoff page opens the import configuration from
`tooling/site/obtainium.json`. Its APK update source stays on GitHub; the manual
installation link points to `https://collie.im/#get`. This avoids depending on
the external redirect page's fallback text and its assumption that the update
source is the app's home page.
