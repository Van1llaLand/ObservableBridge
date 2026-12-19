package land.vanilla.observable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

final class ProfileUploader {
    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final int READ_TIMEOUT_MILLIS = 10_000;
    private static final int MAX_RESPONSE_BYTES = 8_192;

    private ProfileUploader() {}

    static String upload(String endpoint, byte[] json) throws IOException {
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid upload URL", invalid);
        }
        String scheme = uri.getScheme();
        if (uri.getHost() == null || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
            throw new IOException("Upload URL must be an absolute HTTP(S) URL");
        }

        byte[] compressed = gzip(json);
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
        connection.setReadTimeout(READ_TIMEOUT_MILLIS);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Content-Encoding", "gzip");
        connection.setRequestProperty("Accept", "text/plain");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(compressed.length);
        try {
            try (var output = connection.getOutputStream()) {
                output.write(compressed);
            }
            int status = connection.getResponseCode();
            InputStream response = status >= 200 && status < 300
                ? connection.getInputStream()
                : connection.getErrorStream();
            String body = response == null ? "" : readLimited(response).trim();
            if (status < 200 || status >= 300) {
                throw new IOException("Profile upload returned HTTP " + status
                    + (body.isEmpty() ? "" : ": " + body));
            }
            if (body.isEmpty()) throw new IOException("Profile upload returned an empty link");
            return body;
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] gzip(byte[] json) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(json);
        }
        return compressed.toByteArray();
    }

    private static String readLimited(InputStream input) throws IOException {
        try (input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int remaining = MAX_RESPONSE_BYTES;
            while (remaining > 0) {
                int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) break;
                output.write(buffer, 0, read);
                remaining -= read;
            }
            if (input.read() != -1) throw new IOException("Upload response exceeded the size limit");
            return output.toString(StandardCharsets.UTF_8);
        }
    }
}
