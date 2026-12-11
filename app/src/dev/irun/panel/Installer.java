// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Puts IPA files into iOS (InstallActivity hands them to MainActivity, which calls this).
 * The app's part is unpacking: an IPA's Payload/ goes into iOS's inbox,
 * /private/var/mobile/Media/iRunInbox/NAME (written as NAME.part, renamed when whole), and
 * a byte into the FIFO .wake there wakes the installer daemon in iOS
 * (guest/installer/irun-installd.m), which installs it: its icon appears on the Home
 * Screen, or iOS says why not. While iOS is not running nobody reads the FIFO: the daemon
 * looks into the inbox when it starts.
 */
final class Installer {
    private static final String TAG = "iRun";
    static final String ACTION = "dev.irun.panel.INSTALL";
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private Installer() { }

    /** The name a content provider gives the file, or null. */
    static String displayName(Context c, Uri u) {
        if ("file".equals(u.getScheme())) return u.getLastPathSegment();
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getString(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "no name for " + u, e);
        }
        return null;
    }

    /** Installs the files of an ACTION intent (in its clip), one after the other. A file
     *  that is not an IPA is FileTransfer's (MainActivity calls both on the same intent). */
    static void handle(Context c, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction()) || intent.getClipData() == null) return;
        Context app = c.getApplicationContext();
        // The iPhone's inbox, whatever device the app is by the time a file is unpacked: the
        // installer daemon is the iPhone's (InstallActivity takes no file as another device).
        File home = Device.PHONE.home(app);
        ClipData clip = intent.getClipData();
        for (int i = 0; i < clip.getItemCount(); i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u == null) continue;
            String name = displayName(app, u);
            if (name != null && !name.toLowerCase(Locale.ROOT).endsWith(".ipa")) continue;
            worker.execute(() -> install(app, home, u));
        }
    }

    private static void install(Context c, File home, Uri uri) {
        File inbox = new File(home, "root/private/var/mobile/Media/iRunInbox");
        String name = displayName(c, uri);
        if (name == null) name = String.valueOf(uri.getLastPathSegment());
        String entry = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
        File part = new File(inbox, entry + ".part");
        try {
            if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("cannot make " + inbox);
            long size = size(c, uri), free = new StatFs(inbox.getPath()).getAvailableBytes();
            if (size > 0 && size * 2 > free) {  // the app unpacked is about as big again
                toast(c, c.getString(R.string.ipa_no_space, Setup.bytes(size * 2), Setup.bytes(free)));
                return;
            }
            int found = unpack(c, uri, part);
            if (found != 0) {
                deleteAll(part);
                toast(c, c.getString(found < 0 ? R.string.ipa_not_zip : R.string.ipa_no_payload, name));
                return;
            }
            if (!part.renameTo(new File(inbox, entry))) throw new IOException("cannot rename " + part);
        } catch (IOException | SecurityException e) {
            Log.e(TAG, "cannot unpack " + uri, e);
            deleteAll(part);
            toast(c, c.getString(R.string.ipa_read_failed, name));
            return;
        }
        wake(new File(inbox, ".wake"));
    }

    /** Payload/ of the IPA into `to`. 0: done; -1: not a ZIP archive; 1: no Payload/ in it. */
    private static int unpack(Context c, Uri uri, File to) throws IOException {
        // ZipFile reads the central directory. The old ZipInputStream read local
        // headers and threw "invalid entry size" at entry end when a header
        // declared a bogus uncompressed size, even though the data was intact
        // (seen in the wild: expected 3012524317 but got 22873109 bytes).
        // ZipFile needs a seekable file: when the provider's file is seekable
        // it is read directly (no staging copy); otherwise the stream is
        // staged in the cache dir first, as before.
        File tmp = null;
        try (DirectFile direct = directFile(c, uri)) {
            File source;
            if (direct != null && isZip(direct.file)) {
                source = direct.file;
            } else if (direct != null) {
                return -1;  // a real file, but not a ZIP archive
            } else {
                tmp = File.createTempFile("ipa_", ".zip", c.getCacheDir());
                try (InputStream raw = c.getContentResolver().openInputStream(uri)) {
                    if (raw == null) throw new IOException("no stream");
                    try (OutputStream out = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[1 << 16];
                        for (int n; (n = raw.read(buf)) > 0; ) out.write(buf, 0, n);
                    }
                }
                if (!isZip(tmp)) return -1;
                source = tmp;
            }
            try (ZipFile zip = new ZipFile(source)) {
                if (zip.size() == 0) return -1;
                ArrayList<ZipEntry> entries = new ArrayList<>();
                boolean payload = false;
                for (Enumeration<? extends ZipEntry> it = zip.entries(); it.hasMoreElements(); ) {
                    ZipEntry e = it.nextElement();
                    if (!e.getName().startsWith("Payload/")) continue;  // iTunesMetadata, SwiftSupport, Symbols
                    payload = true;
                    entries.add(e);
                }
                if (!payload) return 1;
                extractEntries(source, entries, to);
                return 0;
            }
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    /** A seekable file ZipFile can read, with the descriptor that keeps a
     *  /proc/self/fd path alive. The caller closes it (and with it the
     *  descriptor) when every ZipFile on the file is closed. */
    private static final class DirectFile implements AutoCloseable {
        final File file;
        private final ParcelFileDescriptor pfd;

        DirectFile(File file, ParcelFileDescriptor pfd) {
            this.file = file;
            this.pfd = pfd;
        }

        @Override
        public void close() {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (IOException ignored) {
                    // Already closing.
                }
            }
        }
    }

    /** The provider's file when it is seekable (a real file: a file manager,
     *  the Downloads provider), or null when only a stream is available. A
     *  /proc/self/fd path is returned for content URIs: opening it is a new
     *  open of the same file, so no staging copy is needed. Pipes fail the
     *  lseek (ESPIPE) and fall back to staging, as do providers that only
     *  offer a stream. */
    private static DirectFile directFile(Context c, Uri uri) {
        if ("file".equals(uri.getScheme())) {
            String path = uri.getPath();
            if (path == null) return null;
            File f = new File(path);
            // A file the path cannot read still goes through the stream: the
            // provider may grant read permission on the URI alone.
            return f.isFile() && f.canRead() ? new DirectFile(f, null) : null;
        }
        ParcelFileDescriptor pfd;
        try {
            pfd = c.getContentResolver().openFileDescriptor(uri, "r");
        } catch (IOException | RuntimeException e) {
            Log.i(TAG, "no file descriptor for " + uri + " (" + e.getMessage() + "), staging");
            return null;
        }
        if (pfd == null) return null;
        try {
            FileDescriptor fd = pfd.getFileDescriptor();
            if (Os.lseek(fd, 0, OsConstants.SEEK_END) < 0) {
                pfd.close();
                return null;
            }
            Os.lseek(fd, 0, OsConstants.SEEK_SET);
            return new DirectFile(new File("/proc/self/fd/" + pfd.getFd()), pfd);
        } catch (IOException | ErrnoException | RuntimeException e) {
            Log.i(TAG, "no direct file for " + uri + " (" + e.getMessage() + "), staging");
            try {
                pfd.close();
            } catch (IOException ignored) {
                // Already closing.
            }
            return null;
        }
    }

    /** Extracts the entries, in parallel when there is work to split: each
     *  thread opens its own ZipFile on the same file (opened once per thread)
     *  and extracts its share. Entries are independent files, so the order
     *  does not matter; a failure in any thread fails the install, as before. */
    private static void extractEntries(File source, ArrayList<ZipEntry> entries, File to) throws IOException {
        String dest = to.getCanonicalPath() + File.separator;
        int threads = Math.min(4, Runtime.getRuntime().availableProcessors());
        if (threads <= 1 || entries.size() <= 1) {
            try (ZipFile zip = new ZipFile(source)) {
                for (ZipEntry e : entries) extractOne(zip, e, to, dest);
            }
            return;
        }
        ArrayList<ArrayList<ZipEntry>> groups = new ArrayList<>();
        for (int i = 0; i < threads; i++) groups.add(new ArrayList<>());
        for (int i = 0; i < entries.size(); i++) groups.get(i % threads).add(entries.get(i));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        ArrayList<Future<?>> done = new ArrayList<>();
        try {
            for (ArrayList<ZipEntry> g : groups) {
                if (g.isEmpty()) continue;
                done.add(pool.submit(() -> {
                    try (ZipFile zip = new ZipFile(source)) {
                        for (ZipEntry e : g) extractOne(zip, e, to, dest);
                    }
                    return null;
                }));
            }
            for (Future<?> f : done) {
                try {
                    f.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof IOException) throw (IOException) cause;
                    throw new IOException(cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** One entry into `to`, as unpack() did serially: the zip-slip guard and
     *  the directory/file handling are unchanged. */
    private static void extractOne(ZipFile zip, ZipEntry e, File to, String dest) throws IOException {
        File f = new File(to, e.getName());
        if (!f.getCanonicalPath().startsWith(dest)) return;
        if (e.isDirectory()) {
            f.mkdirs();
            return;
        }
        f.getParentFile().mkdirs();
        try (InputStream in = new BufferedInputStream(zip.getInputStream(e), 1 << 16);
             OutputStream out = new FileOutputStream(f)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
    }

    /** True when the file starts with a ZIP signature (local header, empty archive, spanned). */
    private static boolean isZip(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] magic = new byte[4];
            if (in.read(magic) != 4) return false;
            int sig = (magic[0] & 0xFF) | (magic[1] & 0xFF) << 8
                    | (magic[2] & 0xFF) << 16 | (magic[3] & 0xFF) << 24;
            return sig == 0x04034B50 || sig == 0x06054B50 || sig == 0x08074B50;
        } catch (IOException e) {
            return false;
        }
    }

    private static long size(Context c, Uri u) {
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getLong(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "no size for " + u, e);
        }
        return -1;
    }

    /** A byte into the daemon's FIFO; nothing if nobody reads it (iOS not running yet).
     *  Shared with FileTransfer: the same FIFO wakes installd for both inboxes. */
    static void wake(File fifo) {
        try {
            FileDescriptor fd = Os.open(fifo.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try {
                Os.write(fd, new byte[] {'\n'}, 0, 1);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | IOException e) {
            Log.i(TAG, "installer not running (" + e.getMessage() + "): it looks when iOS starts");
        }
    }

    private static void toast(Context c, String text) {
        Log.w(TAG, text);
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(c, text, Toast.LENGTH_LONG).show());
    }

    private static void deleteAll(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File ch : children) deleteAll(ch);
        f.delete();
    }
}
