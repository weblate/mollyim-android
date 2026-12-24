This beta follows `trailblazer-v8.40.2-2-beta1` with voice-note transcription fixes, passphrase unlock and call lock fixes, and a SOCKS5 InviZible shortcut.

- **Voice-note transcription fixes and layout.** Fixed repeated voice-note transcription failures after the first note, removed contradictory duplicate error messages and **Try again** buttons, tightened the inline transcript bubble with compact up/down chevrons, gated active-segment underlining on accessibility/high-contrast settings, and moved **Copy full transcript** to the message long-press menu.
- **Passphrase unlock recovery.** Fixed crashes and temporary lockouts when Android drops the passphrase Keystore key while unlocked, probing the Keystore before Argon2 and offering an in-app screen lock prompt to reload the key.
- **App inactivity lock during calls.** Paused the app inactivity lock timer during active voice and video calls while keeping it armed for unanswered incoming calls and group call lobbies.
- **InviZible shortcut for SOCKS5.** Added an **Open InviZible** row under SOCKS5 proxy settings when the F-Droid build of InviZible is installed.

Install `trailblazer-beta.apk` over your existing beta. Share feedback in the [TrailBlazer testing room](https://link.sable.moe/#/%23collie-testing%3Aworldethicaldataforum.org).
