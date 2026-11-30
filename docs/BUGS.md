# Known bugs

## Pending restore can target a different backup after slot rotation

- Issue: https://github.com/judamar/quickbackup-fabric/issues/1
- Severity: high
- Affected version: 1.0.0
- Status: fixed in the pending-restore pull request; not released yet.

**Impact.** `/qb back N` remembered only the slot number. A backup (manual or scheduled) between `/qb back` and
`/qb confirm` shifts the slots, so confirming could restore a different backup than the one shown, replacing the live
world (the old one stays in `qb_multi/overwrite/` until the next restore).

**Cause.** `back()` stored only `pendingSlot` and its expiry; `confirm()` only checked that the slot existed.

**Reproduction.** `make A`, `make B`, `back 2`, `make C`, `confirm` within 60 s: the countdown started for slot 2,
which was no longer A. Abort the countdown when reproducing.

**Workaround (before the fix).** After any backup that ran following `/qb back`, check `/qb list` and run `/qb back` again.

**Fix.** Starting a backup cancels the pending restore and tells the players to run `/qb back` again. If the backup
then fails, the restore stays cancelled (the safe choice). An expired pending restore is cleared without a message.
`/qb reload` does not clear it: if `backup_path` changes, the number can point to another backup (not reproduced, not
covered by this fix).

**Regression test.** `python3 tests/e2e.py pending` (manual and scheduled backup between `back` and `confirm`).

## Server shutdown can save the world while a backup is being copied

- Issue: https://github.com/judamar/quickbackup-fabric/issues/2
- Severity: medium
- Affected version: 1.0.0
- Status: fixed in the shutdown pull request; not released yet.

**Impact.** Stopping the server during a backup let vanilla's final save run in parallel with the copy. In the e2e
test the backup thread is a daemon, so the JVM could also exit before the copy finished and the backup was lost.
**No corruption or failed restore was demonstrated**: only the overlap was observed in a log.

**Cause.** Nothing waited for the copy at shutdown. `save-off` does not prevent the final save (vanilla re-enables
saving before it), and once the server has stopped the completion callback runs inline on the IO thread.

**Workaround (before the fix).** Wait for `Backup created` or `Backup failed` before stopping, and do not rely on a
backup that overlapped a shutdown.

**Fix.** The `SERVER_STOPPING` handler waits for the backup (including its completion callback) before vanilla writes
the world, then cancels the schedule. During the wait it refreshes the server watchdog's time reference. Other mods'
handlers may run before or after this one; only the order against vanilla's save is guaranteed. `auto_upload` is
skipped while stopping (run `/qb upload 1` after the restart). Tradeoff: a stuck disk delays shutdown indefinitely,
and a supervisor with a short stop timeout (for example systemd `TimeoutStopSec`) may SIGKILL the process before the
final save. Set it to cover the remaining copy and the save. If the wait is interrupted, the save goes ahead and may
overlap the copy.

**Regression test.** `python3 tests/e2e.py shutdown`: `stop` during a 256 MiB zip backup must log `Backup created`
before `Saving worlds` and leave a valid zip; auto-upload must be skipped; a failing copy must not block the final
save. It does not cover a copy that fails while the wait is in progress, a crash longer than the watchdog limit, or an IO stall.
