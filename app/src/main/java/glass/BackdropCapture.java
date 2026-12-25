package glass;

import android.graphics.Canvas;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;

/**
 * 把背景来源视图画进玻璃的录制画布，并跳过玻璃自身。
 *
 * 思路移植自 QWEA0/Liquid-Glass-Android (MIT) 的 BackdropCapture：
 * 当背景来源是玻璃的祖先时，直接绘制来源会重入正在录制的 RenderNode 或形成引用环，
 * 因此沿路径逐层用 View.draw 绘制，并把通往玻璃的分支临时隐藏后单独补画。
 */
final class BackdropCapture {

    private final int[] hostLocation = new int[2];
    private final int[] childLocation = new int[2];

    void draw(Canvas canvas, View source, View glass) {
        if (source == null || canvas == null) {
            return;
        }
        drawLevel(canvas, source, glass);
    }

    private void drawLevel(Canvas canvas, View host, View glass) {
        View branch = childOnPathTo(host, glass);
        if (branch == null) {
            // 背景来源与玻璃不在一条直线上（最常见：content 与工具条是兄弟），直接绘制即可
            drawContent(canvas, host, null);
            return;
        }
        drawContent(canvas, host, branch);
        if (branch == glass) {
            return;
        }
        host.getLocationOnScreen(hostLocation);
        branch.getLocationOnScreen(childLocation);
        float dx = childLocation[0] - hostLocation[0];
        float dy = childLocation[1] - hostLocation[1];
        boolean clip = !(host instanceof ViewGroup) || ((ViewGroup) host).getClipChildren();
        int save = canvas.save();
        if (clip) {
            canvas.clipRect(0f, 0f, host.getWidth(), host.getHeight());
        }
        canvas.translate(dx, dy);
        if (clip) {
            canvas.clipRect(0f, 0f, branch.getWidth(), branch.getHeight());
        }
        drawLevel(canvas, branch, glass);
        canvas.restoreToCount(save);
    }

    private void drawContent(Canvas canvas, View host, View hidden) {
        int save = canvas.save();
        // 公开的 View.draw(Canvas) 不带滚动偏移，这里补上，避免滚动容器背景错位
        canvas.translate(-host.getScrollX(), -host.getScrollY());
        if (hidden != null && Build.VERSION.SDK_INT >= 29) {
            hidden.setTransitionVisibility(View.INVISIBLE);
        }
        try {
            host.draw(canvas);
        } finally {
            if (hidden != null && Build.VERSION.SDK_INT >= 29) {
                hidden.setTransitionVisibility(View.VISIBLE);
            }
            canvas.restoreToCount(save);
        }
    }

    private View childOnPathTo(View host, View descendant) {
        if (host == null || descendant == null || host == descendant) {
            return null;
        }
        View child = descendant;
        View parent = descendant.getParent() instanceof View ? (View) descendant.getParent() : null;
        while (parent != null) {
            if (parent == host) {
                return child;
            }
            child = parent;
            parent = parent.getParent() instanceof View ? (View) parent.getParent() : null;
        }
        return null;
    }
}
