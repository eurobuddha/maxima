package com.eurobuddha.maxima.desktop;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Guards on the app's own update channel — a JVM port of minimaCore Desktop's scripts/updater-test.cjs.
 * This is the one path that puts an executable in front of the user: a redirect must not downgrade the
 * transfer to http, and a feed that omits the hash must not produce an UNVERIFIED installer in Downloads.
 *
 * No network: a real HTTP server on 127.0.0.1 (the loopback exception the updater allows for a self-hosted
 * feed) serves the feed and the "installer", so the real transport code runs end to end.
 */
public class DesktopUpdaterTest {
    private static final byte[] PAYLOAD = "pretend this is a dmg".getBytes(StandardCharsets.UTF_8);
    private static final String GOOD_SHA = sha256(PAYLOAD);

    /** path → {status, location-or-null, body}. Anything unrouted is a 404. */
    private final Map<String, Object[]> routes = new ConcurrentHashMap<>();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String base;
    private Path downloads;

    @Before public void up() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            seen.add(x.getRequestURI().getPath());
            Object[] r = routes.getOrDefault(x.getRequestURI().getPath(), new Object[]{404, null, new byte[0]});
            if (r[1] != null) x.getResponseHeaders().add("Location", (String) r[1]);
            byte[] body = (byte[]) r[2];
            x.sendResponseHeaders((Integer) r[0], body.length == 0 ? -1 : body.length);
            try (OutputStream o = x.getResponseBody()) { o.write(body); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        downloads = Files.createTempDirectory("parlons-upd-");
    }

    @After public void down() throws IOException {
        server.stop(0);
        try (var files = Files.walk(downloads)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private static String sha256(byte[] b) {
        try {
            StringBuilder s = new StringBuilder();
            for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) s.append(String.format("%02x", x));
            return s.toString();
        } catch (Exception e) { throw new AssertionError(e); }
    }

    private void route(String path, int status, String location, byte[] body) { routes.put(path, new Object[]{status, location, body}); }

    /** A feed offering 9.9.9 with one row for THIS platform. */
    private void feed(JSONObject row) {
        JSONObject f = new JSONObject().put("app", "Parlons Desktop").put("version", "9.9.9").put("notes", "n")
                .put("date", "2026-01-01").put("platforms", new JSONObject().put(DesktopUpdater.platformKey(), row));
        route("/feed.json", 200, null, f.toString().getBytes(StandardCharsets.UTF_8));
    }

    private DesktopUpdater updater() { return new DesktopUpdater(base + "/feed.json", "1.5.129", downloads); }
    private String asset() { return base + "/MaximaNode-9.9.9-notarized.dmg"; }

    @Test public void aFeedRowWithNoSha256IsNotOfferedAsAnAvailableUpdate() {
        feed(new JSONObject().put("file", asset()).put("size", PAYLOAD.length));
        DesktopUpdater u = updater();
        DesktopUpdater.Status s = u.check();
        assertEquals("the feed itself parsed fine", "", s.error);
        assertEquals("9.9.9", s.version);
        assertFalse("an update we would refuse to download is not available", s.available);
        try { u.download(); fail("downloaded with no sha256"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().matches(".*(no update to download|no sha256).*")); }
    }

    @Test public void aHashedUpdateDownloadsVerifiesAndIsWritten() throws Exception {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/MaximaNode-9.9.9-notarized.dmg", 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        assertTrue(u.check().available);
        Path dest = u.download();
        assertEquals(downloads.resolve("MaximaNode-9.9.9-notarized.dmg"), dest);
        assertArrayEquals(PAYLOAD, Files.readAllBytes(dest));
        assertFalse("the .part file was renamed away", Files.exists(Path.of(dest + ".part")));
        assertEquals(dest.toString(), u.current().downloaded);
        assertFalse(u.current().downloading);
        assertEquals("a re-check of the same version keeps the download", dest.toString(), u.check().downloaded);
    }

    @Test public void aWrongSha256IsRefusedAndNothingIsSaved() {
        feed(new JSONObject().put("file", asset()).put("sha256", "f".repeat(64)).put("size", PAYLOAD.length));
        route("/MaximaNode-9.9.9-notarized.dmg", 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("a mismatched hash was accepted"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("sha256 mismatch")); }
        assertNothingSaved();
    }

    @Test public void aSizeThatDisagreesWithTheFeedIsRefused() {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length + 999));
        route("/MaximaNode-9.9.9-notarized.dmg", 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("a wrong size was accepted"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("size mismatch")); }
        assertNothingSaved();
    }

    @Test public void aBodyLongerThanTheFeedSizeIsCutOffAndRefused() {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length - 1));
        route("/MaximaNode-9.9.9-notarized.dmg", 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("an oversized body was accepted"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("size mismatch")); }
        assertNothingSaved();
    }

    @Test public void aRedirectToHttpCannotDowngradeTheTransfer() {
        String insecure = "http://evil.example/MaximaNode-9.9.9-notarized.dmg";
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/MaximaNode-9.9.9-notarized.dmg", 302, insecure, new byte[0]);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("one 302 turned the update channel into plaintext"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("non-https")); }
        assertNothingSaved();
        assertFalse(u.current().downloading);
    }

    @Test public void aRedirectOnAnAllowedSchemeIsFollowed() throws Exception {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/MaximaNode-9.9.9-notarized.dmg", 302, "/real/asset", new byte[0]);
        route("/real/asset", 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        assertArrayEquals(PAYLOAD, Files.readAllBytes(u.download()));
        assertTrue(seen.contains("/real/asset"));
    }

    @Test public void anHttpFeedOffLoopbackIsRefusedWithoutAnyRequest() {
        DesktopUpdater u = new DesktopUpdater("http://eurobuddha.com/pandaapps/parlons-desktop.json", "1.5.129", downloads);
        DesktopUpdater.Status s = u.check();
        assertTrue(s.checkedAt > 0);
        assertTrue(s.error, s.error.contains("https"));
        assertFalse(s.available);
    }

    @Test public void aMissingFeedIsAnErrorStatusNotAnException() {
        DesktopUpdater.Status s = updater().check();   // nothing routed: 404
        assertTrue(s.checkedAt > 0);
        assertEquals("HTTP 404", s.error);
        assertFalse(s.available);
    }

    @Test public void theSameOrOlderVersionIsNotAnUpdate() {
        JSONObject row = new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length);
        route("/feed.json", 200, null, new JSONObject().put("version", "1.5.129")
                .put("platforms", new JSONObject().put(DesktopUpdater.platformKey(), row)).toString().getBytes(StandardCharsets.UTF_8));
        assertFalse(updater().check().available);
    }

    @Test public void aFeedWithoutThisPlatformIsNotAnUpdate() {
        route("/feed.json", 200, null, new JSONObject().put("version", "9.9.9")
                .put("platforms", new JSONObject().put("plan9-mips", new JSONObject().put("file", asset()).put("sha256", GOOD_SHA)))
                .toString().getBytes(StandardCharsets.UTF_8));
        DesktopUpdater.Status s = updater().check();
        assertEquals("", s.error);
        assertFalse(s.available);
    }

    @Test public void versionsCompareNumericallyNotAsText() {
        assertEquals(1, DesktopUpdater.cmpVersion("1.5.130", "1.5.129"));
        assertEquals(1, DesktopUpdater.cmpVersion("1.5.10", "1.5.9"));
        assertEquals(-1, DesktopUpdater.cmpVersion("1.5.129", "1.6"));
        assertEquals(0, DesktopUpdater.cmpVersion("1.5", "1.5.0"));
        assertEquals(0, DesktopUpdater.cmpVersion("", null));
        assertEquals(1, DesktopUpdater.cmpVersion("2.0.0-rc1", "1.9.9"));
    }

    @Test public void onlyHttpsOrLoopbackHttpIsAllowed() {
        assertTrue(DesktopUpdater.schemeOk(URI.create("https://eurobuddha.com/pandaapps/parlons-desktop.json")));
        assertTrue(DesktopUpdater.schemeOk(URI.create("http://127.0.0.1:8080/feed.json")));
        assertTrue(DesktopUpdater.schemeOk(URI.create("http://localhost/feed.json")));
        assertFalse(DesktopUpdater.schemeOk(URI.create("http://eurobuddha.com/feed.json")));
        assertFalse(DesktopUpdater.schemeOk(URI.create("http://127.0.0.1.evil.example/feed.json")));
        assertFalse(DesktopUpdater.schemeOk(URI.create("file:///etc/passwd")));
        assertFalse(DesktopUpdater.schemeOk(URI.create("ftp://eurobuddha.com/x")));
    }

    @Test public void theDefaultFeedIsTheStoreHostOverHttps() {
        assertEquals("https://eurobuddha.com/pandaapps/parlons-desktop.json", DesktopUpdater.DEFAULT_FEED);
        assertEquals(6 * 3600_000L, DesktopUpdater.CHECK_EVERY_MS);
    }

    private void assertNothingSaved() {
        try (var files = Files.list(downloads)) {
            assertEquals("nothing may be left in Downloads", 0, files.count());
        } catch (IOException e) { throw new AssertionError(e); }
    }
}
