package qbm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.EnumSet;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Slot, copy and restore logic. Has no Minecraft dependency, so it can be tested standalone.
 *
 * On-disk layout:
 * <pre>
 * qb_multi/
 *   slot1/ info.json + world/   (plain)   or   info.json + backup.zip   (zip)
 *   slot2/ ...
 *   overwrite/                  (the world that was in place before the last restore)
 * </pre>
 */
public class BackupManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String ZIP_NAME = "backup.zip";
    /** Exists in backup_path while swapIn is between its first and last rename. */
    private static final String SWAP_MARKER = "swap_in_progress";

    private final Config config;
    private final Path backupDir;
    private final Path serverDir;

    public BackupManager(Config config, Path baseDir) {
        this.config = config;
        this.backupDir = baseDir.resolve(config.backup_path).normalize();
        this.serverDir = baseDir.resolve(config.server_path).normalize();
    }

    public int slotCount() {
        return config.slotCount();
    }

    /** Slot folders above the current limit (max_slots lowered): ignored by every command but kept on disk. */
    public List<Integer> orphanSlots() {
        List<Integer> out = new ArrayList<>();
        try (var dirs = Files.newDirectoryStream(backupDir, "slot*")) {
            for (Path p : dirs) {
                try {
                    int n = Integer.parseInt(p.getFileName().toString().substring(4));
                    if (n > slotCount() && Files.isDirectory(p)) out.add(n);
                } catch (NumberFormatException ignored) {
                    // not one of ours
                }
            }
        } catch (IOException ignored) {
            // no backup folder yet
        }
        out.sort(null);
        return out;
    }

    // ------------------------------------------------------------------ slots

    public Path slotDir(int slot) {
        return backupDir.resolve("slot" + slot);
    }

    public boolean exists(int slot) {
        return Files.isDirectory(slotDir(slot));
    }

    /** null if the slot is empty. If the folder exists but info.json is unreadable, returns a SlotInfo with time = 0. */
    public SlotInfo readInfo(int slot) {
        if (!exists(slot)) {
            return null;
        }
        Path file = slotDir(slot).resolve("info.json");
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            SlotInfo info = GSON.fromJson(r, SlotInfo.class);
            if (info != null) {
                if (info.comment == null) info.comment = "";
                if (info.format == null) info.format = "plain";
                return info;
            }
        } catch (IOException | RuntimeException ignored) {
            // fall back to the default
        }
        return new SlotInfo();
    }

    private void writeInfo(Path dir, SlotInfo info) throws IOException {
        Files.writeString(dir.resolve("info.json"), GSON.toJson(info), StandardCharsets.UTF_8);
    }

    /**
     * Picks which slot is sacrificed to make room for the new backup (which always becomes slot 1;
     * the others shift up until the chosen slot, which is deleted).
     * <ol>
     *   <li>The first empty slot, if any.</li>
     *   <li>If all are occupied, the highest-numbered slot whose backup is past its protection time.</li>
     * </ol>
     * Returns -1 if there is none (all protected).
     */
    int pickTarget() {
        int n = slotCount();
        for (int i = 1; i <= n; i++) {
            if (!exists(i)) {
                return i;
            }
        }
        long now = Instant.now().getEpochSecond();
        for (int i = n; i >= 1; i--) {
            SlotInfo info = readInfo(i);
            long age = now - (info == null ? 0 : info.time);
            if (age >= config.protection(i)) {
                return i;
            }
        }
        return -1;
    }

    /** Creates a new backup in slot 1. Call only after the world has been saved (save-all flush). */
    public synchronized SlotInfo makeBackup(String comment, String creator) throws IOException {
        int target = pickTarget();
        if (target < 0) {
            throw new IOException("all slots are delete-protected; try later or delete one with /qb del");
        }

        List<String> present = new ArrayList<>();
        for (String w : config.world_names) {
            if (Files.isDirectory(serverDir.resolve(w))) {
                present.add(w);
            }
        }
        if (present.isEmpty()) {
            throw new IOException("no world folder found in " + serverDir + " (world_names=" + config.world_names + ")");
        }

        Files.createDirectories(backupDir);
        Path tmp = backupDir.resolve("tmp_new");
        deleteRecursively(tmp);
        Files.createDirectories(tmp);

        SlotInfo info = new SlotInfo();
        info.time = Instant.now().getEpochSecond();
        info.comment = comment == null ? "" : comment;
        info.creator = creator == null ? "" : creator;
        info.format = config.backup_format;

        try {
            long size = 0;
            TreeHash hash = new TreeHash();
            if (config.backup_format.equals("zip")) {
                Path zipFile = tmp.resolve(ZIP_NAME);
                try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipFile))) {
                    zos.setLevel(config.compress_level);
                    for (String w : present) {
                        zipTree(serverDir.resolve(w), w, zos, hash);
                    }
                }
                size = Files.size(zipFile);
            } else {
                for (String w : present) {
                    size += copyTree(serverDir.resolve(w), w, tmp.resolve(w), hash);
                }
            }
            info.size = size;
            info.hash = hash.toString();
            writeInfo(tmp, info);
        } catch (IOException | RuntimeException e) {
            deleteRecursively(tmp);
            throw e;
        }

        // Rotation: the chosen slot is deleted and all the earlier ones move up one place.
        if (exists(target)) {
            deleteRecursively(slotDir(target));
        }
        for (int i = target - 1; i >= 1; i--) {
            if (exists(i)) {
                Files.move(slotDir(i), slotDir(i + 1));
            }
        }
        Files.move(tmp, slotDir(1));
        return info;
    }

    public synchronized void delete(int slot) throws IOException {
        deleteRecursively(slotDir(slot));
    }

    public synchronized void rename(int slot, String comment) throws IOException {
        SlotInfo info = readInfo(slot);
        if (info == null) {
            throw new IOException("slot " + slot + " is empty");
        }
        info.comment = comment;
        writeInfo(slotDir(slot), info);
    }

    // ---------------------------------------------------------------- restore

    /**
     * Stage 1 of a restore: extracts/copies the slot into a temp dir inside the server folder (same filesystem as
     * the world, so swapIn only renames) and verifies it. Safe to call while the server is still running.
     * Returns the temp dir; the caller must delete it (it is already deleted if this throws).
     */
    public synchronized Path stage(int slot) throws IOException {
        SlotInfo info = readInfo(slot);
        if (info == null) {
            throw new IOException("slot " + slot + " is empty");
        }
        Path tmp = Files.createTempDirectory(serverDir, "qb_restore_");
        try {
            long size;
            TreeHash hash = new TreeHash();
            Path zip = slotDir(slot).resolve(ZIP_NAME);
            if (info.format.equals("zip") || Files.exists(zip)) {
                size = Files.size(zip);
                unzip(zip, tmp, hash);
            } else {
                size = 0;
                for (String w : config.world_names) {
                    Path b = slotDir(slot).resolve(w);
                    if (Files.isDirectory(b)) {
                        size += copyTree(b, w, tmp.resolve(w), hash);
                    }
                }
            }
            // size == 0 means legacy/unknown and skips the check. copyTree re-applies ignored_files, so if that
            // list changed since the backup was made the sizes differ and the restore is refused.
            if (info.size > 0 && size != info.size) {
                throw new IOException("backup size mismatch: expected " + info.size + ", found " + size);
            }
            hash.check(info.hash);
            if (config.world_names.stream().noneMatch(w -> Files.isDirectory(tmp.resolve(w)))) {
                throw new IOException("backup contains no world folder");
            }
            return tmp;
        } catch (IOException | RuntimeException e) {
            deleteRecursively(tmp);
            throw e;
        }
    }

    /**
     * Stage 2 of a restore: moves the current world to overwrite/ and the staged one into place. The server must
     * be fully stopped (world saved, session lock released). On failure the original world is put back.
     * The caller deletes {@code staged} afterwards.
     */
    public synchronized void swapIn(Path staged, int slot) throws IOException {
        Path overwrite = backupDir.resolve(config.overwrite_backup_folder);
        // With no current world, overwrite/ may be all that is left of a failed restore: don't wipe it.
        if (!worldPresent() && Files.isDirectory(overwrite)) {
            throw new IOException("no world in " + serverDir + " and " + overwrite
                    + " exists (failed restore?). Recover the world from there by hand or delete that folder.");
        }
        deleteRecursively(overwrite);
        Files.createDirectories(overwrite);
        Path marker = backupDir.resolve(SWAP_MARKER);
        Files.writeString(marker, "slot " + slot + " " + Instant.now() + "\n", StandardCharsets.UTF_8);

        List<String> moved = new ArrayList<>();
        List<String> placed = new ArrayList<>();
        try {
            for (String w : config.world_names) {
                Path cur = serverDir.resolve(w);
                if (Files.exists(cur)) {
                    Files.move(cur, overwrite.resolve(w));
                    moved.add(w);
                }
            }
            Files.writeString(overwrite.resolve("info.txt"),
                    "World before the restore of slot " + slot + " (" + Instant.now() + ")\n", StandardCharsets.UTF_8);
            // ponytail: a JVM kill between the two renames can leave no world; the old one is in overwrite/.
            for (String w : config.world_names) {
                Path s = staged.resolve(w);
                if (Files.exists(s)) {
                    Files.move(s, serverDir.resolve(w));
                    placed.add(w);
                }
            }
        } catch (IOException | RuntimeException e) {
            // Rollback: drop what was placed, then put the original world back.
            for (String w : placed) {
                deleteRecursively(serverDir.resolve(w));
            }
            for (String w : moved) {
                Files.move(overwrite.resolve(w), serverDir.resolve(w));
            }
            Files.deleteIfExists(marker); // kept if the rollback itself failed: recoverFromCrash() retries it at boot
            throw e;
        }
        Files.deleteIfExists(marker);
    }

    /**
     * Boot-time cleanup, to be called before the world loads. Deletes temp files left by a killed run and, if a
     * restore was killed between the renames of swapIn, ROLLS IT BACK (moves the displaced world from overwrite/ back,
     * dropping the half-placed one). It never applies a restore: the user just runs /qb back again.
     * ponytail: a kill right after the last rename but before the marker is deleted also rolls back a finished
     * restore; harmless (the slot is still there), not worth a second marker state.
     */
    public synchronized void recoverFromCrash() throws IOException {
        deleteMatching(serverDir, "qb_restore_*");
        deleteMatching(backupDir, "upload_*.zip");
        deleteMatching(backupDir, "tmp_new");
        Path marker = backupDir.resolve(SWAP_MARKER);
        if (!Files.exists(marker)) {
            return;
        }
        Path overwrite = backupDir.resolve(config.overwrite_backup_folder);
        for (String w : config.world_names) {
            Path old = overwrite.resolve(w);
            if (Files.exists(old)) {
                deleteRecursively(serverDir.resolve(w));
                Files.move(old, serverDir.resolve(w));
            }
        }
        Files.delete(marker);
    }

    private static void deleteMatching(Path dir, String glob) throws IOException {
        try (var found = Files.newDirectoryStream(dir, glob)) {
            for (Path p : found) {
                deleteRecursively(p);
            }
        } catch (java.nio.file.NoSuchFileException ignored) {
            // the folder does not exist yet
        }
    }

    /** true while a swapIn was interrupted and not yet rolled back (for the caller's log message). */
    public boolean swapInterrupted() {
        return Files.exists(backupDir.resolve(SWAP_MARKER));
    }

    /**
     * File to upload for the slot: its backup.zip for zip slots, else a temp zip of the plain slot.
     * The caller deletes the result only if it is not inside slotDir(slot).
     */
    public synchronized Path zipForUpload(int slot) throws IOException {
        SlotInfo info = readInfo(slot);
        if (info == null) {
            throw new IOException("slot " + slot + " is empty");
        }
        Path zip = slotDir(slot).resolve(ZIP_NAME);
        if (info.format.equals("zip") || Files.exists(zip)) {
            return zip;
        }
        Files.createDirectories(backupDir);
        Path tmp = Files.createTempFile(backupDir, "upload_", ".zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tmp))) {
            zos.setLevel(config.compress_level);
            for (String w : config.world_names) {
                Path b = slotDir(slot).resolve(w);
                if (Files.isDirectory(b)) {
                    zipTree(b, w, zos, new TreeHash());
                }
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        return tmp;
    }

    /** true if any of the world_names folders exists. */
    public boolean worldPresent() {
        return config.world_names.stream().anyMatch(w -> Files.exists(serverDir.resolve(w)));
    }

    // -------------------------------------------------------------- utilities

    boolean isIgnored(String name) {
        for (String p : config.ignored_files) {
            if (p == null || p.isEmpty()) continue;
            if (p.startsWith("*") && name.endsWith(p.substring(1))) return true;
            if (p.endsWith("*") && name.startsWith(p.substring(0, p.length() - 1))) return true;
            if (name.equals(p)) return true;
        }
        return false;
    }

    private long copyTree(Path src, String prefix, Path dst, TreeHash hash) throws IOException {
        long[] total = {0};
        Files.walkFileTree(src, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!isIgnored(file.getFileName().toString())) {
                    Path to = dst.resolve(src.relativize(file).toString());
                    Files.copy(file, to, StandardCopyOption.REPLACE_EXISTING);
                    // Size of the copy, not attrs.size(): the source may change meanwhile and stage() recounts copies.
                    total[0] += Files.size(to);
                    hash.add(entryName(prefix, src.relativize(file)), to);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }

    private void zipTree(Path src, String prefix, ZipOutputStream zos, TreeHash hash) throws IOException {
        Files.walkFileTree(src, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                zos.putNextEntry(new ZipEntry(entryName(prefix, src.relativize(dir)) + "/"));
                zos.closeEntry();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!isIgnored(file.getFileName().toString())) {
                    String name = entryName(prefix, src.relativize(file));
                    zos.putNextEntry(new ZipEntry(name));
                    try (InputStream in = hash.add(name, Files.newInputStream(file))) {
                        in.transferTo(zos);
                    }
                    zos.closeEntry();
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String entryName(String prefix, Path relative) {
        String rel = relative.toString().replace(File.separatorChar, '/');
        return rel.isEmpty() ? prefix : prefix + "/" + rel;
    }

    private static void unzip(Path zip, Path dest, TreeHash hash) throws IOException {
        Path root = dest.toAbsolutePath().normalize();
        // ZipFile (not ZipInputStream) because it reads the central directory: a truncated zip fails up front
        // instead of silently ending with a half-extracted world.
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                Path out = root.resolve(e.getName()).normalize();
                if (!out.startsWith(root)) {
                    throw new IOException("invalid zip entry: " + e.getName());
                }
                if (e.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    try (InputStream in = hash.add(e.getName(), zf.getInputStream(e))) {
                        Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    /** Deletes a file or folder. Symlinks are deleted as links, without touching their target. */
    static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(p, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) throw exc;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
