package qbm;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class RegionManagerTest {
    @TempDir
    Path dir;
    Path world;
    RegionManager m;

    @BeforeEach
    void setUp() throws IOException {
        world = dir.resolve("world");
        m = new RegionManager(dir.resolve("qb_multi"));
        for (String kind : List.of("region", "entities", "poi")) {
            write(kind + "/r.0.0.mca", "old " + kind);
            write(kind + "/r.1.0.mca", "neighbour " + kind);
        }
        write("region/c.31.0.mcc", "old big chunk");
        write("region/c.32.0.mcc", "neighbour big chunk");
    }

    private void write(String rel, String text) throws IOException {
        Path p = world.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
    }

    /** Every file of the world and its content. */
    private Map<String, String> world() throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (var s = Files.walk(world)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                out.put(world.relativize(p).toString().replace('\\', '/'), Files.readString(p));
            }
        }
        return out;
    }

    private void restore(String name) throws IOException {
        RegionInfo i = m.read(name);
        m.swap(m.stage(name), world, i.dim, i.x, i.z);
    }

    @Test
    void restoreBringsBackEveryFileOfTheRegionAndNothingElse() throws IOException {
        Map<String, String> before = world();
        m.save("base", world, 0, 0, 0, "test");
        for (String f : List.of("region/r.0.0.mca", "entities/r.0.0.mca", "poi/r.0.0.mca", "region/c.31.0.mcc")) write(f, "new");
        write("region/c.0.31.mcc", "big chunk that did not exist when saving");
        write("region/r.1.0.mca", "changed neighbour");

        restore("base");

        before.put("region/r.1.0.mca", "changed neighbour");
        assertEquals(before, world());
    }

    @Test
    void negativeRegionsAndOtherDimensions() throws IOException {
        write("DIM-1/region/r.-1.-1.mca", "nether");
        write("DIM-1/region/c.-1.-32.mcc", "inside");
        write("DIM-1/region/c.-33.-1.mcc", "outside");
        write("DIM1/region/r.-1.-1.mca", "end");
        m.save("n", world, -1, -1, -1, "test");
        m.swap(null, world, -1, -1, -1);
        assertFalse(world().containsKey("DIM-1/region/r.-1.-1.mca"));
        assertFalse(world().containsKey("DIM-1/region/c.-1.-32.mcc"));
        assertEquals("outside", world().get("DIM-1/region/c.-33.-1.mcc"));
        assertEquals("end", world().get("DIM1/region/r.-1.-1.mca"));
        restore("n");
        assertEquals("nether", world().get("DIM-1/region/r.-1.-1.mca"));
        assertEquals("inside", world().get("DIM-1/region/c.-1.-32.mcc"));
    }

    @Test
    void twoSavesOfTheSameRegionAreIndependent() throws IOException {
        m.save("first", world, 0, 0, 0, "test");
        write("region/r.0.0.mca", "second version");
        m.save("second", world, 0, 0, 0, "test");
        restore("first");
        assertEquals("old region", world().get("region/r.0.0.mca"));
        restore("second");
        assertEquals("second version", world().get("region/r.0.0.mca"));
        m.delete("first");
        assertEquals(List.of("_replaced", "second"), List.copyOf(m.list().keySet()));
    }

    @Test
    void removalCanBeUndone() throws IOException {
        Map<String, String> before = world();
        m.swap(null, world, 0, 0, 0);
        assertEquals(List.of("entities/r.1.0.mca", "poi/r.1.0.mca", "region/c.32.0.mcc", "region/r.1.0.mca"),
                List.copyOf(world().keySet()));
        restore("_replaced");
        assertEquals(before, world());
        // Nothing was there to replace, so the undo copy is kept instead of becoming empty.
        assertNotNull(m.read("_replaced"));
    }

    @Test
    void existingNamesAndMissingRegionsAreRefused() throws IOException {
        m.save("base", world, 0, 0, 0, "test");
        write("region/r.0.0.mca", "new");
        assertThrows(IOException.class, () -> m.save("base", world, 0, 0, 0, "test"));
        assertEquals("old region", Files.readString(dir.resolve("qb_multi/regions/base/region/r.0.0.mca")));
        assertThrows(IOException.class, () -> m.save("none", world, 0, 9, 9, "test"));
        assertEquals(List.of("base"), List.copyOf(m.list().keySet()));
        assertThrows(IOException.class, () -> m.stage("none"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", ".", "a/b", "../world", "_replaced", "_swap", "", "-x", "a.b"})
    void unsafeNamesAreRefused(String name) throws IOException {
        Map<String, String> before = world();
        assertThrows(IOException.class, () -> m.save(name, world, 0, 0, 0, "test"));
        if (!name.equals("_replaced")) {
            assertNull(m.read(name));
            assertThrows(IOException.class, () -> m.delete(name));
        }
        assertEquals(before, world());
    }

    @Test
    void damagedSaveIsNotRestored() throws IOException {
        m.save("base", world, 0, 0, 0, "test");
        for (String damaged : List.of("x", "olD region")) { // other size, same size
            Files.writeString(dir.resolve("qb_multi/regions/base/region/r.0.0.mca"), damaged);
            assertThrows(IOException.class, () -> m.stage("base"), damaged);
        }
        m.swap(null, world, 0, 0, 0);
        Files.writeString(dir.resolve("qb_multi/regions/_replaced/poi/r.0.0.mca"), "olD poi");
        assertThrows(IOException.class, () -> m.stage("_replaced"));
    }

    @Test
    void failedSwapIsRolledBack() throws IOException {
        m.save("base", world, 0, 0, 0, "test");
        Files.delete(world.resolve("poi/r.0.0.mca"));
        Files.delete(world.resolve("poi/r.1.0.mca"));
        Files.delete(world.resolve("poi"));
        Files.writeString(world.resolve("poi"), "a file where the folder should go");
        write("region/r.0.0.mca", "new");
        Map<String, String> before = world();
        assertThrows(IOException.class, () -> restore("base"));
        assertFalse(m.swapInterrupted());
        assertEquals(before, world());
        assertFalse(m.recoverFromCrash());
    }

    /** Killed after moving some files: those not moved yet must survive the rollback. */
    @Test
    void killedWhileTakingFilesOut() throws IOException {
        Map<String, String> before = world();
        m.save("base", world, 0, 0, 0, "test");
        m.swap(null, world, 0, 0, 0);
        Path swap = dir.resolve("qb_multi/regions/_swap");
        Files.move(dir.resolve("qb_multi/regions/_replaced"), swap);
        Files.move(swap.resolve("entities/r.0.0.mca"), world.resolve("entities/r.0.0.mca")); // as if not moved yet

        assertTrue(m.recoverFromCrash());
        assertEquals(before, world());
        assertFalse(m.recoverFromCrash());
    }

    /** Killed after placing some files: they are dropped, also those that had no original. */
    @Test
    void killedWhilePuttingFilesIn() throws IOException {
        Files.delete(world.resolve("poi/r.0.0.mca"));
        Map<String, String> before = world();
        m.swap(null, world, 0, 0, 0);
        Files.move(dir.resolve("qb_multi/regions/_replaced"), dir.resolve("qb_multi/regions/_swap"));
        write("region/r.0.0.mca", "half placed");
        write("poi/r.0.0.mca", "half placed");

        assertTrue(m.recoverFromCrash());
        assertEquals(before, world());
    }

    @Test
    void killedBeforeMovingAnything() throws IOException {
        Map<String, String> before = world();
        Path swap = Files.createDirectories(dir.resolve("qb_multi/regions/_swap"));
        Files.writeString(swap.resolve("info.json"), "{\"dim\": 0, \"fi");
        assertFalse(m.recoverFromCrash());
        assertFalse(Files.exists(swap));
        assertEquals(before, world());

        // Unreadable but with files inside: they may be the only copy, so stop instead of deleting them.
        Files.createDirectories(swap.resolve("region"));
        Files.writeString(swap.resolve("region/r.0.0.mca"), "only copy");
        assertTrue(m.swapInterrupted());
        assertThrows(IOException.class, () -> m.recoverFromCrash());
        assertTrue(Files.exists(swap.resolve("region/r.0.0.mca")));
        assertThrows(IOException.class, () -> m.swap(null, world, 0, 0, 0));
        assertEquals(before, world());
    }
}
