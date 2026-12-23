package qbm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class BackupManagerTest {
    @TempDir
    Path dir;

    private Config cfg(String format) {
        Config c = new Config();
        c.max_slots = 3;
        c.backup_format = format;
        c.slots.forEach(s -> s.delete_protection = 0);
        c.validate();
        return c;
    }

    private BackupManager mgr(Config c) {
        return new BackupManager(c, dir);
    }

    private void write(String rel, byte[] data) throws IOException {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, data);
    }

    private String read(String rel) throws IOException {
        return Files.readString(dir.resolve(rel), StandardCharsets.UTF_8);
    }

    private void backup(BackupManager m, String name) throws IOException {
        write("world/data.txt", name.getBytes(StandardCharsets.UTF_8));
        m.makeBackup(name, "test");
    }

    private String slot(BackupManager m, int i) {
        return m.readInfo(i) == null ? null : m.readInfo(i).comment;
    }

    @Test
    void rotationAndGapReuse() throws IOException {
        BackupManager m = mgr(cfg("plain"));
        for (String n : new String[]{"A", "B", "C", "D"}) backup(m, n);
        assertEquals("D", slot(m, 1));
        assertEquals("C", slot(m, 2));
        assertEquals("B", slot(m, 3));
        assertEquals("D", Files.readString(m.slotDir(1).resolve("world/data.txt")));
        assertEquals("B", Files.readString(m.slotDir(3).resolve("world/data.txt")));

        m.delete(2);
        backup(m, "E");
        assertEquals("E", slot(m, 1));
        assertEquals("D", slot(m, 2));
        assertEquals("B", slot(m, 3));
    }

    @Test
    void protectedSlotIsKept() throws IOException {
        Config c = cfg("plain");
        BackupManager m = mgr(c);
        for (String n : new String[]{"A", "B", "C"}) backup(m, n); // slots: C, B, A
        c.slots.get(2).delete_protection = 3600;
        backup(m, "D");
        assertEquals("D", slot(m, 1));
        assertEquals("C", slot(m, 2));
        assertEquals("A", slot(m, 3));
    }

    @Test
    void allProtectedRefuses() throws IOException {
        Config c = cfg("plain");
        BackupManager m = mgr(c);
        for (String n : new String[]{"A", "B", "C"}) backup(m, n);
        c.slots.forEach(s -> s.delete_protection = 3600);
        assertThrows(IOException.class, () -> backup(m, "D"));
        assertEquals("C", slot(m, 1));
        assertEquals("B", slot(m, 2));
        assertEquals("A", slot(m, 3));
        assertFalse(Files.exists(dir.resolve("qb_multi/tmp_new")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "zip"})
    void restoreRoundTrip(String format) throws IOException {
        BackupManager m = mgr(cfg(format));
        byte[] bin = new byte[5000];
        for (int i = 0; i < bin.length; i++) bin[i] = (byte) (i * 31);
        write("world/region/r.0.0.mca", bin);
        write("world/level.dat", "original".getBytes(StandardCharsets.UTF_8));
        m.makeBackup("rt", "test");

        write("world/level.dat", "changed".getBytes(StandardCharsets.UTF_8));
        write("world/extra.txt", "x".getBytes(StandardCharsets.UTF_8));

        Path staged = m.stage(1);
        m.swapIn(staged, 1);
        BackupManager.deleteRecursively(staged);

        assertArrayEquals(bin, Files.readAllBytes(dir.resolve("world/region/r.0.0.mca")));
        assertEquals("original", read("world/level.dat"));
        assertFalse(Files.exists(dir.resolve("world/extra.txt")));
        assertEquals("changed", read("qb_multi/overwrite/world/level.dat"));
        assertTrue(Files.exists(dir.resolve("qb_multi/overwrite/world/extra.txt")));
        assertFalse(Files.exists(dir.resolve("qb_multi/swap_in_progress")));
    }

    @Test
    void sizeMismatchRefusesRestore() throws IOException {
        BackupManager m = mgr(cfg("plain"));
        backup(m, "A");
        Files.write(m.slotDir(1).resolve("world/data.txt"), "extra".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> m.stage(1));
        assertEquals("A", read("world/data.txt"));
        try (Stream<Path> s = Files.list(dir)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith("qb_restore_")));
        }
    }

    @Test
    void fileGrowingDuringPlainBackupCanStillBeRestored() throws IOException {
        // isIgnored runs after the source file is stat'ed and before it is copied: grow the file right there.
        BackupManager m = new BackupManager(cfg("plain"), dir) {
            @Override
            boolean isIgnored(String name) {
                if (name.equals("data.txt")) {
                    try {
                        Files.writeString(dir.resolve("world/data.txt"), "+more", java.nio.file.StandardOpenOption.APPEND);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
                return super.isIgnored(name);
            }
        };
        backup(m, "A");
        Path staged = m.stage(1);
        assertTrue(Files.readString(staged.resolve("world/data.txt")).startsWith("A+more"));
        BackupManager.deleteRecursively(staged);
    }

    @Test
    void crashRollbackRestoresOldWorld() throws IOException {
        BackupManager m = mgr(cfg("plain"));
        write("qb_multi/overwrite/world/data.txt", "old".getBytes(StandardCharsets.UTF_8));
        write("world/data.txt", "half-placed new".getBytes(StandardCharsets.UTF_8));
        write("qb_multi/swap_in_progress", "slot 1\n".getBytes(StandardCharsets.UTF_8));
        write("qb_restore_stale/world/x", new byte[]{1});

        m.recoverFromCrash();
        assertEquals("old", read("world/data.txt"));
        assertFalse(Files.exists(dir.resolve("qb_multi/swap_in_progress")));
        assertFalse(Files.exists(dir.resolve("qb_restore_stale")));

        m.recoverFromCrash(); // idempotent
        assertEquals("old", read("world/data.txt"));
        assertEquals(1, Arrays.stream(dir.resolve("world").toFile().list()).count());
    }

    @Test
    void bootDeletesTempFilesButNoBackup() throws IOException {
        BackupManager m = mgr(cfg("plain"));
        backup(m, "A");
        write("qb_restore_1/world/data.txt", new byte[1]);
        write("qb_multi/upload_1.zip", new byte[1]);
        write("qb_multi/tmp_new/world/data.txt", new byte[1]);
        write("qb_multi/mine.zip", new byte[1]);

        m.recoverFromCrash();

        assertFalse(Files.exists(dir.resolve("qb_restore_1")));
        try (var left = Files.list(dir.resolve("qb_multi"))) {
            assertEquals(java.util.List.of("mine.zip", "slot1"), left.map(p -> p.getFileName().toString()).sorted().toList());
        }
        assertEquals("A", read("world/data.txt"));
    }

    @Test
    void theHashIsTheSameInBothFormatsAndDependsOnContentAndPath() throws IOException {
        write("world/a/1.dat", "one".getBytes(StandardCharsets.UTF_8));
        write("world/b/2.dat", "two".getBytes(StandardCharsets.UTF_8));
        String plain = mgr(cfg("plain")).makeBackup("", "test").hash;
        assertEquals(64, plain.length());
        assertEquals(plain, mgr(cfg("zip")).makeBackup("", "test").hash);

        Files.move(dir.resolve("world/b/2.dat"), dir.resolve("world/b/3.dat"));
        assertNotEquals(plain, mgr(cfg("plain")).makeBackup("", "test").hash);
    }

    /** Same size, one byte changed: only the hash can tell. */
    @Test
    void damagedBackupIsNotRestored() throws IOException {
        BackupManager m = mgr(cfg("plain"));
        backup(m, "good");
        Files.writeString(m.slotDir(1).resolve("world/data.txt"), "goOd");
        IOException e = assertThrows(IOException.class, () -> m.stage(1));
        assertTrue(e.getMessage().contains("hash"), e.getMessage());
        assertEquals("good", read("world/data.txt"));
        try (Stream<Path> left = Files.list(dir)) {
            assertTrue(left.noneMatch(p -> p.getFileName().toString().startsWith("qb_restore_")));
        }
    }

    @Test
    void backupsWithoutHashAreStillRestored() throws IOException {
        for (String format : new String[]{"plain", "zip"}) {
            BackupManager m = mgr(cfg(format));
            backup(m, format);
            Path info = m.slotDir(1).resolve("info.json");
            String json = Files.readString(info);
            Files.writeString(info, json.replaceAll(",?\\s*\"hash\": \"[0-9a-f]+\"", ""));
            assertNull(m.readInfo(1).hash);
            Path staged = m.stage(1);
            assertEquals(format, Files.readString(staged.resolve("world/data.txt")));
            BackupManager.deleteRecursively(staged);
        }
    }
}
