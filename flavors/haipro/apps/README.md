# HaiPro Suite：四款独立桌面 APK

HaiPro OS 的四款原生桌面应用。各自有独立图标、可单独安装，共用一套设计系统和同一个家族图标。数据全部来自本机任务服务（Broker）的真实 RPC，代码里没有任何写死的示例数据，也没有网络权限。

| 应用 | 包名 | 做什么 | 调用的 Broker 方法 |
| --- | --- | --- | --- |
| HaiPro 日报 | `org.haipro.daily` | 按报纸版式排出今日简报：头条、今日日程（本机日历）、在途、需要你、任务板、待联系、事实速览。上一次的结果缓存在本地，打开就有内容；「生成」把写简报的草稿交给 Taku Agent，由你按发送 | `brief/context`、`delegate/list` |
| HaiPro 记忆 | `org.haipro.memory` | 分四个标签：人脉（浏览、搜索、查看、新增和编辑名片，可以记一笔互动）、事实（按领域筛选，新增、修改、停用）、人生支柱（个人档案、红线、支柱与节点）、灵魂设定（`soul.md`） | `assets/cards/list\|search\|get\|upsert`、`assets/facts/list\|upsert\|retire`、`assets/profile/get`、`assets/soul/get` |
| HaiPro 白板 | `org.haipro.inkboard` | Taku 画给你的分节墨水白板。目录页按更新时间倒序列出每块白板（完成态缩略图、标题、摘要、节数、检查点、更新时间），可搜索标题、摘要与口播，长按归档、恢复或删除。点开进入全屏播放器：宣纸点阵画布上，道具（手机 / Mac / 手表 / 服务器、窗口、应用图标、钥匙、数据胶囊、点按涟漪、人物、桌子、方框、便签、注释框、箭头、红圈）按节逐笔画出并播放移动、翻面、淡出、缩放、旋转、脉冲动效；双指缩放、单指拖动、双击在全图与当前节之间切换，「回到画笔」恢复自动跟随。底部是第 N / M 节进度、口播字幕、上一节 / 下一节（逐步讲时画完停住，「继续下一步」才往下；「连续讲」按口播时长自动翻页），带检查点的节停在检查点卡片上：圈出相关道具、带着上下文问 Taku，或继续。「让 Taku 画」只把草稿放进 Agent 输入框 | `inkboard/list\|get\|archive\|unarchive\|delete` |
| HaiPro 指挥台 | `org.haipro.pulse` | 一屏看全：Mac 节点是否在线、委派任务的进度、任务板、感知事件流和系统版本，每 30 秒刷新一次。一键「检查更新」 | `delegate/nodes`、`delegate/list`、`workitems/list`、`ambient/recent`、`ota/status`、`ota/check` |

白板数据由 Broker 的 `InkboardStore`（`<runtime>/haipro/inkboards.json`）保存，格式 `haipro.inkboard/1` 是人马墨水白板 Source DSL 的手机端子集：道具自带坐标（`at`）或落在容器上（`on` + `area` + `pos`），没有服务端编译器，也不需要字形资产。Agent 先 `inkboard/check`（逐条返回带路径的错误，什么都不写），再 `inkboard/save`；未知类型、未知字段、重复 id、指向尚未画出的道具都会被拒绝并给出明确错误码，App 不会拿到「静默丢了一半」的白板。完整字段见 `haipro-personal-workflow` 技能第 15 节。

方法名与 Broker 保持一致：任务板读的是 `workitems/list`（`WorkItemStore`），Broker 里并没有 `work/list`。

HaiPro OS 的应用只有一种形态：原生 Android APK。除了这四款内置应用，其余需要留存使用的工具或应用，都由 Agent 用 `taku-app-development` 技能在手机上编译、签名并安装。系统不再托管 HTML 小工具（原「工具库」与 `miniapps/*` 已移除）。

## 访问路径与授权

四款应用都是普通第三方 UID，不能直连 Broker 的原生 socket，因为 `NativeBridge` 只接受 UID 0、1000、2000 的 `haipro` 请求。它们统一通过 Assistant 的开放访问 provider 调用：

```text
content://org.agentos.assistant.open-access   method = "brief/context" 等   arg = 平铺 JSON（不要包 params）
```

provider 会把 `brief/*`、`assets/*`、`workitems/*`、`delegate/*`、`ambient/*`、`ota/*`、`inkboard/*` 映射成 Broker 的 `{"op":"haipro","action":…}`，这些方法都要求 `taku.root` 范围（见 `AgentOpenAccessPolicy`）。`taku.root` 只能由你在界面上逐个应用授予，命令行的 `setScope` 不能授予它，自动模式也不会。所以：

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
bash flavors/haipro/apps/test-host.sh                            # 共享核心、白板核心 + 对真实 Broker 的契约测试（JDK 17+）
python3 -m unittest flavors/haipro/tests/test_suite_apps.py      # Manifest、包名、图标、方法名、无 HTML 小工具宿主、构建脚本
HAIPRO_SUITE_BUILD=1 python3 -m unittest flavors/haipro/tests/test_suite_apps.py   # 另外用本机 SDK 编出并校验四款 APK
```

- `SuiteCoreTest`：开放访问的 envelope（内联结果、错误码、`resultUri` 只接受本 authority）、文本格式化，以及节点、头条、事实和名片参数的读取规则。
- `HaiproSuiteContractTest`：把应用自己构造的请求，经过与 provider 相同的映射，送进真实的 `HaiproControl` 和真实的存储，覆盖事实、名片的乐观并发、`brief/context`、任务板、各分区的错误码，以及已移除的 `miniapps/*` 返回 `HAIPRO_ACTION_INVALID`。Broker 里的字段或方法名一旦改动，会先在这里失败，而不是到手机上才发现。
- `test_suite_apps.py`：校验四份 Manifest（包名、SDK 36、只导出启动 Activity、没有 `INTERNET`、日报只申请 `READ_CALENDAR`、package visibility）、家族图标（共享背景，每款都是白色线条且恰好一颗亮点、图形互不相同）、中英文名称、所有被调用的方法都存在于 `HaiproControl.ACTIONS` 并且由 provider 路由、没有任何应用内嵌 WebView 小工具宿主，以及构建脚本本身。

## 目录

```text
flavors/haipro/apps/
├── build-suite.sh            一键编译并签名
├── test-host.sh              JVM 单测
├── shared/
│   ├── src/org/haipro/suite/ Broker（开放访问客户端）、Ui（设计系统）、SuiteActivity（页框和授权页）、Sheet、Taku（交给 Agent）
│   │   └── core/             纯 Java：Envelope、Fmt、Signals（可在 JVM 上测试）
│   ├── res/                  Theme.HaiPro（亮/暗）、家族图标背景
│   └── tests/                SuiteCoreTest、HaiproSuiteContractTest、HaiproInkboardContractTest
└── daily/ memory/ inkboard/ pulse/
    ├── AndroidManifest.xml
    ├── res/                  名称（en / zh）、图形、自适应图标
    ├── src/org/haipro/<app>/
    └── tests/                （白板）InkboardCoreTest：解析、字宽、换行、缓动
```
