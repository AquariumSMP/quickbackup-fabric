package qbm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.*;

class ConfigTest {
    @TempDir
    Path dir;

    @Test
    void createsAddsMissingKeysAndThenLeavesTheFileAlone() throws IOException {
        Path file = dir.resolve("config/c.json");
        assertEquals("plain", Config.load(file).backup_format);

        Files.writeString(file, "{\"backup_format\": \"zip\", \"minimum_permission_level\": {\"make\": 4}}");
        Config c = Config.load(file);
        assertEquals("zip", c.backup_format);
        assertEquals(4, c.permission("make"));
        assertEquals(3, c.permission("rfm"));
        assertTrue(Files.readString(file).contains("\"rfm\": 3"));

        FileTime past = FileTime.fromMillis(1_000_000_000_000L);
        Files.setLastModifiedTime(file, past);
        Config.load(file);
        assertEquals(past, Files.getLastModifiedTime(file));
    }

    @Test
    void emptyOrBrokenFilesAreRefusedAndKept() throws IOException {
        Path file = dir.resolve("c.json");
        for (String bad : new String[]{"", "  \n", "{\"backup_format\": \"zi"}) {
            Files.writeString(file, bad);
            assertThrows(Exception.class, () -> Config.load(file), bad);
            assertEquals(bad, Files.readString(file));
        }
    }
}
