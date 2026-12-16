# Formal Verification (TLA+)

This directory holds bounded TLA+ state-machine specifications for security-critical Collie Android flows.

## 1. Lock, Grace Window, and Recents (`LockAndRecents.tla`)

Models the interaction between app lock, foreground/background transitions, grace window expiry, Privacy Settings toggles (`screenSecurity`, `hideFromRecents`), and the rendered surface (`FLAG_SECURE` and Android Recents privacy).

```mermaid
stateDiagram-v2
    [*] --> ForegroundUnlocked
    ForegroundUnlocked --> GraceWindow: Background(timeout > 0)
    ForegroundUnlocked --> Locked: LockNow / Background(timeout == 0)
    GraceWindow --> ForegroundUnlocked: ResumeBeforeExpiry
    GraceWindow --> Locked: GraceTimeout / LockNow
    Locked --> ForegroundUnlocked: UnlockSuccess
```

### Checked Invariants
- **`TypeOK`**: State variables stay within their declared domains.
- **`LockedNeverShowsContent`**: While locked, plaintext message content is never visible.
- **`GraceImpliesNoVisibleContent`**: While in the background grace window, plaintext content is hidden from Recents/snapshots.
- **`ScreenSecurityOrLockProtectsWindow`**: `FLAG_SECURE` holds whenever `screenSecurity` is enabled or the app is locked/in grace.

Verified with TLC: `88` states generated, `20` distinct states, `0` errors.

## 2. Backup Switchover (`BackupSwitchover.tla`)

Models the Collie V2 backup switchover and folder-change state machine (staging -> verification -> atomic pointer switch -> cleanup/rollback), ensuring no partial or unverified backup ever becomes the active backup store.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Staging: StartSwitchover
    Staging --> Verified: FinishVerify
    Staging --> RolledBack: AbortOrFail
    Verified --> Committed: AtomicSwitch
    Verified --> RolledBack: AbortOrFail
    Committed --> Idle: CleanupOld
    RolledBack --> Idle: CleanupStaging
```

### Checked Invariants
- **`TypeOK`**: State variables stay within their declared domains.
- **`ActiveAlwaysValid`**: The active backup pointer always references a verified, intact backup generation.
- **`NoOrphanCommit`**: Atomic switchover only occurs after staging verification succeeds.
- **`RollbackPreservesPrevious`**: Failed or aborted switchovers never discard or corrupt the previous active generation.

Verified with TLC: `44` states generated, `21` distinct states, `0` errors.

## Running TLC Locally

```bash
java -XX:+UseParallelGC -cp /path/to/tla2tools.jar tlc2.TLC \
  -workers auto -config docs/formal/LockAndRecents.cfg docs/formal/LockAndRecents.tla

java -XX:+UseParallelGC -cp /path/to/tla2tools.jar tlc2.TLC \
  -workers auto -config docs/formal/BackupSwitchover.cfg docs/formal/BackupSwitchover.tla
```
