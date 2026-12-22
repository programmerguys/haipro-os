# 云旅 · 离线演示行程

这是 LiveOS 的独立测试来源。页面、返回和控件都由 Android 运行。内容是合成行程，不能证明第三方应用登录、取票或真实订单读取。每个页面都展示「演示行程」，详情页也标注不可用于乘机。

## 离线构建

在本目录运行以下命令。需要本机 Android SDK 36、Build Tools 36.0.0、JDK 17 和本地 Android 调试签名。脚本均不访问设备或网络。构建时同时检查 APK 签名、对齐及空权限清单。

```bash
./test.sh
./build.sh
```

唯一安装包位于 `build/flight-source.apk`，没有网络、麦克风、存储等权限。仅有一个启动 Activity，无外部数据接口、后台服务和内置账号。

## 从应用入口走完整流程

仅在已核对的独立 LiveOS_RN_Onboard 模拟器上使用。安装和开屏由测试协调者执行，构建脚本不会自动安装。

```bash
adb -s emulator-5588 emu avd name
adb -s emulator-5588 install build/flight-source.apk
adb -s emulator-5588 shell am start -W -n org.haipro.liveos.journey/.MainActivity
```

1. 云旅首页点「我的订单」。
2. 我的订单页点「查看机票」或整张机票卡片。
3. 机票详情可读航班、日期、城市、起降时间、机场、三字码、航站楼和时长。
4. 系统返回与左上角返回均回到上一页。首页系统返回退出。每次显式启动会重回首页。

默认演示航班为 DEMO826，2027 年 1 月 8 日，杭州萧山机场 T4 10:20 至成都天府机场 T2 13:05。以下示例更换全部字段并覆盖跨午夜的情况。不要传入真实个人行程。

```bash
adb -s emulator-5588 shell am start -W -n org.haipro.liveos.journey/.MainActivity \
  --es from 广州 --es to 上海 --es origin 白云 --es destination 虹桥 \
  --es originCode CAN --es destinationCode SHA \
  --es originTerminal T1 --es destinationTerminal T2 \
  --es date 2028-02-29 --es depart 23:10 --es arrive 01:20 --es flight DEMO418
```

参数均为可选字符串，缺失字段沿用各自默认值。机场名可含「机场」后缀。日期按 YYYY-MM-DD，时间为同一时区的 HH:mm，到达早于出发即标记次日。非法日期、零时长、换行和格式错误会显示数据错误，不用默认航班冒充输入。

## 可访问性与联调

屏幕元素使用 Android 原生文本及控件，资源 ID 前缀统一为 `org.haipro.liveos.journey:id/`。

| 屏幕 | 资源 ID | 用途 |
| --- | --- | --- |
| 首页 | home_screen、orders | 页面、我的订单按钮 |
| 我的订单 | orders_screen、order_card、ticket | 页面、整张订单、查看机票按钮 |
| 机票详情 | detail_screen | 页面 |
| 机票详情 | date、flight、from、to、depart、arrive | 日期、航班、城市及起降时间 |
| 机票详情 | origin、destination、originCode、destinationCode | 机场名及三字码 |
| 机票详情 | originTerminal、destinationTerminal、duration | 出发航站楼、到达航站楼及飞行时长 |
| 订单和详情 | back | 返回 |

可先核对当前前台包，再读取实际可访问性树中的控件边界。点按位置不应按固定分辨率写死。与热重载联调时，生成器从本次详情画面或实际控件数据中提取事实，不能把默认字段作为另一份脚本常量直接注入。

```bash
adb -s emulator-5588 shell dumpsys window | grep mCurrentFocus
adb -s emulator-5588 exec-out uiautomator dump /dev/tty
```
