# Translating Collie

For translators, both people and agents. People can translate on [Hosted Weblate](https://hosted.weblate.org/engage/collie-im/). The first version of most translations was made by a language model and has not been checked by native speakers, so please correct anything that reads badly. A human correction always wins over a generated one.

## What Collie is

Collie is a private messenger for Android, built on Signal and Molly. It uses the Signal network. Its readers are ordinary people, not engineers. Collie adds chat organization, encrypted backups, extra privacy controls and push notifications that don't depend on Google.

## Voice

- Calm, plain and brief. Write what a native speaker would expect in a well-made phone app, not a word-for-word copy.
- Follow Signal's existing translation in your language for formality (German "du", French "vous"), script and common terms. Settings and features must have the same name everywhere.
- Say who does what as clearly as the English does. In warnings, consent text and errors, keep every condition, limit and consequence. Do not soften "cannot be undone", and do not turn "may" into "will". Keep short limits such as "on this device", "only" and "even from someone you choose".
- Keep "on this device", "on your computer" and "on your primary phone" distinct. They tell people what a setting affects.
- Match the length of the English or go shorter. Buttons, tabs, chips and names ending in `_short`, `_tiny`, `_tick` or starting with `chip_` have very little room.
- Avoid gendered forms for the reader where the language allows it.
- Use your language's own quotation marks, capitalization and punctuation. End with a full stop only where the English does. Use `…`, never three dots.

## Keep as they are

- Product names: Collie, Collie Pack, Collie TrailBlazer, CollieSocket, Collieglot, Collie Howl, Molly, MollySocket, Signal, UnifiedPush, Barkup, Round Sync, Orbot, Obtainium, Android, GitHub. Add case endings if your language needs them. If Signal's translation writes "Signal" in another script, do the same for Signal, but always write Collie in Latin letters.
- **Signal and Collie are not interchangeable.** Signal is the network and account. Collie is this app. Some older Signal-based translations say Signal where the English says Collie; don't copy that.
- Technical names: WebSocket, SOCKS5, VPN, QR, PIN, USB, MTP, PTP, ADB, RNDIS, NCM, AOA, HTTPS, JSON, age, file names and web addresses.
- Placeholders such as `%1$s` and `%d`. You may move numbered ones.
- The pattern `^collie\.apk$`, with its backslash.
- Line breaks, emoji, `·` and `→`. A path such as "Settings → Collie → Hardening → Calls" uses the translated names of those screens. In right-to-left languages (Arabic, Hebrew, Uyghur), write `←` instead of `→`, because this arrow does not flip by itself. `>` does flip, so keep it.

## Words that are easy to get wrong

| English | Meaning here |
|---|---|
| distributor, push app | The app on the phone that receives push notifications for other apps. Not a shop or supplier. |
| push, pushes | Push notifications and their delivery. Not pressing something. |
| relay | A server that passes notifications on. |
| provider | The service that delivers pushes, or the app that translates. |
| fallback | The second choice, used when the first doesn't work. Not a backup copy. |
| endpoint | The address pushes are sent to. |
| pair, pairing | Connect two devices or a device and a server. |
| pairing offer | The code that starts pairing. Say "pairing code", not a sales offer. |
| enroll, enrollment | Register with a relay. |
| linked device / primary phone | Signal's terms for a second device and for the main phone. |
| Barkup | The product that backs up to a computer. Not a spelling mistake for "backup". |
| phone authentication, authenticate | Unlocking with the phone's own fingerprint, face or screen lock. Not a call, text message or phone number check. |
| recovery key / passphrase / PIN | Three different secrets. Never use one word for two of them. |
| on-device backup, V2 backup | Signal's local backup and its format. |
| metered / unmetered | A connection with or without a data limit or cost. |
| held (group) | Set aside until you review it. |
| group admission, addition | Being added to a group by someone. |
| hub | A set of related groups. The user picks one main group. |
| General | The name of a hub's main group. A noun, like a channel called "General". |
| room | A group chat inside a hub. |
| directory | A list of groups. Not a file folder. |
| composer | The field where you write a message. |
| catch-all tab | The tab for chats that no other tab shows. |
| exclude, excluded | Leave out of a tab or backup. Must not sound like deleting. |
| direct (chat, message, call) | One to one, between two people. |
| noisy / silent | A notification with or without sound. |
| bucket | One of the lists: noisy, silent or off. |
| suppressed | No notification at all. |
| Look (project log topic) | Appearance. A noun. |
| Fix (button) | Repair the problem. |
| From, Through (search) | "From" in `from_chip` and `from_chip_active` is the sender. In `date_from_active` it is a start date. "Through" is an end date, inclusive. |
| Clear (search, filters) | Remove the filter or empty the field. |
| Clear all categories | Untick every checkbox. Nothing is deleted. |
| rate-limited | Too many requests in a short time. Not a slower upload. |
| group additions | Someone adding you to a group. Not an add-on. |
| audio-only, non-audio | Devices that only carry sound, and devices that are not for sound. Not silent devices. Keep "only", because mixed adapters are treated differently. |
| still images | Pictures that don't move. |
| drop box | A server folder that accepts uploads. Not the Dropbox service. |
| time markers | Times shown in a transcript. |
| dormant | Saved but not active yet. |
| scrubbed (debug log) | With personal details removed. |
| pruned, trim | Old messages are deleted by the automatic cleanup. |
| lock Collie | Close the app behind its passphrase. Not the phone. |
| Hardening | The screen of extra security settings. Use a natural phrase for stronger protection. |
| Labs | Experimental features. |
| preset | A ready-made choice. |
| host device, dock, accessory | USB hardware. |
| source / origin (story) | Source: where it was posted, by a friend or in a group. Origin: whether it is an original or a repost. |
| original tags | Tags added by the person who first posted the story. |
| direction arrow | An arrow attached to a story that points in a direction. |
| hop count | How many times a story was passed on. |
| repost | A story shared again by someone else. |
| sender's lists | Lists of people the sender belongs to. |
| model | A speech recognition file that is downloaded. |
| seek | Jump to a point in the audio. |

## Sentences built from pieces

`CollieCriteria__*` strings are joined while the app runs. "%1$s is %2$s" becomes "chat type is group", and that goes inside "Chats where %1$s". You can't know the gender, case or number of the piece that will be inserted.

If a normal sentence would be wrong for some pieces, use a neutral form such as "%1$s: %2$s", "%1$s: any of %2$s" or "%1$s: at least %2$s". `summary_chats_where` can become "Chats: %1$s" in the same way. Keep field names in their dictionary form. Keep "and", "or" and "except" clear, because they decide which chats match.

"Up to [number] members" and "[number] or more members" are also shown in pieces around a number field.

## Plurals

Give every plural form your language uses. Each form must work for every number it covers: in Russian and Ukrainian, "one" also covers 21 and 31, and in French and Brazilian Portuguese it covers 0, so keep the number in it. Where "one" only ever means 1, you can leave the number out if the English does.

Some strings have two numbers but only one picks the form. In `CollieRuleBuilder__matches_*` and `MediaOverviewScreen__remove_attachments_result` the total (`%2$d`) picks it, so "one" can be 0 of 1. Keep both numbers, and word it so the first number needs no agreement, such as "Removed: %1$d of %2$d attachments".

## For agents

`tooling/translations/translations.py` handles the XML, so work only with plain text.

1. `translations.py export LANG DIR` writes `reference.json` (Signal's terms, tone examples and plural forms) and `part-N.json` with the strings that are not translated yet. `signal_wording` is how Signal translates the same English; use it unless the meaning differs here, and check short words such as "From" with care. `comment` explains the string or its group.
2. Read this page, `reference.json` and every part before you start, and decide on one translation for each recurring term.
3. Write `part-N.out.json` as one object, `{"key": "translation"}`. A plural is `{"key": {"one": "…", "other": "…"}}`. Translate every string yourself; don't call a translation service or fill gaps with English.
4. `translations.py import LANG DIR` checks everything and writes the XML only if there are no errors. Read the warnings and shorten text where it makes sense.
5. Reread your work as a user of the app would, without looking at the English.

Import never replaces a string that is already translated unless you pass `--replace`. Check with the maintainer first, because the current text may be a person's correction. A second, stronger model should review security and consent text and the `CollieCriteria__*` sentences.
