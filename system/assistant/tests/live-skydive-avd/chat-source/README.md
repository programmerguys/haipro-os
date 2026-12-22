# 朋友群聊测试底页

仅在隔离模拟器中展示虚构的四人会话。头像使用 Android Canvas 绘制，底页不连接任何聊天账号，不会发送消息、付款或结算。消息列表可滚动。输入框、图标与标题是会话背景的一部分。浮层的交互由独立宿主负责。

运行 `./build.sh` 离线构建 `build/chat-source.apk` 并检查签名、对齐和权限。测试驱动在指定设备安装后可以执行以下命令。

```sh
P=org.haipro.liveos.groupqa
adb -s "$SERIAL" shell am start -W -S -n "$P/.MainActivity"
adb -s "$SERIAL" exec-out run-as "$P" cat files/visible.json
adb -s "$SERIAL" shell input touchscreen swipe 500 1450 500 610 650
adb -s "$SERIAL" exec-out run-as "$P" cat files/visible.json
adb -s "$SERIAL" shell am force-stop --user 0 "$P"
```

首次布局和滚动时从实际气泡视图写入文件，临时文件在同一目录原子替换。首次读取前等待布局完成。若读到 `No such file`，检查是否已启动页面以及 GroupQA 的错误日志。members 为群成员，messages 为完整可见消息，rows 只含完整可见且有金额的消息，随滚动可变为空。title 包含昵称和气泡正文，amount 单位是元。x、y 为原始气泡的屏幕物理像素中心，不代表浮层位置。没有额外的数据服务。
