package glass;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;

import utils.ActivityUtils;
import utils.LogUtils;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 液态玻璃面板前景反差：采样面板背后的实际页面亮度，深色页面使用白色文字/图标，
 * 浅色页面使用深色文字/图标。
 */
final class GlassContrast {

    static final int DARK_INK = 0xFFFFFFFF;
    static final int DARK_HINT = 0xCCFFFFFF;
    static final int LIGHT_INK = 0xFF111111;
    static final int LIGHT_HINT = 0xFF666666;

    private static final long SAMPLE_INTERVAL_MS = 450L;
    private static final double DARK_LUMA = 142.0;

    private static final Map<GlassBar, Binding> sBindings = new WeakHashMap<GlassBar, Binding>();
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    private static boolean sHasGlobalTone;
    private static boolean sGlobalDark;

    private static final class Binding {
        final WeakReference<View> root;
        final boolean tintListImages;
        final boolean adaptive;
        final boolean respectFollowTransparent;
        final boolean ballIcon;
        boolean hasTone;
        boolean dark;
        boolean pending;
        long lastRequest;
        ViewTreeObserver.OnPreDrawListener preDraw;
        ViewTreeObserver preDrawOwner;

        Binding(
                View root,
                boolean tintListImages,
                boolean adaptive,
                boolean respectFollowTransparent,
                boolean ballIcon) {
            this.root = new WeakReference<View>(root);
            this.tintListImages = tintListImages;
            this.adaptive = adaptive;
            this.respectFollowTransparent = respectFollowTransparent;
            this.ballIcon = ballIcon;
        }
    }

    private GlassContrast() {}

    static void bind(
            final GlassBar bar,
            final View tintRoot,
            final boolean tintListImages,
            final boolean adaptive,
            final boolean respectFollowTransparent) {
        bindInternal(
                bar, tintRoot, tintListImages, adaptive, respectFollowTransparent, false);
    }

    /** 小球图标只跟随系统深浅色，浅色模式下使用柔和墨色。 */
    static void bindBallIcon(final GlassBar bar, final View tintRoot) {
        bindInternal(bar, tintRoot, false, false, false, true);
    }

    private static void bindInternal(
            final GlassBar bar,
            final View tintRoot,
            final boolean tintListImages,
            final boolean adaptive,
            final boolean respectFollowTransparent,
            final boolean ballIcon) {
        if (bar == null || tintRoot == null) {
            return;
        }
        Binding binding =
                new Binding(
                        tintRoot,
                        tintListImages,
                        adaptive,
                        respectFollowTransparent,
                        ballIcon);
        if (adaptive && sHasGlobalTone) {
            binding.hasTone = true;
            binding.dark = sGlobalDark;
        }
        Binding old = sBindings.put(bar, binding);
        if (old != null) {
            detachPreDraw(old);
        }
        attachPreDraw(bar, binding);
        applyTint(bar, binding);
        bar.post(
                new Runnable() {
                    @Override
                    public void run() {
                        applyTint(bar, sBindings.get(bar));
                        sample(bar, true);
                    }
                });
        tintRoot.post(
                new Runnable() {
                    @Override
                    public void run() {
                        applyTint(bar, sBindings.get(bar));
                    }
                });
    }

    static void unbind(GlassBar bar) {
        if (bar != null) {
            detachPreDraw(sBindings.remove(bar));
        }
    }

    private static void attachPreDraw(final GlassBar bar, final Binding binding) {
        try {
            ViewTreeObserver vto = bar.getViewTreeObserver();
            if (vto == null || !vto.isAlive()) {
                return;
            }
            ViewTreeObserver.OnPreDrawListener listener =
                    new ViewTreeObserver.OnPreDrawListener() {
                        @Override
                        public boolean onPreDraw() {
                            Binding current = sBindings.get(bar);
                            if (current == null) {
                                return true;
                            }
                            applyTint(bar, current);
                            return true;
                        }
                    };
            vto.addOnPreDrawListener(listener);
            binding.preDraw = listener;
            binding.preDrawOwner = vto;
        } catch (Throwable ignored) {
        }
    }

    private static void detachPreDraw(Binding binding) {
        if (binding == null) {
            return;
        }
        ViewTreeObserver listenerOwner = binding.preDrawOwner;
        ViewTreeObserver.OnPreDrawListener listener = binding.preDraw;
        binding.preDraw = null;
        binding.preDrawOwner = null;
        if (listenerOwner == null || listener == null) {
            return;
        }
        try {
            if (listenerOwner.isAlive()) {
                listenerOwner.removeOnPreDrawListener(listener);
            }
        } catch (Throwable ignored) {
        }
    }

    static void refreshTint(GlassBar bar) {
        Binding binding = sBindings.get(bar);
        if (binding == null) {
            return;
        }
        if (binding.adaptive && binding.respectFollowTransparent && bar.getContext() != null
                && GlassPrefs.followTransparent(bar.getContext())) {
            binding.hasTone = false;
        }
        applyTint(bar, binding);
    }

    static void maybeSample(GlassBar bar) {
        sample(bar, false);
    }

    static int inkFor(GlassBar bar, Context ctx) {
        Binding binding = bar == null ? null : sBindings.get(bar);
        if (binding == null || !binding.adaptive) {
            return GlassPalette.ink(ctx);
        }
        if (binding.respectFollowTransparent && ctx != null && GlassPrefs.followTransparent(ctx)) {
            return GlassPalette.ink(ctx);
        }
        boolean dark;
        if (binding.hasTone) {
            dark = binding.dark;
        } else if (sHasGlobalTone) {
            dark = sGlobalDark;
        } else {
            return GlassPalette.ink(ctx);
        }
        return dark ? DARK_INK : LIGHT_INK;
    }

    static int hintFor(GlassBar bar, Context ctx) {
        Binding binding = bar == null ? null : sBindings.get(bar);
        if (binding == null || !binding.adaptive) {
            return GlassPalette.hint(ctx);
        }
        if (binding.respectFollowTransparent && ctx != null && GlassPrefs.followTransparent(ctx)) {
            return GlassPalette.hint(ctx);
        }
        boolean dark;
        if (binding.hasTone) {
            dark = binding.dark;
        } else if (sHasGlobalTone) {
            dark = sGlobalDark;
        } else {
            return GlassPalette.hint(ctx);
        }
        return dark ? DARK_HINT : LIGHT_HINT;
    }

    private static void applyTint(GlassBar bar, Binding binding) {
        if (bar == null || binding == null) {
            return;
        }
        View root = binding.root.get();
        Context ctx = bar.getContext();
        if (root == null || ctx == null) {
            return;
        }
        int ink;
        int hint;
        if (!binding.adaptive
                || (binding.respectFollowTransparent && GlassPrefs.followTransparent(ctx))) {
            ink = binding.ballIcon ? GlassPalette.ballInk(ctx) : GlassPalette.ink(ctx);
            hint = GlassPalette.hint(ctx);
        } else {
            boolean dark;
            if (binding.hasTone) {
                dark = binding.dark;
            } else if (sHasGlobalTone) {
                dark = sGlobalDark;
                binding.hasTone = true;
                binding.dark = dark;
            } else {
                ink = GlassPalette.ink(ctx);
                hint = GlassPalette.hint(ctx);
                GlassPalette.tint(root, ink, hint, binding.tintListImages);
                return;
            }
            ink = dark ? DARK_INK : LIGHT_INK;
            hint = dark ? DARK_HINT : LIGHT_HINT;
        }
        GlassPalette.tint(root, ink, hint, binding.tintListImages);
    }

    private static void sample(final GlassBar bar, boolean force) {
        final Binding binding = bar == null ? null : sBindings.get(bar);
        if (binding == null || !binding.adaptive || binding.pending) {
            return;
        }
        Context ctx = bar.getContext();
        if (ctx == null) {
            return;
        }
        if (binding.respectFollowTransparent && GlassPrefs.followTransparent(ctx)) {
            applyTint(bar, binding);
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!force && now - binding.lastRequest < SAMPLE_INTERVAL_MS) {
            return;
        }
        if (Build.VERSION.SDK_INT < 26 || !bar.isAttachedToWindow() || !bar.isShown()
                || bar.getWidth() <= 0 || bar.getHeight() <= 0) {
            return;
        }
        Activity act = resolveActivity(ctx);
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            LogUtils.log("[BetterVia][Glass] 反差跳过: activity=null");
            return;
        }
        Window win = act.getWindow();
        if (win == null) {
            return;
        }
        View decor = win.getDecorView();
        if (decor == null || decor.getWidth() <= 0 || decor.getHeight() <= 0) {
            return;
        }
        int dw = decor.getWidth();
        int dh = decor.getHeight();
        int[] dl = new int[2];
        int[] gl = new int[2];
        decor.getLocationOnScreen(dl);
        stableLocation(bar, gl);
        float density = ctx.getResources().getDisplayMetrics().density;
        Rect r = new Rect();
        boolean inActivity = isDescendantOf(decor, bar);
        if (inActivity) {
            int gw = bar.getWidth();
            int gh = bar.getHeight();
            int sampleW = Math.min(dw, Math.max((int) (140 * density), gw * 3 / 5));
            int sampleH = Math.max(8, (int) (16 * density));
            int cx = gl[0] + gw / 2;
            int localY = gl[1] - dl[1];
            int y;
            if (localY + gh / 2 < dh / 2) {
                // 顶部工具条：采样其下方的页面区域
                y = localY + gh + (int) (16 * density);
            } else {
                // 底部工具条 / 搜索卡片 / 面板：采样其上方的页面区域
                y = localY - sampleH - (int) (24 * density);
                if (y < 0) {
                    y = Math.max(0, localY + gh + (int) (12 * density));
                }
            }
            int x = cx - dl[0] - sampleW / 2;
            r.set(x, y, x + sampleW, y + sampleH);
        } else {
            // 独立窗口（菜单、面板弹窗）：直接采样卡片背后对应的页面区域
            int gw = bar.getWidth();
            int gh = bar.getHeight();
            int insetX = Math.max(4, gw / 10);
            int insetY = Math.max(4, gh / 10);
            r.set(
                    gl[0] - dl[0] + insetX,
                    gl[1] - dl[1] + insetY,
                    gl[0] - dl[0] + gw - insetX,
                    gl[1] - dl[1] + gh - insetY);
        }
        clampRect(r, dw, dh);
        if (r.width() < 4 || r.height() < 4) {
            LogUtils.log("[BetterVia][Glass] 反差跳过: rect=" + r + " inAct=" + inActivity);
            return;
        }
        final Bitmap bmp;
        try {
            bmp = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return;
        }
        binding.pending = true;
        binding.lastRequest = now;
        try {
            PixelCopy.request(
                    win,
                    r,
                    bmp,
                    new PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int result) {
                            binding.pending = false;
                            try {
                                if (result == PixelCopy.SUCCESS) {
                                    int avg = averageColor(bmp);
                                    boolean dark = isDarkColor(avg);
                                    binding.hasTone = true;
                                    binding.dark = dark;
                                    sHasGlobalTone = true;
                                    sGlobalDark = dark;
                                    applyTint(bar, binding);
                                    LogUtils.log(
                                            "[BetterVia][Glass] 面板反差: "
                                                    + (dark ? "深底白字" : "浅底深字")
                                                    + " avg=#"
                                                    + Integer.toHexString(avg));
                                } else {
                                    LogUtils.log("[BetterVia][Glass] 反差失败: result=" + result + " rect=" + r);
                                }
                            } catch (Throwable t) {
                                LogUtils.log("[BetterVia][Glass] 反差异常: " + t);
                            } finally {
                                try {
                                    bmp.recycle();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    },
                    sMain);
        } catch (Throwable t) {
            binding.pending = false;
            LogUtils.log("[BetterVia][Glass] PixelCopy 请求异常: " + t);
            try {
                bmp.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    private static Activity resolveActivity(Context ctx) {
        Activity act = ActivityUtils.findActivity(ctx);
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            return act;
        }
        View content = GlassUI.content();
        if (content != null) {
            act = ActivityUtils.findActivity(content.getContext());
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                return act;
            }
        }
        act = ActivityUtils.getActivityFrom(ctx);
        return act != null && !act.isFinishing() && !act.isDestroyed() ? act : null;
    }

    private static boolean isDescendantOf(View ancestor, View view) {
        if (ancestor == null || view == null) {
            return false;
        }
        if (view == ancestor) {
            return true;
        }
        ViewParent p = view.getParent();
        int depth = 0;
        while (p instanceof View && depth++ < 40) {
            if (p == ancestor) {
                return true;
            }
            p = p.getParent();
        }
        return false;
    }

    private static void stableLocation(View view, int[] out) {
        if (view instanceof GlassBar && ((GlassBar) view).usesActualLocation()) {
            view.getLocationOnScreen(out);
            return;
        }
        ViewParent parent = view.getParent();
        if (parent instanceof View) {
            ((View) parent).getLocationOnScreen(out);
            out[0] += view.getLeft();
            out[1] += view.getTop();
            return;
        }
        view.getLocationOnScreen(out);
    }

    private static void clampRect(Rect r, int w, int h) {
        if (r.left < 0) r.left = 0;
        if (r.top < 0) r.top = 0;
        if (r.right > w) r.right = w;
        if (r.bottom > h) r.bottom = h;
    }

    private static int averageColor(Bitmap bmp) {
        long r = 0;
        long g = 0;
        long b = 0;
        int n = 0;
        for (int y = 0; y < bmp.getHeight(); y++) {
            for (int x = 0; x < bmp.getWidth(); x++) {
                int c = bmp.getPixel(x, y);
                r += Color.red(c);
                g += Color.green(c);
                b += Color.blue(c);
                n++;
            }
        }
        if (n == 0) {
            return 0xFFFFFFFF;
        }
        return Color.rgb((int) (r / n), (int) (g / n), (int) (b / n));
    }

    private static boolean isDarkColor(int color) {
        double luma =
                0.299 * Color.red(color)
                        + 0.587 * Color.green(color)
                        + 0.114 * Color.blue(color);
        return luma < DARK_LUMA;
    }
}
