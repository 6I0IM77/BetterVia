package glass;

import android.graphics.Canvas;
import android.graphics.Path;
import android.view.View;

/** 液态玻璃绘制接口，避免低版本 Android 加载 API 33 专用类。 */
interface LiquidGlassEffect {

    boolean draw(
            Canvas canvas,
            View glassView,
            View backdropSource,
            int width,
            int height,
            Path clipPath,
            float radiusPx,
            int surfaceColor,
            int blurValue,
            int refractPercent,
            int specPercent,
            boolean ringStroke);

    void release();
}
