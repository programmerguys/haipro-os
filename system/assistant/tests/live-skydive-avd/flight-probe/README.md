# 云旅联调读屏探针

这个探针只接受两个包名，固定检查独立 QA 模拟器，返回当前前台应用同一活动窗口的可见控件。没有屏幕点击、启动应用、文件读取、截图或任意命令执行协议。桌面和行程测试都应只展示合成数据。

## 离线检查

在本目录运行。构建、签名验证、APK 对齐和权限检查均使用本机 Android SDK 及调试签名，不访问设备。

```bash
./build.sh
python3 -B -m unittest test_flight_probe
```

## 模拟器联调

测试协调者先核对 AVD 为 LiveOS_RN_Onboard、硬件为 ranchu、测试开关已打开、用户为 0。目标已在前台时再读，整个流程只需要一次连接。执行之前应确认没有其它活跃 UI 自动化会话。

```bash
adb -s emulator-5588 emu avd name
adb -s emulator-5588 install build/flight-probe.apk
```

```python
import flight_probe as fp

with fp.connected() as probe:
    tree = probe.tree(fp.JOURNEY)
    ticket = tree.find(".//node[@resource-id='org.haipro.liveos.journey:id/ticket']")
    # 由主测试确认允许的控件并操作屏幕。探针只读。
    same_app = probe.tree(fp.JOURNEY)
    # 切换回隔离的 LiveOS 桌面后可换用 probe.tree(fp.HOME)
```

包名为 org.haipro.liveos.flightprobe。结束时，上下文会关闭本次连接，等待该次 instrumentation 完成并移除本次 ADB 转发。安装和卸载由测试协调者单独进行，模块不会自动安装和卸载 APK。

每次读取约束为 5 秒，空闲连接上限为 90 秒，单会话最多 512 次、总时长 240 秒。前台切换期间可能出现 ProbeError('WRONG_APP')、'NO_ROOT'、'WINDOW_CHANGED' 或 'NO_TREE'，应由调用者等待预期应用再读取。超时、传输损坏或身份校验失败时不要继续使用旧连接。

Java 侧核查对端为 shell 或 root，按 UID 和会话随机标识约束连接。服务端逐次核验测试开关、根包名、活动窗口 ID、屏幕范围和控件状态，跳过密码、编辑、敏感及跨窗子树。Python 侧再核对包、边界及受保护字段。探针不保存控件树，调用者也应只保存必要的脱敏指标。文字过滤只能剔除明显的敏感模式，不能保证任意私人页面均可脱敏。

性能验证时把启动连接和一次调用分开计时。若捕获耗时受 UI 自身影响，记录实际延迟和错误，不把离线 socket 测试当成设备数据。
