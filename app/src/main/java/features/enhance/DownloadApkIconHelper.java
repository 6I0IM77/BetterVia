package features.enhance;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import utils.LogUtils;
import utils.PrefsUtils;

import xposed.Hook;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 下载列表显示 APK 应用图标。
 *
 * <p>Hook Via 7.6.1 下载适配器 {@code mark.via.download.DownloadTaskViewDelegate} 的图标绑定方法：
 * C(d, rp0) 全量绑定、D(d, rp0, List) 局部刷新、y(Context, rp0) 获取图标。
 * 仅对已完成下载的 APK 异步解析 Launcher Icon，其余文件保留 Via 原始图标。
 */
public final class DownloadApkIconHelper {

    private static final String DELEGATE_CLASS = "mark.via.download.DownloadTaskViewDelegate";
    private static final String HOLDER_CLASS = "mark.via.download.DownloadTaskViewDelegate$d";

    private static final String VIEW_TAG_KEY_NAME = "bettervia_apk_icon_bind_key";
    private static final int ICON_CACHE_SIZE = 96;
    private static final int FAILED_CACHE_SIZE = 96;
    private static final long META_RECHECK_INTERVAL_MS = 1500L;
    private static final int MAX_ICON_SIZE_SCREEN_PX = 0; // 保留不做裁剪，按 Via ImageView 原始方式展示

    private static final LruCache<String, Drawable> sIconCache =
            new LruCache<String, Drawable>(ICON_CACHE_SIZE) {
                @Override
                protected int sizeOf(String key, Drawable value) {
                    return 1;
                }
            };
    private static final LruCache<String, Boolean> sFailedCache =
            new LruCache<String, Boolean>(FAILED_CACHE_SIZE) {
                @Override
                protected int sizeOf(String key, Boolean value) {
                    return 1;
                }
            };

    private static final ConcurrentHashMap<String, String> sSourceToCacheKey =
            new ConcurrentHashMap<String, String>();
    private static final ConcurrentHashMap<String, Boolean> sLoading =
            new ConcurrentHashMap<String, Boolean>();
    private static final ConcurrentHashMap<String, Long> sLastCheck =
            new ConcurrentHashMap<String, Long>();

    private static final WeakHashMap<ImageView, BoundView> sBoundViews =
            new WeakHashMap<ImageView, BoundView>();
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final AtomicInteger sThreadIndex = new AtomicInteger(1);
    private static final ExecutorService sExecutor =
            Executors.newFixedThreadPool(
                    2,
                    new ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t =
                                    new Thread(
                                            r,
                                            "BetterViaApkIcon-" + sThreadIndex.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        }
                    });

    private static volatile boolean sEnabled = false;
    private static volatile boolean sHooksInstalled = false;
    private static volatile Method sIconMethod = null;

    private DownloadApkIconHelper() {}

    public static void init(Context ctx, ClassLoader cl) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        sEnabled = PrefsUtils.getPrefBoolean(appCtx, Hook.KEY_DOWNLOAD_SHOW_APP_ICON, false);
        installHooks(appCtx, cl);
        if (sEnabled) {
            debugLog("[BetterVia] 下载显示应用图标已启用");
        }
    }

    public static void setEnabled(Context ctx, boolean on) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        sEnabled = on;
        PrefsUtils.putPrefBoolean(appCtx, Hook.KEY_DOWNLOAD_SHOW_APP_ICON, on);
        debugLog(on ? "[BetterVia] 下载显示应用图标已启用" : "[BetterVia] 下载显示应用图标已停用");
        refreshBoundViews(appCtx, on);
    }

    public static boolean isEnabled() {
        return sEnabled;
    }

    private static void debugLog(String msg) {
        LogUtils.log(msg);
        Log.i("BetterVia", msg);
    }

    private static void installHooks(final Context appCtx, ClassLoader cl) {
        if (sHooksInstalled) return;
        sHooksInstalled = true;
        try {
            final Class<?> delegateClass = cl.loadClass(DELEGATE_CLASS);
            final Class<?> holderClass = cl.loadClass(HOLDER_CLASS);

            // Via 7.7.0 重构了下载条目绑定：J/K 为全量/局部绑定，F 获取图标，N 发起异步加载，
            // 任务类也从 rp0 变为 rl0。7.6.1 及更早版本仍使用 C/D/y/G + rp0，按方法签名自动识别。
            Method bindMethod = findDelegateMethod(delegateClass, holderClass, "J", 2);
            boolean newApi = bindMethod != null;
            if (!newApi) {
                bindMethod = findDelegateMethod(delegateClass, holderClass, "C", 2);
            }
            if (bindMethod == null) {
                debugLog("[BetterVia] 下载显示应用图标 Hook 安装失败: 未找到条目绑定方法");
                return;
            }
            final Class<?> taskClass = bindMethod.getParameterTypes()[1];
            final String bindName = bindMethod.getName();
            final String refreshName = newApi ? "K" : "D";
            final String iconName = newApi ? "F" : "y";
            final String asyncName = newApi ? "N" : "G";
            Method asyncMethod = null;
            for (Method m : delegateClass.getDeclaredMethods()) {
                if (m.getName().equals(asyncName)
                        && m.getParameterCount() == 4
                        && m.getParameterTypes()[0] == Context.class
                        && m.getParameterTypes()[1] == taskClass) {
                    asyncMethod = m;
                    break;
                }
            }
            final Class<?> cacheKeyClass =
                    asyncMethod != null ? asyncMethod.getParameterTypes()[2] : cl.loadClass(DELEGATE_CLASS + "$j");

            // Via 自带的 APK 图标异步加载在 Android 17 上会解析失败，
            // 完成后还会通过局部刷新把默认文件图标重新写回 ImageView，覆盖模块已设置的图标。
            // 开启模块时跳过 APK 的这条原始异步链路，非 APK（图片/视频等）保持原逻辑。
            try {
                XposedHelpers.findAndHookMethod(
                        delegateClass,
                        asyncName,
                        Context.class,
                        taskClass,
                        cacheKeyClass,
                        int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    if (!sEnabled) return;
                                    TaskInfo info =
                                            param.args != null && param.args.length > 1
                                                    ? TaskInfo.from(param.args[1])
                                                    : null;
                                    if (info != null && info.isApk() && info.isCompleted()) {
                                        param.setResult(null);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
            } catch (Throwable t) {
                debugLog("[BetterVia] 下载图标跳过原始异步加载 Hook 失败: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        delegateClass,
                        bindName,
                        holderClass,
                        taskClass,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    onBind(
                                            appCtx,
                                            param.thisObject,
                                            param.args != null && param.args.length > 0
                                                    ? param.args[0]
                                                    : null,
                                            param.args != null && param.args.length > 1
                                                    ? param.args[1]
                                                    : null);
                                } catch (Throwable t) {
                                    debugLog("[BetterVia] 下载图标绑定处理异常: " + t);
                                }
                            }
                        });
            } catch (Throwable t) {
                debugLog("[BetterVia] 下载图标绑定 Hook 失败: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        delegateClass,
                        refreshName,
                        holderClass,
                        taskClass,
                        List.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    onBind(
                                            appCtx,
                                            param.thisObject,
                                            param.args != null && param.args.length > 0
                                                    ? param.args[0]
                                                    : null,
                                            param.args != null && param.args.length > 1
                                                    ? param.args[1]
                                                    : null);
                                } catch (Throwable t) {
                                    debugLog("[BetterVia] 下载图标局部刷新处理异常: " + t);
                                }
                            }
                        });
            } catch (Throwable t) {
                debugLog("[BetterVia] 下载图标局部刷新 Hook 失败: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        delegateClass,
                        iconName,
                        Context.class,
                        taskClass,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    if (param.method instanceof Method) {
                                        sIconMethod = (Method) param.method;
                                    }
                                    if (!sEnabled) return;
                                    Context c =
                                            param.args != null
                                                            && param.args.length > 0
                                                            && param.args[0] instanceof Context
                                                    ? (Context) param.args[0]
                                                    : appCtx;
                                    TaskInfo info =
                                            param.args != null && param.args.length > 1
                                                    ? TaskInfo.from(param.args[1])
                                                    : null;
                                    if (info == null || !info.isApk() || !info.isCompleted()) return;
                                    Drawable cached = getCachedDrawable(c, info);
                                    if (cached != null) {
                                        param.setResult(cached);
                                    }
                                } catch (Throwable t) {
                                    debugLog("[BetterVia] 下载图标获取处理异常: " + t);
                                }
                            }
                        });
            } catch (Throwable t) {
                debugLog("[BetterVia] 下载图标获取 Hook 失败: " + t);
            }

            debugLog(
                    "[BetterVia] 下载显示应用图标 Hook 已安装: "
                            + DELEGATE_CLASS
                            + " api="
                            + (newApi ? "7.7+" : "legacy")
                            + " task="
                            + taskClass.getSimpleName());
        } catch (Throwable t) {
            debugLog("[BetterVia] 下载显示应用图标 Hook 安装失败: " + t);
        }
    }

    private static Method findDelegateMethod(
            Class<?> delegateClass, Class<?> holderClass, String name, int paramCount) {
        for (Method m : delegateClass.getDeclaredMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != paramCount) continue;
            Class<?>[] types = m.getParameterTypes();
            if (types.length > 0
                    && (types[0] == holderClass || types[0].isAssignableFrom(holderClass))) {
                return m;
            }
        }
        return null;
    }

    private static void onBind(
            final Context ctx, final Object delegate, final Object holder, final Object task) {
        final ImageView iconView = findIconView(holder);
        if (iconView == null) return;

        if (!sEnabled) {
            clearBinding(iconView);
            return;
        }

        final TaskInfo info = TaskInfo.from(task);
        if (info == null || !info.isApk() || !info.isCompleted()) {
            clearBinding(iconView);
            return;
        }

        final String bindKey = info.bindKey();
        iconView.setTag(getTagKey(), bindKey);
        synchronized (sBoundViews) {
            sBoundViews.put(iconView, new BoundView(iconView, delegate, task, info));
        }

        Drawable cached = getCachedDrawable(ctx, info);
        if (cached != null) {
            try {
                iconView.setImageDrawable(cached);
            } catch (Throwable ignored) {
            }
        }

        scheduleLoad(ctx, delegate, task, info, bindKey, iconView, cached == null);
    }

    private static void scheduleLoad(
            final Context ctx,
            final Object delegate,
            final Object task,
            final TaskInfo info,
            final String bindKey,
            final ImageView iconView,
            boolean force) {
        if (!sEnabled) return;
        final String sourceId = info.sourceId;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force) {
            Long last = sLastCheck.get(sourceId);
            if (last != null && now - last.longValue() < META_RECHECK_INTERVAL_MS) {
                return;
            }
        }
        sLastCheck.put(sourceId, Long.valueOf(now));

        final String requestKey = sourceId + "|" + info.taskSig;
        if (sLoading.putIfAbsent(requestKey, Boolean.TRUE) != null) {
            return;
        }

        sExecutor.execute(
                new Runnable() {
                    @Override
                    public void run() {
                        try {
                            loadInBackground(ctx, delegate, task, info, bindKey, iconView);
                        } catch (Throwable t) {
                            debugLog("[BetterVia] 下载图标后台处理异常: " + t);
                            postFallback(ctx, delegate, task, info, bindKey, iconView);
                        } finally {
                            sLoading.remove(requestKey);
                        }
                    }
                });
    }

    private static void loadInBackground(
            Context ctx,
            Object delegate,
            Object task,
            TaskInfo info,
            String bindKey,
            ImageView iconView) {
        if (!sEnabled) return;

        ResolvedApk resolved = resolveApkFile(ctx, info);
        if (resolved == null
                || resolved.file == null
                || !resolved.file.isFile()
                || resolved.file.length() <= 0L) {
            debugLog("[BetterVia] 下载图标: 无法读取 APK 文件 " + info.name);
            postFallback(ctx, delegate, task, info, bindKey, iconView);
            return;
        }

        final long size = resolved.file.length();
        final long lastModified = resolved.file.lastModified();
        final String cacheKey = info.sourceId + "|" + size + "|" + lastModified;

        Drawable cached = sIconCache.get(cacheKey);
        if (cached != null) {
            sSourceToCacheKey.put(info.sourceId, cacheKey);
            postApply(ctx, iconView, bindKey, cached);
            return;
        }

        Boolean failed = sFailedCache.get(cacheKey);
        if (failed != null && failed.booleanValue()) {
            postFallback(ctx, delegate, task, info, bindKey, iconView);
            return;
        }

        Drawable icon = parseApkIcon(ctx, resolved.file, info);
        if (icon == null) {
            sFailedCache.put(cacheKey, Boolean.TRUE);
            debugLog("[BetterVia] 下载图标: 解析 APK 图标失败 " + info.name);
            postFallback(ctx, delegate, task, info, bindKey, iconView);
            return;
        }

        sIconCache.put(cacheKey, icon);
        sSourceToCacheKey.put(info.sourceId, cacheKey);
        sFailedCache.remove(cacheKey);
        postApply(ctx, iconView, bindKey, icon);
    }

    private static void postApply(
            final Context ctx, final ImageView iconView, final String bindKey, final Drawable icon) {
        sMainHandler.post(
                new Runnable() {
                    @Override
                    public void run() {
                        if (!sEnabled || iconView == null || icon == null) return;
                        Object tag = iconView.getTag(getTagKey());
                        if (!bindKey.equals(tag)) return;
                        try {
                            Drawable copy = cloneDrawable(ctx, icon);
                            iconView.setImageDrawable(copy != null ? copy : icon);
                        } catch (Throwable t) {
                            debugLog("[BetterVia] 下载图标设置 ImageView 失败: " + t);
                        }
                    }
                });
    }

    private static void postFallback(
            final Context ctx,
            final Object delegate,
            final Object task,
            final TaskInfo info,
            final String bindKey,
            final ImageView iconView) {
        if (info != null) {
            sSourceToCacheKey.remove(info.sourceId);
        }
        sMainHandler.post(
                new Runnable() {
                    @Override
                    public void run() {
                        if (!sEnabled || iconView == null) return;
                        Object tag = iconView.getTag(getTagKey());
                        if (!bindKey.equals(tag)) return;
                        Drawable fallback = invokeOriginalIcon(ctx, delegate, task);
                        if (fallback != null) {
                            try {
                                iconView.setImageDrawable(fallback);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
    }

    private static Drawable invokeOriginalIcon(Context ctx, Object delegate, Object task) {
        try {
            Method m = sIconMethod;
            if (m == null || delegate == null || task == null) return null;
            Object result =
                    XposedBridge.invokeOriginalMethod(m, delegate, new Object[] {ctx, task});
            return result instanceof Drawable ? (Drawable) result : null;
        } catch (Throwable t) {
            debugLog("[BetterVia] 下载图标回退原始图标失败: " + t);
            return null;
        }
    }

    private static Drawable getCachedDrawable(Context ctx, TaskInfo info) {
        if (info == null || TextUtils.isEmpty(info.sourceId)) return null;
        String key = sSourceToCacheKey.get(info.sourceId);
        if (key == null) return null;
        Drawable icon = sIconCache.get(key);
        if (icon == null) {
            sSourceToCacheKey.remove(info.sourceId, key);
            return null;
        }
        return cloneDrawable(ctx, icon);
    }

    private static Drawable cloneDrawable(Context ctx, Drawable src) {
        if (src == null) return null;
        try {
            Drawable.ConstantState state = src.getConstantState();
            if (state != null && ctx != null) {
                Drawable copy = state.newDrawable(ctx.getResources());
                if (copy != null) return copy.mutate();
            }
        } catch (Throwable ignored) {
        }
        return src;
    }

    private static void refreshBoundViews(final Context ctx, final boolean enabled) {
        sMainHandler.post(
                new Runnable() {
                    @Override
                    public void run() {
                        List<Map.Entry<ImageView, BoundView>> snapshot =
                                new ArrayList<Map.Entry<ImageView, BoundView>>();
                        synchronized (sBoundViews) {
                            for (Map.Entry<ImageView, BoundView> entry :
                                    sBoundViews.entrySet()) {
                                if (entry.getKey() != null && entry.getValue() != null) {
                                    snapshot.add(
                                            new java.util.AbstractMap.SimpleEntry<ImageView, BoundView>(
                                                    entry.getKey(), entry.getValue()));
                                }
                            }
                            sBoundViews.clear();
                        }

                        for (Map.Entry<ImageView, BoundView> e : snapshot) {
                            ImageView view = e.getKey();
                            BoundView bound = e.getValue();
                            if (view == null || bound == null) continue;

                            if (!enabled) {
                                view.setTag(getTagKey(), null);
                                Drawable fallback =
                                        invokeOriginalIcon(ctx, bound.delegate, bound.task);
                                if (fallback != null) {
                                    try {
                                        view.setImageDrawable(fallback);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                continue;
                            }

                            TaskInfo info = TaskInfo.from(bound.task);
                            if (info == null || !info.isApk() || !info.isCompleted()) continue;
                            String bindKey = info.bindKey();
                            view.setTag(getTagKey(), bindKey);
                            synchronized (sBoundViews) {
                                sBoundViews.put(view, bound);
                            }
                            Drawable cached = getCachedDrawable(ctx, info);
                            if (cached != null) {
                                try {
                                    view.setImageDrawable(cached);
                                } catch (Throwable ignored) {
                                }
                            }
                            scheduleLoad(
                                    ctx, bound.delegate, bound.task, info, bindKey, view, cached == null);
                        }
                    }
                });
    }

    private static void clearBinding(ImageView iconView) {
        if (iconView == null) return;
        try {
            iconView.setTag(getTagKey(), null);
        } catch (Throwable ignored) {
        }
        synchronized (sBoundViews) {
            sBoundViews.remove(iconView);
        }
    }

    private static int getTagKey() {
        // View.setTag(int, Object) 使用资源 ID 作为 key；用一个不会与 Via 资源冲突的唯一值。
        return 0x42564941; // "BVIA"
    }

    private static ImageView findIconView(Object holder) {
        if (holder == null) return null;
        try {
            Object v = XposedHelpers.getObjectField(holder, "v");
            return v instanceof ImageView ? (ImageView) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Drawable parseApkIcon(Context ctx, File apkFile, TaskInfo info) {
        if (ctx == null || apkFile == null) return null;
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return null;
        String path = apkFile.getAbsolutePath();
        PackageInfo pkgInfo = null;
        try {
            pkgInfo =
                    pm.getPackageArchiveInfo(
                            path, PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA);
        } catch (Throwable ignored) {
        }
        if (pkgInfo == null) {
            try {
                pkgInfo = pm.getPackageArchiveInfo(path, 0);
            } catch (Throwable ignored) {
            }
        }
        if (pkgInfo == null || pkgInfo.applicationInfo == null) return null;

        ApplicationInfo appInfo = pkgInfo.applicationInfo;
        appInfo.sourceDir = path;
        appInfo.publicSourceDir = path;

        Drawable icon = null;
        try {
            if (appInfo.icon != 0) {
                icon = appInfo.loadIcon(pm);
            }
        } catch (Throwable ignored) {
        }
        if (icon == null) {
            try {
                if (appInfo.icon != 0) {
                    icon = pm.getDrawable(appInfo.packageName, appInfo.icon, appInfo);
                }
            } catch (Throwable ignored) {
            }
        }
        if (icon == null && pkgInfo.activities != null && pkgInfo.activities.length > 0) {
            Resources res = null;
            try {
                res = pm.getResourcesForApplication(appInfo);
            } catch (Throwable ignored) {
            }
            for (ActivityInfo activity : pkgInfo.activities) {
                if (activity == null || activity.icon == 0) continue;
                try {
                    Drawable d =
                            res != null
                                    ? res.getDrawable(activity.icon, null)
                                    : pm.getDrawable(appInfo.packageName, activity.icon, appInfo);
                    if (d != null) {
                        icon = d;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (icon == null) return null;
        return icon;
    }

    private static ResolvedApk resolveApkFile(Context ctx, TaskInfo info) {
        if (ctx == null || info == null) return null;
        Uri uri = info.uri;
        if (uri != null) {
            String scheme = uri.getScheme();
            if ("file".equalsIgnoreCase(scheme)) {
                String path = uri.getPath();
                if (!TextUtils.isEmpty(path)) {
                    File f = new File(path);
                    if (f.isFile() && f.canRead()) {
                        return new ResolvedApk(f);
                    }
                }
            }
        } else if (!TextUtils.isEmpty(info.path)
                && info.path.startsWith("/")
                && info.path.toLowerCase(Locale.ROOT).endsWith(".apk")) {
            File f = new File(info.path);
            if (f.isFile() && f.canRead()) {
                return new ResolvedApk(f);
            }
        }

        if (uri == null) {
            if (!TextUtils.isEmpty(info.fileUri)) {
                try {
                    uri = Uri.parse(info.fileUri);
                } catch (Throwable ignored) {
                }
            }
        }
        if (uri == null) return null;
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String path = uri.getPath();
            if (TextUtils.isEmpty(path)) return null;
            File f = new File(path);
            return (f.isFile() && f.canRead()) ? new ResolvedApk(f) : null;
        }

        try {
            ContentResolver cr = ctx.getContentResolver();
            if (cr == null) return null;
            Meta meta = queryMeta(cr, uri);
            File cacheDir = new File(ctx.getCacheDir(), "bettervia_apk_icons");
            if (!cacheDir.exists() && !cacheDir.mkdirs()) {
                return null;
            }
            String hash = sha1(info.sourceId);
            File cachedFile = new File(cacheDir, hash + ".apk");
            File metaFile = new File(cacheDir, hash + ".meta");

            if (cachedFile.isFile() && cachedFile.length() > 0L) {
                String stored = readSmallFile(metaFile);
                if (meta.known && meta.signature().equals(stored)) {
                    return new ResolvedApk(cachedFile);
                }
                if (!meta.known && ("task:" + info.taskSig).equals(stored)) {
                    // 某些 Provider 不提供 size/修改时间，改用任务快照标识避免重复复制
                    return new ResolvedApk(cachedFile);
                }
            }

            InputStream in = null;
            OutputStream out = null;
            File tmpFile = new File(cacheDir, hash + ".tmp");
            try {
                in = cr.openInputStream(uri);
                if (in == null) return null;
                out = new FileOutputStream(tmpFile, false);
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } finally {
                closeQuietly(in);
                closeQuietly(out);
            }
            if (!tmpFile.isFile() || tmpFile.length() <= 0L) {
                tmpFile.delete();
                return null;
            }
            if (cachedFile.exists()) cachedFile.delete();
            if (!tmpFile.renameTo(cachedFile)) {
                copyFile(tmpFile, cachedFile);
                tmpFile.delete();
            }
            if (!cachedFile.isFile() || cachedFile.length() <= 0L) return null;
            writeSmallFile(metaFile, meta.known ? meta.signature() : ("task:" + info.taskSig));
            return new ResolvedApk(cachedFile);
        } catch (Throwable t) {
            debugLog("[BetterVia] 下载图标: 读取 APK 文件失败 " + t);
            return null;
        }
    }

    private static Meta queryMeta(ContentResolver cr, Uri uri) {
        long size = -1L;
        long lastModified = 0L;
        boolean known = false;
        Cursor cursor = null;
        try {
            cursor =
                    cr.query(
                            uri,
                            new String[] {OpenableColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED},
                            null,
                            null,
                            null);
            if (cursor != null && cursor.moveToFirst()) {
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                int dateIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx);
                    known = true;
                }
                if (dateIdx >= 0 && !cursor.isNull(dateIdx)) {
                    lastModified = cursor.getLong(dateIdx);
                    if (lastModified > 0L && lastModified < 100000000000L) {
                        lastModified *= 1000L;
                    }
                    known = true;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (!known) {
            ParcelFileDescriptor pfd = null;
            try {
                pfd = cr.openFileDescriptor(uri, "r");
                if (pfd != null) {
                    long statSize = pfd.getStatSize();
                    if (statSize >= 0L) {
                        size = statSize;
                        known = true;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return new Meta(size, lastModified, known);
    }

    private static String readSmallFile(File file) {
        if (file == null || !file.isFile()) return "";
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n <= 0) return "";
            return new String(buf, 0, n, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        } finally {
            closeQuietly(in);
        }
    }

    private static void writeSmallFile(File file, String content) {
        OutputStream out = null;
        try {
            out = new FileOutputStream(file, false);
            out.write(content.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(out);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst, false);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }

    private static String sha1(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] bytes = md.digest(text.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                int v = b & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static final class ResolvedApk {
        final File file;

        ResolvedApk(File file) {
            this.file = file;
        }
    }

    private static final class Meta {
        final long size;
        final long lastModified;
        final boolean known;

        Meta(long size, long lastModified, boolean known) {
            this.size = size;
            this.lastModified = lastModified;
            this.known = known;
        }

        String signature() {
            return size + ":" + lastModified;
        }
    }

    private static final class BoundView {
        final WeakReference<ImageView> viewRef;
        final Object delegate;
        final Object task;
        final TaskInfo info;

        BoundView(ImageView view, Object delegate, Object task, TaskInfo info) {
            this.viewRef = new WeakReference<ImageView>(view);
            this.delegate = delegate;
            this.task = task;
            this.info = info;
        }
    }

    private static final class TaskInfo {
        long id;
        long downloadedSize;
        long totalSize;
        long updatedAt;
        int status;
        String mime;
        String name;
        String path;
        String fileUri;
        Uri uri;
        String sourceId;
        String taskSig;

        static TaskInfo from(Object task) {
            if (task == null) return null;
            try {
                TaskInfo info = new TaskInfo();
                info.id = toLong(callNoArg(task, "j"));
                info.downloadedSize = toLong(callNoArg(task, "c"));
                info.totalSize = toLong(callNoArg(task, "r"));
                info.updatedAt = toLong(callNoArg(task, "s"));
                info.status = (int) toLong(callNoArg(task, "q"));
                Object mimeObj = callNoArg(task, "k");
                info.mime = mimeObj instanceof String ? (String) mimeObj : null;
                Object nameObj = callNoArg(task, "l");
                info.name = nameObj instanceof String ? (String) nameObj : null;
                Object pathObj = callNoArg(task, "m");
                info.path = pathObj instanceof String ? (String) pathObj : null;
                Object fileUriObj = callNoArg(task, "g");
                info.fileUri = fileUriObj instanceof String ? (String) fileUriObj : null;
                Object uriObj = callNoArg(task, "f");
                info.uri = uriObj instanceof Uri ? (Uri) uriObj : null;
                if (info.uri == null && !TextUtils.isEmpty(info.fileUri)) {
                    try {
                        info.uri = Uri.parse(info.fileUri);
                    } catch (Throwable ignored) {
                    }
                }
                info.sourceId = buildSourceId(info);
                info.taskSig =
                        info.id
                                + "|"
                                + info.downloadedSize
                                + "|"
                                + info.totalSize
                                + "|"
                                + info.updatedAt;
                return info;
            } catch (Throwable t) {
                return null;
            }
        }

        private static Object callNoArg(Object target, String method) {
            try {
                return XposedHelpers.callMethod(target, method);
            } catch (Throwable t) {
                return null;
            }
        }

        private static long toLong(Object o) {
            return o instanceof Number ? ((Number) o).longValue() : 0L;
        }

        private static String buildSourceId(TaskInfo info) {
            if (info.uri != null) return info.uri.toString();
            if (!TextUtils.isEmpty(info.fileUri)) return info.fileUri;
            if (!TextUtils.isEmpty(info.path) && info.path.startsWith("/")) return info.path;
            return "name:" + (info.name == null ? "" : info.name);
        }

        boolean isCompleted() {
            return status >= 100 && status < 200;
        }

        boolean isApk() {
            if (!TextUtils.isEmpty(mime)) {
                String m = mime.trim().toLowerCase(Locale.ROOT);
                if ("application/vnd.android.package-archive".equals(m)
                        || m.startsWith("application/vnd.android.package-archive;")) {
                    return true;
                }
            }
            if (endsWithApk(name)) return true;
            if (endsWithApk(path)) return true;
            if (!TextUtils.isEmpty(fileUri)) {
                try {
                    if (endsWithApk(Uri.parse(fileUri).getLastPathSegment())) return true;
                } catch (Throwable ignored) {
                }
            }
            if (uri != null && endsWithApk(uri.getLastPathSegment())) return true;
            return false;
        }

        private static boolean endsWithApk(String s) {
            return s != null && s.trim().toLowerCase(Locale.ROOT).endsWith(".apk");
        }

        String bindKey() {
            return sourceId
                    + "|"
                    + id
                    + "|"
                    + downloadedSize
                    + "|"
                    + totalSize
                    + "|"
                    + updatedAt;
        }
    }
}
