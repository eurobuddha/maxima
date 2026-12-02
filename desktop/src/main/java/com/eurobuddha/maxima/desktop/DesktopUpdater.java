package com.eurobuddha.maxima.desktop;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.prefs.Preferences;
import org.json.JSONObject;

/**
 * Parlons Desktop learns about its own updates from a one-app store feed — a Java port of minimaCore
 * Desktop's main/updater.js, same feed shape, same rules:
 *   https://eurobuddha.com/pandaapps/parlons-desktop.json
 *   { "app": "Parlons Desktop", "version": "1.5.129", "date": "…", "notes": "…",
 *     "platforms": { "mac-arm64": { "file": "https://github.com/eurobuddha/maxima/releases/download/desktop-v1.5.129/MaximaNode-1.5.129-notarized.dmg",
 *                                   "sha256": "…", "size": 123 }, "win-x64": {…}, "linux-x64": {…} } }
 * check(): GET the feed (20 s timeouts, never an error dialog — the reason lands in Status.error), compare
 * with APP_VERSION. download(): fetch this platform's file into ~/Downloads, verify sha256 + size, then the
 * UI reveals it. No silent install: the user installs it exactly like a fresh download.
 *
 * TRANSPORT RULES: https on EVERY hop (redirects are followed by hand and each Location is re-checked, so
 * one 302 cannot downgrade the channel to http), and the sha256 is MANDATORY — a feed row without it makes
 * the update unavailable rather than unverified. Only loopback may use http, for a self-hosted feed on this
 * machine. The "updateFeed" preference overrides the URL.
 */
public final class DesktopUpdater {

    public static final String DEFAULT_FEED = "https://eurobuddha.com/pandaapps/parlons-desktop.json";
    static final long CHECK_EVERY_MS = 6 * 3600_000L;
    private static final int FEED_TIMEOUT_MS = 20_000;
    /** Per-read stall limit for the installer; HttpURLConnection has no whole-transfer deadline. */
    private static final int DOWNLOAD_STALL_MS = 60_000;
    private static final int MAX_FEED_BYTES = 1 << 20;
    private static final int MAX_REDIRECTS = 5;

    /** One immutable snapshot of what the feed last said. */
    public static final class Status {
        public final long checkedAt;
        public final boolean available;
        public final String version, notes, date, file, sha256, error, downloaded;
        public final long size;
        public final boolean downloading;

        Status(long checkedAt, boolean available, String version, String notes, String date, String file,
               String sha256, long size, String error, String downloaded, boolean downloading) {
            this.checkedAt = checkedAt; this.available = available; this.version = version; this.notes = notes;
            this.date = date; this.file = file; this.sha256 = sha256; this.size = size; this.error = error;
            this.downloaded = downloaded; this.downloading = downloading;
        }
        Status withError(long at, String e) {
            return new Status(at, available, version, notes, date, file, sha256, size, e, downloaded, false);
        }
        Status withDownload(String path, boolean busy) {
            return new Status(checkedAt, available, version, notes, date, file, sha256, size, error, path, busy);
        }
    }

    private static DesktopUpdater shared;

    private final String feed;
    private final String running;
    private final Path downloads;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile Status status = new Status(0, false, "", "", "", "", "", 0, "", "", false);
    private ScheduledExecutorService timer;

    DesktopUpdater(String feed, String running, Path downloads) {
        this.feed = feed;
        this.running = running;
        this.downloads = downloads;
    }

    /** The app-wide updater: the windows come and go (theme / engine switch), the feed check does not. */
    public static synchronized DesktopUpdater shared() {
        if (shared == null) {
            String override = Preferences.userRoot().node("com/eurobuddha/maxima/desktop").get("updateFeed", "").trim();
            shared = new DesktopUpdater(override.isEmpty() ? DEFAULT_FEED : override, DesktopMain.APP_VERSION,
                    Paths.get(System.getProperty("user.home"), "Downloads"));
        }
        return shared;
    }

    public Status current() { return status; }
    public String running() { return running; }
    public void addListener(Runnable r) { listeners.addIfAbsent(r); }
    public void removeListener(Runnable r) { listeners.remove(r); }

    private void publish(Status s) {
        status = s;
        for (Runnable r : listeners) {
            try { r.run(); } catch (RuntimeException ignored) { }   // a broken UI hook must not stop the checker
        }
    }

    /** First check ~8 s after launch, then every 6 h, on one daemon thread. Idempotent. */
    public synchronized void start() {
        if (timer != null) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "parlons-update-check");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleAtFixedRate(this::check, 8_000, CHECK_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    static String platformKey() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String a = arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x64";
        return (os.startsWith("mac") ? "mac-" : os.startsWith("windows") ? "win-" : "linux-") + a;
    }

    /** Numeric dotted compare: 1 if a > b, -1 if a < b, 0 if equal. Non-numeric parts count as 0. */
    static int cmpVersion(String a, String b) {
        String[] pa = (a == null ? "" : a).split("[.-]");
        String[] pb = (b == null ? "" : b).split("[.-]");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            long x = i < pa.length ? leadingNumber(pa[i]) : 0, y = i < pb.length ? leadingNumber(pb[i]) : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }
    /** parseInt semantics from the JS original: "12rc" → 12, "rc" → 0. */
    private static long leadingNumber(String s) {
        int end = 0;
        while (end < s.length() && end < 18 && Character.isDigit(s.charAt(end))) end++;
        return end == 0 ? 0 : Long.parseLong(s.substring(0, end));
    }

    /** https, or http ONLY to loopback (a self-hosted feed on this machine). Anything else is refused. */
    static boolean schemeOk(URI u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost() == null ? "" : u.getHost();
        return scheme.equals("https")
                || (scheme.equals("http") && (host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost")));
    }

    private static boolean isSha256(String s) { return s.matches("[0-9a-f]{64}"); }

    /**
     * Open url and follow redirects BY HAND, re-checking the scheme of every hop: the scheme was checked on the
     * URL we were handed, a redirect is a new URL and gets the same check. Returns a connection at HTTP 200.
     */
    private HttpURLConnection open(String url, int timeoutMs) throws IOException {
        URI u = URI.create(url);
        for (int hop = 0; ; hop++) {
            if (!schemeOk(u)) throw new IOException("refusing a non-https update URL: " + u.getScheme() + "://" + u.getHost());
            HttpURLConnection c = (HttpURLConnection) u.toURL().openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("User-Agent", "Parlons-Desktop/" + running);
            c.setRequestProperty("Accept", "*/*");
            int code = c.getResponseCode();
            String location = c.getHeaderField("Location");
            if (code >= 300 && code < 400 && location != null) {
                c.disconnect();
                if (hop >= MAX_REDIRECTS) throw new IOException("too many redirects");
                u = u.resolve(location);
                continue;
            }
            if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code); }
            return c;
        }
    }

    /** Read the feed and remember what it says. Never throws; the reason lands in Status.error. */
    public synchronized Status check() {
        Status prev = status;
        try {
            if (!schemeOk(URI.create(feed))) throw new IOException("the update feed must be https");
            HttpURLConnection c = open(feed, FEED_TIMEOUT_MS);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) {
                    body.write(buf, 0, n);
                    if (body.size() > MAX_FEED_BYTES) throw new IOException("update feed is larger than 1 MB");
                }
            } finally { c.disconnect(); }
            JSONObject j = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            JSONObject plats = j.optJSONObject("platforms");
            JSONObject p = plats == null ? null : plats.optJSONObject(platformKey());
            if (p == null) p = new JSONObject();
            String version = j.optString("version", "");
            String file = p.optString("file", "");
            String sha = p.optString("sha256", "").toLowerCase(Locale.ROOT);
            boolean newer = cmpVersion(version, running) > 0;
            // Require the hash HERE too, not just at download time: an update the download step would refuse is
            // not an available update, and offering it would put a dead "Update" button in front of the user.
            boolean available = newer && !file.isEmpty() && isSha256(sha);
            String keep = !prev.downloaded.isEmpty() && prev.version.equals(version) ? prev.downloaded : "";
            publish(new Status(System.currentTimeMillis(), available, version, j.optString("notes", ""),
                    j.optString("date", ""), file, sha, p.optLong("size", 0), "", keep, false));
        } catch (Exception e) {
            publish(prev.withError(System.currentTimeMillis(), e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        return status;
    }

    /**
     * Download this platform's installer into ~/Downloads, verify sha256 and size, and only then give it its
     * real name. A mismatch deletes the partial file: nothing unverified is ever left for the user to run.
     */
    public synchronized Path download() throws IOException {
        Status s = status;
        if (!s.available || s.file.isEmpty()) throw new IOException("no update to download");
        URI u = URI.create(s.file);
        if (!schemeOk(u)) throw new IOException("refusing a non-https download");
        // MANDATORY. On macOS notarization is a second line of defence; the Windows .msi and Linux .deb are
        // unsigned, so the feed's hash is all there is.
        if (!isSha256(s.sha256)) throw new IOException("the feed carries no sha256 for this platform — refusing to download");
        String name = new File(u.getPath() == null ? "" : u.getPath()).getName();
        if (name.isEmpty() || name.startsWith(".")) name = "MaximaNode-" + s.version;
        Files.createDirectories(downloads);
        Path dest = downloads.resolve(name);
        Path part = downloads.resolve(name + ".part");
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException("SHA-256 is not available on this JVM", e); }
        publish(s.withDownload(s.downloaded, true));
        try {
            long total = 0;
            HttpURLConnection c = open(s.file, DOWNLOAD_STALL_MS);
            try (InputStream in = c.getInputStream(); OutputStream out = Files.newOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (s.size > 0 && total > s.size) throw new IOException("size mismatch — the download does not match the feed; not saved");
                    sha.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            } finally { c.disconnect(); }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sha.digest()) hex.append(String.format("%02x", b));
            if (!hex.toString().equals(s.sha256)) throw new IOException("sha256 mismatch — the download does not match the feed; not saved");
            if (s.size > 0 && total != s.size) throw new IOException("size mismatch — the download does not match the feed; not saved");
            Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);
            publish(status.withDownload(dest.toString(), false));
            return dest;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(part);
            publish(status.withDownload(status.downloaded, false));
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
        }
    }

    /** Show the verified installer in Finder / Explorer / the file manager — revealed, never opened. */
    public static void reveal(Path file) {
        try {
            java.awt.Desktop d = java.awt.Desktop.isDesktopSupported() ? java.awt.Desktop.getDesktop() : null;
            if (d != null && d.isSupported(java.awt.Desktop.Action.BROWSE_FILE_DIR)) { d.browseFileDirectory(file.toFile()); return; }
            if (platformKey().startsWith("win-")) { new ProcessBuilder("explorer.exe", "/select," + file).start(); return; }
            if (d != null && d.isSupported(java.awt.Desktop.Action.OPEN)) { d.open(file.getParent().toFile()); return; }
            new ProcessBuilder("xdg-open", file.getParent().toString()).start();
        } catch (Exception ignored) {
            // The full path is already shown in Settings; failing to open a file manager loses nothing.
        }
    }
}
