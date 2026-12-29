package ru.wmusic.watch;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Pure Android Canvas UI toolkit for W-Music v2.0 ("Radial Aura").
 * Zero external libraries, hardware-accelerated AMOLED black + subtle source aura,
 * crisp vector glyphs, ring-around-Play morphing button, crown volume arc, and curved round lists.
 */
public final class WatchUi {
    public enum Glyph {
        DOWNLOAD, WAVE, SHUFFLE, HEART, HEART_OUTLINE, STAR, PLAYLIST, FOLDER,
        WIFI, SWAP, SETTINGS, PLAY, PAUSE, PREV, NEXT, DISLIKE, TRASH, QR, EQ
    }

    // Source color themes
    public static int sourceAccent(String src) {
        if (Track.SOURCE_YTMUSIC.equals(src)) return 0xFFFF3B5C;    // YouTube Music Crimson
        if (Track.SOURCE_JELLYFIN.equals(src)) return 0xFF00C2FF;   // Jellyfin Cyan
        if (Track.SOURCE_SUBSONIC.equals(src)) return 0xFF56A8FF;   // Sapphire
        if (Track.SOURCE_SOUNDCLOUD.equals(src)) return 0xFFFF6A00; // SoundCloud Orange
        if (Track.SOURCE_LOCAL.equals(src)) return 0xFFA78BFA;      // Amethyst
        return 0xFF2EE58C;                                          // Yandex Emerald
    }

    public static int sourceAuraColor(String src) {
        if (Track.SOURCE_YTMUSIC.equals(src)) return 0x54FF3B5C;
        if (Track.SOURCE_JELLYFIN.equals(src)) return 0x5200C2FF;
        if (Track.SOURCE_SUBSONIC.equals(src)) return 0x5256A8FF;
        if (Track.SOURCE_SOUNDCLOUD.equals(src)) return 0x54FF6A00;
        if (Track.SOURCE_LOCAL.equals(src)) return 0x52A78BFA;
        return 0x4E2EE58C;
    }

    public static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static void attachSpringTap(View v) {
        v.setOnTouchListener((view, ev) -> {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(130).start();
            }
            return false;
        });
    }

    public static GradientDrawable roundBg(int fill, int strokeColor, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0 && strokeColor != 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    public static GradientDrawable gradBg(int c1, int c2, int strokeColor, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{c1, c2});
        d.setCornerRadius(radiusPx);
        if (strokePx > 0 && strokeColor != 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    // ==================== 1. AURA CONTAINER ====================

    public static final class AuraFrameLayout extends FrameLayout {
        private final Paint auraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int auraColor;
        private float centerYFrac = 0.14f;
        private int lastW = 0, lastH = 0, lastColor = 0;

        public AuraFrameLayout(Context ctx, int auraColor, float centerYFrac) {
            super(ctx);
            this.auraColor = auraColor;
            this.centerYFrac = centerYFrac;
            setBackgroundColor(0xFF000000);
            setWillNotDraw(false);
        }

        public void setAuraColor(int color) {
            if (this.auraColor != color) {
                this.auraColor = color;
                this.lastColor = 0;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (w != lastW || h != lastH || auraColor != lastColor) {
                lastW = w;
                lastH = h;
                lastColor = auraColor;
                float r = Math.max(w, h) * 0.66f;
                auraPaint.setShader(new RadialGradient(
                        w * 0.5f, h * centerYFrac, r,
                        new int[]{auraColor, (auraColor & 0x00FFFFFF) | 0x16000000, 0x00000000},
                        new float[]{0f, 0.52f, 1f},
                        Shader.TileMode.CLAMP));
            }
            canvas.drawRect(0, 0, w, h, auraPaint);
        }
    }

    // ==================== 2. CURVED ROUND SCROLLVIEW ====================

    public static final class CurvedScrollView extends ScrollView {
        private final Paint auraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int auraColor;
        private int lastW = 0, lastH = 0, lastColor = 0;

        public CurvedScrollView(Context ctx, int auraColor) {
            super(ctx);
            this.auraColor = auraColor;
            setBackgroundColor(0xFF000000);
            setVerticalScrollBarEnabled(false);
            setOverScrollMode(OVER_SCROLL_NEVER);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w > 0 && h > 0) {
                if (w != lastW || h != lastH || auraColor != lastColor) {
                    lastW = w;
                    lastH = h;
                    lastColor = auraColor;
                    auraPaint.setShader(new RadialGradient(
                            w * 0.5f, h * 0.04f, Math.max(w, h) * 0.58f,
                            new int[]{auraColor, 0x00000000},
                            null, Shader.TileMode.CLAMP));
                }
                int sy = getScrollY();
                canvas.save();
                canvas.translate(0, sy);
                canvas.drawRect(0, 0, w, h, auraPaint);
                canvas.restore();
            }
            super.onDraw(canvas);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            applyCurvedScale();
        }

        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            applyCurvedScale();
        }

        public void applyCurvedScale() {
            if (getChildCount() == 0) return;
            View child = getChildAt(0);
            if (!(child instanceof ViewGroup)) return;
            ViewGroup vg = (ViewGroup) child;
            int vh = getHeight();
            if (vh <= 0) return;
            float half = vh * 0.5f;
            int sy = getScrollY();
            for (int i = 0; i < vg.getChildCount(); i++) {
                View item = vg.getChildAt(i);
                if (item.getVisibility() != VISIBLE) continue;
                float cy = (item.getTop() + item.getBottom()) * 0.5f - sy;
                float norm = Math.min(1.0f, Math.abs(cy - half) / half);
                float edge = Math.max(0f, (norm - 0.52f) / 0.48f);
                float scale = 1.0f - 0.13f * edge * edge;
                float alpha = 1.0f - 0.34f * edge * edge;
                item.setScaleX(scale);
                item.setScaleY(0.92f + 0.08f * scale);
                item.setAlpha(alpha);
            }
        }
    }

    // ==================== 3. RING PLAY BUTTON (A+C SIGNATURE) ====================

    public static final class RingPlayButton extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint btnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF ringRect = new RectF();
        private final RectF btnRect = new RectF();
        private final Path playPath = new Path();
        private float progress = 0f;
        private boolean playing = false;
        private int accentColor = 0xFF2EE58C;
        private int lastW = 0, lastH = 0, lastGlowColor = 0;

        public RingPlayButton(Context ctx, OnClickListener click) {
            super(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(3.6f * d);
            trackPaint.setColor(0x28FFFFFF);

            progPaint.setStyle(Paint.Style.STROKE);
            progPaint.setStrokeWidth(3.6f * d);
            progPaint.setStrokeCap(Paint.Cap.ROUND);
            progPaint.setColor(accentColor);

            btnPaint.setStyle(Paint.Style.FILL);
            btnPaint.setColor(0xFFFFFFFF);

            iconPaint.setStyle(Paint.Style.FILL);
            iconPaint.setColor(0xFF06110B);

            glowPaint.setStyle(Paint.Style.FILL);
            attachSpringTap(this);
            setOnClickListener(click);
        }

        public void setAccentColor(int color) {
            if (this.accentColor != color) {
                this.accentColor = color;
                progPaint.setColor(color);
                invalidate();
            }
        }

        public void setPlaying(boolean playing) {
            if (this.playing != playing) {
                this.playing = playing;
                invalidate();
            }
        }

        public void setProgress(float p) {
            float clamped = Math.max(0f, Math.min(1f, p));
            if (Math.abs(clamped - progress) >= 0.002f) {
                progress = clamped;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w * 0.5f, cy = h * 0.5f;
            float r = Math.min(w, h) * 0.5f;
            float ringInset = progPaint.getStrokeWidth() * 0.65f + 2f;

            // Cached ambient glow behind play button (zero per-frame allocations)
            int iw = getWidth(), ih = getHeight();
            if (iw != lastW || ih != lastH || accentColor != lastGlowColor) {
                lastW = iw;
                lastH = ih;
                lastGlowColor = accentColor;
                glowPaint.setShader(new RadialGradient(cx, cy, r,
                        (accentColor & 0x00FFFFFF) | 0x36000000, 0x00000000, Shader.TileMode.CLAMP));
            }
            c.drawCircle(cx, cy, r, glowPaint);

            // Outer progress ring around Play/Pause
            ringRect.set(cx - r + ringInset, cy - r + ringInset, cx + r - ringInset, cy + r - ringInset);
            c.drawArc(ringRect, -90f, 360f, false, trackPaint);
            if (progress > 0.002f) {
                c.drawArc(ringRect, -90f, 360f * progress, false, progPaint);
            }

            // Inner white button (M3 Expressive morph: squircle when playing, circle when paused)
            float innerR = r * 0.75f;
            btnRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR);
            float corner = playing ? (innerR * 0.72f) : innerR;
            c.drawRoundRect(btnRect, corner, corner, btnPaint);

            // Crisp Play or Pause glyph
            float s = innerR * 0.52f;
            if (playing) {
                float bw = s * 0.50f;
                float gap = s * 0.34f;
                float rr = bw * 0.35f;
                c.drawRoundRect(cx - gap - bw, cy - s * 0.88f, cx - gap, cy + s * 0.88f, rr, rr, iconPaint);
                c.drawRoundRect(cx + gap, cy - s * 0.88f, cx + gap + bw, cy + s * 0.88f, rr, rr, iconPaint);
            } else {
                playPath.reset();
                playPath.moveTo(cx - s * 0.52f, cy - s * 0.88f);
                playPath.lineTo(cx + s * 0.92f, cy);
                playPath.lineTo(cx - s * 0.52f, cy + s * 0.88f);
                playPath.close();
                c.drawPath(playPath, iconPaint);
            }
        }
    }

    // ==================== 4. CROWN VOLUME ARC OVERLAY ====================

    public static final class CrownVolumeArcView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final Handler h = new Handler(Looper.getMainLooper());
        private final Runnable hideTask = () -> animate().alpha(0f).setDuration(280).start();
        private float volumeFrac = 0.7f;

        public CrownVolumeArcView(Context ctx) {
            super(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            bgPaint.setStyle(Paint.Style.STROKE);
            bgPaint.setStrokeWidth(4.0f * d);
            bgPaint.setStrokeCap(Paint.Cap.ROUND);
            bgPaint.setColor(0x30FFFFFF);

            fgPaint.setStyle(Paint.Style.STROKE);
            fgPaint.setStrokeWidth(4.0f * d);
            fgPaint.setStrokeCap(Paint.Cap.ROUND);
            fgPaint.setColor(0xFFFFFFFF);
            setAlpha(0f);
        }

        public void showVolume(int percent, int accentColor) {
            volumeFrac = Math.max(0f, Math.min(1f, percent / 100f));
            fgPaint.setColor(accentColor != 0 ? accentColor : 0xFFFFFFFF);
            invalidate();
            h.removeCallbacks(hideTask);
            animate().cancel();
            setAlpha(1f);
            h.postDelayed(hideTask, 1700L);
        }

        public void cancelPending() {
            h.removeCallbacks(hideTask);
            animate().cancel();
        }

        @Override
        protected void onDetachedFromWindow() {
            cancelPending();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float pad = 5.5f * d;
            oval.set(pad, pad, getWidth() - pad, getHeight() - pad);
            // Right edge bezel arc: -28 deg to +28 deg (56 deg total)
            c.drawArc(oval, -28f, 56f, false, bgPaint);
            if (volumeFrac > 0.01f) {
                float sweep = 56f * volumeFrac;
                c.drawArc(oval, 28f - sweep, sweep, false, fgPaint);
            }
        }
    }

    // ==================== 5. CRISP VECTOR GLYPH VIEW ====================

    public static final class GlyphView extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private Glyph glyph;
        private int color;

        public GlyphView(Context ctx, Glyph glyph, int color) {
            super(ctx);
            this.glyph = glyph;
            this.color = color;
            float d = ctx.getResources().getDisplayMetrics().density;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.9f * d);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setColor(color);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(color);
        }

        public void setGlyph(Glyph g, int c) {
            this.glyph = g;
            this.color = c;
            stroke.setColor(c);
            fill.setColor(c);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float s = Math.min(w, h);
            float ox = (w - s) * 0.5f, oy = (h - s) * 0.5f;
            float u = s / 24f;
            c.save();
            c.translate(ox, oy);
            switch (glyph) {
                case DOWNLOAD:
                    c.drawLine(12 * u, 3.5f * u, 12 * u, 15.5f * u, stroke);
                    c.drawLine(7.5f * u, 11.5f * u, 12 * u, 16 * u, stroke);
                    c.drawLine(16.5f * u, 11.5f * u, 12 * u, 16 * u, stroke);
                    c.drawLine(4.5f * u, 19.5f * u, 19.5f * u, 19.5f * u, stroke);
                    break;
                case WIFI:
                    c.drawLine(12 * u, 16.5f * u, 12 * u, 4.5f * u, stroke);
                    c.drawLine(7.5f * u, 8.5f * u, 12 * u, 4 * u, stroke);
                    c.drawLine(16.5f * u, 8.5f * u, 12 * u, 4 * u, stroke);
                    c.drawLine(4.5f * u, 19.5f * u, 19.5f * u, 19.5f * u, stroke);
                    break;
                case WAVE:
                    path.reset();
                    path.moveTo(2.5f * u, 12 * u);
                    path.cubicTo(5.5f * u, 5 * u, 8.5f * u, 5 * u, 12 * u, 12 * u);
                    path.cubicTo(15.5f * u, 19 * u, 18.5f * u, 19 * u, 21.5f * u, 12 * u);
                    c.drawPath(path, stroke);
                    break;
                case SHUFFLE:
                    c.drawLine(4 * u, 18 * u, 19 * u, 5 * u, stroke);
                    c.drawLine(15 * u, 5 * u, 19.5f * u, 5 * u, stroke);
                    c.drawLine(19.5f * u, 5 * u, 19.5f * u, 9.5f * u, stroke);
                    c.drawLine(4 * u, 6 * u, 9 * u, 10.5f * u, stroke);
                    c.drawLine(14 * u, 14.5f * u, 19 * u, 19 * u, stroke);
                    c.drawLine(15 * u, 19 * u, 19.5f * u, 19 * u, stroke);
                    c.drawLine(19.5f * u, 14.5f * u, 19.5f * u, 19 * u, stroke);
                    break;
                case HEART:
                case HEART_OUTLINE:
                    path.reset();
                    path.moveTo(12 * u, 20 * u);
                    path.cubicTo(6 * u, 15.2f * u, 3.5f * u, 12 * u, 3.5f * u, 8.6f * u);
                    path.cubicTo(3.5f * u, 5.7f * u, 5.8f * u, 4 * u, 8.4f * u, 4 * u);
                    path.cubicTo(10.1f * u, 4 * u, 11.4f * u, 4.9f * u, 12 * u, 6.2f * u);
                    path.cubicTo(12.6f * u, 4.9f * u, 13.9f * u, 4 * u, 15.6f * u, 4 * u);
                    path.cubicTo(18.2f * u, 4 * u, 20.5f * u, 5.7f * u, 20.5f * u, 8.6f * u);
                    path.cubicTo(20.5f * u, 12 * u, 18 * u, 15.2f * u, 12 * u, 20 * u);
                    path.close();
                    c.drawPath(path, glyph == Glyph.HEART ? fill : stroke);
                    break;
                case STAR:
                    path.reset();
                    for (int i = 0; i < 10; i++) {
                        double ang = Math.toRadians(-90 + i * 36);
                        float rr = (i % 2 == 0) ? 8.8f * u : 4.1f * u;
                        float px = 12 * u + (float) (Math.cos(ang) * rr);
                        float py = 12 * u + (float) (Math.sin(ang) * rr);
                        if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
                    }
                    path.close();
                    c.drawPath(path, fill);
                    break;
                case PLAYLIST:
                    c.drawLine(4 * u, 7 * u, 16 * u, 7 * u, stroke);
                    c.drawLine(4 * u, 12 * u, 15 * u, 12 * u, stroke);
                    c.drawLine(4 * u, 17 * u, 11 * u, 17 * u, stroke);
                    c.drawCircle(17.5f * u, 16.5f * u, 2.7f * u, stroke);
                    break;
                case FOLDER:
                    path.reset();
                    path.moveTo(3.5f * u, 7.5f * u);
                    path.lineTo(9.5f * u, 7.5f * u);
                    path.lineTo(11.5f * u, 9.5f * u);
                    path.lineTo(20.5f * u, 9.5f * u);
                    path.lineTo(20.5f * u, 18.5f * u);
                    path.lineTo(3.5f * u, 18.5f * u);
                    path.close();
                    c.drawPath(path, stroke);
                    break;
                case SWAP:
                    c.drawLine(4 * u, 9 * u, 20 * u, 9 * u, stroke);
                    c.drawLine(16 * u, 5 * u, 20 * u, 9 * u, stroke);
                    c.drawLine(20 * u, 15 * u, 4 * u, 15 * u, stroke);
                    c.drawLine(8 * u, 19 * u, 4 * u, 15 * u, stroke);
                    break;
                case SETTINGS:
                    c.drawCircle(12 * u, 12 * u, 3.6f * u, stroke);
                    for (int i = 0; i < 8; i++) {
                        double a = Math.toRadians(i * 45);
                        c.drawLine(
                                12 * u + (float) Math.cos(a) * 6.5f * u,
                                12 * u + (float) Math.sin(a) * 6.5f * u,
                                12 * u + (float) Math.cos(a) * 9.2f * u,
                                12 * u + (float) Math.sin(a) * 9.2f * u, stroke);
                    }
                    break;
                case PLAY:
                    path.reset();
                    path.moveTo(7 * u, 5 * u);
                    path.lineTo(19 * u, 12 * u);
                    path.lineTo(7 * u, 19 * u);
                    path.close();
                    c.drawPath(path, fill);
                    break;
                case PAUSE:
                    c.drawRoundRect(6.5f * u, 5 * u, 10.5f * u, 19 * u, 1.4f * u, 1.4f * u, fill);
                    c.drawRoundRect(13.5f * u, 5 * u, 17.5f * u, 19 * u, 1.4f * u, 1.4f * u, fill);
                    break;
                case PREV:
                    c.drawRoundRect(4.5f * u, 5.5f * u, 7.3f * u, 18.5f * u, 1f * u, 1f * u, fill);
                    path.reset();
                    path.moveTo(19 * u, 5.8f * u);
                    path.lineTo(9.2f * u, 12 * u);
                    path.lineTo(19 * u, 18.2f * u);
                    path.close();
                    c.drawPath(path, fill);
                    break;
                case NEXT:
                    path.reset();
                    path.moveTo(5 * u, 5.8f * u);
                    path.lineTo(14.8f * u, 12 * u);
                    path.lineTo(5 * u, 18.2f * u);
                    path.close();
                    c.drawPath(path, fill);
                    c.drawRoundRect(16.7f * u, 5.5f * u, 19.5f * u, 18.5f * u, 1f * u, 1f * u, fill);
                    break;
                case DISLIKE:
                    c.drawRoundRect(16.5f * u, 5 * u, 20 * u, 13.5f * u, 1f * u, 1f * u, stroke);
                    path.reset();
                    path.moveTo(16.5f * u, 6 * u);
                    path.lineTo(8.5f * u, 6 * u);
                    path.lineTo(5 * u, 12.5f * u);
                    path.lineTo(11 * u, 12.5f * u);
                    path.lineTo(10.2f * u, 19 * u);
                    path.lineTo(13.5f * u, 17.5f * u);
                    path.lineTo(16.5f * u, 13.5f * u);
                    c.drawPath(path, stroke);
                    break;
                case TRASH:
                    c.drawLine(4.5f * u, 7 * u, 19.5f * u, 7 * u, stroke);
                    c.drawLine(9 * u, 7 * u, 9 * u, 4.5f * u, stroke);
                    c.drawLine(9 * u, 4.5f * u, 15 * u, 4.5f * u, stroke);
                    c.drawLine(15 * u, 4.5f * u, 15 * u, 7 * u, stroke);
                    c.drawLine(6.5f * u, 7 * u, 7.6f * u, 19.5f * u, stroke);
                    c.drawLine(17.5f * u, 7 * u, 16.4f * u, 19.5f * u, stroke);
                    c.drawLine(7.6f * u, 19.5f * u, 16.4f * u, 19.5f * u, stroke);
                    break;
                case QR:
                    c.drawRect(4 * u, 4 * u, 10 * u, 10 * u, stroke);
                    c.drawRect(14 * u, 4 * u, 20 * u, 10 * u, stroke);
                    c.drawRect(4 * u, 14 * u, 10 * u, 20 * u, stroke);
                    c.drawRect(14 * u, 14 * u, 17 * u, 17 * u, fill);
                    c.drawRect(17 * u, 17 * u, 20 * u, 20 * u, fill);
                    break;
                case EQ:
                    c.drawRoundRect(4 * u, 11 * u, 7.5f * u, 19 * u, 1.5f * u, 1.5f * u, fill);
                    c.drawRoundRect(10.2f * u, 5 * u, 13.8f * u, 19 * u, 1.5f * u, 1.5f * u, fill);
                    c.drawRoundRect(16.5f * u, 9 * u, 20 * u, 19 * u, 1.5f * u, 1.5f * u, fill);
                    break;
            }
            c.restore();
        }
    }

    // ==================== 6. GRADIENT COVER AVATAR FOR LISTS ====================

    private static final int[][] COVER_PALETTES = {
            {0xFF8B5CF6, 0xFF06B6D4}, // Violet -> Cyan
            {0xFFF43F5E, 0xFFFB923C}, // Rose -> Orange
            {0xFF10B981, 0xFF047857}, // Emerald
            {0xFF3B82F6, 0xFF6366F1}, // Blue -> Indigo
            {0xFFF59E0B, 0xFFDC2626}, // Amber -> Red
            {0xFFEC4899, 0xFF8B5CF6}, // Pink -> Purple
            {0xFF14B8A6, 0xFF2563EB}  // Teal -> Royal
    };

    public static View makeCoverBadge(Context ctx, String seedText, Glyph overrideGlyph, int[] customColors) {
        int size = dp(ctx, 28);
        FrameLayout box = new FrameLayout(ctx);
        int[] pal = customColors != null
                ? customColors
                : COVER_PALETTES[Math.abs((seedText == null ? 0 : seedText.hashCode())) % COVER_PALETTES.length];
        box.setBackground(gradBg(pal[0], pal[1], 0x26FFFFFF, 1, dp(ctx, 9)));

        if (overrideGlyph != null) {
            GlyphView gv = new GlyphView(ctx, overrideGlyph, 0xFFFFFFFF);
            int pad = dp(ctx, 6);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size - pad * 2, size - pad * 2, Gravity.CENTER);
            box.addView(gv, lp);
        } else {
            String letter = "?";
            if (seedText != null) {
                String clean = seedText.replaceAll("[^\\p{L}\\p{N}]", "").trim();
                if (!clean.isEmpty()) letter = clean.substring(0, 1).toUpperCase();
            }
            TextView tv = new TextView(ctx);
            tv.setText(letter);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tv.setTypeface(null, Typeface.BOLD);
            tv.setTextColor(0xFFFFFFFF);
            tv.setGravity(Gravity.CENTER);
            box.addView(tv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        LinearLayout.LayoutParams outer = new LinearLayout.LayoutParams(size, size);
        outer.setMargins(0, 0, dp(ctx, 9), 0);
        box.setLayoutParams(outer);
        return box;
    }

    // ==================== 7. RADIAL HOME TILE BUILDER ====================

    public static LinearLayout makeHomeTile(Context ctx, Glyph glyph, int iconColor,
                                            String title, int titleColor, String sub,
                                            int c1, int c2, int strokeColor, View.OnClickListener click) {
        LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setBackground(gradBg(c1, c2, strokeColor, dp(ctx, 1), dp(ctx, 16)));
        tile.setPadding(dp(ctx, 9), dp(ctx, 7), dp(ctx, 8), dp(ctx, 7));

        GlyphView gv = new GlyphView(ctx, glyph, iconColor);
        tile.addView(gv, new LinearLayout.LayoutParams(dp(ctx, 15), dp(ctx, 15)));

        TextView t1 = new TextView(ctx);
        t1.setText(title);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t1.setTypeface(null, Typeface.BOLD);
        t1.setTextColor(titleColor);
        t1.setSingleLine(true);
        t1.setEllipsize(TextUtils.TruncateAt.END);
        t1.setPadding(0, dp(ctx, 2), 0, 0);
        tile.addView(t1);

        TextView t2 = new TextView(ctx);
        t2.setText(sub);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        t2.setTextColor(0xFFB8C7DA);
        t2.setSingleLine(true);
        t2.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(t2);

        attachSpringTap(tile);
        if (click != null) tile.setOnClickListener(click);
        return tile;
    }

    public static FrameLayout makeDockIconBtn(Context ctx, Glyph glyph, int iconColor, View.OnClickListener click) {
        int sz = dp(ctx, 30);
        FrameLayout btn = new FrameLayout(ctx);
        btn.setBackground(roundBg(0x1CFFFFFF, 0x24FFFFFF, dp(ctx, 1), sz * 0.5f));
        GlyphView gv = new GlyphView(ctx, glyph, iconColor);
        btn.addView(gv, new FrameLayout.LayoutParams(dp(ctx, 14), dp(ctx, 14), Gravity.CENTER));
        attachSpringTap(btn);
        btn.setOnClickListener(click);
        return btn;
    }
}
