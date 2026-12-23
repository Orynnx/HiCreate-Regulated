# Adreno 730 brush-repair companion (`libhicreate_compat.so`)

This directory is the complete source for the native library packaged at
`app/src/main/jniLibs/arm64-v8a/libhicreate_compat.so`. It contains no
diagnostic, property-controlled, readback, shader-replacement or marker code.

## What it does

For the exact Adreno 730 driver build identified below, the stock brush engine
creates a full-size high-precision brush target:

- RGBA16F colour image: Vulkan format 97, usage covering `0x97`;
- D16 depth image: Vulkan format 124, usage covering `0x26`.

On the affected driver this target family produces coloured speckles in strong
pencil strokes. When the user has **笔刷效果损坏修复** enabled, the library:

1. verifies the vendor binary SHA-256 and the original 16 instruction bytes at
   every patched entry;
2. lets only the full logical-size images above be created one physical column
   wider (`W+1 × H`), using a local copy of the Vulkan create-info;
3. records every image/view with its actual physical extent;
4. widens a framebuffer by one only when at least one attachment is an expanded
   view **and every attachment is tracked and has enough extent**; mixed
   attachments that would overrun are refused;
5. removes image/view records on destruction and on handle reuse.

The app's logical canvas, `renderArea`, viewport, shaders and blending are not
changed. The matcher is resource-based; other brush modes that share the same
target image/view (observed for the normal uniform pencil) reuse the expanded
allocation and are covered by the same validation. No brush-mode shortcut is
used.

## Verified scope

- Device: Samsung Galaxy Tab S8+ SM-X800, Adreno 730.
- Vendor library: `/vendor/lib64/hw/vulkan.adreno.so`
- Vendor SHA-256:
  `12781cd1ef0b4bc5fceacd83722d39594005b5e259d44e976b98e41324b55051`
- Vulkan driver version: `0x80267062` (Qualcomm 512.615.98).
- Target: 天生会画 12.4.2.330.

If the vendor file hash or any entry instruction differs, nothing is patched.
Other GPUs/driver builds keep their stock rendering path. Native targets are
only observed to be created for the landscape 2800×1752 layout in this app;
rotating the device rotates the composited output rather than creating a
portrait native target.

## Build

Windows (PowerShell):

```powershell
./native/compat/build-compat.ps1
```

Linux/macOS:

```sh
sh native/compat/build-compat.sh
```

The scripts use Android NDK r28 (`ANDROID_NDK_HOME`, or the newest NDK under
`ANDROID_HOME/ndk`) and emit the prebuilt library consumed by Gradle. The final
APK is built with:

```powershell
./gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleRelease --console=plain
```

Release signing uses `HICREATE_RELEASE_*` environment variables; the proprietary
Huawei runtime payload is supplied via `-PassetsDir=...` or `local-assets/`.
