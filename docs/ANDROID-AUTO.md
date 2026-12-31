# Android Auto and connected-device notification privacy

**Single-account implementation plan · TrailBlazer Beta · non-Play distribution**

Start with the notifications Collie already posts. A driver should be able to hear and reply to an eligible message without saying the app's name or handling the phone. Someone who excludes a conversation should understand exactly what can still appear on a phone, watch or dashboard.

Keep **Settings → Collie → Android Auto** as the agreed entry point. Share policy code with watches and assistants. A broader Connected devices settings section and the placement of watch controls are open product decisions. This document proposes no change to Stable.

## What can proceed independently

| Work | Can proceed now | What must wait |
|---|---|---|
| Notification privacy | Build a pure evaluator, a minimal redacted notification builder, and tests for summaries, reactions, old actions and reconnects. Exercise the current single-account path. | Concurrent publication, independent account teardown and cross-account summaries require an account owner for every event. |
| Android Auto | Implement the Beta settings, disclosures, projection detection and silent notification refresh. Enable controls only with their enforcement. Test the existing Telecom path separately. | No database unlock extension or new call routing until ownership and lock behavior are settled. |
| Watches | Test ordinary Wear OS bridging, replies and local-only suppression. Test compatible FLOSS bridges independently. | Separate watch controls need a placement decision. A standalone client needs its own design and device lifecycle. |
| Assistants | Preserve shortcut restrictions, specify app-name aliases and test draft-only behavior locally. | Publish aliases once an assistant consumes them. Account selection and shortcut cleanup must work before indexing more than one account. |
| Unlink and remote wipe | Test notification cancellation and action rejection against a simulated local revocation event. | The account lifecycle must define who authorizes and persists revocation, how a restarted process learns it and when work may resume. |

The first deliverable can ship for the existing single-account runtime once the checks below pass. Keep additional account activation out of scope. An ambiguous owner disables the affected action. Do not invent a second account registry, lock service or wipe protocol in the notification code.

## Integration order for account lifecycle changes

1. **One registered account.** Use the current registration, authorization and lock state. Changing or losing the registration clears disclosure consent, including when a later registration reuses the same account identifier. Locking retires pending actions. Unlocking requires fresh actions but preserves the user's disclosure choice. A local timer can make a message disappear even when its shared timer is off.
2. **Recovery and the lifecycle journal.** Once both are available, use their shared decision before rebuilding notifications, publishing shortcuts or dispatching an action on cold start. A paired controller alone permits ordinary operation. Pending erasure, required recovery, pending removal or an unreadable decision stops publication and mutation for the affected scope. Read that decision outside database transactions. Do not copy recovery files or cache an independent permission to resume.
3. **Account workers.** Give the worker for the originating account sole responsibility for accepting a reply or read. Bind the request to that account's lifetime, the current worker lease and unlock session, the authorized view and a single-use operation ID. The worker must check these at commit and recover accepted work without replaying it. Use opaque notification and shortcut identifiers. Keep summaries, cancellation and call handling separate for each account.
4. **Hidden accounts and private compartments.** Exclude them before constructing notifications, counts, reminders, people, shortcuts or assistant results. Apply installation-wide restrictions first. An account can further restrict disclosure and must consent independently. Do not expose a hidden account through a generic notification or a combined badge.

Use one concrete case first. A driver has a notification from account A on the dashboard and watch. A voice reply is pending. Account B starts ringing. A locks, is removed or receives an authorized wipe request. The phone process restarts and the watch delivers the old action. Both accounts have the same local thread number.

| Lifecycle question | Required behavior for connected devices |
|---|---|
| Who owns an event and its right to execute? | Bind notification IDs, action identity, shortcuts and call callbacks to the original account and event. Include an account lifetime and an unlock generation that cannot be reused after removal or relock. A foreground switch alone never retargets work. |
| Who can still read or reopen a locked account? | Revoke access before cleanup. A delayed worker, notification listener callback, shortcut refresh or Telecom callback cannot reopen A. Keep B's call and notifications working. Identify which process owns keys, caches, queued text and cancellation. |
| What happens to work already accepted? | Define the commit point for sends, read updates, receipts and call actions. Serialize revocation with that point. Reject stale work before commit and define recovery for already committed jobs without repeating a send. |
| Who owns settings and shared surfaces? | Device restrictions cap every account. Full disclosure needs separate consent for each account on that device. Never combine identities in a summary or reveal a locked account through counts, icons, call labels or shortcuts. |
| How does revocation survive restart? | The lifecycle owner must make pending removal or wipe visible before notification reconstruction or action dispatch. Decide how to handle unknown status while offline and how to resume cleanup after a crash. |

**Smallest distinguishing test.** Hold A's reply between validation and enqueue. Revoke A while B rings. Release the reply, restart, unlock A again if applicable, then deliver the same action twice. Inspect the actual send queue, read state, receipts, timers, notification tray and B's call. A stale action must cause no write, unlock or duplicate send. Repeat after removing and recreating A. A successful UI refresh alone proves none of these properties.

The notification layer consumes an authoritative local lifecycle decision. An urgent message, device rename, missing connection or authentication failure alone cannot establish wipe intent or delivery order. Once revocation is accepted locally, stop publication and reject pending actions before rebuilding notifications. Cancel affected notifications and remove affected shortcuts where possible. Do not acknowledge successful erasure based on notification removal. Remote delivery, proof of authorization and data deletion belong to the separate recovery design. No car, watch or assistant action can approve a wipe.

## Platform limits and distribution

- Collie declares notification support in [the automotive descriptor](../app/src/main/res/xml/automotive_app_desc.xml). Android Auto's [notification messaging contract](https://developer.android.com/training/cars/communication/notification-messaging) uses MessagingStyle with reply and mark-as-read actions. Tapping the notification can trigger the read action. A generic or sender-only notification may never appear on the dashboard. Never add a dummy action to force visibility.
- Google's [real-vehicle testing guidance](https://developer.android.com/training/cars/testing) includes messaging notifications in the **Unknown sources** developer option and excludes Android for Cars App Library apps. Treat this as a testing option, with no promise of delivery for every installer or head unit. Explain setup while parked. Avoid blanket battery exemptions.
- **Defer the dashboard browser and companion APK.** Moving CarAppService to another package leaves the installer restriction in place and adds a path for decrypted data. No real-car probe is planned or required for notification work. Keep the template descriptor, service and Car App Library dependencies out of this phase. Revisit only with a supported distribution route. Then check [templated messaging requirements](https://developer.android.com/training/cars/communication/templated-messaging), host validation, shortcut compatibility, bounded lists, locked rebind and notification parity.
- [Wear OS bridging](https://developer.android.com/training/wearables/notifications/bridger) can mirror phone notifications without a watch APK. Collie already builds wearable actions. Use local-only for excluded notifications and their summaries when watch suppression is requested. This affects other bridges too. Third-party listeners may implement different rules. Verify each supported bridge and avoid promising independent watch content from a single shared notification.
- Keep ordinary messaging functional without Android Auto, Google services, a watch or network access to an assistant. Add no proprietary SDK, cloud shortcut indexing, telemetry or automatic model downloads. Check the resolved firebaseFree dependency graph and merged manifests. Review [F-Droid inclusion rules](https://f-droid.org/docs/Inclusion_Policy/) and [Anti-Features](https://f-droid.org/docs/Anti-Features/) on the actual build before making distribution claims.

## Settings and user disclosures

Start with connection status and one choice about what to share. **Hide details** needs no setup. Show **Allow voice replies** only after **Name and message** is selected. Keep the six content and watch options under **Show privacy options** and summarize the defaults or indicate a custom choice. Expanding or collapsing the options must never change consent or save a preference.

Show this explanation before opt-in and keep it available on the settings screen.

> Android Auto and connected devices may receive names and message text from your phone's notifications. People in the car may hear your messages or dictate a reply. Your voice service may process or save requests according to its settings. Tapping a message or replying can mark it read, send receipts and start disappearing-message timers.
>
> Hiding details during a drive also changes phone and watch notifications. Devices may already have received earlier messages. Collie cannot recall those copies. Call information is controlled separately.

Link to [Google's voice activity controls](https://support.google.com/accounts/answer/6030020) where relevant. Avoid claims about a particular vehicle's storage, cloud processing or deletion without evidence. Distinguish notification access, voice processing, Telecom and Bluetooth contact sharing. Turning off message display does not revoke Android Auto's system notification access or remove paired contacts.

### Proposed defaults

- **While connected** offers one choice instead of two overlapping Off switches. Default to **Hide details** (generic notification). **Sender only** allows a sender or group name without preview or actions. **Name and message** permits eligible messages and actions only while unlocked, within global Notification Privacy. Explain the change to existing Beta users who previously received full notifications. Disabling voice replies may also remove the dashboard entry.
- **Sensitive content** excludes disappearing messages, view-once media, archived or hidden chats, unaccepted requests and voice-note transcripts by default. Check both the current chat timer and the message's own expiry, including older messages after a timer changes. Check local ephemeral events, quoted originals, reactions and mixed histories. Ordinary retention settings alone do not classify a message as disappearing. Never expand a transcript or attachment into a preview automatically.
- **Always withhold excluded content** applies before every post, even when disconnected. Offer this separately, initially off because it changes phone and watch behavior all day. Recommend it when timing on connection matters. Existing copies remain outside Collie's control.
- **Normal locking** stays in effect. Never prompt for phone interaction while driving. If a future dashboard surface needs a locked state, show only “Collie is locked.” Do not read SignalStore in a locked process. USB Lock, manual lock and recovery always take precedence.
- **Calls** explains that Telecom may receive names and numbers separately under global privacy and [call settings](CALL-PERMISSIONS.md). Test Bluetooth-only calls too. Message settings cannot guarantee caller anonymity.
- **Ownership** keeps device restrictions local to the installation and consent specific to the account on this installation. A new account or restored device starts without full disclosure. Register each preference with the correct owner, v2_backup = false, device_export = false and a reason in [settings-backup.toml](../tooling/settings-backup.toml). Follow [backup rules](agents/backups.md). Never persist a live connection or unlock grant as a preference.

A bounded extension authorized before driving remains an option for separate security review. It would need a fixed deadline that cannot renew on reconnect, coverage of both inactivity and screen-off timers, and immediate cancellation on revocation. Defer session-based lock suspension. Projection detection alone never grants access.

## Implementation and failure behavior

### Decide exposure before posting

Use a pure function over current account eligibility, device restrictions, global privacy, both locks, projection state, conversation state and individual messages. Return separate decisions for visible fields, bridging, read and reply. Apply the most restrictive applicable rule. Preserve existing mute, profile, block, request, group membership and announcement permissions. A read-only conversation need not be eligible for reply.

[NotificationFactory](../app/src/main/java/org/thoughtcrime/securesms/notifications/v2/NotificationFactory.kt) starts one [batch](../app/src/main/java/org/thoughtcrime/securesms/notifications/connected/ConnectedDeviceNotificationBatch.kt) per update. Evaluate each child once and reuse that decision in the summary. Omit a blocked channel or channel group before computing the count, sender and read action. Start reduced notifications from an empty builder. Check public versions, ticker, extras, history, icons, people, shortcuts, bubbles, channel labels, wearable and invisible actions. Filter summary counts, sender and action targets together. Audit failure and bubble paths separately. Preserve channel mute and alert choices. Never let a summary action affect an excluded thread.

Treat projection as connected, disconnected, unavailable or indeterminate. An absent host on a FLOSS phone leaves ordinary notifications alone. A failed query for a present host must not promote exposure. Apply the restrictive policy until resolved. Verify provider identity before relying on its state, bound worker queries and ignore stale results. Test certificate changes and provider failure. Android Auto can receive a notification before a connection change reaches Collie. Only withholding fields before the original post avoids that race.

Refresh on connection, lock, consent, profile and exclusion changes even with zero new messages. Screen lock also removes standalone reminders and story failures under **Name only**. Passphrase lock must remove them before process shutdown. Preserve ongoing calls. Include effective policy in DefaultMessageNotifier's configuration comparison. Replace or cancel stale posts silently, without replaying old messages as new arrivals. Do not assume cancellation clears a remote cache.

### Check actions again at execution

Keep both receivers on their existing delivery paths. [ConnectedDeviceActions](../app/src/main/java/org/thoughtcrime/securesms/notifications/connected/ConnectedDeviceActions.kt) checks the original offer against the current account, conversation, channel, lock and disclosure state. Preparing a long reply can allocate a temporary attachment, so check before preparation and again just before sending. A successful send does not authorize an unrestricted read.

[NotificationConversation](../app/src/main/java/org/thoughtcrime/securesms/notifications/v2/NotificationConversation.kt) creates pending intents. [ExportedBroadcastReceiver](../app/src/main/java/org/thoughtcrime/securesms/service/ExportedBroadcastReceiver.java) checks the passphrase at receipt. [RemoteReplyReceiver](../app/src/main/java/org/thoughtcrime/securesms/notifications/RemoteReplyReceiver.java) sends asynchronously and marks the thread read. [MarkReadReceiver](../app/src/main/java/org/thoughtcrime/securesms/notifications/MarkReadReceiver.java) also processes linked-device updates, receipts and expiration.

- Use explicit intents and distinct action identities. Keep mutable input limited to replies. Carry an opaque reference to the original allowed event set. Never infer caller identity from dictated speech or assume a shared notification action came from a particular device.
- Recheck ownership, freshness, locks including biometric screen lock, current consent and action-specific eligibility on receipt and immediately before mutation. Reject expired, duplicated or ambiguous actions without opening the account. Invalidate actions when the policy tightens. Use the existing single-account lifecycle until shared ownership exists.
- Bound reads to the messages actually displayed, using each child notification’s 25-item window even for a group summary. An older hidden message neither blocks an exact read nor becomes read itself. Leave later arrivals, excluded messages, reactions, votes and call events untouched. Start the effective timer of each newly read message, including a shorter device-local timer. Recheck the stored message even after the chat timer is disabled.
- A notification read starts the usual local timers and queues receipts for just the affected rows. Omit the timestamp-based linked read update. It can clear a newer reaction or vote on an older message even if all unread messages were offered.
- Android Auto can call the read action before asking for a reply. After an accepted individual read, keep its matching reply for up to two minutes through a replacement post. Preserve the original deadline, account and message IDs. Recheck permissions before sending and again before marking anything read. A group summary read grants no such continuation.
- Keep sensitive content out of logs and persistent action metadata. A revoked action must not reappear after reconnect or process restart.

### Linked accounts and Desktop

Keep one **Allow voice replies** switch. While connected or when connection state is uncertain, an account with linked devices starts with replies off even if the user enabled replies before pairing. Show the consequence next to the switch. Accepting it applies only to the current account on this installation. Hiding details, narrowing to sender only or replacing the registration clears that permission. Keep the same protection while disconnected if **Always withhold excluded content** is on. Ordinary disconnected phone replies keep their existing behavior otherwise.

Two paths need separate compatibility checks.

- [Linked Android](../app/src/main/java/org/thoughtcrime/securesms/messages/SyncMessageProcessor.kt) can mark an entire chat read when it receives a sent transcript. This applies even when the phone omitted the explicit read update.
- [Desktop’s sent-message handler](https://github.com/0cwa/Collie-Desktop/blob/956438897a7d912f126c4b8a99b0591098504dd7/ts/background.preload.ts#L3241-L3264) records the outgoing message itself as read. Its [read-sync handler](https://github.com/0cwa/Collie-Desktop/blob/956438897a7d912f126c4b8a99b0591098504dd7/ts/messageModifiers/ReadSyncs.preload.ts#L205-L218) separately [advances older messages, reactions and votes](https://github.com/0cwa/Collie-Desktop/blob/956438897a7d912f126c4b8a99b0591098504dd7/ts/util/markConversationRead.preload.ts#L49-L82) through a timestamp. Test an earlier hidden message for this case.

In protected modes, withhold a linked reply even after opt-in when an unread message falls outside the displayed set. Check the same rule before offering and sending the reply. The phone cannot know which messages will reach another device while the outgoing reply is queued. Treat a linked account conservatively until all its receivers are known to handle both paths safely. A user who needs to prevent that effect should leave linked voice replies off. The switch can also affect dashboard availability because some hosts require a reply action.

**Removing the temporary restriction.** Android and Desktop need to agree on the exact read set. A sent transcript must never imply that the conversation was read. A separate read update must target stable message identities, preserve unrelated events and be safe to repeat. Keep the warning and opt-in until every linked receiver supports these semantics, including mixed-version groups. Recheck compatibility when sending queued work. Do not infer support from the primary phone's version. Preserve a user's explicit off choice when the restriction is retired.

**Cross-client check.** Queue a reply offline after a partial read. Deliver a disappearing message only to the linked device, add a reaction to an older message and reconnect in both orders. Verify the default prevents the send, the opt-in warns before enabling it, and an upgraded receiver leaves both later events unread. Repeat after adding an older linked client.

### Assistants and shortcuts

Preserve ConversationUtil and ConversationShortcutUpdateJob's suppression and cleanup of dynamic shortcuts when a passphrase is configured. Without a passphrase, apply exclusions before publishing and remove stale entries. A new voice command opens a draft for confirmation while parked. Never auto-send from an exported command. Ordinary notification replies remain a distinct path.

A future FLOSS assistant can read optional app-name metadata for “Collie”, “Kali”, “Cali” and “Callie”. Match only in the app-name position, never as recipient aliases. Test ambiguous contacts and simultaneous Stable and TrailBlazer installs. Do not assume Google or another assistant consumes custom metadata.

## Delivery and verification

1. **Policy and action tests first.** Cover mixed allowed and excluded messages, newer arrivals, reactions, changed permissions, summary actions, blocked channels and stale replies. Inspect the posted notification object and database side effects. Include delayed and duplicate callbacks after lock, reboot, process death and simulated revocation.
2. **Beta integration.** Register the android-auto feature in [layers.toml](../tooling/layers.toml) with edition beta and flag androidAuto when implementing. Gate UI and runtime with CollieFlags.androidAuto. Keep new manifest declarations in the Beta overlay. Use the existing Collie settings entry and feature/app-settings. Verify backup registration, Stable isolation and dependency checks in preflight.
3. **Runtime evidence.** Capture API 35 settings states in light, dark and Pure Black. Run both edition smoke suites. With synthetic messages, exercise Desktop Head Unit playback, replies, tap-to-read, wired USB Lock, wireless reconnect, missing host, permission loss and simultaneous watch use. Verify no duplicate alert or restored action on disconnect. Record unsupported cases explicitly. Emulator results cannot establish real-car availability.
4. **Before multi-account enablement.** Run the overlapping-ID test above with real account owners, cold starts, pending removal, a still-ringing second account and independent cancellation. Keep this gate separate from single-account notification work.

### Checks that require a host or accessory

Use synthetic contacts and messages while parked. Inspect the phone's database and outgoing queue as well as what each accessory shows. A screenshot of the settings or a simulated connection covers only the phone side.

| Setup | What to verify before promotion |
|---|---|
| Full Android Auto host and Desktop Head Unit | Start with hidden details. Opt in, play one eligible message, then dictate one reply. Check the exact read set, receipts, timers and a single queued send. Repeat after hiding details and disabling voice replies. |
| Wired and wireless projection | Trigger USB Lock during playback, reconnect wirelessly and deliver an old action after unlock. Confirm no repost with old permissions, repeat alert, unlock or send. Repeat with notification permission removed. |
| Watch and car together | Check Wear OS and a compatible third-party bridge separately. Mix a plain message with disappearing and view-once messages. Check child and summary contents, local-only behavior, and delayed actions after lock and restart. |
| Telecom and Bluetooth only | Call while message previews are hidden. Check ringing, caller details, answering and disconnection against the independent call privacy settings. Confirm a message action does not clear a missed call. |
