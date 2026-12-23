package qbm;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Configuration (config/QuickBackupM.json). Field names match the original MCDReforged plugin
 * so they look familiar.
 */
public class Config {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static class Slot {
        /** Seconds this slot's backup is protected from being overwritten. 0 = unprotected. */
        public int delete_protection = 0;

        public Slot() {
        }

        public Slot(int deleteProtection) {
            this.delete_protection = deleteProtection;
        }
    }

    /** Delete protection per slot (slot 1 = first entry). How many slots exist is decided by max_slots. */
    public List<Slot> slots = new ArrayList<>(List.of(
            new Slot(0), new Slot(0), new Slot(0), new Slot(10800), new Slot(259200)));

    /**
     * Number of slots, 1 to 5. Slots past the end of the {@code slots} list get no delete protection; entries of
     * that list beyond this limit are ignored. Lowering it hides the higher slots (their backups stay on disk).
     */
    public int max_slots = MAX_SLOTS;
    public static final int MAX_SLOTS = 5;

    /** Where backups are stored (relative to the server folder). Must be on the same filesystem as the world. */
    public String backup_path = "./qb_multi";

    /** Folder that contains the worlds. "." = the folder the server runs in. */
    public String server_path = ".";

    /** Where the current world is moved before a restore (inside backup_path). */
    public String overwrite_backup_folder = "overwrite";

    /** World folders to back up. On vanilla/Fabric 1.19.4 "world" is enough (Nether and End live inside). */
    public List<String> world_names = new ArrayList<>(List.of("world"));

    /** Files to ignore. "*.x" = ends with .x ; "x*" = starts with x. */
    public List<String> ignored_files = new ArrayList<>(List.of("session.lock"));

    /** "plain" (folder copy) or "zip". */
    public String backup_format = "plain";

    /** Compression level 0-9 (zip only). */
    public int compress_level = 1;

    /**
     * "restart": stop the server, swap the world, exit the process (an external restarter relaunches it).
     * "inplace": same, but the JVM stays alive and the server is started again by itself.
     */
    public String restore_mode = "restart";

    /** Vanilla permission level (0-4) required by each subcommand. */
    public Map<String, Integer> minimum_permission_level = defaultPermissions();

    /** Scheduled backups: same as /qb make, every schedule_interval_minutes (minimum 1). */
    public boolean schedule_enabled = false;
    public int schedule_interval_minutes = 60;

    /** Cloudflare R2 upload. NOTE: the secret is stored in plain text in this file. */
    public R2 r2 = new R2();

    public static class R2 {
        /** Full URL, e.g. https://&lt;account_id&gt;.r2.cloudflarestorage.com */
        public String endpoint_url = "";
        public String access_key_id = "";
        public String secret_access_key = "";
        public String bucket_name = "";
        public String key_prefix = "smp/";
        public String object_name = "btr2_comp.zip";
        /** Upload slot 1 after every successful backup (manual and scheduled). */
        public boolean auto_upload = false;

        public boolean configured() {
            return !endpoint_url.isBlank() && !access_key_id.isBlank()
                    && !secret_access_key.isBlank() && !bucket_name.isBlank();
        }
    }

    public static Map<String, Integer> defaultPermissions() {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("list", 0);
        m.put("make", 2);
        m.put("back", 2);
        m.put("del", 2);
        m.put("rename", 2);
        m.put("confirm", 2);
        m.put("abort", 2);
        m.put("upload", 2);
        m.put("reload", 3);
        m.put("rfm", 3); // all the /rfm subcommands
        return m;
    }

    public boolean inplace() {
        return restore_mode.equals("inplace");
    }

    /** Effective number of slots. */
    public int slotCount() {
        return max_slots;
    }

    /** Delete protection (seconds) of a 1-based slot; slots past the {@code slots} list are unprotected. */
    public int protection(int slot) {
        return slot <= slots.size() ? slots.get(slot - 1).delete_protection : 0;
    }

    public int permission(String key) {
        return minimum_permission_level.getOrDefault(key, 2);
    }

    /** Fixes invalid values and fills in anything missing. */
    public void validate() {
        if (slots == null || slots.isEmpty()) {
            slots = new ArrayList<>(List.of(new Slot(0)));
        }
        slots.removeIf(s -> s == null);
        if (slots.isEmpty()) {
            slots.add(new Slot(0));
        }
        max_slots = Math.max(1, Math.min(MAX_SLOTS, max_slots));
        if (world_names == null || world_names.isEmpty()) {
            world_names = new ArrayList<>(List.of("world"));
        }
        if (ignored_files == null) {
            ignored_files = new ArrayList<>();
        }
        if (backup_path == null || backup_path.isBlank()) backup_path = "./qb_multi";
        if (server_path == null || server_path.isBlank()) server_path = ".";
        if (overwrite_backup_folder == null || overwrite_backup_folder.isBlank()) overwrite_backup_folder = "overwrite";

        String fmt = backup_format == null ? "plain" : backup_format.toLowerCase(Locale.ROOT);
        backup_format = (fmt.equals("zip") || fmt.equals("plain")) ? fmt : "plain";
        compress_level = Math.max(0, Math.min(9, compress_level));
        String mode = restore_mode == null ? "restart" : restore_mode.toLowerCase(Locale.ROOT);
        restore_mode = mode.equals("inplace") ? "inplace" : "restart";
        schedule_interval_minutes = Math.max(1, schedule_interval_minutes);

        if (r2 == null) r2 = new R2();
        R2 d = new R2();
        if (r2.endpoint_url == null) r2.endpoint_url = d.endpoint_url;
        if (r2.access_key_id == null) r2.access_key_id = d.access_key_id;
        if (r2.secret_access_key == null) r2.secret_access_key = d.secret_access_key;
        if (r2.bucket_name == null) r2.bucket_name = d.bucket_name;
        if (r2.key_prefix == null) r2.key_prefix = d.key_prefix;
        if (r2.object_name == null || r2.object_name.isBlank()) r2.object_name = d.object_name;

        if (minimum_permission_level == null) {
            minimum_permission_level = defaultPermissions();
        }
        for (Map.Entry<String, Integer> e : defaultPermissions().entrySet()) {
            minimum_permission_level.putIfAbsent(e.getKey(), e.getValue());
        }
    }

    /** Reads the file (creating it with defaults if missing) and rewrites it if there are new keys or fixed values. */
    public static Config load(Path file) throws IOException {
        String old = Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : null;
        Config cfg = old == null ? new Config() : GSON.fromJson(old, Config.class);
        if (cfg == null) {
            throw new IOException(file + " is empty"); // typical after a power cut; defaults would hide it
        }
        cfg.validate();
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        String json = GSON.toJson(cfg);
        if (!json.equals(old)) { // not on every boot: a power cut while writing would leave a broken file
            Files.writeString(file, json, StandardCharsets.UTF_8);
        }
        return cfg;
    }
}
