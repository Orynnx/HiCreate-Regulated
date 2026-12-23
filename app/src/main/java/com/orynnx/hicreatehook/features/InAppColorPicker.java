package com.orynnx.hicreatehook.features;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.orynnx.hicreatehook.support.xposed.XposedHelpers;

import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * In-app replacement for Huawei's unavailable system colour-pick overlay.
 *
 * <p>The stock {@code ColorPickerPopupWindow.R0()} dereferences its null
 * {@code GlobalColorPickHelper} on non-Huawei devices. When the helper is
 * absent this class implements the same interaction using only the target
 * Activity's own window: dismiss the popup, take one PixelCopy snapshot of
 * the app window, draw a transparent touch-catcher/magnifier over it, and on
 * release sample that snapshot. The picked RGB is applied through the same
 * {@code ColorEntity} + {@code I0/K0/J0} callbacks the stock helper uses.</p>
 *
 * <p>No MediaProjection, accessibility overlay, screen-capture permission or
 * Huawei system service is involved. Only pixels already visible in the
 * app's own window are sampled.</p>
 */
public final class InAppColorPicker {
    private static final String TAG = "HiCreateRegulated";
    private static final String GESTURE_ENGINE =
            "com.huawei.hicreate.nativelib.gestureengine.GestureEngine";
    private static final String SELECTED_REGION =
            "com.huawei.hicreate.nativelib.selectedregionengine.SelectedRegionEngine";

    /** Weak so a destroyed Activity can never be retained by the module. */
    private static volatile WeakReference<InAppColorPicker> active = new WeakReference<>(null);

    private final Object popup;
    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private OverlayView overlay;
    private Bitmap snapshot;
    private boolean done;

    private InAppColorPicker(Object popup, Activity activity) {
        this.popup = popup;
        this.activity = activity;
    }

    /** Must be called on the main thread from the popup's R0 click boundary. */
    public static boolean start(Object popup, Context context) {
        if (popup == null || !(context instanceof Activity)) {
            Log.w(TAG, "in-app color picker unavailable: context is not an Activity");
            return false;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Log.w(TAG, "in-app color picker must start on the main thread");
            return false;
        }
        InAppColorPicker previous = active.get();
        if (previous != null) previous.finish("replaced", 0, false);
        InAppColorPicker picker = new InAppColorPicker(popup, (Activity) context);
        active = new WeakReference<>(picker);
        if (!picker.begin()) {
            if (active.get() == picker) active.clear();
            return false;
        }
        return true;
    }

    private boolean begin() {
        try {
            // Mirror the harmless pre-pick UI steps of the stock R0().
            try {
                XposedHelpers.callMethod(popup, "F0", Boolean.TRUE);
            } catch (Throwable ignored) {
            }
            try {
                XposedHelpers.callMethod(popup, "Z1", Boolean.TRUE);
            } catch (Throwable zError) {
                Log.w(TAG, "color-picker Z1 unavailable, dismissing directly", zError);
                XposedHelpers.callMethod(popup, "dismiss");
            }
            setEngineState(false);

            Window window = activity.getWindow();
            View decor = window.getDecorView();
            if (!(decor instanceof ViewGroup)) {
                Log.w(TAG, "in-app color picker failed: decor is not a ViewGroup");
                finish("no-decor", 0, false);
                return false;
            }
            overlay = new OverlayView(activity);
            ((ViewGroup) decor).addView(overlay,
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
            overlay.bringToFront();
            overlay.requestFocus();

            float scale = 1f;
            try {
                scale = Settings.Global.getFloat(activity.getContentResolver(),
                        "window_animation_scale", 1f);
            } catch (Throwable ignored) {
            }
            long delay = Math.max(220L, Math.round(180f * Math.max(0f, scale)));
            handler.postDelayed(this::capture, delay);
            handler.postDelayed(() -> {
                if (!done && snapshot == null) abort("capture-timeout");
            }, delay + 2500L);
            Log.i(TAG, "in-app color picker armed delay_ms=" + delay);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "in-app color picker begin failed", t);
            finish("begin-failed", 0, false);
            return false;
        }
    }

    private void capture() {
        if (done) return;
        try {
            Window window = activity.getWindow();
            View decor = window.getDecorView();
            int width = decor.getWidth();
            int height = decor.getHeight();
            if (width <= 0 || height <= 0) {
                abort("bad-window-size");
                return;
            }
            final Bitmap windowBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            PixelCopy.request(window, windowBitmap, result -> {
                if (done) {
                    if (!windowBitmap.isRecycled()) windowBitmap.recycle();
                    return;
                }
                if (result != PixelCopy.SUCCESS) {
                    Log.w(TAG, "in-app color picker PixelCopy failed result=" + result);
                    if (!windowBitmap.isRecycled()) windowBitmap.recycle();
                    abort("pixelcopy-" + result);
                    return;
                }
                Log.i(TAG, "in-app color picker window layer=" + width + "x" + height);
                captureDrawingSurface(windowBitmap);
            }, handler);
        } catch (Throwable t) {
            Log.w(TAG, "in-app color picker capture failed", t);
            abort("capture-failed");
        }
    }

    /**
     * The drawing canvas lives in a native SurfaceView outside the Activity's
     * regular window buffer. PixelCopy(Window) therefore gives an empty
     * transparent layer over the canvas. Copy the largest visible SurfaceView
     * (the app's own canvas surface), then composite the UI window layer on
     * top so toolbar/panel pixels still match what the user sees.
     */
    private void captureDrawingSurface(final Bitmap windowBitmap) {
        if (done) {
            if (!windowBitmap.isRecycled()) windowBitmap.recycle();
            return;
        }
        final View decor = activity.getWindow().getDecorView();
        final List<SurfaceView> surfaces = new ArrayList<>();
        collectSurfaces(decor, surfaces);
        SurfaceView best = null;
        long bestArea = 0;
        for (SurfaceView surface : surfaces) {
            long area = (long) surface.getWidth() * surface.getHeight();
            boolean visible = surface.isShown() && surface.getVisibility() == View.VISIBLE;
            boolean valid = surface.getHolder() != null && surface.getHolder().getSurface() != null
                    && surface.getHolder().getSurface().isValid();
            Log.i(TAG, "in-app color picker surface class=" + surface.getClass().getName()
                    + " size=" + surface.getWidth() + "x" + surface.getHeight()
                    + " visible=" + visible + " valid=" + valid);
            if (visible && valid && area > bestArea) {
                best = surface;
                bestArea = area;
            }
        }
        if (best == null || best.getWidth() <= 0 || best.getHeight() <= 0) {
            Log.w(TAG, "in-app color picker no drawable SurfaceView");
            if (!windowBitmap.isRecycled()) windowBitmap.recycle();
            abort("no-drawable-surface");
            return;
        }

        final SurfaceView source = best;
        final Bitmap surfaceBitmap = Bitmap.createBitmap(source.getWidth(),
                source.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(source, surfaceBitmap, result -> {
                if (done) {
                    if (!surfaceBitmap.isRecycled()) surfaceBitmap.recycle();
                    if (!windowBitmap.isRecycled()) windowBitmap.recycle();
                    return;
                }
                if (result != PixelCopy.SUCCESS) {
                    Log.w(TAG, "in-app color picker SurfaceView copy failed result=" + result);
                    if (!surfaceBitmap.isRecycled()) surfaceBitmap.recycle();
                    if (!windowBitmap.isRecycled()) windowBitmap.recycle();
                    abort("surface-copy-" + result);
                    return;
                }
                try {
                    int width = windowBitmap.getWidth();
                    int height = windowBitmap.getHeight();
                    Bitmap combined = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(combined);
                    canvas.drawColor(Color.WHITE);
                    int[] surfaceLoc = new int[2];
                    int[] decorLoc = new int[2];
                    source.getLocationOnScreen(surfaceLoc);
                    decor.getLocationOnScreen(decorLoc);
                    int left = surfaceLoc[0] - decorLoc[0];
                    int top = surfaceLoc[1] - decorLoc[1];
                    Paint compositePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    compositePaint.setFilterBitmap(false);
                    canvas.drawBitmap(surfaceBitmap, left, top, compositePaint);
                    canvas.drawBitmap(windowBitmap, 0f, 0f, null);
                    Log.i(TAG, "in-app color picker surface=" + source.getWidth() + "x"
                            + source.getHeight() + " at=" + left + "," + top
                            + " class=" + source.getClass().getName());
                    surfaceBitmap.recycle();
                    windowBitmap.recycle();
                    publishSnapshot(combined);
                } catch (Throwable t) {
                    Log.w(TAG, "in-app color picker composite failed", t);
                    if (!surfaceBitmap.isRecycled()) surfaceBitmap.recycle();
                    if (!windowBitmap.isRecycled()) windowBitmap.recycle();
                    abort("composite-failed");
                }
            }, handler);
        } catch (Throwable t) {
            Log.w(TAG, "in-app color picker SurfaceView request failed", t);
            if (!surfaceBitmap.isRecycled()) surfaceBitmap.recycle();
            if (!windowBitmap.isRecycled()) windowBitmap.recycle();
            abort("surface-request-failed");
        }
    }

    private void publishSnapshot(Bitmap bitmap) {
        if (done) {
            if (!bitmap.isRecycled()) bitmap.recycle();
            return;
        }
        snapshot = bitmap;
        if (overlay != null) {
            overlay.setSnapshot(bitmap);
            overlay.invalidate();
        }
        Log.i(TAG, "in-app color picker snapshot=" + bitmap.getWidth() + "x"
                + bitmap.getHeight());
    }

    private static void collectSurfaces(View view, List<SurfaceView> out) {
        if (view instanceof SurfaceView) out.add((SurfaceView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectSurfaces(group.getChildAt(i), out);
            }
        }
    }

    private void abort(String reason) {
        Log.w(TAG, "in-app color picker aborted reason=" + reason);
        finish(reason, 0, false);
        try {
            Toast.makeText(activity, "应用内取色暂不可用", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private void finish(String reason, int sampledColor, boolean apply) {
        if (done) return;
        done = true;
        handler.removeCallbacksAndMessages(null);
        cleanup();
        setEngineState(true);
        if (!apply) {
            try {
                XposedHelpers.callMethod(popup, "Z1", Boolean.FALSE);
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "in-app color picker cancelled reason=" + reason);
            return;
        }

        int rgb = 0xFF000000 | (sampledColor & 0x00FFFFFF);
        boolean applied = false;
        try {
            XposedHelpers.callMethod(popup, "Z1", Boolean.FALSE);
            Object entity = XposedHelpers.getObjectField(popup, "j");
            Number oldValue = (Number) XposedHelpers.callMethod(entity, "getRgb");
            if (oldValue.intValue() == rgb) {
                applied = true;
                Log.i(TAG, "in-app color picker sampled=" + hex(rgb) + " applied=unchanged");
            } else {
                XposedHelpers.callMethod(entity, "setRgb", rgb);
                XposedHelpers.callMethod(popup, "I0", entity);
                XposedHelpers.callMethod(popup, "K0", entity);
                XposedHelpers.callMethod(popup, "J0", entity);
                applied = true;
                Log.i(TAG, "in-app color picker sampled=" + hex(rgb)
                        + " previous=" + hex(oldValue.intValue()) + " applied=true");
            }
        } catch (Throwable t) {
            Log.w(TAG, "in-app color picker apply failed", t);
        }
        try {
            Toast.makeText(activity,
                    applied ? "已应用取色 " + hex(rgb) : "取色应用失败",
                    Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private void cleanup() {
        if (active.get() == this) active.clear();
        OverlayView view = overlay;
        overlay = null;
        if (view != null) {
            view.release();
            ViewParent parent = view.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(view);
            }
        }
        Bitmap bitmap = snapshot;
        snapshot = null;
        if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
    }

    private void setEngineState(boolean enabled) {
        try {
            invokeSingleton(GESTURE_ENGINE, "setEnable", enabled);
        } catch (Throwable t) {
            Log.w(TAG, "in-app color picker gesture toggle failed: " + t);
        }
        try {
            invokeSingleton(SELECTED_REGION, "configSelectionAntLines", enabled);
        } catch (Throwable t) {
            Log.w(TAG, "in-app color picker selection state failed: " + t);
        }
    }

    private void invokeSingleton(String className, String methodName, boolean value)
            throws Exception {
        Class<?> cls = Class.forName(className, false, popup.getClass().getClassLoader());
        Method getInstance = cls.getMethod("getInstance");
        Object instance = getInstance.invoke(null);
        if (instance == null) throw new IllegalStateException(className + " instance is null");
        Method method = cls.getMethod(methodName, boolean.class);
        method.invoke(instance, value);
    }

    private static String hex(int color) {
        return String.format(Locale.US, "#%06X", color & 0x00FFFFFF);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private final class OverlayView extends View {
        private final float density;
        private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF hintRect = new RectF();
        private final Rect srcRect = new Rect();
        private final RectF dstRect = new RectF();
        private final Path clipPath = new Path();
        private Bitmap drawSnapshot;
        private int touchX = -1;
        private int touchY = -1;

        OverlayView(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            boxPaint.setColor(0xE0181818);
            boxPaint.setStyle(Paint.Style.FILL);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(15f * density);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            ringPaint.setStyle(Paint.Style.STROKE);
            bitmapPaint.setFilterBitmap(false);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setBackgroundColor(Color.TRANSPARENT);
            setElevation(1000f);
        }

        void setSnapshot(Bitmap bitmap) {
            drawSnapshot = bitmap;
        }

        void release() {
            drawSnapshot = null;
            touchX = -1;
            touchY = -1;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Bitmap bitmap = drawSnapshot;
            if (bitmap == null || bitmap.isRecycled()) return;

            boolean touching = touchX >= 0 && touchY >= 0;
            int sampled = touching ? sample(touchX, touchY) : 0;
            String text = touching
                    ? hex(sampled) + " · 松开取色"
                    : "应用内取色 · 点击画面取色 · 点顶部取消";
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float horizontalPad = 18f * density;
            float verticalPad = 9f * density;
            float boxHeight = fm.descent - fm.ascent + verticalPad * 2f;
            float boxWidth = textPaint.measureText(text) + horizontalPad * 2f;
            float centerX = getWidth() / 2f;
            float top = 22f * density;
            hintRect.set(centerX - boxWidth / 2f, top, centerX + boxWidth / 2f, top + boxHeight);
            canvas.drawRoundRect(hintRect, boxHeight / 2f, boxHeight / 2f, boxPaint);
            canvas.drawText(text, centerX, top + verticalPad - fm.ascent, textPaint);

            if (!touching) return;
            int x = clamp(touchX, 0, bitmap.getWidth() - 1);
            int y = clamp(touchY, 0, bitmap.getHeight() - 1);

            float radius = 54f * density;
            float magX = clamp((int) touchX, (int) (radius + 8f * density),
                    (int) Math.max(radius + 8f * density, getWidth() - radius - 8f * density));
            float magY = touchY - radius - 48f * density;
            float minMagY = hintRect.bottom + radius + 10f * density;
            if (magY - radius < minMagY) magY = touchY + radius + 48f * density;
            if (magY + radius > getHeight() - 8f * density) {
                magY = Math.max(minMagY, Math.min(getHeight() - radius - 8f * density,
                        touchY - radius - 48f * density));
            }

            int sourceRadius = Math.max(6, Math.round(radius / 8f));
            srcRect.set(clamp(x - sourceRadius, 0, bitmap.getWidth()),
                    clamp(y - sourceRadius, 0, bitmap.getHeight()),
                    clamp(x + sourceRadius, 0, bitmap.getWidth()),
                    clamp(y + sourceRadius, 0, bitmap.getHeight()));
            dstRect.set(magX - radius, magY - radius, magX + radius, magY + radius);
            canvas.save();
            clipPath.reset();
            clipPath.addCircle(magX, magY, radius, Path.Direction.CW);
            canvas.clipPath(clipPath);
            canvas.drawBitmap(bitmap, srcRect, dstRect, bitmapPaint);
            canvas.restore();

            ringPaint.setStrokeWidth(3f * density);
            ringPaint.setColor(0xCC000000);
            canvas.drawCircle(magX, magY, radius, ringPaint);
            ringPaint.setStrokeWidth(1.5f * density);
            ringPaint.setColor(0xFFFFFFFF);
            canvas.drawCircle(magX, magY, radius, ringPaint);

            float cross = 11f * density;
            ringPaint.setStrokeWidth(3f * density);
            ringPaint.setColor(0xCC000000);
            canvas.drawLine(magX - cross, magY, magX + cross, magY, ringPaint);
            canvas.drawLine(magX, magY - cross, magX, magY + cross, ringPaint);
            ringPaint.setStrokeWidth(1.5f * density);
            ringPaint.setColor(0xFFFFFFFF);
            canvas.drawLine(magX - cross, magY, magX + cross, magY, ringPaint);
            canvas.drawLine(magX, magY - cross, magX, magY + cross, ringPaint);

            ringPaint.setStrokeWidth(3f * density);
            ringPaint.setColor(0xCC000000);
            canvas.drawCircle(touchX, touchY, 15f * density, ringPaint);
            ringPaint.setStrokeWidth(1.5f * density);
            ringPaint.setColor(0xFFFFFFFF);
            canvas.drawCircle(touchX, touchY, 15f * density, ringPaint);
        }

        private int sample(int x, int y) {
            Bitmap bitmap = drawSnapshot;
            if (bitmap == null || bitmap.isRecycled()) return -1;
            int px = clamp(x, 0, bitmap.getWidth() - 1);
            int py = clamp(y, 0, bitmap.getHeight() - 1);
            return 0xFF000000 | (bitmap.getPixel(px, py) & 0x00FFFFFF);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (done) return true;
            float x = event.getX();
            float y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (snapshot == null) return true;
                    touchX = Math.round(x);
                    touchY = Math.round(y);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (snapshot == null) return true;
                    touchX = Math.round(x);
                    touchY = Math.round(y);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    performClick();
                    if (snapshot == null) return true;
                    if (hintRect.contains(x, y)) {
                        finish("hint-tap", 0, false);
                        return true;
                    }
                    int picked = sample(Math.round(x), Math.round(y));
                    Log.i(TAG, "in-app color picker tap=(" + Math.round(x) + ","
                            + Math.round(y) + ") snapshot=" + snapshot.getWidth() + "x"
                            + snapshot.getHeight() + " sampled=" + hex(picked));
                    finish("picked", picked, true);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    finish("touch-cancel", 0, false);
                    return true;
                default:
                    return true;
            }
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                finish("back", 0, false);
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (!done) finish("detached", 0, false);
        }
    }
}
