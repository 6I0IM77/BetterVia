package features.favicon;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import i18n.LocalizedStringProvider;
import utils.PrefsUtils;
import utils.ToastUtils;

/**
 * 为 Via 书签页与主页快捷方式抓取并缓存网站图标。
 *
 * <p>Via 书签页原生逻辑会从外部缓存目录 favicons/<md5(host)> 读取 24dp 圆角图标； 主页 HTML 的快捷方式 .overlay
 * 则引用内部目录 icon/<host>.png。这里不修改 Via 列表逻辑，只负责按 Via 自身的缓存约定补齐图标文件，
 * 并在书签页恢复时通知列表重新绑定，从而实现“网页图标”开关。
 */
public final class FaviconHelper {

    private static final String TAG = "BetterViaFavicon";

    /** 模块开关：书签页与主页快捷方式使用网站图标。 */
    public static final String KEY_ENABLE = "use_website_favicons";

    private static final String MANIFEST_NAME = "favicon_manifest.txt";
    private static final String MANIFEST_DIR = "BetterVia";
    private static final String BOOKMARK_CACHE_DIR = "bookmark_icons";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko)"
                    + " Chrome/126.0.0.0 Mobile Safari/537.36";

    private static final int MAX_IMAGE_BYTES = 1024 * 1024;
    private static final int MAX_PAGE_BYTES = 450 * 1024;
    private static final int TIME_FAVICON = 5000;
    private static final int TIME_PAGE = 7000;
    private static final int TIME_SERVICE = 6000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final AtomicBoolean SYNCING = new AtomicBoolean(false);
    private static final List<Callback> PENDING_CALLBACKS = new CopyOnWriteArrayList<>();
    private static final Object MANIFEST_LOCK = new Object();

    private static WeakReference<Activity> currentActivity = new WeakReference<>(null);
    private static volatile boolean lifecycleRegistered = false;
    private static volatile long lastAutoSyncAt = 0L;

    private static final LruCache<String, Bitmap> BOOKMARK_MEM_CACHE = new LruCache<>(48);
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> BOOKMARK_ATTEMPTS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger AUTO_RETRY_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile boolean bookmarkLoaderHooked = false;

    public interface Callback {
        void onFinished(int success, int total);
    }

    private FaviconHelper() {}

    /** 在 Hook 初始化阶段调用：注册生命周期回调，开启开关时后台补全缺失图标。 */
    public static void init(final Context ctx, ClassLoader cl) {
        try {
            // LSPatch 在 Application.attach 阶段 getApplicationContext() 可能返回 null，
            // 此时直接用传入的 base/application Context，否则后续 PrefsUtils 会跳过初始化逻辑。
            Context app = ctx.getApplicationContext();
            if (app == null) app = ctx;
            final Context initCtx = app;
            registerLifecycle(initCtx);
            AUTO_RETRY_COUNT.set(0);
            hookBookmarkIconLoader(cl);
            if (PrefsUtils.getPrefBoolean(initCtx, KEY_ENABLE, false)) {
                ensureHomeStyle(initCtx);
                MAIN.postDelayed(
                        new Runnable() {
                            @Override
                            public void run() {
                                syncAll(initCtx, null, false);
                            }
                        },
                        1500);
            }
        } catch (Throwable t) {
            Log.w(TAG, "init skipped", t);
        }
    }

    /**
     * Via 书签页通过图标缓存类读取 favicons/<md5(host)>：
     * Via 7.7.0 为 cz0.l(Context, host)，旧版本为 z31.d(Context, host)。
     * 外部缓存可能被系统或 Via 清理，这里兜底从模块私有缓存返回图标；
     * 若仍缺失则在后台抓取并按该约定落盘，随后刷新书签列表。
     */
    private static void hookBookmarkIconLoader(final ClassLoader cl) {
        if (bookmarkLoaderHooked) return;
        synchronized (FaviconHelper.class) {
            if (bookmarkLoaderHooked) return;
            if (hookBookmarkLoader(cl, "cz0", "l") || hookBookmarkLoader(cl, "z31", "d")) {
                bookmarkLoaderHooked = true;
            }
        }
    }

    private static boolean hookBookmarkLoader(
            final ClassLoader cl, final String className, final String methodName) {
        try {
            XposedHelpers.findAndHookMethod(
                    className,
                    cl,
                    methodName,
                    Context.class,
                    String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Context c = (Context) param.args[0];
                                if (c == null
                                        || !PrefsUtils.getPrefBoolean(c, KEY_ENABLE, false)) {
                                    return;
                                }
                                if (param.getResult() != null) return;
                                final String host = normalizeHostArg((String) param.args[1]);
                                if (host.isEmpty()) return;
                                final String key = md5Hex(host);
                                final File pf =
                                        new File(privateBookmarkDir(c), privateBookmarkKey(host));
                                Bitmap cached = BOOKMARK_MEM_CACHE.get(key);
                                if (cached == null || cached.isRecycled()) {
                                    if (isValidFile(pf)) cached = decodeFile(pf);
                                    if (cached != null) BOOKMARK_MEM_CACHE.put(key, cached);
                                }
                                if (cached != null) {
                                    param.setResult(cached);
                                    return;
                                }
                                // 缺失图标：后台抓取一次（同一 host 5 分钟内不重复触发）
                                long now = System.currentTimeMillis();
                                Long last = BOOKMARK_ATTEMPTS.get(key);
                                if (last != null && now - last < 5 * 60 * 1000L) return;
                                BOOKMARK_ATTEMPTS.put(key, now);
                                final Context app = c.getApplicationContext();
                                EXECUTOR.execute(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                try {
                                                    Site s = new Site(
                                                            host, host.toLowerCase(Locale.ROOT));
                                                    s.urls.add("https://" + host + "/");
                                                    boolean ok = processSite(app, s);
                                                    if (ok) {
                                                        BOOKMARK_MEM_CACHE.remove(key);
                                                        clearViaIconCache(app);
                                                        MAIN.post(
                                                                new Runnable() {
                                                                    @Override
                                                                    public void run() {
                                                                        refreshBookmarkLists(
                                                                                currentActivity
                                                                                        .get());
                                                                    }
                                                                });
                                                    }
                                                } catch (Throwable ignored) {
                                                }
                                            }
                                        });
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            Log.w(TAG, "bookmark loader hooked: " + className + "." + methodName);
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "bookmark loader skip " + className + "." + methodName + ": " + t);
            return false;
        }
    }

    private static String normalizeHostArg(String raw) {
        if (raw == null) return "";
        raw = raw.trim();
        if (raw.isEmpty()) return "";
        String host =
                raw.contains("://") || raw.contains("/") ? extractHost(raw) : raw;
        return stripPort(host).toLowerCase(Locale.ROOT);
    }

    /** 主页 HTML 每次生成时触发：若开关开启且距离上次同步较久，后台补全新站点图标。 */
    public static void onHomepageHtml(Context ctx) {
        try {
            final Context app = ctx.getApplicationContext();
            if (!PrefsUtils.getPrefBoolean(app, KEY_ENABLE, false)) return;
            long now = System.currentTimeMillis();
            if (now - lastAutoSyncAt < 60_000L) return;
            lastAutoSyncAt = now;
            EXECUTOR.execute(
                    new Runnable() {
                        @Override
                        public void run() {
                            syncAll(app, null, false);
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    /** 外观设置页开关回调。 */
    public static void onToggleFromUi(final Context ctx, final boolean enabled) {
        final Context app = ctx.getApplicationContext();
        PrefsUtils.putPrefBoolean(app, KEY_ENABLE, enabled);
        AUTO_RETRY_COUNT.set(0);
        if (!enabled) {
            EXECUTOR.execute(
                    new Runnable() {
                        @Override
                        public void run() {
                            removeGeneratedIcons(app);
                            removePrivateBookmarkIcons(app);
                            BOOKMARK_MEM_CACHE.evictAll();
                            BOOKMARK_ATTEMPTS.clear();
                            clearViaIconCache(app);
                            MAIN.post(
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            refreshBookmarkLists(currentActivity.get());
                                        }
                                    });
                        }
                    });
            return;
        }
        ToastUtils.showToast(ctx, LocalizedStringProvider.getInstance().get(ctx, "favicon_syncing"));
        syncAll(
                app,
                new Callback() {
                    @Override
                    public void onFinished(final int success, final int total) {
                        MAIN.post(
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        String msg =
                                                LocalizedStringProvider.getInstance()
                                                        .get(app, "favicon_done")
                                                        .replace("{ok}", String.valueOf(success))
                                                        .replace("{total}", String.valueOf(total));
                                        ToastUtils.showToast(app, msg);
                                    }
                                });
                    }
                },
                true);
    }

    private static void registerLifecycle(final Context app) {
        if (lifecycleRegistered) return;
        synchronized (FaviconHelper.class) {
            if (lifecycleRegistered) return;
            lifecycleRegistered = true;
            if (!(app instanceof Application)) return;
            ((Application) app)
                    .registerActivityLifecycleCallbacks(
                            new Application.ActivityLifecycleCallbacks() {
                                @Override
                                public void onActivityCreated(Activity a, Bundle b) {}

                                @Override
                                public void onActivityStarted(Activity a) {}

                                @Override
                                public void onActivityResumed(final Activity a) {
                                    currentActivity = new WeakReference<>(a);
                                    MAIN.postDelayed(
                                            new Runnable() {
                                                @Override
                                                public void run() {
                                                    refreshBookmarkLists(a);
                                                }
                                            },
                                            350);
                                }

                                @Override
                                public void onActivityPaused(Activity a) {}

                                @Override
                                public void onActivityStopped(Activity a) {}

                                @Override
                                public void onActivitySaveInstanceState(Activity a, Bundle b) {}

                                @Override
                                public void onActivityDestroyed(Activity a) {
                                    Activity cur = currentActivity.get();
                                    if (cur == a) currentActivity = new WeakReference<>(null);
                                }
                            });
        }
    }

    private static void syncAll(Context app, Callback cb, boolean fromUi) {
        if (cb != null) PENDING_CALLBACKS.add(cb);
        if (!SYNCING.compareAndSet(false, true)) return;

        final Context ctx = app.getApplicationContext();
        EXECUTOR.execute(
                new Runnable() {
                    @Override
                    public void run() {
                        int total = 0;
                        int success = 0;
                        try {
                            Map<String, Site> sites = collectSites(ctx);
                            total = sites.size();
                            if (!sites.isEmpty()) {
                                List<Site> pending = new ArrayList<>(sites.values());
                                for (int round = 0; round < 2 && !pending.isEmpty(); round++) {
                                    if (round > 0) {
                                        try {
                                            Thread.sleep(900);
                                        } catch (InterruptedException ignored) {
                                        }
                                    }
                                    List<Future<Boolean>> futures = new ArrayList<>();
                                    for (final Site site : pending) {
                                        futures.add(
                                                EXECUTOR.submit(
                                                        new java.util.concurrent.Callable<Boolean>() {
                                                            @Override
                                                            public Boolean call() {
                                                                return processSite(ctx, site);
                                                            }
                                                        }));
                                    }
                                    List<Site> retry = new ArrayList<>();
                                    for (int i = 0; i < futures.size(); i++) {
                                        boolean ok = false;
                                        try {
                                            ok = Boolean.TRUE.equals(futures.get(i).get());
                                        } catch (Throwable ignored) {
                                        }
                                        if (ok) success++;
                                        else retry.add(pending.get(i));
                                    }
                                    pending = retry;
                                }
                                clearViaIconCache(ctx);
                                MAIN.post(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                refreshBookmarkLists(currentActivity.get());
                                            }
                                        });
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "sync failed", t);
                        } finally {
                            SYNCING.set(false);
                            if (total > 0
                                    && success < total
                                    && PrefsUtils.getPrefBoolean(ctx, KEY_ENABLE, false)
                                    && AUTO_RETRY_COUNT.getAndIncrement() < 2) {
                                MAIN.postDelayed(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                syncAll(ctx, null, false);
                                            }
                                        },
                                        20000);
                            }
                            final int ok = success;
                            final int count = total;
                            List<Callback> callbacks = new ArrayList<>(PENDING_CALLBACKS);
                            PENDING_CALLBACKS.clear();
                            if (!callbacks.isEmpty()) {
                                MAIN.post(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                for (Callback c : callbacks) {
                                                    try {
                                                        c.onFinished(ok, count);
                                                    } catch (Throwable ignored) {
                                                    }
                                                }
                                            }
                                        });
                            }
                        }
                    }
                });
    }

    // ------------------------------------------------------------------
    // 收集 Via 数据库中的书签 / 主页快捷方式 URL
    // ------------------------------------------------------------------

    private static final class Site {
        final String host; // Uri.getHost() 结果（用于网络请求）
        final String bookmarkKey; // Via 书签 z31.d 使用的 host（不含端口）
        final String homeHost; // 主页 icon 文件名（与 Via em3.r 一致，小写）
        final List<String> urls = new ArrayList<>();

        Site(String host, String homeHost) {
            this.host = host;
            this.bookmarkKey = stripPort(host);
            this.homeHost =
                    !TextUtils.isEmpty(homeHost)
                            ? homeHost
                            : stripPort(host).toLowerCase(Locale.ROOT);
        }
    }

    private static String stripPort(String host) {
        if (host == null) return "";
        int idx = host.lastIndexOf(':');
        if (idx > 0 && host.indexOf(':') == idx) {
            String p = host.substring(idx + 1);
            if (!p.isEmpty()) {
                boolean digits = true;
                for (int i = 0; i < p.length(); i++) {
                    if (!Character.isDigit(p.charAt(i))) {
                        digits = false;
                        break;
                    }
                }
                if (digits) return host.substring(0, idx);
            }
        }
        return host;
    }

    /** 与 Via em3.r 一致的图标文件名（不含 .png）。 */
    private static String viaHomeKey(String url) {
        if (url == null || url.isEmpty()) return "untitled";
        int idx = url.indexOf("://");
        if (idx >= 0) {
            int start = idx + 3;
            int end = url.indexOf('/', start);
            if (end < 0) end = url.indexOf('?', start);
            if (end < 0) end = url.length();
            if (end > start) return url.substring(start, end).toLowerCase(Locale.ROOT);
        }
        return md5Hex(url.toLowerCase(Locale.ROOT));
    }

    private static Map<String, Site> collectSites(Context ctx) {
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        SQLiteDatabase db = null;
        try {
            File dbFile = ctx.getDatabasePath("via");
            if (dbFile == null || !dbFile.exists()) {
                dbFile = new File("/data/data/" + ctx.getPackageName() + "/databases/via");
            }
            if (dbFile.exists()) {
                db =
                        SQLiteDatabase.openDatabase(
                                dbFile.getPath(),
                                null,
                                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
                queryColumn(db, "favorites", "f_url", urls);
                queryColumn(db, "bookmark_items", "url", urls);
                queryColumn(db, "bookmarks", "url", urls);
            }
        } catch (Throwable t) {
            Log.w(TAG, "read via db skipped: " + t);
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }

        Map<String, Site> sites = new LinkedHashMap<>();
        for (String raw : urls) {
            String url = normalizeUrl(raw);
            if (url == null) continue;
            String host = extractHost(url);
            if (host.isEmpty()) continue;
            String key = stripPort(host);
            Site s = sites.get(key);
            if (s == null) {
                s = new Site(host, viaHomeKey(url));
                sites.put(key, s);
            }
            if (s.urls.size() < 3) s.urls.add(url);
        }
        return sites;
    }

    private static void queryColumn(
            SQLiteDatabase db, String table, String column, Set<String> out) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT " + column + " FROM " + table, null);
            while (c.moveToNext()) {
                String v = c.getString(0);
                if (!TextUtils.isEmpty(v)) out.add(v);
            }
        } catch (Throwable ignored) {
            // 旧版数据库可能没有对应表/字段
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String normalizeUrl(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.isEmpty()) return null;
        if (s.startsWith("//")) s = "https:" + s;
        String lower = s.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null;
        return s;
    }

    /** 与 Via 的 a41.c / em3.r 一致：取协议之后、首个 '/' 或 '?' 之前的主机部分。 */
    private static String extractHost(String url) {
        try {
            Uri uri = Uri.parse(url);
            String h = uri.getHost();
            if (!TextUtils.isEmpty(h)) {
                // 保留端口（如存在），Via 的 host 提取包含端口
                int port = uri.getPort();
                if (port > 0) return h + ":" + port;
                return h;
            }
        } catch (Throwable ignored) {
        }
        int idx = url.indexOf("://");
        int start = idx >= 0 ? idx + 3 : url.indexOf(':') + 1;
        int end = url.indexOf('/', start);
        if (end < 0) end = url.indexOf('?', start);
        if (end < 0) end = url.length();
        return start >= 0 && end > start ? url.substring(start, end) : "";
    }

    // ------------------------------------------------------------------
    // 单站点处理与缓存落盘
    // ------------------------------------------------------------------

    private static boolean processSite(Context ctx, Site site) {
        try {
            File homeFile = new File(homeIconDir(ctx), site.homeHost + ".png");
            File privFile = new File(privateBookmarkDir(ctx), privateBookmarkKey(site.bookmarkKey));
            boolean homeOk = isValidFile(homeFile);
            boolean favOk = isValidFile(privFile);
            if (homeOk && favOk) return true;

            Bitmap src = fetchIconForSite(site);
            Bitmap fallback = null;
            if (src == null) {
                if (homeOk) fallback = decodeFile(homeFile);
                else if (favOk) fallback = decodeFile(privFile);
                src = fallback;
            }
            if (src == null) return false;

            boolean wrote = false;
            if (!homeOk) {
                Bitmap hb = makeHomeIcon(src);
                if (hb != null && savePng(homeFile, hb)) {
                    recordGenerated(ctx, homeFile);
                    wrote = true;
                }
                if (hb != null && hb != src) hb.recycle();
            }
            if (!favOk) {
                Bitmap fb = makeFavicon(src, ctx);
                if (fb != null && savePng(privFile, fb)) wrote = true;
                if (fb != null && fb != src) fb.recycle();
            }
            return wrote || isValidFile(homeFile) || isValidFile(privFile);
        } catch (Throwable t) {
            Log.w(TAG, "site failed " + site.host + ": " + t);
            return false;
        }
    }

    private static String privateBookmarkKey(String host) {
        return md5Hex(host) + "_v4";
    }

    private static File privateBookmarkDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), MANIFEST_DIR + "/" + BOOKMARK_CACHE_DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static void removePrivateBookmarkIcons(Context ctx) {
        try {
            File dir = new File(ctx.getFilesDir(), MANIFEST_DIR + "/" + BOOKMARK_CACHE_DIR);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    try {
                        if (f.isFile()) f.delete();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static File homeIconDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "icon");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static File faviconDir(Context ctx) {
        File dir = ctx.getExternalFilesDir("favicons");
        if (dir == null) dir = new File(ctx.getFilesDir(), "favicons");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static boolean isValidFile(File f) {
        return f != null && f.exists() && f.isFile() && f.length() > 0;
    }

    private static Bitmap decodeFile(File f) {
        try {
            return BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap makeHomeIcon(Bitmap src) {
        int bg = chooseHomeBackground(src);
        // 主页 .overlay 为 45dp 圆角 13px 的圆角矩形；图标本身留 16% 内边距并烘焙 27% 圆角，
        // 内边距大于圆角对角内缩量，避免 logo 被圆角裁切，同时不露出底层 .title 色块。
        return makeSquare(src, 144, bg, 0.16f, Math.round(144 * 0.27f));
    }

    private static Bitmap makeFavicon(Bitmap src, Context ctx) {
        float d = ctx.getResources().getDisplayMetrics().density;
        int size = Math.max(36, Math.round(24f * d));
        // 书签页背景可能为浅色或深色：按图标亮度铺白底/深底，避免白色图标在浅色页不可见
        int bg = chooseHomeBackground(src);
        return makeSquare(src, size, bg, 0.12f, Math.round(size * 0.24f));
    }

    /**
     * 默认铺白底；只有“透明底 + 浅色主体”的白色 logo 才铺深底，其余保持白底，
     * 避免带深色描边/深色背景的彩色 logo 被误判成白 logo 而出现黑边。
     */
    private static int chooseHomeBackground(Bitmap src) {
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            int stepX = Math.max(1, w / 16);
            int stepY = Math.max(1, h / 16);
            int total = 0, light = 0, dark = 0, transparent = 0;
            for (int y = 0; y < h; y += stepY) {
                for (int x = 0; x < w; x += stepX) {
                    int p = src.getPixel(x, y);
                    total++;
                    int a = Color.alpha(p);
                    if (a < 40) {
                        transparent++;
                    } else if (a > 160) {
                        int lum =
                                (Color.red(p) * 299
                                                + Color.green(p) * 587
                                                + Color.blue(p) * 114)
                                        / 1000;
                        if (lum > 215) light++;
                        else if (lum < 100) dark++;
                    }
                }
            }
            if (total > 0
                    && transparent * 100L / total > 18
                    && light > dark * 2
                    && light * 100L / total > 12) {
                return 0xFF202124;
            }
        } catch (Throwable ignored) {
        }
        return 0xFFFFFFFF;
    }

    /**
     * 主页图标样式升级（2.6.26）：旧版主页 PNG 为 6% 内边距、无圆角，logo 会被 Via 的
     * 13px 圆角裁切；删除旧清单内的主页图标，由随后 syncAll 用新样式重新生成。
     */
    private static void ensureHomeStyle(Context ctx) {
        try {
            File dir = new File(ctx.getFilesDir(), MANIFEST_DIR);
            File marker = new File(dir, "home_style_v2.flag");
            if (marker.exists()) return;
            File homeDir = homeIconDir(ctx);
            File[] homeFiles = homeDir.listFiles();
            if (homeFiles != null) {
                for (File f : homeFiles) {
                    if (f.getName().endsWith(".png")) {
                        try {
                            reframeLegacyHomeIcon(f);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            // 旧版书签私有缓存（无版本后缀或 _v3）一并清理
            File pdir = privateBookmarkDir(ctx);
            File[] old = pdir.listFiles();
            if (old != null) {
                for (File f : old) {
                    String n = f.getName();
                    if (!n.endsWith("_v4")) {
                        try {
                            f.delete();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            try {
                dir.mkdirs();
                marker.createNewFile();
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureHomeStyle skipped: " + t);
        }
    }

    /** 把旧版 6% 内边距/无圆角的主页图标离线重排为新版 16% 内边距 + 27% 圆角，避免升级瞬间图标缺失。 */
    private static void reframeLegacyHomeIcon(File f) {
        Bitmap old = decodeFile(f);
        if (old == null) return;
        try {
            int w = old.getWidth();
            int h = old.getHeight();
            if (w < 96 || h < 96) return;
            int pad = Math.round(w * 0.06f);
            int cw = w - pad * 2;
            int ch = h - pad * 2;
            if (cw <= 0 || ch <= 0) return;
            Bitmap inner = Bitmap.createBitmap(old, pad, pad, cw, ch);
            Bitmap fresh = makeHomeIcon(inner);
            if (fresh != null) savePng(f, fresh);
            if (fresh != null && fresh != inner) fresh.recycle();
            if (inner != old) inner.recycle();
        } catch (Throwable ignored) {
        } finally {
            old.recycle();
        }
    }

    private static Bitmap makeSquare(
            Bitmap src, int size, int bgColor, float paddingFrac, int radiusPx) {
        try {
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            int layer = c.saveLayer(0, 0, size, size, null);
            if (bgColor != 0) c.drawColor(bgColor);
            float pad = size * paddingFrac;
            float avail = size - pad * 2f;
            float scale =
                    Math.min(avail / Math.max(1, src.getWidth()), avail / Math.max(1, src.getHeight()));
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            m.postTranslate(
                    (size - src.getWidth() * scale) / 2f,
                    (size - src.getHeight() * scale) / 2f);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(src, m, p);
            if (radiusPx > 0) {
                // DST_IN：用白色圆角矩形作为 alpha 蒙版裁剪已绘制内容（SRC_IN 会被白色覆盖成纯白块）
                Paint mask = new Paint(Paint.ANTI_ALIAS_FLAG);
                mask.setColor(Color.WHITE);
                mask.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
                c.drawRoundRect(new RectF(0, 0, size, size), radiusPx, radiusPx, mask);
            }
            c.restoreToCount(layer);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean savePng(File file, Bitmap bitmap) {
        FileOutputStream fos = null;
        File tmp = null;
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            tmp = new File(dir, file.getName() + ".bvtmp");
            fos = new FileOutputStream(tmp);
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) return false;
            fos.flush();
            fos.close();
            fos = null;
            if (file.exists()) file.delete();
            return tmp.renameTo(file);
        } catch (Throwable t) {
            Log.w(TAG, "save png failed " + file + ": " + t);
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
            if (tmp != null && tmp.exists() && (!file.exists() || tmp.length() > 0)) {
                // 重命名成功后 tmp 已不存在；仅在失败残留时清理
                if (tmp.exists()) tmp.delete();
            }
        }
    }

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(s.hashCode());
        }
    }

    // ------------------------------------------------------------------
    // 缓存归属清单：关闭开关时只删除模块自己生成的图标
    // ------------------------------------------------------------------

    private static File manifestFile(Context ctx) {
        File dir = new File(ctx.getFilesDir(), MANIFEST_DIR);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, MANIFEST_NAME);
    }

    private static void recordGenerated(Context ctx, File f) {
        synchronized (MANIFEST_LOCK) {
            try {
                File mf = manifestFile(ctx);
                String path = f.getAbsolutePath();
                Set<String> lines = readManifest(mf);
                if (lines.add(path)) writeManifest(mf, lines);
            } catch (Throwable ignored) {
            }
        }
    }

    private static Set<String> readManifest(File mf) {
        Set<String> set = new LinkedHashSet<>();
        FileInputStream fis = null;
        try {
            if (mf.exists()) {
                fis = new FileInputStream(mf);
                byte[] data = readAll(fis, 128 * 1024);
                String text = new String(data, StandardCharsets.UTF_8);
                for (String line : text.split("\\r?\\n")) {
                    line = line.trim();
                    if (!line.isEmpty()) set.add(line);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return set;
    }

    private static void writeManifest(File mf, Set<String> lines) {
        FileOutputStream fos = null;
        try {
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append('\n');
            fos = new FileOutputStream(mf, false);
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void removeGeneratedIcons(Context ctx) {
        synchronized (MANIFEST_LOCK) {
            try {
                File mf = manifestFile(ctx);
                Set<String> lines = readManifest(mf);
                for (String path : lines) {
                    try {
                        File f = new File(path);
                        if (f.exists() && f.isFile()) f.delete();
                    } catch (Throwable ignored) {
                    }
                }
                if (mf.exists()) mf.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void clearViaIconCache(Context ctx) {
        try {
            Class<?> cls = Class.forName("cz0", false, ctx.getClassLoader());
            Object inst = cls.getMethod("i").invoke(null);
            cls.getMethod("h").invoke(inst);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> cls = Class.forName("z31", false, ctx.getClassLoader());
            Object inst = cls.getMethod("c").invoke(null);
            cls.getMethod("a").invoke(inst);
        } catch (Throwable ignored) {
            // 其他 Via 版本类名不同：缓存会随进程重启自然失效
        }
    }

    // ------------------------------------------------------------------
    // 书签页列表刷新
    // ------------------------------------------------------------------

    private static void refreshBookmarkLists(Activity act) {
        if (act == null || act.isFinishing()) return;
        try {
            View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
            if (decor != null) refreshRecyclerViews(decor);
        } catch (Throwable ignored) {
        }
    }

    private static void refreshRecyclerViews(View v) {
        if (v == null) return;
        try {
            String cn = v.getClass().getName();
            if (cn.equals("androidx.recyclerview.widget.RecyclerView")
                    || cn.endsWith(".RecyclerView")) {
                Object adapter = invokeNoArg(v, "getAdapter");
                if (adapter != null) {
                    try {
                        adapter.getClass().getMethod("notifyDataSetChanged").invoke(adapter);
                    } catch (Throwable ignored) {
                    }
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) refreshRecyclerViews(g.getChildAt(i));
        }
    }

    private static Object invokeNoArg(Object target, String method) {
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 网站图标下载
    // ------------------------------------------------------------------

    private static Bitmap fetchIconForSite(Site site) {
        Set<String> tried = new LinkedHashSet<>();
        String host = site.host;
        boolean local = isLocalHost(stripPort(host));

        // 1. 站点根部 /favicon.ico；小于 48px 的低清图标先保留，继续寻找更高清的 apple-touch-icon
        Bitmap b = tryUrl(tried, "https://" + host + "/favicon.ico", TIME_FAVICON, MAX_IMAGE_BYTES, true);
        Bitmap small = (b != null && Math.max(b.getWidth(), b.getHeight()) < 48) ? b : null;
        if (b != null && small == null) return b;
        b = tryUrl(tried, "http://" + host + "/favicon.ico", TIME_FAVICON, MAX_IMAGE_BYTES, true);
        if (b != null) {
            if (Math.max(b.getWidth(), b.getHeight()) < 48) {
                if (small == null) small = b;
            } else {
                return b;
            }
        }

        // 2. 解析页面 <link rel="icon"> 或 apple-touch-icon（含网站根路径兜底）
        List<String> pages = new ArrayList<>(site.urls);
        String root = "https://" + host + "/";
        if (!pages.contains(root)) pages.add(root);
        for (String pageUrl : pages) {
            Page pg = fetchPage(pageUrl);
            if (pg == null || pg.body == null) continue;
            if (!looksLikeHtml(pg)) continue;
            List<String> links = parseIconLinks(pg.body, pg.finalUrl);
            for (String link : links) {
                b = tryUrl(tried, link, TIME_FAVICON, MAX_IMAGE_BYTES, true);
                if (b != null) return b;
            }
        }

        // 3. www / 裸域 互换重试
        String alt = null;
        if (host.startsWith("www.")) alt = host.substring(4);
        else if (!host.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+(:\\d+)?$")) alt = "www." + host;
        if (alt != null && !alt.isEmpty()) {
            b = tryUrl(tried, "https://" + alt + "/favicon.ico", TIME_FAVICON, MAX_IMAGE_BYTES, true);
            if (b != null) return b;
            b = tryUrl(tried, "http://" + alt + "/favicon.ico", TIME_FAVICON, MAX_IMAGE_BYTES, true);
            if (b != null) return b;
        }

        // GitHub Pages 站点没有 favicon 时，用仓库主人的 GitHub 头像作为站点图标
        if (host.toLowerCase(Locale.ROOT).endsWith(".github.io")) {
            String owner = host.substring(0, host.length() - ".github.io".length());
            int dot = owner.indexOf('.');
            if (dot > 0) owner = owner.substring(0, dot);
            if (!owner.isEmpty()) {
                b = tryUrl(tried, "https://github.com/" + Uri.encode(owner) + ".png?size=128", TIME_SERVICE, MAX_IMAGE_BYTES, true);
                if (b != null) return b;
            }
        }
        if (small != null) return small;

        if (!local) {
            // 4. 可直连的第三方图标服务兜底（先 icon.horse，再公共 favicon 服务）
            String enc = Uri.encode(host);
            b =
                    tryUrl(
                            tried,
                            "https://icon.horse/icon/" + enc + "?fallback=404",
                            TIME_SERVICE,
                            MAX_IMAGE_BYTES,
                            true);
            if (b != null) return b;
            b =
                    tryUrl(
                            tried,
                            "https://icons.duckduckgo.com/ip3/" + enc + ".ico",
                            TIME_SERVICE,
                            MAX_IMAGE_BYTES,
                            true);
            if (b != null) return b;
            b =
                    tryUrl(
                            tried,
                            "https://www.google.com/s2/favicons?domain=" + enc + "&sz=128",
                            TIME_SERVICE,
                            MAX_IMAGE_BYTES,
                            true);
            if (b != null) return b;
        }
        return null;
    }

    private static boolean isLocalHost(String host) {
        if (host == null || host.isEmpty()) return true;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.endsWith(".local") || h.startsWith("127.")) return true;
        return h.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$");
    }

    private static Bitmap tryUrl(
            Set<String> tried, String url, int timeout, int maxBytes, boolean expectImage) {
        if (url == null || !tried.add(url)) return null;
        try {
            HttpResult r = httpGet(url, timeout, maxBytes);
            if (r == null) return null;
            if (expectImage) {
                Bitmap b = decodeIconBytes(r.body);
                if (isUsableIcon(b)) return b;
                // 个别站点根路径直接返回 SVG/HTML，忽略
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isUsableIcon(Bitmap b) {
        if (b == null || b.isRecycled()) return false;
        int w = b.getWidth();
        int h = b.getHeight();
        if (w < 8 || h < 8) return false;
        float ratio = w / (float) h;
        return ratio <= 4f && ratio >= 0.25f;
    }

    /** 解码 PNG/JPG/WebP/GIF/BMP 以及 ICO 容器（优先 PNG 帧，其次 BMP-in-ICO）。 */
    private static Bitmap decodeIconBytes(byte[] data) {
        if (data == null || data.length < 8) return null;
        Bitmap b = decodeImage(data, 256);
        if (isUsableIcon(b)) return b;

        // ICO: reserved=0, type=1, count=u16 at 4
        if (data.length >= 6
                && data[0] == 0
                && data[1] == 0
                && data[2] == 1
                && data[3] == 0) {
            int count = (data[4] & 0xff) | ((data[5] & 0xff) << 8);
            if (count <= 0 || count > 64) return null;
            List<int[]> entries = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int off = 6 + i * 16;
                if (off + 16 > data.length) break;
                int w = data[off] & 0xff;
                if (w == 0) w = 256;
                int h = data[off + 1] & 0xff;
                if (h == 0) h = 256;
                int bpp = (data[off + 6] & 0xff) | ((data[off + 7] & 0xff) << 8);
                int len = le32(data, off + 8);
                int imgOff = le32(data, off + 12);
                if (len <= 0 || imgOff < 0 || imgOff + len > data.length) continue;
                int score = w * h * (bpp >= 32 ? 10 : bpp >= 24 ? 8 : 1);
                entries.add(new int[] {score, imgOff, len});
            }
            Collections.sort(
                    entries,
                    new Comparator<int[]>() {
                        @Override
                        public int compare(int[] a, int[] b) {
                            return Integer.compare(b[0], a[0]);
                        }
                    });
            for (int[] e : entries) {
                byte[] entry = new byte[e[2]];
                System.arraycopy(data, e[1], entry, 0, e[2]);
                Bitmap ib = decodeImage(entry, 256);
                if (isUsableIcon(ib)) return ib;
                byte[] bmp = icoEntryToBmp(entry);
                if (bmp != null) {
                    ib = decodeImage(bmp, 256);
                    if (isUsableIcon(ib)) return ib;
                }
            }
        }
        return null;
    }

    private static Bitmap decodeImage(byte[] data, int maxDim) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int max = Math.max(bounds.outWidth, bounds.outHeight);
            int sample = 1;
            while (max / sample > maxDim) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] icoEntryToBmp(byte[] entry) {
        if (entry == null || entry.length < 40) return null;
        try {
            int hdrSize = le32(entry, 0);
            if (hdrSize < 40 || hdrSize > entry.length) return null;
            int width = le32(entry, 4);
            int height = le32(entry, 8);
            if (width <= 0 || height <= 0 || height > 1024) return null;
            int bpp = (entry[14] & 0xff) | ((entry[15] & 0xff) << 8);
            int clrUsed = le32(entry, 32);
            int palette =
                    (bpp <= 8)
                            ? ((clrUsed != 0 ? clrUsed : (1 << Math.max(1, bpp))) * 4)
                            : 0;
            byte[] dib = entry.clone();
            putLe32(dib, 8, height / 2); // ICO 中高度含 AND 掩码，为实际高度的两倍
            int offBits = 14 + hdrSize + palette;
            byte[] bmp = new byte[14 + dib.length];
            bmp[0] = 'B';
            bmp[1] = 'M';
            putLe32(bmp, 2, bmp.length);
            putLe32(bmp, 10, offBits);
            System.arraycopy(dib, 0, bmp, 14, dib.length);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int le32(byte[] d, int off) {
        if (off < 0 || off + 4 > d.length) return 0;
        return (d[off] & 0xff)
                | ((d[off + 1] & 0xff) << 8)
                | ((d[off + 2] & 0xff) << 16)
                | ((d[off + 3] & 0xff) << 24);
    }

    private static void putLe32(byte[] d, int off, int v) {
        if (off < 0 || off + 4 > d.length) return;
        d[off] = (byte) (v & 0xff);
        d[off + 1] = (byte) ((v >> 8) & 0xff);
        d[off + 2] = (byte) ((v >> 16) & 0xff);
        d[off + 3] = (byte) ((v >> 24) & 0xff);
    }

    // ------------------------------------------------------------------
    // HTTP / HTML
    // ------------------------------------------------------------------

    private static final class HttpResult {
        byte[] body;
        String finalUrl;
        String contentType;
    }

    private static final class Page {
        byte[] body;
        String finalUrl;
        String contentType;

        Page(HttpResult r) {
            body = r.body;
            finalUrl = r.finalUrl;
            contentType = r.contentType;
        }
    }

    private static Page fetchPage(String url) {
        try {
            HttpResult r = httpGet(url, TIME_PAGE, MAX_PAGE_BYTES);
            return r == null ? null : new Page(r);
        } catch (Throwable t) {
            return null;
        }
    }

    private static HttpResult httpGet(String url, int timeoutMs, int maxBytes) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL u = new URL(url);
            String proto = u.getProtocol().toLowerCase(Locale.ROOT);
            if (!proto.equals("http") && !proto.equals("https")) return null;
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty(
                    "Accept",
                    "text/html,application/xhtml+xml,image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            String ct = conn.getContentType();
            in = conn.getInputStream();
            byte[] body = readAll(in, maxBytes);
            if (body == null || body.length == 0) return null;
            HttpResult r = new HttpResult();
            r.body = body;
            r.finalUrl = conn.getURL().toString();
            r.contentType = ct;
            return r;
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) {
                bos.write(buf, 0, Math.max(0, n - (total - maxBytes)));
                break;
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static boolean looksLikeHtml(Page p) {
        String ct = p.contentType == null ? "" : p.contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("html") || ct.contains("text/plain")) return true;
        if (ct.contains("image/") || ct.contains("javascript") || ct.contains("json")) return false;
        byte[] b = p.body;
        for (int i = 0; i < Math.min(b.length, 256); i++) {
            char c = (char) (b[i] & 0xff);
            if (c == '<') return true;
            if (!Character.isWhitespace(c) && c != '\uFEFF') return false;
        }
        return false;
    }

    private static final Pattern LINK_TAG =
            Pattern.compile("<link\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_REL =
            Pattern.compile("\\brel\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_HREF =
            Pattern.compile("\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_SIZES =
            Pattern.compile("\\bsizes\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);

    private static List<String> parseIconLinks(byte[] body, String baseUrl) {
        List<LinkCandidate> cands = new ArrayList<>();
        try {
            int len = Math.min(body.length, 300 * 1024);
            String html = new String(body, 0, len, StandardCharsets.UTF_8);
            Matcher lm = LINK_TAG.matcher(html);
            while (lm.find()) {
                String tag = lm.group();
                String rel = attr(ATTR_REL, tag);
                if (rel == null) continue;
                String relLower = rel.toLowerCase(Locale.ROOT);
                boolean isTouch = relLower.contains("apple-touch-icon")
                        || relLower.contains("apple-touch-icon-precomposed");
                if (!relLower.contains("icon") || relLower.contains("mask-icon")) continue;
                String href = attr(ATTR_HREF, tag);
                if (href == null) continue;
                href = href.trim().replace("&amp;", "&");
                if (href.isEmpty()) continue;
                if (href.startsWith("data:")) continue;
                String abs = resolveUrl(baseUrl, href);
                if (abs == null) continue;
                String lowerAbs = abs.toLowerCase(Locale.ROOT);
                if (lowerAbs.startsWith("http://") || lowerAbs.startsWith("https://")) {
                    if (lowerAbs.endsWith(".svg") || lowerAbs.contains(".svg?")) continue;
                } else {
                    continue;
                }
                int score = isTouch ? 40 : 10;
                String sizes = attr(ATTR_SIZES, tag);
                if (sizes != null) {
                    Matcher sm = Pattern.compile("(\\d+)x(\\d+)").matcher(sizes);
                    int max = 0;
                    while (sm.find()) {
                        try {
                            max = Math.max(max, Integer.parseInt(sm.group(1)));
                        } catch (Throwable ignored) {
                        }
                    }
                    score += Math.min(30, max / 8);
                }
                if (lowerAbs.endsWith(".ico")) score += 8;
                cands.add(new LinkCandidate(abs, score));
            }
        } catch (Throwable ignored) {
        }
        Collections.sort(
                cands,
                new Comparator<LinkCandidate>() {
                    @Override
                    public int compare(LinkCandidate a, LinkCandidate b) {
                        return Integer.compare(b.score, a.score);
                    }
                });
        List<String> out = new ArrayList<>();
        for (LinkCandidate c : cands) {
            if (!out.contains(c.url)) out.add(c.url);
            if (out.size() >= 6) break;
        }
        return out;
    }

    private static final class LinkCandidate {
        final String url;
        final int score;

        LinkCandidate(String url, int score) {
            this.url = url;
            this.score = score;
        }
    }

    private static String attr(Pattern p, String tag) {
        Matcher m = p.matcher(tag);
        if (!m.find()) return null;
        if (m.group(1) != null) return m.group(1);
        if (m.group(2) != null) return m.group(2);
        return m.group(3);
    }

    private static String resolveUrl(String base, String href) {
        try {
            return new URL(new URL(base), href).toString();
        } catch (Throwable t) {
            return null;
        }
    }
}