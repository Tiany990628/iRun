// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.Manifest;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone (or the Apple Watch: Device) that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    private PanelLink link;
    private AudioLink sound;
    private AudioRecordLink mic;
    private boolean started;
    private CameraLink camera;
    private VolumeLink volume;          // iOS's volume, for the phone's media volume
    private android.media.AudioManager audio;
    private int maxVolume;
    private float guestVolume = -1;  // iOS's, the last said
    private float sentVolume = -1;   // what the phone last told iOS
    private volatile long guestAt;   // when iOS's last came
    private PanelView panel;
    private HomeReady homeReady;
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(LocaleHelper.wrap(base));
    }

    private boolean watch;

    /** The watch's case around its panel, with the Digital Crown and the side button (WatchCase). */
    private android.view.View withWatchCase(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        all.addView(panel);
        all.addView(new WatchCase(this, panel, () -> link));
        return all;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        // The microphone, for the phone's: asked for once, here, so the phone has one
        // before anything records (AudioRecordLink starts once it is granted).
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 2);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars (hidden, onWindowFocusChanged) and around
        // a camera cutout, as the phone's own panel goes around its.
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        if (Build.VERSION.SDK_INT >= 30) watchSystemBars();

        audio = getSystemService(android.media.AudioManager.class);
        maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        panel = new PanelView(this);
        link = new PanelLink(panel);
        panel.setLink(link);
        watch = Device.current(this) == Device.WATCH;
        // The watch's system has no daemon of ours to say its face is up (PanelView waits instead).
        if (!watch) homeReady = new HomeReady(this, panel);
        if (watch) setContentView(withWatchCase(panel)); else setContentView(panel);
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) {  // shared files (InstallActivity)
            Installer.handle(this, getIntent());  // IPA files
            FileTransfer.handle(this, getIntent());  // any other file, to iOS's Files
        }
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        Installer.handle(this, intent);
        FileTransfer.handle(this, intent);
    }

    /** A back with no gesture to follow — the back key: out of the app, to Android. This
     * is the way out while iOS is up: the top and bottom edges are iOS's, and the left
     * edge is iOS's back swipe, so nothing else reaches Android from here. A back
     * gesture from the right edge (iOS has none there) does nothing. */
    private void backWithoutGesture() {
        moveTaskToBack(true);
    }

    /**
     * The system bars, once hidden, come back for a moment when the user swipes from an
     * edge — and the exclusion rects cannot stop that: the home gesture cannot be opted
     * out of, so a swipe up from the bottom still asks for the bars transiently. Hide
     * them again the moment they show, so they flash at most instead of standing for
     * seconds. The insets are passed on unchanged: the panel lays out full-screen
     * regardless of them.
     */
    @android.annotation.TargetApi(30)
    private void watchSystemBars() {
        getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
            if (insets.isVisible(WindowInsets.Type.systemBars())) applyImmersiveMode();
            return insets;
        });
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) does nothing.
     * A back with no gesture (the button, which gets onBackInvoked alone) is
     * backWithoutGesture: out of the app, to Android.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes
                    private boolean rightEdge;  // a gesture from the right edge is under way

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // iOS has no back from the right edge: that gesture does nothing.
                        rightEdge = e.getSwipeEdge() == BackEvent.EDGE_RIGHT;
                        following = !rightEdge && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = false;
                        rightEdge = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following;
                        boolean wasRightEdge = rightEdge;
                        following = false;
                        rightEdge = false;
                        if (wasFollowing) panel.backEnd(true);
                        else if (!wasRightEdge) backWithoutGesture();  // the button: no gesture at all
                        // a right-edge gesture: nothing — iOS has none there, and the way
                        // out is the back key.
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backWithoutGesture);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backWithoutGesture();
            return true;
        }
        // The phone's buttons (consumer page) and a physical keyboard (keyboard page):
        // anything else is the system's or a view's.
        int page, usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                page = PanelLink.USAGE_PAGE_CONSUMER;
                usage = watch ? PanelLink.USAGE_HOME : PanelLink.USAGE_VOLUME_UP;
                break;
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                page = PanelLink.USAGE_PAGE_CONSUMER;
                usage = watch ? PanelLink.USAGE_POWER : PanelLink.USAGE_VOLUME_DOWN;
                break;
            default:
                usage = keyboardUsage(e.getKeyCode());
                if (usage == 0) return super.dispatchKeyEvent(e);
                page = PanelLink.USAGE_PAGE_KEYBOARD;
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(page, usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    /**
     * A physical keyboard's key, as a HID keyboard-page usage (0x07, the USB HID Usage
     * Tables' Keyboard/Keypad page), or 0 if it has none. iOS applies its own layout to
     * the usage, so this maps the physical key, not the character: '@' is Shift+2, not a
     * usage of its own. Held keys send only the first down and the up; iOS repeats a held
     * key itself.
     */
    private static int keyboardUsage(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z)
            return 0x04 + (keyCode - KeyEvent.KEYCODE_A);
        if (keyCode >= KeyEvent.KEYCODE_1 && keyCode <= KeyEvent.KEYCODE_9)
            return 0x1E + (keyCode - KeyEvent.KEYCODE_1);
        if (keyCode == KeyEvent.KEYCODE_0) return 0x27;
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12)
            return 0x3A + (keyCode - KeyEvent.KEYCODE_F1);
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_1 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9)
            return 0x59 + (keyCode - KeyEvent.KEYCODE_NUMPAD_1);
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER: return 0x28;
            case KeyEvent.KEYCODE_ESCAPE: return 0x29;
            case KeyEvent.KEYCODE_DEL: return 0x2A;
            case KeyEvent.KEYCODE_TAB: return 0x2B;
            case KeyEvent.KEYCODE_SPACE: return 0x2C;
            case KeyEvent.KEYCODE_MINUS: return 0x2D;
            case KeyEvent.KEYCODE_EQUALS: return 0x2E;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 0x2F;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 0x30;
            case KeyEvent.KEYCODE_BACKSLASH: return 0x31;
            case KeyEvent.KEYCODE_SEMICOLON: return 0x33;
            case KeyEvent.KEYCODE_APOSTROPHE: return 0x34;
            case KeyEvent.KEYCODE_GRAVE: return 0x35;
            case KeyEvent.KEYCODE_COMMA: return 0x36;
            case KeyEvent.KEYCODE_PERIOD: return 0x37;
            case KeyEvent.KEYCODE_SLASH: return 0x38;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 0x39;
            case KeyEvent.KEYCODE_SYSRQ: return 0x46;
            case KeyEvent.KEYCODE_SCROLL_LOCK: return 0x47;
            case KeyEvent.KEYCODE_BREAK: return 0x48;
            case KeyEvent.KEYCODE_INSERT: return 0x49;
            case KeyEvent.KEYCODE_MOVE_HOME: return 0x4A;
            case KeyEvent.KEYCODE_PAGE_UP: return 0x4B;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0x4C;
            case KeyEvent.KEYCODE_MOVE_END: return 0x4D;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 0x4E;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x4F;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x50;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x51;
            case KeyEvent.KEYCODE_DPAD_UP: return 0x52;
            case KeyEvent.KEYCODE_NUM_LOCK: return 0x53;
            case KeyEvent.KEYCODE_NUMPAD_0: return 0x62;
            case KeyEvent.KEYCODE_NUMPAD_DOT: return 0x63;
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE: return 0x54;
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY: return 0x55;
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: return 0x56;
            case KeyEvent.KEYCODE_NUMPAD_ADD: return 0x57;
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0x58;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return 0xE1;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 0xE5;
            case KeyEvent.KEYCODE_CTRL_LEFT: return 0xE0;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 0xE4;
            case KeyEvent.KEYCODE_ALT_LEFT: return 0xE2;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 0xE6;
            case KeyEvent.KEYCODE_META_LEFT: return 0xE3;
            case KeyEvent.KEYCODE_META_RIGHT: return 0xE7;
            default: return 0;
        }
    }

    /** Draws into the display cutout so the iOS status bar renders edge-to-edge. */
    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    /** Sticky immersive fullscreen: edge swipes reveal transient bars instead of exiting immediately. */
    private void applyImmersiveMode() {
        if (isFinishing()) return;
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        applyImmersiveMode();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 2 && started && mic == null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            mic = new AudioRecordLink();
            mic.start();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            if (homeReady != null) homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        app.getString(R.string.status_failed_detail));
            else if (first)
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
        }, "boot").start();
        link.start();
        sound = new AudioLink();
        sound.start();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            mic = new AudioRecordLink();
            mic.start();
        }
        try { camera = new CameraLink(this); }
        catch (java.io.IOException e) { android.util.Log.w("iRunCamera", "Cannot serve camera", e); }
        volume = new VolumeLink(new java.io.File(getFilesDir(), "volume.sock").getPath(), this::onGuestVolume);
        volume.start();
        audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
        volumeHandler.postDelayed(volumePoll, 1000);
    }

    private final android.os.Handler volumeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The phone's own volume, to iOS: only a change, and not while iOS's is landing. */
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
            boolean landing = android.os.SystemClock.uptimeMillis() - guestAt < 1500;
            if (!landing && (sentVolume < 0 || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000);
        }
    };

    /** An output came or went: its step can be Android's own, so iOS's is applied again. */
    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { applyGuestVolume(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { applyGuestVolume(); }
    };

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && camera != null)
            camera.permissionResult(results.length != 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    /**
     * iOS's volume: the phone's media volume follows it, so the sound heard is the volume the
     * iOS HUD shows (the keys are iOS's, and its HUD is the one that appears).
     */
    private void onGuestVolume(float v) {
        guestVolume = v;
        guestAt = android.os.SystemClock.uptimeMillis();
        sentVolume = v;  // what the phone has now came from iOS
        applyGuestVolume();
    }

    /** iOS's volume on the media stream; applied again as the output changes (a route, a
     *  device of its own volume), which Android does without telling this app. */
    private void applyGuestVolume() {
        float v = guestVolume;
        if (v < 0) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != step)
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0);
    }

    @Override
    protected void onStop() {
        started = false;
        if (mic != null) {
            mic.stop();
            mic = null;
        }
        if (camera != null) { camera.close(); camera = null; }
        volumeHandler.removeCallbacks(volumePoll);
        audio.unregisterAudioDeviceCallback(deviceCallback);
        if (volume != null) volume.stop();
        sound.stop();
        link.stop();
        if (homeReady != null) homeReady.stop();
        link = new PanelLink(panel);
        panel.setLink(link);
        super.onStop();
    }
}
