#!/usr/bin/env python3
"""Apply the Skydive interactive widget bridge patch to a build copy of haipro-skydive."""
from pathlib import Path
import shutil
import sys

HERE = Path(__file__).resolve().parent


def replace_once(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding='utf-8')
    if new in text:
        print(f'[skip] already patched: {path.name}')
        return
    count = text.count(old)
    if count != 1:
        raise RuntimeError(f'Expected 1 match in {path}, found {count}:\n{old[:180]}')
    path.write_text(text.replace(old, new, 1), encoding='utf-8')
    print(f'[ok] patched: {path.name}')


def replace_any(path: Path, olds: list[str], new: str) -> None:
    text = path.read_text(encoding='utf-8')
    if new in text:
        print(f'[skip] already patched: {path.name}')
        return
    for old in olds:
        if text.count(old) == 1:
            path.write_text(text.replace(old, new, 1), encoding='utf-8')
            print(f'[ok] patched: {path.name}')
            return
    raise RuntimeError(f'Expected 1 match in {path} for any candidate:\n{olds[0][:180]}')


def main() -> int:
    if len(sys.argv) != 2:
        print('Usage: apply_widget_patch.py <skydive-build-root>', file=sys.stderr)
        return 2
    root = Path(sys.argv[1]).resolve()
    skydive = root / 'flavors/haipro/taku-live/src/main/java/org/agentos/agent/live/skydive'
    qwen = root / 'flavors/haipro/taku-live/src/main/java/org/agentos/agent/live/qwen'
    test_dir = root / 'flavors/haipro/taku-live/src/test/java/org/agentos/agent/live/skydive'
    agent_app = root / 'system/agent-app'

    for name in (
        'SkydiveWidget.kt',
        'SkydiveWidgetBridge.kt',
        'OnDeviceWidgetProtocol.kt',
        'OnDeviceWidgetConfig.kt',
        'OnDeviceBitmapProcessor.kt',
        'OnDeviceWidgetEngine.kt',
        'WidgetConfigProvider.kt',
    ):
        shutil.copy2(HERE / name, skydive / name)
        print(f'[ok] copied {name}')
    shutil.copy2(HERE / 'SkydiveWidgetTest.kt', test_dir / 'SkydiveWidgetTest.kt')
    shutil.copy2(HERE / 'OnDeviceWidgetEngineTest.kt', test_dir / 'OnDeviceWidgetEngineTest.kt')
    print('[ok] copied SkydiveWidgetTest.kt and OnDeviceWidgetEngineTest.kt')
    widget_asset_dir = root / 'flavors/haipro/taku-live/src/main/assets/widget'
    widget_asset_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(HERE.parent / 'float-js/html-widget.md', widget_asset_dir / 'html-widget.md')
    print('[ok] copied asset widget/html-widget.md')
    panels_test_dir = agent_app / 'modules/taku-home/android/src/test/java/org/agentos/agent/home/panels'
    panels_test_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(HERE / 'PinnedWidgetsStoreTest.kt', panels_test_dir / 'PinnedWidgetsStoreTest.kt')
    print('[ok] copied PinnedWidgetsStoreTest.kt')

    # 0. Restore Home Panels module + durable PinnedWidgets store/provider
    taku_home = agent_app / 'modules/taku-home/android/src/main/java/org/agentos/agent/home'
    panels_dir = taku_home / 'panels'
    panels_dir.mkdir(parents=True, exist_ok=True)
    for name in (
        'PanelDirectory.kt',
        'PanelDirectoryPages.kt',
        'PanelNavigation.kt',
        'PanelNavigationProvider.kt',
        'PinnedWidgetsStore.kt',
        'PinnedWidgetAssetStore.kt',
        'PinnedWidgetsProvider.kt',
        'HomePanelBoardPage.kt',
    ):
        shutil.copy2(HERE / name, panels_dir / name)
        print(f'[ok] copied panels/{name}')
    for name in ('HomePanelAnchor.kt', 'HomePagerOrder.kt'):
        shutil.copy2(HERE / name, taku_home / 'apps' / name)
        print(f'[ok] copied apps/{name}')

    # Register PanelNavigationProvider, PinnedWidgetsProvider, WidgetConfigProvider & floatqa queries in taku-home manifest
    home_manifest = agent_app / 'modules/taku-home/android/src/main/AndroidManifest.xml'
    replace_once(
        home_manifest,
        '    <provider android:authorities="org.agentos.assistant.permissions" />',
        '    <provider android:authorities="org.agentos.assistant.permissions" />\n'
        '    <package android:name="org.haipro.liveos.floatqa" />\n'
        '    <provider android:authorities="org.haipro.liveos.floatqa.bridge" />',
    )
    replace_any(
        home_manifest,
        [
            '    <!-- Agent access to the desktop\'s own navigation state (read-only; it never launches it). -->\n'
            '    <provider\n'
            '      android:name="org.agentos.agent.home.panels.PanelNavigationProvider"\n'
            '      android:authorities="org.agentos.agent.panel-navigation"\n'
            '      android:exported="true" />\n'
            '    <!-- Local IPC store for floating widget cards pinned to Home\'s Panels board. -->\n'
            '    <provider\n'
            '      android:name="org.agentos.agent.home.panels.PinnedWidgetsProvider"\n'
            '      android:authorities="org.agentos.agent.pinned-panels"\n'
            '      android:exported="true" />\n'
            '  </application>',
            '    <!-- Agent access to the desktop\'s own navigation state (read-only; it never launches it). -->\n'
            '  </application>',
        ],
        '    <!-- Agent access to the desktop\'s own navigation state (read-only; it never launches it). -->\n'
        '    <provider\n'
        '      android:name="org.agentos.agent.home.panels.PanelNavigationProvider"\n'
        '      android:authorities="org.agentos.agent.panel-navigation"\n'
        '      android:exported="true" />\n'
        '    <!-- Local IPC store for floating widget cards pinned to Home\'s Panels board. -->\n'
        '    <provider\n'
        '      android:name="org.agentos.agent.home.panels.PinnedWidgetsProvider"\n'
        '      android:authorities="org.agentos.agent.pinned-panels"\n'
        '      android:exported="true" />\n'
        '    <!-- Shell-only config & QA control bridge for the on-device DeepSeek widget engine. -->\n'
        '    <provider\n'
        '      android:name="org.agentos.agent.live.skydive.WidgetConfigProvider"\n'
        '      android:authorities="org.agentos.agent.widget-config"\n'
        '      android:exported="true" />\n'
        '  </application>',
    )

    # Wire Panels board page into HomeController
    home_controller = taku_home / 'ui/HomeController.kt'
    replace_once(
        home_controller,
        '  private val pagerOrder get() = HomePagerOrder(displayPages.size, drag.item != null && homeLayout.mode == HomeMode.PAGES)\n'
        '  val pageCount: Int get() = pagerOrder.pageCount\n'
        '  /** The home page shown at pager [page], or null past the last one. */\n'
        '  fun homePageAt(page: Int): Int? = pagerOrder.homeAt(page)\n'
        '  /** The pager page of home page [homePage]. */\n'
        '  fun pagerPage(homePage: Int): Int = pagerOrder.homePage(homePage)\n'
        '  /** The page\'s stable key. */\n'
        '  fun pageKey(page: Int): String = homePageAt(page)?.let { "home:$it" } ?: "page:$page"',
        '  val pinnedWidgets = org.agentos.agent.home.panels.PinnedWidgetsStore.get(context)\n'
        '  val panelDirectory = org.agentos.agent.home.panels.PanelDirectory.get(context)\n'
        '  private val pagerOrder get() = HomePagerOrder(displayPages.size, drag.item != null && homeLayout.mode == HomeMode.PAGES, panels = 1)\n'
        '  val pageCount: Int get() = pagerOrder.pageCount\n'
        '  /** The home page shown at pager [page], or null past the last one. */\n'
        '  fun homePageAt(page: Int): Int? = pagerOrder.homeAt(page)\n'
        '  /** The pager page of home page [homePage]. */\n'
        '  fun pagerPage(homePage: Int): Int = pagerOrder.homePage(homePage)\n'
        '  /** True when pager [page] is the restored Panels board page. */\n'
        '  fun isPanelsPage(page: Int): Boolean = pagerOrder.panelAt(page) != null\n'
        '  /** Pager index of the restored Panels board page. */\n'
        '  val panelsPageIndex: Int get() = pagerOrder.panelPage(0)\n'
        '  /** The page\'s stable key. */\n'
        '  fun pageKey(page: Int): String = when {\n'
        '    homePageAt(page) != null -> "home:${homePageAt(page)}"\n'
        '    isPanelsPage(page) -> "panels"\n'
        '    else -> "page:$page"\n'
        '  }',
    )
    replace_once(
        home_controller,
        '  init {\n'
        '    // The pages follow installs and uninstalls.\n'
        '    scope.launch { catalog.apps.collect { list -> layout.sync(list); widgetHost.seedDefaults() } }',
        '  init {\n'
        '    // Start observing the native Assistant panel directory alongside pinned floating widgets.\n'
        '    runCatching { panelDirectory.start() }\n'
        '    // The pages follow installs and uninstalls.\n'
        '    scope.launch { catalog.apps.collect { list -> layout.sync(list); widgetHost.seedDefaults() } }',
    )

    # Wire Panels board page into HomeScreen
    home_screen = taku_home / 'ui/HomeScreen.kt'
    replace_once(
        home_screen,
        '  LaunchedEffect(pager) {\n'
        '    snapshotFlow { pager.currentPage }.collect {\n'
        '      val page = controller.homePageAt(it)\n'
        '      if (page != null && controller.drag.item != null) controller.drag.enter(page) else controller.drag.page = page\n'
        '    }\n'
        '  }',
        '  LaunchedEffect(pager) {\n'
        '    snapshotFlow { pager.currentPage }.collect {\n'
        '      val page = controller.homePageAt(it)\n'
        '      if (page != null && controller.drag.item != null) controller.drag.enter(page) else controller.drag.page = page\n'
        '      val onPanels = controller.isPanelsPage(it)\n'
        '      val ids = controller.pinnedWidgets.widgets.value.map { w -> w.id } + controller.panelDirectory.state.value.ids\n'
        '      org.agentos.agent.home.panels.PanelNavigation.publish(\n'
        '        org.agentos.agent.home.panels.PanelNavigation.Snapshot(\n'
        '          available = ids,\n'
        '          visible = if (onPanels) listOf("panels") else emptyList(),\n'
        '          selectedPanelId = if (onPanels) ids.firstOrNull() ?: "panels" else null,\n'
        '        ),\n'
        '      )\n'
        '    }\n'
        '  }',
    )
    replace_any(
        home_screen,
        [
            '                  page == PAGE_HOME -> HomePage(controller, 0, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)\n'
            '                  controller.isPanelsPage(page) -> org.agentos.agent.home.panels.HomePanelBoardPage(controller, topInset, bottomInset)\n'
            '                  else -> HomePage(controller, controller.homePageAt(page) ?: 0, backdrop, rememberScrollState(), topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)',
            '                  page == PAGE_HOME -> HomePage(controller, 0, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)\n'
            '                  else -> HomePage(controller, controller.homePageAt(page) ?: 0, backdrop, rememberScrollState(), topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)',
        ],
        '                  page == PAGE_HOME -> HomePage(controller, 0, backdrop, homeScroll, topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)\n'
        '                  controller.isPanelsPage(page) -> org.agentos.agent.home.panels.HomePanelBoardPage(controller, backdrop, topInset, bottomInset)\n'
        '                  else -> HomePage(controller, controller.homePageAt(page) ?: 0, backdrop, rememberScrollState(), topInset - 1.dp + if (controller.editingHome) 48.dp else 0.dp, bottomInset)',
    )

    # Wire OPEN_PANEL navigation + foreground state into HomeActivity
    home_activity = taku_home / 'HomeActivity.kt'
    replace_once(
        home_activity,
        '  private var homeSignal by mutableIntStateOf(0)\n',
        '  private var homeSignal by mutableIntStateOf(0)\n'
        '  private var openPanelsSignal by mutableIntStateOf(0)\n',
    )
    replace_once(
        home_activity,
        '    if (!requestFusion(intent) && savedInstanceState == null) requestAssistant(intent)\n',
        '    if (intent?.action == org.agentos.agent.home.panels.PanelNavigation.ACTION_OPEN_PANEL) openPanelsSignal++\n'
        '    else if (!requestFusion(intent) && savedInstanceState == null) requestAssistant(intent)\n',
    )
    replace_once(
        home_activity,
        '      LaunchedEffect(homeSignal) {',
        '      LaunchedEffect(openPanelsSignal) {\n'
        '        if (openPanelsSignal == 0) return@LaunchedEffect\n'
        '        pager.animateScrollToPage(controller.panelsPageIndex)\n'
        '      }\n'
        '      LaunchedEffect(homeSignal) {',
    )
    replace_once(
        home_activity,
        '    if (requestFusion(intent)) return\n',
        '    if (requestFusion(intent)) return\n'
        '    if (intent.action == org.agentos.agent.home.panels.PanelNavigation.ACTION_OPEN_PANEL) { resetOnResume = false; openPanelsSignal++; return }\n',
    )
    replace_once(
        home_activity,
        '    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(true)\n',
        '    org.agentos.agent.home.panels.PanelNavigation.setForeground(true)\n'
        '    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(true)\n',
    )
    replace_once(
        home_activity,
        '    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(false)\n',
        '    org.agentos.agent.home.panels.PanelNavigation.setForeground(false)\n'
        '    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(false)\n',
    )

    # 1. SkydivePrompts.kt
    prompts = skydive / 'SkydivePrompts.kt'
    replace_any(
        prompts,
        [
            '            "When the user asks for an interactive widget, mini tool or floating card (工具卡/小工具/悬浮卡/互动卡片) on the current screen, " +\n'
            '            "use @taku widget instead of only circling or replying with plain text. " +\n'
            '            "Every request gets a visible answer: a mark, widget pill, or the finished action itself. Report only the result you " +',
            '            "Every request gets a visible answer: a mark, or the finished action itself. Report only the result you " +',
        ],
        '            "When the user wants an interactive widget, mini tool, floating card, drawing board, calculator, comparator, or timer on the current screen, " +\n'
        '            "or wants to turn on-screen content into an interactive UI (工具卡/小工具/悬浮卡/互动卡片/画板/计算器/对比器/计时器/做成可交互界面), " +\n'
        '            "use @taku widget instead of only circling or replying with plain text. " +\n'
        '            "Every request gets a visible answer: a mark, widget pill, or the finished action itself. Report only the result you " +',
    )
    old_widget_prompt_line = (
        '            "@taku widget {\\"label\\":\\"短标题\\",\\"x\\":X,\\"y\\":Y,\\"request\\":\\"完整可交互工具卡需求\\"} = place an interactive floating MDX tool card pill on the current screen " +\n'
        '            "(Xiaohongshu, WeChat, K-line, menu, pricing, comparison, calculator, etc.). x,y are image pixels (or normalized 0..1) near the relevant button/area; label is 2-6 Chinese chars; " +\n'
        '            "request describes the exact interactive slider/visual tool to build plus key numbers visible on screen. Use this whenever the user asks to put a widget/tool card on screen; do not only draw a circle or reply in text. " +\n'
        '            "After placing it, tell the user briefly to tap the black pill.\\n" +\n'
    )
    old_clear_prompt_line = (
        '            "@taku clear_widget = completely remove and dismiss the active floating widget card and its entry pill (do not collapse). Use this when the user asks to clear/close/remove the card or widget (清空/关掉/关闭/移除卡片或工具卡).\\n" +\n'
    )
    look_prompt_line = '            "@taku look x,y = the next frames show the area around image pixels x,y enlarged in a framed box, for small text. " +'
    prev_v6_blind_block = (
        '            "@taku widget {\\"label\\":\\"短标题\\",\\"x\\":X,\\"y\\":Y,\\"request\\":\\"详尽自包含需求\\"} = 在当前屏幕放置端侧生成的透明无重背景、一屏紧凑的自由 HTML5/Canvas 互动卡片胶囊" +\n'
        '            "（带专属 8×8 点阵图标，支持从当前屏幕自动裁剪实物图贴入卡片）。关键约束：下游第一阶段看不到屏幕，完全依赖你的 request！" +\n'
        '            "因此 request 严禁只写一句笼统标题，必须详尽、自包含（紧凑精炼，≤900字，合法单行JSON且request内避免未转义双引号），按需提供以下 4 个部分：\\n" +\n'
        '            "  1. 当前场景与目标（Context & Goal）：说明当前是什么 App/页面（如小红书笔记、微信聊天、商品页、菜单、K线等）及用户想完成的核心任务。\\n" +\n'
        '            "  2. 交互形态与控件（Interactions）：具体说明需要的交互（如滑杆、步进器、点击切换排序/筛选、勾选清单、自由绘画 Canvas、计时器/番茄钟、小游戏等；不局限于滑杆）、默认初始态和实时联动逻辑。\\n" +\n'
        '            "  3. 屏幕上的真实数据（Exact On-Screen Data）：把当前屏幕肉眼可见的关键实体名、数字、价格、克重、热量、配比、时间、选项、公式或要点原样抄入 request，绝不省略让下游瞎编。\\n" +\n'
        '            "  4. 可裁剪的屏幕实物图（Screen Cutout Images，仅屏幕上有合适图片时提供，最多 4 张）：明确列出每张图的物体名称、视觉特征和大致位置（如「从屏幕裁剪实物图贴入：1. 溏心煮鸡蛋(左上)；2. 香煎三文鱼(中部)；3. 蒜香大虾(右下)」），让下游声明对应 data-slot/data-query 图槽；纯计算/画板/无图场景则说明「无需裁图」。\\n" +\n'
        '            "字段与落点规范：label 为 2–6 个中文字符的直白短标题（如「营养对比」「AA分账」「自由画板」）；" +\n'
        '            "x,y 为图像像素或 0..1 归一化坐标，贴近相关内容边缘，避开顶部系统状态栏（y < 0.08）和底部导航栏（y > 0.88），尽量不遮挡核心正文。\\n" +\n'
        '            "放置后回复：后台已自动开始预生成，放好胶囊后只需简短一句话提示用户点黑胶囊打开，不要口头长篇复述卡片内容。\\n" +\n'
        '            "@taku clear_widget = 彻底销毁并关闭当前悬浮工具卡及其入口胶囊（不收纳）。用户要求清空/关掉/关闭/移除卡片或工具卡时调用。\\n" +\n'
    )
    v7_widget_block = (
        '            "@taku widget {\\"label\\":\\"短标题\\",\\"x\\":X,\\"y\\":Y,\\"request\\":\\"详尽自包含需求\\"} = 在当前屏幕放置端侧生成的透明无重背景、一屏紧凑的自由 HTML5/Canvas 互动卡片胶囊" +\n'
        '            "（带专属 8×8 点阵图标，支持从当前屏幕自动高清裁剪实物图贴入卡片）。" +\n'
        '            "下游卡片引擎会直接看到当前屏幕截图，但仍需要你在 request 中把以下 4 块必要信息写详细（紧凑精炼，≤900字，合法单行JSON且request内避免未转义双引号）：\\n" +\n'
        '            "  1. 用户意图与核心任务：说明用户想在这页干什么（算/比/画/计时/操作等）。\\n" +\n'
        '            "  2. 交互形态与控件逻辑：具体要哪些控件（如滑杆、步进器、排序切换、筛选、勾选、自由画板 Canvas、计时器、小游戏等）、默认初始态和联动方式。\\n" +\n'
        '            "  3. 需要重点读取/聚焦的屏幕要素：指明屏幕里要重点提取或对比的条目、关键数字或区域（避免信息太多抓偏重点）。\\n" +\n'
        '            "  4. 建议裁剪贴入的屏幕实物图（按需，最多 4 项）：若画面里有适合贴进卡片的实物/菜品/商品图，点名列出物体名及位置提示（如「1. 溏心煮鸡蛋(左上)；2. 香煎三文鱼(中部)」），让下游声明 data-slot/data-query 图槽；无需裁图则注明「无需裁图」。\\n" +\n'
        '            "字段与落点规范：label 为 2–6 个中文字符的直白短标题（如「营养对比」「AA分账」「自由画板」）；" +\n'
        '            "x,y 为图像像素或 0..1 归一化坐标，贴近相关内容边缘，避开顶部系统状态栏（y < 0.08）和底部导航栏（y > 0.88），尽量不遮挡核心正文。\\n" +\n'
        '            "放置后回复：后台已自动开始预生成，放好胶囊后只需简短一句话提示用户点黑胶囊打开，不要口头长篇复述卡片内容。\\n" +\n'
    )
    replace_any(
        prompts,
        [
            v7_widget_block + '            "@taku clear_widget = 彻底销毁并关闭当前悬浮工具卡及其入口胶囊（不收纳）。用户要求清空/关掉/关闭/移除卡片或工具卡时调用。\\n" +\n' + look_prompt_line,
            prev_v6_blind_block + look_prompt_line,
            old_widget_prompt_line + old_widget_prompt_line + old_clear_prompt_line + look_prompt_line,
            old_widget_prompt_line + old_clear_prompt_line + look_prompt_line,
            old_widget_prompt_line + look_prompt_line,
            look_prompt_line,
        ],
        v7_widget_block
        + '            "@taku update_widget {\\"target\\":\\"可选卡片名\\",\\"request\\":\\"具体修改要求\\"} = 原地热更新已有互动卡片（复用上下文前缀缓存，无需销毁重弹）。" +\n'
        + '            "当用户想修改当前悬浮胶囊/卡片（无论是否已点开），或在桌面 Panels 页点名修改某张已 Pin 卡片时，直接调用 @taku update_widget 原地热更新，不要先 clear_widget 再重放胶囊；" +\n'
        + '            "修改当前活跃胶囊/卡片时 target 可省略（也可直接传纯文本：@taku update_widget 具体修改要求）；在桌面 Panels 或隔空点名某张已 Pin 卡片时，把屏幕上看到的卡片标题填进 target。\\n" +\n'
        + '            "@taku clear_widget = 彻底销毁并关闭当前悬浮工具卡及其入口胶囊（不收纳）。用户要求清空/关掉/关闭/移除卡片或工具卡时调用。\\n" +\n'
        + look_prompt_line,
    )

    # 2. SkydiveCommands.kt
    commands = skydive / 'SkydiveCommands.kt'
    replace_any(
        commands,
        [
            '    /** Place an interactive floating widget pill via the on-device widget engine. */\n'
            '    data class Widget(\n'
            '        val spec: SkydiveWidgetSpec,\n'
            '    ) : ScreenCommand\n\n'
            '    /** Completely remove the active floating widget card and pill. */\n'
            '    data object ClearWidget : ScreenCommand\n'
            '}',
            '    /** Place an interactive floating MDX widget pill via the Mac mini bridge. */\n'
            '    data class Widget(\n'
            '        val spec: SkydiveWidgetSpec,\n'
            '    ) : ScreenCommand\n\n'
            '    /** Completely remove the active floating MDX widget card and pill. */\n'
            '    data object ClearWidget : ScreenCommand\n'
            '}',
            '    /** Place an interactive floating MDX widget pill via the Mac mini bridge. */\n'
            '    data class Widget(\n'
            '        val spec: SkydiveWidgetSpec,\n'
            '    ) : ScreenCommand\n'
            '}',
            '    /** Hand work to an agent in the background. */\n'
            '    data class Task(\n'
            '        val prompt: String,\n'
            '        val route: TaskRoute = TaskRoute.PHONE,\n'
            '    ) : ScreenCommand\n'
            '}',
        ],
        '    /** Place an interactive floating widget pill via the on-device widget engine. */\n'
        '    data class Widget(\n'
        '        val spec: SkydiveWidgetSpec,\n'
        '    ) : ScreenCommand\n\n'
        '    /** In-place hot update for an active floating widget or pinned desktop panel card. */\n'
        '    data class UpdateWidget(\n'
        '        val spec: SkydiveWidgetUpdateSpec,\n'
        '    ) : ScreenCommand\n\n'
        '    /** Completely remove the active floating widget card and pill. */\n'
        '    data object ClearWidget : ScreenCommand\n'
        '}',
    )
    replace_any(
        commands,
        [
            '    /** Placing or clearing a floating widget does not touch the underlying app, so animations must not block it. */\n'
            '    fun isWidget(command: JsonObject): Boolean = command.str("type") in WIDGET_TYPES || localVerb(command) in WIDGET_VERBS || command.str("type") in WIDGET_CLEAR_TYPES || localVerb(command) in WIDGET_CLEAR_VERBS',
            '    /** Placing a floating widget pill does not touch the underlying app, so animations must not block it. */\n'
            '    fun isWidget(command: JsonObject): Boolean = command.str("type") in WIDGET_TYPES || localVerb(command) in WIDGET_VERBS',
            '    /** Speech is a reply, not an action: like ink, it does not depend on what happened to the commands before it. */\n'
            '    fun isSpeech(command: JsonObject): Boolean = localVerb(command) == "say"',
        ],
        '    /** Placing, updating, or clearing a floating widget does not touch the underlying app, so animations must not block it. */\n'
        '    fun isWidget(command: JsonObject): Boolean =\n'
        '        command.str("type") in WIDGET_TYPES || localVerb(command) in WIDGET_VERBS ||\n'
        '            command.str("type") in WIDGET_UPDATE_TYPES || localVerb(command) in WIDGET_UPDATE_VERBS ||\n'
        '            command.str("type") in WIDGET_CLEAR_TYPES || localVerb(command) in WIDGET_CLEAR_VERBS',
    )
    replace_any(
        commands,
        [
            '                in WIDGET_TYPES -> {\n'
            '                    ScreenCommand.Widget(SkydiveWidgetParser.fromJson(this, display))\n'
            '                }\n\n'
            '                in WIDGET_CLEAR_TYPES -> {\n'
            '                    ScreenCommand.ClearWidget\n'
            '                }\n\n'
            '                else -> {',
            '                in WIDGET_TYPES -> {\n'
            '                    ScreenCommand.Widget(SkydiveWidgetParser.fromJson(this, display))\n'
            '                }\n\n'
            '                else -> {',
            '                "computer.confirm" -> {\n'
            '                    // It may point at what it means.\n'
            '                    cursor = optionalPoint(this, cursor)\n'
            '                    val words = CONFIRM_WORDS.mapNotNull { str(it)?.trim()?.takeIf(String::isNotEmpty) }.distinctBy(String::lowercase)\n'
            '                    ScreenCommand.Confirm(words.firstOrNull(), words.drop(1).joinToString("\\n").ifEmpty { null }, this["ms"]?.number()?.takeIf { it.isFinite() && it > 0 }?.toLong())\n'
            '                }\n\n'
            '                else -> {',
        ],
        '                in WIDGET_TYPES -> {\n'
        '                    ScreenCommand.Widget(SkydiveWidgetParser.fromJson(this, display))\n'
        '                }\n\n'
        '                in WIDGET_UPDATE_TYPES -> {\n'
        '                    ScreenCommand.UpdateWidget(SkydiveWidgetUpdateParser.fromJson(this))\n'
        '                }\n\n'
        '                in WIDGET_CLEAR_TYPES -> {\n'
        '                    ScreenCommand.ClearWidget\n'
        '                }\n\n'
        '                else -> {',
    )
    replace_any(
        commands,
        [
            '            in WIDGET_VERBS -> ScreenCommand.Widget(SkydiveWidgetParser.parse(rest, display))\n'
            '            in WIDGET_CLEAR_VERBS -> ScreenCommand.ClearWidget',
            '            in WIDGET_VERBS -> ScreenCommand.Widget(SkydiveWidgetParser.parse(rest, display))',
        ],
        '            in WIDGET_VERBS -> ScreenCommand.Widget(SkydiveWidgetParser.parse(rest, display))\n'
        '            in WIDGET_UPDATE_VERBS -> ScreenCommand.UpdateWidget(SkydiveWidgetUpdateParser.parse(rest))\n'
        '            in WIDGET_CLEAR_VERBS -> ScreenCommand.ClearWidget',
    )
    replace_any(
        commands,
        [
            '        val WIDGET_TYPES = setOf("computer.widget", "place_widget", "mark_widget")\n'
            '        val WIDGET_VERBS = setOf("widget", "card", "place_widget", "mark_widget")\n'
            '        val WIDGET_CLEAR_TYPES = setOf("computer.widget.clear", "clear_widget", "close_widget", "dismiss_widget")\n'
            '        val WIDGET_CLEAR_VERBS = setOf("clear_widget", "close_widget", "dismiss_widget", "clear_card", "close_card")',
            '        val WIDGET_TYPES = setOf("computer.widget", "place_widget", "mark_widget")\n'
            '        val WIDGET_VERBS = setOf("widget", "card", "place_widget", "mark_widget")',
        ],
        '        val WIDGET_TYPES = setOf("computer.widget", "place_widget", "mark_widget")\n'
        '        val WIDGET_VERBS = setOf("widget", "card", "place_widget", "mark_widget")\n'
        '        val WIDGET_UPDATE_TYPES = setOf("computer.widget.update", "update_widget", "edit_widget", "modify_widget")\n'
        '        val WIDGET_UPDATE_VERBS = setOf("update_widget", "edit_widget", "modify_widget", "update_card", "edit_card")\n'
        '        val WIDGET_CLEAR_TYPES = setOf("computer.widget.clear", "clear_widget", "close_widget", "dismiss_widget")\n'
        '        val WIDGET_CLEAR_VERBS = setOf("clear_widget", "close_widget", "dismiss_widget", "clear_card", "close_card")',
    )
    replace_any(
        commands,
        [
            '                "computer.widget", "place_widget", "mark_widget",\n'
            '                "computer.widget.clear", "clear_widget", "close_widget", "dismiss_widget",\n'
            '            )',
            '                "computer.widget", "place_widget", "mark_widget",\n'
            '            )',
        ],
        '                "computer.widget", "place_widget", "mark_widget",\n'
        '                "computer.widget.update", "update_widget", "edit_widget", "modify_widget",\n'
        '                "computer.widget.clear", "clear_widget", "close_widget", "dismiss_widget",\n'
        '            )',
    )

    # 3. SkydiveSession.kt
    session = skydive / 'SkydiveSession.kt'
    replace_any(
        session,
        [
            '    /** Throws [SkydiveRejected] when the floating MDX widget pill could not be placed. */\n'
            '    suspend fun placeWidget(spec: SkydiveWidgetSpec): String = throw SkydiveRejected("floating widgets are unavailable")\n\n'
            '    /** Completely removes the active floating MDX widget card and pill. */\n'
            '    suspend fun clearWidget(): String = throw SkydiveRejected("floating widgets are unavailable")',
            '    /** Throws [SkydiveRejected] when the floating MDX widget pill could not be placed. */\n'
            '    suspend fun placeWidget(spec: SkydiveWidgetSpec): String = throw SkydiveRejected("floating widgets are unavailable")',
            '    /** Throws [SkydiveRejected] when the task was not handed over. Its answer arrives through [notices]. */\n'
            '    suspend fun startTask(\n'
            '        prompt: String,\n'
            '        route: TaskRoute,\n'
            '    ): Unit = throw SkydiveRejected("no background agent is available")',
        ],
        '    /** Throws [SkydiveRejected] when the floating MDX widget pill could not be placed. */\n'
        '    suspend fun placeWidget(spec: SkydiveWidgetSpec): String = throw SkydiveRejected("floating widgets are unavailable")\n\n'
        '    /** In-place hot update for an active floating widget or a pinned desktop panel card. */\n'
        '    suspend fun updateWidget(spec: SkydiveWidgetUpdateSpec): String = throw SkydiveRejected("floating widgets are unavailable")\n\n'
        '    /** Completely removes the active floating MDX widget card and pill. */\n'
        '    suspend fun clearWidget(): String = throw SkydiveRejected("floating widgets are unavailable")',
    )

    # 4. SkydiveAgent.kt
    agent = skydive / 'SkydiveAgent.kt'
    replace_any(
        agent,
        [
            '                } else if (commands.isSpeech(command)) {\n'
            '                    true',
            '                } else if (commands.isSpeech(command) || commands.isWidget(command)) {\n'
            '                    true',
        ],
        '                } else if (commands.isSpeech(command) || commands.isWidget(command)) {\n'
        '                    true',
    )
    replace_any(
        agent,
        [
            '            val held = asked != null && !drawing && !commands.isSpeech(command) && type !in WHILE_ASKING',
            '            val held = asked != null && !drawing && !commands.isSpeech(command) && !commands.isWidget(command) && type !in WHILE_ASKING',
        ],
        '            val held = asked != null && !drawing && !commands.isSpeech(command) && !commands.isWidget(command) && type !in WHILE_ASKING',
    )
    replace_any(
        agent,
        [
            '                        is ScreenCommand.Widget -> {\n'
            '                            kind = "widget"\n'
            '                            val note = session.placeWidget(action.spec)\n'
            '                            answers++\n'
            '                            latestReply = "已放置工具卡：${action.spec.label}"\n'
            '                            steps += PhoneActionStep(steps.size + 1, "widget", "${action.spec.label}: ${action.spec.request}", "ok", backend = session.backend)\n'
            '                            session.note(note)\n'
            '                            progress(SessionPhase.LISTENING, "已放置工具卡：${action.spec.label}，点胶囊打开")\n'
            '                        }\n\n'
            '                        is ScreenCommand.ClearWidget -> {\n'
            '                            kind = "clear_widget"\n'
            '                            val note = session.clearWidget()\n'
            '                            answers++\n'
            '                            latestReply = "已清空悬浮工具卡"\n'
            '                            steps += PhoneActionStep(steps.size + 1, "clear_widget", "clear", "ok", backend = session.backend)\n'
            '                            session.note(note)\n'
            '                            progress(SessionPhase.LISTENING, "已清空悬浮工具卡")\n'
            '                        }',
            '                        is ScreenCommand.Widget -> {\n'
            '                            kind = "widget"\n'
            '                            val note = session.placeWidget(action.spec)\n'
            '                            answers++\n'
            '                            latestReply = "已放置工具卡：${action.spec.label}"\n'
            '                            steps += PhoneActionStep(steps.size + 1, "widget", "${action.spec.label}: ${action.spec.request}", "ok", backend = session.backend)\n'
            '                            session.note(note)\n'
            '                            progress(SessionPhase.LISTENING, "已放置工具卡：${action.spec.label}，点胶囊展开")\n'
            '                        }',
            '                        is ScreenCommand.Task -> {\n'
            '                            kind = "task"\n'
            '                            session.startTask(action.prompt, action.route)\n'
            '                            steps += PhoneActionStep(steps.size + 1, "task", action.prompt, "ok", backend = session.backend)\n'
            '                            session.note(passedOn(action.route))\n'
            '                        }',
        ],
        '                        is ScreenCommand.Task -> {\n'
        '                            kind = "task"\n'
        '                            session.startTask(action.prompt, action.route)\n'
        '                            steps += PhoneActionStep(steps.size + 1, "task", action.prompt, "ok", backend = session.backend)\n'
        '                            session.note(passedOn(action.route))\n'
        '                        }\n\n'
        '                        is ScreenCommand.Widget -> {\n'
        '                            kind = "widget"\n'
        '                            val note = session.placeWidget(action.spec)\n'
        '                            answers++\n'
        '                            latestReply = "已放置工具卡：${action.spec.label}"\n'
        '                            steps += PhoneActionStep(steps.size + 1, "widget", "${action.spec.label}: ${action.spec.request}", "ok", backend = session.backend)\n'
        '                            session.note(note)\n'
        '                            progress(SessionPhase.LISTENING, "已放置工具卡：${action.spec.label}，点胶囊打开")\n'
        '                        }\n\n'
        '                        is ScreenCommand.UpdateWidget -> {\n'
        '                            kind = "update_widget"\n'
        '                            val note = session.updateWidget(action.spec)\n'
        '                            answers++\n'
        '                            val targetHint = action.spec.target?.takeIf { it.isNotBlank() }?.let { "「$it」" } ?: "工具卡"\n'
        '                            latestReply = "已原地更新$targetHint"\n'
        '                            steps += PhoneActionStep(steps.size + 1, "update_widget", "${action.spec.target.orEmpty()}: ${action.spec.request}", "ok", backend = session.backend)\n'
        '                            session.note(note)\n'
        '                            progress(SessionPhase.LISTENING, "已原地更新$targetHint")\n'
        '                        }\n\n'
        '                        is ScreenCommand.ClearWidget -> {\n'
        '                            kind = "clear_widget"\n'
        '                            val note = session.clearWidget()\n'
        '                            answers++\n'
        '                            latestReply = "已清空悬浮工具卡"\n'
        '                            steps += PhoneActionStep(steps.size + 1, "clear_widget", "clear", "ok", backend = session.backend)\n'
        '                            session.note(note)\n'
        '                            progress(SessionPhase.LISTENING, "已清空悬浮工具卡")\n'
        '                        }',
    )

    # 5. AndroidSkydiveSession.kt + ScreenTransport + HaiProScreenService on-device capture hooks
    screen_req = root / 'flavors/haipro/taku-live/src/main/java/org/agentos/agent/live/control/ScreenCommandRequest.kt'
    replace_once(
        screen_req,
        '    /** [closeUp] also returns that part of the screen in physical pixels, [described] what the apps say about it. */\n'
        '    suspend fun capture(closeUp: ScreenRect? = null, described: Boolean = false): org.agentos.agent.live.skydive.ScreenFrame',
        '    /** [closeUp] also returns that part of the screen in physical pixels, [described] what the apps say about it. */\n'
        '    suspend fun capture(closeUp: ScreenRect? = null, described: Boolean = false): org.agentos.agent.live.skydive.ScreenFrame\n'
        '    /** Captures a clean full-resolution software Bitmap for on-device Stage 2 widget cropping. */\n'
        '    suspend fun captureRaw(): android.graphics.Bitmap? = null',
    )
    screen_svc = taku_home / 'assistant/HaiProScreenService.kt'
    replace_once(
        screen_svc,
        '  private fun followFocus(): List<AccessibilityWindowInfo> {\n'
        '    val shown = windows\n'
        '    if (foreground.focus(shown.firstOrNull { it.isFocused }?.id)) fence.windowChanged()\n'
        '    return shown\n'
        '  }',
        '  private fun followFocus(): List<AccessibilityWindowInfo> {\n'
        '    val shown = windows\n'
        '    val focused = shown.firstOrNull { it.isFocused }\n'
        '    if (focused != null) {\n'
        '      if (foreground.front() == ScreenAccess.Front.UNKNOWN) {\n'
        '        val pkg = runCatching { focused.root?.packageName?.toString() }.getOrNull()\n'
        '        if (!pkg.isNullOrBlank()) foreground.opened(focused.id, pkg)\n'
        '      }\n'
        '      if (foreground.focus(focused.id)) fence.windowChanged()\n'
        '    }\n'
        '    return shown\n'
        '  }',
    )
    replace_once(
        screen_svc,
        '    override suspend fun capture(closeUp: ScreenRect?, described: Boolean): ScreenFrame = coroutineScope {',
        '    override suspend fun captureRaw(): Bitmap? {\n'
        '      val key = withContext(Dispatchers.Main.immediate) { lease ?: SystemTakuLive.permit()?.also { lease = it } } ?: return null\n'
        '      return withContext(Dispatchers.Main.immediate) {\n'
        '        runCatching {\n'
        '          withTimeout(2500) { captureMain(key) {} }\n'
        '        }.getOrNull()?.let { raw ->\n'
        '          org.agentos.agent.live.skydive.OnDeviceBitmapProcessor.toSoftwareBitmap(raw)\n'
        '        }\n'
        '      }\n'
        '    }\n\n'
        '    override suspend fun capture(closeUp: ScreenRect?, described: Boolean): ScreenFrame = coroutineScope {',
    )
    replace_once(
        screen_svc,
        '    internal fun transport(): ScreenTransport {\n'
        '      if (Build.VERSION.SDK_INT >= 30) return checkNotNull(instance).Transport()\n'
        '      throw UnsupportedOperationException("Taku Live 需要 Android 11 或更高版本")\n'
        '    }',
        '    internal fun transport(): ScreenTransport {\n'
        '      if (Build.VERSION.SDK_INT >= 30) return checkNotNull(instance).Transport()\n'
        '      throw UnsupportedOperationException("Taku Live 需要 Android 11 或更高版本")\n'
        '    }\n'
        '    internal suspend fun captureWidgetFrame(): Bitmap? {\n'
        '      if (Build.VERSION.SDK_INT < 30) return null\n'
        '      val svc = instance ?: return null\n'
        '      return withContext(Dispatchers.Main.immediate) {\n'
        '        if (!ScreenState.usable(svc) || svc.front() != ScreenAccess.Front.CLEAR) return@withContext null\n'
        '        delay((svc.nextCapture - SystemClock.elapsedRealtime()).coerceAtLeast(0L))\n'
        '        if (!ScreenState.usable(svc) || svc.front() != ScreenAccess.Front.CLEAR) return@withContext null\n'
        '        svc.captureBegan = SystemClock.elapsedRealtime()\n'
        '        svc.nextCapture = svc.captureBegan + 425L\n'
        '        runCatching {\n'
        '          withTimeout(2500) {\n'
        '            suspendCancellableCoroutine<Bitmap> { reply ->\n'
        '              svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : TakeScreenshotCallback {\n'
        '                override fun onSuccess(result: ScreenshotResult) {\n'
        '                  val buffer = result.hardwareBuffer\n'
        '                  try {\n'
        '                    if (!reply.isActive) return\n'
        '                    val bitmap = checkNotNull(Bitmap.wrapHardwareBuffer(buffer, result.colorSpace))\n'
        '                    reply.resume(bitmap) { _, lost, _ -> lost.recycle() }\n'
        '                  } catch (e: Exception) {\n'
        '                    if (reply.isActive) reply.resumeWithException(e)\n'
        '                  } finally {\n'
        '                    buffer.close()\n'
        '                  }\n'
        '                }\n'
        '                override fun onFailure(errorCode: Int) {\n'
        '                  if (reply.isActive) reply.resumeWithException(CaptureRejected(Build.VERSION.SDK_INT >= 34 && errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW))\n'
        '                }\n'
        '              })\n'
        '            }\n'
        '          }\n'
        '        }.getOrNull()?.let { raw ->\n'
        '          org.agentos.agent.live.skydive.OnDeviceBitmapProcessor.toSoftwareBitmap(raw)\n'
        '        }\n'
        '      }\n'
        '    }',
    )
    android_session = skydive / 'AndroidSkydiveSession.kt'
    replace_any(
        android_session,
        [
            '            SessionNotice.show(app, "$to：$prompt", SessionNotice.LONG_MS)\n'
            '        }\n'
            '    }\n\n'
            '    override suspend fun placeWidget(spec: SkydiveWidgetSpec): String {\n'
            '        val note = SkydiveWidgetBridge.place(app, spec) { screen.captureRaw() }\n'
            '        withContext(Dispatchers.Main.immediate) {\n'
            '            SessionNotice.show(app, "已放置悬浮工具卡：${spec.label}（点胶囊打开）", SessionNotice.LONG_MS)\n'
            '        }\n'
            '        return note\n'
            '    }\n\n'
            '    override suspend fun clearWidget(): String {\n'
            '        val note = SkydiveWidgetBridge.clear(app)\n'
            '        withContext(Dispatchers.Main.immediate) {\n'
            '            SessionNotice.show(app, "已清空悬浮工具卡", SessionNotice.SHORT_MS)\n'
            '        }\n'
            '        return note\n'
            '    }',
            '            SessionNotice.show(app, "$to：$prompt", SessionNotice.LONG_MS)\n'
            '        }\n'
            '    }',
        ],
        '            SessionNotice.show(app, "$to：$prompt", SessionNotice.LONG_MS)\n'
        '        }\n'
        '    }\n\n'
        '    override suspend fun placeWidget(spec: SkydiveWidgetSpec): String {\n'
        '        val note = SkydiveWidgetBridge.place(app, spec) { screen.captureRaw() }\n'
        '        withContext(Dispatchers.Main.immediate) {\n'
        '            SessionNotice.show(app, "已放置悬浮工具卡：${spec.label}（点胶囊打开）", SessionNotice.LONG_MS)\n'
        '        }\n'
        '        return note\n'
        '    }\n\n'
        '    override suspend fun updateWidget(spec: SkydiveWidgetUpdateSpec): String {\n'
        '        val note = SkydiveWidgetBridge.updateWidget(app, spec) { screen.captureRaw() }\n'
        '        withContext(Dispatchers.Main.immediate) {\n'
        '            SessionNotice.show(app, note, SessionNotice.LONG_MS)\n'
        '        }\n'
        '        return note\n'
        '    }\n\n'
        '    override suspend fun clearWidget(): String {\n'
        '        val note = SkydiveWidgetBridge.clear(app)\n'
        '        withContext(Dispatchers.Main.immediate) {\n'
        '            SessionNotice.show(app, "已清空悬浮工具卡", SessionNotice.SHORT_MS)\n'
        '        }\n'
        '        return note\n'
        '    }',
    )

    # 6. QwenTools.kt (parity when user switches backend to Qwen)
    qwen_tools = qwen / 'QwenTools.kt'
    replace_once(
        qwen_tools,
        '            "run_task" -> local("task " + (str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")))',
        '            "run_task" -> local("task " + (str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")))\n'
        '            "place_widget" -> {\n'
        '                val label = str("text")?.trim()?.takeIf { it.isNotEmpty() } ?: refuse("缺少 text")\n'
        '                val req = str("prompt")?.trim()?.takeIf { it.isNotEmpty() } ?: label\n'
        '                val spot = runCatching { point("point") }.getOrNull()\n'
        '                val payload = buildJsonObject {\n'
        '                    put("label", label.take(10))\n'
        '                    put("request", req)\n'
        '                    if (spot != null) {\n'
        '                        put("x", spot.x)\n'
        '                        put("y", spot.y)\n'
        '                    }\n'
        '                }.toString()\n'
        '                local("widget $payload", ends = true)\n'
        '            }',
    )
    replace_once(
        qwen_tools,
        '                "run_task" to "把不需要看屏幕的工作（联网搜索、调研、长任务）交给手机上的后台 Agent。text 是完整的任务说明，包含用户给的所有细节。" +',
        '                "place_widget" to "在当前屏幕放置可交互悬浮工具卡胶囊。text 是 2-6 字短标题，point 是位置 [x,y]，prompt 是完整可交互工具需求与屏幕关键数值。" +\n'
        '                    "用户要求放工具卡/小工具/悬浮卡时用这个，不要只画圈或口头描述。",\n'
        '                "run_task" to "把不需要看屏幕的工作（联网搜索、调研、长任务）交给手机上的后台 Agent。text 是完整的任务说明，包含用户给的所有细节。" +',
    )
    replace_once(
        qwen_tools,
        '                                putJsonObject("text") { put("type", "string") }',
        '                                putJsonObject("text") { put("type", "string") }\n'
        '                                putJsonObject("prompt") { put("type", "string") }',
    )

    # 7. Network security config (extend existing taku_network_security.xml to allow Mac mini 192.168.1.4)
    nsc = agent_app / 'modules/taku-agent/android/src/main/res/xml/taku_network_security.xml'
    replace_once(
        nsc,
        '    <domain includeSubdomains="false">127.0.0.1</domain>\n'
        '    <domain includeSubdomains="false">localhost</domain>',
        '    <domain includeSubdomains="false">127.0.0.1</domain>\n'
        '    <domain includeSubdomains="false">localhost</domain>\n'
        '    <domain includeSubdomains="false">192.168.1.4</domain>',
    )

    # 8. Bump versionCode -> 43 and versionName -> 0.5.23-widget8
    app_json = agent_app / 'app.json'
    replace_any(
        app_json,
        [
            '    "version": "0.5.23-widget7",\n',
            '    "version": "0.5.23-widget6",\n',
            '    "version": "0.5.23-widget5",\n',
            '    "version": "0.5.23-widget4",\n',
            '    "version": "0.5.23-widget3",\n',
            '    "version": "0.5.23-widget2",\n',
            '    "version": "0.5.23-widget1",\n',
            '    "version": "0.5.23",\n',
        ],
        '    "version": "0.5.23-widget8",\n',
    )
    replace_any(
        app_json,
        [
            '      "versionCode": 42,\n',
            '      "versionCode": 41,\n',
            '      "versionCode": 40,\n',
            '      "versionCode": 39,\n',
            '      "versionCode": 38,\n',
            '      "versionCode": 37,\n',
            '      "versionCode": 36,\n',
            '      "versionCode": 35,\n',
        ],
        '      "versionCode": 43,\n',
    )
    app_gradle = agent_app / 'android/app/build.gradle'
    if app_gradle.is_file():
        replace_any(
            app_gradle,
            [
                '        versionCode 42\n        versionName "0.5.23-widget7"',
                '        versionCode 41\n        versionName "0.5.23-widget6"',
                '        versionCode 40\n        versionName "0.5.23-widget5"',
                '        versionCode 39\n        versionName "0.5.23-widget4"',
                '        versionCode 38\n        versionName "0.5.23-widget3"',
                '        versionCode 37\n        versionName "0.5.23-widget2"',
                '        versionCode 36\n        versionName "0.5.23-widget1"',
                '        versionCode 35\n        versionName "0.5.23"',
            ],
            '        versionCode 43\n        versionName "0.5.23-widget8"',
        )

    print('[done] All Skydive widget patches applied.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
