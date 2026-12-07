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

    private static final String NAME = DesktopUpdater.expectedName(DesktopUpdater.platformKey(), "9.9.9");

    private DesktopUpdater updater() {
        DesktopUpdater u = new DesktopUpdater(base + "/feed.json", "1.5.129", downloads);
        u.gatekeeper = p -> true;   // the stand-in payload is not a signed DMG; the gate itself has its own tests
        return u;
    }
    private String asset() { return base + "/" + NAME; }

    @Test public void aFeedRowWithNoSha256IsNotOfferedAsAnAvailableUpdate() {
        feed(new JSONObject().put("file", asset()).put("size", PAYLOAD.length));
        DesktopUpdater u = updater();
        DesktopUpdater.Status s = u.check();
        assertTrue(s.error, s.error.contains("sha256"));
        assertEquals("9.9.9", s.version);
        assertFalse("an update we would refuse to download is not available", s.available);
        try { u.download(); fail("downloaded with no sha256"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().matches(".*(no update to download|no sha256).*")); }
    }

    @Test public void aHashedUpdateDownloadsVerifiesAndIsWritten() throws Exception {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/" + NAME, 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        assertTrue(u.check().available);
        Path dest = u.download();
        assertEquals(downloads.toAbsolutePath().normalize().resolve(NAME), dest);
        assertArrayEquals(PAYLOAD, Files.readAllBytes(dest));
        assertFalse("the .part file was renamed away", Files.exists(Path.of(dest + ".part")));
        assertEquals(dest.toString(), u.current().downloaded);
        assertFalse(u.current().downloading);
        assertEquals("a re-check of the same version keeps the download", dest.toString(), u.check().downloaded);
    }

    @Test public void aWrongSha256IsRefusedAndNothingIsSaved() {
        feed(new JSONObject().put("file", asset()).put("sha256", "f".repeat(64)).put("size", PAYLOAD.length));
        route("/" + NAME, 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("a mismatched hash was accepted"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("sha256 mismatch")); }
        assertNothingSaved();
    }

    @Test public void aSizeThatDisagreesWithTheFeedIsRefused() {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length + 999));
        route("/" + NAME, 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("a wrong size was accepted"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("size mismatch")); }
        assertNothingSaved();
    }

    @Test public void aBodyLongerThanTheFeedSizeIsCutOffAndRefused() {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length - 1));
        route("/" + NAME, 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("an oversized body was accepted"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("size mismatch")); }
        assertNothingSaved();
    }

    @Test public void aRedirectToHttpCannotDowngradeTheTransfer() {
        String insecure = "http://evil.example/" + NAME;
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/" + NAME, 302, insecure, new byte[0]);
        DesktopUpdater u = updater();
        u.check();
        try { u.download(); fail("one 302 turned the update channel into plaintext"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("non-https")); }
        assertNothingSaved();
        assertFalse(u.current().downloading);
    }

    @Test public void aRedirectOnAnAllowedSchemeIsFollowed() throws Exception {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/" + NAME, 302, "/real/asset", new byte[0]);
        route("/real/asset", 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.check();
        assertArrayEquals(PAYLOAD, Files.readAllBytes(u.download()));
        assertTrue(seen.contains("/real/asset"));
    }

    @Test public void anHttpFeedOffLoopbackIsRefusedWithoutAnyRequest() {
        DesktopUpdater u = new DesktopUpdater("http://eurobuddha.com/pandaapps/parlons-desktop.json", "1.5.129", downloads);   // never contacted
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
        assertTrue(s.error, s.error.contains("no installer"));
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

    private static void refused(String url, boolean loopbackOrigin) {
        try { DesktopUpdater.checkHop(URI.create(url), loopbackOrigin); fail("allowed: " + url); }
        catch (IOException expected) { }
    }
    private static void allowed(String url, boolean loopbackOrigin) throws IOException {
        DesktopUpdater.checkHop(URI.create(url), loopbackOrigin);
    }

    @Test public void aRedirectFromTheInternetCanNeverReachThisMachine() throws IOException {
        // The automatic check must not be bounceable onto the local Minima node's RPC (or anything else local).
        refused("http://127.0.0.1:9005/send%20amount:1", false);
        refused("https://127.0.0.1:9005/x", false);
        refused("http://localhost:9005/x", false);
        refused("http://127.1.2.3/x", false);
        refused("http://[::1]:9005/x", false);
        refused("http://0.0.0.0:9005/x", false);
        refused("http://evil.localhost/x", false);
        refused("http://eurobuddha.com/x", false);
        refused("file:///etc/passwd", false);
        refused("ftp://eurobuddha.com/x", false);
        allowed("https://github.com/eurobuddha/maxima/releases/download/desktop-v9.9.9/" + NAME, false);
    }

    @Test public void aLoopbackOriginMayUseHttpOnThisMachineOnly() throws IOException {
        allowed("http://127.0.0.1:8080/feed.json", true);
        allowed("http://localhost/feed.json", true);
        allowed("https://github.com/x", true);
        refused("http://evil.example/x", true);
        refused("http://127.0.0.1.evil.example/feed.json", true);
    }

    private static final String SHA = "ab".repeat(32);
    private static String row(String file, long size) {
        return new JSONObject().put("version", "9.9.9").put("platforms", new JSONObject().put(DesktopUpdater.platformKey(),
                new JSONObject().put("file", file).put("sha256", SHA).put("size", size))).toString();
    }
    private DesktopUpdater.Status evaluate(String json, boolean loopbackFeed) {
        return new DesktopUpdater("https://eurobuddha.com/pandaapps/parlons-desktop.json", "1.5.129", downloads)
                .evaluate(json, loopbackFeed, new DesktopUpdater("x", "1.5.129", downloads).current());
    }
    private static final String GH = "https://github.com/eurobuddha/maxima/releases/download/desktop-v9.9.9/";

    @Test public void anHttpsFeedOnlyOffersAnHttpsRowWithTheExpectedNameHashAndSize() {
        assertTrue(evaluate(row(GH + NAME, 100), false).available);
        assertFalse("http file from an https feed", evaluate(row("http://github.com/x/" + NAME, 100), false).available);
        assertFalse("loopback file from an https feed", evaluate(row("http://127.0.0.1:9005/" + NAME, 100), false).available);
        assertFalse("loopback https file from an https feed", evaluate(row("https://127.0.0.1:9005/" + NAME, 100), false).available);
        assertFalse("wrong installer name", evaluate(row(GH + "Evil-9.9.9.dmg", 100), false).available);
        assertFalse("name for another version", evaluate(row(GH + DesktopUpdater.expectedName(DesktopUpdater.platformKey(), "9.9.8"), 100), false).available);
        assertFalse("encoded path tricks", evaluate(row(GH + "..%2F" + NAME, 100), false).available);
        assertFalse("not a URL", evaluate(row("https://exa mple.com/" + NAME, 100), false).available);
        assertFalse("size missing", evaluate(row(GH + NAME, 0), false).available);
        assertFalse("size over 1 GiB", evaluate(row(GH + NAME, DesktopUpdater.MAX_INSTALLER_BYTES + 1), false).available);
        DesktopUpdater.Status bad = evaluate(row("http://127.0.0.1:9005/" + NAME, 100), false);
        assertTrue("the refusal says why", bad.error.contains("https"));
        String weirdVersion = new JSONObject(row(GH + NAME, 100)).put("version", "9.9.9/../../x").toString();
        assertFalse("a version that is not a plain number", evaluate(weirdVersion, false).available);
    }

    @Test public void onlyTheExactEurobuddhaMaximaReleaseUrlIsOffered() {
        // A right file name is not enough: the row must point at OUR release for THIS version, nowhere else.
        String[] foreign = {
            "https://evil.invalid/anything/" + NAME,
            "https://github.com/someone-else/maxima/releases/download/desktop-v9.9.9/" + NAME,
            "https://github.com/eurobuddha/other-repo/releases/download/desktop-v9.9.9/" + NAME,
            "https://github.com/eurobuddha/maxima/releases/download/v0.0.1-not-desktop/" + NAME,
            "https://github.com/eurobuddha/maxima/releases/download/desktop-v9.9.9/" + NAME + "?x=1",
            "https://github.com:443/eurobuddha/maxima/releases/download/desktop-v9.9.9/" + NAME,
            "https://GitHub.com/eurobuddha/maxima/releases/download/desktop-v9.9.9/" + NAME,
        };
        for (String file : foreign) assertFalse(file, evaluate(row(file, 100), false).available);
        assertTrue(evaluate(row("https://github.com/eurobuddha/maxima/releases/download/desktop-v9.9.9/" + NAME, 100), false).available);
    }

    @Test public void anInstallerDownloadIsOnlyEverServedByGitHub() throws IOException {
        DesktopUpdater.checkGitHubHop(URI.create("https://github.com/eurobuddha/maxima/releases/download/desktop-v9.9.9/" + NAME));
        DesktopUpdater.checkGitHubHop(URI.create("https://release-assets.githubusercontent.com/github-production-release-asset/1/abc"));
        DesktopUpdater.checkGitHubHop(URI.create("https://objects.githubusercontent.com/github-production-release-asset-2e65be/1/abc"));
        for (String off : new String[]{"https://evil.example/x", "https://githubusercontent.com.evil.example/x",
                "https://evilgithubusercontent.com/x", "https://github.com.evil.example/x", "https://raw.github.io/x"}) {
            try { DesktopUpdater.checkGitHubHop(URI.create(off)); fail("allowed: " + off); }
            catch (IOException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("off GitHub")); }
        }
    }

    @Test public void aMalformedRedirectIsAnIOExceptionNotACrash() throws Exception {
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/" + NAME, 302, "https://exa mple.com/x", new byte[0]);
        DesktopUpdater u = updater();
        assertTrue(u.check().available);
        try { u.download(); fail("followed a malformed redirect"); }
        catch (IOException e) { assertEquals("malformed redirect", e.getMessage()); }
        assertFalse(u.current().downloading);
        assertNothingSaved();
        route("/feed.json", 302, "https://exa mple.com/x", new byte[0]);
        assertEquals("malformed redirect", u.check().error);
    }

    @Test public void aLoopbackFeedMayNameALoopbackFile() {
        assertTrue(evaluate(row("http://127.0.0.1:8080/" + NAME, 100), true).available);
    }

    @Test public void theOnlyAcceptedNamesAreTheThreeReleaseInstallers() {
        assertEquals("MaximaNode-1.5.130-notarized.dmg", DesktopUpdater.expectedName("mac-arm64", "1.5.130"));
        assertEquals("MaximaNode-1.5.130.msi", DesktopUpdater.expectedName("win-x64", "1.5.130"));
        assertEquals("maximanode_1.5.130_amd64.deb", DesktopUpdater.expectedName("linux-x64", "1.5.130"));
    }

    @Test public void aMacDownloadThatIsNotSignedByUsIsRefusedAndNothingIsSaved() {
        org.junit.Assume.assumeTrue(DesktopUpdater.platformKey().startsWith("mac-"));
        feed(new JSONObject().put("file", asset()).put("sha256", GOOD_SHA).put("size", PAYLOAD.length));
        route("/" + NAME, 200, null, PAYLOAD);
        DesktopUpdater u = updater();
        u.gatekeeper = DesktopUpdater::signedByUs;   // the real gate: a correctly hashed but unsigned file
        assertTrue(u.check().available);
        try { u.download(); fail("an unsigned DMG was revealed"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().contains("not signed")); }
        assertNothingSaved();
        assertFalse(u.current().downloading);
    }

    @Test public void staleOwnPartFilesAreCleanedOthersAreLeft() throws IOException {
        Files.write(downloads.resolve("MaximaNode-1.5.120-notarized.dmg.part"), PAYLOAD);
        Files.write(downloads.resolve("maximanode_1.5.120_amd64.deb.part"), PAYLOAD);
        Files.write(downloads.resolve("someone-else.zip.part"), PAYLOAD);
        updater().cleanStaleParts();
        try (var files = Files.list(downloads)) {
            assertEquals(List.of("someone-else.zip.part"), files.map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.toList()));
        }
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
