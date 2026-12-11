// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.IOException;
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
 * The microphone is live while this runs: the link has no signal for when iOS is
 * actually recording, so capturing cannot wait for a recording to start.
 */
final class AudioRecordLink {
    static final int PORT = PanelLink.PORT + 2;
    private static final int FORMAT = 0x55414449;  // 'IDAU'
    private static final int RATE = 48000;

    private volatile boolean running = true;
    private volatile Socket socket;
    private Thread thread;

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
    }

    private void run() {
        while (running) {
            AudioRecord record = null;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 1000);
                s.setTcpNoDelay(true);
                socket = s;
                int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT);
                record = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(2 * RATE / 10 * 2, min))
                        .build();
                OutputStream out = s.getOutputStream();
                ByteBuffer h = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                h.putInt(FORMAT).putInt(RATE).putInt(1).putInt(16);
                out.write(h.array());
                record.startRecording();
                byte[] samples = new byte[RATE / 100 * 2];  // 10 ms
                while (running) {
                    int n = record.read(samples, 0, samples.length);
                    if (n < 0) throw new IOException("AudioRecord: " + n);
                    if (n > 0) out.write(samples, 0, n);
                }
            } catch (IOException | RuntimeException e) {
                // Not running yet, gone, or no microphone (permission): try again.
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
}
