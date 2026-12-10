// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * What the panel shows while iOS is not there yet, and what this project is: iRun's own
 * brand icon (the orbit), fading in and holding still on black, until iOS's Home Screen
 * is up. A touch cuts it short (PanelView).
 *
 * The picture is WIDTH wide in its own units, its middle at x = 0, y grows downwards.
 */
final class BootAnimation {
    /** Seconds after which the picture has faded in; from then on it only idles. */
    static final float INTRO = 0.8f;
    /** The picture's width and how far it reaches above and below the origin. */
    static final float WIDTH = 232, TOP = -150, BOTTOM = 74;

    private final Bitmap icon;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    BootAnimation(Bitmap icon) {
        this.icon = icon;
    }

    /** Draws the picture at `t` seconds, its origin at (cx, cy), `unit` pixels to a unit. */
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        if (icon == null) return;
        float alpha = Math.max(0, Math.min(1, t / 0.6f));  // fades in, then still
        paint.setAlpha((int) (255 * alpha));
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float half = WIDTH / 2, mid = (TOP + BOTTOM) / 2;
        c.drawBitmap(icon, null, new RectF(-half, mid - half, half, mid + half), paint);
        c.restore();
    }
}
