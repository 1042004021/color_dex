# color_dex — 外接屏触控板桌面

面向 **小米15 (PMA110) / ColorOS 17.0.1 Beta2 / Android 17** 的外接显示器（雷鸟 AR 眼镜 USB-C）桌面模式增强方案：

- 外接屏进入独立桌面模式，可全屏启动应用；
- 手机屏变成纯黑触控板（隐藏状态栏、降低亮度、单手单指盲操）；
- 虚拟鼠标指针绑定到外接屏，并尽量限制在外接屏范围内；
- 退出触控板或断开外接屏后恢复系统导航模式、指针样式和识屏设置。

> 当前状态（2026-12-22）：主要功能已实现并安装测试；最新一版指针边界修复（`CursorHelper` 实测光标位置 + 校准 + 安全边距 + 周期校正）已编译安装，但还没有在雷鸟眼镜上做最终验证，详见 `docs/DEBUG.md`。

## 目录结构

```
touchpad/                 Android 触控板 App 源码
  src/dev/touchpad/
    TouchpadActivity.java 主界面 / 黑屏 / 系统设置保存恢复 / PadView 手势
    Pointer.java          uinput 虚拟鼠标 + 光标位置反馈与边界夹紧
    CursorHelper.java     root app_process 查询系统真实光标位置
    BindHelper.java       root app_process 绑定虚拟鼠标到外接屏 uniqueId
    DesktopActivity.java  外接屏桌面应用网格 / 全屏启动 / 返回拦截
    TouchpadService.java  前台服务 / 外接屏检测 / 设置兜底恢复
    BootReceiver.java     开机广播
    PadCallbacks.java     手势回调
  AndroidManifest.xml
  build.sh                构建脚本（产物 touchpad/build/touchpad.apk）
xposed/                   LSPosed 模块
  src/dev/touchpad/xposed/Hook.java
  stubs/                  编译用 Xposed API 桩
  libs/api-82.jar
  build.sh                构建脚本（产物 xposed/build/touchpad-xposed.apk）
scripts/desktop_mode.sh   开机脚本（桌面模式设置 + 解锁后启动服务）
dist/                     当前构建出的 APK
docs/DEBUG.md             调试记录与已知问题
```

## 环境要求

- 手机：小米15（PMA110），ColorOS 17.0.1 Beta2 / Android 17（API 37）
- 已解锁 Bootloader，KernelSU root
- LSPosed（Zygisk）已启用
- 外接显示器 / 雷鸟 AR 眼镜（USB-C DP，1920x1200）

## 安装步骤

1. **桌面模式设置与开机自启**
   ```bash
   adb push scripts/desktop_mode.sh /data/local/tmp/desktop_mode.sh
   adb shell su -c "cp /data/local/tmp/desktop_mode.sh /data/adb/service.d/desktop_mode.sh && chmod 755 /data/adb/service.d/desktop_mode.sh"
   ```
   脚本会设置：
   - `force_desktop_mode_on_external_displays=1`
   - `enable_freeform_support=1`
   - `force_allow_on_external=1`
   - `force_resizable_activities=1`
   - `mirror_built_in_display=0`
   - 等待解锁后启动 `dev.touchpad/.TouchpadService`（带重试，因为 FBE 解锁前服务不可用）

2. **安装触控板 App 与 LSPosed 模块**
   ```bash
   adb install -r dist/touchpad.apk
   adb install -r dist/touchpad-xposed.apk
   ```
   在 LSPosed 管理器中启用“触控板桌面增强”，作用域勾选 **系统界面 (`com.android.systemui`)**，然后重启手机。

3. **使用**
   - 重启后先解锁手机；
   - 插上雷鸟眼镜后服务检测到外接屏，会自动启动手机黑屏触控板；
   - 拔掉眼镜/退出后自动恢复系统设置与普通桌面。

## 手势说明（单手单指）

| 操作区域 | 手势 | 功能 |
|---|---|---|
| 中间区域 | 单指移动 | 移动鼠标指针 |
| 中间区域 | 单指轻触 | 鼠标左键 |
| 中间区域 | 双击并按住拖动 | 按住左键拖动 |
| 左/右边缘 | 单指上下滑 | 垂直滚动 |
| 左/右边缘 | 单指向内横滑 | 返回（轻触无动作，防误触） |
| 底边缘 | 单指左右滑 | 水平滚动（视频进度） |
| 底边缘 | 单指上滑 | 回到桌面应用网格 |
| 底边缘 | 单指轻触 | 鼠标左键 |
| 双指 | 滚动 / 轻触 | 滚动 / 鼠标右键 |
| 三指 | 轻触 | 回到桌面应用网格 |
| 四指 | 轻触 | 返回 |
| 三指 | 长按约 1.5 秒 | 退出触控板并恢复系统 |

握持时手掌/边缘误触：PadView 会按主触点 id 跟踪，把落在屏幕边缘握持区的额外触点忽略；若握持先碰到边缘，再把中间手指放上来，会自动切换到中间手指。

## 实现要点

### 1. 桌面模式与内置屏隔离
- 外接屏桌面模式由系统设置开启；
- LSPosed 模块 hook `DesktopStateImpl.isDesktopModeSupportedOnDisplay`，让内置屏（displayId 0）不进入桌面模式，手机屏保持普通全屏触控板。

### 2. Launcher 崩溃修复
- ColorOS Launcher 在外部屏桌面模式任务变化时会因空的 `GroupedTaskInfo` 触发 `Task$TaskKey.<init>(TaskInfo)` NPE 反复崩溃，进而导致 SystemUI/系统重启；
- LSPosed 模块 hook `RecentTasksController.getRecentTasks`，过滤 `getTaskInfo1() == null && getTaskInfo2() == null` 的空任务组。

### 3. 指针绑定与边界（最新修复，待最终验证）
- `BindHelper` 通过 root `app_process` 调用 `IInputManager.addUniqueIdAssociationByDescriptor`，把 uinput 虚拟鼠标绑定到外接屏 `uniqueId`；
- `CursorHelper` 通过 `IInputManager.getCursorPositionInPhysicalDisplay(displayId)` 实时读取系统真实光标位置；
- `Pointer.calibrate()`：绑定后把指针移到外接屏中心，测量系统对相对移动的实际缩放比例；
- `Pointer.moveClamped()`：按真实像素移动并保留 `EDGE_MARGIN = 16px` 安全边距；
- 每次触摸开始与移动过程中每 120ms 用真实光标位置校正；如发现指针离开外接屏会自动拉回；
- 根本原因：外接屏在手机上方（`position=top` 且水平居中），旧版相对坐标追踪与实际初始位置/缩放不一致，指针滑到底边会进入下方手机屏，系统触发 `notifyPointerDisplayIdChanged: pointer displayId set to 0` 并取消 TouchpadActivity 的触摸流，表现为“断触”。

### 4. 系统设置保存与恢复
触控板激活时保存并在退出/断屏/服务兜底时恢复：
- `secure navigation_mode`（临时切换为 0，退出恢复原值，默认 2）
- `system pointer_fill_style=0`（黑色填充）
- `system pointer_stroke_style=0`（白色描边）
- `system pointer_scale=1.5`
- `system close_direct_touch_class_name=dev.touchpad.TouchpadActivity`（识屏豁免）
- `system direct_service_field=0`（临时关闭 ColorOS 识屏服务）
- `secure oplus_home_button_wake_up_ocr_enable=0`
- `secure oplus_home_handle_wake_up_ocr_enable=0`

原始值保存在 SharedPreferences，服务启动/断屏时会兜底恢复，防止重启后残留。

### 5. 应用全屏与返回
- 桌面网格 `DesktopActivity` 点击应用使用 `am start --display <id> --windowingMode 1 -n pkg/act` 全屏启动；
- `DesktopActivity` 注册 `OnBackInvokedCallback` 并拦截返回，避免返回关闭桌面应用列表；
- 桌面网格自身也在外接屏以 `--windowingMode 1` 启动。

## 构建

环境：Android SDK（build-tools 37.0.0、platforms/android-36），JDK 8。

```bash
# 触控板 APK
cd touchpad && ./build.sh
# Xposed 模块
cd ../xposed && ./build.sh
```

脚本内 SDK 路径写死为 `/home/elder/Android/Sdk`，在不同机器上请自行修改。

## 调试

```bash
# 看触控事件、指针校准、LSPosed 空任务过滤
adb logcat -v time | grep -E "TouchpadPad|Touchpad\\(|TouchpadXposed|InputDispatcher.*Canceling|notifyPointerDisplayIdChanged"
```

详细调试记录见 [`docs/DEBUG.md`](docs/DEBUG.md)。
