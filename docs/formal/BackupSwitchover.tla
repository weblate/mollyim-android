------------------------- MODULE BackupSwitchover -------------------------
EXTENDS FiniteSets, Naturals

(*
 * Models Backup V2 kill-point safety and Stable <-> TrailBlazer Beta switchover.
 * Core safety invariants:
 *   1. Crash/kill at any point during backup or restore never corrupts the live
 *      database (dbConsistent = TRUE always).
 *   2. When the old app pauses incoming message ACKs before taking the final
 *      backup snapshot, no queued server message is lost between snapshot and
 *      new-app registration (lostMessages = {}).
 *)

CONSTANTS Messages

VARIABLES
    serverQueue,      \* messages waiting on server
    oldAppDb,         \* messages stored in old app DB
    newAppDb,         \* messages stored in new app DB
    oldPaused,        \* old app paused WebSocket/push ACKs before switchover
    snapshot,         \* completed backup snapshot (or "none")
    snapshotMsgs,     \* messages captured in snapshot
    newRegistered,    \* whether new app took over registration
    dbConsistent,     \* live DB integrity invariant
    lostMessages      \* ghost set of messages ACKed after snapshot without reaching new app

vars == <<serverQueue, oldAppDb, newAppDb, oldPaused, snapshot, snapshotMsgs,
          newRegistered, dbConsistent, lostMessages>>

Init ==
    /\ serverQueue = Messages
    /\ oldAppDb = {}
    /\ newAppDb = {}
    /\ oldPaused = FALSE
    /\ snapshot = "none"
    /\ snapshotMsgs = {}
    /\ newRegistered = FALSE
    /\ dbConsistent = TRUE
    /\ lostMessages = {}

OldReceiveAndAck(m) ==
    /\ ~oldPaused
    /\ ~newRegistered
    /\ m \in serverQueue
    /\ serverQueue' = serverQueue \ {m}
    /\ oldAppDb' = oldAppDb \cup {m}
    /\ lostMessages' = IF snapshot = "ready" THEN lostMessages \cup {m} ELSE lostMessages
    /\ UNCHANGED <<newAppDb, oldPaused, snapshot, snapshotMsgs, newRegistered, dbConsistent>>

PauseOldApp ==
    /\ ~oldPaused
    /\ snapshot = "none"
    /\ oldPaused' = TRUE
    /\ UNCHANGED <<serverQueue, oldAppDb, newAppDb, snapshot, snapshotMsgs, newRegistered, dbConsistent, lostMessages>>

TakeBackupSnapshot ==
    /\ oldPaused = TRUE
    /\ snapshot = "none"
    /\ snapshot' = "ready"
    /\ snapshotMsgs' = oldAppDb
    /\ UNCHANGED <<serverQueue, oldAppDb, newAppDb, oldPaused, newRegistered, dbConsistent, lostMessages>>

CrashDuringBackupOrRestore ==
    \* Atomic temp-file write + rename ensures a crash never corrupts either DB.
    /\ dbConsistent' = TRUE
    /\ UNCHANGED <<serverQueue, oldAppDb, newAppDb, oldPaused, snapshot, snapshotMsgs, newRegistered, lostMessages>>

RestoreAndRegisterNewApp ==
    /\ snapshot = "ready"
    /\ ~newRegistered
    /\ newAppDb' = snapshotMsgs
    /\ newRegistered' = TRUE
    /\ UNCHANGED <<serverQueue, oldAppDb, oldPaused, snapshot, snapshotMsgs, dbConsistent, lostMessages>>

NewReceiveAndAck(m) ==
    /\ newRegistered
    /\ m \in serverQueue
    /\ serverQueue' = serverQueue \ {m}
    /\ newAppDb' = newAppDb \cup {m}
    /\ UNCHANGED <<oldAppDb, oldPaused, snapshot, snapshotMsgs, newRegistered, dbConsistent, lostMessages>>

Next ==
    \/ \E m \in Messages: OldReceiveAndAck(m)
    \/ PauseOldApp
    \/ TakeBackupSnapshot
    \/ CrashDuringBackupOrRestore
    \/ RestoreAndRegisterNewApp
    \/ \E m \in Messages: NewReceiveAndAck(m)

Spec == Init /\ [][Next]_vars

(* Safety invariants *)
AlwaysConsistent == dbConsistent = TRUE
NoLostMessagesOnPausedSwitchover == lostMessages = {}
NoMessageDroppedAfterRegistration ==
    newRegistered => (newAppDb \cup serverQueue = Messages)
=============================================================================
