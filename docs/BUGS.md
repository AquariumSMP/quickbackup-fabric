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
`/qb reload` is handled separately (see below).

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

## Reload can leave a pending restore pointing at another backup folder

- Issue: https://github.com/judamar/quickbackup-fabric/issues/6
- Severity: medium
- Affected version: 1.0.0
- Status: fixed in the reload pull request; not released yet.

**Impact.** `/qb reload` replaced the config and manager but kept the pending restore, and it was allowed during the
countdown. If `backup_path` changed, the slot number could mean a different backup. It needs an admin to change the
config and reload inside the 60 s window or the 10 s countdown.

**Cause.** `reload()` checked only `busy || stopping` and never cleared `pendingSlot`; `tick()` reads the manager when
the countdown ends.

**Observed.** In a disposable server, both the reload after `back` followed by `confirm`, and the reload during the
countdown, were accepted and the countdown ran. Those runs were killed before it ended: the contents of a wrong
restore were not checked.

**Workaround (before the fix).** `/qb abort` before changing `backup_path` and reloading, or run `/qb back` again after.

**Fix.** `reload` is refused while a countdown runs (like the other commands; `/qb abort` first). A successful reload
cancels the pending restore and tells the players to run `/qb back` again. A failed reload keeps the old config and the
pending restore.

**Regression test.** `python3 tests/e2e.py reload` (pending restore, reload during the countdown, failed reload).
