------------------------- MODULE LockAndRecents -------------------------
(*
 * Models Collie Android's passphrase lock, biometric screen lock, grace timeout,
 * process death, and Android Recents screenshot protection (PR #490).
 * Core safety invariants:
 *   1. Whenever either passphrase lock or biometric lock is enabled, Android
 *      recents previews are disabled (recentsScreenshotAllowed = FALSE).
 *   2. UI content is never visible while locked.
 *   3. Process death or grace timeout expiry forces locked = TRUE whenever
 *      any lock is enabled.
 *)

VARIABLES
    passphraseEnabled,
    biometricEnabled,
    screenSecurityEnabled,
    locked,
    inGraceWindow,
    contentVisible,
    recentsScreenshotAllowed

vars == <<passphraseEnabled, biometricEnabled, screenSecurityEnabled,
          locked, inGraceWindow, contentVisible, recentsScreenshotAllowed>>

AnyLock == passphraseEnabled \/ biometricEnabled

RecentsAllowed(p, b, s) == ~(p \/ b \/ s)

Init ==
    /\ passphraseEnabled \in BOOLEAN
    /\ biometricEnabled \in BOOLEAN
    /\ screenSecurityEnabled \in BOOLEAN
    /\ locked = AnyLock
    /\ inGraceWindow = FALSE
    /\ contentVisible = ~locked
    /\ recentsScreenshotAllowed = RecentsAllowed(passphraseEnabled, biometricEnabled, screenSecurityEnabled)

TogglePassphrase ==
    /\ ~locked /\ ~inGraceWindow
    /\ passphraseEnabled' = ~passphraseEnabled
    /\ locked' = FALSE
    /\ inGraceWindow' = FALSE
    /\ contentVisible' = TRUE
    /\ recentsScreenshotAllowed' = RecentsAllowed(passphraseEnabled', biometricEnabled, screenSecurityEnabled)
    /\ UNCHANGED <<biometricEnabled, screenSecurityEnabled>>

ToggleBiometric ==
    /\ ~locked /\ ~inGraceWindow
    /\ biometricEnabled' = ~biometricEnabled
    /\ locked' = FALSE
    /\ inGraceWindow' = FALSE
    /\ contentVisible' = TRUE
    /\ recentsScreenshotAllowed' = RecentsAllowed(passphraseEnabled, biometricEnabled', screenSecurityEnabled)
    /\ UNCHANGED <<passphraseEnabled, screenSecurityEnabled>>

ToggleScreenSecurity ==
    /\ ~locked /\ ~inGraceWindow
    /\ screenSecurityEnabled' = ~screenSecurityEnabled
    /\ recentsScreenshotAllowed' = RecentsAllowed(passphraseEnabled, biometricEnabled, screenSecurityEnabled')
    /\ UNCHANGED <<passphraseEnabled, biometricEnabled, locked, inGraceWindow, contentVisible>>

Unlock ==
    /\ locked = TRUE
    /\ locked' = FALSE
    /\ inGraceWindow' = FALSE
    /\ contentVisible' = TRUE
    /\ UNCHANGED <<passphraseEnabled, biometricEnabled, screenSecurityEnabled, recentsScreenshotAllowed>>

BackgroundApp ==
    /\ ~locked
    /\ AnyLock
    /\ contentVisible' = FALSE
    /\ inGraceWindow' = TRUE
    /\ UNCHANGED <<passphraseEnabled, biometricEnabled, screenSecurityEnabled, locked, recentsScreenshotAllowed>>

GraceExpires ==
    /\ inGraceWindow = TRUE
    /\ AnyLock
    /\ inGraceWindow' = FALSE
    /\ locked' = TRUE
    /\ contentVisible' = FALSE
    /\ UNCHANGED <<passphraseEnabled, biometricEnabled, screenSecurityEnabled, recentsScreenshotAllowed>>

ResumeWithinGrace ==
    /\ inGraceWindow = TRUE
    /\ ~locked
    /\ inGraceWindow' = FALSE
    /\ contentVisible' = TRUE
    /\ UNCHANGED <<passphraseEnabled, biometricEnabled, screenSecurityEnabled, locked, recentsScreenshotAllowed>>

ProcessDeath ==
    /\ locked' = AnyLock
    /\ inGraceWindow' = FALSE
    /\ contentVisible' = ~locked'
    /\ UNCHANGED <<passphraseEnabled, biometricEnabled, screenSecurityEnabled, recentsScreenshotAllowed>>

Next ==
    \/ TogglePassphrase
    \/ ToggleBiometric
    \/ ToggleScreenSecurity
    \/ Unlock
    \/ BackgroundApp
    \/ GraceExpires
    \/ ResumeWithinGrace
    \/ ProcessDeath

Spec == Init /\ [][Next]_vars

(* Safety invariants *)
LockedNeverShowsContent == locked => ~contentVisible
LockOrSecurityHidesRecents == (passphraseEnabled \/ biometricEnabled \/ screenSecurityEnabled) => ~recentsScreenshotAllowed
GraceImpliesNoVisibleContent == inGraceWindow => ~contentVisible
=============================================================================
