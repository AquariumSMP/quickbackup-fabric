package qbm;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Minimal S3 PUT for Cloudflare R2 with AWS Signature V4, JDK only (no AWS SDK). No Minecraft imports.
 * ponytail: single PUT, R2 max 5 GiB; switch to multipart upload if backups get bigger.
 */
final class R2Uploader {
    private static final String REGION = "auto";
    private static final String SERVICE = "s3";
    private static final String UNSIGNED = "UNSIGNED-PAYLOAD";
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    /** An upload slower than this is given up: without a limit, a dead connection would block every later backup. */
    private static final long MIN_BYTES_PER_SECOND = 100_000;

    /** Time limit on top of what the size allows. Package-private for the tests. */
    Duration timeout = Duration.ofMinutes(10);
    private final String endpoint;
    private final String accessKey;
    private final String secretKey;

    R2Uploader(String endpointUrl, String accessKey, String secretKey) {
        this.endpoint = endpointUrl.endsWith("/") ? endpointUrl.substring(0, endpointUrl.length() - 1) : endpointUrl;
        this.accessKey = accessKey;
        this.secretKey = secretKey;
    }

    void put(String bucket, String key, Path file) throws IOException, InterruptedException {
        StringBuilder path = new StringBuilder("/").append(bucket);
        for (String seg : key.split("/", -1)) {
            path.append('/').append(URLEncoder.encode(seg, StandardCharsets.UTF_8)
                    .replace("+", "%20").replace("*", "%2A").replace("%7E", "~"));
        }
        URI uri = URI.create(endpoint + path);
        // HttpClient sets Host and Content-Length itself, so neither is set or signed here.
        String host = uri.getHost() + (uri.getPort() != -1 ? ":" + uri.getPort() : "");
        String amzDate = AMZ_DATE.format(ZonedDateTime.now(ZoneOffset.UTC));
        SortedMap<String, String> headers = new TreeMap<>();
        headers.put("host", host);
        headers.put("x-amz-content-sha256", UNSIGNED);
        headers.put("x-amz-date", amzDate);

        String sig = signature(secretKey, amzDate, REGION, SERVICE, "PUT", uri.getRawPath(), "", headers, UNSIGNED);
        String auth = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + amzDate.substring(0, 8) + "/" + REGION + "/"
                + SERVICE + "/aws4_request, SignedHeaders=" + String.join(";", headers.keySet()) + ", Signature=" + sig;

        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("x-amz-content-sha256", UNSIGNED)
                .header("x-amz-date", amzDate)
                .header("Authorization", auth)
                .timeout(timeout.plusSeconds(Files.size(file) / MIN_BYTES_PER_SECOND))
                .PUT(BodyPublishers.ofFile(file))
                .build();
        HttpResponse<String> res = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
                .send(req, BodyHandlers.ofString());
        if (res.statusCode() / 100 != 2) {
            String body = res.body();
            throw new IOException("R2 PUT failed: HTTP " + res.statusCode() + " "
                    + (body.length() > 200 ? body.substring(0, 200) : body));
        }
    }

    /** SigV4 signature (hex). Headers: lowercase name -> trimmed value. */
    static String signature(String secret, String amzDate, String region, String service, String method,
                            String canonicalUri, String canonicalQuery, SortedMap<String, String> headers,
                            String payloadHash) {
        StringBuilder canonical = new StringBuilder(method).append('\n').append(canonicalUri).append('\n')
                .append(canonicalQuery).append('\n');
        headers.forEach((k, v) -> canonical.append(k).append(':').append(v).append('\n'));
        canonical.append('\n').append(String.join(";", headers.keySet())).append('\n').append(payloadHash);

        String date = amzDate.substring(0, 8);
        String scope = date + "/" + region + "/" + service + "/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n" + hex(sha256(canonical.toString()));

        byte[] k = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), date);
        k = hmac(k, region);
        k = hmac(k, service);
        k = hmac(k, "aws4_request");
        return hex(hmac(k, toSign));
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }
}
