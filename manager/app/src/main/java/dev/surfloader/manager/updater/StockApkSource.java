package dev.surfloader.manager.updater;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves and downloads the latest stock Subway Surfers APK from APKPure.
 *
 * <p>The public download endpoint redirects to a CDN and reports the version
 * in its Content-Disposition filename, e.g.
 * {@code Subway+Surfers_3.73.1_APKPure.apk}. The manager sends an Android
 * browser User-Agent and follows redirects manually so it can also be tested
 * against a local HTTP server.
 */
public final class StockApkSource {
    public static final String PACKAGE_NAME = "com.kiloo.subwaysurf";
    public static final String DEFAULT_LATEST_URL =
            "https://d.apkpure.com/b/APK/com.kiloo.subwaysurf?version=latest";
    public static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";

    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 45_000;
    private static final Pattern VERSION_IN_FILENAME =
            Pattern.compile("(\\d+(?:\\.\\d+){1,3})");
    private static final Pattern FILENAME_STAR =
            Pattern.compile("filename\\*\\s*=\\s*UTF-8''([^;]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_PLAIN =
            Pattern.compile("filename\\s*=\\s*\"?([^\";]+)\"?", Pattern.CASE_INSENSITIVE);

    /** Metadata for the latest stock APK advertised by the source. */
    public static final class Latest {
        public String sourceUrl;
        public String finalUrl;
        public String fileName;
        public String versionName;
        public long sizeBytes;
    }

    /** Receives download progress on the downloading thread. */
    public interface ProgressListener {
        void onProgress(long bytesRead, long totalBytes);
    }

    private final String latestUrl;

    public StockApkSource() {
        this(DEFAULT_LATEST_URL);
    }

    public StockApkSource(String latestUrl) {
        if (latestUrl == null || latestUrl.isEmpty()) {
            throw new IllegalArgumentException("latestUrl is empty");
        }
        this.latestUrl = latestUrl;
    }

    /**
     * Resolves the download URL and advertised version without downloading the
     * APK body.
     */
    public Latest resolveLatest() throws IOException {
        HttpURLConnection connection = openFollowingRedirects(latestUrl);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("Stock APK source returned HTTP " + code);
            }
            String contentType = safeHeader(connection, "Content-Type");
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                throw new IOException("Stock APK source returned an HTML page instead of an APK");
            }
            Latest latest = new Latest();
            latest.sourceUrl = latestUrl;
            latest.finalUrl = connection.getURL().toString();
            String disposition = connection.getHeaderField("Content-Disposition");
            latest.fileName = parseFileName(disposition);
            latest.versionName = parseVersion(latest.fileName);
            latest.sizeBytes = parseContentLength(connection.getHeaderField("Content-Length"));
            return latest;
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Downloads the latest stock APK to {@code destination}. The file is written
     * atomically: bytes are streamed to a sibling {@code .part} file and renamed
     * only after the complete body was received.
     */
    public void download(File destination, ProgressListener listener) throws IOException {
        File parent = destination.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not create download directory: " + parent);
        }
        File part = new File(destination.getPath() + ".part");
        Files.deleteIfExists(part.toPath());

        HttpURLConnection connection = openFollowingRedirects(latestUrl);
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("Stock APK download returned HTTP " + code);
            }
            String contentType = safeHeader(connection, "Content-Type");
            if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                throw new IOException("Stock APK source returned an HTML page instead of an APK");
            }
            long total = parseContentLength(connection.getHeaderField("Content-Length"));
            long readTotal = 0L;
            long lastReported = -1L;
            byte[] buffer = new byte[256 * 1024];
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(part)) {
                while (true) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("Download interrupted");
                    }
                    int read = input.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    output.write(buffer, 0, read);
                    readTotal += read;
                    // Report at most every 512 KB (and whenever the total grows
                    // by a meaningful step to avoid flooding the UI thread).
                    if (listener != null && readTotal - lastReported >= 512 * 1024) {
                        lastReported = readTotal;
                        listener.onProgress(readTotal, total);
                    }
                }
            }
            if (total > 0 && readTotal != total) {
                throw new IOException("Download incomplete: got " + readTotal
                        + " bytes, expected " + total);
            }
            if (listener != null) {
                listener.onProgress(readTotal, total > 0 ? total : readTotal);
            }
            try {
                Files.move(part.toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicFailed) {
                Files.move(part.toPath(), destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            }
        } finally {
            connection.disconnect();
            Files.deleteIfExists(part.toPath());
        }
    }

    private HttpURLConnection openFollowingRedirects(String initialUrl) throws IOException {
        String current = initialUrl;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            URL url = URI.create(current).toURL();
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setRequestProperty("Accept", "application/vnd.android.package-archive, */*");
            connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            connection.setRequestProperty("Accept-Encoding", "identity");
            int code = connection.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect " + code + " without a Location header");
                }
                current = URI.create(current).resolve(location).toString();
                continue;
            }
            if (initialUrl.regionMatches(true, 0, "https://", 0, 8)
                    && connection.getURL().getProtocol().equalsIgnoreCase("http")) {
                connection.disconnect();
                throw new IOException("Refusing insecure HTTP download URL");
            }
            return connection;
        }
        throw new IOException("Too many redirects resolving stock APK URL");
    }

    private static String safeHeader(HttpURLConnection connection, String name) {
        String value = connection.getHeaderField(name);
        return value == null ? null : value.trim();
    }

    private static long parseContentLength(String value) {
        if (value == null) {
            return -1L;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed >= 0 ? parsed : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    static String parseFileName(String contentDisposition) {
        if (contentDisposition == null || contentDisposition.isEmpty()) {
            return null;
        }
        Matcher star = FILENAME_STAR.matcher(contentDisposition);
        if (star.find()) {
            String decoded = URLDecoder.decode(star.group(1).trim(), StandardCharsets.UTF_8);
            int slash = Math.max(decoded.lastIndexOf('/'), decoded.lastIndexOf('\\'));
            return slash >= 0 ? decoded.substring(slash + 1) : decoded;
        }
        Matcher plain = FILENAME_PLAIN.matcher(contentDisposition);
        if (plain.find()) {
            String raw = plain.group(1).trim();
            String decoded;
            try {
                decoded = URLDecoder.decode(raw, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                decoded = raw;
            }
            int slash = Math.max(decoded.lastIndexOf('/'), decoded.lastIndexOf('\\'));
            return slash >= 0 ? decoded.substring(slash + 1) : decoded;
        }
        return null;
    }

    static String parseVersion(String fileName) {
        if (fileName == null) {
            return null;
        }
        Matcher matcher = VERSION_IN_FILENAME.matcher(fileName);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }
}
