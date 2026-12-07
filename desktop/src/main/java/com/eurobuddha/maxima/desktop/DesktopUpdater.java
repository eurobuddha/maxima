package com.eurobuddha.maxima.desktop;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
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
import java.util.function.Predicate;
import java.util.prefs.Preferences;
import org.json.JSONObject;

/**
 * Parlons Desktop learns about its own updates from a one-app store feed — a Java port of minimaCore
 * Desktop's main/updater.js, same feed shape, stricter rules:
 *   https://eurobuddha.com/pandaapps/parlons-desktop.json
 *   { "app": "Parlons Desktop", "version": "1.5.130", "date": "…", "notes": "…",
 *     "platforms": { "mac-arm64": { "file": "https://github.com/eurobuddha/maxima/releases/download/desktop-v1.5.130/MaximaNode-1.5.130-notarized.dmg",
 *                                   "sha256": "…", "size": 123 }, "win-x64": {…}, "linux-x64": {…} } }
 * check(): GET the feed (20 s timeouts, never an error dialog — the reason lands in Status.error), compare
 * with APP_VERSION. download(): fetch this platform's file into ~/Downloads, verify sha256 + size (+ Gatekeeper
 * on macOS), then the UI reveals it. No silent install: the user installs it exactly like a fresh download.
 *
 * TRANSPORT RULES:
 *  - https on EVERY hop; redirects are followed by hand and each Location is re-checked.
 *  - Loopback is reachable ONLY when the URL we were handed was itself loopback (a self-hosted feed on this
 *    machine, via the "updateFeed" preference). A redirect from anywhere else to 127.0.0.1/localhost is refused
 *    on any scheme — otherwise the automatic check could be bounced onto the local Minima node's RPC port.
 *  - A feed row is only "available" when everything download() will demand is already true: https file (http
 *    only from a loopback feed), the one expected installer name for this platform and version, a sha256, and a
 *    size in (0, 1 GiB].
 */
public final class DesktopUpdater {

    public static final String DEFAULT_FEED = "https://eurobuddha.com/pandaapps/parlons-desktop.json";
    /** Every installer row must be exactly RELEASES + version + "/" + expectedName(platform, version). */
    static final String RELEASES = "https://github.com/eurobuddha/maxima/releases/download/desktop-v";
    static final long CHECK_EVERY_MS = 6 * 3600_000L;
    static final long MAX_INSTALLER_BYTES = 1L << 30;
    private static final int FEED_TIMEOUT_MS = 20_000;
    /** Per-read stall limit; the whole transfer is also bounded by DOWNLOAD_DEADLINE_MS in the read loop. */
    private static final int DOWNLOAD_STALL_MS = 60_000;
    private static final long DOWNLOAD_DEADLINE_MS = 30 * 60_000L;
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
    /** macOS: the verified DMG must also carry OUR Developer ID signature before it is revealed. Tests replace it. */
    Predicate<Path> gatekeeper = DesktopUpdater::signedByUs;

    DesktopUpdater(String feed, String running, Path downloads) {
        this.feed = feed;
        this.running = running;
        this.downloads = downloads.toAbsolutePath().normalize();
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
    public String feed() { return feed; }
    public void addListener(Runnable r) { listeners.addIfAbsent(r); }
    public void removeListener(Runnable r) { listeners.remove(r); }

    private void publish(Status s) {
        status = s;
        for (Runnable r : listeners) {
            try { r.run(); } catch (RuntimeException ignored) { }   // a broken UI hook must not stop the checker
        }
    }

    /** Clear our stale .part files, then first check ~8 s after launch and every 6 h, on one daemon thread. */
    public synchronized void start() {
        if (timer != null) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "parlons-update-check");
            t.setDaemon(true);
            return t;
        });
        timer.execute(this::cleanStaleParts);
        timer.scheduleAtFixedRate(this::check, 8_000, CHECK_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    /** Partial downloads left by a crash or kill. Only our own installer names; other apps' .part files stay. */
    synchronized void cleanStaleParts() {
        try (DirectoryStream<Path> parts = Files.newDirectoryStream(downloads, "{MaximaNode-,maximanode_}*.part")) {
            for (Path p : parts) {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            }
        } catch (IOException | RuntimeException ignored) {
            // No Downloads folder yet, or unreadable: nothing of ours to clean.
        }
    }

    static String platformKey() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String a = arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x64";
        return (os.startsWith("mac") ? "mac-" : os.startsWith("windows") ? "win-" : "linux-") + a;
    }

    /** The one installer name the release publishes for this platform and version (see desktop/publish-feed.sh). */
    static String expectedName(String platform, String version) {
        if (platform.startsWith("mac-")) return "MaximaNode-" + version + "-notarized.dmg";
        if (platform.startsWith("win-")) return "MaximaNode-" + version + ".msi";
        return "maximanode_" + version + "_amd64.deb";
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

    /** Any spelling of this machine: localhost, 127.0.0.0/8, ::1, 0.0.0.0. */
    static boolean isLoopback(URI u) {
        String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        return h.equals("localhost") || h.endsWith(".localhost") || h.matches("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}") || h.equals("::1")
                || h.equals("0:0:0:0:0:0:0:1") || h.equals("0.0.0.0");
    }

    /**
     * The rule for every hop. {@code loopbackOrigin} is true only when the URL the updater was HANDED (the feed,
     * or a file named by a loopback feed) was itself loopback. Otherwise: https, and never this machine.
     */
    static void checkHop(URI u, boolean loopbackOrigin) throws IOException {
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        boolean loopback = isLoopback(u);
        if (loopback && !loopbackOrigin) throw new IOException("refusing a redirect to this machine: " + u.getScheme() + "://" + u.getHost());
        if (scheme.equals("https") || (scheme.equals("http") && loopback)) return;
        throw new IOException("refusing a non-https update URL: " + u.getScheme() + "://" + u.getHost());
    }

    /**
     * An installer download from the pinned GitHub release may only ever be served by GitHub: github.com itself or
     * its asset hosts (release-assets.githubusercontent.com today, objects.githubusercontent.com before).
     */
    static void checkGitHubHop(URI u) throws IOException {
        String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        if (h.equals("github.com") || h.endsWith(".githubusercontent.com")) return;
        throw new IOException("refusing an installer redirect off GitHub: " + h);
    }

    private static boolean isSha256(String s) { return s.matches("[0-9a-f]{64}"); }

    /** Open url and follow redirects BY HAND, re-checking every hop. Returns a connection at HTTP 200. */
    private HttpURLConnection open(String url, int timeoutMs, boolean loopbackOrigin, boolean gitHubOnly) throws IOException {
        URI u = URI.create(url);
        for (int hop = 0; ; hop++) {
            checkHop(u, loopbackOrigin);
            if (gitHubOnly) checkGitHubHop(u);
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
                try { u = u.resolve(location); }
                catch (IllegalArgumentException e) { throw new IOException("malformed redirect", e); }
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
            URI f = URI.create(feed);
            boolean loopbackFeed = isLoopback(f);
            HttpURLConnection c = open(feed, FEED_TIMEOUT_MS, loopbackFeed, false);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) {
                    body.write(buf, 0, n);
                    if (body.size() > MAX_FEED_BYTES) throw new IOException("update feed is larger than 1 MB");
                }
            } finally { c.disconnect(); }
            publish(evaluate(new String(body.toByteArray(), StandardCharsets.UTF_8), loopbackFeed, prev));
        } catch (Throwable e) {   // the scheduled checker must survive anything, including an Error
            publish(prev.withError(System.currentTimeMillis(), e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        return status;
    }

    /**
     * Turn feed JSON into a Status. A row download() would refuse is never "available": an update that cannot be
     * fetched would put a dead "Update" button in front of the user. The reason a newer row was refused lands in
     * error, so Settings can say why.
     */
    Status evaluate(String json, boolean loopbackFeed, Status prev) {
        JSONObject j = new JSONObject(json);
        JSONObject plats = j.optJSONObject("platforms");
        String platform = platformKey();
        JSONObject p = plats == null ? null : plats.optJSONObject(platform);
        if (p == null) p = new JSONObject();
        String version = j.optString("version", "");
        String file = p.optString("file", "");
        String sha = p.optString("sha256", "").toLowerCase(Locale.ROOT);
        long size = p.optLong("size", 0);
        String problem = "";
        if (cmpVersion(version, running) > 0) problem = rowProblem(platform, version, file, sha, size, loopbackFeed);
        boolean available = cmpVersion(version, running) > 0 && problem.isEmpty();
        String keep = !prev.downloaded.isEmpty() && prev.version.equals(version) ? prev.downloaded : "";
        return new Status(System.currentTimeMillis(), available, version, j.optString("notes", ""),
                j.optString("date", ""), file, sha, size, problem, keep, false);
    }

    /** Empty when the row is downloadable as-is; otherwise why not. */
    static String rowProblem(String platform, String version, String file, String sha, long size, boolean loopbackFeed) {
        if (!version.matches("[0-9]{1,6}(\\.[0-9]{1,6}){1,3}")) return "the feed's version is not a plain version number";
        if (file.isEmpty()) return "the feed has no installer for " + platform;
        URI u;
        try { u = new URI(file); } catch (Exception e) { return "the feed's " + platform + " file is not a valid URL"; }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (isLoopback(u) ? !(loopbackFeed && (scheme.equals("http") || scheme.equals("https"))) : !scheme.equals("https"))
            return "the feed's " + platform + " file must be https";
        if (isLoopback(u)) {   // a self-hosted (loopback) feed's own file: the name is still fixed
            String raw = u.getRawPath() == null ? "" : u.getRawPath();
            if (!raw.substring(raw.lastIndexOf('/') + 1).equals(expectedName(platform, version)))
                return "the feed's " + platform + " file is not " + expectedName(platform, version);
        } else {
            // Exact string, not a parsed comparison: another host, owner, repo, tag, port, case, query or encoding
            // is refused, so a compromised feed can only point at our own release assets for this version.
            String pinned = RELEASES + version + "/" + expectedName(platform, version);
            if (!file.equals(pinned)) return "the feed's " + platform + " file is not " + pinned;
        }
        if (!isSha256(sha)) return "the feed carries no sha256 for " + platform;
        if (size <= 0 || size > MAX_INSTALLER_BYTES) return "the feed's " + platform + " size is missing or over 1 GiB";
        return "";
    }

    /**
     * Download this platform's installer into ~/Downloads, verify sha256 and size, and only then give it its
     * real name. Any failure deletes the partial file: nothing unverified is ever left for the user to run.
     */
    public synchronized Path download() throws IOException {
        Status s = status;
        if (!s.available) throw new IOException("no update to download");
        boolean loopbackFeed = isLoopback(URI.create(feed));
        String problem = rowProblem(platformKey(), s.version, s.file, s.sha256, s.size, loopbackFeed);
        if (!problem.isEmpty()) throw new IOException(problem + " — refusing to download");
        String name = expectedName(platformKey(), s.version);
        Path dest = downloads.resolve(name).normalize();
        Path part = downloads.resolve(name + ".part").normalize();
        if (!downloads.equals(dest.getParent()) || !downloads.equals(part.getParent()))
            throw new IOException("refusing to write outside the Downloads folder");
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException("SHA-256 is not available on this JVM", e); }
        Files.createDirectories(downloads);
        publish(s.withDownload(s.downloaded, true));
        String saved = s.downloaded;
        try {
            long total = 0, deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DOWNLOAD_DEADLINE_MS);
            boolean loopbackFile = isLoopback(URI.create(s.file));
            HttpURLConnection c = open(s.file, DOWNLOAD_STALL_MS, loopbackFeed && loopbackFile, !loopbackFile);
            try (InputStream in = c.getInputStream(); OutputStream out = Files.newOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > s.size) throw new IOException("size mismatch — the download does not match the feed; not saved");
                    if (System.nanoTime() > deadline) throw new IOException("the download took longer than 30 minutes; not saved");
                    sha.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            } finally { c.disconnect(); }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sha.digest()) hex.append(String.format("%02x", b));
            if (!hex.toString().equals(s.sha256)) throw new IOException("sha256 mismatch — the download does not match the feed; not saved");
            if (total != s.size) throw new IOException("size mismatch — the download does not match the feed; not saved");
            // The sha256 proves these are the bytes the feed names — but a compromised feed can name any hash. On
            // macOS the DMG must ALSO carry our team's Developer ID signature (codesign requirement, which holds even
            // where Gatekeeper is switched off), and it gets the quarantine flag so Gatekeeper re-assesses it,
            // notarization included, when it is opened. The Windows .msi and Linux .deb are unsigned, so on those
            // platforms the feed's hash is all there is.
            if (platformKey().startsWith("mac-")) {
                quarantine(part);
                if (!gatekeeper.test(part)) throw new IOException("the downloaded installer is not signed by the Parlons developer; not saved");
            }
            Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);
            saved = dest.toString();
            return dest;
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(part); } catch (IOException ignored) { }
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
        } finally {
            publish(status.withDownload(saved, false));   // never leave the UI on "downloading"
        }
    }

    /** Mark the file as downloaded from the internet, exactly like a browser does. Best effort. */
    private static void quarantine(Path file) {
        try {
            String value = String.format("0081;%08x;Parlons Desktop;", System.currentTimeMillis() / 1000);
            new ProcessBuilder("/usr/bin/xattr", "-w", "com.apple.quarantine", value, file.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                    .waitFor(20, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // The codesign requirement below is the gate; the flag only adds Gatekeeper's open-time re-check.
        }
    }

    /** Apple Developer ID team that signs every Parlons / Maxima Desktop DMG (desktop/release-mac.sh). */
    static final String TEAM_ID = "Z4JD286WF4";

    /**
     * codesign: is this disk image signed with a Developer ID certificate issued to OUR team? Checked with an
     * explicit requirement rather than spctl, because spctl accepts anything on a Mac with Gatekeeper disabled.
     */
    static boolean signedByUs(Path dmg) {
        String requirement = "anchor apple generic and certificate 1[field.1.2.840.113635.100.6.2.6] exists"
                + " and certificate leaf[field.1.2.840.113635.100.6.1.13] exists"
                + " and certificate leaf[subject.OU] = \"" + TEAM_ID + "\"";
        try {
            Process p = new ProcessBuilder("/usr/bin/codesign", "--verify", "--strict", "-R=" + requirement, dmg.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); return false; }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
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
