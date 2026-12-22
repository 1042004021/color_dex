# 调试记录（2026-12-22）

## 设备与环境

- 小米15 PMA110，ColorOS 17.0.1 Beta2 / Android 17 / API 37
- KernelSU root + LSPosed；无线 ADB `172.16.41.193:5555`
- 外接屏：雷鸟 AR 眼镜（DP，1920x1200，displayId 3）；手机屏 1200x2670（displayId 0）
- 显示拓扑：`Display {id=0, position=left}`，`Display {id=3, logical width=1920, logical height=1200, position=top, offset=-835.29095}`
  - 即外接屏在手机上方且水平居中；换算到外接屏像素，手机屏对应外接屏底部 x≈909..1365 区域。

## 已解决的关键问题

### 1. 打开/返回桌面应用时 SystemUI/Launcher 反复崩溃

日志证据：
- ColorOS Launcher 出现 `NullPointerException` @ `Task$TaskKey.<init>(TaskInfo)`，`Crash-Tag: On-External-Display=Yes`；
- 原因是外部屏桌面模式任务变化时 recents 列表出现空的 `GroupedTaskInfo`（两个 TaskInfo 都为 null）。

修复：
- LSPosed 模块 hook `com.android.wm.shell.recents.RecentTasksController.getRecentTasks`，过滤空 `GroupedTaskInfo`；
- 日志确认输出 `TouchpadXposed: dropped empty GroupedTaskInfo`，之后测试未再出现 launcher 崩溃。

### 2. 握持手机边缘导致断触

现象 + 日志：
- 握持时边缘会多出触点，旧 PadView 按 pointerCount 识别手势，第二指出现就切到双指滚动/多指手势，且 `ACTION_POINTER_UP` 也按事件处理导致主手势被打断；
- 重写 PadView：
  - 用 `activeId` 跟踪主触点；
  - 边缘握持区（左右 16% 宽、上下 6% 高，最小 72dp/56dp）新增的额外触点加入 `ignoredIds` 忽略，不打断当前手势；
  - 如果握持触点先落在边缘且未移动，随后中心手指落下，自动 promote 中心手指为主触点；
  - 双指/三指/四指手势只统计非 ignored 触点。
- 保留 `close_direct_touch_class_name` 豁免，并新增 `direct_service_field=0` 在触控板激活时关闭 ColorOS 识屏服务。

### 3. 指针滑到外接屏底边后断触（最新修复，待最终验证）

日志证据（18:02:29）：
```
SystemUi--NavBar SideGestureDetector: ACTION_HOVER_MOVE displayId=3 x=1154.917 y=1199.0
InputManager-JNI: notifyPointerDisplayIdChanged: pointer displayId set to: 0
InputDispatcher: Canceling pointers for device 10 in ... TouchpadActivity with event
  MotionEvent(deviceId=8, ..., action=CANCEL, ...)
TouchpadPad: CANCEL pointers=1 active=0 ignored=0
InputDispatcher: Canceling pointers for device 8 in ... TouchpadActivity with event
  MotionEvent(deviceId=10, source=MOUSE, displayId=0, action=HOVER_EXIT, xCursorPosition=..., yCursorPosition=0.0)
TouchpadPad: CANCEL ...
```
原因分析：
- 外接屏在手机上方，鼠标指针滑到外接屏底边后继续向下会进入下方手机屏；
- Android 的 `InputReader` 发生 `notifyPointerDisplayIdChanged` 并取消（CANCEL）手机屏上 TouchpadActivity 的触摸流，导致正在进行的滑动直接断触；
- 旧版只用相对移动和假定的起始坐标 `(400,600)` 来夹紧，但实际由于显示上方居中映射/系统光标缩放，真实起始坐标约为 `(1309, 599)`（外接屏像素），且真实移动与注入值存在缩放差异，导致夹紧失效。

最新修复：
- 新增 `CursorHelper`（root `app_process` 常驻进程），通过 `IInputManager.getCursorPositionInPhysicalDisplay(displayId)` 查询真实光标位置；
- `Pointer.calibrate()`：
  1. 确认/把光标移到外接屏；
  2. 用真实坐标闭环移到外接屏中心；
  3. 发送已知小步移动，实测 x/y 轴缩放比例 `scaleX/scaleY`；
  4. 再次居中并记录真实坐标。
- `Pointer.moveClamped()`：
  - 维护真实像素坐标，保留 16px 安全边距，不再允许指针到达最边缘；
  - 每次触摸开始（ACTION_DOWN）和移动过程中每 120ms 用真实光标位置同步校正；若指针已跑出外接屏，自动拉回；
  - 按实测缩放比例换算注入量（带小数残差累积）。
- 如 `CursorHelper` 不可用则回退到旧版定位逻辑（仅作为兜底）。

验证状态：**已编译并安装新 APK，尚未在雷鸟眼镜上复测**。下次测试重点：
1. 把指针移到外接屏中间再往下滑到底边，观察是否还断触；
2. 查看 logcat 是否有 `calibrated display=3 ... scale=...`；
3. 检查 `InputDispatcher ... Canceling pointers` 与 `TouchpadPad: CANCEL` 是否消失；
4. 测试过程中指针不应跑到手机屏，`dumpsys input` 中 `Pointer Display ID: 3` 应保持不变。

## 其他注意点

- 手机重启后需先解锁，FBE 凭据存储解锁前 `am start-foreground-service` 会报 `Error: Not found; no service started`；`scripts/desktop_mode.sh` 已加入重试循环（最多 240 次、间隔 3 秒）。
- 不能关闭 `enable_freeform_support`，否则曾出现 SystemUI 崩溃 `Can't create root task for unsupported windowingMode=5` 并自动重启。
- 应用退出/断屏后恢复逻辑：
  - `TouchpadActivity.onDestroy()` 恢复 nav / 指针样式 / 识屏设置；
  - `TouchpadService.refresh()` 在无外接屏时也会检查 SharedPreferences 中保存的原始设置并恢复，防止进程被杀或重启后残留。
- 若需要在电脑上抓完整日志：
  ```bash
  adb logcat -c
  adb logcat -v time > test_log.txt
  ```
  重点 grep：`TouchpadPad`、`Touchpad(`、`TouchpadXposed`、`InputDispatcher.*Canceling`、`notifyPointerDisplayIdChanged`、`FATAL EXCEPTION`。
