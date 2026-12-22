/*
 * The app logo's world as a background: its blue-teal-green sweep with two glass ribbons coming in from the corners.
 * The ribbons stand still, and drift only while a problem is being recorded: the movement means "recording".
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;

final class Waves extends Drawable {
    private static final int FRAME = 40;       // ms; slow water needs no more, and a recording measures the phone
    private final float dp, glass;
    private final int[] sweep;
    private final Paint back = new Paint(Paint.ANTI_ALIAS_FLAG), top = new Paint(Paint.ANTI_ALIAS_FLAG),
            bottom = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape = new Path(), p = new Path();
    private final Runnable next = this::invalidateSelf;
    private float low = 1f;                    // the lower ribbons are smaller in a short header, clear of its text
    private boolean moving;
    private float swell;                       // 0 still .. 1 moving, eased
    private long last;
    private double t;

    Waves(Context c) {
        dp = c.getResources().getDisplayMetrics().density;
        sweep = new int[] {c.getColor(R.color.hero_1), c.getColor(R.color.hero_2), c.getColor(R.color.hero_3)};
        glass = c.getResources().getBoolean(R.bool.day) ? 1f : 0.62f;
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(dp);
        edge.setColor(white(0.42f));
    }

    private int white(float a) { return Math.round(255 * a * glass) << 24 | 0xFFFFFF; }

    void setMoving(boolean m) {
        m = m && ValueAnimator.areAnimatorsEnabled();
        if (m == moving) return;
        moving = m;
        last = SystemClock.uptimeMillis();
        invalidateSelf();
    }

    @Override protected void onBoundsChange(Rect b) {
        float w = b.width(), h = b.height(), r = 32 * dp;
        back.setShader(new LinearGradient(0, 0, w, h, sweep, new float[] {0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
        top.setShader(new LinearGradient(w - 184 * dp, 176 * dp, w, 0, white(0.03f), white(0.34f), Shader.TileMode.CLAMP));
        low = h < 230 * dp ? 0.55f : 1f;
        bottom.setShader(new LinearGradient(152 * low * dp, h - 104 * low * dp, 0, h, white(0.03f), white(0.30f), Shader.TileMode.CLAMP));
        shape.reset();
        shape.addRoundRect(0, 0, w, h, new float[] {0, 0, 0, 0, r, r, r, r}, Path.Direction.CW);
    }

    @Override public void draw(Canvas c) {
        if (moving || swell > 0) {
            long now = SystemClock.uptimeMillis();
            float d = Math.min(100, now - last) / 1000f;
            last = now;
            t += d;
            swell = Math.max(0f, Math.min(1f, swell + (moving ? d : -d) / 1.2f));
            if (moving || swell > 0) scheduleSelf(next, now + FRAME);
        }
        float w = getBounds().width(), h = getBounds().height();
        c.save();
        c.clipPath(shape);
        c.drawPaint(back);
        float a = 9 * swell;
        ribbon(c, top, w, 0, -1, 1, a, 0.0, TOP_OUTER);
        ribbon(c, top, w, 0, -1, 1, a, 1.3, TOP_INNER);
        ribbon(c, bottom, 0, h, low, -low, a, 2.1, BOTTOM_OUTER);
        ribbon(c, bottom, 0, h, low, -low, a, 3.4, BOTTOM_INNER);
        c.restore();
    }

    // two cubic curves each, in dp from the corner (x from the side edge, y from the top or bottom edge):
    // start, handle, handle, middle, handle, handle, end
    private static final float[] TOP_OUTER = {184, -4, 180, 66, 124, 52, 92, 84, 60, 116, 60, 168, -4, 174};
    private static final float[] TOP_INNER = {110, -4, 114, 44, 68, 50, 54, 88, 42, 122, 24, 128, -4, 126};
    private static final float[] BOTTOM_OUTER = {-4, 104, 56, 104, 52, 48, 96, 32, 132, 19, 150, 14, 152, -4};
    private static final float[] BOTTOM_INNER = {-4, 60, 38, 60, 44, 24, 72, 16, 90, 10, 96, 4, 96, -4};

    /** The middle point drifts together with its two handles, which keeps the curve smooth. */
    private void ribbon(Canvas c, Paint fill, float ox, float oy, float sx, float sy, float amp, double phase, float[] v) {
        float mx = (float) Math.sin(t * 0.9 + phase) * amp, my = (float) Math.cos(t * 0.7 + phase) * amp;
        float[] q = new float[14];
        for (int i = 0; i < 14; i += 2) {
            boolean drift = i >= 4 && i <= 8;
            q[i] = ox + sx * (v[i] + (drift ? mx : 0)) * dp;
            q[i + 1] = oy + sy * (v[i + 1] + (drift ? my : 0)) * dp;
        }
        p.reset();
        p.moveTo(q[0], q[1]);
        p.cubicTo(q[2], q[3], q[4], q[5], q[6], q[7]);
        p.cubicTo(q[8], q[9], q[10], q[11], q[12], q[13]);
        p.lineTo(ox - sx * 4 * dp, oy - sy * 4 * dp);
        p.close();
        c.drawPath(p, fill);
        c.drawPath(p, edge);
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @SuppressWarnings("deprecation") @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
