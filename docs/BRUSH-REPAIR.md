# 1.0.3-alpha-release：强烈笔刷彩点修复、应用内取色器与设置开关

## 1. 交付

- 目标：原版天生会画 `com.huawei.hicreate` `12.4.2.330`，SM-X800 / Adreno 730 /
  Vulkan driver `0x80267062`，Android 16 / One UI 8。
- 模块：`1.0.3-alpha-release`，versionCode `10003`（接续 `origin/main` 的 `1.0.2` / `10002`）。
- APK：`dist/HiCreate-Regulated-1.0.3-alpha-release/HiCreate-Regulated-1.0.3-alpha-release.apk`
- SHA-256：`0BC06EFE381064227D2575AC9F5D5C5972F9006BEE06016863892893447F6052`
- 开发主线：`main` 基于 GitHub `origin/main`（v1.0.2），保留原有启动兼容与
  Miuix/Glasmio 状态页；旧本地main历史归档在 `archive/local-main-967edaf`，
  旧实验工作区归档在 `wip/pre-integration-20261223`。

## 2. 代码改动

### 2.1 取色器：从防崩溃到应用内取色实现

- 新增 `features/ColorPickerCompatHooks.java`，在 `LegacyHooks.installLate()`
  中安装。
- 前置校验 `ColorPickerPopupWindow.L/R0/T0` 与 `GlobalColorPickHelper.f(...)`，
  不匹配目标结构时不触碰。
- 早期移植稿只拦截空helper点击，按钮不响应；1.0.3改为真正可用的应用内取色器，
  详见[COLOR-PICKER.md](COLOR-PICKER.md)。
- `helper L != null`：华为原流程完全保留。
- `helper L == null`：`R0` before hook在主线程启动`InAppColorPicker`并跳过原方法
  （不创建延迟NPE Runnable）。取色器只在失败时走原来的隐藏/禁用保护。
- `InAppColorPicker`关闭颜色弹窗，用`PixelCopy(Window)` + 最大可见
  `VulKanSurfaceView`的`PixelCopy(SurfaceView)`合成应用自身快照，显示透明
  取色层与约8倍放大镜；松手采样快照，调用原`ColorEntity.setRgb`与
  `I0/K0/J0`回调设色。不需要MediaProjection/录屏授权/悬浮窗权限。
- 真机（1.0.3）：`VulKanSurfaceView 2800x1752 at=0,0`被正确捕获；
  取白底`sampled=#FFFFFF previous=#296BAC applied=true`，取蓝色条
  `sampled=#296BAC applied=true`；顶部提示取消`cancelled reason=hint-tap`
  不改色；PID全程保持、无NPE/FATAL。

### 2.2 强烈笔刷彩点

- 37项基础补丁与 `libnativelib.so` 哈希门控不变；不采用旧mode7回退、不改
  shader/滤色/裁边/画布尺寸。
- 新增 `native/compat/` 源码与构建脚本，产出
  `app/src/main/jniLibs/arm64-v8a/libhicreate_compat.so`。
- 伴生库只处理全尺寸RGBA16F颜色与D16深度目标（2800×1752→2801×1752）及可安全
  扩宽的关联FBO；逻辑画布、renderArea、原版着色/叠色/颗粒保留。
- 安全边界：vendor整文件SHA-256 + 6入口16字节guard；动态链表、destroy回收、
  handle复用清理；FB逐附件追踪/尺寸校验，混合附件拒绝扩宽。
- 模式匹配是资源级：追踪确认普通均匀线笔复用强烈2B笔同一组目标image/view，
  FBO/RP不同。不能按笔刷模式开关共享资源；普通笔ON/OFF差异在OFF自身重复波动内。

### 2.3 设置开关

- 状态页两种主题（Miuix / Glasmio）新增“笔刷效果损坏修复”开关，默认开启。
  简短说明：“修复部分 Adreno GPU 的笔刷彩点；重启天生会画生效”。
- 模块进程通过 `libxposed:service` 的 `XposedService.getRemotePreferences`
  写入framework远程偏好；目标进程通过 `XposedInterface.getRemotePreferences`
  读取同一组`module_settings/brush_repair_enabled`。本地SharedPreferences仅作UI
  镜像/未绑定前排队回退。
- 真机：
  - 默认/开启：`COMPAT_SETTING source=remote enabled=true` → `COMPAT_OPTION requested=true affectedGpu=true` → `COMPAT_VENDOR_VERIFIED sha256=12781…` → `COMPAT_HOOKS ...=0` → `COMPAT_ARMED`。
  - UI关闭：模块日志`remote preferences updated brush repair=false`；目标重启后`COMPAT_SETTING source=remote enabled=false`、`COMPAT_OPTION requested=false affectedGpu=true`，**无**`COMPAT_ARMED/VENDOR/HOOKS/EXPAND`，只保留取色器等普通Java Hook。
  - UI重新开启：`remote preferences updated brush repair=true`；目标重启恢复arming与实际扩容。
  - 开关仅控制原生兼容，不关闭取色器/启动等其它兼容Hook。

## 3. 关键真机证据（1.0.3主线构建）

### 3.1 默认开启

- 安装后设备实际`base.apk`SHA与交付一致（安装路径hash变化属正常）。
- 日志：`COMPAT_VENDOR_VERIFIED sha256=12781cd1…b55051`、六hooks全0、
  `COMPAT_ARMED waited_ms=120`；打开空白画布出现
  `COMPAT_EXPAND_IMAGE format=124 logical=2800x1752 physical=2801x1752` 与 format97对应项。
- 在默认开启新建“屏幕”画布绘制强烈2B笔：
  - 慢1000ms ROI非白15,814，饱和异常色0；
  - 快40ms非白11,247，异常色0；
  - 短快20ms非白2,165，异常色0；
  - undo后笔迹消失，redo截屏SHA与draw完全相同
    （draw/redo `453de33e2a9b`），diff为空；全程无FATAL。

### 3.2 ON/OFF对照（对照包不属于最终交付）

- OFF对照包：`compat-control-off`，同`COMPAT_EXPAND`构建、关闭mode7回退、仅无hook
  4KB伴生库；日志`hooks=none expansion=disabled fallback7=disabled`。
- 同一空白画布、同一输入：
  - 强笔慢单遍：ON异常0；OFF run1有14个红/绿/黄/近洋红散点（run2慢笔偶0）。
  - 同坐标重复3次：ON 0/0/0；OFF run1 28→43→64，run2 47→49→52。
  - 快划5条：ON 0；OFF run1短快20ms 134个，run2共1,250个（fast40 869、fast35 47、diag30 226、fast20 108）。
  - OFF undo移除后redo再出现异色噪点且与首次draw不同；ON undo/redo逐像素一致。
- 外观：ON与OFF均保留强烈2B干刷毛竖向纹理、明暗颗粒、边缘衰减和重复叠色变黑。
  ON未退回平滑均匀效果；数值上ON略深/更紧实（慢笔可见亮度均值57.27 vs OFF run2
  59.35，标准差85.37 vs84.21；暗像素11,547 vs11,357）。ON与OFF非像素恒等，
  归因于原路径缺陷随机性及2801宽采样相位差异；本机无无缺陷参照设备，结论限定为
  “干边/颗粒/叠色模式保留，存在小幅亮度/纹理差异”。
- 普通均匀线笔：ON/OFF均无异常色；非白面积与ON-OFF差异均落在OFF两次重复波动内
  （慢68,023/67,829/68,183；重复140,218/139,689/140,135；快194,313/193,181/198,051），
  未检出回归。

### 3.3 边角/保存重开/旋转

- 50%缩放后画布矩形x700–2099×y438–1313；四边+四角强笔全部在画布抗锯齿边界内，
  越界0、异常色0；首列x700、末列x2099、首行y438、末行y1313均被墨迹覆盖。
- 保存重开：100%重开保留，重新设50%后与保存前画布**diff=0、最大通道差0**（仅工具栏undo
  按钮区域不同）。
- 0°竖屏旋转后新画强笔diff22,575px、异常0；应用旋转/冷启动仍用横屏逻辑缓冲，
  实际扩容仍2800×1752→2801×1752。未实测到原生竖向目标1752×2800→1753×2800；
  该测试范围已如实记录。

### 3.4 历史样本与旧诊断

- 设备相册保留本次自动化测试新增样本：501=OFF run2彩点画布、500/499=OFF普通笔、
  498=ON普通笔、497=ON强+普通、496=OFF run1彩点已写入图层的样本、495=ON边角样本、
  494=ON竖幅旋转样本。它们不是用户原画；修复不追溯清除图层内旧坏像素。
- 旧诊断库/guard资产未进入新APK；DEX与伴随库均无`debug.hicreate/MARK_INJECT/
  TRACE_/diag-alpha-guard/libhicreate_diag`。旧诊断默认洋红仅保留“高度疑似”，
  未回装旧失败包取配对证据。

## 4. 构建与测试

```text
./native/compat/build-compat.ps1
gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleRelease --console=plain
```

最终Release APK构建成功；APK内仅额外包含`libhicreate_compat.so`（另有Compose/
Glasmio运行时so），无诊断库或guard资产。完整原始日志/截图位于开发机
`compat-validation-20261118/`，不随源码仓库分发。
