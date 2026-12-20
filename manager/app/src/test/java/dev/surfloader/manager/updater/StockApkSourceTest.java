package dev.surfloader.manager.updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class StockApkSourceTest {
    private LocalServer server;

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    private String startServer() throws IOException {
        server = new LocalServer();
        server.start();
        return "http://127.0.0.1:" + server.port() + "/latest";
    }

    private static byte[] syntheticPayload() {
        byte[] body = new byte[1300 * 1024];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) (i * 31 + 7);
        }
        return body;
    }

    @Test
    public void resolvesRedirectedMetadata() throws Exception {
        StockApkSource source = new StockApkSource(startServer());
        StockApkSource.Latest latest = source.resolveLatest();

        assertEquals("3.73.1", latest.versionName);
        assertEquals("Subway Surfers_3.73.1_APKPure.apk", latest.fileName);
        assertEquals(1300L * 1024L, latest.sizeBytes);
        assertNotNull(latest.finalUrl);
        assertTrue(latest.finalUrl.contains("/cdn/"));
        assertTrue(latest.finalUrl.endsWith("?token=abc"));
    }

    @Test
    public void downloadsAtomicallyWithProgress() throws Exception {
        StockApkSource source = new StockApkSource(startServer());
        File dir = Files.createTempDirectory("sl-stock-source").toFile();
        File destination = new File(dir, "stock.apk");
        List<Long> reported = new ArrayList<>();
        AtomicLong lastRead = new AtomicLong();

        source.download(destination, (read, total) -> {
            reported.add(total);
            lastRead.set(read);
        });

        byte[] expected = syntheticPayload();
        assertTrue(destination.isFile());
        assertArrayEquals(expected, Files.readAllBytes(destination.toPath()));
        assertEquals(expected.length, lastRead.get());
        assertFalse("progress should be reported", reported.isEmpty());
        assertTrue("total length should be reported", reported.get(0) > 0);
        assertEquals(Long.valueOf(expected.length), reported.get(reported.size() - 1));
        assertFalse(new File(dir, "stock.apk.part").exists());

        // A second download replaces the file.
        byte[] first = {1, 2, 3};
        Files.write(destination.toPath(), first);
        source.download(destination, null);
        assertArrayEquals(expected, Files.readAllBytes(destination.toPath()));
    }

    @Test
    public void rejectsHtmlAndMissingDownloads() throws Exception {
        String base = startServer();
        String root = base.substring(0, base.lastIndexOf("/latest"));
        try {
            new StockApkSource(root + "/html").resolveLatest();
            fail("expected HTML rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("html"));
        }
        try {
            new StockApkSource(root + "/missing").resolveLatest();
            fail("expected HTTP error");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("404"));
        }
        File dir = Files.createTempDirectory("sl-stock-bad").toFile();
        File destination = new File(dir, "stock.apk");
        try {
            new StockApkSource(root + "/html").download(destination, null);
            fail("expected HTML rejection");
        } catch (IOException expected) {
            assertFalse(destination.exists());
            assertFalse(new File(destination.getPath() + ".part").exists());
        }
    }

    @Test
    public void parsesContentDispositionFilenamesAndVersions() {
        assertEquals("Subway Surfers_3.73.1_APKPure.apk",
                StockApkSource.parseFileName(
                        "attachment; filename=\"Subway+Surfers_3.73.1_APKPure.apk\""));
        assertEquals("Subway Surfers_3.73.1_APKPure.apk",
                StockApkSource.parseFileName(
                        "attachment; filename*=UTF-8''Subway%20Surfers_3.73.1_APKPure.apk"));
        assertNull(StockApkSource.parseFileName(null));
        assertNull(StockApkSource.parseFileName("inline"));
        assertEquals("3.73.1", StockApkSource.parseVersion("Subway+Surfers_3.73.1_APKPure.apk"));
        assertEquals("1.2.3.4", StockApkSource.parseVersion("App_1.2.3.4.apk"));
        assertNull(StockApkSource.parseVersion("Subway Surfers.apk"));
    }

    @Test
    public void parsesApkDownloadUrlFromPureApkResponse() {
        String xapk = "https://download.pureapk.com/b/XAPK/aaa?_fn=x&c=2";
        String apk = "https://download.pureapk.com/b/APK/bbb?"
                + "_fn=U3Vid2F5IFN1cmZlcnNfdjMuNzMuMV9hcGtwdXJlLmNvbS5hcGs&as=1&c=2";
        byte[] body = protoWithUrl("XAPK", xapk, protoWithUrl("APK", apk, new byte[0]));
        assertEquals(apk, StockApkSource.parseApkDownloadUrl(body));
        // Only an XAPK entry is not accepted as a stock APK fallback.
        assertNull(StockApkSource.parseApkDownloadUrl(
                protoWithUrl("XAPK", xapk, new byte[0])));
        assertEquals("Subway Surfers_v3.73.1_apkpure.com.apk",
                StockApkSource.fileNameFromUrl(apk));
        assertNull(StockApkSource.fileNameFromUrl("https://example.com/x"));
    }

    @Test
    public void resolvesAndDownloadsThroughPureApkApi() throws Exception {
        String base = startServer();
        String root = base.substring(0, base.lastIndexOf("/latest"));
        StockApkSource source = new StockApkSource(base, root + "/api-ok");

        StockApkSource.Latest latest = source.resolveLatest();
        assertEquals("3.73.1", latest.versionName);
        assertEquals("Subway Surfers_3.73.1_APKPure.apk", latest.fileName);
        assertEquals(1300L * 1024L, latest.sizeBytes);
        assertTrue(latest.finalUrl.contains("/cdn/"));
        assertTrue(latest.finalUrl.contains("token=api"));

        File dir = Files.createTempDirectory("sl-pureapk-api").toFile();
        File destination = new File(dir, "stock.apk");
        source.download(destination, null);
        assertArrayEquals(syntheticPayload(), Files.readAllBytes(destination.toPath()));
    }

    @Test
    public void fallsBackToDirectEndpointWhenApiFails() throws Exception {
        String base = startServer();
        String root = base.substring(0, base.lastIndexOf("/latest"));
        byte[] expected = syntheticPayload();
        for (String apiPath : new String[]{"/api-403", "/api-no-apk", "/api-dead"}) {
            StockApkSource source = new StockApkSource(base, root + apiPath);
            StockApkSource.Latest latest = source.resolveLatest();
            assertEquals(apiPath, "3.73.1", latest.versionName);
            assertEquals(apiPath, 1300L * 1024L, latest.sizeBytes);

            File dir = Files.createTempDirectory("sl-stock-fallback").toFile();
            File destination = new File(dir, "stock.apk");
            source.download(destination, null);
            assertArrayEquals(apiPath, expected, Files.readAllBytes(destination.toPath()));
        }
    }

    @Test
    public void reportsBothSourcesWhenAllFail() throws Exception {
        String base = startServer();
        String root = base.substring(0, base.lastIndexOf("/latest"));
        StockApkSource source = new StockApkSource(root + "/missing", root + "/api-403");
        try {
            source.resolveLatest();
            fail("expected resolution failure");
        } catch (IOException expected) {
            String message = expected.getMessage();
            assertTrue(message, message.contains("APKPure API"));
            assertTrue(message, message.contains("403"));
            assertTrue(message, message.contains("APKPure download"));
            assertTrue(message, message.contains("404"));
        }
        File dir = Files.createTempDirectory("sl-stock-nofallback").toFile();
        File destination = new File(dir, "stock.apk");
        try {
            source.download(destination, null);
            fail("expected download failure");
        } catch (IOException expected) {
            String message = expected.getMessage();
            assertTrue(message, message.contains("APKPure API"));
            assertTrue(message, message.contains("APKPure download"));
            assertFalse(destination.exists());
            assertFalse(new File(destination.getPath() + ".part").exists());
        }
    }

    private static byte[] protoWithUrl(String type, String url, byte[] tail) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] typeBytes = type.getBytes(StandardCharsets.ISO_8859_1);
        byte[] urlBytes = url.getBytes(StandardCharsets.ISO_8859_1);
        out.write(0x42);
        out.write(typeBytes.length);
        out.write(typeBytes, 0, typeBytes.length);
        out.write(0x4A);
        out.write(0x84);
        out.write(0x03);
        out.write(urlBytes, 0, urlBytes.length);
        out.write(0x00);
        out.write(tail, 0, tail.length);
        return out.toByteArray();
    }

    /**
     * Tiny HTTP/1.1 server implemented on a plain ServerSocket so the test
     * compiles against the Android boot classpath (no jdk.httpserver module).
     */
    private static final class LocalServer {
        private final ServerSocket socket;
        private volatile boolean running = true;
        private final Thread acceptThread;

        LocalServer() throws IOException {
            socket = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
            acceptThread = new Thread(this::acceptLoop, "sl-test-http");
            acceptThread.setDaemon(true);
        }

        void start() {
            acceptThread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        void close() {
            running = false;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket client = socket.accept();
                    Thread worker = new Thread(() -> handle(client), "sl-test-http-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    if (running) {
                        // Ignore transient accept failures in the test server.
                    }
                }
            }
        }

        private void handle(Socket client) {
            try (Socket s = client) {
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                String requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) {
                    return;
                }
                String path = requestLine.split(" ")[1];
                // Drain request headers.
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    // ignore
                }
                OutputStream out = s.getOutputStream();
                String origin = "http://127.0.0.1:" + socket.getLocalPort();
                if (path.equals("/api-ok")) {
                    String xapk = origin + "/missing-xapk";
                    String apk = origin + "/cdn/Subway+Surfers_3.73.1_APKPure.apk"
                            + "?token=api&_fn=U3Vid2F5IFN1cmZlcnNfdjMuNzMuMV9hcGtwdXJlLmNvbS5hcGs";
                    byte[] body = protoWithUrl("XAPK", xapk,
                            protoWithUrl("APK", apk, new byte[0]));
                    writeResponse(out, 200, "OK",
                            "Content-Type: application/octet-stream\r\n", body);
                } else if (path.equals("/api-no-apk")) {
                    byte[] body = protoWithUrl("XAPK", origin + "/missing-xapk", new byte[0]);
                    writeResponse(out, 200, "OK",
                            "Content-Type: application/octet-stream\r\n", body);
                } else if (path.equals("/api-403")) {
                    writeResponse(out, 403, "Forbidden", "", new byte[0]);
                } else if (path.equals("/api-dead")) {
                    byte[] body = protoWithUrl("APK", origin + "/missing?token=dead", new byte[0]);
                    writeResponse(out, 200, "OK",
                            "Content-Type: application/octet-stream\r\n", body);
                } else if (path.equals("/latest")) {
                    writeResponse(out, 302, "Found",
                            "Location: /cdn/Subway+Surfers_3.73.1_APKPure.apk?token=abc\r\n",
                            new byte[0]);
                } else if (path.startsWith("/cdn/")) {
                    String extra = "Content-Type: application/octet-stream\r\n"
                            + "Content-Disposition: attachment; filename=\"Subway+Surfers_3.73.1_APKPure.apk\"\r\n";
                    writeResponse(out, 200, "OK", extra, syntheticPayload());
                } else if (path.equals("/html")) {
                    String extra = "Content-Type: text/html; charset=utf-8\r\n";
                    writeResponse(out, 200, "OK", extra,
                            "<html>blocked</html>".getBytes(StandardCharsets.UTF_8));
                } else {
                    writeResponse(out, 404, "Not Found", "", new byte[0]);
                }
            } catch (IOException ignored) {
                // Client disconnects after reading headers are normal here.
            }
        }

        private static void writeResponse(OutputStream out, int code, String reason,
                                          String extraHeaders, byte[] body) throws IOException {
            String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                    + extraHeaders
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n"
                    + "\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int prev = -1;
            while (true) {
                int b = in.read();
                if (b < 0) {
                    if (buf.size() == 0) {
                        return null;
                    }
                    break;
                }
                if (b == '\n') {
                    byte[] bytes = buf.toByteArray();
                    int len = bytes.length;
                    if (len > 0 && bytes[len - 1] == '\r') {
                        len--;
                    }
                    return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
                }
                buf.write(b);
                prev = b;
            }
            return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }
}
