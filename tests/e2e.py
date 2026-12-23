#!/usr/bin/env python3
"""Server regression tests: launches the dev server in a temp directory and drives it through stdin.

Usage: python3 tests/e2e.py [scenario ...]   (no arguments: all). Needs Python 3, JDK 17 (with jdb) and a POSIX system.
Never touches run/: every server runs with a fresh temp directory as its working directory.
"""
import contextlib
import io
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import stat
import tempfile
import threading
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TOTAL_LIMIT = 20 * 60
T_START, T_CMD, T_EXIT, T_GRADLE = 180, 60, 120, 600


class Fail(Exception):
    pass


def scrub(s, *paths):
    for p in list(paths) + [str(ROOT), os.path.expanduser("~")]:
        s = s.replace(str(p), "<path>")
    return s


class Server:
    def __init__(self, cmd, cwd):
        self.cwd = Path(cwd)
        self.lines, self.eof = [], False
        self.cond = threading.Condition()
        self.proc = subprocess.Popen(cmd, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, bufsize=1, errors="replace",
                                     start_new_session=True)
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        for line in self.proc.stdout:
            with self.cond:
                self.lines.append(line.rstrip("\n"))
                self.cond.notify_all()
        with self.cond:
            self.eof = True
            self.cond.notify_all()

    def mark(self):
        with self.cond:
            return len(self.lines)

    def send(self, text):
        try:
            self.proc.stdin.write(text + "\n")
            self.proc.stdin.flush()
        except (BrokenPipeError, ValueError):
            raise Fail("server stdin closed while sending: " + text)

    def wait(self, regex, since, timeout=T_CMD, forbid=None):
        """Index of the first line >= since matching regex. Fails on timeout, a forbidden line or an exit."""
        rx, fx = re.compile(regex), re.compile(forbid) if forbid else None
        deadline, i = time.monotonic() + timeout, since
        with self.cond:
            while True:
                while i < len(self.lines):
                    if fx and fx.search(self.lines[i]):
                        raise Fail("forbidden output: " + self.lines[i])
                    if rx.search(self.lines[i]):
                        return i
                    i += 1
                if self.eof:
                    raise Fail("server exited before: " + regex)
                left = deadline - time.monotonic()
                if left <= 0:
                    raise Fail("timeout waiting for: " + regex)
                self.cond.wait(min(left, 0.5))

    def find(self, regex, since):
        """Like wait() but returns None instead of waiting."""
        rx = re.compile(regex)
        with self.cond:
            for i in range(since, len(self.lines)):
                if rx.search(self.lines[i]):
                    return i
        return None

    def expect_absent(self, regex, since, seconds):
        rx, end = re.compile(regex), time.monotonic() + seconds
        with self.cond:
            while time.monotonic() < end:
                for i in range(since, len(self.lines)):
                    if rx.search(self.lines[i]):
                        raise Fail("unexpected output: " + self.lines[i])
                if self.eof:
                    raise Fail("server exited while expecting silence")
                self.cond.wait(0.5)

    def wait_exit(self, code=0, timeout=T_EXIT):
        try:
            rc = self.proc.wait(timeout)
        except subprocess.TimeoutExpired:
            raise Fail("server did not exit")
        self.reader.join(10)
        if rc != code:
            raise Fail(f"exit code {rc}, expected {code}")

    def tail(self, n=150):
        with self.cond:
            return "\n".join(self.lines[-n:])

    def kill(self):
        with contextlib.suppress(ProcessLookupError, PermissionError):
            os.killpg(self.proc.pid, signal.SIGKILL)
        with contextlib.suppress(Exception):
            self.proc.wait(10)
        self.reader.join(10)


class Env:
    """Temp server directory + launch command. Tracks every server it started so cleanup can kill them."""

    def __init__(self, cmd, config):
        self.cmd, self.config, self.servers = cmd, config, []
        self.tmp = tempfile.TemporaryDirectory(prefix="qb-e2e-")
        self.dir = Path(self.tmp.name).resolve()
        if ROOT in self.dir.parents or self.dir == ROOT:
            raise Fail("temp directory is inside the repo")
        (self.dir / "eula.txt").write_text("eula=true\n")
        (self.dir / "config").mkdir()
        (self.dir / "config" / "QuickBackupM.json").write_text(json.dumps(config))
        self.port, self.rcon_port = free_port(), free_port()
        (self.dir / "server.properties").write_text("\n".join([
            "server-ip=127.0.0.1", f"server-port={self.port}", "online-mode=false",
            "level-type=minecraft\\:flat", "generate-structures=false", "allow-nether=false",
            "view-distance=3", "simulation-distance=3", "enable-rcon=true",
            f"rcon.port={self.rcon_port}", "rcon.password=e2e", "enable-query=true", f"query.port={self.port}",
            "spawn-protection=0", "network-compression-threshold=-1", ""]))

    def start(self):
        s = Server(self.cmd, self.dir)
        self.servers.append(s)
        s.wait(r"Done \(", 0, T_START)
        for d in ("world", "logs", "config/QuickBackupM.json"):
            if not (self.dir / d).exists():
                raise Fail("missing " + d + ": the server is not running in the temp directory")
        return s

    def close(self):
        for s in self.servers:
            s.kill()
        self.tmp.cleanup()


def free_port():
    while True:
        with socket.socket() as sk:
            sk.bind(("127.0.0.1", 0))
            port = sk.getsockname()[1]
        if port != 25565:
            return port


def launch_command():
    try:
        subprocess.run(["./gradlew", "--no-daemon", "-q", "e2eCommand"], cwd=ROOT, check=True, timeout=T_GRADLE,
                       start_new_session=False)
    except subprocess.TimeoutExpired:
        raise Fail("gradle timed out")
    cmd = (ROOT / "build" / "e2e-command.txt").read_text().split("\n")
    if any(re.search(r"gameDir|/run(-[\d.]+)?(/|$)", a) for a in cmd):
        raise Fail("launch command overrides the game directory")
    return cmd


def join(env, name):
    """Logs an offline 1.19.4 player in and discards what the server sends. It never answers keep-alives: kicked after 30 s."""
    def string(t):
        return bytes([len(t)]) + t.encode()

    def packet(body):  # every length sent here is < 128, so one byte is a valid VarInt
        return bytes([len(body)]) + body

    def varint(stream):
        raw = stream.read(1)
        while raw and raw[-1] & 0x80:
            raw += stream.read(1)
        return raw, sum((b & 0x7F) << 7 * i for i, b in enumerate(raw))

    sk = socket.create_connection(("127.0.0.1", env.port), 10)
    sk.settimeout(None)
    handshake = b"\x00" + b"\xfa\x05" + string("127.0.0.1") + env.port.to_bytes(2, "big") + b"\x02"  # protocol 762, login
    sk.sendall(packet(handshake) + packet(b"\x00" + string(name) + b"\x00"))

    def drain():
        with sk, sk.makefile("rb") as f, contextlib.suppress(OSError):
            while length := varint(f)[1]:
                body = io.BytesIO(f.read(length))
                kind = body.read(1)
                if kind == b"\x04":  # Fabric API's login query: answer "not understood", like a vanilla client
                    sk.sendall(packet(b"\x02" + varint(body)[0] + b"\x00"))
                elif kind == b"\x02":  # logged in
                    break
            while f.read1(65536):
                pass
    threading.Thread(target=drain, daemon=True).start()


def rcon(env, command):
    """Runs a command over RCON and returns its output."""
    def ask(kind, text):
        body = (1).to_bytes(4, "little") + kind.to_bytes(4, "little") + text.encode() + b"\0\0"
        sk.sendall(len(body).to_bytes(4, "little") + body)
        reply = f.read(int.from_bytes(f.read(4), "little"))
        if reply[:4] != body[:4]:
            raise Fail("RCON refused the password")
        return reply[8:-2].decode()

    try:
        with socket.create_connection(("127.0.0.1", env.rcon_port), 10) as sk, sk.makefile("rb") as f:
            ask(3, "e2e")
            return ask(2, command)
    except OSError as e:
        raise Fail(f"RCON does not answer: {e}")


def player_files(world):
    return {f.relative_to(world): f.read_bytes() for d in ("playerdata", "stats") for f in (world / d).iterdir()}


def info(env, slot):
    return json.loads((env.dir / "qb_multi" / f"slot{slot}" / "info.json").read_text())


def cmd_ok(s, command, regex, timeout=T_CMD, retries=1):
    """Sends a command and waits for its success line, retrying (chunks may not be loaded yet)."""
    for attempt in range(retries):
        m = s.mark()
        s.send(command)
        try:
            return s.wait(regex, m, timeout if retries == 1 else 5)
        except Fail:
            if attempt == retries - 1:
                raise
            time.sleep(1)


def check_eventually(s, command, token, seconds=30):
    end = time.monotonic() + seconds
    while True:
        m = s.mark()
        s.send(command)
        try:
            s.wait(r"\[Server\] " + token, m, 3)
            return
        except Fail:
            if time.monotonic() > end:
                raise Fail("never saw " + token)


# ---------------------------------------------------------------- scenarios

def schedule(cmd):
    env = Env(cmd, {"schedule_enabled": True, "schedule_interval_minutes": 1, "max_slots": 3})
    try:
        s = env.start()
        sched = r"Scheduled backups every 1 min"
        s.wait(sched, 0, T_CMD)
        time.sleep(30)
        m = s.mark()
        s.send("qb make reset")
        s.wait(r"Backup created", m, T_CMD)
        i = s.wait(sched, m, T_CMD)
        t1, m2 = time.monotonic(), s.mark()
        # The old timer (armed at start) would fire in the next 30 s; a restarted one only 60 s from now.
        s.expect_absent(r"Creating backup", i, 50)
        s.wait(r"Creating backup", i, 40)
        gap = time.monotonic() - t1
        if not 50 <= gap <= 75:
            raise Fail(f"next scheduled backup after {gap:.0f} s, expected 50-75 s")
        s.wait(r"Backup created", m2, T_CMD)
        if info(env, 1)["comment"] != "Scheduled backup":
            raise Fail("slot 1 is not the scheduled backup")
        s.send("stop")
        s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()


def restore(cmd, mode):
    env = Env(cmd, {"restore_mode": mode, "max_slots": 3})
    try:
        s = env.start()
        cmd_ok(s, "forceload add 0 0", r"force loaded")
        cmd_ok(s, "setblock 0 100 0 minecraft:diamond_block", r"Changed the block", retries=20)
        cmd_ok(s, "scoreboard objectives add e2e dummy", r"Created new objective")
        cmd_ok(s, "scoreboard players set marker e2e 1", r"Set \[e2e\] for marker to 1")
        # Several players: whether vanilla handles a disconnect before the swap is a race, one player may win it.
        for i in range(8):
            m = s.mark()
            join(env, f"E2E{i}")
            s.wait(rf"E2E{i} joined the game", m)
        cmd_ok(s, "xp set @a 5 levels", r"Set 5 experience levels on 8 players")
        cmd_ok(s, "qb make restoretest", r"Backup created")
        cmd_ok(s, "xp set @a 9 levels", r"Set 9 experience levels on 8 players")
        cmd_ok(s, "setblock 0 100 0 minecraft:stone", r"Changed the block")
        cmd_ok(s, "scoreboard players set marker e2e 2", r"Set \[e2e\] for marker to 2")
        cmd_ok(s, "scoreboard objectives add after dummy", r"Created new objective")
        cmd_ok(s, "qb back 1", r"You are about to restore slot 1")
        m = s.mark()
        s.send("qb confirm")
        done = s.wait(r"Restore of slot 1 complete", m, T_EXIT, forbid=r"Restore of slot \d+ (failed|aborted)")
        if s.find(r"Timed out", 0) is not None:
            raise Fail("a player was kicked before the restore, so it did not cover online players")
        if "[Server thread/" not in s.lines[done]:
            raise Fail("the files must be swapped on the server thread: mods may exit the JVM once it is done")
        if mode == "restart":
            s.wait_exit(0)
            s = env.start()
        else:
            s.wait(r"Done \(", done, T_START)
            if s.proc.poll() is not None:
                raise Fail("process exited in inplace mode")
        check_eventually(s, "execute if block 0 100 0 minecraft:diamond_block run say E2E_BLOCK_OK", "E2E_BLOCK_OK")
        check_eventually(s, "execute if score marker e2e matches 1 run say E2E_SCORE_OK", "E2E_SCORE_OK")
        cmd_ok(s, "scoreboard objectives add after dummy", r"Created new objective")  # was removed by the restore
        # The players who were online must not be saved again over the restored files.
        if player_files(env.dir / "world") != player_files(env.dir / "qb_multi" / "slot1" / "world"):
            raise Fail("player data differs from the backup after the restore")
        m = s.mark()
        join(env, "E2E0")
        s.wait(r"E2E0 joined the game", m)
        cmd_ok(s, "qb make second", r"Backup created")  # busy/stopping state was reset
        if s.find(r"Unable to initialise (RCON|query)", 0) is not None:
            raise Fail("RCON or query could not start again: the previous one still has the port")
        if "restoretest" not in rcon(env, "qb list"):
            raise Fail("RCON does not run commands after the restore")
        s.send("stop")
        s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()


def region(cmd, mode):
    """/rfm: only the chosen region goes back, blocks and entities together; a removed one generates again."""
    env = Env(cmd, {"restore_mode": mode, "max_slots": 3})

    def swap(s, command, name):
        m = s.mark()
        s.send(command)
        done = s.wait(name + " complete", m, T_EXIT, forbid=r"(failed|aborted)|No saved region")
        if mode == "restart":
            s.wait_exit(0)
            return env.start()
        s.wait(r"Done \(", done, T_START)
        return s

    def expect(s, block, neighbour, keep, new):
        # Entities load after the chunk: wait for the ones that must exist, then count the ones that must not.
        check_eventually(s, f"execute if block 0 100 0 {block} run say E2E_BLOCK", "E2E_BLOCK")
        check_eventually(s, f"execute if block 520 100 0 {neighbour} run say E2E_NEIGHBOUR", "E2E_NEIGHBOUR")
        check_eventually(s, "execute if entity @e[tag=far] run say E2E_FAR", "E2E_FAR")
        for tag, n in (("keep", keep), ("new", new)):
            m = s.mark()
            s.send(f"execute store result score {tag} e2e if entity @e[tag={tag}]")
            s.send(f"scoreboard players get {tag} e2e")
            s.wait(rf"{tag} has {n} \[e2e\]", m)

    try:
        s = env.start()
        cmd_ok(s, "scoreboard objectives add e2e dummy", r"Created new objective")
        for x, tag in ((0, "keep"), (520, "far")):
            cmd_ok(s, f"forceload add {x} 0", r"force loaded")
            cmd_ok(s, f"setblock {x} 100 0 minecraft:diamond_block", r"Changed the block", retries=20)
            cmd_ok(s, f'summon armor_stand {x} 101 0 {{NoGravity:1b,Tags:["{tag}"]}}', r"Summoned new")
        cmd_ok(s, "rfm save 0 0 0 base", r"Region saved as base")
        cmd_ok(s, "rfm save 0 0 0 base", r'Region save failed: "base" already exists')
        cmd_ok(s, "rfm save 40 40 0 none", r"Region save failed: r.40.40.mca does not exist")
        cmd_ok(s, "save-on", r"already turned on")  # a failed save must not leave autosave off
        cmd_ok(s, "rfm remove 40 40 0", r"no saved file")
        cmd_ok(s, "rfm restore none", r"No saved region called none")
        cmd_ok(s, "rfm list", r"base \| region 0 0 \(dimension 0\)")

        for x in (0, 520):
            cmd_ok(s, f"setblock {x} 100 0 minecraft:stone", r"Changed the block")
        cmd_ok(s, "kill @e[tag=keep]", r"Killed")
        cmd_ok(s, 'summon armor_stand 0 101 0 {NoGravity:1b,Tags:["new"]}', r"Summoned new")

        m = s.mark()
        s.send("rfm restore base")
        s.wait(r"Restoring saved region base", m)
        cmd_ok(s, "rfm del base", r"Another operation is in progress")
        cmd_ok(s, "rfm abort", r"Restore cancelled")
        s = swap(s, "rfm restore base", "Restore of saved region base .*")
        expect(s, "minecraft:diamond_block", "minecraft:stone", 1, 0)

        if mode == "inplace":  # the same code swaps the files in both modes
            s = swap(s, "rfm remove 0 0 0", "Removal of region 0 0 .*")
            expect(s, "minecraft:air", "minecraft:stone", 0, 0)
            check_eventually(s, "execute if block 0 -61 0 minecraft:grass_block run say E2E_GROUND", "E2E_GROUND")
            s = swap(s, "rfm restore _replaced", "Restore of saved region _replaced .*")
            expect(s, "minecraft:diamond_block", "minecraft:stone", 1, 0)
        cmd_ok(s, "rfm del base", r"Saved region base deleted")
        s.send("stop")
        s.wait_exit(0)
        if mode == "restart":  # as if killed before the last rename: the boot puts the replaced files back
            regions = env.dir / "qb_multi" / "regions"
            (regions / "_replaced").rename(regions / "_swap")
            s = env.start()
            if s.find(r"A region restore or removal was interrupted: rolled back", 0) is None:
                raise Fail("the interrupted region swap was not rolled back at boot")
            expect(s, "minecraft:stone", "minecraft:stone", 0, 1)
            s.send("stop")
            s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()


def report(env):
    for s in env.servers[-1:]:
        print(scrub(s.tail(), env.dir), file=sys.stderr)


def pending(cmd):
    """A backup between `qb back` and `qb confirm` may shift the slots: confirm must not restore anything."""
    def rejected(s, m, why):
        i = s.wait(r"No restore is waiting for confirmation", m, T_CMD, forbid=r"Restoring slot \d+ in")
        print(f"  {why}: rejected ({s.lines[i].split(']: ', 1)[-1]})", flush=True)

    # Manual backup between back and confirm.
    env = Env(cmd, {"restore_mode": "inplace", "max_slots": 3})
    try:
        s = env.start()
        cmd_ok(s, "qb make A", r"Backup created")
        cmd_ok(s, "qb make B", r"Backup created")
        cmd_ok(s, "qb back 2", r"You are about to restore slot 2")
        mk = s.mark()
        cmd_ok(s, "qb make C", r"Backup created")
        m = s.mark()
        s.send("qb confirm")
        rejected(s, m, "manual")  # checked first so a missing message does not hide the real failure
        if s.find(r"Pending restore of slot 2 cancelled", mk) is None:
            raise Fail("no cancellation message after the backup")
        s.send("stop")
        s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()

    # Scheduled backup between back and confirm, inside the original 60 s window.
    env = Env(cmd, {"restore_mode": "inplace", "max_slots": 3, "schedule_enabled": True,
                    "schedule_interval_minutes": 1})
    try:
        s = env.start()
        cmd_ok(s, "qb make A", r"Backup created")
        s.wait(r"Scheduled backups every 1 min", 0, T_CMD)
        time.sleep(30)
        cmd_ok(s, "qb back 1", r"You are about to restore slot 1")
        m = s.mark()
        s.wait(r"Creating backup", m, 45)
        s.wait(r"Backup created", m, T_CMD)
        m = s.mark()
        s.send("qb confirm")
        rejected(s, m, "scheduled")
        s.send("stop")
        s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()


def shutdown(cmd):
    """`stop` during a backup: the copy must finish before vanilla saves the world."""
    size = 256 * 1024 * 1024
    r2 = {"endpoint_url": "http://127.0.0.1:1", "access_key_id": "fake", "secret_access_key": "fake",
          "bucket_name": "fake", "auto_upload": True}
    env = Env(cmd, {"backup_format": "zip", "compress_level": 9, "max_slots": 3, "r2": r2})
    try:
        s = env.start()
        with open(env.dir / "world" / "e2e-random.bin", "wb") as f:
            for _ in range(size // (1 << 20)):
                f.write(os.urandom(1 << 20))
        m = s.mark()
        s.send("qb make shutdown")
        s.wait(r"Creating backup", m, T_CMD)
        s.send("stop")
        s.wait_exit(0)
        created, saving = s.find(r"\] Backup created", m), s.find(r"Saving worlds", m)
        if s.find(r"Backup failed", m) is not None:
            raise Fail("backup failed")
        if saving is None:
            raise Fail("no 'Saving worlds' line")
        if created is None:
            raise Fail("'Saving worlds' appeared and the server exited without 'Backup created'")
        if created > saving:
            raise Fail(f"'Saving worlds' (line {saving}) came before 'Backup created' (line {created})")
        print(f"  'Backup created' at log line {created}, 'Saving worlds' at {saving}", flush=True)
        meta = info(env, 1)
        if meta["comment"] != "shutdown" or meta["size"] <= 0:
            raise Fail("slot 1 info is wrong")
        with zipfile.ZipFile(env.dir / "qb_multi" / "slot1" / "backup.zip") as z:
            if z.testzip() is not None:
                raise Fail("corrupt zip")
            if z.getinfo("world/e2e-random.bin").file_size != size:
                raise Fail("random file is incomplete in the zip")
        if s.find(r"Automatic R2 upload skipped", m) is None:
            raise Fail("auto upload was not skipped")
        if s.find(r"Uploading slot", m) is not None:
            raise Fail("an upload was started during shutdown")
    except BaseException:
        report(env)
        raise
    finally:
        env.close()

    # A failing copy must not block the final save, and the server must start again afterwards.
    if os.geteuid() == 0:
        print("  skipping the failed-copy case: running as root", flush=True)
        return
    env = Env(cmd, {"max_slots": 3})
    bad = env.dir / "qb_multi" / "tmp_new"
    try:
        s = env.start()
        bad.mkdir(parents=True)
        (bad / "x").write_text("x")
        bad.chmod(0)
        cmd_ok(s, "qb make fails", r"Backup failed")
        m = s.mark()
        s.send("stop")
        s.wait(r"Saving worlds", m, T_EXIT)
        s.wait_exit(0)
        bad.chmod(stat.S_IRWXU)
        s = env.start()
        s.send("stop")
        s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        with contextlib.suppress(OSError):
            bad.chmod(stat.S_IRWXU)
        env.close()


def stop_countdown(cmd, mode):
    """`stop` during the countdown, with a shutdown longer than the countdown: nothing must be restored."""
    port = free_port()
    debug = f"-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:{port}"
    env = Env([cmd[0], debug] + cmd[1:], {"restore_mode": mode, "max_slots": 3})
    jdb = None
    try:
        s = env.start()
        cmd_ok(s, "qb make x", r"Backup created")
        # jdb holds only the server thread inside shutdown(), like a slow world save would.
        jdb = Server(["jdb", "-attach", f"127.0.0.1:{port}"], env.dir)
        jdb.send("stop thread in net.minecraft.server.MinecraftServer.shutdown")
        jdb.wait(r"Set breakpoint", 0, T_CMD)
        cmd_ok(s, "qb back 1", r"You are about to restore slot 1")
        m = s.mark()
        s.send("qb confirm")
        s.wait(r"Restoring slot 1 in", m, T_CMD)
        s.send("stop")
        jdb.wait(r"Breakpoint hit", 0, T_CMD)
        time.sleep(14)
        jdb.send("cont")
        jdb.send("exit")
        s.wait_exit(0, 60)
        if s.find(r"Restore of slot 1 cancelled: the server is stopping", m) is None:
            raise Fail("the countdown was not cancelled during shutdown")
        if s.find(r"to restore slot|Restore of slot \d+ (complete|failed|aborted)", m) is not None:
            raise Fail("a restore ran after `stop`")
        if s.find(r"Done \(", m) is not None:
            raise Fail("the server started again after `stop`")
        if (env.dir / "qb_multi" / "overwrite").exists():
            raise Fail("the world was swapped")
        print(f"  stop/{mode}: ok", flush=True)
    except BaseException:
        report(env)
        raise
    finally:
        if jdb:
            jdb.kill()
        env.close()


def bad_config(cmd):
    """A config that cannot be parsed stops the boot; an empty one starts with the defaults and a warning."""
    env = Env(cmd, {})
    conf = env.dir / "config" / "QuickBackupM.json"
    try:
        conf.write_text("{ not json")
        s = Server(env.cmd, env.dir)
        env.servers.append(s)
        s.wait(r"Could not load config/QuickBackupM.json", 0, T_START, forbid=r"Done \(|using defaults")
        try:
            s.proc.wait(T_EXIT)
        except subprocess.TimeoutExpired:
            raise Fail("server did not exit")
        if (env.dir / "world" / "level.dat").exists():
            raise Fail("a world was generated")
        if conf.read_text() != "{ not json":
            raise Fail("the broken config was overwritten")

        for empty in ("", "\0" * 64):  # both are what a power cut may leave
            conf.write_text(empty)
            s = env.start()
            for n in range(2):  # early in the boot, and again at the end, where it is easier to see
                if len([l for l in s.lines if "QuickBackupM.json was empty" in l and "/WARN]" in l]) <= n:
                    s.wait(r"QuickBackupM.json was empty", s.wait(r"Done \(", 0), T_CMD)
            if json.loads(conf.read_text())["schedule_enabled"] is not False:
                raise Fail("the defaults were not written")
            m = s.mark()
            conf.write_text(empty)
            s.send("qb reload")  # while running, an empty file must not replace good settings
            s.wait(r"Error reloading the configuration", m, T_CMD, forbid=r"Configuration reloaded")
            s.send("stop")
            s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()


def reload_case(cmd, case):
    """/qb reload must not leave a pending restore or a countdown pointing at another backup folder."""
    env = Env(cmd, {"restore_mode": "inplace", "max_slots": 3, "backup_path": "./qb_one"})
    conf = env.dir / "config" / "QuickBackupM.json"

    def set_config(**kw):
        c = json.loads(conf.read_text())
        c.update(kw)
        conf.write_text(json.dumps(c))

    try:
        s = env.start()
        cmd_ok(s, "qb make one", r"Backup created")
        # A second folder whose slot 1 is a different backup.
        shutil.copytree(env.dir / "qb_one", env.dir / "qb_two")
        meta = env.dir / "qb_two" / "slot1" / "info.json"
        j = json.loads(meta.read_text())
        j["comment"] = "two"
        meta.write_text(json.dumps(j))
        cmd_ok(s, "qb back 1", r"You are about to restore slot 1 \(.*, one\)")
        if case == "pending":
            set_config(backup_path="./qb_two")
            mk = s.mark()
            cmd_ok(s, "qb reload", r"Configuration reloaded")
            m = s.mark()
            s.send("qb confirm")
            s.wait(r"No restore is waiting for confirmation", m, T_CMD, forbid=r"Restoring slot \d+ in")
            if s.find(r"Pending restore of slot 1 cancelled", mk) is None:
                raise Fail("no cancellation message after the reload")
        elif case == "countdown":
            m = s.mark()
            s.send("qb confirm")
            s.wait(r"Restoring slot 1 in", m, T_CMD)
            set_config(backup_path="./qb_two")
            m = s.mark()
            s.send("qb reload")
            s.wait(r"Another operation is in progress", m, T_CMD, forbid=r"Configuration reloaded")
            cmd_ok(s, "qb abort", r"Restore cancelled")
            s.expect_absent(r"Stopping the server to restore", m, 12)
        else:  # failed reload keeps the old config and the pending restore
            conf.write_text("{ not json")
            m = s.mark()
            s.send("qb reload")
            s.wait(r"Error reloading the configuration", m, T_CMD, forbid=r"Configuration reloaded")
            m = s.mark()
            s.send("qb confirm")
            s.wait(r"Restoring slot 1 in", m, T_CMD, forbid=r"No restore is waiting")
            cmd_ok(s, "qb abort", r"Restore cancelled")
            m = s.mark()
            s.send("qb list")
            s.wait(r"\[1\] .*\| one", m, T_CMD)  # still the old backup folder
        print(f"  reload/{case}: ok", flush=True)
        s.send("stop")
        s.wait_exit(0)
    except BaseException:
        report(env)
        raise
    finally:
        env.close()


SCENARIOS = {
    "schedule": lambda c: schedule(c),
    "restart": lambda c: restore(c, "restart"),
    "inplace": lambda c: restore(c, "inplace"),
    "region": lambda c: [region(c, m) for m in ("restart", "inplace")],
    "region-restart": lambda c: region(c, "restart"),
    "region-inplace": lambda c: region(c, "inplace"),
    "pending": lambda c: pending(c),
    "shutdown": lambda c: shutdown(c),
    "reload": lambda c: [reload_case(c, k) for k in ("pending", "countdown", "failed")],
    "reload-pending": lambda c: reload_case(c, "pending"),
    "reload-countdown": lambda c: reload_case(c, "countdown"),
    "reload-failed": lambda c: reload_case(c, "failed"),
    "stop": lambda c: [stop_countdown(c, m) for m in ("restart", "inplace")],
    "stop-restart": lambda c: stop_countdown(c, "restart"),
    "stop-inplace": lambda c: stop_countdown(c, "inplace"),
    "config": lambda c: bad_config(c),
}


def main():
    names = sys.argv[1:] or [n for n in SCENARIOS if "-" not in n]
    for n in names:
        if n not in SCENARIOS:
            sys.exit(f"unknown scenario {n}; known: {' '.join(SCENARIOS)}")
    signal.signal(signal.SIGINT, lambda *a: sys.exit(130))
    signal.signal(signal.SIGTERM, lambda *a: sys.exit(143))
    signal.signal(signal.SIGALRM, lambda *a: sys.exit("total time limit exceeded"))
    signal.alarm(TOTAL_LIMIT)
    try:
        cmd = launch_command()
        for n in names:
            t = time.monotonic()
            SCENARIOS[n](cmd)
            print(f"PASS {n} ({time.monotonic() - t:.0f} s)", flush=True)
    except Fail as e:
        print("FAIL:", scrub(str(e)), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
