// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio-in link (kernel/hostlink.h): what this device's
 * microphone hears, sent to the phone's microphone. The link is up once the phone's
 * audio server is, and sends samples as they are captured. Reconnects for as long as it
 * runs. Needs RECORD_AUDIO (MainActivity asks for it); without the grant the record
 * fails and this tries again.
 *
 * The microphone is live only while iOS records: the guest's driver says so on the link
 * (8 bytes, 'IDAR' then 1/0, sent when its input stream starts and stops, and as it
 * stands to a client that connects), and this captures only then — so the microphone
 * indicator is on only while something in iOS records, not while the app merely runs.
 */
final class AudioRecordLink {
    static final int PORT = PanelLink.PORT + 2;
    private static final int FORMAT = 0x55414449;  // 'IDAU'
    private static final int DEMAND = 0x52414449;  // 'IDAR'
    private static final int RATE = 48000;

    private volatile boolean running = true;
    private volatile Socket socket;
    private Thread thread;
    // The demand as the guest last said it: guarded by demandLock, which the reader
    // notifies on a change.
    private final Object demandLock = new Object();
    private boolean demand;
    private Thread demandThread;

    void start() {
        thread = new Thread(this::run, "audio-record-link");
        thread.start();
    }

    void stop() {
        running = false;
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        thread.interrupt();
        synchronized (demandLock) { demandLock.notifyAll(); }
    }

    private boolean isDemand() {
        synchronized (demandLock) { return demand; }
    }

    private void setDemand(boolean d) {
        synchronized (demandLock) {
            demand = d;
            demandLock.notifyAll();
        }
    }

    private void run() {
        while (running) {
            AudioRecord record = null;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 1000);
                s.setTcpNoDelay(true);
                socket = s;
                setDemand(false);  // nothing said yet: off until the guest says otherwise
                OutputStream out = s.getOutputStream();
                ByteBuffer h = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                h.putInt(FORMAT).putInt(RATE).putInt(1).putInt(16);
                out.write(h.array());
                // The demand, from the host: 8 bytes ('IDAR' then 1/0), as it stands on
                // connect and on every change after. Read on its own thread: the capture
                // below blocks on the microphone.
                InputStream in = s.getInputStream();
                demandThread = new Thread(() -> readDemand(in), "audio-record-demand");
                demandThread.setDaemon(true);
                demandThread.start();
                int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT);
                byte[] samples = new byte[RATE / 100 * 2];  // 10 ms
                while (running) {
                    // Wait for the guest to record: the microphone stays off until then.
                    synchronized (demandLock) {
                        while (running && !demand) demandLock.wait(200);
                    }
                    if (!running || !isDemand()) continue;
                    record = new AudioRecord.Builder()
                            .setAudioSource(MediaRecorder.AudioSource.MIC)
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                            .setBufferSizeInBytes(Math.max(2 * RATE / 10 * 2, min))
                            .build();
                    boolean started = false;
                    try {
                        record.startRecording();
                        started = true;
                        while (running && isDemand()) {
                            int n = record.read(samples, 0, samples.length);
                            if (n < 0) throw new IOException("AudioRecord: " + n);
                            if (n > 0) out.write(samples, 0, n);
                        }
                    } finally {
                        if (started) record.stop();
                        record.release();
                        record = null;
                    }
                }
            } catch (IOException | RuntimeException e) {
                // Not running yet, gone, or no microphone (permission): try again.
            } catch (InterruptedException e) {
                return;
            } finally {
                socket = null;
                if (record != null) record.release();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // Reads the demand records (8 bytes each) until the socket closes.
    private void readDemand(InputStream in) {
        byte[] rec = new byte[8];
        try {
            while (running) {
                int got = 0;
                while (got < rec.length) {
                    int n = in.read(rec, got, rec.length - got);
                    if (n < 0) return;
                    got += n;
                }
                ByteBuffer b = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
                if (b.getInt(0) != DEMAND) continue;
                setDemand(b.getInt(4) != 0);
            }
        } catch (IOException e) {
            // The socket closed: the run loop reconnects.
        }
    }
}
