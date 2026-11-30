# QuickBackup (Fabric 1.20.1)

Port of [QuickBackupM](https://github.com/TISUnion/QuickBackupM) (an MCDReforged plugin) to a
**server-only** Fabric 1.20.1 mod, with scheduled backups and upload to Cloudflare R2.
GPL-3.0 licensed, like the original. The Minecraft 1.19.4 version lives in the git branch `1.19.4`.

## Build

Requires JDK 17.

```
./gradlew build
```

The jar ends up in `build/libs/quickbackup-fabric-1.0.0.jar`. Drop it in `mods/` together with Fabric API.

> Use `./gradlew` (Gradle 8.5), not a newer system `gradle`: Loom 1.3 may not work with it.

## Commands

| Command | What it does |
|---|---|
| `/qb make [comment]` | Backup into slot 1; the others shift back |
| `/qb back [slot]` | Prepares the restore of a slot (default 1) |
| `/qb confirm` / `/qb abort` | Confirm or cancel (60 s to confirm, then a 10 s countdown with a clickable `[Abort]`) |
| `/qb del [slot]` | Delete a slot |
| `/qb rename <slot> <comment>` | Change the comment |
| `/qb list` | List the slots (clicking a line suggests `/qb back N`) |
| `/qb upload [slot]` | Upload a slot (default 1) to Cloudflare R2 |
| `/qb reload` | Reload `config/QuickBackupM.json` (also re-arms the scheduler) |

## How a restore works

Same flow as [Textile Backup](https://github.com/Szum123321/textile_backup). `/qb confirm` starts a 10 s countdown
(`/qb abort` cancels it); at the end the server stops and:

1. While the server shuts down, the slot is extracted/copied into a temp folder `qb_restore_*` inside the server folder
   and verified (recorded size vs actual size, zip central directory). If verification fails the error is logged and
   the world is **not touched**.
2. Once the server thread is dead (world saved, session lock released), the current world is moved to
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
- Plain slots are verified by re-applying `ignored_files`; if that list changed since the backup was made the sizes
  differ and the restore is refused.

### Crash safety

- Nothing is written before the countdown ends, so a `/stop` or crash during the countdown restores nothing.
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
restored files), the network IO flag and the console input (the old console reader is retired, see below).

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
other mods may not expect; only this mod and Fabric API were tested.

Console input: only one thread ever reads stdin. `QuickBackup-Stdin` owns it and every server run reads a view of it;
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

Differences:
- `backup_format`: only `plain` or `zip` (`compress_level` 0-9 for zip). No `tar*`.
- `minimum_permission_level` uses vanilla permission levels (0-4), not MCDR's. New key `upload` (default 2).
- No `enable_copy_file_range` or `concurrent_copy_workers`.
- `world_names`: on 1.20.1 the Nether and End live inside `world/`, so `["world"]` is enough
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
limit applies.

## If Loom/Yarn does not compile

The versions are in `gradle.properties`. If one no longer exists on the Fabric Maven, adjust them from
https://fabricmc.net/develop/ picking 1.20.1.
