package com.orynnx.hicreatehook.support.nativepatch;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

import com.orynnx.hicreatehook.settings.BrushRepairSettings;
import com.orynnx.hicreatehook.support.xposed.MethodHookParam;
import com.orynnx.hicreatehook.support.xposed.XC_MethodHook;
import com.orynnx.hicreatehook.support.xposed.XposedBridge;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads a patched copy of libnativelib.so from the target app's own files dir.
 *
 * <p>The target APK uses {@code extractNativeLibs=false}, so there is no
 * extracted library to replace. Instead this copies the app native libs once,
 * validates libnativelib by SHA-256, applies the 37 byte patches, and redirects
 * {@code System.loadLibrary("nativelib")} to the copy. The target app's own
 * ClassLoader is used for the load so JNI_OnLoad can resolve target classes.</p>
 *
 * <p>On an affected Adreno GPU, when the user has left the brush-repair setting
 * enabled, a small compatibility library is loaded after the target library.
 * It gives the full-size RGBA16F brush render target (and its paired D16 depth
 * attachment) one extra physical column while the app's logical canvas and
 * renderArea stay unchanged. The original shaders, blending and stroke engine
 * are untouched. Disabling the setting, or running on another GPU, keeps the
 * stock rendering path. The setting is read when nativelib is loaded, so a
 * change applies after the target app is restarted.</p>
 */
public final class NativeCompat {

    private static final String TAG = "HiCreateCompat";
    private static final String MANIFEST = "manifest.json";
    private static final String GPU_MODEL_PATH = "/sys/class/kgsl/kgsl-3d0/gpu_model";
    private static final String AFFECTED_GPU_PREFIX = "Adreno730";
    private static final Object LOCK = new Object();
    private static final Set<String> LOADED = new HashSet<>();

    private static volatile boolean installed;
    private static volatile boolean gpuChecked;
    private static volatile boolean affectedGpu;
    private static volatile boolean brushRepairRequested;
    private static volatile boolean compatArmed;

    /** Implemented by the bundled compatibility companion library. */
    private static native boolean armCompatNative(int logicalWidth, int logicalHeight);

    private NativeCompat() {
    }

    public static void resetForHotReload() {
        synchronized (LOCK) {
            installed = false;
        }
    }

    // LSPosed grants hidden-API access in its scoped target process; this is
    // deliberately not called by the standalone module status Activity.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    public static void install(Context context, ClassLoader targetLoader) {
        if (installed) return;
        try {
            boolean requested = readBrushRepairEnabled();
            boolean gpu = isAffectedGpu();
            brushRepairRequested = requested && gpu;
            Log.i(TAG, "COMPAT_OPTION requested=" + requested + " affectedGpu=" + gpu);

            File stubDex = findStubDex(context);
            if (stubDex == null) {
                return;
            }
            dalvik.system.DexClassLoader loader = new dalvik.system.DexClassLoader(
                    stubDex.getAbsolutePath(),
                    context.getCodeCacheDir().getAbsolutePath(),
                    null,
                    targetLoader);
            Class<?> loaderClass = loader.loadClass(
                    "com.orynnx.hicreatehook.loader.TargetNativeLoader");
            Method load = loaderClass.getMethod("load", String.class);
            // System.loadLibrary is @CallerSensitive. Hooking it changes the
            // caller seen by Reflection.getCallerClass(), even for libraries
            // that our callback passes through. Intercept AFTER Android has
            // resolved that caller, retaining OEM/system linker namespaces.
            Method entry = Runtime.class.getDeclaredMethod(
                    "loadLibrary0", Class.class, String.class);
            XposedBridge.context().hook(entry, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 2
                            || !"nativelib".equals(param.args[1])
                            || !(param.args[0] instanceof Class)
                            || !isTargetLoader(((Class<?>) param.args[0]).getClassLoader(), targetLoader)) {
                        return;
                    }
                    synchronized (LOCK) {
                        File lib = prepare(context);
                        if (lib == null) {
                            return;
                        }
                        try {
                            loadDependencies(lib.getParentFile(), load);
                            load.invoke(null, lib.getAbsolutePath());
                            if (brushRepairRequested) {
                                armCompat(context);
                            }
                            param.setResult(null);
                        } catch (Throwable t) {
                            Log.w(TAG, "target native load failed", t);
                        }
                    }
                }
            });
            installed = true;
        } catch (Throwable t) {
            Log.w(TAG, "native compatibility hook installation failed", t);
        }
    }

    /**
     * Reads the module's SharedPreferences across the app boundary through the
     * libxposed/LSPosed remote-preferences bridge. This is the same
     * {@code module_settings} group written by the module status page, so no
     * exported provider or world-readable file is needed. Fail-safe default is
     * enabled: an unavailable bridge must not silently reintroduce the GPU
     * corruption on an affected device.
     */
    private static boolean readBrushRepairEnabled() {
        try {
            SharedPreferences remote = XposedBridge.context().xposed()
                    .getRemotePreferences(BrushRepairSettings.PREFS);
            if (remote != null) {
                boolean enabled = remote.getBoolean(BrushRepairSettings.PREF_BRUSH_REPAIR,
                        BrushRepairSettings.DEFAULT_ENABLED);
                Log.i(TAG, "COMPAT_SETTING source=remote enabled=" + enabled);
                return enabled;
            }
            Log.w(TAG, "brush-repair remote preferences unavailable; using default");
        } catch (Throwable t) {
            Log.w(TAG, "brush-repair remote preferences unavailable; using default", t);
        }
        return BrushRepairSettings.DEFAULT_ENABLED;
    }

    private static boolean isAffectedGpu() {
        if (!gpuChecked) {
            boolean detected = false;
            try (FileInputStream in = new FileInputStream(GPU_MODEL_PATH)) {
                byte[] model = new byte[64];
                int read = in.read(model);
                if (read > 0) {
                    detected = new String(model, 0, read,
                            java.nio.charset.StandardCharsets.US_ASCII)
                            .trim().startsWith(AFFECTED_GPU_PREFIX);
                }
            } catch (Throwable ignored) {
            }
            affectedGpu = detected;
            gpuChecked = true;
        }
        return affectedGpu;
    }

    private static boolean isTargetLoader(ClassLoader caller, ClassLoader target) {
        if (target == null) return false;
        for (ClassLoader current = caller; current != null; current = current.getParent()) {
            if (current == target) return true;
        }
        return false;
    }

    private static File findStubDex(Context context) {
        File dir = context.getCodeCacheDir();
        File fixed = new File(dir, "hicreate-stubs.dex");
        if (fixed.isFile()) return fixed;
        File[] files = dir.listFiles();
        if (files == null) return null;
        File newest = null;
        for (File file : files) {
            String name = file.getName();
            if (!name.startsWith("hicreate-stubs") || !name.endsWith(".dex")) continue;
            if (newest == null || file.lastModified() > newest.lastModified()) {
                newest = file;
            }
        }
        return newest;
    }

    private static File prepare(Context context) {
        File base = context.getFilesDir();
        File dir = new File(base, "native");
        if (cacheValid(context, dir)) {
            return new File(dir, NativePatch.NATIVELIB);
        }
        File temp = new File(base, "native.tmp");
        deleteRecursive(temp);
        if (!temp.mkdirs()) {
            return null;
        }
        try {
            copyLibraries(context, temp);
            File lib = new File(temp, NativePatch.NATIVELIB);
            if (!NativePatch.ORIGINAL_SHA256.equals(NativePatch.sha256(lib))) {
                // Only the stock APK is a supported input. An APK that already
                // contains a patched lib belongs to another distribution and
                // must not be silently treated as the original.
                deleteRecursive(temp);
                return null;
            }
            Map<String, String> sourceHashes = NativePatch.hashLibraries(temp);
            NativePatch.apply(lib);
            if (!NativePatch.PATCHED_SHA256.equals(NativePatch.sha256(lib))) {
                deleteRecursive(temp);
                return null;
            }
            writeManifest(temp, sourceHashes);
            if (!swap(temp, dir)) {
                deleteRecursive(temp);
                return null;
            }
            return new File(dir, NativePatch.NATIVELIB);
        } catch (Throwable t) {
            Log.w(TAG, "target native copy/patch failed", t);
            deleteRecursive(temp);
            return null;
        }
    }

    private static boolean cacheValid(Context context, File dir) {
        try {
            File lib = new File(dir, NativePatch.NATIVELIB);
            File manifestFile = new File(dir, MANIFEST);
            if (!lib.isFile() || !manifestFile.isFile()) return false;
            if (!NativePatch.PATCHED_SHA256.equals(NativePatch.sha256(lib))) return false;
            JSONObject manifest = new JSONObject(read(manifestFile));
            JSONObject source = manifest.optJSONObject("source");
            if (source == null) return false;
            for (String name : NativePatch.LIBRARIES) {
                String expected = source.optString(name, "");
                String current = sourceHash(context, name);
                if (expected.isEmpty() || !expected.equals(current)) return false;
                if (NativePatch.NATIVELIB.equals(name)) {
                    if (!NativePatch.ORIGINAL_SHA256.equals(current)) return false;
                } else {
                    File cached = new File(dir, name);
                    if (!cached.isFile() || !current.equals(NativePatch.sha256(cached))) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void copyLibraries(Context context, File dir) throws Exception {
        try (ZipFile zip = new ZipFile(context.getApplicationInfo().sourceDir)) {
            for (String name : NativePatch.LIBRARIES) {
                ZipEntry entry = zip.getEntry("lib/arm64-v8a/" + name);
                if (entry == null) throw new IllegalStateException("missing " + name);
                File out = new File(dir, name);
                try (InputStream in = zip.getInputStream(entry)) {
                    NativePatch.copy(in, out);
                }
            }
        }
    }

    private static String sourceHash(Context context, String name) throws Exception {
        try (ZipFile zip = new ZipFile(context.getApplicationInfo().sourceDir)) {
            ZipEntry entry = zip.getEntry("lib/arm64-v8a/" + name);
            if (entry == null) return "";
            try (InputStream in = zip.getInputStream(entry)) {
                return NativePatch.sha256(in);
            }
        }
    }

    private static void writeManifest(File dir, Map<String, String> sourceHashes) throws Exception {
        JSONObject source = new JSONObject();
        for (Map.Entry<String, String> entry : sourceHashes.entrySet()) {
            source.put(entry.getKey(), entry.getValue());
        }
        JSONObject root = new JSONObject();
        root.put("source", source);
        root.put("patched", NativePatch.PATCHED_SHA256);
        try (FileOutputStream out = new FileOutputStream(new File(dir, MANIFEST))) {
            out.write(root.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static boolean swap(File temp, File dir) {
        File old = new File(dir.getParentFile(), "native.old");
        deleteRecursive(old);
        if (dir.exists() && !dir.renameTo(old)) {
            return false;
        }
        if (!temp.renameTo(dir)) {
            if (old.exists()) old.renameTo(dir);
            return false;
        }
        deleteRecursive(old);
        return true;
    }

    private static void loadDependencies(File dir, Method load) {
        for (String name : NativePatch.LOAD_ORDER) {
            if (LOADED.contains(name)) continue;
            File lib = new File(dir, name);
            if (!lib.isFile()) continue;
            try {
                load.invoke(null, lib.getAbsolutePath());
                LOADED.add(name);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String read(File file) throws Exception {
        byte[] data = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int offset = 0;
            int read;
            while (offset < data.length && (read = in.read(data, offset, data.length - offset)) > 0) {
                offset += read;
            }
        }
        return new String(data, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Load the compatibility library before the target submits its first brush
     * frame. The target image, its paired depth attachment and only
     * framebuffers referencing them get one extra physical column; the
     * application's logical canvas/renderArea and all shader code remain
     * unchanged.
     */
    private static void armCompat(Context context) {
        if (compatArmed) return;
        compatArmed = true;
        try {
            String apk = findModuleApkPath();
            File so = null;
            if (apk != null) {
                File candidate = new File(new File(apk).getParentFile(),
                        "lib/arm64/libhicreate_compat.so");
                if (candidate.isFile()) so = candidate;
            }
            if (so == null) {
                Log.e(TAG, "COMPAT_LIB_ABSENT apk=" + apk);
                compatArmed = false;
                return;
            }
            System.load(so.getAbsolutePath());
            // Do not use target context DisplayMetrics: it may exclude system
            // bars (observed 2800x1720 vs real 2800x1752). The real display
            // metrics are rotation-independent because native matches either
            // width/height ordering of the logical canvas.
            DisplayManager dmgr = (DisplayManager) context.getSystemService(
                    Context.DISPLAY_SERVICE);
            Display disp = dmgr.getDisplay(Display.DEFAULT_DISPLAY);
            Display.Mode mode = disp.getMode();
            int realW = mode.getPhysicalWidth(), realH = mode.getPhysicalHeight();
            boolean ok = armCompatNative(realW, realH);
            android.util.DisplayMetrics appDm = context.getResources().getDisplayMetrics();
            Log.i(TAG, "COMPAT_RESULT armed=" + ok + " logical="
                    + realW + "x" + realH + " appMetrics="
                    + appDm.widthPixels + "x" + appDm.heightPixels + " lib=" + so);
            if (!ok) compatArmed = false;
        } catch (Throwable t) {
            compatArmed = false;
            Log.e(TAG, "COMPAT_ARM_FAILED", t);
        }
    }

    /** Locate this module's APK from the injected module class loader. */
    private static String findModuleApkPath() {
        try {
            ClassLoader cl = NativeCompat.class.getClassLoader();
            Object pathList = null;
            for (Class<?> c = cl.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("pathList");
                    f.setAccessible(true);
                    pathList = f.get(cl);
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (pathList == null) return null;
            String text = String.valueOf(pathList);
            int idx = text.indexOf("com.orynnx.hicreatehook");
            if (idx < 0) return null;
            int start = text.lastIndexOf("/data/app/", idx);
            int alt = text.lastIndexOf("zip file ", idx);
            if (alt >= 0 && (start < 0 || alt > start)) {
                start = alt + "zip file ".length();
            }
            if (start < 0) return null;
            int end = text.indexOf('!', start);
            if (end < 0) end = text.indexOf(',', start);
            if (end < 0) end = text.indexOf(']', start);
            if (end < 0) end = text.length();
            String path = text.substring(start, end).trim();
            if (path.startsWith("\"") && path.endsWith("\"")) {
                path = path.substring(1, path.length() - 1);
            }
            return path;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursive(child);
        }
        file.delete();
    }
}
