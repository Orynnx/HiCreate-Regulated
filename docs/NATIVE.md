# 原生兼容（libnativelib.so）

目标 APK 使用 `android:extractNativeLibs="false"`，ARM64 库直接从
`base.apk!/lib/arm64-v8a/` 加载，应用目录下没有可替换的已解压副本。模块不修改
APK，也不写 `/data/app`。

模块在目标进程内创建一份应用私有副本，校验、打补丁，然后把
`System.loadLibrary("nativelib")` 的请求在 Runtime 层重定向到副本。

不能直接 Hook 带有 `@CallerSensitive` 的 `System.loadLibrary`：即使回调放行，
Hook 桥也可能改变 Android 识别的调用方和 linker namespace。当前仅 Hook
`Runtime.loadLibrary0(Class, String)`，且要求库名为 `nativelib`、调用方属于目标
ClassLoader 或其子加载器。厂商库和其他库保留原始 caller，不绕过 MIUI provider。

> 这仍然要求模块运行在 LSPosed 中；常规 LSPosed 需要 root 和 Zygisk/同等
> 注入环境。原生补丁本身不额外申请 root 权限。

## 流程

```text
HiCreateApplication.onCreate
  └─ StubDex 注入完成
      └─ NativeCompat.install(context, appLoader)
          └─ Hook Runtime.loadLibrary0(Class, String)（调用方已解析）
              ├─ files/native 缓存有效 -> 加载缓存副本
              └─ 缓存失效
                  ├─ 从目标 APK 复制 16 个 ARM64 库到 files/native.tmp
                  ├─ 校验 libnativelib.so SHA-256 == 原版哈希
                  ├─ 打 37 处补丁
                  ├─ 校验补丁后 SHA-256 == 预期哈希
                  ├─ 写入 manifest.json（来源和补丁后哈希）
                  ├─ 原子替换 files/native
                  └─ 按依赖顺序加载，再加载补丁后的库
```

复制、哈希或补丁任一步失败都会删除临时目录并回退到原版
`System.loadLibrary`，不会把未知库当作可打补丁目标。

## 哈希门控

```text
原版 libnativelib.so
3CE153F4901CD40B2B3D164B0D345997F688E9AB329B5498CC3BC1D16A285E48

补丁后 libnativelib.so
B505EEA91BB28C171CCA626A544E9EE1010DC40900B0FC7EBAC76B6161934725
```

只支持原版 APK。已经包含补丁后 `libnativelib.so` 的重打包 APK 不属于支持输入。

## 补丁表

共 37 项：

- 10 个基础兼容补丁；
- 18 个设备字符串门；
- 9 个 API/等级门。

这些补丁用于避免相关滤镜进入三秒 `_Exit(0)` 路径，其余原版行为保持不变。

## 缓存

`files/native/manifest.json` 记录来源库哈希和补丁后哈希。下次启动时重新校验
缓存库与目标 APK 中的来源库；哈希或补丁表变化会使缓存失效并重建。

## Adreno 730 强烈笔刷伴生兼容（`libhicreate_compat.so`）

源码、构建脚本与完整范围见 [`native/compat/README.md`](../native/compat/README.md)。

- 仅针对受支持设备/驱动：Adreno 730 + 特定 `vulkan.adreno.so`（SHA-256
  `12781cd1ef0b4bc5fceacd83722d39594005b5e259d44e976b98e41324b55051`，
  Vulkan driver `0x80267062`）。伴生库在patch前校验整个vendor文件SHA-256
  以及6个入口的原16字节指令；任一不匹配则拒绝patch。
- 由状态页“笔刷效果损坏修复”控制；默认开启，跨进程经libxposed远程偏好
  `module_settings/brush_repair_enabled` 传递。关闭或非受支持GPU不加载该库，
  保留原版渲染路径。开关在目标应用下次启动时生效。
- 仅把全尺寸RGBA16F颜色目标（format97/usage覆盖0x97）与配对D16深度
  （format124/usage覆盖0x26）的物理宽度+1（2800×1752→2801×1752），
  renderArea/逻辑画布/原shader/混合公式不变。
- FBO只有在其所有附件均有追踪记录且可用物理尺寸≥新宽度时才+1；混合未扩附件
  的FBO被拒绝（`COMPAT_FB_REFUSE`）。image/view用动态链表记录，create时清除
  复用handle旧记录，destroy hooks回收image及关联view。
- 不修改 `libnativelib.so` 的37项基础补丁表，不启用旧mode7回退。无诊断属性、
  无读回/清屏/marker/shader替换。
- 模式匹配是资源级的：普通均匀线笔与强烈2B笔实测共用同一组目标image/view；
  不能按笔刷模式切共享资源。普通笔ON/OFF输出差在OFF自身run-to-run波动内。
- 旧版图层的坏像素不会被追溯修复，需在开启修复后新绘制或撤销/重绘。

## 失败行为

- 原版哈希不匹配：不改动，回退原版加载。
- 补丁后哈希不匹配：删除临时副本，回退。
- 复制或权限失败：删除临时副本，回退。
- 目标应用更新导致库哈希变化：回退，等待更新补丁表和哈希门控。
- 不写模块日志或 `report.json`；失败不会产生模块侧诊断文件。
