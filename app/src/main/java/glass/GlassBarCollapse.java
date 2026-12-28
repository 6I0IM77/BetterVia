package glass;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RelativeLayout;

import de.robv.android.xposed.XposedHelpers;

import utils.LogUtils;

/**
 * 长按底栏最右菜单图标后，把整条底栏缩成可点击 / 长按的液态玻璃小球：
 * 点击小球打开菜单，长按小球重新展开底部工具栏。
 */
final class GlassBarCollapse {

    private static final String TAG = "[BetterVia][GlassBall]";
    private static final float BALL_HEIGHT_RATIO = 0.86f;
    private static final int COLLAPSE_MS = 280;
    private static final int EXPAND_MS = 320;

    private static final int TAG_ORIGINAL = 0x7F0F0020;

    private final GlassBarStyler.State state;
    private GlassBar ball;
    private ImageView ballIcon;
    private View menuButton;
    private View.OnLongClickListener originalLongClick;
    private View.OnLongClickListener ourLongClick;
    private boolean originalLongClickable;
    private boolean menuHooked;
    private boolean attached;
    private boolean enabled;
    private boolean collapsed;
    private boolean animating;
    private ValueAnimator animator;

    private float targetX;
    private float targetY;
    private int diameter;
    private int lastShape = Integer.MIN_VALUE;
    private int lastColor = Integer.MIN_VALUE;
    private int lastConfigRevision = -1;

    GlassBarCollapse(GlassBarStyler.State state) {
        this.state = state;
    }

    void attach() {
        attached = true;
        sync();
    }

    void detach() {
        attached = false;
        cancelAnimator();
        restoreMenuHook();
        removeBall();
        resetBarTransform();
        collapsed = false;
        animating = false;
        enabled = false;
    }

    boolean isCollapsed() {
        return collapsed && ball != null;
    }

    GlassBar ballBar() {
        return collapsed ? ball : null;
    }

    /** 底栏外观由收缩动画接管时返回 true，避免 sync 每帧覆盖动画属性。 */
    boolean overrideBarAppearance(View bar) {
        if (!attached || (!collapsed && !animating)) {
            return false;
        }
        if (!animating) {
            if (bar != null && bar.getVisibility() != View.INVISIBLE) {
                bar.setVisibility(View.INVISIBLE);
            }
        }
        return true;
    }

    void sync() {
        if (!attached) {
            return;
        }
        View root = state.root.get();
        ViewGroup parent = state.parent.get();
        View bar = state.bottomBar;
        View nativeBar = state.bottomNative.get();
        if (root == null || parent == null || !(bar instanceof GlassBar) || nativeBar == null) {
            return;
        }
        Context ctx = root.getContext();
        if (ctx == null) {
            return;
        }
        if (GlassBarStyler.searchProgress() > 0.01f && (collapsed || animating)) {
            resetImmediately();
        }
        boolean want =
                GlassPrefs.bottomBarBallEnabled(ctx)
                        && GlassPrefs.isEnabled(ctx)
                        && parent.isAttachedToWindow();
        if (!want) {
            disable();
            return;
        }
        enabled = true;
        ensureBall(parent, ctx);
        ensureMenuHook();
        updateTargetGeometry();
        updateBallConfig(ctx);

        boolean normal = !collapsed && !animating;
        if (normal) {
            if (ball != null && ball.getVisibility() != View.GONE) {
                ball.setVisibility(View.GONE);
            }
        } else if (ball != null) {
            placeBall();
            if (!animating) {
                boolean nativeHidden =
                        nativeBar.getVisibility() != View.VISIBLE
                                || nativeBar.getAlpha() < 0.05f;
                if (nativeHidden) {
                    if (ball.getVisibility() != View.GONE) {
                        ball.setVisibility(View.GONE);
                    }
                } else {
                    if (ball.getVisibility() != View.VISIBLE) {
                        ball.setVisibility(View.VISIBLE);
                    }
                    GlassContrast.maybeSample(ball);
                }
            } else {
                GlassContrast.maybeSample(ball);
            }
        }
    }

    private void ensureBall(ViewGroup parent, Context ctx) {
        if (ball != null && ball.getParent() == parent) {
            return;
        }
        if (ball != null) {
            removeBall();
        }
        int initial = GlassMetrics.dp(ctx, 44);
        GlassBar b = new GlassBar(ctx, initial / 2f, 0f);
        b.setClipChildren(false);
        b.setClipToPadding(false);
        b.setClickable(true);
        b.setFocusable(true);
        b.setContentDescription("菜单");
        b.setActualLocation(true);
        b.setVisibility(View.GONE);
        b.setAlpha(0f);

        ImageView icon = new ImageView(ctx);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int pad = GlassMetrics.dp(ctx, 10);
        icon.setPadding(pad, pad, pad, pad);
        BallMenuIconDrawable drawable = new BallMenuIconDrawable(ctx);
        icon.setImageDrawable(drawable);
        icon.setClickable(false);
        icon.setFocusable(false);
        b.addView(
                icon,
                new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));

        b.setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        onBallClick();
                    }
                });
        b.setOnLongClickListener(
                new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        if (!collapsed || animating) {
                            return false;
                        }
                        expand(true);
                        return true;
                    }
                });

        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(initial, initial);
        try {
            parent.addView(b, lp);
        } catch (Throwable t) {
            LogUtils.log(TAG + " 添加小球失败: " + t);
            return;
        }
        // 小球图标只跟随系统深浅色（深色白 / 浅色黑），不按背景亮度动态变色。
        GlassContrast.bind(b, b, false, false, false);
        ball = b;
        ballIcon = icon;
        lastShape = Integer.MIN_VALUE;
        lastColor = Integer.MIN_VALUE;
        lastConfigRevision = -1;
        LogUtils.log(TAG + " 小球已创建");
    }

    private void removeBall() {
        GlassBar b = ball;
        ball = null;
        ballIcon = null;
        lastShape = Integer.MIN_VALUE;
        lastColor = Integer.MIN_VALUE;
        lastConfigRevision = -1;
        if (b == null) {
            return;
        }
        try {
            GlassContrast.unbind(b);
        } catch (Throwable ignored) {
        }
        ViewParent p = b.getParent();
        if (p instanceof ViewGroup) {
            try {
                ((ViewGroup) p).removeView(b);
            } catch (Throwable ignored) {
            }
        }
    }

    private void updateBallConfig(Context ctx) {
        if (ball == null) {
            return;
        }
        int revision = GlassPrefs.revision();
        if (revision != lastConfigRevision) {
            lastConfigRevision = revision;
            ball.refreshLiquidGlass();
        }
        int shape = Math.max(1, diameter);
        if (shape != lastShape) {
            lastShape = shape;
            ball.setShape(diameter / 2f, 0f);
            int d = Math.max(1, diameter);
            ViewGroup.LayoutParams lp = ball.getLayoutParams();
            if (lp != null && (lp.width != d || lp.height != d)) {
                lp.width = d;
                lp.height = d;
                ball.setLayoutParams(lp);
            }
        }
        int color =
                state.followTransparent
                        ? GlassPalette.surfaceOpaque(ctx)
                        : GlassPalette.alpha(GlassPalette.surface(ctx), state.opacity);
        if (color != lastColor) {
            lastColor = color;
            ball.setSurfaceColor(color);
        }
        ball.setBlurShadow(state.bottomShadowPx, state.bottomShadowDensity);
    }

    private void updateTargetGeometry() {
        View bar = state.bottomBar;
        ViewGroup parent = state.parent.get();
        if (bar == null || parent == null) {
            return;
        }
        int barH = bar.getHeight();
        int parentW = parent.getWidth();
        int parentH = parent.getHeight();
        if (barH <= 0 || parentW <= 0 || parentH <= 0) {
            return;
        }
        Context ctx = bar.getContext();
        if (ctx == null) {
            return;
        }
        int d = Math.max(1, Math.round(barH * BALL_HEIGHT_RATIO));
        int rightPx = GlassMetrics.dp(ctx, GlassPrefs.ballMarginRight(ctx));
        int bottomPx = GlassMetrics.dp(ctx, GlassPrefs.ballMarginBottom(ctx));
        int defaultRightPx = GlassMetrics.dp(ctx, GlassPrefs.DEFAULT_BALL_MARGIN_RIGHT);
        int defaultBottomPx = GlassMetrics.dp(ctx, GlassPrefs.DEFAULT_BALL_MARGIN_BOTTOM);
        // 小球默认与底栏右缘、垂直中线对齐；边距滑块作为相对底栏对齐位置的偏移。
        int[] barLoc = new int[2];
        int[] parentLoc = new int[2];
        bar.getLocationOnScreen(barLoc);
        parent.getLocationOnScreen(parentLoc);
        int barLeft = barLoc[0] - parentLoc[0];
        int barTop = barLoc[1] - parentLoc[1];
        int barW = bar.getWidth();
        float alignedRight = barLeft + barW + (defaultRightPx - rightPx);
        float alignedCenterY = barTop + barH / 2f - (bottomPx - defaultBottomPx);
        targetX = alignedRight - d / 2f;
        targetY = alignedCenterY;
        diameter = d;
    }

    private void placeBall() {
        if (ball == null || diameter <= 0) {
            return;
        }
        // 保持小球原先的位移定位方式，确保图标与尺寸完全不变；
        // 液态玻璃与反差采样改为读取包含 translation 的真实屏幕位置。
        ball.setX(targetX - diameter / 2f);
        ball.setY(targetY - diameter / 2f);
    }

    private void ensureMenuHook() {
        if (collapsed || animating) {
            return;
        }
        if (menuButton != null && isInside(menuButton, state.bottomBar)) {
            if (!menuHooked) {
                hookMenuButton(menuButton);
            } else {
                View.OnLongClickListener current = readLongClickListener(menuButton);
                if (current != ourLongClick) {
                    if (current != null) {
                        originalLongClick = current;
                    }
                    menuButton.setOnLongClickListener(ourLongClick);
                    LogUtils.log(TAG + " 重新应用被覆盖的菜单长按监听");
                }
                if (!menuButton.isLongClickable()) {
                    menuButton.setLongClickable(true);
                }
            }
            return;
        }
        restoreMenuHook();
        View found = findRightmostClickable(state.bottomBar);
        menuButton = found;
        if (found == null) {
            return;
        }
        hookMenuButton(found);
        LogUtils.log(
                TAG
                        + " 已绑定底栏最右按钮: "
                        + found.getClass().getSimpleName()
                        + " desc="
                        + found.getContentDescription()
                        + " size="
                        + found.getWidth()
                        + "x"
                        + found.getHeight());
    }

    private static boolean isInside(View child, View ancestor) {
        if (child == null || ancestor == null) {
            return false;
        }
        View cur = child;
        int guard = 0;
        while (cur != null && guard++ < 24) {
            if (cur == ancestor) {
                return child.isAttachedToWindow();
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private void hookMenuButton(View button) {
        if (button == null) {
            return;
        }
        originalLongClick = readLongClickListener(button);
        originalLongClickable = button.isLongClickable();
        ourLongClick =
                new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        if (!enabled || animating || collapsed) {
                            return false;
                        }
                        collapse(true);
                        return true;
                    }
                };
        button.setOnLongClickListener(ourLongClick);
        menuHooked = true;
    }

    private void restoreMenuHook() {
        if (!menuHooked || menuButton == null) {
            menuHooked = false;
            return;
        }
        try {
            menuButton.setOnLongClickListener(originalLongClick);
            if (menuButton.isLongClickable() != originalLongClickable) {
                menuButton.setLongClickable(originalLongClickable);
            }
        } catch (Throwable ignored) {
        }
        menuHooked = false;
        originalLongClick = null;
        ourLongClick = null;
    }

    private static View.OnLongClickListener readLongClickListener(View v) {
        if (v == null) {
            return null;
        }
        try {
            Object info = XposedHelpers.getObjectField(v, "mListenerInfo");
            if (info == null) {
                return null;
            }
            Object listener = XposedHelpers.getObjectField(info, "mOnLongClickListener");
            if (listener instanceof View.OnLongClickListener) {
                return (View.OnLongClickListener) listener;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static View findRightmostClickable(View view) {
        if (!(view instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) view;
        View best = null;
        int bestRight = Integer.MIN_VALUE;
        int[] loc = new int[2];
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            child.getLocationOnScreen(loc);
            int right = loc[0] + child.getWidth();
            if (child.getWidth() > 0
                    && child.getHeight() > 0
                    && (child.isClickable() || child.hasOnClickListeners())
                    && (isLikelyMenu(child) && !isLikelyMenu(best)
                            || isLikelyMenu(child) == isLikelyMenu(best)
                                    && (right > bestRight
                                            || (right == bestRight
                                                    && best != null
                                                    && child.getWidth() * child.getHeight()
                                                            < best.getWidth()
                                                                    * best.getHeight())))) {
                best = child;
                bestRight = right;
            }
            View nested = findRightmostClickable(child);
            if (nested != null) {
                nested.getLocationOnScreen(loc);
                int nRight = loc[0] + nested.getWidth();
                if (isLikelyMenu(nested) && !isLikelyMenu(best)
                        || isLikelyMenu(nested) == isLikelyMenu(best)
                                && (nRight > bestRight
                                        || (nRight == bestRight
                                                && best != null
                                                && nested.getWidth() * nested.getHeight()
                                                        < best.getWidth()
                                                                * best.getHeight()))) {
                    best = nested;
                    bestRight = nRight;
                }
            }
        }
        return best;
    }

    private static boolean isLikelyMenu(View v) {
        if (v == null) {
            return false;
        }
        CharSequence cd = v.getContentDescription();
        if (cd == null) {
            return false;
        }
        String text = cd.toString().toLowerCase();
        return text.contains("菜单") || text.contains("選單") || text.contains("menu");
    }

    private void onBallClick() {
        if (!collapsed || animating) {
            return;
        }
        View menu = menuButton;
        if (menu == null) {
            menu = findRightmostClickable(state.bottomBar);
            menuButton = menu;
        }
        if (menu != null) {
            try {
                menu.performClick();
            } catch (Throwable t) {
                LogUtils.log(TAG + " 打开菜单失败: " + t);
            }
        } else {
            LogUtils.log(TAG + " 打开菜单失败: 未找到菜单按钮");
        }
    }

    private void collapse(boolean animate) {
        if (collapsed || animating || ball == null || state.parent.get() == null) {
            return;
        }
        updateTargetGeometry();
        if (diameter <= 0) {
            return;
        }
        cancelAnimator();
        enabled = true;
        applyBarPivot();
        ball.bringToFront();
        ball.setVisibility(View.VISIBLE);
        placeBall();
        collapsed = true;
        if (!animate) {
            ball.setAlpha(1f);
            ball.setScaleX(1f);
            ball.setScaleY(1f);
            View bar = state.bottomBar;
            if (bar != null) {
                bar.setVisibility(View.INVISIBLE);
            }
            return;
        }
        animating = true;
        final View bar = state.bottomBar;
        final float startAlpha = Math.max(0.01f, bar == null ? 1f : bar.getAlpha());
        if (bar != null) {
            bar.setScaleX(1f);
            bar.setScaleY(1f);
        }
        ball.setAlpha(0f);
        ball.setScaleX(0.55f);
        ball.setScaleY(0.55f);
        final ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(COLLAPSE_MS);
        anim.addUpdateListener(
                new ValueAnimator.AnimatorUpdateListener() {
                    @Override
                    public void onAnimationUpdate(ValueAnimator animation) {
                        float t = ((Float) animation.getAnimatedValue()).floatValue();
                        float out = 1f - (float) Math.pow(1f - t, 3f);
                        if (bar != null) {
                            bar.setScaleX(1f - 0.88f * out);
                            bar.setScaleY(1f - 0.29f * out);
                            bar.setAlpha(startAlpha * (1f - out));
                        }
                        float bt = clamp01((t - 0.12f) / 0.88f);
                        float bo = 1f - (float) Math.pow(1f - bt, 3f);
                        if (ball != null) {
                            ball.setAlpha(Math.min(1f, bo * 1.15f));
                            float s = 0.55f + 0.45f * bo;
                            ball.setScaleX(s);
                            ball.setScaleY(s);
                        }
                    }
                });
        anim.addListener(
                new AnimatorListenerAdapter() {
                    private boolean canceled;

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        canceled = true;
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (canceled) {
                            return;
                        }
                        animator = null;
                        animating = false;
                        if (bar != null) {
                            bar.setVisibility(View.INVISIBLE);
                            bar.setScaleX(1f);
                            bar.setScaleY(1f);
                            bar.setAlpha(1f);
                        }
                        if (ball != null) {
                            ball.setVisibility(View.VISIBLE);
                            ball.setAlpha(1f);
                            ball.setScaleX(1f);
                            ball.setScaleY(1f);
                            placeBall();
                        }
                    }
                });
        animator = anim;
        anim.start();
    }

    private void expand(boolean animate) {
        cancelAnimator();
        if (!collapsed && !animating) {
            return;
        }
        if (!animate || ball == null) {
            resetImmediately();
            return;
        }
        final View bar = state.bottomBar;
        if (bar == null) {
            resetImmediately();
            return;
        }
        updateTargetGeometry();
        collapsed = false;
        animating = true;
        applyBarPivot();
        bar.setVisibility(View.VISIBLE);
        bar.setScaleX(0.12f);
        bar.setScaleY(0.71f);
        bar.setAlpha(0f);
        ball.setVisibility(View.VISIBLE);
        ball.setAlpha(1f);
        ball.setScaleX(1f);
        ball.setScaleY(1f);
        final ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(EXPAND_MS);
        anim.addUpdateListener(
                new ValueAnimator.AnimatorUpdateListener() {
                    @Override
                    public void onAnimationUpdate(ValueAnimator animation) {
                        float t = ((Float) animation.getAnimatedValue()).floatValue();
                        float out = 1f - (float) Math.pow(1f - t, 3f);
                        bar.setScaleX(0.12f + 0.88f * out);
                        bar.setScaleY(0.71f + 0.29f * out);
                        bar.setAlpha(Math.min(1f, t * 1.7f));
                        float bt = Math.min(1f, t / 0.72f);
                        float bo = 1f - (float) Math.pow(1f - bt, 2f);
                        if (ball != null) {
                            ball.setAlpha(1f - bo);
                            float s = 1f - 0.45f * bo;
                            ball.setScaleX(s);
                            ball.setScaleY(s);
                        }
                    }
                });
        anim.addListener(
                new AnimatorListenerAdapter() {
                    private boolean canceled;

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        canceled = true;
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (canceled) {
                            return;
                        }
                        animator = null;
                        animating = false;
                        collapsed = false;
                        bar.setScaleX(1f);
                        bar.setScaleY(1f);
                        bar.setAlpha(1f);
                        bar.setVisibility(View.VISIBLE);
                        bar.setPivotX(bar.getWidth() / 2f);
                        bar.setPivotY(bar.getHeight() / 2f);
                        if (ball != null) {
                            ball.setVisibility(View.GONE);
                            ball.setAlpha(1f);
                            ball.setScaleX(1f);
                            ball.setScaleY(1f);
                        }
                    }
                });
        animator = anim;
        anim.start();
    }

    private void resetImmediately() {
        cancelAnimator();
        animating = false;
        collapsed = false;
        resetBarTransform();
        if (ball != null) {
            ball.setVisibility(View.GONE);
            ball.setAlpha(1f);
            ball.setScaleX(1f);
            ball.setScaleY(1f);
        }
    }

    private void resetBarTransform() {
        View bar = state.bottomBar;
        if (bar == null) {
            return;
        }
        bar.setScaleX(1f);
        bar.setScaleY(1f);
        bar.setAlpha(1f);
        if (bar.getWidth() > 0 && bar.getHeight() > 0
                && (bar.getPivotX() != bar.getWidth() / 2f
                        || bar.getPivotY() != bar.getHeight() / 2f)) {
            bar.setPivotX(bar.getWidth() / 2f);
            bar.setPivotY(bar.getHeight() / 2f);
        }
        if (bar.getVisibility() == View.INVISIBLE) {
            bar.setVisibility(View.VISIBLE);
        }
    }

    private void applyBarPivot() {
        View bar = state.bottomBar;
        ViewGroup parent = state.parent.get();
        if (bar == null || parent == null || bar.getWidth() <= 0 || bar.getHeight() <= 0) {
            return;
        }
        int[] barLoc = new int[2];
        int[] parentLoc = new int[2];
        bar.getLocationOnScreen(barLoc);
        parent.getLocationOnScreen(parentLoc);
        float px = targetX - (barLoc[0] - parentLoc[0]);
        float py = targetY - (barLoc[1] - parentLoc[1]);
        bar.setPivotX(GlassMetrics.clamp(px, 0f, bar.getWidth()));
        bar.setPivotY(GlassMetrics.clamp(py, 0f, bar.getHeight()));
    }

    private void cancelAnimator() {
        ValueAnimator a = animator;
        animator = null;
        if (a != null) {
            try {
                a.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    private void disable() {
        if (!enabled && !menuHooked && ball == null && !collapsed && !animating) {
            return;
        }
        cancelAnimator();
        collapsed = false;
        animating = false;
        resetBarTransform();
        restoreMenuHook();
        menuButton = null;
        removeBall();
        enabled = false;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static final class BallMenuIconDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int sizePx;

        BallMenuIconDrawable(Context ctx) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(Color.WHITE);
            sizePx = GlassMetrics.dp(ctx, 24);
        }

        @Override
        public int getIntrinsicWidth() {
            return sizePx;
        }

        @Override
        public int getIntrinsicHeight() {
            return sizePx;
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) {
                return;
            }
            paint.setColor(Color.WHITE);
            float w = b.width();
            float h = b.height();
            float unit = Math.min(w, h) / 24f;
            float left = b.exactCenterX() - 12f * unit;
            float top = b.exactCenterY() - 12f * unit;
            paint.setStrokeWidth(Math.max(1f, unit * 1.9f));
            // 节奏三横：三横左对齐、长短错落（长 / 短 / 中）
            drawBar(canvas, left, top, unit, 7.2f, 20.1f);
            drawBar(canvas, left, top, unit, 12.0f, 13.7f);
            drawBar(canvas, left, top, unit, 16.8f, 16.9f);
        }

        private void drawBar(Canvas canvas, float left, float top, float unit, float y, float endX) {
            float cy = top + y * unit;
            canvas.drawLine(left + 4.5f * unit, cy, left + endX * unit, cy, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }
    }
}