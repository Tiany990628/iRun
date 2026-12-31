// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * New versions of the app: the project's latest release on GitHub (drafts and pre-releases
 * are not "latest"), compared with this one's version name. At a start (onLaunch) a newer one
 * is offered in a dialog, unless the user put it off (a day) or skipped it; the settings'
 * check (AboutPage) offers it always. The download is the release's APK, in the
 * browser: Android installs it over this one (same signing key).
 *
 * GitHub is asked at its site, not its API (UpdateSite): the API answers 60 requests in an
 * hour to an address, which many share (a VPN's), and 403 past them; the site counts none.
 * Where the site's answer is not read, the API is asked all the same. No beta channel in iRun:
 * only formal releases are offered.
 */
final class UpdateCheck {
    static final String REPO = UpdateSite.REPO;
    static final String SITE = "https://iosr.pages.dev", SOURCE = SITE;
    // Gone to where the site's answer is not read: with a count of answers to an address.
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases/";
    private static final String PREFS = "update", SKIPPED = "skipped", LATER = "later-version", LATER_UNTIL = "later-until";
    private static final long LATER_FOR = 24 * 3600 * 1000L;
    private static boolean launched;  // one check a process (a start of the app)
    // A start's offer not answered yet, and the activity to show it on: an activity made anew
    // (a configuration change at the start) loses its dialog, and the new one shows it again.
    private static Release pending;
    private static java.lang.ref.WeakReference<Activity> showOn = new java.lang.ref.WeakReference<>(null);

    /** A release: its version ("0.3", no "v"), notes for this language, and where to get it. */
    static final class Release {
        final String version, name, notes, download, page;

        Release(String version, String name, String notes, String download, String page) {
            this.version = version;
            this.name = name;
            this.notes = notes;
            this.download = download;
            this.page = page;
        }
    }

    interface Result {
        /** On the main thread: the newer release, null if this is the latest, or failed with the reason. */
        void done(Release newer, String error);
    }

    private UpdateCheck() {}

    /** At a start of the app (an activity's onCreate): a newer release the user has not put off is offered. */
    static void onLaunch(Activity a) {
        showOn = new java.lang.ref.WeakReference<>(a);
        if (launched) {
            showPending();
            return;
        }
        launched = true;
        final Context app = a.getApplicationContext();
        check(app, (newer, error) -> {
            if (newer == null) return;
            SharedPreferences p = prefs(app);
            if (newer.version.equals(p.getString(SKIPPED, null))) return;
            if (newer.version.equals(p.getString(LATER, null)) && System.currentTimeMillis() < p.getLong(LATER_UNTIL, 0)) return;
            pending = newer;
            showPending();
        });
    }

    private static void showPending() {
        Activity a = showOn.get();
        if (pending == null || a == null || a.isFinishing() || a.isDestroyed()) return;
        offer(a, pending, true);
    }

    /** Asks GitHub on a thread of its own; the answer comes on the main thread. */
    static void check(Context c, Result result) {
        final String current = currentVersion(c);
        final boolean chinese = AppLanguage.locale(c).getLanguage().equals("zh");
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Release newer = null;
            String error = null;
            boolean ofApi = false;
            try {
                newer = site(c, current, chinese);
            } catch (IOException | RuntimeException e) {
                // Not read, or not there: the API then, where the count of answers to an address may be used up.
                ofApi = true;
                android.util.Log.w("iRun", "update check: the site's answer is not read (" + e + "); the API is asked");
                try {
                    newer = api(current, chinese);
                } catch (Limited x) {
                    error = c.getString(R.string.update_rate_limited);
                } catch (Exception x) {
                    error = reason(x);
                }
            }
            android.util.Log.i("iRun", "update check: " + (newer == null ? "the latest" : newer.version + " is newer")
                    + (ofApi ? " (asked of the API)" : " (asked of the site)"));
            if (error != null) android.util.Log.w("iRun", "update check: " + error);
            final Release n = newer;
            final String err = error;
            main.post(() -> result.done(n, err));
        }, "update-check").start();
    }

    /**
     * What GitHub's site says of the releases asked for (UpdateSite; nothing is counted): the
     * newer of them, or null where this is the latest. The latest release by where its page
     * redirects, its notes, where it is newer, from the feed.
     */
    private static Release site(Context c, String current, boolean chinese) throws IOException {
        String tag = UpdateSite.tagOf(redirect(UpdateSite.latest(), current));
        String version = UpdateSite.versionOfTag(tag);
        if (version == null || version.isEmpty()) throw new IOException("the latest release is not named");
        Release newer = null;
        if (compare(version, current) > 0) {
            Cached cached = kept(c, tag);
            UpdateFeed.Entry e = cached == null ? null : cached.entry;
            if (e == null) {  // a new release: what the feed says of it is read once
                FeedAnswer answer = feed(c, null, current);
                e = answer == null ? null : answer.feed.of(tag);
                if (e != null) keep(c, tag, e, answer.etag);
            }
            newer = release(version, e == null ? "" : UpdateFeed.notes(e.html, chinese), tag);
        }
        // Only for the one offered: a HEAD of its APK, or its page where the file is not there.
        if (newer != null) {
            String apk = newer.download;
            if (apk.endsWith(".apk") && !exists(apk, current)) newer = new Release(newer.version, newer.name, newer.notes, newer.page, newer.page);
        }
        return newer;
    }

    /** A release of a tag as the site gives it: the APK by the name the workflow gives it, in the browser as before. */
    private static Release release(String version, String notes, String tag) {
        return new Release(version, "iRun " + version, notes, UpdateSite.asset(tag), "https://iosr.pages.dev/");
    }

    /** Whether the address has the file (a HEAD, not the file). */
    private static boolean exists(String url, String current) {
        try {
            HttpURLConnection h = open(url, current);
            h.setRequestMethod("HEAD");
            try {
                return h.getResponseCode() == 200;
            } finally {
                h.disconnect();
            }
        } catch (IOException e) {
            return false;
        }
    }

    /** Where the address redirects to, which is not followed: it is the answer. */
    private static String redirect(String url, String current) throws IOException {
        HttpURLConnection h = open(url, current);
        h.setInstanceFollowRedirects(false);
        try {
            int code = h.getResponseCode();
            if (code != 302 && code != 301 && code != 307) throw new IOException("HTTP " + code);
            return h.getHeaderField("Location");
        } finally {
            h.disconnect();
        }
    }

    /** The feed, and the ETag its response gave, to be kept with the entry that was read of it. */
    private static final class FeedAnswer {
        final UpdateFeed feed;
        final String etag;

        FeedAnswer(UpdateFeed feed, String etag) {
            this.feed = feed;
            this.etag = etag;
        }
    }

    /** The releases' feed; null where it is the one read before (304, by the ETag kept of it). */
    private static FeedAnswer feed(Context c, String etag, String current) throws IOException {
        HttpURLConnection h = open(UpdateSite.feed(), current);
        if (etag != null && !etag.isEmpty()) h.setRequestProperty("If-None-Match", etag);
        try {
            int code = h.getResponseCode();
            if (code == 304 && etag != null && !etag.isEmpty()) return null;
            if (code != 200) throw new IOException("HTTP " + code);
            UpdateFeed feed;
            try (InputStream in = h.getInputStream()) {
                byte[] body = UpdateVersion.readBoundedBytes(in, UpdateVersion.MAX_RESPONSE_BYTES);
                feed = UpdateFeed.read(new ByteArrayInputStream(body));
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {  // the parser's word for a feed that is not one
                throw new IOException("the feed is not read", e);
            }
            // Only once the feed is read: the ETag then names the entry that is kept of it.
            String answer = h.getHeaderField("ETag");
            return new FeedAnswer(feed, answer);
        } finally {
            h.disconnect();
        }
    }

    /** One lock for the cache's reads and writes: a reader sees the entry and its ETag whole. */
    private static final Object cacheLock = new Object();

    /** The cached entry and the ETag it was read with, in one critical section. */
    private static final class Cached {
        final UpdateFeed.Entry entry;
        final String etag;

        Cached(UpdateFeed.Entry entry, String etag) {
            this.entry = entry;
            this.etag = etag;
        }
    }

    /** What the feed said of the release of a tag, as it was read (keep); null where nothing was. */
    private static Cached kept(Context c, String tag) throws IOException {
        String name = UpdateVersion.cacheFileName(tag);
        if (name == null) return null;
        synchronized (cacheLock) {
            Path p = new File(new File(Kernel.home(c), "update-feed"), name).toPath();
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null;
            if (Files.size(p) > UpdateVersion.MAX_CACHE_BYTES) return null;
            String all;
            try (InputStream in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
                all = UpdateVersion.readBounded(in, UpdateVersion.MAX_CACHE_BYTES);
            } catch (UpdateVersion.TooLargeException ignored) {
                return null;
            }
            int etag = all.indexOf('\n'), title = all.indexOf('\n', etag + 1), link = all.indexOf('\n', title + 1);
            if (etag < 0 || title < 0 || link < 0) return null;
            // The ETag is kept with the entry it was read with, so a 304 names the same thing.
            // Treat an empty header line (absent ETag) or legacy bare "null" as no ETag.
            String savedEtag = all.substring(0, etag);
            if (savedEtag.isEmpty() || "null".equals(savedEtag)) savedEtag = null;
            return new Cached(new UpdateFeed.Entry(all.substring(title + 1, link), all.substring(etag + 1, title), all.substring(link + 1)),
                    savedEtag);
        }
    }

    private static void keep(Context c, String tag, UpdateFeed.Entry e, String etag) throws IOException {
        String name = UpdateVersion.cacheFileName(tag);
        if (name == null) throw new IOException("invalid update tag");
        synchronized (cacheLock) {
            Path dir = new File(Kernel.home(c), "update-feed").toPath();
            Files.createDirectories(dir);
            Path target = dir.resolve(name);
            String payload = UpdateVersion.singleLine(etag) + "\n"
                    + UpdateVersion.singleLine(e.title) + "\n"
                    + UpdateVersion.singleLine(e.link) + "\n"
                    + (e.html == null ? "" : e.html);
            byte[] bytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (bytes.length > UpdateVersion.MAX_CACHE_BYTES) return;
            // Written to an unpredictable temp file, then atomically moved into place.
            Path next = Files.createTempFile(dir, name + ".", ".new");
            boolean moved = false;
            try {
                Files.write(next, bytes);
                try {
                    Files.move(next, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(next, target, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } finally {
                if (!moved) Files.deleteIfExists(next);
            }
        }
    }

    private static HttpURLConnection open(String url, String current) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10_000);
        h.setReadTimeout(15_000);
        h.setRequestProperty("User-Agent", "iRun/" + current);  // github.com answers 403 to a request without one
        return h;
    }

    /** What the API says of the latest release, where the site's answer was not read: the newer, or null where this is the latest. */
    private static Release api(String current, boolean chinese) throws Exception {
        Release latest = fetch("latest", current, chinese);
        return compare(latest.version, current) > 0 ? latest : null;
    }

    /**
     * GitHub answered 403 with nothing left of its 60 checks in an hour for an address, which
     * many share behind one (a VPN's): said to the user in words, as "HTTP 403" says nothing.
     */
    private static final class Limited extends Exception { }

    private static String reason(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /** The sheet that offers a newer release; with "skip this version" at a start's. */
    static void offer(Activity a, Release r, boolean atLaunch) {
        Dialogs.Builder b = Dialogs.sheet(a)
                .setTitle(a.getString(R.string.update_title, r.version, currentVersion(a)))
                .setMessage(r.notes.isEmpty() ? a.getString(R.string.update_no_notes) : r.notes);
        if (atLaunch) {
            // Answered (a button, or back): not shown again in this process.
            b.setPositiveButton(R.string.update_download, (d, w) -> {
                pending = null;
                open(a, r.download);
            });
            b.setOnCancelListener(d -> pending = null);
            b.setNegativeButton(R.string.update_later, (d, w) -> {
                pending = null;
                prefs(a).edit().putString(LATER, r.version).putLong(LATER_UNTIL, System.currentTimeMillis() + LATER_FOR).apply();
            });
            b.setNeutralButton(R.string.update_skip, (d, w) -> {
                pending = null;
                prefs(a).edit().putString(SKIPPED, r.version).apply();
            });
        } else {
            b.setPositiveButton(R.string.update_download, (d, w) -> open(a, r.download));
            b.setNegativeButton(R.string.update_later, null);
            b.setNeutralButton(R.string.update_page, (d, w) -> open(a, r.page));
        }
        b.show().<TextView>findViewById(android.R.id.message).setTextIsSelectable(true);
    }

    static String currentVersion(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v != null ? v : "0";
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    static void open(Context c, String url) {
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            android.widget.Toast.makeText(c, url, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Release fetch(String what, String current, boolean chinese) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(API + what).openConnection();
        h.setConnectTimeout(10_000);
        h.setReadTimeout(15_000);
        h.setRequestProperty("Accept", "application/vnd.github+json");
        h.setRequestProperty("User-Agent", "iRun/" + current);
        try {
            int code = h.getResponseCode();
            if ((code == 403 || code == 429) && "0".equals(h.getHeaderField("X-RateLimit-Remaining"))) throw new Limited();
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            JSONObject j = new JSONObject(read(h.getInputStream()));
            String tag = j.getString("tag_name");
            String page = "https://iosr.pages.dev/";
            String download = page;
            JSONArray assets = j.optJSONArray("assets");
            for (int i = 0; assets != null && i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                if (asset.optString("name").toLowerCase(Locale.ROOT).endsWith(".apk")) {
                    download = asset.optString("browser_download_url", page);
                    break;
                }
            }
            String version = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
            return new Release(version, j.optString("name", tag), notes(j.optString("body", ""), chinese), download, page);
        } finally {
            h.disconnect();
        }
    }

    private static String read(InputStream in) throws java.io.IOException {
        try (InputStream i = in) {
            return UpdateVersion.readBounded(i, UpdateVersion.MAX_RESPONSE_BYTES);
        }
    }

    /**
     * The release notes, in this language and as plain text. The project's notes are English,
     * then a line "---", then Chinese; the Markdown is taken out (headings, emphasis, links,
     * quotes, GitHub's [!NOTE] marks), lists become bullets.
     */
    static String notes(String body, boolean chinese) {
        body = body.replace("\r\n", "\n");
        String[] halves = body.split("\n---+\n");
        String part = halves[0];
        if (halves.length > 1) {
            for (String h : halves) {
                if (hasHan(h) == chinese) { part = h; break; }
            }
        }
        StringBuilder out = new StringBuilder();
        for (String line : part.split("\n")) {
            String l = line.trim();
            if (l.matches(">?\\s*\\[![A-Z]+\\]")) continue;
            l = l.replaceFirst("^>\\s?", "")
                    .replaceFirst("^#{1,6}\\s+", "")
                    .replaceFirst("^[-*]\\s+", "• ")
                    .replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1")
                    .replace("**", "")
                    .replace("`", "");
            if (l.isEmpty() && (out.length() == 0 || out.toString().endsWith("\n\n"))) continue;
            out.append(l).append('\n');
        }
        return out.toString().trim();
    }

    private static boolean hasHan(String s) {
        for (int i = 0; i < s.length(); i++)
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) return true;
        return false;
    }

    /**
     * Versions compared by their numbers: "0.10" after "0.9", "1.0" the same as "1". What follows
     * a "-" is not compared: a build after a tag (scripts/build-apk.sh: "0.2-3-gabc1234") is
     * that tag's version, so the next release is offered to it and the same one is not.
     */
    static int compare(String a, String b) {
        return UpdateVersion.compare(a, b);
    }

    /**
     * Builds in the order they were made: by the release they follow, then by the commits
     * since it ("0.3-2-gabc1234" after "0.3-1-gdef5678", which is after "0.3"). On main's
     * history, the order of their version codes (the number of commits), which Android
     * installs by.
     */
    static int compareBuild(String a, String b) {
        return UpdateVersion.compareBuild(a, b);
    }
}
