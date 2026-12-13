---------------------------- MODULE DatabaseOpen ----------------------------
(***************************************************************************)
(* What happens to signal.db when Collie opens it, upgrades it, restores a *)
(* backup into it, or is killed while doing so.                            *)
(*                                                                         *)
(* Only committed state survives a kill, so each action below is one       *)
(* database transaction in the app. check.py fills the constants from the  *)
(* Kotlin source, so a new Signal migration reaches the model by itself.   *)
(***************************************************************************)
EXTENDS Integers, FiniteSets

CONSTANTS
  Target,         \* SignalDatabaseMigrations.DATABASE_VERSION
  Future,         \* the newest Signal version to imagine after that
  AddsColumn,     \* Signal migrations that fail if they are run twice
  Rebuilds,       \* imagined future migrations that recreate the message table
  LegacyMin, LegacyMax, LegacyTarget,   \* the Beta repair turns versions 334..335 into 333
  \* Design choices. check.py reads the code for what it does today, then flips them.
  RepairChecksCollieVersion,   \* the repair skips databases that have collie_schema_meta
  RepairChecksCollieColumns,   \* the repair skips databases without Collie's columns
  RestoreFinishesRepair,       \* a restored Beta backup is repaired in the restore's own transaction
  OpenChecksColumns            \* opening compares the real columns, not only the recorded version

VARIABLES
  version,   \* PRAGMA user_version
  signal,    \* Signal migrations whose effect is really in the schema
  columns,   \* Collie's columns that are really there
  collie,    \* schema_version in collie_schema_meta; 0 when the table is missing
  app,       \* the Signal version the installed app wants
  process    \* "closed", "upgrading", "open", "refused" or "stuck"

db   == <<version, signal, columns, collie>>
vars == <<db, app, process>>

Provenance == "source_kind, source_device_id"
Expiry     == "local_event_expires_at"
AllColumns == {Provenance, Expiry}

Shared    == 333   \* the last Signal version before Beta went its own way

Stable333 == /\ version = Shared /\ columns = {} /\ collie = 0
Beta334   == /\ version = 334 /\ columns = {Provenance} /\ collie = 0
Beta335   == /\ version = 335 /\ columns = AllColumns /\ collie = 0

Init ==
  /\ signal = {}
  /\ app = Target
  /\ process = "closed"
  /\ Stable333 \/ Beta334 \/ Beta335

(* SignalDatabase.onConfigure -> recoverLegacyBetaDatabase *)
LooksLikeBeta ==
  /\ version \in LegacyMin..LegacyMax
  /\ RepairChecksCollieVersion => collie = 0
  /\ RepairChecksCollieColumns =>
       IF version = 334 THEN columns # {} ELSE columns = AllColumns

Configure ==
  /\ process = "closed"
  /\ process' = "upgrading"
  /\ IF LooksLikeBeta
       THEN /\ version' = LegacyTarget
            /\ columns' = AllColumns
            /\ collie' = 2
            /\ UNCHANGED signal
       ELSE UNCHANGED db
  /\ UNCHANGED app

(* SignalDatabaseMigrations.migrate: one transaction for each version *)
SignalMigration ==
  /\ process = "upgrading"
  /\ version < app
  /\ LET next == version + 1 IN
       IF next \in AddsColumn /\ next \in signal
         THEN process' = "stuck" /\ UNCHANGED db     \* duplicate column name
         ELSE /\ version' = next
              /\ signal' = signal \union {next}
              /\ columns' = IF next \in Rebuilds THEN {} ELSE columns
              /\ UNCHANGED <<collie, process>>
  /\ UNCHANGED app

(* CollieDatabaseMigrations.migrate, from onUpgrade or onOpen *)
CollieMigration ==
  /\ process = "upgrading"
  /\ version = app
  /\ collie < 2 \/ (OpenChecksColumns /\ columns # AllColumns)
  /\ LET next == IF collie < 2 THEN collie + 1 ELSE 2 IN
       /\ collie' = next
       /\ columns' = IF OpenChecksColumns /\ next = 2 THEN AllColumns
                     ELSE columns \union (IF next = 1 THEN {Provenance} ELSE {Expiry})
  /\ UNCHANGED <<version, signal, app, process>>

Opened ==
  /\ process = "upgrading"
  /\ version = app
  /\ collie = 2
  /\ OpenChecksColumns => columns = AllColumns
  /\ process' = "open"
  /\ UNCHANGED <<db, app>>

(* An older app on a newer database: onDowngrade throws and changes nothing *)
Refused ==
  /\ process = "upgrading"
  /\ version > app
  /\ process' = "refused"
  /\ UNCHANGED <<db, app>>

Kill ==
  /\ process \in {"upgrading", "open", "refused"}
  /\ process' = "closed"
  /\ UNCHANGED <<db, app>>

(* FullBackupImporter commits, then runPostBackupRestoreTasks upgrades without onConfigure *)
RestoreBackup ==
  /\ process = "open"
  /\ process' = "upgrading"
  /\ signal' = {}
  /\ version' = Shared
  \* A backup from Stable, or one from Beta 335. The importer ignores collie_schema_meta in the backup itself.
  /\ \/ columns' = {} /\ collie' = 0
     \/ columns' = AllColumns /\ collie' = (IF RestoreFinishesRepair THEN 2 ELSE 0)
  /\ UNCHANGED app

ChangeApp ==
  /\ process = "closed"
  /\ app' \in Target..Future
  /\ UNCHANGED <<db, process>>

Next == \/ Configure \/ SignalMigration \/ CollieMigration \/ Opened
        \/ Refused \/ Kill \/ RestoreBackup \/ ChangeApp

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* No route leads to a database that fails on every open. *)
NeverStuck == process # "stuck"

(* The version number never claims a Signal migration that did not run. *)
NothingSkipped == collie > 0 => (Shared + 1)..version \subseteq signal

(* Whenever the app is running, it has every column it is about to query. *)
OpenIsComplete ==
  process = "open" => /\ version = app
                      /\ signal = (Shared + 1)..app
                      /\ columns = AllColumns
                      /\ collie = 2

(* The repair only ever rewinds a database Signal's own migrations never touched. *)
RepairOnlyOldBeta == LooksLikeBeta /\ process = "closed" => signal = {}
=============================================================================
