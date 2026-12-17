# Deleted-message cleanup (TrailBlazer Beta)

## Scope

SQLite can retain older encrypted page versions in its write-ahead log (WAL) after a message is no longer visible. This opt-in hardening is intended to shorten that window in Collie's live, local database files. It does not erase older backups, attachments as a separate storage layer, copies held by another device, or storage blocks outside SQLite's control.

Keep WAL and SQLCipher enabled. A normal checkpoint can leave old frames in the WAL; a successful truncating checkpoint is the relevant check. Search index cleanup is separate: an empty WAL alone does not establish that the full-text index has dropped deleted terms. FTS5 secure deletion removes only the newest index entry for a message, and every message update leaves an older one behind. Each cleanup pass therefore merges the whole index before the checkpoint, in short transactions, and at most once every 20 seconds. A merge that runs out of time, or a failed checkpoint, leaves the pass pending.

Attachment files are unlinked as their rows are removed, so cleanup does not move thread updates into a transaction that unlinks them: a failed update there would bring back messages whose files are gone. Thread previews are rewritten in a later transaction that records cleanup again. If the process dies in between, the next pass rewrites every preview built from a message that no longer exists before it acknowledges the delete. That recovery only rewrites or clears previews: it never deletes a chat, its remaining rows or its drafts, so a chat left empty stays with an empty preview.

Recording cleanup never fails a delete. The marker is written in its own statement after the delete commits, because an error such as a full disk or an I/O failure rolls back the whole transaction it happens in, after attachment files are already unlinked. If the marker cannot be written, or the process dies between the commit and the write, the delete stands and nothing schedules a pass for it. A failed write logs a warning. The next recorded delete schedules a pass, which covers the whole database.

## Release verification

Use disposable accounts and synthetic messages only. Test matching app and instrumentation builds from the same commit.

API 35 CI runs the toggle check, a standalone SQLCipher busy-checkpoint fixture, and an offline test that inserts, searches, and deletes synthetic messages through Collie’s actual database. The live test checks Stable gating, a generation for each synced batch and thread rewrite, asynchronous completion on Beta, and preservation of a surviving searchable message. The separate Beta emulator restart test force-stops an offline, disposable app with a committed bulk deletion and a pending generation, then checks the normal cold-start resume, all 151 surviving messages, the attachment bytes, reactions, full-text consistency, and database integrity. The separate upgrade workflow builds the last schema-335 Beta and the candidate with the same disposable debug signer, then installs the candidate over the populated baseline without clearing app data. It compares all 82 fixture messages, attachment bytes, reactions and search results, checks the schema transition and runs database, foreign-key and search-index consistency checks. It is not a test of the production signing or update channel.

- Stable: the control is absent and new cleanup work is not scheduled.
- Beta: the control is off by default in Settings → Collie → Hardening, and the choice survives restart.
- Enabled Beta: exercise local deletion, disappearing-message expiry, delete-for-everyone, and conversation/bulk deletion. Include a second message that must survive and remain searchable.
- Hold a reader open during cleanup. Verify unsuccessful truncation leaves cleanup pending, then release the reader and verify a later attempt succeeds. Repeat with an app restart while work is pending and with a second deletion arriving during cleanup.
- Verify deleted message content and search hits are absent (allowing the tombstone row with `DELETED_BY` set and `BODY` cleared for delete-for-everyone), checkpoint results are checked, and the WAL is truncated under quiet conditions (after acknowledgment, the WAL may hold only the single anonymous metadata frame from `collie_schema_meta_deleted_cleanup` with no message data). Do not equate absence from the UI or from an ordinary query with absence of residual pages.
- Record cleanup latency and UI responsiveness during normal use and a bulk deletion. Do not run checkpointing on the UI thread.

No physical secure-erasure claim follows from these checks.
