package glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.FrameLayout;

public final class GlassBar extends FrameLayout {

    private static final float SHADOW_DY = 0.192f;

    private final GlassSurfaceDrawable surface;
    private final GlassProgressRim rim;
    private float radiusPx;
    private float curvature;
    private LiquidGlassEffect liquidEffect;
    private boolean liquidEnabled;
    private int liquidBlur;
    private int liquidRefract;
    private int liquidSpec;
    private boolean liquidRing;
    private final Paint blurPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path blurPath = new Path();
    private int blurRadius = -1;
    private int blurDensity = -1;
    private int outlineSize = -1;
    private int outlineDensity = -1;
    private float blurElevationBase;
    private boolean shadowHosted;
    private boolean actualLocation;
    private int shadowPaintAlpha = -1;
    private boolean refreshScheduled;
    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshScheduled = false;
            if (isAttachedToWindow()) {
                invalidate();
            }
        }
    };

    public GlassBar(Context context, float radiusPx, float curvature) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
        this.radiusPx = radiusPx;
        this.curvature = curvature;
        surface = new GlassSurfaceDrawable(Color.WHITE, radiusPx, curvature);
        rim = new GlassProgressRim(context, radiusPx, curvature);
        setBackground(surface);
        refreshLiquidGlass();
    }

    public void refreshLiquidGlass() {
        Context ctx = getContext();
        boolean want =
                ctx != null
                        && Build.VERSION.SDK_INT >= 33
                        && GlassPrefs.liquidGlassEnabled(ctx);
        if (want) {
            if (liquidEffect == null) {
                try {
                    liquidEffect = LiquidGlassRenderer.create();
                } catch (Throwable t) {
                    liquidEffect = null;
                    Log.e("BetterViaLiquid", "init failed", t);
                }
            }
            liquidEnabled = liquidEffect != null;
            liquidBlur = GlassPrefs.blur(ctx);
            liquidRefract = GlassPrefs.liquidRefract(ctx);
            liquidSpec = GlassPrefs.liquidSpec(ctx);
            liquidRing = GlassPrefs.liquidRingEnabled(ctx);
            rim.setRingAligned(liquidEnabled && liquidRing);
            if (liquidEnabled) {
                GlassUI.registerBar(this);
            }
        } else {
            GlassUI.unregisterBar(this);
            liquidEnabled = false;
            rim.setRingAligned(false);
            if (liquidEffect != null) {
                try {
                    liquidEffect.release();
                } catch (Throwable ignored) {
                }
                liquidEffect = null;
            }
        }
        removeCallbacks(refreshRunnable);
        refreshScheduled = false;
        Log.i("BetterViaLiquid", "refresh want=" + want + " sdk=" + Build.VERSION.SDK_INT + " effect=" + (liquidEffect != null) + " blur=" + liquidBlur + " refract=" + liquidRefract + " spec=" + liquidSpec + " ring=" + liquidRing);
        invalidate();
    }

    public void setSurfaceColor(int color) {
        surface.setSurfaceColor(color);
        if (Color.alpha(color) == 0) {
            setElevation(0f);
        } else if (outlineSize >= 0) {
            setElevation(outlineSize);
        }
    }

    private boolean surfaceTransparent() {
        return Color.alpha(surface.getSurfaceColor()) == 0;
    }

    public void setShape(float radiusPx, float curvature) {
        this.radiusPx = radiusPx;
        this.curvature = curvature;
        surface.setRadius(radiusPx);
        surface.setCurvature(curvature);
        rim.setShape(radiusPx, curvature);
    }

    public void setLoadProgress(float ratio) {
        if (rim.setProgress(ratio, SystemClock.uptimeMillis())) {
            invalidate();
        }
    }

    public void hideLoadProgress() {
        if (rim.hide()) {
            invalidate();
        }
    }

    public void setOutlineShadow(int sizePx, int density) {
        if (sizePx == outlineSize && density == outlineDensity) {
            return;
        }
        outlineSize = sizePx;
        outlineDensity = density;
        if (surfaceTransparent()) {
            setElevation(0f);
            return;
        }
        setElevation(sizePx);
        if (Build.VERSION.SDK_INT < 28) {
            return;
        }
        int color = Math.round(255f * density / 100f) << 24;
        setOutlineAmbientShadowColor(color);
        setOutlineSpotShadowColor(color);
    }

    public void setBlurShadow(int sizePx, int density) {
        if (sizePx == blurRadius && density == blurDensity) {
            return;
        }
        blurRadius = sizePx;
        blurDensity = density;
        shadowPaintAlpha = -1;
        blurElevationBase = sizePx / 1.5f;
        if (Build.VERSION.SDK_INT < 28) {
            setElevation(blurElevationBase);
            return;
        }
        setElevation(0f);
        invalidate();
    }

    public void setActualLocation(boolean actual) {
        this.actualLocation = actual;
    }

    public boolean usesActualLocation() {
        return actualLocation;
    }

    public void setShadowHosted(boolean hosted) {
        if (shadowHosted == hosted) {
            return;
        }
        shadowHosted = hosted;
        invalidate();
    }

    public boolean isShadowHosted() {
        return shadowHosted;
    }

    public void drawShadow(Canvas canvas, float alpha) {
        if (Build.VERSION.SDK_INT < 28 || blurRadius <= 0 || blurDensity <= 0 || alpha <= 0f) {
            return;
        }
        if (android.graphics.Color.alpha(surface.getSurfaceColor()) == 0) {
            return;
        }
        if (getWidth() <= 0 || getHeight() <= 0) {
            postInvalidateOnAnimation();
            return;
        }
        surface.setBounds(0, 0, getWidth(), getHeight());
        blurPath.set(surface.getPath());
        int paintAlpha = Math.round(255f * blurDensity / 100f * alpha);
        if (actualLocation || isRoundShape()) {
            // 悬浮小球不绘制底部阴影，避免圆形路径在硬件阴影下出现星形伪影。
            return;
        }
        if (paintAlpha != shadowPaintAlpha) {
            shadowPaintAlpha = paintAlpha;
            int color = paintAlpha << 24;
            blurPaint.setColor(color);
            blurPaint.setShadowLayer(blurRadius, 0f, blurRadius * SHADOW_DY, color);
        }
        int save = canvas.save();
        canvas.clipOutPath(blurPath);
        canvas.drawPath(blurPath, blurPaint);
        canvas.restoreToCount(save);
    }

    private boolean isRoundShape() {
        int w = getWidth();
        int h = getHeight();
        int min = Math.min(w, h);
        return min > 0 && radiusPx >= min * 0.5f - 0.5f;
    }

    @Override
    public void draw(Canvas canvas) {
        GlassContrast.refreshTint(this);
        if (!shadowHosted) {
            drawShadow(canvas, 1f);
        }
        if (liquidEnabled
                && liquidEffect != null
                && getWidth() > 0
                && getHeight() > 0
                && canvas.isHardwareAccelerated()) {
            View source = GlassUI.content();
            if (source != null) {
                try {
                    GlassContrast.maybeSample(this);
                    surface.setBounds(0, 0, getWidth(), getHeight());
                    boolean ok =
                            liquidEffect.draw(
                                    canvas,
                                    this,
                                    source,
                                    getWidth(),
                                    getHeight(),
                                    surface.getPath(),
                                    radiusPx,
                                    surface.getSurfaceColor(),
                                    liquidBlur,
                                    liquidRefract,
                                    liquidSpec,
                                    liquidRing);
                    if (ok) {
                        // 液态玻璃已经画完背景，只补内容与加载进度
                        dispatchDraw(canvas);
                        // 背景页面（WebView / 壁纸 / 动画）变化不会通知本视图，
                        // 因此可见期间逐帧重录并刷新，保证液态背景实时跟随。
                        if (isShown() && getWindowVisibility() == View.VISIBLE) {
                            // 液态玻璃需要持续跟随背景画面（包括网页视频/动画），
                            // 按刷新率档位持续重绘，而不是只在触摸滚动时刷新。
                            int interval = GlassPrefs.liquidFrameIntervalMs(getContext());
                            if (interval <= 0) {
                                postInvalidateOnAnimation();
                            } else if (!refreshScheduled) {
                                refreshScheduled = true;
                                postDelayed(refreshRunnable, interval);
                            }
                        }
                        return;
                    }
                } catch (Throwable t) {
                    liquidEnabled = false;
                    try {
                        liquidEffect.release();
                    } catch (Throwable ignored) {
                    }
                    liquidEffect = null;
                    Log.e("BetterViaLiquid", "runtime error, fallback", t);
                }
            }
        }
        super.draw(canvas);
    }

    @Override
    protected void onDetachedFromWindow() {
        GlassContrast.unbind(this);
        GlassUI.unregisterBar(this);
        removeCallbacks(refreshRunnable);
        refreshScheduled = false;
        if (liquidEffect != null) {
            try {
                liquidEffect.release();
            } catch (Throwable ignored) {
            }
            liquidEffect = null;
        }
        liquidEnabled = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        int save = canvas.save();
        surface.setBounds(0, 0, getWidth(), getHeight());
        canvas.clipPath(surface.getPath());
        super.dispatchDraw(canvas);
        canvas.restoreToCount(save);
        if (rim.draw(canvas, getWidth(), getHeight(), SystemClock.uptimeMillis())) {
            postInvalidateOnAnimation();
        }
    }
}
