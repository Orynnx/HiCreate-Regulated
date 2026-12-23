# 1.0.3-alpha-release：应用内取色器（非华为设备）

[返回首页](../README.md) · [笔刷修复记录](BRUSH-REPAIR.md) · [Hook清单](HOOKS.md)

## 问题根因

原版`ColorPickerPopupWindow.R0()`依赖华为系统取色服务：

- `T0()`调用`ColorUtils.i()`检查`hw_support_color_picker`；非华为设备为`false`，
  `GlobalColorPickHelper L`保持`null`。
- 但可见的取色器入口仍能通过状态回调进入`R0()`；`R0()`延迟调度`s1()`，
  `s1()`执行`L.f(...)`时对空helper解引用，导致`WorkActivity`延迟崩溃。

早期移植稿只做禁用/防崩溃；1.0.3在helper缺失时替换为真正可用的应用内取色器。

## 实现

文件：`app/src/main/java/com/orynnx/hicreatehook/features/InAppColorPicker.java`
入口：`ColorPickerCompatHooks`只hook`R0`；`T0`仍保持原行为，不隐藏可见入口。

### 触发

- `helper L != null`（华为设备/系统服务存在）：完全不接管，原流程保持。
- `helper L == null`：`R0`的before hook在目标主线程启动`InAppColorPicker.start()`，
  `setResult(null)`跳过原方法（不创建延迟NPE Runnable）。

### 进入取色模式

1. 调用原弹窗的`F0(true)`与`Z1(true)`（`Z1`会`dismiss()`颜色面板）。
2. 临时关闭目标`GestureEngine`并关闭`SelectedRegionEngine`选择抗锯齿线；
   透明全屏`OverlayView`加到当前Activity的`DecorView`最上层，拦截全部触摸，
   避免操作穿到画布或工具栏。
3. 等弹窗关闭（至少220ms，随系统动画缩放调整）后捕获应用自身内容，不截图外部屏幕。

### 两路捕获与合成（关键）

- **`PixelCopy(Window)`**只得到Activity窗口层；真机上`Window`在画布区域为透明，
  直接采样会得到`#000000`（首版已验证并废弃）。
- 目标画布由`com.huawei.hicreate.app.workedit.view.VulKanSurfaceView`
  （继承`SurfaceView`，2800×1752）承载，属于独立原生Surface。
- 遍历DecorView找到**面积最大的可见且Surface有效的`SurfaceView`**，对它调用
  `PixelCopy.request(surfaceView, bitmap, ...)`，得到真实Vulkan画布渲染像素。
- 以白色为底，将SurfaceView位图按其在Decor上的偏移绘制到合成位图；再把
  `PixelCopy(Window)`的UI层叠在上面。这样：
  - 画布笔迹、白底/纸面颜色来自原生Surface；
  - 工具栏/按钮等UI颜色来自窗口层；
  - 合成快照与用户当前看到的应用内画面坐标一致。
- 若没有可用`SurfaceView`或任一`PixelCopy`失败：直接取消并提示，不把窗口层的
  透明/黑色误当颜色应用。

### 取色浮层与放大镜

- 快照完成后显示透明悬浮层（不是系统悬浮窗，无`SYSTEM_ALERT_WINDOW`），顶部有
  简短提示`应用内取色 · 点击画面取色 · 点顶部取消`；点击顶部提示区域取消。
- 按住/拖动时，按触摸坐标从快照取像素：
  - 在指尖上方显示约8倍放大镜（遮挡边缘时自动翻到下方）；
  - 放大镜内有十字线，指尖位置有双描边环形指示；
  - 顶部提示变为`#RRGGBB · 松开取色`。
- `ACTION_UP`时从快照采样最终像素，统一生成不透明ARGB（`0xFFRRGGBB`）。
- 无`MediaProjection`、无录屏弹窗、无系统取色服务、无跨应用屏幕捕获。

### 颜色回写

松手后完全复用目标应用自身的原版回调链：

1. `Z1(false)`复位弹窗取色状态；
2. 读取`ColorEntity j`原颜色；相同则只恢复状态，不重复回调；
3. `j.setRgb(pickedRgb)`；
4. 依次调用原`ColorPickerPopupWindow.I0(j)`、`K0(j)`、`J0(j)`，与华为helper正常
   取色后的回调一致，更新颜色面板、当前画笔颜色与持久化。

随后移除浮层、回收位图、恢复`GestureEngine`与选择状态，并Toast已应用色值。
取消（顶部提示/ACTION_CANCEL/返回键）不修改颜色，只恢复状态。

## 真机验证（SM-X800 / One UI 8 / 天生会画12.4.2.330）

测试画布为自动化历史测试作品`未命名500`（三组蓝色条，当前色初始`#296BAC`）：

| 步骤 | 观察/日志 | 结果 |
|---|---|---|
| 点击取色器 | `click helper=false` → `in-app-picker=true` → `snapshot=2800x1752`；`surface ... VulKanSurfaceView 2800x1752 at=0,0` | 进入应用内取色，无崩溃 |
| 点顶部提示取消 | `cancelled reason=hint-tap`；当前色圆点仍蓝、画布仍可绘制 | 取消不改色 |
| 按白色空白区 | 放大镜显示真实白色；`tap=(2000,1200) sampled=#FFFFFF previous=#296BAC applied=true` | 白底正确采样并回写 |
| 取色后查看工具栏 | 当前颜色圆点由蓝变白，画布/面板可继续使用 | 颜色已应用 |
| 重新打开颜色面板 | Hex由`#296BAC`更新为`#FFFFFF`，双色预览同步变白 | 面板/状态同步 |
| 取蓝色条 | 采样`#296BAC`并回写；工具圆点恢复蓝色；后续可正常绘制蓝色笔迹 | 画布颜色准确 |
| 再打开颜色面板 | Hex恢复`#296BAC`，当前色/历史色预览同步；测试画布保持原三组蓝条 | 取色不修改画布 |

注意：截图/日志位于开发机`compat-validation-20261118/`，不随源码仓库分发。

## 界面证据

按住蓝色条时的应用内取色浮层：顶部hex提示、指尖环、约8倍放大镜（圆形区域显示真实画布像素，不把提示/放大镜自身采进去）。

![应用内取色放大镜：采样蓝色条显示 #296BAC](images/inapp-picker-magnifier.png)

取色完成并重新打开颜色面板：当前色、Hex、历史色预览同步为`#296BAC`。

![取色后颜色面板显示 #296BAC 与蓝色当前色](images/inapp-picker-panel.png)

## 范围与限制

- 仅采样**目标应用自己的**可见窗口/画布，不能取状态栏、其他App或系统界面颜色。
- 是点击后约220ms的静态快照取色；对静态绘画画布正确。若取色期间画布有动画/
  视频播放，放大镜和最终值来自进入取色时的快照，不代表松手瞬间的新帧。
- 依赖目标版本的`VulKanSurfaceView`/`SurfaceView`架构；其他版本不保证。找不到
  可捕获Surface时会安全失败并提示，不会错误设为黑色。
- 取色器顶部提示会占用屏幕顶部中央一小块区域；点击该区域是取消而非取色。
- 画笔绘制使用的原生颜色混合/空间转换不在本功能范围；本功能按画面采样到的
  sRGB显示色作为`ColorEntity`的新RGB，再走原版设色回调。
- 原华为设备上`GlobalColorPickHelper`存在时不会启用本替代实现。
