package glass;

import android.content.Context;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.recyclerview.widget.RecyclerView;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

import utils.ColorUtils;

public final class GlassPalette {

    private static final int TAG_TEXT = 0x7F0F0010;
    private static final int TAG_HINT = 0x7F0F0011;
    private static final int TAG_FILTER = 0x7F0F0012;
    private static final int MAX_TINT_DEPTH = 12;
    private static final SparseArray<PorterDuffColorFilter> sFilters =
            new SparseArray<PorterDuffColorFilter>();
    private static final WeakHashMap<RecyclerView, RecyclerTint> sRecyclerTints =
            new WeakHashMap<RecyclerView, RecyclerTint>();

    private static PorterDuffColorFilter filterFor(int color) {
        PorterDuffColorFilter filter;
        synchronized (sFilters) {
            filter = sFilters.get(color);
            if (filter == null) {
                filter = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
                sFilters.put(color, filter);
            }
        }
        return filter;
    }

    private static final class RecyclerTint
            implements RecyclerView.OnChildAttachStateChangeListener {
        final WeakReference<RecyclerView> owner;
        int ink;
        int hint;
        boolean tintListImages;

        RecyclerTint(RecyclerView view) {
            owner = new WeakReference<RecyclerView>(view);
        }

        @Override
        public void onChildViewAttachedToWindow(final View child) {
            final int inkColor = ink;
            final int hintColor = hint;
            final boolean listImages = tintListImages;
            tint(child, inkColor, hintColor, 0, true, listImages);
            child.post(
                    new Runnable() {
                        @Override
                        public void run() {
                            tint(child, inkColor, hintColor, 0, true, listImages);
                        }
                    });
        }

        @Override
        public void onChildViewDetachedFromWindow(View child) {}
    }

    private static void ensureRecyclerTint(
            View view, int inkColor, int hintColor, boolean tintListImages) {
        if (!(view instanceof RecyclerView)) {
            return;
        }
        RecyclerView recycler = (RecyclerView) view;
        RecyclerTint tint = sRecyclerTints.get(recycler);
        if (tint == null) {
            tint = new RecyclerTint(recycler);
            sRecyclerTints.put(recycler, tint);
            recycler.addOnChildAttachStateChangeListener(tint);
        }
        tint.ink = inkColor;
        tint.hint = hintColor;
        tint.tintListImages = tintListImages;
    }

    private GlassPalette() {}

    private static void tintCompoundDrawables(TextView text, int inkColor) {
        Drawable[] drawables = text.getCompoundDrawables();
        Drawable[] relative = Build.VERSION.SDK_INT >= 17
                ? text.getCompoundDrawablesRelative() : null;
        applyDrawableFilter(drawables, inkColor);
        if (relative != null) {
            applyDrawableFilter(relative, inkColor);
        }
    }

    private static void applyDrawableFilter(Drawable[] drawables, int color) {
        if (drawables == null) {
            return;
        }
        PorterDuffColorFilter filter = filterFor(color);
        for (Drawable d : drawables) {
            if (d != null && d.getColorFilter() != filter) {
                d.mutate().setColorFilter(filter);
            }
        }
    }

    private static void clearCompoundDrawables(TextView text) {
        Drawable[] drawables = text.getCompoundDrawables();
        if (drawables != null) {
            for (Drawable d : drawables) {
                if (d != null) {
                    d.mutate().clearColorFilter();
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 17) {
            Drawable[] relative = text.getCompoundDrawablesRelative();
            if (relative != null) {
                for (Drawable d : relative) {
                    if (d != null) {
                        d.mutate().clearColorFilter();
                    }
                }
            }
        }
    }

    public static boolean isLight(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 >= 150;
    }

    public static int surface(Context ctx) {
        if (ctx == null) {
            return Color.WHITE;
        }
        String theme = ColorUtils.getActualTheme(ctx);
        if (ColorUtils.THEME_DARK.equals(theme)) {
            return ColorUtils.DARK_ITEM_BG_COLOR;
        }
        if (ColorUtils.THEME_QINGXIA.equals(theme)) {
            return ColorUtils.QINGXIA_ITEM_BG_COLOR;
        }
        return Color.WHITE;
    }

    public static int ink(Context ctx) {
        return ctx == null ? 0xFF000000 : ColorUtils.getTextColor(ctx);
    }

    /** 浅色模式下悬浮小球图标使用柔和半透明深灰，避免纯黑图标在浅色玻璃上过于抢眼。 */
    public static final int BALL_LIGHT_INK = 0xB3000000;

    public static int ballInk(Context ctx) {
        if (ctx != null && ColorUtils.isDark(ctx)) {
            return ink(ctx);
        }
        return BALL_LIGHT_INK;
    }

    public static int hint(Context ctx) {
        return ctx == null ? 0xFF666666 : ColorUtils.getHintColor(ctx);
    }

    public static void tint(View view, int inkColor, int hintColor) {
        tint(view, inkColor, hintColor, false);
    }

    public static void tint(
            View view, int inkColor, int hintColor, boolean tintListImages) {
        tint(view, inkColor, hintColor, 0, false, tintListImages);
    }

    private static void tint(
            View view,
            int inkColor,
            int hintColor,
            int depth,
            boolean inList,
            boolean tintListImages) {
        if (view == null || depth > MAX_TINT_DEPTH) {
            return;
        }
        boolean list = inList || isRecyclerView(view);
        if (list) {
            ensureRecyclerTint(view, inkColor, hintColor, tintListImages);
        }
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            if (text.getTag(TAG_TEXT) == null) {
                text.setTag(TAG_TEXT, Integer.valueOf(text.getCurrentTextColor()));
            }
            if (text.getCurrentTextColor() != inkColor) {
                text.setTextColor(inkColor);
            }
            if (text.getTag(TAG_HINT) == null) {
                text.setTag(TAG_HINT, Integer.valueOf(text.getCurrentHintTextColor()));
            }
            if (text.getCurrentHintTextColor() != hintColor) {
                text.setHintTextColor(hintColor);
            }
            tintCompoundDrawables(text, inkColor);
        } else if (view instanceof ImageView) {
            if (!list || tintListImages) {
                ImageView image = (ImageView) view;
                if (image.getTag(TAG_FILTER) == null) {
                    image.setTag(TAG_FILTER, new OriginalFilter(image.getColorFilter()));
                }
                PorterDuffColorFilter filter = filterFor(inkColor);
                if (image.getColorFilter() != filter) {
                    image.setColorFilter(filter);
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                tint(group.getChildAt(i), inkColor, hintColor, depth + 1, list, tintListImages);
            }
        }
    }

    private static boolean isRecyclerView(View view) {
        for (Class<?> c = view.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if (c.getName().contains("RecyclerView")) {
                return true;
            }
        }
        return false;
    }

    public static void clearTint(View view) {
        clearTint(view, 0);
    }

    private static void clearTint(View view, int depth) {
        if (view == null || depth > MAX_TINT_DEPTH) {
            return;
        }
        if (view instanceof RecyclerView) {
            RecyclerView recycler = (RecyclerView) view;
            RecyclerTint listener = sRecyclerTints.remove(recycler);
            if (listener != null) {
                recycler.removeOnChildAttachStateChangeListener(listener);
            }
        }
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            Object color = text.getTag(TAG_TEXT);
            if (color instanceof Integer) {
                text.setTextColor(((Integer) color).intValue());
            }
            text.setTag(TAG_TEXT, null);
            Object hint = text.getTag(TAG_HINT);
            if (hint instanceof Integer) {
                text.setHintTextColor(((Integer) hint).intValue());
            }
            text.setTag(TAG_HINT, null);
            clearCompoundDrawables(text);
        } else if (view instanceof ImageView) {
            ImageView image = (ImageView) view;
            Object filter = image.getTag(TAG_FILTER);
            if (filter instanceof OriginalFilter) {
                ColorFilter original = ((OriginalFilter) filter).filter;
                if (original != null) {
                    image.setColorFilter(original);
                } else {
                    image.clearColorFilter();
                }
            }
            image.setTag(TAG_FILTER, null);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                clearTint(group.getChildAt(i), depth + 1);
            }
        }
    }

    public static int surfaceOpaque(Context ctx) {
        return surface(ctx) | 0xFF000000;
    }

    public static int alpha(int color, int percent) {
        int a = GlassMetrics.clamp(Math.round(percent * 2.55f), 0, 255);
        return (color & 0xFFFFFF) | (a << 24);
    }

    private static final class OriginalFilter {
        final ColorFilter filter;

        OriginalFilter(ColorFilter filter) {
            this.filter = filter;
        }
    }
}
