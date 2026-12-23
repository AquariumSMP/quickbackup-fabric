package qbm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Saves, restores and removes single regions (32x32 chunks). Port of the MCDReforged plugin RegionFileManager.
 * Has no Minecraft dependency, so it can be tested standalone.
 *
 * On-disk layout, inside backup_path:
 * <pre>
 * regions/
 *   &lt;name&gt;/     info.json + region/ entities/ poi/
 *   _replaced/  same: what the last restore or removal took out of the world, restorable like any other
 *   _swap/      same: only while swap() runs; if found at boot, it was killed halfway
 *   _tmp/       copy in progress
 * </pre>
 */
public class RegionManager {
    static final String REPLACED = "_replaced";
    private static final String SWAP = "_swap";
    private static final String TMP = "_tmp";
    /** A region is one file in each of these; restoring only region/ would mix old blocks with current mobs and villagers. */
    private static final String[] KINDS = {"region", "entities", "poi"};
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    /** Chunks too big for the .mca are stored next to it, named by chunk position. */
    private static final Pattern BIG_CHUNK = Pattern.compile("c\\.(-?\\d{1,8})\\.(-?\\d{1,8})\\.mcc");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path dir;

    public RegionManager(Path backupDir) {
        this.dir = backupDir.resolve("regions");
    }

    // --------------------------------------------------------- saved regions

    /** Saves a region. Call only after the world has been saved (save-all flush). */
    public synchronized RegionInfo save(String name, Path world, int dim, int x, int z, String creator) throws IOException {
        if (!NAME.matcher(name).matches()) {
            throw new IOException("invalid name: use letters, digits, - and _ (at most 64, starting with a letter or digit)");
        }
        if (Files.exists(dir.resolve(name))) {
            throw new IOException("\"" + name + "\" already exists: use another name or /rfm del " + name);
        }
        if (!exists(world, dim, x, z)) {
            throw new IOException(mca(x, z) + " does not exist in dimension " + dim);
        }
        RegionInfo info = info(dim, x, z);
        info.creator = creator;
        Path tmp = dir.resolve(TMP);
        BackupManager.deleteRecursively(tmp);
        try {
            TreeHash hash = new TreeHash();
            info.size = copy(dimDir(world, dim), tmp, files(world, dim, x, z), hash);
            info.hash = hash.toString();
            writeInfo(tmp, info);
            Files.move(tmp, dir.resolve(name));
        } catch (IOException | RuntimeException e) {
            BackupManager.deleteRecursively(tmp);
            throw e;
        }
        return info;
    }

    /** null if there is no such saved region (or its info.json is unreadable). */
    public RegionInfo read(String name) {
        return validName(name) ? readInfo(dir.resolve(name)) : null;
    }

    public Map<String, RegionInfo> list() {
        Map<String, RegionInfo> out = new TreeMap<>();
        try (var dirs = Files.newDirectoryStream(dir)) {
            for (Path p : dirs) {
                String name = p.getFileName().toString();
                RegionInfo info = read(name);
                if (info != null) out.put(name, info);
            }
        } catch (IOException ignored) {
            // nothing saved yet
        }
        return out;
    }

    public synchronized void delete(String name) throws IOException {
        if (!validName(name) || !Files.isDirectory(dir.resolve(name))) {
            throw new IOException("no saved region called " + name);
        }
        BackupManager.deleteRecursively(dir.resolve(name));
    }

    // ------------------------------------------------------ restore / remove

    /** true if the world has that region on disk. */
    public static boolean exists(Path world, int dim, int x, int z) {
        return Files.isRegularFile(dimDir(world, dim).resolve("region").resolve(mca(x, z)));
    }

    /**
     * Copies a saved region to a temp dir and verifies it. Safe while the server is running. The caller must delete the
     * temp dir (it is already deleted if this throws).
     */
    public synchronized Path stage(String name) throws IOException {
        RegionInfo info = read(name);
        if (info == null) {
            throw new IOException("no saved region called " + name);
        }
        Path tmp = dir.resolve(TMP);
        BackupManager.deleteRecursively(tmp);
        try {
            Path src = dir.resolve(name);
            TreeHash hash = new TreeHash();
            long size = copy(src, tmp, files(src, 0, info.x, info.z), hash); // a saved region is laid out like the Overworld
            if (size != info.size) {
                throw new IOException("saved region size mismatch: expected " + info.size + ", found " + size);
            }
            hash.check(info.hash);
            return tmp;
        } catch (IOException | RuntimeException e) {
            BackupManager.deleteRecursively(tmp);
            throw e;
        }
    }

    /**
     * Moves the region's current files to _replaced/ and the staged ones into the world (none if {@code staged} is null:
     * the region is removed and the game generates it again). The server must be fully stopped. On failure the original
     * files are put back. The caller deletes {@code staged}.
     */
    public synchronized void swap(Path staged, Path world, int dim, int x, int z) throws IOException {
        Path swap = dir.resolve(SWAP);
        if (swapInterrupted()) {
            throw new IOException(swap + " exists: an interrupted region swap was not rolled back");
        }
        Path root = dimDir(world, dim);
        RegionInfo info = info(dim, x, z);
        info.world = world.toAbsolutePath().normalize().toString();
        info.files = files(world, dim, x, z);
        TreeHash hash = new TreeHash();
        for (String f : info.files) {
            info.size += Files.size(root.resolve(f));
            hash.add(f, root.resolve(f));
        }
        info.hash = hash.toString();
        Files.createDirectories(swap);
        writeInfo(swap, info);
        try {
            move(root, swap, info.files);
            if (staged != null) {
                move(staged, root, files(staged, 0, x, z));
            }
            if (info.files.isEmpty()) {
                BackupManager.deleteRecursively(swap); // nothing replaced: keep the previous undo copy
            } else {
                BackupManager.deleteRecursively(dir.resolve(REPLACED));
                Files.move(swap, dir.resolve(REPLACED));
            }
        } catch (IOException | RuntimeException e) {
            rollBack(swap, info); // if this fails too, _swap stays and recoverFromCrash() retries it at boot
            throw e;
        }
    }

    /**
     * Boot-time cleanup, before the world loads. Rolls back a swap killed halfway; true if there was one. Throws if it
     * cannot, because starting would generate new terrain where the region is missing.
     */
    public synchronized boolean recoverFromCrash() throws IOException {
        BackupManager.deleteRecursively(dir.resolve(TMP));
        Path swap = dir.resolve(SWAP);
        if (!swapInterrupted()) {
            return false;
        }
        RegionInfo info = readInfo(swap);
        if (info == null || info.world == null || info.files == null) {
            for (String kind : KINDS) {
                if (Files.exists(swap.resolve(kind))) {
                    throw new IOException("cannot read " + swap.resolve("info.json") + ": move the files in " + swap
                            + " back to the world by hand, then delete that folder");
                }
            }
            BackupManager.deleteRecursively(swap); // killed while writing info.json: nothing had been moved
            return false;
        }
        rollBack(swap, info);
        return true;
    }

    /** true if a swap was killed, or failed and could not be rolled back: the world may have a hole. */
    public boolean swapInterrupted() {
        return Files.exists(dir.resolve(SWAP));
    }

    /** Can be repeated: a file listed in info but not in _swap is an original that is already (or still) in the world. */
    private static void rollBack(Path swap, RegionInfo info) throws IOException {
        Path world = Path.of(info.world);
        Path root = dimDir(world, info.dim);
        for (String f : files(world, info.dim, info.x, info.z)) {
            if (!info.files.contains(f)) {
                Files.delete(root.resolve(f)); // placed by the swap, had no original
            }
        }
        move(swap, root, info.files.stream().filter(f -> Files.exists(swap.resolve(f))).toList());
        BackupManager.deleteRecursively(swap);
    }

    // -------------------------------------------------------------- utilities

    private static boolean validName(String name) {
        return name.equals(REPLACED) || NAME.matcher(name).matches();
    }

    private static String mca(int x, int z) {
        return "r." + x + "." + z + ".mca";
    }

    private static Path dimDir(Path world, int dim) {
        return dim == 0 ? world : world.resolve(dim < 0 ? "DIM-1" : "DIM1");
    }

    /** The region's files that exist, relative to the dimension folder ("region/r.0.0.mca"). */
    private static List<String> files(Path world, int dim, int x, int z) throws IOException {
        List<String> out = new ArrayList<>();
        for (String kind : KINDS) {
            Path d = dimDir(world, dim).resolve(kind);
            if (!Files.isDirectory(d)) continue;
            if (Files.exists(d.resolve(mca(x, z)))) {
                out.add(kind + "/" + mca(x, z));
            }
            try (var big = Files.newDirectoryStream(d, "c.*.mcc")) {
                for (Path p : big) {
                    Matcher m = BIG_CHUNK.matcher(p.getFileName().toString());
                    if (m.matches() && Integer.parseInt(m.group(1)) >> 5 == x && Integer.parseInt(m.group(2)) >> 5 == z) {
                        out.add(kind + "/" + p.getFileName());
                    }
                }
            }
        }
        return out;
    }

    private static long copy(Path from, Path to, List<String> files, TreeHash hash) throws IOException {
        long size = 0;
        for (String f : files) {
            Files.createDirectories(to.resolve(f).getParent());
            Files.copy(from.resolve(f), to.resolve(f));
            size += Files.size(to.resolve(f));
            hash.add(f, to.resolve(f));
        }
        return size;
    }

    private static void move(Path from, Path to, List<String> files) throws IOException {
        for (String f : files) {
            Files.createDirectories(to.resolve(f).getParent());
            Files.move(from.resolve(f), to.resolve(f), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static RegionInfo info(int dim, int x, int z) {
        RegionInfo info = new RegionInfo();
        info.time = Instant.now().getEpochSecond();
        info.dim = dim;
        info.x = x;
        info.z = z;
        return info;
    }

    private static RegionInfo readInfo(Path folder) {
        try (BufferedReader r = Files.newBufferedReader(folder.resolve("info.json"), StandardCharsets.UTF_8)) {
            return GSON.fromJson(r, RegionInfo.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void writeInfo(Path folder, RegionInfo info) throws IOException {
        Files.writeString(folder.resolve("info.json"), GSON.toJson(info), StandardCharsets.UTF_8);
    }
}
