package qbm;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Hash of a set of files: SHA-256 of each path and content, combined with XOR so the order does not matter (a folder is
 * not always listed in the same order). Detects damage; it is not meant to stop someone who forges a backup.
 */
final class TreeHash {
    private final byte[] sum = new byte[32];

    /** A view of {@code in}: read it to the end and close it to add that file. */
    InputStream add(String path, InputStream in) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every JDK has it
        }
        digest.update((path + "\0").getBytes(StandardCharsets.UTF_8));
        return new FilterInputStream(new DigestInputStream(in, digest)) {
            private boolean closed;

            @Override
            public void close() throws IOException {
                super.close();
                if (closed) return;
                closed = true;
                byte[] d = digest.digest();
                for (int i = 0; i < sum.length; i++) sum[i] ^= d[i];
            }
        };
    }

    void add(String path, Path file) throws IOException {
        try (InputStream in = add(path, Files.newInputStream(file))) {
            in.transferTo(OutputStream.nullOutputStream());
        }
    }

    /** null expected = made before hashes existed. */
    void check(String expected) throws IOException {
        if (expected != null && !expected.equals(toString())) {
            throw new IOException("hash mismatch: the backup is damaged. To restore it anyway, delete \"hash\" from its info.json");
        }
    }

    @Override
    public String toString() {
        return HexFormat.of().formatHex(sum);
    }
}
