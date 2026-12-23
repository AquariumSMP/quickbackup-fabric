package qbm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class R2UploaderTest {
    @TempDir
    Path dir;

    private Path file() throws IOException {
        return Files.writeString(dir.resolve("b.zip"), "backup");
    }

    /** "GET Object" example of the AWS Signature Version 4 documentation. */
    @Test
    void signatureMatchesTheAwsExample() {
        String empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        var headers = new TreeMap<>(Map.of("host", "examplebucket.s3.amazonaws.com", "range", "bytes=0-9",
                "x-amz-content-sha256", empty, "x-amz-date", "20130524T000000Z"));
        assertEquals("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
                R2Uploader.signature("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "20130524T000000Z", "us-east-1", "s3",
                        "GET", "/test.txt", "", headers, empty));
    }

    @Test
    void uploadsTheFileAndReportsHttpErrors() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        int[] status = {200};
        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http.createContext("/", x -> {
            got.set(x.getRequestMethod() + " " + x.getRequestURI().getRawPath() + " " + new String(x.getRequestBody().readAllBytes()));
            x.sendResponseHeaders(status[0], -1);
            x.close();
        });
        http.start();
        try {
            R2Uploader r2 = new R2Uploader("http://127.0.0.1:" + http.getAddress().getPort() + "/", "id", "secret");
            r2.put("bucket", "smp/my world.zip", file());
            assertEquals("PUT /bucket/smp/my%20world.zip backup", got.get());
            status[0] = 403;
            IOException e = assertThrows(IOException.class, () -> r2.put("bucket", "k", file()));
            assertTrue(e.getMessage().contains("HTTP 403") && !e.getMessage().contains("secret"), e.getMessage());
        } finally {
            http.stop(0);
        }
    }

    @Test
    void aServerThatNeverAnswersDoesNotBlockForever() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            R2Uploader r2 = new R2Uploader("http://127.0.0.1:" + silent.getLocalPort(), "id", "secret");
            r2.timeout = Duration.ofMillis(300);
            assertTimeoutPreemptively(Duration.ofSeconds(20),
                    () -> assertThrows(HttpTimeoutException.class, () -> r2.put("bucket", "k", file())));
        }
    }
}
