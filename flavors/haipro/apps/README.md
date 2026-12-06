# HaiPro Suite：五款独立桌面 APK

HaiPro OS 的五款原生桌面应用。各自有独立图标、可单独安装，共用一套设计系统和同一个家族图标。数据全部来自本机任务服务（Broker）的真实 RPC，代码里没有任何写死的示例数据，也没有网络权限。

| 应用 | 包名 | 做什么 | 调用的 Broker 方法 |
| --- | --- | --- | --- |
| HaiPro 日报 | `org.haipro.daily` | 按报纸版式排出今日简报：头条、今日日程（本机日历）、在途、需要你、任务板、待联系、事实速览。上一次的结果缓存在本地，打开就有内容；「生成」把写简报的草稿交给 Taku Agent，由你按发送 | `brief/context`、`delegate/list` |
| HaiPro 记忆 | `org.haipro.memory` | 分四个标签：人脉（浏览、搜索、查看、新增和编辑名片，可以记一笔互动）、事实（按领域筛选，新增、修改、停用）、人生支柱（个人档案、红线、支柱与节点）、灵魂设定（`soul.md`） | `assets/cards/list\|search\|get\|upsert`、`assets/facts/list\|upsert\|retire`、`assets/profile/get`、`assets/soul/get` |
| HaiPro 白板 | `org.haipro.inkboard` | 全屏墨水画板：单指书写，双指缩放和平移，可以撤销（清空也能撤销）、适配视图、切换粗细笔。白板自动存在应用私有目录；「保存」导出裁好边的 PNG 到 `Pictures/HaiPro/InkBoard/`，之后可以分享，或者带上文件路径交给 Taku 在对话里引用 | 不调用 |
| HaiPro 指挥台 | `org.haipro.pulse` | 一屏看全：Mac 节点是否在线、委派任务的进度、任务板、感知事件流和系统版本，每 30 秒刷新一次。一键「检查更新」 | `delegate/nodes`、`delegate/list`、`workitems/list`、`ambient/recent`、`ota/status`、`ota/check` |
| HaiPro 工具库 | `org.haipro.tools` | 把所有离线小工具以卡片形式列出来，点开后在隔离沙箱里运行 | `miniapps/list`、`miniapps/read`、`miniapps/storage/*` |

方法名与 Broker 保持一致：任务板读的是 `workitems/list`（`WorkItemStore`），小工具正文读的是 `miniapps/read`，Broker 里并没有 `work/list` 和 `miniapps/get`。

## 访问路径与授权

五款应用都是普通第三方 UID，不能直连 Broker 的原生 socket，因为 `NativeBridge` 只接受 UID 0、1000、2000 的 `haipro` 请求。它们统一通过 Assistant 的开放访问 provider 调用：

```text
content://org.agentos.assistant.open-access   method = "brief/context" 等   arg = 平铺 JSON（不要包 params）
```

provider 会把 `brief/*`、`assets/*`、`workitems/*`、`delegate/*`、`ambient/*`、`ota/*`、`miniapps/*` 映射成 Broker 的 `{"op":"haipro","action":…}`，这些方法都要求 `taku.root` 范围（见 `AgentOpenAccessPolicy`）。`taku.root` 只能由你在界面上逐个应用授予，命令行的 `setScope` 不能授予它，自动模式也不会。所以：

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

五款应用都用自适应矢量图标（`res/mipmap-anydpi-v26/ic_launcher.xml`）：

- 背景层是共享的 `shared/res/drawable/hp_icon_background.xml`：深炭黑底，安全区内一圈 1.2 dp 的细描边圆角框；
- 前景层是每款应用自己的 `hp_icon_glyph.xml`：纯白几何线条，外加一颗余烬亮点；同一张图也用作单色（主题图标）层。

| 应用 | 图形 | 亮点在哪 |
| --- | --- | --- |
| 日报 | 折页报纸、中缝、栏线 | 头条位置 |
| 记忆 | 两张叠放的卡片，上面一个小记忆图 | 活跃的那个节点 |
| 白板 | 空画框，一笔墨迹 | 笔尖未干的墨点 |
| 指挥台 | 穿过任务节点的脉冲线 | 流程末端的活节点 |
| 工具库 | 2×2 模块方格 | 四格交汇处 |

## 构建

```bash
bash flavors/haipro/apps/build-suite.sh              # 五款全部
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

安装：`adb install -r out/haipro-suite/daily.apk`。五款都是 `minSdkVersion`/`targetSdkVersion` 36。

## 小工具沙箱（与 Taku Agent 一致）

工具库的 `SandboxActivity` 和 Taku Agent 的 `MiniAppActivity` 遵循同一份契约：

- 网络全部关闭：所有请求都被拦截，返回 403。Cookie、DOM storage、文件和 content 访问、定位、相机和麦克风授权、新窗口、页面跳转也全部关闭。页面用 opaque origin 加载（`loadDataWithBaseURL(null, …)`）。该 Activity 不导出。
- 页面唯一的能力是 `window.haipro.storage`。注入的 shim 和 `system/agent-app/src/panels/miniApps.ts` 里的 `BRIDGE_SHIM` 逐字节一致（有单测守着），所以同一个小工具在两边表现完全一样。
- 页面发来的每条消息都要经过 `MiniAppGuard.request`：绑定到当前打开的 slug，带有多余字段（`slug`、`action`、`op`）的请求一律拒绝，最终只会变成一次 `miniapps/storage/<get|set|delete|list>` 调用。provider 单次请求上限是 48,000 个字符，超过的写入会在本地以 `MINIAPP_STORAGE_VALUE_TOO_LARGE` 拒绝。

## 测试

```bash
bash flavors/haipro/apps/test-host.sh                            # 共享核心 + 对真实 Broker 的契约测试（JDK 17+）
python3 -m unittest flavors/haipro/tests/test_suite_apps.py      # Manifest、包名、图标、方法名、shim 一致性、构建脚本
HAIPRO_SUITE_BUILD=1 python3 -m unittest flavors/haipro/tests/test_suite_apps.py   # 另外用本机 SDK 编出并校验五款 APK
```

- `SuiteCoreTest`：开放访问的 envelope（内联结果、错误码、`resultUri` 只接受本 authority）、小工具守卫（字段、键名、slug、大小上限、回复格式、shim 注入位置）、文本格式化，以及节点、头条、事实和名片参数的读取规则。
- `HaiproSuiteContractTest`：把应用自己构造的请求，经过与 provider 相同的映射，送进真实的 `HaiproControl` 和真实的存储，覆盖事实、名片的乐观并发、`brief/context`、任务板、各分区的错误码、小工具读取与存储隔离。Broker 里的字段或方法名一旦改动，会先在这里失败，而不是到手机上才发现。
- `test_suite_apps.py`：校验五份 Manifest（包名、SDK 36、只导出启动 Activity、没有 `INTERNET`、日报只申请 `READ_CALENDAR`、package visibility）、家族图标（共享背景，每款都是白色线条且恰好一颗亮点、图形互不相同）、中英文名称、所有被调用的方法都存在于 `HaiproControl.ACTIONS` 并且由 provider 路由、shim 与 Agent 一致，以及构建脚本本身。

## 目录

```text
flavors/haipro/apps/
├── build-suite.sh            一键编译并签名
├── test-host.sh              JVM 单测
├── shared/
│   ├── src/org/haipro/suite/ Broker（开放访问客户端）、Ui（设计系统）、SuiteActivity（页框和授权页）、Sheet、Taku（交给 Agent）
│   │   └── core/             纯 Java：Envelope、MiniAppGuard、Fmt、Signals（可在 JVM 上测试）
│   ├── res/                  Theme.HaiPro（亮/暗）、家族图标背景
│   └── tests/                SuiteCoreTest、HaiproSuiteContractTest
└── daily/ memory/ inkboard/ pulse/ tools/
    ├── AndroidManifest.xml
    ├── res/                  名称（en / zh）、图形、自适应图标
    └── src/org/haipro/<app>/
```
