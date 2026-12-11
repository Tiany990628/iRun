// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The phone's front: the panel showing what iOS presents, as large as this screen takes it
 * (the whole screen where the two have the same shape). Touches go to the digitizer; one
 * beside the panel, where the shapes differ, enters it at its edge, and a finger coming in
 * over the rim of this screen is at the panel's edge (how iOS tells edge swipes such as
 * the one that goes Home). If iOS turns the panel off, a touch is the side button.
 *
 * While iOS is not there the panel shows the boot picture instead. It starts when iOS
 * has been missing for a moment (so not when the app comes back to a running system), fades
 * in and holds still, and stays until iOS's Home Screen is up, so iOS's own boot screen (the
 * Apple logo) never shows; then the panel fades in over it. A touch then cuts it short.
 *
 * When the Home Screen is up: iOS says it has finished starting (onReady), and the Apple logo
 * still stands, still, for a second or so. Then iOS takes it away, moving: the frames that
 * come after the word are that, and when they stop (or after a while, if the Home Screen
 * keeps moving) the Home Screen is there.
 */
final class PanelView extends SurfaceView implements SurfaceHolder.Callback, PanelLink.Listener {
    /** The panel's shape until the first frame says otherwise (iPhone14,7). */
    private volatile int requestedHz;
    private final float defaultAspect;
    /**
     * A watch: its panel is small, as a watch's is, with round corners, in a case (WatchCase).
     * It is drawn a whole number of times its own pixels, the most that leaves WATCH_FILL of
     * this screen's width to it (the case and the crown take the rest): twice on a phone, so
     * every watch is about as large as the largest is in the hand, and sharp.
     */
    private final boolean watch;
    private static final float WATCH_FILL = 0.70f;
    static final float WATCH_CORNER = 0.2f;
    private volatile float pixelScale;  // this screen's pixels for one of the panel's
    private Runnable onLayout;
    private final android.graphics.Path outline = new android.graphics.Path();  // guarded by lock
    private static final int MAX_FINGERS = 5;
    /** How near the top or bottom edge, in mm of this screen's glass, a finger comes down to be taken for one coming in over it. */
    private static final float RIM_MM = 5f;
    /** Android caps system back-gesture exclusion to 200 dp vertically per edge. */
    private static final float GESTURE_EXCLUSION_HEIGHT_DP = 200f;
    private static final float GESTURE_EXCLUSION_WIDTH_DP = 48f;
    private static final long SPLASH_AFTER_MS = 300, SPLASH_FADE_MS = 500;
    /** How wide the icon is, of the panel. */
    private static final float SPLASH_WIDTH = 0.22f;
    /**
     * iPhone14,7: the status bar is 44 pt of its 844 pt height, and the home-indicator
     * zone — where a swipe up goes Home — is the bottom 34 pt. Those are the strips this
     * view keeps for iOS: a swipe starting in one reaches the panel as a touch, instead
     * of Android's Home gesture or its notification shade. The strips run the full width
     * of this view and out to its edges, because a finger starts at the rim of the glass
     * (and a touch beside the panel still enters it at its edge), while the letterbox
     * beside the panel is only a few pixels.
     *
     * The strips are as tall as the system honors: 200 dp (the limit Android puts on the
     * vertical extent of exclusions; it does not apply while the navigation bar is
     * stickily hidden, which is this window's state, but 200 dp is already far more than
     * any home-gesture start point, and staying at the cap keeps the rects valid even if
     * the sticky state ever lapses). A swipe up can start well above the 34 pt indicator,
     * and the 34 pt strip let such a start through to Android, which showed its bars.
     * The strips also cover the panel's own status-bar and home zones where those reach
     * past 200 dp (a panel letterboxed far from an edge).
     *
     * The strips stop the Home exit, not the bars appearing: a bottom-edge swipe still
     * asks the system for its bars transiently (the home gesture cannot be opted out
     * of), so MainActivity hides the bars again the moment they show. The way out of
     * iOS to Android is the back key.
     */
    private static final float STATUS_BAR_FRACTION = 44f / 844f;
    private static final float HOME_INDICATOR_FRACTION = 34f / 844f;
    /** The tallest an exclusion strip may be, in dp: the system's vertical cap. */
    private static final int GESTURE_STRIP_DP = 200;
    /** How long iOS may take to say it is ready, once there (the first boot of a Data volume takes minutes). */
    private static final long READY_AT_LATEST_MS = 120_000;
    /** A watch's system has nothing of ours in it to say so: it is taken to be up this long after it is there. */
    private static final long WATCH_READY_MS = 45_000;
    private final long readyAtLatest;
    /**
     * After iOS's word: frames that stop for QUIET_MS have taken the Apple logo away; ones that
     * keep coming have after MOVING_MS; with none at all it is gone NO_FRAMES_MS after the word.
     */
    private static final long QUIET_MS = 300, MOVING_MS = 1500, NO_FRAMES_MS = 3000;

    private final Object lock = new Object();
    private Bitmap frame;              // guarded by lock
    private boolean surfaceReady;      // guarded by lock
    private volatile boolean panelOn = true;
    private boolean connected;
    private boolean ready;             // guarded by lock; iOS said its Home Screen is up
    private long connectedAt;          // guarded by lock
    // Guarded by lock: the frames after iOS's word, how many there were then, how many were last
    // seen and when, and when the first after it came (0: none yet).
    private long readyAt, framesAtReady, framesSeen, lastFrameAt, firstFrameAt;
    private long linkFrames;           // guarded by lock: the ones the link brought
    private final RectF screen = new RectF();
    private java.util.List<Rect> lastExclusionRects;  // main thread: the rects last sent, to skip repeats
    private final AtomicBoolean exclusionRefreshQueued = new AtomicBoolean();
    private final Runnable exclusionRefresh = () -> {
        exclusionRefreshQueued.set(false);
        updateGestureExclusion();
    };
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] pointerOfFinger = new int[MAX_FINGERS];
    private boolean waking;            // main thread: the touch under way is the side button
    private volatile String status = "", statusDetail = "";  // none for an ordinary boot
    private PanelLink link;

    private final BootAnimation animation;
    private long downSince = SystemClock.uptimeMillis();  // guarded by lock; when iOS was last seen missing
    private long splashStart;          // guarded by lock; when the boot picture began, 0 while it is not shown
    private long splashFade;           // guarded by lock; when it began to fade into the picture, or 0
    private boolean ticking;           // main thread: a frame callback is pending
    private final Choreographer.FrameCallback tick = nanos -> {
        ticking = false;
        draw();
        keepMoving();
    };

    PanelView(Context context) {
        super(context);
        animation = new BootAnimation(android.graphics.BitmapFactory.decodeResource(
                getResources(), R.drawable.irun_boot));
        Device device = Device.current(context);
        defaultAspect = device.aspect;
        watch = device == Device.WATCH;
        readyAtLatest = watch ? WATCH_READY_MS : READY_AT_LATEST_MS;
        getHolder().addCallback(this);
        textPaint.setColor(Color.LTGRAY);
        textPaint.setTextAlign(Paint.Align.CENTER);
        java.util.Arrays.fill(pointerOfFinger, -1);
    }

    /** What the screen says while there is no picture. */
    void setStatus(String line, String detail) {
        status = line;
        statusDetail = detail;
        draw();
    }

    void setLink(PanelLink link) {
        synchronized (lock) { this.link = link; }
        onConnection(link, false);
    }

    // ---- drawing ----

    /** Refreshes gesture exclusion on the main thread whenever guest visibility changes. */
    private void refreshGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateGestureExclusion();
        } else if (exclusionRefreshQueued.compareAndSet(false, true)) {
            post(exclusionRefresh);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        synchronized (lock) {
            surfaceReady = true;
            downSince = SystemClock.uptimeMillis();  // nobody saw how long it has been down
        }
        DisplayLink.surface(this, holder.getSurface());
        placeLayer();
        if (requestedHz > 0) DisplayLink.frameRate(this, requestedHz);
        draw();
        keepMoving();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        layoutScreen(width, height);
        draw();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        DisplayLink.surface(this, null);
        synchronized (lock) {
            surfaceReady = false;
        }
    }

    /** The panel's rectangle: as large as fits, in the middle. */
    private void layoutScreen(int width, int height) {
        float aspect = defaultAspect;
        synchronized (lock) {
            if (frame != null) aspect = (float) frame.getWidth() / frame.getHeight();
        }
        float w = Math.min(width, height * aspect), h;
        int panelWidth;
        synchronized (lock) {
            panelWidth = frame != null ? frame.getWidth() : 0;
        }
        if (watch) {
            w *= WATCH_FILL;
            if (panelWidth == 0) panelWidth = Device.WATCH.panelWidth;
            // Whole pixels where there is room for two or more of them; a small window takes what fits.
            if (w >= 2 * panelWidth) w = (float) Math.floor(w / panelWidth) * panelWidth;
        }
        h = w / aspect;
        pixelScale = panelWidth > 0 ? w / panelWidth : 0;
        float left = (width - w) / 2, top = (height - h) / 2;
        synchronized (lock) {
            screen.set(left, top, left + w, top + h);
            outline.rewind();
            if (watch) outline.addRoundRect(screen, w * WATCH_CORNER, w * WATCH_CORNER, android.graphics.Path.Direction.CW);
        }
        placeLayer();
        updateGestureExclusion();
        Runnable told = onLayout;
        if (told != null) post(told);
    }

    /** The panel's rectangle in this view, and how many of this screen's pixels one of its own is. */
    void screen(RectF out) {
        synchronized (lock) { out.set(screen); }
    }

    float pixelScale() {
        return pixelScale;
    }

    /** Told (on the main thread) when the panel's rectangle changes. */
    void onLayout(Runnable r) {
        onLayout = r;
    }

    /**
     * The strips at the rim that are iOS's, not Android's: a swipe starting in one is
     * delivered to this view as a touch (and so to iOS), instead of Android taking it as
     * its Home gesture or its notification shade. Set again whenever the panel moves,
     * because the rects are in this view's coordinates. No-op before Android 10, which
     * has no exclusion rects. Runs on the main thread: layoutScreen can run on the
     * link's reader thread (onFrame).
     *
     * The top and bottom strips are always iOS's (they stop the Home exit and the shade
     * at every moment). The left and right edges join them only while iOS is showing:
     * the middle 200 dp of each side (Android's per-edge cap), 48 dp wide, so a swipe
     * from either side reaches iOS as a touch instead of Android's Back gesture — and
     * while iOS is unavailable (boot, sleep, disconnect) the sides stay Android's, so
     * Back still exits the task then. The rects are sent only when they change: this
     * runs on every draw (guest visibility can change without a layout), and the system
     * call is skipped when the list is the one already sent.
     */
    private void updateGestureExclusion() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            post(this::updateGestureExclusion);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float density = getResources().getDisplayMetrics().density;
        int cap = Math.round(GESTURE_STRIP_DP * density);
        float statusBottom = 0, homeTop = h;  // the panel's own zones, once it has a size
        synchronized (lock) {
            if (screen.width() > 0 && screen.height() > 0) {
                statusBottom = screen.top + STATUS_BAR_FRACTION * screen.height();
                homeTop = screen.bottom - HOME_INDICATOR_FRACTION * screen.height();
            }
        }
        int topStrip = Math.min(h, Math.max(cap, Math.round(statusBottom)));
        int bottomStrip = Math.max(0, Math.min(h - cap, Math.round(homeTop)));
        if (bottomStrip < topStrip) {  // a short view: the strips meet halfway, never cross
            topStrip = bottomStrip = h / 2;
        }
        java.util.List<Rect> rects = new java.util.ArrayList<>(4);
        rects.add(new Rect(0, 0, w, topStrip));
        rects.add(new Rect(0, bottomStrip, w, h));
        if (showsIos()) {
            int exclW = Math.min(w / 2, (int) Math.ceil(GESTURE_EXCLUSION_WIDTH_DP * density));
            int exclH = Math.min(h, (int) (GESTURE_EXCLUSION_HEIGHT_DP * density));
            if (exclW > 0 && exclH > 0) {
                int exclTop = (h - exclH) / 2;
                rects.add(new Rect(0, exclTop, exclW, exclTop + exclH));
                rects.add(new Rect(w - exclW, exclTop, w, exclTop + exclH));
            }
        }
        if (rects.equals(lastExclusionRects)) return;
        lastExclusionRects = rects;
        setSystemGestureExclusionRects(rects);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        updateGestureExclusion();
    }

    /** Where the GPU's own pictures go, when the host sends those (DisplayLink), and how much they show. */
    private void placeLayer() {
        int l, t, w, h;
        float alpha;
        synchronized (lock) {
            l = Math.round(screen.left);
            t = Math.round(screen.top);
            w = Math.round(screen.width());
            h = Math.round(screen.height());
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        DisplayLink.panel(this, l, t, w, h, panelOn);
    }

    private void draw() {
        float alpha;
        synchronized (lock) {
            if (!surfaceReady) return;
            Canvas c = getHolder().lockHardwareCanvas();
            if (c == null) return;
            try {
                c.drawColor(Color.BLACK);
                c.save();
                if (watch) c.clipPath(outline); else c.clipRect(screen);
                long now = SystemClock.uptimeMillis();
                float shown = iosShown(now);
                // The frames the link brings are under the animation, which fades off them; the
                // GPU's layer is over it and fades in instead (placeLayer), the animation whole under it.
                if (frame != null && panelOn && shown > 0) c.drawBitmap(frame, null, screen, bitmapPaint);
                if (splashStart != 0) drawSplash(c, splashTime(now), frame != null ? 1 - shown : 1);
                c.restore();
            } finally {
                getHolder().unlockCanvasAndPost(c);
            }
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        refreshGestureExclusion();
    }

    /** Keeps the picture moving while the boot picture fades in or fades, or may soon start. */
    private void keepMoving() {
        boolean moving;
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean up = up(now);
            moving = surfaceReady && (splashStart == 0 ? !up
                    : splashFade != 0 || up || now - splashStart < (long) (BootAnimation.INTRO * 1000));
        }
        if (moving && !ticking) {
            ticking = true;
            Choreographer.getInstance().postFrameCallback(tick);
        }
    }

    /** How far into its fade the boot picture is at `now`, in seconds: it holds still at the end. Holds lock. */
    private float splashTime(long now) {
        return Math.min(BootAnimation.INTRO, (now - splashStart) / 1000f);
    }

    /**
     * How much of iOS shows at `now`, from 0 (the animation alone) to 1 (iOS alone), and
     * the animation's state moved on to then. Holds lock.
     */
    private float iosShown(long now) {
        if (!up(now)) {
            splashFade = 0;
            if (splashStart == 0 && now - downSince >= SPLASH_AFTER_MS) splashStart = now;
        } else if (splashStart != 0) {
            if (splashFade == 0 && homeShown(now) && now - splashStart >= (long) (BootAnimation.INTRO * 1000))
                splashFade = now;
            if (splashFade != 0 && now - splashFade >= SPLASH_FADE_MS) splashStart = splashFade = 0;
        }
        return shown(now);
    }

    /** The Apple logo is gone from iOS's screen, the Home Screen there (class comment). Holds lock. */
    private boolean homeShown(long now) {
        if (!ready) return true;  // up without a word (READY_AT_LATEST_MS): no telling
        long frames = DisplayLink.frames() + linkFrames;
        if (frames != framesSeen) {
            framesSeen = frames;
            lastFrameAt = now;
            if (firstFrameAt == 0 && frames != framesAtReady) firstFrameAt = now;
        }
        if (firstFrameAt == 0) return now - readyAt >= NO_FRAMES_MS;
        return now - lastFrameAt >= QUIET_MS || now - firstFrameAt >= MOVING_MS;
    }

    /** iOS is there with its Home Screen (or should be by now). Holds lock. */
    private boolean up(long now) {
        return connected && (ready || now - connectedAt >= readyAtLatest);
    }

    /** iosShown without moving anything on. Holds lock. */
    private float shown(long now) {
        if (splashStart == 0) return up(now) ? 1 : 0;  // not yet started: black
        return splashFade == 0 ? 0 : Math.min(1, (float) (now - splashFade) / SPLASH_FADE_MS);
    }

    /** The boot picture `t` seconds in, over the panel; under it, once it has faded in, the status. */
    private void drawSplash(Canvas c, float t, float opacity) {
        int saved = opacity < 1 ? c.saveLayerAlpha(screen, (int) (255 * opacity)) : c.save();
        c.drawColor(Color.BLACK);
        float unit = screen.width() * SPLASH_WIDTH / BootAnimation.WIDTH;
        float cy = screen.centerY() - (BootAnimation.TOP + BootAnimation.BOTTOM) / 2 * unit;
        animation.draw(c, screen.centerX(), cy, unit, t);
        float told = Math.max(0, Math.min(1, (t - BootAnimation.INTRO + 0.6f) / 0.6f));
        if (told > 0) {
            float y = cy + BootAnimation.BOTTOM * unit + screen.width() * 0.14f;
            textPaint.setAlpha((int) (200 * told));
            textPaint.setTextSize(screen.width() * 0.045f);
            c.drawText(status, screen.centerX(), y, textPaint);
            textPaint.setTextSize(screen.width() * 0.03f);
            c.drawText(statusDetail, screen.centerX(), y + screen.width() * 0.07f, textPaint);
        }
        c.restoreToCount(saved);
    }

    // ---- the link (its reader thread) ----

    @Override
    public void onFrame(int width, int height, ByteBuffer pixels) {
        boolean resized = false;
        synchronized (lock) {
            if (frame == null || frame.getWidth() != width || frame.getHeight() != height) {
                frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                resized = true;
            }
            frame.copyPixelsFromBuffer(pixels);
            ++linkFrames;
        }
        if (resized) layoutScreen(getWidth(), getHeight());
        draw();
    }

    @Override
    public void onPower(boolean on) {
        panelOn = on;
        placeLayer();
        draw();
        refreshGestureExclusion();
    }

    /**
     * iOS draws `hz` times a second at most: this window asks for the mode of the screen that
     * refreshes so (the slowest that is fast enough, of those as large as the one it is in),
     * and the layer of the GPU's pictures for that rate. What the system gives is its to say.
     */
    @Override
    public void onRefreshRate(int hz) {
        requestedHz = hz;
        DisplayLink.frameRate(this, hz);
        post(() -> {
            Display display = getDisplay();
            if (display == null || !(getContext() instanceof Activity)) return;
            Display.Mode now = display.getMode(), best = null;
            for (Display.Mode m : display.getSupportedModes()) {
                if (m.getPhysicalWidth() != now.getPhysicalWidth() || m.getPhysicalHeight() != now.getPhysicalHeight())
                    continue;
                boolean enough = m.getRefreshRate() > hz - 1, bestEnough = best != null && best.getRefreshRate() > hz - 1;
                if (best == null || (enough && !bestEnough)
                        || (enough == bestEnough && (enough ? m.getRefreshRate() < best.getRefreshRate()
                                                            : m.getRefreshRate() > best.getRefreshRate())))
                    best = m;
            }
            if (best == null) return;
            Window window = ((Activity) getContext()).getWindow();
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs.preferredDisplayModeId == best.getModeId()) return;
            attrs.preferredDisplayModeId = best.getModeId();
            window.setAttributes(attrs);
        });
    }

    @Override
    public void onConnection(PanelLink source, boolean isConnected) {
        synchronized (lock) {
            if (link != source) return;
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            connected = isConnected;
            connectedAt = now;
            if (wasUp) downSince = now;
        }
        if (isConnected) postDelayed(() -> { draw(); keepMoving(); }, readyAtLatest);
        if (!isConnected) java.util.Arrays.fill(pointerOfFinger, -1);
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    /** Whether iOS's Home Screen is up, its boot screen gone (HomeReady). Any thread. */
    void onReady(boolean isReady) {
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            if (isReady && !ready) {
                readyAt = now;
                framesAtReady = framesSeen = DisplayLink.frames() + linkFrames;
                firstFrameAt = 0;
            }
            ready = isReady;
            if (wasUp && !up(now)) downSince = now;
        }
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    // ---- touches ----

    private int fingerOf(int pointerId, boolean assign) {
        for (int f = 0; f < MAX_FINGERS; ++f)
            if (pointerOfFinger[f] == pointerId) return f;
        if (assign)
            for (int f = 0; f < MAX_FINGERS; ++f)
                if (pointerOfFinger[f] < 0) {
                    pointerOfFinger[f] = pointerId;
                    return f;
                }
        return -1;
    }

    /** When a touch sample was taken, on the monotonic clock: what iOS takes a finger's speed from. */
    private static long timeOf(MotionEvent e) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getEventTimeNanos() : e.getEventTime() * 1000000L;
    }

    private static long timeOf(MotionEvent e, int h) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getHistoricalEventTimeNanos(h) : e.getHistoricalEventTime(h) * 1000000L;
    }

    /**
     * Of a finger's first sample: the top or bottom edge where it came down this close to it.
     * iOS goes Home, opens Control Center and so on only for a finger that comes in over the
     * edge, as an iPhone's glass reports one: at its rim (ikernel takes 2 mm of the panel for
     * that). Android's screens report a finger's first contact further in: an S25 Ultra 50 to
     * 65 px of 3120 above the bottom, 3 mm, and iOS took the swipe Home that began there for
     * one on the content. How far in depends on the glass, not on iOS's panel, so the band is
     * in mm of this screen. 5 mm of it are within the safe areas iOS keeps clear of controls
     * (the Home indicator's, the status bar's) on any phone's screen.
     */
    private float atRim(float py) {
        android.util.DisplayMetrics m = getResources().getDisplayMetrics();
        float dpi = m.ydpi >= 100 && m.ydpi <= 1000 ? m.ydpi : m.densityDpi;  // some report no ydpi
        float band = RIM_MM / 25.4f * dpi;
        synchronized (lock) {
            if (py >= screen.bottom - band) return screen.bottom;
            if (py <= screen.top + band) return screen.top;
            return py;
        }
    }

    private void send(long nanos, int finger, int phase, float px, float py) {
        float x, y;
        synchronized (lock) {
            x = (px - screen.left) / screen.width();
            y = (py - screen.top) / screen.height();
        }
        link.touch(nanos, finger, phase, Math.max(0f, Math.min(1f, x)), Math.max(0f, Math.min(1f, y)));
    }

    // ---- Android's back ----
    //
    // iOS has no back key: its back is the swipe in from the left edge (a navigation stack
    // pops, Safari goes back a page). Android's back gesture from the left edge becomes that
    // swipe as it happens (MainActivity passes on the system's progress), so the page follows
    // the finger. A back with no gesture to follow (the button) does nothing.

    /** A finger slot held by the back swipe, not by a pointer. */
    private static final int SYNTHETIC = -2;
    /** Where a committed back's finger leaves the glass, at least: past iOS's halfway. */
    private static final float BACK_COMMIT_X = 0.6f;
    private static final int BACK_END_STEPS = 4;
    private static final long BACK_END_STEP_MS = 12;
    private int backFinger = -1;       // main thread: the slot of the swipe under way
    private boolean backEnding;        // main thread: it is moving to its end
    private float backX, backY;        // where it is on the panel, 0..1

    /**
     * A back gesture begins from the left edge, the finger at (touchX, touchY)
     * on this view. False if there is no iOS on the panel to take it.
     */
    boolean backStart(float touchX, float touchY) {
        if (!showsIos()) return false;
        if (backFinger >= 0) return true;  // the last one is still ending
        int f = fingerOf(SYNTHETIC, true);
        if (f < 0) return true;  // every finger down
        backFinger = f;
        backEnding = false;
        backX = 0f;
        backY = panelY(touchY);
        link.touch(0, f, PanelLink.DOWN, 0f, backY);  // at the rim: iOS sees a finger come in over the edge
        backMove(touchX, touchY);
        return true;
    }

    /** The finger moved: as far from the panel's left edge as it is from the edge it came in at. */
    void backMove(float touchX, float touchY) {
        if (!backHeld() || backEnding) return;
        float x;
        synchronized (lock) {
            x = (touchX - screen.left) / screen.width();
        }
        backX = Math.max(0f, Math.min(1f, x));
        backY = panelY(touchY);
        link.touch(0, backFinger, PanelLink.MOVE, backX, backY);
    }

    /**
     * The gesture ends: committed, the finger flicks on past halfway (whatever Android
     * decided, iOS decides again from where the finger leaves and how fast); cancelled, it
     * goes back to the edge, and the page with it.
     */
    void backEnd(boolean commit) {
        if (!backHeld() || backEnding) return;
        backEnding = true;
        final int f = backFinger;
        final float from = backX, to = commit ? Math.max(backX, BACK_COMMIT_X) : 0f;
        for (int s = 1; s <= BACK_END_STEPS; ++s) {
            final int step = s;
            postDelayed(() -> {
                if (backFinger != f || !backHeld()) return;
                backX = from + (to - from) * step / BACK_END_STEPS;
                link.touch(0, f, PanelLink.MOVE, backX, backY);
                if (step == BACK_END_STEPS) {
                    link.touch(0, f, PanelLink.UP, backX, backY);
                    pointerOfFinger[f] = -1;
                    backFinger = -1;
                }
            }, s * BACK_END_STEP_MS);
        }
    }

    /** iOS is on the panel, to take a back gesture. */
    boolean showsIos() {
        if (link == null || !panelOn || waking) return false;
        synchronized (lock) {
            return connected && splashStart == 0;
        }
    }

    /** The back swipe holds its slot still (a lost link frees every slot). */
    private boolean backHeld() {
        if (backFinger >= 0 && pointerOfFinger[backFinger] != SYNTHETIC) backFinger = -1;
        return backFinger >= 0;
    }

    private float panelY(float py) {
        synchronized (lock) {
            return Math.max(0f, Math.min(1f, (py - screen.top) / screen.height()));
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (link == null) return false;
        int action = e.getActionMasked();
        synchronized (lock) {
            if (splashStart != 0) {  // the boot picture covers the panel: iOS gets no touch it cannot show
                if (up(SystemClock.uptimeMillis()) && splashFade == 0 && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis();  // iOS is up: one cuts it short
                    post(this::keepMoving);
                }
                return true;
            }
        }
        // A dark panel (a phone left with its lock screen): the touch that finds it so is the
        // side button, held for as long as the finger is down, and iOS sees no touch of it.
        if (action == MotionEvent.ACTION_DOWN && !panelOn) {
            waking = true;
            refreshGestureExclusion();
            link.key(PanelLink.USAGE_POWER, true);
        }
        if (waking) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                waking = false;
                refreshGestureExclusion();
                link.key(PanelLink.USAGE_POWER, false);
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                int f = fingerOf(e.getPointerId(i), true);
                if (f >= 0) send(timeOf(e), f, PanelLink.DOWN, e.getX(i), atRim(e.getY(i)));
                break;
            }
            case MotionEvent.ACTION_MOVE:
                // Every sample the system batched, so fast swipes keep their shape, each with
                // its own time and in the order of those: they all arrive in one moment.
                for (int h = 0; h <= e.getHistorySize(); ++h) {
                    boolean last = h == e.getHistorySize();
                    long at = last ? timeOf(e) : timeOf(e, h);
                    for (int i = 0; i < e.getPointerCount(); ++i) {
                        int f = fingerOf(e.getPointerId(i), false);
                        if (f < 0) continue;
                        if (last) send(at, f, PanelLink.MOVE, e.getX(i), e.getY(i));
                        else send(at, f, PanelLink.MOVE, e.getHistoricalX(i, h), e.getHistoricalY(i, h));
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex();
                int f = fingerOf(e.getPointerId(i), false);
                if (f >= 0) {
                    send(timeOf(e), f, PanelLink.UP, e.getX(i), e.getY(i));
                    pointerOfFinger[f] = -1;
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < e.getPointerCount(); ++i) {
                    int f = fingerOf(e.getPointerId(i), false);
                    if (f >= 0) {
                        send(timeOf(e), f, PanelLink.CANCEL, e.getX(i), e.getY(i));
                        pointerOfFinger[f] = -1;
                    }
                }
                break;
            default:
                break;
        }
        return true;
    }
}
