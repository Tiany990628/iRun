// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Any file shared to iRun that is not an IPA (InstallActivity hands them to MainActivity,
 * which calls this): copied whole into iOS's files inbox,
 * /private/var/mobile/Media/iRunFiles/NAME (written as NAME.part, renamed when whole), and
 * a byte into the installer's FIFO .wake wakes the guest daemon
 * (guest/installer/irun-installd.m), which moves it into the Files app's Downloads folder,
 * so it shows in Files > On My iPhone > Downloads. While iOS is not running nobody
 * reads the FIFO: the daemon looks into the inbox when it starts.
 */
final class FileTransfer {
    private static final String TAG = "iRun";
    static final String ACTION = "dev.irun.panel.SEND_FILES";
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private FileTransfer() { }

    /** Sends the files of an intent (in its clip), one after the other; an IPA is Installer. */
    static void handle(Context c, Intent intent) {
        if (intent == null || intent.getClipData() == null) return;
        Context app = c.getApplicationContext();
        ClipData clip = intent.getClipData();
        for (int i = 0; i < clip.getItemCount(); i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u == null) continue;
            String name = Installer.displayName(app, u);
            if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".ipa")) continue;
            worker.execute(() -> send(app, u));
        }
    }

    private static void send(Context c, Uri uri) {
        File inbox = new File(Kernel.home(c), "root/private/var/mobile/Media/iRunFiles");
        String name = sanitize(Installer.displayName(c, uri));
        if (name == null) name = sanitize(uri.getLastPathSegment());
        if (name == null) name = "file";
        String entry = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date())
                + "-" + name;
        File part = new File(inbox, entry + ".part");
        try {
            if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("cannot make " + inbox);
            long size = size(c, uri), free = new StatFs(inbox.getPath()).getAvailableBytes();
            if (size > 0 && size > free) {
                toast(c, c.getString(R.string.ipa_no_space, Setup.bytes(size), Setup.bytes(free)));
                return;
            }
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("no stream");
                try (OutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                }
            }
            if (!part.renameTo(new File(inbox, entry))) throw new IOException("cannot rename " + part);
        } catch (IOException | SecurityException e) {
            Log.e(TAG, "cannot copy " + uri, e);
            deleteAll(part);
            toast(c, c.getString(R.string.ipa_read_failed, name));
            return;
        }
        // The installer's FIFO: the same wake that tells installd an IPA is there also
        // tells it a file is (its scan looks into both inboxes).
        Installer.wake(new File(Kernel.home(c), "root/private/var/mobile/Media/iRunInbox/.wake"));
        toast(c, c.getString(R.string.file_sent, name));
    }

    /** The name as a plain file name (a provider's name has no separator; a path's might). */
    private static String sanitize(String name) {
        if (name == null) return null;
        String clean = name.replaceAll("[/\\x00-\\x1F]", "_").trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) return "file";
        return clean;
    }

    private static long size(Context c, Uri u) {
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getLong(0);
        } catch (RuntimeException e) {
            Log.w(TAG, "no size for " + u, e);
        }
        return -1;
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
