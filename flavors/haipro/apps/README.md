# HaiPro Suite：四款独立桌面 APK

HaiPro OS 的四款原生桌面应用。各自有独立图标、可单独安装，共用一套设计系统和同一个家族图标。数据全部来自本机任务服务（Broker）的真实 RPC，代码里没有任何写死的示例数据，也没有网络权限。

| 应用 | 包名 | 做什么 | 调用的 Broker 方法 |
| --- | --- | --- | --- |
| HaiPro 日报 | `org.haipro.daily` | 按报纸版式排出今日简报：头条、今日日程（本机日历）、在途、需要你、任务板、待联系、事实速览。上一次的结果缓存在本地，打开就有内容；「生成」把写简报的草稿交给 Taku Agent，由你按发送 | `brief/context`、`delegate/list` |
| HaiPro 记忆 | `org.haipro.memory` | 分四个标签：人脉（浏览、搜索、查看、新增和编辑名片，可以记一笔互动）、事实（按领域筛选，新增、修改、停用）、人生支柱（个人档案、红线、支柱与节点）、灵魂设定（`soul.md`） | `assets/cards/list\|search\|get\|upsert`、`assets/facts/list\|upsert\|retire`、`assets/profile/get`、`assets/soul/get` |
| HaiPro 白板 | `org.haipro.inkboard` | 全屏墨水画板：单指书写，双指缩放和平移，可以撤销（清空也能撤销）、适配视图、切换粗细笔。白板自动存在应用私有目录；「保存」导出裁好边的 PNG 到 `Pictures/HaiPro/InkBoard/`，之后可以分享，或者带上文件路径交给 Taku 在对话里引用 | 不调用 |
| HaiPro 指挥台 | `org.haipro.pulse` | 黑白墨水屏指挥台，底部四个标签：**脉搏**（此刻的情绪 / 精力 / 场景 / 焦点 / 备注，一键更新；今日日程（本机日历，点了才申请）与 24 小时环境感知摘要；心跳状态与最近的脉搏记录）、**目标**（长期目标的进度与里程碑，新建 / 编辑 / 暂停 / 恢复 / 标记完成 / 删除）、**钩子**（事件总线上的定时与事件钩子：触发条件、开关、最近与下次触发，新建的钩子唤醒 TAKU 主对话）、**节点**（已链接的 Mac：在线状态、轮询延迟、能力胶囊 `T3` / `screen` / `sessions`，以及本机 Broker 与 OTA 版本，一键「检查更新」）。只读取当前标签的数据，每 30 秒刷新；每一处失败都显示自己的错误码 | `pulse/get\|set`、`goals/list\|add\|update\|pause\|resume\|complete\|delete`、`events/list\|set\|delete`、`ambient/config`、`ambient/recent`、`heartbeat/status`、`remote/nodes`、`delegate/nodes`、`ota/status`、`ota/check` |

方法名与 Broker 保持一致：任务板读的是 `workitems/list`（`WorkItemStore`），Broker 里并没有 `work/list`。

HaiPro OS 的应用只有一种形态：原生 Android APK。除了这四款内置应用，其余需要留存使用的工具或应用，都由 Agent 用 `taku-app-development` 技能在手机上编译、签名并安装。系统不再托管 HTML 小工具（原「工具库」与 `miniapps/*` 已移除）。

## 访问路径与授权

四款应用都是普通第三方 UID，不能直连 Broker 的原生 socket，因为 `NativeBridge` 只接受 UID 0、1000、2000 的 `haipro` 请求。它们统一通过 Assistant 的开放访问 provider 调用：

```text
content://org.agentos.assistant.open-access   method = "brief/context" 等   arg = 平铺 JSON（不要包 params）
```

provider 会把 `brief/*`、`assets/*`、`workitems/*`、`heartbeat/*`、`remote/*`、`delegate/*`、`ambient/*`、`ota/*`、`pulse/*`、`goals/*` 映射成 Broker 的 `{"op":"haipro","action":…}`，把 `events/*` 映射成事件总线的用户面 `{"op":"proactiveEvents","action":…}`，这些方法都要求 `taku.root` 范围（见 `AgentOpenAccessPolicy`）。`taku.root` 只能由你在界面上逐个应用授予，命令行的 `setScope` 不能授予它，自动模式也不会。所以：

1. 第一次打开时，应用会显示「需要授权」页，点「打开应用权限」会进入 Taku Agent 的应用权限页（`taku-agent:///app-permissions`）；
2. 找到这款应用，打开「Root 与底层插件执行」；
3. 返回后页面自动刷新。授权之前不会显示任何数据，也不会拿假数据充数。

超过 256 KiB 的结果，provider 会返回一次性的 `resultUri`。`Broker` 只读取同一 authority 下 `/result/<token>` 形式的 URI。

## 统一设计系统

设计系统在 `shared/src/org/haipro/suite/Ui.java`，全部用代码搭建，不加载 XML 布局，所以每个 APK 只有几十 KB，冷启动时不需要 inflate。

- 暗色：`#0B0B0D` 底，`#161619` 卡片，1 dp `#2A2A30` 细描边，高对比的白色和浅灰文字，留白充足，控件用胶囊形。只有一个强调色，余烬橙 `#FF6A3D`，和图标上的亮点同色，用得很少。
- 亮色：结构不变，换成纸色系。应用跟随系统的亮暗设置；窗口主题 `Theme.HaiPro` 会先铺好底色，冷启动不闪白。
- 公共组件：页眉（家族图标、标题、胶囊操作）、卡片、标签条、状态胶囊、输入框、`Sheet` 对话框、加载、空态和错误态，以及授权页 `SuiteActivity.gate()`。

## 家族图标

四款应用都用自适应矢量图标（`res/mipmap-anydpi-v26/ic_launcher.xml`）：

- 背景层是共享的 `shared/res/drawable/hp_icon_background.xml`：深炭黑底，安全区内一圈 1.2 dp 的细描边圆角框；
- 前景层是每款应用自己的 `hp_icon_glyph.xml`：纯白几何线条，外加一颗余烬亮点；同一张图也用作单色（主题图标）层。

| 应用 | 图形 | 亮点在哪 |
| --- | --- | --- |
| 日报 | 折页报纸、中缝、栏线 | 头条位置 |
| 记忆 | 两张叠放的卡片，上面一个小记忆图 | 活跃的那个节点 |
| 白板 | 空画框，一笔墨迹 | 笔尖未干的墨点 |
| 指挥台 | 穿过任务节点的脉冲线 | 流程末端的活节点 |

指挥台自己的界面是墨水屏语言（取自人马的 e-ink 外壳）：鼠尾草纸色 `#C7CEC0` 与墨色 `#161B16` 两色（夜间反相），全部直角，1.5 dp 实线墨框，等宽标签，状态和计数用反白墨块（`进行中`、`!3`），不用强调色。它只换表面，排版和授权页仍用共享的 `Ui` / `SuiteActivity`。

## 构建

```bash
bash flavors/haipro/apps/build-suite.sh              # 四款全部
bash flavors/haipro/apps/build-suite.sh daily pulse  # 只编其中几款
bash flavors/haipro/apps/build-suite.sh --list       # 列出应用和包名
```

构建只用 Android SDK 命令行工具：`aapt2`（共享资源加应用资源，用 overlay 合并）→ `javac --release 17` → `d8` → `zipalign` → `apksigner sign` + `apksigner verify`。不需要 Gradle，除了 `android.jar` 没有任何依赖。产物在 `out/haipro-suite/<app>.apk`，旁边有 `SHA256SUMS`。

| 环境变量 | 默认 |
| --- | --- |
| `ANDROID_HOME` / `ANDROID_SDK_ROOT` | `~/Library/Android/sdk`，找不到再试 `~/Android/Sdk` |
| `HAIPRO_SUITE_PLATFORM` | `36`（必须等于 `targetSdkVersion`） |
| `HAIPRO_SUITE_BUILD_TOOLS` | 已安装的最新版本 |
| `HAIPRO_SUITE_KEYSTORE`、`HAIPRO_SUITE_KEY_ALIAS`、`HAIPRO_SUITE_STOREPASS_FILE` | 不设置时，首次构建会在 `${XDG_CONFIG_HOME:-~/.config}/haipro-suite/` 生成一把本地开发密钥（目录 0700，密码文件 0600），之后一直复用，这样 `adb install -r` 可以持续覆盖升级。这把密钥不进仓库 |
| `HAIPRO_SUITE_OUT` | `out/haipro-suite` |

安装：`adb install -r out/haipro-suite/daily.apk`。四款都是 `minSdkVersion`/`targetSdkVersion` 36。

## 测试

```bash
bash flavors/haipro/apps/test-host.sh                            # 共享核心 + 对真实 Broker 的契约测试（JDK 17+）
python3 -m unittest flavors/haipro/tests/test_suite_apps.py      # Manifest、包名、图标、方法名、无 HTML 小工具宿主、构建脚本
HAIPRO_SUITE_BUILD=1 python3 -m unittest flavors/haipro/tests/test_suite_apps.py   # 另外用本机 SDK 编出并校验四款 APK
```

- `SuiteCoreTest`：开放访问的 envelope（内联结果、错误码、`resultUri` 只接受本 authority）、文本格式化，以及节点、头条、事实和名片参数的读取规则。
- `HaiproSuiteContractTest`：把应用自己构造的请求，经过与 provider 相同的映射，送进真实的 `HaiproControl`、真实的存储和事件总线的用户面（`ProactiveEvents`），覆盖事实、名片的乐观并发、`brief/context`、指挥台四个标签（脉搏的部分更新与过期拒绝、目标的生命周期、钩子的新建 / 开关 / 删除与最近触发、节点合并与能力胶囊，读取逻辑用的是应用自己的 `pulse/.../Deck`）、各分区的错误码，以及已移除的 `miniapps/*` 返回 `HAIPRO_ACTION_INVALID`。Broker 里的字段或方法名一旦改动，会先在这里失败，而不是到手机上才发现。
- `test_suite_apps.py`：校验四份 Manifest（包名、SDK 36、只导出启动 Activity、没有 `INTERNET`、只有日报和指挥台申请 `READ_CALENDAR`、package visibility）、家族图标（共享背景，每款都是白色线条且恰好一颗亮点、图形互不相同）、中英文名称、所有被调用的方法都存在于 `HaiproControl.ACTIONS`（`events/*` 则在事件总线的用户面）并且由 provider 路由、没有任何应用内嵌 WebView 小工具宿主，以及构建脚本本身。

## 目录

```text
flavors/haipro/apps/
├── build-suite.sh            一键编译并签名
├── test-host.sh              JVM 单测
├── shared/
│   ├── src/org/haipro/suite/ Broker（开放访问客户端）、Ui（设计系统）、SuiteActivity（页框和授权页）、Sheet、Taku（交给 Agent）
│   │   └── core/             纯 Java：Envelope、Fmt、Signals（可在 JVM 上测试）
│   ├── res/                  Theme.HaiPro（亮/暗）、家族图标背景
│   └── tests/                SuiteCoreTest、HaiproSuiteContractTest
└── daily/ memory/ inkboard/ pulse/
    ├── AndroidManifest.xml
    ├── res/                  名称（en / zh）、图形、自适应图标
    └── src/org/haipro/<app>/
```
