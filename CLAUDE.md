# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

Server-only Fabric mod for Minecraft 1.20.1 (`"environment": "server"`), a port of the MCDReforged plugin [QuickBackupM](https://github.com/TISUnion/QuickBackupM), plus scheduled backups, Cloudflare R2 upload and two restore modes (`restart`, `inplace`). GPL-3.0. Code, comments, in-game messages and the README are in English; keep that convention. User-facing command/behavior docs live in `README.md` — update it when changing commands or config.

## Build

JDK 17 required. Always use the wrapper (`./gradlew`, Gradle 8.5): Loom 1.3 may break with a newer system Gradle.

```
./gradlew build     # jar -> build/libs/quickbackup-fabric-1.0.0.jar (drop in mods/ with Fabric API)
```

Versions (Minecraft, Yarn, loader, Fabric API, mod version) are all in `gradle.properties`. Yarn mappings are used, so Minecraft class/method names are Yarn names (`ServerCommandSource`, `Text.literal`, ...), not Mojang's. No dependencies beyond Minecraft/Fabric/Gson (shipped with the game): the R2 upload is JDK-only. `src/main/resources/qbm.accesswidener` (wired in `fabric.mod.json` and `loom { accessWidenerPath }`) widens `MinecraftServer.runServer/running/stopped/timeReference` and un-finals `session/saveHandler/saveProperties` for the inplace restore; no mixins.

To try it in a real server: `./gradlew runServer` (Loom dev server, game dir = `run/`; first run needs `run/eula.txt` with `eula=true`). Commands work from the server console (permission level 4) — feed stdin through a FIFO to script them. No second `runServer` is needed to test a restore: in `restart` mode the process swaps the world and exits by itself (code 0) after `/qb confirm`; in `inplace` mode the same JVM comes back. Gradle adds ~35 s per start: run the server JVM directly (copy its command line from `ps` while `runServer` is up; classes are read from `build/classes` and `build/resources`, so re-run `./gradlew build` after editing).

There are no tests or linter. Git: `main` is the 1.20.1 version, branch `1.19.4` keeps the old one. `BackupManager`, `R2Uploader` and `ConsoleInput` have no Minecraft imports, so they can be smoke-tested with plain `javac` + the Gson jar from `~/.gradle`.

## Architecture

Seven classes in `src/main/java/qbm/`:

- `QuickBackupMod` — `ModInitializer`. Holds the `volatile` static `Config` + `BackupManager` singletons (`reload()` replaces both), runs `BackupManager.recoverFromCrash()` (before the world loads), registers `/qb`, arms/cancels the scheduler on `SERVER_STARTED` / `SERVER_STOPPING`, and routes `SERVER_STOPPED` to `QbCommand.onServerStopped` (inplace restore).
- `QbCommand` — Brigadier command tree and all UI/state-machine logic (static state, no instances).
- `BackupManager` — all slot/copy/zip/restore logic. Deliberately has **no Minecraft imports**. `makeBackup`, `delete`, `rename`, `stage`, `swapIn`, `recoverFromCrash`, `zipForUpload` are `synchronized`.
- `R2Uploader` — single S3 `PUT` to Cloudflare R2 signed with AWS SigV4 (`HttpClient` + HMAC-SHA256, `UNSIGNED-PAYLOAD`). No Minecraft imports; `signature(...)` is package-private so it can be checked against the AWS docs test vector.
- `Config` — Gson POJO for `config/QuickBackupM.json` (incl. the nested `R2` section). Field names intentionally match the original MCDR plugin. `Config.load` rewrites the file on every load to add new keys, and `validate()` silently fixes invalid values (so don't assume a bad value survives a round-trip). The R2 secret is stored in plain text; never log `config.r2`.
- `ConsoleInput` — sole owner of the real stdin (daemon thread `QuickBackup-Stdin`); `rotate()` hands out a fresh `InputStream` view per server run and sends EOF to the previous one. Installed with `System.setIn(ConsoleInput.rotate())` in `onInitialize` (before vanilla starts its console thread) and again in `QbCommand.rerun`.
- `SlotInfo` — per-slot `info.json` (time, comment, format, size, creator).

### Things that span files and are easy to break

**Restore happens at command time, like Textile Backup** (`QbCommand.tick` + `BackupManager.stage` / `swapIn`). `/qb confirm` runs a 10 s countdown on `TIMER`; at 0 (main thread) it sets `stopping`, cancels the scheduler and starts staging (`stage(slot)`: unzip/copy into `qb_restore_*` inside the server dir, same filesystem as the world, size verified against `SlotInfo.size`; on failure the world is untouched) **while** `server.stop(false)` runs, then (after the server thread is dead: world saved, session lock released) `swapIn` (move current world to `qb_multi/overwrite/`, move staged world in; on any failure delete what was placed and move the old world back). Nothing is written before the countdown ends, so a `/stop` or crash mid-countdown restores nothing. `swapIn` refuses to run (and won't wipe `overwrite/`) if there's no world but `overwrite/` exists. `config.restore_mode` (read at `tick` time, so `/qb reload` applies) picks who does the swap and what happens afterwards:

- `restart` (default): a non-daemon `QuickBackup-Restore` thread is started *before* `server.stop(false)`, stages, `serverThread.join()`s, runs `swapIn`, deletes the temp dir in `finally`. Being non-daemon it keeps the JVM alive until the swap is done; then the process exits 0 and an external restarter relaunches it.
- `inplace`: staging runs on `IO` (stored in `inplaceStage`); the swap and the restart happen in the `SERVER_STOPPED` handler `QbCommand.onServerStopped`, which Fabric fires at the tail of `MinecraftServer.shutdown()` on the Server thread (a requirement: `runServer()` must run on that thread, and not `Main.main` again, which would re-run every mod's `onInitialize`). It waits for the staging, `swapIn`s (a failed staging/swap still restarts with the old world; if no world exists it does NOT restart), resets the static state (`busy/stopping/countdown/pendingSlot`), then `rerun(server)`. `runServer()` redoes `setupServer()` (properties, bind, `loadWorld`) and fires `SERVER_STARTING/STARTED` again (so `armSchedule` re-arms; it cancels the old schedule first). What `rerun` must replace, each found by measuring: the closed `LevelStorage.Session` (new `LevelStorage.create(root).createSession(name)`; else the first save throws "lock no longer valid") and the `saveHandler` derived from it; `saveProperties` (re-read with `session.readLevelProperties`, else the stale in-memory level.dat overwrites the restored one on the next save); the `ServerScoreboard` objectives/teams and the boss bars (cleared: `ScoreboardState.readNbt` throws if a name already exists, and old boss bars would be saved again); `ServerNetworkIo.active` (set true again); `timeReference` (the old Server Watchdog thread is still alive and would see a stale value as a hung tick); and stdin (setupServer starts another "Server console handler" while the old one is still blocked in `readLine()`; several threads blocked in `read()` on fd 0 split and lose lines, measured on 1.20.1: 1500 rapid lines with 8 readers lost 3% and mangled 2%, with one reader 0%. `ConsoleInput.rotate()` gives the new thread its own view and the old view gets EOF, so the old reader exits). One idle `Server Watchdog` thread leaks per restore and the stack nests a few frames per restore (`ponytail:` comments). Not reloaded: data packs / worldgen registries, `server.properties` beyond what `setupServer` rereads, other mods' state.

**Crash safety.** `swapIn` writes `qb_multi/swap_in_progress` before its first rename and deletes it after the last. `BackupManager.recoverFromCrash()` (called from `onInitialize`, i.e. from `Main.main` before the level session is created) deletes stale `qb_restore_*` dirs and, if the marker exists, rolls back (moves `overwrite/<world>` back, dropping a half-placed world). It never applies a restore. If rollback fails and there is no world, `onInitialize` throws so vanilla does not generate a fresh world.

**Slot rotation.** A new backup is always written to a `tmp_new` dir, then becomes slot 1. `pickTarget()` chooses which slot is sacrificed (first empty slot, else the highest-numbered slot past its `delete_protection` seconds, else -1 = refuse); slots below it shift up by one via `Files.move`. Slot count = `Config.slotCount()` = `max_slots` (clamped to 1..`Config.MAX_SLOTS`=5 in `validate()`); the `slots` list only supplies `delete_protection` via `Config.protection(i)` (0 past the end of the list). Lowering `max_slots` never deletes anything: higher slot folders become "orphans" (`BackupManager.orphanSlots()`), unreachable by commands, reported by `/qb list` and a log warning on load. Each slot records its own `format`, so plain and zip slots can coexist.

**Threading in `QbCommand`.** Command state (`busy`, `pendingSlot`, `countdown`, `stopping`, ...) is only touched on the main server thread (inplace: also in `onServerStopped`, same thread). Backup copying, R2 uploads and the inplace staging run on the single-thread `IO` executor (so they never overlap); the countdown and the schedule run on the daemon `TIMER` but each tick hops back via `server.execute(...)`; the `restart` restore runs on its own non-daemon thread. `make` does `save-off` + `save-all flush` through the vanilla dispatcher (`run(...)`) before copying and `save-on` after, mirroring the MCDR plugin. Commands (`make`, `back`, `confirm`, `del`, `rename`, `upload`) check `idle()` (`!busy && countdown == null && !stopping`) first because they'd otherwise block the main thread on `BackupManager`'s lock during a long copy, or race the restore. Console commands typed while the server is stopping are not executed until the next tick (inplace: right after the restart), so the `stopping` guards can only be hit by a player.

**Scheduler.** `armSchedule(server)` (called on `SERVER_STARTED`, `/qb reload` and after a successful manual `make`, i.e. `src != null`) cancels any previous schedule and, if `schedule_enabled`, runs `scheduledMake` every `schedule_interval_minutes` on `TIMER` → `server.execute`. `cancelSchedule()` runs on `SERVER_STOPPING` and when the restore countdown ends. `scheduledMake` skips when not idle; otherwise it calls `make(server, null, "Scheduled backup", "Scheduler")` (the same path as `/qb make`; a null source means errors are logged instead of sent).

**R2 upload.** `upload(server, src, slot)` (command or `r2.auto_upload` after a successful `make`) → `BackupManager.zipForUpload` (zip slot: its `backup.zip`; plain slot: temp zip, deleted afterwards) → `R2Uploader.put` to `<bucket>/<key_prefix><object_name>`. Only exception messages are logged, never config or headers.

**Permissions** are per-subcommand vanilla permission levels (0-4) from `minimum_permission_level`, resolved at command-check time via `Config.permission(key)` — so `/qb reload` takes effect without re-registering the tree.

### Behavior notes

- `ignored_files` matching (`BackupManager.isIgnored`) is on file *name* only, supports a single leading or trailing `*`, and is applied by `copyTree` (plain backup *and* plain restore staging) and `zipTree`, but not by `unzip`. Because plain-slot verification compares `copyTree`'s byte count to `SlotInfo.size`, changing `ignored_files` after a backup makes that slot's restore fail verification. `size == 0` (legacy) skips verification.
- Vanilla leaves `session.lock` in the world dir after a clean stop (check the fcntl lock, not the file), and region files of a running server (or of a backup taken from one) are not padded to 4096 until closed.
- `unzip` rejects zip-slip entries and uses `ZipFile` (central directory) so a truncated zip fails up front.
- `copyTree`/`zipTree` follow symlinks; `deleteRecursively` does not (deletes the link, not its target).
- `backup_path` must be on the same filesystem as the server dir (restore and rotation use renames).
- Unlike the original plugin: only `plain`/`zip` formats, vanilla permission levels, no `enable_copy_file_range`/`concurrent_copy_workers`.
