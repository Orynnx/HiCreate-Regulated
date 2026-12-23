package com.orynnx.hicreatehook.settings;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * Persistent brush-repair setting.
 *
 * <p>The module status page writes the preference through the libxposed
 * service bridge into the Xposed framework's remote preference store. The
 * injected target process reads the same group with
 * {@code XposedInterface.getRemotePreferences}. A local SharedPreferences
 * mirror keeps the status UI consistent before the framework binder arrives
 * and across cold starts. If the service is not bound yet, the module queues
 * the newest write until {@link XposedServiceHelper.OnServiceListener#onServiceBind}.
 * </p>
 */
public final class BrushRepairSettings {

    public static final boolean DEFAULT_ENABLED = true;
    public static final String PREFS = "module_settings";
    public static final String PREF_BRUSH_REPAIR = "brush_repair_enabled";
    private static final String TAG = "HiCreateRegulated";

    private static volatile XposedService remoteService;
    private static volatile Boolean pendingRemoteValue;
    private static volatile Context appContext;
    private static boolean listenerRegistered;

    private BrushRepairSettings() {
    }

    /** Register once from the module UI process to receive the framework binder. */
    public static synchronized void init(@NonNull Context context) {
        if (listenerRegistered) return;
        listenerRegistered = true;
        appContext = context.getApplicationContext();
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(@NonNull XposedService service) {
                remoteService = service;
                Log.i(TAG, "remote preferences service bound");
                Boolean pending = pendingRemoteValue;
                if (pending != null) {
                    writeRemote(service, pending);
                    pendingRemoteValue = null;
                } else {
                    // First run after upgrade: publish the locally mirrored value
                    // if the framework store does not have this group yet.
                    try {
                        if (!service.getRemotePreferences(PREFS).contains(PREF_BRUSH_REPAIR)) {
                            Context ctx = appContext;
                            boolean localValue = ctx == null || local(ctx).getBoolean(
                                    PREF_BRUSH_REPAIR, DEFAULT_ENABLED);
                            writeRemote(service, localValue);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "seed remote preferences failed", t);
                    }
                }
            }

            @Override
            public void onServiceDied(@NonNull XposedService service) {
                if (remoteService == service) remoteService = null;
                Log.w(TAG, "remote preferences service died");
            }
        });
    }

    public static boolean isBrushRepairEnabled(Context context) {
        SharedPreferences local = local(context);
        XposedService service = remoteService;
        if (service != null) {
            try {
                boolean enabled = service.getRemotePreferences(PREFS).getBoolean(
                        PREF_BRUSH_REPAIR, local.getBoolean(PREF_BRUSH_REPAIR, DEFAULT_ENABLED));
                local.edit().putBoolean(PREF_BRUSH_REPAIR, enabled).apply();
                return enabled;
            } catch (Throwable t) {
                Log.w(TAG, "read remote preferences failed; using local mirror", t);
            }
        }
        return local.getBoolean(PREF_BRUSH_REPAIR, DEFAULT_ENABLED);
    }

    public static void setBrushRepairEnabled(Context context, boolean enabled) {
        local(context).edit()
                .putBoolean(PREF_BRUSH_REPAIR, enabled)
                .apply();
        XposedService service = remoteService;
        if (service != null && writeRemote(service, enabled)) {
            pendingRemoteValue = null;
            return;
        }
        // Binder may not be bound yet during cold module launch. Publish on bind.
        pendingRemoteValue = enabled;
        Log.w(TAG, "remote preferences service not ready; queued brush repair=" + enabled);
    }

    private static SharedPreferences local(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean writeRemote(XposedService service, boolean enabled) {
        try {
            service.getRemotePreferences(PREFS).edit()
                    .putBoolean(PREF_BRUSH_REPAIR, enabled)
                    .apply();
            Log.i(TAG, "remote preferences updated brush repair=" + enabled);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "write remote preferences failed", t);
            return false;
        }
    }
}
