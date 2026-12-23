# Worldkeep (Fabric 1.19.4)

Backups and region files for a Minecraft server: a **server-only** Fabric 1.19.4 mod with multi-slot backups (`/qb`),
scheduled backups, upload to Cloudflare R2 and save/restore of single regions (`/rfm`). It is a port of the MCDReforged
plugins [QuickBackupM](https://github.com/TISUnion/QuickBackupM) and
[RegionFileManager](https://github.com/judamar/RegionFileManager). GPL-3.0 licensed, like QuickBackupM. This is the git branch `1.19.4`; the Minecraft 1.20.1 version lives in `main`.

## Build

Requires JDK 17.

```
./gradlew build
```

The jar ends up in `build/libs/worldkeep-1.2.0+1.19.4.jar`. Drop it in `mods/` together with Fabric API.

**Upgrading from QuickBackup** (the name up to 1.0.2): delete the old `quickbackup-fabric-*.jar` from `mods/`; the game does
not start with both. The commands, `config/QuickBackupM.json` and the backups in `qb_multi/` stay the same.

> Use `./gradlew` (Gradle 8.5), not a newer system `gradle`: Loom 1.3 may not work with it.

Tests: `./gradlew build` also runs the unit tests (JUnit). `python3 tests/e2e.py [scenario ...]` starts the dev server
in a temporary directory and checks the schedule, `/rfm` and both restore modes end to end (needs Python 3, JDK 17 with `jdb` and a POSIX
system; it never touches `run/`). CI runs both.

## Commands

Players type `/qb ...`; the server console types `qb ...`. Slots go from 1 to `max_slots` (at most 5).

| Command | Default level | Details and example |
|---|---:|---|
| `/qb` | 0 | Shows help; uses the `list` permission. |
| `/qb make [comment]` | 2 | The comment can contain spaces; default is empty. Uses the first empty slot, otherwise the highest-numbered unprotected one; if all are protected, it fails. Earlier slots shift up. A successful manual backup restarts the schedule. `/qb make before the dragon fight` |
| `/qb back [slot]` | 2 | Slot defaults to 1. Only prepares the restore and starts the 60 s confirmation window. Running it successfully again replaces the pending choice. Starting any backup (manual or scheduled) or a successful `/qb reload` cancels it, because the slots may change: run `/qb back` again afterwards. `/qb back 2` |
| `/qb confirm` | 2 | No arguments. Starts the 10 s countdown for the pending restore (refused if a backup started or the config was reloaded since `/qb back`); the restore then stops the server. |
| `/qb abort` | 2 | No arguments. Cancels a pending restore or countdown, but not once the server is stopping. |
| `/qb del [slot]` | 2 | Slot defaults to 1. **Deletes immediately, without confirmation, even if the slot is protected.** Leaves a gap that the next backup fills. `/qb del 3` |
| `/qb rename <slot> <comment>` | 2 | Both are required; the comment can contain spaces. `/qb rename 2 stable base` |
| `/qb list` | 0 | Lists slots up to `max_slots` with date, size, format and comment, and mentions hidden slots. Clicking a row suggests `/qb back N`. |
| `/qb upload [slot]` | 2 | Slot defaults to 1. Needs R2 (see below); overwrites the same object key each time. `/qb upload 2` |
| `/qb reload` | 3 | No arguments. Reloads `config/QuickBackupM.json` (adding missing keys), then restarts the schedule timer if scheduling is enabled; otherwise it stays off. Cancels a pending restore. Refused during a backup, upload, countdown or stop (use `/qb abort` first); a config that fails to load keeps the old config and the pending restore. |

Stopping the server during a backup waits for the copy to finish before the world is saved. This can delay
shutdown, so the supervisor's stop timeout (for example systemd `TimeoutStopSec`) must cover the remaining copy **and**
the final save, or the process may be killed before it saves. `auto_upload` is skipped while the server is stopping
(run `/qb upload 1` after the restart); a manual or already running upload can still be interrupted when the JVM exits.

Known bugs and their fixes are listed in [docs/BUGS.md](docs/BUGS.md).

Typical restore: `/qb list`, `/qb back 2`, read the prompt, `/qb confirm` (or `/qb abort`). The two restore modes, the
`qb_multi/overwrite/` folder and the external restarter that `restart` mode needs are explained in
[How a restore works](#how-a-restore-works). A failed restore in `restart` mode still exits the process; the world is
left untouched or rolled back, and the error is in the log.

Notes:
- Permission keys match the subcommand names, in `minimum_permission_level`. **Every subcommand sits under the root
  `/qb` node, which uses the `list` permission, so a user needs both that level and the subcommand's level.** Raising
  `list` can therefore block the other commands. After changing permissions in-game a player's suggestions may be out
  of date until their command tree refreshes, but the server always checks the current level.
- A pending restore is shared by the whole server, not tied to a player: anyone with permission can confirm or abort it.
- `make`, `back`, `confirm`, `del`, `rename` and `upload` are refused while another operation (backup, upload,
  countdown, stop) is running. `reload` is refused in the same situations.
  `list` always works. `abort` can cancel a pending restore even during a backup or upload.

### Region files (`/rfm`)

Port of the MCDReforged plugin [RegionFileManager](https://github.com/judamar/RegionFileManager): save, restore or remove a
single region (512x512 blocks) without touching the rest of the world. All of it needs level 3 (permission key `rfm`).

| Command | Details and example |
|---|---|
| `/rfm save <x> <z> <dim> <name>` | Saves the region to `qb_multi/regions/<name>/`. Names use letters, digits, `-` and `_`, and are never overwritten. `/rfm save 0 -1 0 spawn` |
| `/rfm restore <name>` | 10 s countdown, then stops the server and puts the saved region back where it came from. |
| `/rfm remove <x> <z> <dim>` | 10 s countdown, then stops the server and takes the region out of the world, so it generates again. |
| `/rfm list` | Lists the saved regions. Clicking a row suggests `/rfm restore <name>`. |
| `/rfm del <name>` | **Deletes a saved region immediately, without confirmation.** |
| `/rfm abort` | Cancels the countdown (same as `/qb abort`). |

`x` and `z` are region coordinates: the block coordinate divided by 512, rounded down (F3 shows them as `r.x.z.mca`).
`dim` is `-1` for the Nether, `0` for the Overworld and `1` for the End.

- The server stops and comes back (or exits) according to `restore_mode`, as with `/qb`.
- A region is its blocks (`region/`), its mobs and other entities (`entities/`), its villager and portal data (`poi/`) and
  the separate files of oversized chunks. They are always moved together.
- The files that a restore or removal takes out are kept as the saved region `_replaced`, until the next one:
  `/rfm restore _replaced` undoes it.
- Player data is not part of a region: items that players took out of it before a restore are duplicated.
- If the process is killed halfway, the next boot puts the previous files back before the world loads. If it cannot,
  the server does not start and the log says where the files are.
- Regions saved by the original plugin (`regions_folder/`) are not imported.

## How a restore works

Same flow as [Textile Backup](https://github.com/Szum123321/textile_backup). `/qb confirm` starts a 10 s countdown
(`/qb abort` cancels it); at the end the server stops and:

1. While the server shuts down, the slot is extracted/copied into a temp folder `qb_restore_*` inside the server folder
   and verified (size and a SHA-256 hash of every file and its path, recorded when the backup was made). If verification fails the error is logged and
   the world is **not touched**.
2. Once the server has stopped (world saved, session lock released), the current world is moved to
   `qb_multi/overwrite/` and the staged one is moved into place. If anything fails the original world is moved
   back. The temp folder is always deleted. The current world is never deleted: it is only renamed.
3. What happens next depends on `restore_mode`:
   - `"restart"` (default): the process exits with code 0. **The server must be restarted externally** (e.g.
     systemd `Restart=always`, or a start-script loop), exactly as with Textile Backup.
   - `"inplace"`: the process keeps running and the same server is started again by itself, so no external
     restarter is needed (like QuickBackupM-Fabric's default auto-restart). See below.

Notes:
- `qb_multi/overwrite/` always holds the world that was replaced by the *last* restore (it is replaced at the start
  of every restore).
- `backup_path` must be on the same filesystem as the world (the swap is done with renames).
- Backups made before 1.2.0 have no hash: only their size is checked. To restore a damaged backup anyway, delete `"hash"`
  from the `info.json` in its folder (and set `"size"` to 0 if the size is wrong too). `/rfm` regions are verified the same
  way, but their size cannot be skipped.
- Plain slots are verified by re-applying `ignored_files`; if that list changed since the backup was made the sizes
  differ and the restore is refused.

### Crash safety

- Nothing is written before the countdown ends, so a `/stop` or crash during the countdown cancels the restore.
- A `qb_restore_*` folder left by a process killed while staging is deleted at the next boot; the world was never touched.
- Just before the two renames a marker `qb_multi/swap_in_progress` is written, and removed after them. If the process
  is killed in between (the world could be missing, and vanilla would generate a fresh one), the next boot rolls
  back **before the world loads**: the old world is moved back from `qb_multi/overwrite/` and the half-placed one is
  dropped, with an error in the log. A restore is never applied at boot; run `/qb back` again.
- Killing the process while the server is still saving is the same as killing any vanilla server (region files
  may be left unpadded, which vanilla accepts).

### `restore_mode: "inplace"`

The JVM is not restarted: after the world swap, `MinecraftServer.runServer()` is called again on the same server
object from the `SERVER_STOPPED` event (like QuickBackupM-Fabric), which redoes the vanilla start-up (properties,
port bind, world load). Players are kicked when the server stops and can reconnect when it is back. Mixin-free: it
needs an access widener (`qbm.accesswidener`) for a few `MinecraftServer` members. Things that are replaced before
the restart because the first run closed or consumed them: the level session (lock), the player-data handler,
`level.dat` (re-read from the restored world), the scoreboard/teams and boss bars (cleared, then loaded from the
restored files), the old players' connections (closed and dropped, so their data is not saved over the restored one), RCON and query,
the network IO flag and the console input (the old console reader is retired, see below).

What is restored (measured on a dev server, 5 restores in a row, alternating two slots, plus one failed restore):
- `restart` mode: every file of the world folder is identical to the slot (hash of all files, taken right after the swap).
- `inplace` mode: measured when the server prints `Done`, 25 of 29 files were identical to the slot; the other 4 (chunk files
  near the spawn) had already been rewritten by the new server run (their modification time is after the swap).
- From `level.dat`: game time, day time, weather, game rules, spawn point, `scoreboard.dat` (objectives, scores,
  teams), custom boss bars. Objectives, teams and boss bars created after the backup are gone after the restore.
- The first and later saves (`save-all flush`, autosave) and the final `/stop` write a valid `level.dat`.

What is **not** reloaded in inplace mode (use `restart` if it matters; not tested with a backup that has different
data packs or world generation settings): data packs and the world generation/dimension registries, mod configs,
and any state that other mods keep in memory (the JVM is not new). `server.properties` is read again, as at boot.
Fabric lifecycle events fire again (`SERVER_STOPPED`, `SERVER_STARTING`, `SERVER_STARTED`, world load/unload), which
other mods may not expect.

### Other mods

Both restore modes and `/rfm` were tested on a 1.19.4 server with 35 other mods (and 37 on 1.20.1), among them Carpet, Carpet Extra, carpet-fixes,
Carpet TIS and TCTC Addition, C2ME, VMP, Lithium, Starlight, Krypton, ServerCore, ModernFix, WorldEdit, Syncmatica and
EssentialAddons, with fake players online. Two of them need special handling, which is built in:
- C2ME exits the process as soon as the server is done, so the files are swapped before that.
- carpet-fixes would turn `online-mode` on after an inplace restart; its state is reset first.

Console input: only one thread ever reads stdin. `Worldkeep-Stdin` owns it and every server run reads a view of it;
the previous run's console reader gets EOF and exits. (Without this, readers left over from earlier restores competed
for the same pipe: 1500 rapid lines with 8 readers lost 3% and mangled 2%; now 1500 of 1500 arrive intact, also after
5 restores.)

Other caveats: each restore leaves one idle daemon `Server Watchdog` thread behind, and nests a few stack frames (`runServer()` runs inside the previous `shutdown()`); a final `/stop` still
unwinds cleanly and exits with code 0. If the staging or the swap fails, the server comes back with the original
world and the error is in the log. If no world exists after a failed swap the server does **not** restart (it would
generate a new one).

## Configuration (`config/QuickBackupM.json`)

Same names as the original plugin: `slots` (with `delete_protection` in seconds), `backup_path`, `server_path`,
`overwrite_backup_folder`, `world_names`, `ignored_files`, `minimum_permission_level`.

If the file cannot be parsed when the server starts, the server does not start: fix or delete it. If it is empty (a power
cut can do that), the server starts with the default settings and says so twice in the console: scheduled backups are off
until you set them again. `/qb reload` refuses both and keeps the current settings (a missing
file is created with defaults).

Differences:
- `backup_format`: only `plain` or `zip` (`compress_level` 0-9 for zip). No `tar*`.
- `minimum_permission_level` uses vanilla permission levels (0-4), not MCDR's. New keys `upload` (default 2) and `rfm` (default 3).
- No `enable_copy_file_range` or `concurrent_copy_workers`.
- `world_names`: on 1.19.4 the Nether and End live inside `world/`, so `["world"]` is enough
  (adjust if your `level-name` differs).

New keys:

| Key | Default | Meaning |
|---|---|---|
| `schedule_enabled` | `false` | Run `/qb make` automatically (comment "Scheduled backup", creator "Scheduler"). Skipped if another operation is in progress. |
| `schedule_interval_minutes` | `60` | Interval in minutes (minimum 1). Armed at server start and on `/qb reload`, and restarted after each successful manual `/qb make`. |
| `max_slots` | `5` | Number of slots: minimum 1, maximum 5 (values outside that range are clamped). `slots` only sets the delete protection per slot; slots past the end of that list are unprotected, and list entries beyond `max_slots` are ignored. Lowering the limit hides the higher slots but nothing is deleted: `/qb list` and the log mention them, and raising the limit brings them back. |
| `restore_mode` | `"restart"` | `"restart"`: the process exits after a restore (needs an external restarter). `"inplace"`: the server starts again in the same JVM. Unknown values fall back to `"restart"`. |
| `r2` | see below | Cloudflare R2 upload |

### R2 upload

```json
"r2": {
  "endpoint_url": "https://<account_id>.r2.cloudflarestorage.com",
  "access_key_id": "",
  "secret_access_key": "",
  "bucket_name": "",
  "key_prefix": "smp/",
  "object_name": "btr2_comp.zip",
  "auto_upload": false
}
```

The slot is uploaded as `<bucket>/<key_prefix><object_name>` (the same key every time, so the latest upload
overwrites the previous one). Zip slots are uploaded as they are; plain slots are zipped to a temp file first.
With `auto_upload` the slot 1 is uploaded after every successful backup, manual or scheduled.

Create an R2 API token with write access to the bucket, following the
[BTR2 tutorial](https://github.com/judamar/BTR2/blob/main/tutorials/key_tuto.md) (same settings as that plugin). **The secret is
stored in plain text in the config file** (like BTR2 does), so keep that file private; it is never logged.
The upload is a single S3 `PUT` signed with AWS Signature V4 (JDK only, no AWS SDK), so R2's 5 GiB single-object
limit applies. An upload that takes longer than 10 minutes plus 1 s per 100 KB is given up.

## If Loom/Yarn does not compile

The versions are in `gradle.properties`. If one no longer exists on the Fabric Maven, adjust them from
https://fabricmc.net/develop/ picking 1.19.4.
