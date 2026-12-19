package ru.moonlightproject.dev;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;

final class AgentDownload {
    private static final String RELEASE_API = "https://api.github.com/repos/Van1llaLand/ObservableAgent";
    private static final int MAX_JAR_BYTES = 16 * 1024 * 1024;
    private static final Set<String> ASSET_HOSTS = Set.of("release-assets.githubusercontent.com", "objects.githubusercontent.com");

    private AgentDownload() {}

    static Path locate(Path dataDirectory, String version, String checksum) throws IOException, InterruptedException {
        if (version == null || !version.matches("v[0-9]+\\.[0-9]+\\.[0-9]+") ||
                checksum == null || !checksum.matches("(?i)[0-9a-f]{64}")) {
            throw new IOException("Set a release version and its pinned SHA-256 in the agent config");
        }
        byte[] expected = HexFormat.of().parseHex(checksum);
        String filename = "observable-agent-" + version.substring(1) + ".jar";
        Path cache = dataDirectory.resolve("agent").toAbsolutePath();
        Files.createDirectories(cache);
        Path jar = cache.resolve(filename);
        if (Files.isRegularFile(jar) && Files.size(jar) <= MAX_JAR_BYTES
                && MessageDigest.isEqual(expected, hash(Files.readAllBytes(jar)))) {
            return jar;
        }

        String token = System.getenv("OBSERVABLE_AGENT_GITHUB_TOKEN");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()) {
            HttpResponse<InputStream> release = get(http, URI.create(RELEASE_API + "/releases/tags/" + version),
                "application/vnd.github+json", token);
            byte[] metadata = read(release, 1024 * 1024);
            var assets = JsonParser.parseString(new String(metadata, StandardCharsets.UTF_8)).getAsJsonObject()
                .getAsJsonArray("assets");
            long assetId = -1;
            for (JsonElement entry : assets) {
                var asset = entry.getAsJsonObject();
                if (asset.get("name").getAsString().equals(filename) && asset.get("size").getAsLong() <= MAX_JAR_BYTES) {
                    assetId = asset.get("id").getAsLong();
                    break;
                }
            }
            if (assetId < 1) throw new IOException("The pinned Observable Agent release does not contain its JAR");
            HttpResponse<InputStream> asset = get(http, URI.create(RELEASE_API + "/releases/assets/" + assetId),
                "application/octet-stream", token);
            if (asset.statusCode() == 302) {
                URI redirect = redirect(asset);
                asset = get(http, redirect, "application/octet-stream", null);
            }
            byte[] bytes = read(asset, MAX_JAR_BYTES);
            if (!MessageDigest.isEqual(expected, hash(bytes))) throw new IOException("Observable Agent SHA-256 mismatch");

            Path temporary = Files.createTempFile(cache, "download-", ".jar.tmp");
            try {
                Files.write(temporary, bytes);
                try {
                    Files.move(temporary, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, jar, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            return jar;
        }
    }

    private static HttpResponse<InputStream> get(HttpClient http, URI uri, String accept, String token)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(25))
            .header("Accept", accept).header("User-Agent", "ObservableBridge");
        if (token != null && !token.isBlank()) request.header("Authorization", "Bearer " + token);
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private static URI redirect(HttpResponse<InputStream> response) throws IOException {
        response.body().close();
        URI uri = URI.create(response.headers().firstValue("location").orElseThrow(
            () -> new IOException("GitHub omitted the release asset URL")));
        if (!"https".equals(uri.getScheme()) || !ASSET_HOSTS.contains(uri.getHost()) || uri.getRawUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IOException("GitHub returned an unexpected release asset host");
        }
        return uri;
    }

    private static byte[] read(HttpResponse<InputStream> response, int limit) throws IOException {
        try (InputStream input = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("GitHub request returned HTTP " + response.statusCode()
                    + ". Check the release and the agent token's Contents access.");
            }
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("Observable Agent response exceeds the size limit");
            return bytes;
        }
    }

    private static byte[] hash(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
