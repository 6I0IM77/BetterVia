package glass;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;

import de.robv.android.xposed.XposedHelpers;


/**
 * 液态玻璃渲染器（Android 13 / API 33+）。
 *
 * 核心 AGSL 透镜着色器来自 QWEA0/Liquid-Glass-Android（MIT License）：
 * 圆角矩形 SDF -> 法线 -> 边缘折射 -> 三通道色散 -> 边缘高光。
 * 这里做了简化并适配 BetterVia 的悬浮工具条：只做向内折射和固定光源，
 * 背景通过 View 采样录制进 RenderNode，不分配 Bitmap、不做 CPU 回读。
 */
@SuppressLint("NewApi")
final class LiquidGlassRenderer implements LiquidGlassEffect {

    private static final String SHADER =
            "uniform shader content;\n"
                    + "uniform float margin;\n"
                    + "uniform float2 viewSize;\n"
                    + "uniform float4 shape;\n"
                    + "uniform float radius;\n"
                    + "uniform float bevel;\n"
                    + "uniform float refractPx;\n"
                    + "uniform float falloff;\n"
                    + "uniform float2 sampleLo;\n"
                    + "uniform float2 sampleHi;\n"
                    + "uniform float dispersion;\n"
                    + "uniform float2 lightDir;\n"
                    + "uniform float specStrength;\n"
                    + "uniform float ringStroke;\n"
                    + "uniform float rimBandMax;\n"
                    + "uniform float4 tintColor;\n"
                    + "uniform float satFactor;\n"
                    + "\n"
                    + "float lensSDF(float2 p) {\n"
                    + "    float2 q = abs(p - shape.xy) - shape.zw + radius;\n"
                    + "    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;\n"
                    + "}\n"
                    + "\n"
                    + "half4 main(float2 coord) {\n"
                    + "    float2 p = coord - float2(margin, margin);\n"
                    + "    if (p.x < 0.0 || p.y < 0.0 || p.x > viewSize.x || p.y > viewSize.y) {\n"
                    + "        return half4(0.0);\n"
                    + "    }\n"
                    + "    float d = lensSDF(p);\n"
                    + "    float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);\n"
                    + "    if (cov <= 0.004) {\n"
                    + "        return half4(0.0);\n"
                    + "    }\n"
                    + "    float2 n = float2(\n"
                    + "        lensSDF(p + float2(1.0, 0.0)) - lensSDF(p - float2(1.0, 0.0)),\n"
                    + "        lensSDF(p + float2(0.0, 1.0)) - lensSDF(p - float2(0.0, 1.0))\n"
                    + "    );\n"
                    + "    float nl = length(n);\n"
                    + "    if (nl > 0.0001) {\n"
                    + "        n = n / nl;\n"
                    + "    } else {\n"
                    + "        n = float2(0.0, -1.0);\n"
                    + "    }\n"
                    + "    float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);\n"
                    + "    float gB = pow(5.0, -falloff);\n"
                    + "    float slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);\n"
                    + "    float2 offset = n * (-slope * refractPx);\n"
                    + "    float2 cR = coord + offset * (1.0 - dispersion * slope);\n"
                    + "    float2 cG = coord + offset;\n"
                    + "    float2 cB = coord + offset * (1.0 + dispersion * slope);\n"
                    + "    cR = clamp(cR, sampleLo, sampleHi);\n"
                    + "    cG = clamp(cG, sampleLo, sampleHi);\n"
                    + "    cB = clamp(cB, sampleLo, sampleHi);\n"
                    + "    float3 col = float3(\n"
                    + "        content.eval(cR).r,\n"
                    + "        content.eval(cG).g,\n"
                    + "        content.eval(cB).b\n"
                    + "    );\n"
                    + "    float lum = dot(col, float3(0.2126, 0.7152, 0.0722));\n"
                    + "    col = mix(float3(lum), col, satFactor);\n"
                    + "    col = mix(col, tintColor.rgb, tintColor.a);\n"
                    + "    float lightBackdrop = smoothstep(0.72, 0.98, lum);\n"
                    + "    float ringShade = clamp(1.0 - abs(d + 3.8) / 3.8, 0.0, 1.0) * cov;\n"
                    + "    col *= 1.0 - 0.24 * ringShade * lightBackdrop * ringStroke;\n"
                    + "    float facing = dot(n, -lightDir);\n"
                    + "    float lobeF = pow(max(facing, 0.0), 4.5);\n"
                    + "    float lobeB = pow(max(-facing, 0.0), 4.5);\n"
                    + "    float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);\n"
                    + "    float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);\n"
                    + "    float glow = glowIn * pow(clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0), 1.5) * cov;\n"
                    + "    float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;\n"
                    + "    float spec = (hair * (0.70 * (lobeF + lobeB) + 0.55 * ringStroke) + glow * 0.10 * lobeF) * specStrength;\n"
                    + "    col += float3(spec);\n"
                    + "    col = clamp(col, float3(0.0), float3(1.0));\n"
                    + "    return half4(half3(col * cov), half(cov));\n"
                    + "}\n";

    private static final float LIGHT_X = 0.866f;
    private static final float LIGHT_Y = 0.5f;
    private static final String TAG = "BetterViaLiquid";

    private final RenderNode backdropNode = new RenderNode("BetterViaLiquidGlass");
    private final BackdropCapture capture = new BackdropCapture();
    private final int[] glassLoc = new int[2];
    private final int[] sourceLoc = new int[2];

    private RuntimeShader shader;
    private RenderEffect effect;
    private View lastSource;
    private WebView cachedWebView;
    private RenderNode cachedWebNode;
    private boolean webViewLayerSet;
    private boolean failed;
    private boolean logged;
    private int recordAttempts;
    private int recordLogs;
    private String lastSkip;

    private int lastWidth = -1;
    private int lastHeight = -1;
    private int lastMargin = -1;
    private int lastOffsetX = Integer.MIN_VALUE;
    private int lastOffsetY = Integer.MIN_VALUE;
    private int lastRadius = -1;
    private int lastEffectKey = Integer.MIN_VALUE;

    static LiquidGlassEffect create() {
        return Build.VERSION.SDK_INT >= 33 ? new LiquidGlassRenderer() : null;
    }

    @Override
    public boolean draw(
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
            boolean ringStroke) {
        if (failed || Build.VERSION.SDK_INT < 33) {
            if (lastSkip == null) {
                lastSkip = "failed/sdk";
                Log.i(TAG, "skip: " + lastSkip + " failed=" + failed + " sdk=" + Build.VERSION.SDK_INT);
            }
            return false;
        }
        String skip = null;
        if (canvas == null) skip = "canvas-null";
        else if (glassView == null) skip = "glass-null";
        else if (backdropSource == null) skip = "source-null";
        else if (!backdropSource.isAttachedToWindow()) skip = "source-detached";
        else if (!canvas.isHardwareAccelerated()) skip = "canvas-software";
        else if (width <= 0 || height <= 0) skip = "size-zero";
        else if (backdropSource.getWidth() <= 0 || backdropSource.getHeight() <= 0) skip = "source-size-zero";
        if (skip != null) {
            if (!skip.equals(lastSkip)) {
                lastSkip = skip;
                Log.i(TAG, "skip: " + skip + " source=" + (backdropSource == null ? "null" : backdropSource.getClass().getName())
                        + " sw=" + (backdropSource == null ? -1 : backdropSource.getWidth())
                        + " sh=" + (backdropSource == null ? -1 : backdropSource.getHeight())
                        + " hw=" + (canvas != null && canvas.isHardwareAccelerated())
                        + " attached=" + (backdropSource != null && backdropSource.isAttachedToWindow()));
            }
            return false;
        }
        lastSkip = null;
        try {
            float density = glassView.getResources().getDisplayMetrics().density;
            if (density <= 0f) {
                density = 1f;
            }
            float blurPx = blurValue <= 0 ? 0f : Math.max(0.5f, blurValue * density * 0.35f);
            int margin = computeMargin(blurPx, density);
            int recW = width + margin * 2;
            int recH = height + margin * 2;

            boolean actualLoc =
                    glassView instanceof GlassBar && ((GlassBar) glassView).usesActualLocation();
            getGlassLocation(glassView, glassLoc, actualLoc);
            backdropSource.getLocationOnScreen(sourceLoc);
            int offsetX = glassLoc[0] - sourceLoc[0];
            int offsetY = glassLoc[1] - sourceLoc[1];

            float minDim = Math.min(width, height);
            float radius = Math.max(0f, Math.min(radiusPx, minDim / 2f));
            float bevel = Math.max(2f, Math.min(48f * density, minDim * 0.30f));
            float refCap =
                    0.70f * minDim * Math.min(1f, minDim / (110f * density));
            float refractPx =
                    refCap * (clamp(refractPercent, 0, 100) / 100f);
            float spec = clamp(specPercent, 0, 100) / 100f;
            float rimBandMax = Math.max(2f, Math.min(6f * density, minDim * 0.08f));
            float tintAlpha =
                    Math.min(0.35f, (Color.alpha(surfaceColor) / 255f) * 0.35f);
            int radiusKey = Math.round(radius * 2f);
            int effectKey = effectKey(
                    surfaceColor, blurValue, refractPercent, specPercent, ringStroke ? 1 : 0,
                    radiusKey, width, height, margin);

            boolean geometryChanged =
                    width != lastWidth
                            || height != lastHeight
                            || margin != lastMargin
                            || offsetX != lastOffsetX
                            || offsetY != lastOffsetY
                            || backdropSource != lastSource;
            boolean backdropReady = recordBackdrop(
                    backdropSource, glassView, width, height, margin, recW, recH,
                    offsetX, offsetY);
            lastWidth = width;
            lastHeight = height;
            lastMargin = margin;
            lastOffsetX = offsetX;
            lastOffsetY = offsetY;
            lastSource = backdropSource;
            if (!backdropReady && recordAttempts < 20) {
                recordAttempts++;
                lastWidth = -1;
                glassView.postInvalidateOnAnimation();
            } else if (backdropReady) {
                recordAttempts = 0;
            }
            if (shader == null) {
                shader = new RuntimeShader(SHADER);
            }
            if (effect == null || effectKey != lastEffectKey) {
                applyUniforms(
                        shader, margin, width, height, radius, bevel, refractPx,
                        spec, ringStroke, rimBandMax, surfaceColor, tintAlpha);
                RenderEffect lens = RenderEffect.createRuntimeShaderEffect(shader, "content");
                if (blurPx > 0.01f) {
                    effect =
                            RenderEffect.createChainEffect(
                                    lens,
                                    RenderEffect.createBlurEffect(
                                            blurPx, blurPx, Shader.TileMode.CLAMP));
                } else {
                    effect = lens;
                }
                backdropNode.setRenderEffect(effect);
                lastEffectKey = effectKey;
            }

            int save = canvas.save();
            if (clipPath != null && !clipPath.isEmpty()) {
                canvas.clipPath(clipPath);
            }
            canvas.drawRenderNode(backdropNode);
            canvas.restoreToCount(save);
            if (!logged) {
                logged = true;
                Log.i(
                        TAG,
                        "draw ok source="
                                + backdropSource.getClass().getSimpleName()
                                + "@"
                                + Integer.toHexString(System.identityHashCode(backdropSource))
                                + " id=0x"
                                + Integer.toHexString(backdropSource.getId())
                                + " sw="
                                + backdropSource.getWidth()
                                + " sh="
                                + backdropSource.getHeight()
                                + " srcLoc="
                                + sourceLoc[0]
                                + ","
                                + sourceLoc[1]
                                + " glassLoc="
                                + glassLoc[0]
                                + ","
                                + glassLoc[1]
                                + " size="
                                + width
                                + "x"
                                + height
                                + " offset="
                                + offsetX
                                + ","
                                + offsetY
                                + " blur="
                                + blurPx
                                + " refract="
                                + refractPx
                                + " radius="
                                + radius
                                + " tint=#"
                                + Integer.toHexString(surfaceColor));
            }
            return true;
        } catch (Throwable t) {
            failed = true;
            Log.e(TAG, "draw failed, fallback", t);
            release();
            return false;
        }
    }

    /** 读取玻璃卡片的稳定屏幕位置：忽略卡片自身的入场缩放/平移，避免背景采样错位。 */
    private static void getGlassLocation(View view, int[] out, boolean actualLocation) {
        if (view == null || out == null || out.length < 2) {
            return;
        }
        if (actualLocation) {
            view.getLocationOnScreen(out);
            return;
        }
        android.view.ViewParent parent = view.getParent();
        if (parent instanceof View) {
            ((View) parent).getLocationOnScreen(out);
            out[0] += view.getLeft();
            out[1] += view.getTop();
            return;
        }
        view.getLocationOnScreen(out);
    }

    private static RenderNode renderNodeOf(View view) {
        if (view == null) {
            return null;
        }
        try {
            Object rn = XposedHelpers.callMethod(view, "getRenderNode");
            if (rn instanceof RenderNode) {
                return (RenderNode) rn;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object field = XposedHelpers.getObjectField(view, "mRenderNode");
            if (field instanceof RenderNode) {
                return (RenderNode) field;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private WebView findWebView(View view, int depth) {
        if (view == null || depth > 24) {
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
                WebView found = findWebView(child, depth + 1);
                if (found != null && found.isShown()) {
                    return found;
                }
            }
        }
        return null;
    }

    private boolean recordBackdrop(
            View source,
            View glass,
            int width,
            int height,
            int margin,
            int recW,
            int recH,
            int offsetX,
            int offsetY) {
        // 节点放在目标画布的 (-margin, -margin)，录制坐标 0..recW/recH
        backdropNode.setPosition(-margin, -margin, width + margin, height + margin);
        RecordingCanvas recording = backdropNode.beginRecording(recW, recH);
        boolean ended = false;
        boolean result = false;
        try {
            boolean drewBackground = false;
            View windowBg = GlassUI.windowBackground();
            boolean expectBg = windowBg != null
                    && windowBg != glass
                    && windowBg != source
                    && windowBg.isAttachedToWindow()
                    && windowBg.getVisibility() == View.VISIBLE
                    && windowBg.getWidth() > 0
                    && windowBg.getHeight() > 0;
            RenderNode bgNode = expectBg ? renderNodeOf(windowBg) : null;
            boolean bgHasList = bgNode != null && bgNode.hasDisplayList();
            if (expectBg && bgHasList) {
                int[] bgLoc = new int[2];
                windowBg.getLocationOnScreen(bgLoc);
                recording.save();
                recording.translate(
                        margin + bgLoc[0] - glassLoc[0],
                        margin + bgLoc[1] - glassLoc[1]);
                recording.drawRenderNode(bgNode);
                recording.restore();
                drewBackground = true;
            }
            boolean drewWebView = false;
            WebView webView = findWebView(source, 0);
            boolean webHasList = false;
            if (webView != null) {
                GlassUI.attachWebView(webView);
                RenderNode webNode = null;
                try {
                    if (!webViewLayerSet || cachedWebView != webView) {
                        if (webView.getLayerType() != View.LAYER_TYPE_HARDWARE) {
                            webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                            Log.i(TAG, "set WebView layer HARDWARE");
                        }
                        webViewLayerSet = true;
                        cachedWebView = webView;
                        cachedWebNode = null;
                    }
                    webNode = cachedWebNode != null ? cachedWebNode : renderNodeOf(webView);
                    if (webNode != null) {
                        cachedWebNode = webNode;
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "getRenderNode failed", t);
                }
                webHasList = webNode != null && webNode.hasDisplayList();
                if (webHasList) {
                    int[] webLoc = new int[2];
                    webView.getLocationOnScreen(webLoc);
                    recording.save();
                    recording.translate(
                            margin + webLoc[0] - glassLoc[0],
                            margin + webLoc[1] - glassLoc[1]);
                    recording.drawRenderNode(webNode);
                    recording.restore();
                    drewWebView = true;
                }
            }
            boolean fallbackUsed = false;
            if (!drewWebView && !drewBackground) {
                recording.translate(margin - offsetX, margin - offsetY);
                capture.draw(recording, source, glass);
                fallbackUsed = true;
            }
            if (recordLogs++ < 4) {
            Log.i(TAG, "record source=" + source.getClass().getSimpleName()
                    + " bg=" + (windowBg == null ? "null" : windowBg.getClass().getSimpleName())
                    + " expectBg=" + expectBg + " bgDL=" + bgHasList
                    + " web=" + (webView != null) + " webDL=" + webHasList
                    + " drewBg=" + drewBackground + " drewWeb=" + drewWebView
                    + " fallback=" + fallbackUsed
                    + " glassLoc=" + glassLoc[0] + "," + glassLoc[1]);
            }
            backdropNode.endRecording();
            ended = true;
            if (webView != null || expectBg) {
                result = (!expectBg || drewBackground) && (webView == null || drewWebView);
            } else {
                result = true;
            }
        } finally {
            if (!ended) {
                try {
                    backdropNode.endRecording();
                } catch (Throwable ignored) {
                }
            }
        }
        return result;
    }

    private void applyUniforms(
            RuntimeShader sh,
            int margin,
            int width,
            int height,
            float radius,
            float bevel,
            float refractPx,
            float spec,
            boolean ringStroke,
            float rimBandMax,
            int surfaceColor,
            float tintAlpha) {
        sh.setFloatUniform("margin", margin);
        sh.setFloatUniform("viewSize", width, height);
        sh.setFloatUniform("shape", width / 2f, height / 2f, width / 2f, height / 2f);
        sh.setFloatUniform("radius", radius);
        sh.setFloatUniform("bevel", bevel);
        sh.setFloatUniform("refractPx", refractPx);
        sh.setFloatUniform("falloff", 2.0f);
        sh.setFloatUniform("sampleLo", margin + 1f, margin + 1f);
        sh.setFloatUniform("sampleHi", margin + width - 1f, margin + height - 1f);
        sh.setFloatUniform("dispersion", 0.10f);
        sh.setFloatUniform("lightDir", LIGHT_X, LIGHT_Y);
        sh.setFloatUniform("specStrength", spec);
        sh.setFloatUniform("ringStroke", ringStroke ? 1f : 0f);
        sh.setFloatUniform("rimBandMax", rimBandMax);
        sh.setFloatUniform(
                "tintColor",
                Color.red(surfaceColor) / 255f,
                Color.green(surfaceColor) / 255f,
                Color.blue(surfaceColor) / 255f,
                tintAlpha);
        sh.setFloatUniform("satFactor", 1.15f);
    }

    private static int effectKey(
            int surfaceColor,
            int blurValue,
            int refractPercent,
            int specPercent,
            int ringStroke,
            int radiusKey,
            int width,
            int height,
            int margin) {
        int h = 17;
        h = h * 31 + surfaceColor;
        h = h * 31 + blurValue;
        h = h * 31 + refractPercent;
        h = h * 31 + specPercent;
        h = h * 31 + ringStroke;
        h = h * 31 + radiusKey;
        h = h * 31 + width;
        h = h * 31 + height;
        h = h * 31 + margin;
        return h;
    }

    private static int computeMargin(float blurPx, float density) {
        float need = Math.max(blurPx * 2.5f, 12f * density);
        int margin = (((int) Math.ceil(need) + 15) / 16) * 16;
        return Math.max(32, margin);
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    @Override
    public void release() {
        try {
            backdropNode.discardDisplayList();
        } catch (Throwable ignored) {
        }
        backdropNode.setRenderEffect(null);
        // 不再把 WebView 从硬件层切回 NONE：来回切换会让已绘制的 Chromium WebView 变空白。
        cachedWebView = null;
        cachedWebNode = null;
        webViewLayerSet = false;
        shader = null;
        effect = null;
        lastSource = null;
        lastWidth = -1;
        lastHeight = -1;
        lastMargin = -1;
        lastOffsetX = Integer.MIN_VALUE;
        lastOffsetY = Integer.MIN_VALUE;
        lastEffectKey = Integer.MIN_VALUE;
    }
}
