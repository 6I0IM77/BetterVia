package glass;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.WebView;
import android.view.ViewTreeObserver;
import android.widget.ProgressBar;
import android.widget.RelativeLayout;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

import mapping.ViaClassMapping;
import mapping.ViaClassMapping.ClassMethodKey;

import utils.LogUtils;

import xposed.Hook;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;

public final class GlassUI {

    private static final String TAG = "[BetterVia][Glass]";

    private static boolean sInstalled = false;
    private static XC_MethodHook.Unhook sRootUnhook;

    private static final WeakHashMap<View, Boolean> sRoots = new WeakHashMap<View, Boolean>();

    private static WeakReference<View> sRoot = new WeakReference<View>(null);

    private static WeakReference<View> sContent = new WeakReference<View>(null);

    private static WeakReference<View> sBackdrop = new WeakReference<View>(null);

    private static final WeakHashMap<GlassBar, Boolean> sBars = new WeakHashMap<GlassBar, Boolean>();
    private static final WeakHashMap<WebView, Boolean> sWatchedWebViews = new WeakHashMap<WebView, Boolean>();
    private static volatile long sBurstUntil;
    private static Context sAppContext;
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static long sLastBarInvalidateAt;
    private static boolean sPendingBarInvalidate;
    private static final Runnable sPendingBarInvalidateRunnable =
            new Runnable() {
                @Override
                public void run() {
                    sPendingBarInvalidate = false;
                    invalidateBarsNow();
                }
            };

    static void registerBar(GlassBar bar) {
        if (bar == null) {
            return;
        }
        synchronized (sBars) {
            sBars.put(bar, Boolean.TRUE);
        }
    }

    static void unregisterBar(GlassBar bar) {
        if (bar == null) {
            return;
        }
        synchronized (sBars) {
            sBars.remove(bar);
        }
    }

    public static void notifyContentChanged(long ms) {
        long until = SystemClock.uptimeMillis() + Math.max(0L, ms);
        if (until > sBurstUntil) {
            sBurstUntil = until;
        }
        invalidateBars();
    }

    static boolean isBurstActive() {
        return SystemClock.uptimeMillis() < sBurstUntil;
    }

    static void invalidateBars() {
        Context ctx = sAppContext;
        int interval = ctx == null ? 0 : GlassPrefs.liquidFrameIntervalMs(ctx);
        if (interval <= 0) {
            invalidateBarsNow();
            return;
        }
        long now = SystemClock.uptimeMillis();
        long elapsed = now - sLastBarInvalidateAt;
        if (sLastBarInvalidateAt == 0L || elapsed >= interval) {
            invalidateBarsNow();
            return;
        }
        if (!sPendingBarInvalidate) {
            sPendingBarInvalidate = true;
            sMain.postDelayed(sPendingBarInvalidateRunnable, Math.max(1L, interval - elapsed));
        }
    }

    static void resetRefreshThrottle() {
        sMain.removeCallbacks(sPendingBarInvalidateRunnable);
        sPendingBarInvalidate = false;
        sLastBarInvalidateAt = 0L;
    }

    private static void invalidateBarsNow() {
        sLastBarInvalidateAt = SystemClock.uptimeMillis();
        java.util.ArrayList<GlassBar> list;
        synchronized (sBars) {
            if (sBars.isEmpty()) {
                return;
            }
            list = new java.util.ArrayList<GlassBar>(sBars.keySet());
        }
        for (GlassBar bar : list) {
            if (bar != null && bar.isAttachedToWindow()) {
                bar.invalidate();
            }
        }
    }

    static void attachWebView(final WebView webView) {
        if (webView == null) {
            return;
        }
        synchronized (sWatchedWebViews) {
            if (sWatchedWebViews.containsKey(webView)) {
                return;
            }
            sWatchedWebViews.put(webView, Boolean.TRUE);
        }
        try {
            webView.getViewTreeObserver().addOnScrollChangedListener(
                    new ViewTreeObserver.OnScrollChangedListener() {
                        @Override
                        public void onScrollChanged() {
                            notifyContentChanged(500);
                        }
                    });
            webView.getViewTreeObserver().addOnGlobalLayoutListener(
                    new ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override
                        public void onGlobalLayout() {
                            notifyContentChanged(400);
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    private GlassUI() {}

    public static void install(Context ctx) {
        if (ctx == null || !GlassPrefs.isEnabled(ctx)) {
            return;
        }
        if (sInstalled) {
            return;
        }
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        sAppContext = app;
        try {
            ClassLoader cl = app.getClassLoader();
            String rootClass = ViaClassMapping.getClassName(ClassMethodKey.GLASS_ROOT, app);
            String rebuild = ViaClassMapping.getMethodName(ClassMethodKey.GLASS_ROOT_REBUILD, app);
            if (rootClass == null
                    || rootClass.length() == 0
                    || rebuild == null
                    || rebuild.length() == 0) {
                LogUtils.log(TAG + " 映射为空，跳过安装");
                return;
            }
            Class<?> clazz;
            try {
                clazz = XposedHelpers.findClass(rootClass, cl);
            } catch (Throwable t) {
                LogUtils.verbose(TAG + " 宿主无 " + rootClass + "，跳过");
                return;
            }
            sRootUnhook =
                    XposedHelpers.findAndHookMethod(
                            clazz,
                            rebuild,
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    Object obj = param.thisObject;
                                    if (!(obj instanceof View)) {
                                        return;
                                    }
                                    try {
                                        onRoot((View) obj);
                                    } catch (Throwable t) {
                                        LogUtils.log(TAG + " 接管异常: " + t);
                                    }
                                }
                            });
            try {
                XposedHelpers.findAndHookMethod(
                        "android.webkit.WebView",
                        cl,
                        "onTouchEvent",
                        MotionEvent.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                notifyContentChanged(1500);
                            }
                        });
            } catch (Throwable t) {
                LogUtils.verbose(TAG + " WebView 触摸监听未安装: " + t);
            }
            sInstalled = true;
            LogUtils.log(TAG + " 已安装: " + rootClass + "#" + rebuild);
        } catch (Throwable t) {
            sInstalled = false;
            sRootUnhook = null;
            LogUtils.log(TAG + " 安装失败: " + t);
        }
    }

    private static void applyRefreshRate() {
        java.util.ArrayList<GlassBar> list;
        synchronized (sBars) {
            if (sBars.isEmpty()) {
                return;
            }
            list = new java.util.ArrayList<GlassBar>(sBars.keySet());
        }
        for (GlassBar bar : list) {
            if (bar != null) {
                bar.refreshLiquidGlass();
            }
        }
    }

    public static void installStylers(Context ctx) {
        if (ctx == null || !GlassPrefs.isEnabled(ctx)) {
            return;
        }
        GlassMenuStyler.install(ctx);
        GlassPanelStyler.install(ctx);
        GlassSearchStyler.install(ctx);
    }

    public static void refresh(Context ctx) {
        if (ctx == null) {
            return;
        }
        sAppContext = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        resetRefreshThrottle();
        applyRefreshRate();
        GlassMenuStyler.syncDismissHook(ctx);
        GlassSearchStyler.syncCloseHook(ctx);
        if (!GlassPrefs.isEnabled(ctx)) {
            detachAll();
            LogUtils.log(TAG + " 已关闭，还原外观");
            return;
        }
        install(ctx);
        installStylers(ctx);
        attachCurrentRoot(ctx);
        synchronized (sRoots) {
            Iterator<Map.Entry<View, Boolean>> it = sRoots.entrySet().iterator();
            while (it.hasNext()) {
                View root = it.next().getKey();
                if (root == null || root.getParent() == null) {
                    it.remove();
                    continue;
                }
                attachRoot(root);
            }
        }
    }

    private static void attachCurrentRoot(Context ctx) {
        try {
            android.app.Activity activity = utils.ActivityUtils.getActivityFrom(ctx);
            if (activity == null) {
                activity = Hook.getCurrentActivity();
            }
            if (activity == null || activity.getWindow() == null) {
                return;
            }
            View decor = activity.getWindow().getDecorView();
            String rootClass = ViaClassMapping.getClassName(ClassMethodKey.GLASS_ROOT, ctx);
            if (decor == null || rootClass == null || rootClass.length() == 0) {
                return;
            }
            View root = findRootByClass(decor, rootClass, 24);
            if (root != null) {
                synchronized (sRoots) {
                    sRoots.put(root, Boolean.TRUE);
                }
                attachRoot(root);
            }
        } catch (Throwable t) {
            LogUtils.log(TAG + " 查找当前根布局失败: " + t);
        }
    }

    private static View findRootByClass(View view, String className, int depth) {
        if (view == null || depth <= 0) {
            return null;
        }
        if (className.equals(view.getClass().getName())) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findRootByClass(group.getChildAt(i), className, depth - 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    public static void unhook() {
        if (sRootUnhook != null) {
            try {
                sRootUnhook.unhook();
            } catch (Throwable t) {
                LogUtils.log(TAG + " 卸载失败: " + t);
            }
            sRootUnhook = null;
        }
        sInstalled = false;
        detachAll();
        sRoot = new WeakReference<View>(null);
    }

    static View content() {
        View root = resolveRoot();
        if (root != null) {
            View resolved = resolveBackdrop(root, sContent.get());
            if (resolved != null) {
                return resolved;
            }
        }
        return sContent.get();
    }

    /** Via 的 content 字段是一个空的覆盖层；真正绘制网页的是兄弟容器里的 WebView。 */
    private static View resolveBackdrop(View root, View fallback) {
        View cached = sBackdrop.get();
        if (cached != null
                && cached.isAttachedToWindow()
                && cached.getWidth() > 0
                && cached.getHeight() > 0
                && cached.getVisibility() == View.VISIBLE) {
            return cached;
        }
        WebView webView = findVisibleWebView(root, 0);
        if (webView != null) {
            ViewParent parent = webView.getParent();
            View target = webView;
            if (parent instanceof View
                    && parent != root
                    && !(parent instanceof GlassBar)
                    && !containsGlass((View) parent)) {
                View parentView = (View) parent;
                if (parentView.getWidth() > 0 && parentView.getHeight() > 0) {
                    target = parentView;
                }
            }
            if (target.getWidth() > 0 && target.getHeight() > 0) {
                sBackdrop = new WeakReference<View>(target);
                return target;
            }
        }
        return fallback;
    }

    private static WebView findVisibleWebView(View view, int depth) {
        if (view == null || depth > 24 || view instanceof GlassBar) {
            return null;
        }
        if (view instanceof WebView) {
            return (WebView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE) {
                    continue;
                }
                WebView found = findVisibleWebView(child, depth + 1);
                if (found != null && found.isShown()) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean containsGlass(View view) {
        if (view instanceof GlassBar) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (containsGlass(group.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    static View windowBackground() {
        View root = resolveRoot();
        if (root == null) {
            return null;
        }
        View direct = field(root, ClassMethodKey.GLASS_FIELD_WINDOW_BG);
        if (isWallpaper(direct, root)) {
            return direct;
        }
        View found = findWallpaper(root, root);
        if (found != null) {
            return found;
        }
        ViewParent parent = root.getParent();
        while (parent instanceof View && found == null) {
            found = findWallpaper((View) parent, root);
            parent = parent.getParent();
        }
        return found;
    }

    private static boolean isWallpaper(View v, View root) {
        if (v == null || !(v instanceof android.widget.ImageView) || v == root) {
            return false;
        }
        if (!v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE || v.getAlpha() <= 0.05f) {
            return false;
        }
        if (((android.widget.ImageView) v).getDrawable() == null) {
            return false;
        }
        int rw = root.getWidth();
        int rh = root.getHeight();
        return rw > 0 && rh > 0 && v.getWidth() * 10 >= rw * 9 && v.getHeight() * 10 >= rh * 9;
    }

    private static View findWallpaper(View node, View root) {
        if (node == null || node == root && false) {
            return null;
        }
        if (node != root && isWallpaper(node, root)) {
            return node;
        }
        if (node instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) node;
            for (int i = 0; i < g.getChildCount(); i++) {
                View child = g.getChildAt(i);
                View r = findWallpaper(child, root);
                if (r != null) {
                    return r;
                }
            }
        }
        return null;
    }

    private static View resolveRoot() {
        View recent = sRoot.get();
        if (isUsableRoot(recent)) {
            return recent;
        }
        View best = null;
        synchronized (sRoots) {
            Iterator<Map.Entry<View, Boolean>> it = sRoots.entrySet().iterator();
            while (it.hasNext()) {
                View candidate = it.next().getKey();
                if (candidate == null) {
                    it.remove();
                    continue;
                }
                if (isUsableRoot(candidate)) {
                    best = candidate;
                    break;
                }
            }
        }
        if (best != null) {
            sRoot = new WeakReference<View>(best);
            return best;
        }
        return recent;
    }

    private static boolean isUsableRoot(View root) {
        return root != null
                && root.getParent() != null
                && root.isAttachedToWindow()
                && root.getWindowVisibility() == View.VISIBLE
                && root.isShown();    }

    static View bottomBar() {
        View root = resolveRoot();
        if (root == null) {
            return null;
        }
        Object tag = root.getTag(GlassBarStyler.TAG_STATE);
        return tag instanceof GlassBarStyler.State ? ((GlassBarStyler.State) tag).bottomBar : null;
    }

    static View topBar() {
        View root = resolveRoot();
        if (root == null) {
            return null;
        }
        Object tag = root.getTag(GlassBarStyler.TAG_STATE);
        return tag instanceof GlassBarStyler.State ? ((GlassBarStyler.State) tag).topBar : null;
    }

    static View menuAnchor() {
        View bottom = bottomBar();
        if (bottom instanceof ViewGroup && ((ViewGroup) bottom).getChildCount() > 0) {
            return bottom;
        }
        View top = topBar();
        if (top instanceof ViewGroup && ((ViewGroup) top).getChildCount() > 0) {
            return top;
        }
        return null;
    }

    static boolean isTopBar(View bar) {
        return bar != null && bar == topBar();
    }

    public static boolean isReady() {
        return sRoot.get() != null;
    }

    private static void onRoot(View root) {
        Context ctx = root.getContext();
        if (ctx == null) {
            return;
        }
        synchronized (sRoots) {
            sRoots.put(root, Boolean.TRUE);
        }
        if (!GlassPrefs.isEnabled(ctx)) {
            return;
        }
        attachRoot(root);
    }

    private static void attachRoot(View root) {
        Context ctx = root.getContext();
        if (ctx == null) {
            return;
        }
        View content = field(root, ClassMethodKey.GLASS_FIELD_CONTENT);
        View top = field(root, ClassMethodKey.GLASS_FIELD_TOP);
        View bottom = field(root, ClassMethodKey.GLASS_FIELD_BOTTOM);
        View windowBg = field(root, ClassMethodKey.GLASS_FIELD_WINDOW_BG);
        View progressView = field(root, ClassMethodKey.GLASS_FIELD_PROGRESS);
        ProgressBar progressBar =
                progressView instanceof ProgressBar ? (ProgressBar) progressView : null;
        View mask = field(root, ClassMethodKey.GLASS_FIELD_MASK);
        if (progressBar == null) {
            LogUtils.verbose(TAG + " 进度条字段缺失，加载进度线不可用");
        }
        if (content == null || top == null || bottom == null) {
            LogUtils.log(TAG + " 关键字段缺失，跳过: top=" + typeOf(top) + ", bottom=" + typeOf(bottom));
            return;
        }
        sRoot = new WeakReference<View>(root);
        sContent = new WeakReference<View>(content);
        scheduleExtendFullscreen(root, 0);
        Object tag = root.getTag(GlassBarStyler.TAG_STATE);
        GlassBarStyler.State old =
                tag instanceof GlassBarStyler.State ? (GlassBarStyler.State) tag : null;
        if (old != null) {
            if (old.topNative.get() == top && old.bottomNative.get() == bottom) {
                GlassBarStyler.sync(old);
                return;
            }
            GlassBarStyler.detach(old);
            root.setTag(GlassBarStyler.TAG_STATE, null);
        }
        GlassBarStyler.State state =
                GlassBarStyler.attach(root, top, bottom, windowBg, progressBar, mask);
        if (state != null) {
            LogUtils.log(TAG + " 已接管工具条: top=" + typeOf(top) + ", bottom=" + typeOf(bottom));
        } else {
            LogUtils.log(TAG + " 接管失败（布局结构不符）");
        }
    }


    /** 让网页容器向下铺到屏幕底部，避免底栏下方露出黑块。 */
    private static void scheduleExtendFullscreen(final View root, final int attempt) {
        if (attempt > 30) {
            return;
        }
        root.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!extendWebViewFullscreen(root) && attempt < 30) {
                    scheduleExtendFullscreen(root, attempt + 1);
                }
            }
        }, attempt == 0 ? 0 : 120);
    }

    private static boolean extendWebViewFullscreen(View root) {
        try {
            if (!(root instanceof ViewGroup)) {
                return true;
            }
            WebView webView = findVisibleWebView(root, 0);
            if (webView == null) {
                return false;
            }
            ViewParent parent = webView.getParent();
            View container = null;
            if (parent instanceof View && parent != root && !(parent instanceof GlassBar)) {
                container = (View) parent;
                ViewGroup.LayoutParams lp = container.getLayoutParams();
                boolean changed = false;
                if (lp != null && lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    changed = true;
                }
                if (lp instanceof ViewGroup.MarginLayoutParams
                        && ((ViewGroup.MarginLayoutParams) lp).bottomMargin != 0) {
                    ((ViewGroup.MarginLayoutParams) lp).bottomMargin = 0;
                    changed = true;
                }
                if (lp instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams rlp = (RelativeLayout.LayoutParams) lp;
                    if (rlp.getRule(RelativeLayout.ABOVE) != 0) {
                        rlp.addRule(RelativeLayout.ABOVE, 0);
                        changed = true;
                    }
                }
                if (changed) {
                    container.setLayoutParams(lp);
                }
            }
            ViewGroup.LayoutParams wlp = webView.getLayoutParams();
            if (wlp != null && wlp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                wlp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                if (wlp instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) wlp).bottomMargin = 0;
                }
                webView.setLayoutParams(wlp);
            }
            if (container != null) {
                container.requestLayout();
            }
            webView.requestLayout();
            LogUtils.log(TAG + " 网页铺满屏幕: h=" + webView.getHeight()
                    + " rootH=" + root.getHeight()
                    + " container=" + (container == null ? "null" : typeOf(container)));
            return true;
        } catch (Throwable t) {
            LogUtils.log(TAG + " 网页铺满失败: " + t);
            return true;
        }
    }

    private static void detachAll() {
        synchronized (sRoots) {
            Iterator<Map.Entry<View, Boolean>> it = sRoots.entrySet().iterator();
            while (it.hasNext()) {
                View root = it.next().getKey();
                if (root != null) {
                    Object tag = root.getTag(GlassBarStyler.TAG_STATE);
                    if (tag instanceof GlassBarStyler.State) {
                        try {
                            GlassBarStyler.detach((GlassBarStyler.State) tag);
                        } catch (Throwable ignored) {
                        }
                        root.setTag(GlassBarStyler.TAG_STATE, null);
                    }
                }
            }
        }
    }

    private static View field(View root, ClassMethodKey key) {
        String name = ViaClassMapping.getMethodName(key, root.getContext());
        if (name == null || name.length() == 0) {
            return null;
        }
        try {
            Object value = XposedHelpers.getObjectField(root, name);
            return value instanceof View ? (View) value : null;
        } catch (Throwable t) {
            LogUtils.log(TAG + " 字段读取失败 " + name + ": " + t);
            return null;
        }
    }

    private static String typeOf(View view) {
        return view == null ? "null" : view.getClass().getSimpleName();
    }
}
