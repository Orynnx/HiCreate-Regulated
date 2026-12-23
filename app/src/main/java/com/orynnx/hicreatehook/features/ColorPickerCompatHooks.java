package com.orynnx.hicreatehook.features;

import android.content.Context;
import android.util.Log;
import android.view.View;

import com.orynnx.hicreatehook.support.xposed.MethodHookParam;
import com.orynnx.hicreatehook.support.xposed.XC_MethodHook;
import com.orynnx.hicreatehook.support.xposed.XposedBridge;
import com.orynnx.hicreatehook.support.xposed.XposedHelpers;

/**
 * The stock colour-card panel exposes an eyedropper backed by Huawei's
 * system colour-pick service. On devices without that service the original
 * click runnable dereferences a null GlobalColorPickHelper and crashes
 * WorkActivity.
 *
 * <p>When the real helper exists it runs untouched. When it is absent the
 * click boundary is replaced by {@link InAppColorPicker}, which samples the
 * target app's own window and applies the picked colour through the stock
 * color-change callbacks. If that fallback cannot start, the unavailable
 * entry is disabled defensively instead of reaching the crashing path.</p>
 */
public final class ColorPickerCompatHooks {
    private static final String TAG = "HiCreateRegulated";
    private static final String POPUP = "com.huawei.hicreate.app.colorpicker.popup.ColorPickerPopupWindow";
    private static final String HELPER = "com.huawei.hicreate.common.utils.hiwrite.GlobalColorPickHelper";

    private ColorPickerCompatHooks() {}

    public static void install(ClassLoader cl) {
        try {
            final Class<?> popup = XposedHelpers.findClass(POPUP, cl);
            final Class<?> helper = XposedHelpers.findClass(HELPER, cl);
            // A target-version sanity check: this compatibility boundary uses
            // the target's existing obfuscated field names, so do nothing on a
            // different APK instead of touching an unrelated field.
            popup.getDeclaredField("L");
            popup.getDeclaredMethod("R0");
            helper.getDeclaredMethod("f", int[].class, int.class, String.class);

            XposedBridge.hookAllMethods(popup, "T0", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.thisObject != null) {
                        logAvailability(p.thisObject, "init");
                    }
                }
            });

            XposedBridge.hookAllMethods(popup, "R0", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.thisObject == null) return;
                    Object h = field(p.thisObject, "L");
                    Log.i(TAG, "color-picker click helper=" + (h != null));
                    if (h == null) {
                        Context context = context(p.thisObject);
                        boolean started = InAppColorPicker.start(p.thisObject, context);
                        Log.i(TAG, "color-picker click helper=false in-app-picker=" + started);
                        if (!started) disableUnavailable(p.thisObject);
                        p.setResult(null);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.thisObject != null && field(p.thisObject, "L") != null) {
                        logAvailability(p.thisObject, "click");
                    }
                }
            });
            Log.i(TAG, "color-picker compatibility hook installed");
        } catch (Throwable t) {
            Log.w(TAG, "color-picker compatibility hook unavailable: " + t);
        }
    }

    private static Object field(Object owner, String name) {
        try {
            return XposedHelpers.getObjectField(owner, name);
        } catch (Throwable t) {
            Log.w(TAG, "color-picker field " + name + " unavailable: " + t);
            return null;
        }
    }

    private static Context context(Object popup) {
        Object value = field(popup, "A");
        return value instanceof Context ? (Context) value : null;
    }

    private static View icon(Object popup) {
        Object binding = field(popup, "q");
        if (binding == null) return null;
        Object v = field(binding, "j");
        return v instanceof View ? (View) v : null;
    }

    private static void logAvailability(Object popup, String phase) {
        try {
            Object h = field(popup, "L");
            View v = icon(popup);
            if (h == null) {
                Log.i(TAG, "color-picker " + phase
                        + " helper=missing; in-app picker handles R0");
                return;
            }
            if (v != null) {
                Log.i(TAG, "color-picker " + phase + " helper=present visibility="
                        + v.getVisibility() + " clickable=" + v.isClickable()
                        + " enabled=" + v.isEnabled());
            }
        } catch (Throwable t) {
            Log.w(TAG, "color-picker reconcile failed: " + t);
        }
    }

    private static void disableUnavailable(Object popup) {
        try {
            Object binding = field(popup, "q");
            View v = icon(popup);
            if (v == null) {
                Log.w(TAG, "color-picker icon not resolved, binding="
                        + (binding == null ? "null" : binding.getClass().getName()));
                return;
            }
            // Clear the listener before GONE so a touch already in flight or an
            // accessibility click can never reach the delayed NPE path.
            v.setOnClickListener(null);
            v.setClickable(false);
            v.setEnabled(false);
            v.setVisibility(View.GONE);
            String resource;
            try {
                resource = v.getResources().getResourceEntryName(v.getId());
            } catch (Throwable ignored) {
                resource = Integer.toHexString(v.getId());
            }
            int[] location = new int[2];
            v.getLocationOnScreen(location);
            Log.i(TAG, "color-picker unavailable icon hidden visibility="
                    + v.getVisibility() + " id=" + resource
                    + " size=" + v.getWidth() + "x" + v.getHeight()
                    + " at=" + location[0] + "," + location[1]);
        } catch (Throwable t) {
            Log.w(TAG, "color-picker disable failed: " + t);
        }
    }
}
