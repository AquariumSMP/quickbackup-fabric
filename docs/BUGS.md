# Known bugs

## Pending restore can target a different backup after slot rotation

- Issue: https://github.com/AquariumSMP/worldkeep/issues/1
- Severity: high
- Affected version: 1.0.0
- Status: fixed in 1.0.1.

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

- Issue: https://github.com/AquariumSMP/worldkeep/issues/2
- Severity: medium
- Affected version: 1.0.0
- Status: fixed in 1.0.1.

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
final save. Set it to cover the remaining copy and the save. An interrupt does not end the wait.

**Regression test.** `python3 tests/e2e.py shutdown`: `stop` during a 256 MiB zip backup must log `Backup created`
before `Saving worlds` and leave a valid zip; auto-upload must be skipped; a failing copy must not block the final
save. It does not cover a copy that fails while the wait is in progress, a crash longer than the watchdog limit, or an IO stall.

## Reload can leave a pending restore pointing at another backup folder

- Issue: https://github.com/AquariumSMP/worldkeep/issues/6
- Severity: medium
- Affected version: 1.0.0
- Status: fixed in 1.0.1.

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

## `/stop` during the restore countdown can still restore or hang the process

- Severity: high
- Affected versions: 1.0.0, 1.0.1
- Status: fixed in 1.0.2.

**Impact.** When shutdown lasted longer than what was left of the countdown, the restore started anyway. In `restart`
mode the process never exited (the world was not touched); in `inplace` mode the server restored and started again,
ignoring the `/stop`.

**Cause.** Nothing stopped the countdown at shutdown, and `server.execute()` runs inline once the server is stopped,
so `tick()` kept running on the timer thread.

**Workaround.** `/qb abort` before `/stop`.

**Fix.** `tick()` cancels the countdown when the server is no longer running.

**Regression test.** `python3 tests/e2e.py stop` (holds the server thread in `shutdown()` with `jdb`).

## A file that changes during a plain backup makes it impossible to restore

- Severity: medium
- Affected versions: 1.0.0, 1.0.1
- Status: fixed in 1.0.2.

**Impact.** A `plain` backup was reported as created, but restoring it failed with `backup size mismatch`.

**Cause.** The recorded size was that of the source file before copying it, not that of the copy.

**Workaround.** `zip` format. Backups already made with a wrong size stay refused.

**Fix.** The size of each copy is recorded.

**Regression test.** `BackupManagerTest.fileGrowingDuringPlainBackupCanStillBeRestored`.

## A broken config file silently starts the server with default settings

- Severity: medium
- Affected versions: 1.0.0, 1.0.1
- Status: fixed in 1.0.2.

**Impact.** Only a log line showed it: scheduled backups off, default permissions, and default `backup_path` (also used
to roll back an interrupted restore).

**Cause.** `onInitialize` caught the load error and continued with defaults.

**Fix.** The server does not start until the file is fixed or deleted. `/qb reload` keeps the old config, as before.

**Regression test.** `python3 tests/e2e.py config`.

## An inplace restore with players online keeps their current data or hangs the server

- Severity: high
- Affected versions: 1.0.0, 1.0.1, 1.0.2 (`restore_mode: "inplace"` only)
- Status: fixed in 1.1.0.

**Impact.** Players connected when the restore started came back with the position, inventory, ender chest, XP, game
mode and effects from just before the restore, not those of the backup. The rest of the world was restored, so items
could be duplicated or lost. Statistics and advancements were restored correctly. With several players the server could
instead hang right after `Done`, with the restored world already in place.

**Cause.** `ServerNetworkIo` survives the restart and still listed the old connections. Its first tick ran their
disconnect, and `PlayerManager.remove` saved the old player entities into the restored `playerdata/`. It is a race: if
the socket closes fast enough, vanilla handles the disconnect during the shutdown, before the swap. But then
`PlayerManager.disconnectAllPlayers`, which loops by index over the list it is shrinking, skips the next player, whose
connection stays open: the first tick ticked that player in the old, closed world and waited forever for a chunk.

**Workaround.** `restore_mode: "restart"`, or have everyone leave before the countdown ends.

**Fix.** `rerun()` closes and drops the old connections before the server starts again.

**Regression test.** `python3 tests/e2e.py inplace` (8 players online; their files must equal the slot's afterwards).

## With C2ME, a restore in restart mode is not applied

- Severity: high
- Affected versions: 1.0.0 to 1.1.0 (`restore_mode: "restart"`, with C2ME or another mod that exits the JVM)
- Status: fixed in 1.1.1.

**Impact.** The server stopped but came back with the old world, without any error in the log. `/rfm restore` and
`/rfm remove` were affected too. If the process died between the two renames, the next boot rolled the restore back.

**Cause.** The files were swapped by a separate thread after the server thread had ended. C2ME calls `System.exit` at
that moment, which does not wait for other threads.

**Workaround.** `restore_mode: "inplace"`.

**Fix.** The swap runs on the server thread, in `SERVER_STOPPED`, after the handlers of all other mods. The separate
thread remains only for a final save that crashes, because then `SERVER_STOPPED` is not fired.

**Regression test.** `python3 tests/e2e.py restart` (the swap must be logged by the server thread).

## With carpet-fixes, nobody can join an offline-mode server after an inplace restore

- Severity: high for servers with `online-mode=false` (for example behind a proxy); no effect with `online-mode=true`
- Affected versions: 1.0.0 to 1.1.0 (`restore_mode: "inplace"`, with carpet-fixes)
- Status: fixed in 1.1.1.

**Impact.** After the restore the server asked every client to authenticate: players without a session could not join.

**Cause.** carpet-fixes has an `onlineMode` rule (default `true`). At boot it waits for the worlds to load before
applying defaults, but its "worlds are loaded" flag is never cleared, so the second start in the same process applied
`true` over `server.properties`.

**Workaround.** `restore_mode: "restart"`, or a full restart after the restore.

**Fix.** The flag is cleared before the server starts again.

**Regression test.** None with carpet-fixes itself (tested by hand); `python3 tests/e2e.py inplace` checks that a player
can join again after a restore.

## With Carpet bots, the server can crash right after an inplace restore

- Severity: medium
- Affected versions: 1.0.0 to 1.1.0 (`restore_mode: "inplace"`)
- Status: fixed in 1.1.1.

**Impact.** About 1 in 20 inplace restores crashed in the first tick (`"lastSpawner" is null` in Carpet's
`SpawnReporter`) if a fake player was back before that tick (EssentialAddons' `reloadFakePlayers`) and was subscribed to
the `mobcaps` logger (`defaultLoggers`). The restored world was already in place, so starting the server again was enough.
Carpet TIS Addition for 1.20.1 has its own fix for the Carpet side.

**Cause.** The tick counter kept its old value. Carpet updates that display every 20 ticks, and before the first tick
ends there is no mob-spawning data yet. In a new server the first tick is number 1, so it never happens.

**Workaround.** `restore_mode: "restart"`.

**Fix.** The tick counter starts at 0 again.

**Regression test.** None automated (the e2e server has no Carpet). Tested by setting the counter to 19 with `jdb`
before the restart: it always crashed before the fix, and does not after it.

## With RCON or query enabled, the process never exits after an inplace restore

- Severity: high
- Affected versions: 1.0.0 to 1.1.0 (`restore_mode: "inplace"` with `enable-rcon=true` or `enable-query=true`)
- Status: fixed in 1.1.1.

**Impact.** After an inplace restore, `/stop` saved the world but the process stayed alive, so a restart script or panel
waited forever. The world was not affected.

**Cause.** Vanilla stops both listeners in `exit()`, after the point where the server is started again. The old ones kept
their ports, the new ones could not start, and nothing stopped the old (non-daemon) threads at the end.

**Workaround.** Kill the process once `All dimensions are saved` is logged, or `restore_mode: "restart"`.

**Fix.** The listeners are stopped before the server starts again.

**Regression test.** `python3 tests/e2e.py inplace` (RCON and query are now enabled in every scenario).

## A stalled R2 upload blocks every later backup

- Severity: high if `auto_upload` is on
- Affected versions: 1.0.0 to 1.1.0
- Status: fixed in 1.1.1.

**Impact.** If the connection died during an upload, it could wait forever. Until a restart, backups (also scheduled
ones), restores and `/rfm` were refused with "Another operation is in progress".

**Cause.** The HTTP request had no time limit.

**Workaround.** Restart the server.

**Fix.** 30 s to connect, and 10 minutes plus 1 s per 100 KB for the upload; after that it fails with a message.

**Regression test.** `R2UploaderTest.aServerThatNeverAnswersDoesNotBlockForever`.

## Smaller fixes in 1.1.1

- Temp files left by a killed process (`upload_*.zip`, as big as the world, and `tmp_new`) are deleted at the next boot.
- If saving the world before a backup throws an unexpected exception (a mod), autosave is turned on again and backups
  are not blocked.
- The config file is only written when something changes, not on every boot, and an empty one (typical after a power cut)
  stops the boot like any other broken config, instead of silently using the defaults. (Since 1.2.0 an empty one starts
  with the defaults again, but with a warning.)
