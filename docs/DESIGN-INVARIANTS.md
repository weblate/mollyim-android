<!-- Copyright 2026 Collie contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# Collie Design Invariants

This document defines the shared cross-platform design language, theming
contract, settings information architecture, responsive requirements, and
screenshot verification rules for Collie Android (`collieim-android`), aligned
with Collie Desktop (`docs/DESIGN-INVARIANTS.md`). Every UI addition or
redesign should satisfy these invariants while keeping upstream changes clean
and mergeable (see [SOFT-FORK-ARCHITECTURE.md](SOFT-FORK-ARCHITECTURE.md)).

---

## 1. One shared design language — phone-first and tablet-ready

Collie Android and Collie Desktop share one coherent design language rather than
separate platform dialects.

- **Match cross-platform patterns:** Reuse palette definitions, settings
  organization, visual pickers (such as inline palette swatch grids in
  `PalettePicker.kt`), contextual selection toolbars, and shared behavior/copy
  rules across mobile and desktop.
- **Responsive from `360dp` phones to tablet split-pane:**
  - Never hardcode container, dialog, pill, or row widths that overflow a
    `360dp` screen or break at accessibility font scales (`1.15x–1.3x+`).
  - Long unbroken strings (generated usernames, device IDs, URLs, room names)
    must wrap cleanly or ellipsize intentionally with constrained width.
  - Multi-pane layouts (such as adaptive split-pane Settings) must collapse
    cleanly into single-pane drill-down navigation on narrow viewports without
    clipping controls.
- **Touch and TalkBack accessibility:**
  - Keep primary interactive touch targets at least `48dp × 48dp` with clear
    separation between destructive and non-destructive actions.
  - Never hide essential state changes or errors behind transient `Toast`s alone
    or invisible `alpha = 0f` views (TalkBack drops live-region announcements on
    `alpha == 0f` views; keep live-region nodes mounted and visible to
    accessibility).
  - Expose explicit `contentDescription` / `stateDescription` values on
    disabled or icon-only controls so screen-reader users know both what a
    control does and why it is unavailable.

---

## 2. Settings organization, Collie Settings, and italicization

### 2.1 Top-level Settings ordering

Keep top-level Settings (`AppSettingsScreen.kt`) grouped cleanly by dividers,
matching Collie’s shared IA:

1. **Profile card**
2. **Account**
3. **Linked devices**
4. **Appearance**
5. _— divider —_
6. **Chats**
7. **Stories**
8. **Notifications**
9. **Privacy**
10. **Data and storage**
11. _— divider —_
12. **Collie** _(dedicated Collie settings hub)_
13. **Donate to Collie**
14. **Help**
15. _— divider —_
16. **Internal** _(when enabled)_

Notes:

- **Do not place Starred Messages as a top-level Settings screen.** Starred
  messages belong in primary chat-list chrome and per-chat entry points
  (Conversation Settings `Collie` section and Conversation overflow menu).
- **Do not restore Signal Donate prompts.** See
  [SIGNAL-DONATION-REMOVAL.md](SIGNAL-DONATION-REMOVAL.md). **Donate** in the
  main ⋮ menus opens Collie's own donate screen.

### 2.2 Dedicated Collie Settings screen

Custom Collie settings belong inside `CollieSettingsScreen.kt` by default,
grouped into clear subsections:

- **Chats & gestures** — Message text filters, swipe-to-reply, and Collie chat
  behaviors.
- **Privacy & calls** — Discard unknown first direct messages, require approval
  for group invitations, incoming call permissions, disable calling, and call
  behavior controls.
- **Hardening & diagnostics** — Database passphrase lock and local-first debug
  log export.
- **Labs** _(when experimental features exist)_.

In Conversation Settings (`IndividualSettingsScreen.kt` and
`GroupSettingsScreen.kt`), consolidate per-chat Collie controls into one
**`Collie`** section with a shared device-local footnote, live counts where
helpful, and hide local overrides on blocked, left, or terminated chats.

### 2.3 The Collie italicization rule

Use italics once, at the highest entry point that distinguishes a Collie
feature on a shared screen. Apply this rule in Stable and TrailBlazer Beta.

For example, italicize **Back up to my computer**. Keep the inline **Schedule and data use**
heading, selectors, times and other choices in normal type.
Descriptions, current values, subtitles, footnotes and controls inside
`CollieSettingsScreen.kt` also stay in normal type.

- Compose uses `asCollieSettingTitle()`.
- Legacy settings use `DSLSettingsText.ItalicModifier`.
- Android Views use `StyleSpan(Typeface.ITALIC)` or `textStyle="italic"`.

Use buttons for actions and navigation within the app. Reserve underlined
links for external destinations.

---

## 3. Complete theming, Pure Black, and automatic chat colors

### 3.1 Collie default brand palette (Redwood / Cream / Espresso)

Collie’s default `collie` appearance palette is defined in
`core/ui/src/main/java/org/signal/core/ui/compose/theme/SignalTheme.kt`:

| Role                                | Light (`collie`)       | Dark (`collie`)          |
| ----------------------------------- | ---------------------- | ------------------------ |
| Primary background / canvas         | `#FFF8F0` (Warm Cream) | `#24130D` (Espresso)     |
| Surface container lowest            | `#FFFBF7`              | `#1D100B`                |
| Surface container low               | `#FFF4E5`              | `#2C1911`                |
| Surface container                   | `#FFF0DE`              | `#342017`                |
| Surface container high              | `#FCE9D0`              | `#3D241A`                |
| Surface container highest           | `#F8E2C0`              | `#48291C`                |
| Primary accent                      | `#96390C` (Redwood)    | `#F2982B` (Amber)        |
| Primary container                   | `#F2982B`              | `#6F270F` (Deep Redwood) |
| Secondary accent                    | `#2F4F3A` (Pine)       | `#B7C597` (Sage)         |
| Secondary container                 | `#B7C597`              | `#2F4F3A`                |
| Primary text (`onSurface`)          | `#24130D`              | `#FFF3DF`                |
| Secondary text (`onSurfaceVariant`) | `#5A4033`              | `#D8C3B2`                |
| Border / divider (`outlineVariant`) | `#B49D89`              | `#705849`                |
| Strong outline (`outline`)          | `#687E59`              | `#A9917F`                |

Named preset seeds (`tooling/user-theming/palettes.json`):

- **Blue (`blue_tonal_spot`):** `#3D6FD8` (`tonal_spot`)
- **Teal (`teal_vibrant`):** `#00897B` (`vibrant`)
- **Plum (`plum_expressive`):** `#B8860B` (`expressive`)
- **Slate (`slate_neutral`):** `#5B6B7A` (`neutral`)

### 3.2 Pure Black contract

Pure Black mode must render true `#000000` on base canvases and primary chrome
while keeping elevated surfaces structured:

- **True black base and primary chrome:** Primary canvas, chat list/timeline
  canvas, navigation bar / rail, split-pane sidebars, conversation headers, and
  settings canvases resolve to `#000000`.
- **Elevated cards, dialogs, and popovers stay distinguishable:** Cards, sheets,
  dialogs, menus, and pills sit slightly elevated above `#000000` with clear
  outline/divider contrast (`outlineVariant`) because drop shadows disappear on
  pure black.
- **No hardcoded legacy grays on themed surfaces:** Bind surfaces, text,
  borders, badges, scrubbers, and pickers to Material 3 color scheme tokens and
  theme attributes (`?attr/colorSurface*`, `?attr/colorOnSurface*`,
  `?attr/colorOutlineVariant`, `MaterialTheme.colorScheme.*`).

### 3.3 Automatic and system chat colors

- Default `Auto` outgoing chat bubbles should follow the active Collie brand or
  appearance palette (Redwood `#6F270F` for default Collie, adapting dynamically
  for named, custom, and system palettes) rather than stock Signal ultramarine.
- `System` chat bubbles should fall back gracefully to the active appearance
  palette when no OS dynamic color is available (API `< 31`), maintaining
  readable foreground contrast (`>= 4.5:1`).

---

## 4. Information architecture and component rules

- **Audit placement before adding chrome:** Never stack permanent toolbars or
  tall banners at the top of the conversation list. Use contextual Action Mode
  for bulk selection and compact navigation/menu entry points for dedicated
  screens such as Group Hubs and Starred Messages.
- **Choose the right container (screen/sheet vs. dialog):** Multi-step editors,
  searchable candidate lists, rule builders, and browsable collections belong in
  dedicated screens or properly scrollable sheets with sticky headers/footers —
  never jammed into cramped alert dialogs.
- **Distinguish destructive from non-destructive actions:**
  - Use `MaterialTheme.colorScheme.error` on confirm buttons for genuinely
    destructive actions (such as shortening message retention and deleting old
    messages).
  - Use `MaterialTheme.colorScheme.primary` and non-destructive iconography
    (such as `symbol_file_slash_24` / `SignalIcons.FileSlash` rather than a
    trash icon) for local-only, message-preserving actions such as removing
    downloaded attachment files.
- **Keep upstream resources isolated:** Place new Collie strings, drawables, and
  layouts in isolated `collie_*.xml` files rather than editing upstream
  `strings.xml` unless required by an existing upstream key.
- **Gate new features behind `CollieFlags`:** New TrailBlazer Beta features
  declare `edition = "beta"` and `flag = "<prop>"` in `tooling/layers.toml` and
  gate all UI and runtime entry points behind `CollieFlags.<prop>` (never read
  `BuildConfig.TRAILBLAZER_BETA` directly outside `CollieFlags.kt`).

---

## 5. Capturing API 35 UI screenshots for PRs

For changes to screens, navigation, UI behavior, or user-facing feature flows,
capture relevant screenshots from the actual running app on an API 35 Android
emulator before merging and link them in the PR description.

### Deterministic instrumentation capture (recommended)

Prefer a deterministic instrumentation test that drives the exact flow, asserts
the UI state, and captures PNGs via `uiAutomation.takeScreenshot()` (see
existing `*ScreenshotTest.kt` and `*DeviceTest.kt` suites under
`app/src/androidTest/`):

- **Screen security (`FLAG_SECURE`):** Screen security blanks emulator
  screenshots. Disable `FLAG_SECURE` only for the screenshot capture window and
  restore it unconditionally in a `finally` block.
- **Install matching APKs:** Always install the app APK and androidTest APK from
  the same build (`:app:assembleProdWebsiteDebug` /
  `:app:assembleProdWebsiteDebugAndroidTest` for Stable, or
  `-PcollieBetaInstrumentation=true :app:assembleProdWebsiteBeta` /
  `:app:assembleProdWebsiteBetaAndroidTest` for TrailBlazer Beta).
- **Curated UI smoke suites:** Run the curated API 35 UI smoke suites locally
  with:

```sh
python3 tooling/ci/run_ui_smoke.py --edition stable
python3 tooling/ci/run_ui_smoke.py --edition beta
```

### Checklist for UI PR descriptions

- [ ] Relevant before/after or key-state API 35 screenshots retained under
      `docs/screenshots/<layer>/` (in a `Layer: screenshots` commit) and linked
      in the PR description.
- [ ] Light, Dark, and Pure Black states verified where theming or surfaces
      changed.
- [ ] Narrow `360dp` phone width verified with no clipped text or overlapping
      controls.
- [ ] Only the highest relevant Collie entry point is italicized. Nested
      choices and values use normal type.
- [ ] `python3 tooling/ci/preflight.py` passes locally before push.
