#!/usr/bin/env python3
"""Host tests for the HaiPro Suite APK sources (flavors/haipro/apps): manifests, packages, the family icon,
labels, the broker methods the apps call and the build script.
No device, SDK or network needed; set HAIPRO_SUITE_BUILD=1 to also build and verify the four APKs."""
import os
import pathlib
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET

FLAVOR = pathlib.Path(__file__).resolve().parents[1]
REPO = FLAVOR.parents[1]
APPS_DIR = FLAVOR / "apps"
SHARED = APPS_DIR / "shared"
ANDROID = "{http://schemas.android.com/apk/res/android}"
APPS = {
    "daily": ("org.haipro.daily", "HaiPro Daily", "HaiPro 日报"),
    "memory": ("org.haipro.memory", "HaiPro Memory & Cards", "HaiPro 记忆与名片"),
    "inkboard": ("org.haipro.inkboard", "HaiPro InkBoard", "HaiPro 白板"),
    "pulse": ("org.haipro.pulse", "HaiPro Pulse", "HaiPro 指挥台"),
}
EMBER = "#FFFF6A3D"
OPEN_ACCESS = "org.agentos.assistant.open-access"


def manifest(app):
    return ET.parse(APPS_DIR / app / "AndroidManifest.xml").getroot()


def java_sources(app=None):
    roots = [SHARED / "src"] + ([APPS_DIR / app / "src"] if app else [APPS_DIR / name / "src" for name in APPS])
    return [p for root in roots for p in root.rglob("*.java")]


def broker_actions():
    text = (REPO / "system/assistant/broker/org/agentos/lab/HaiproControl.java").read_text(encoding="utf-8")
    block = re.search(r"static final Set<String> CORE_ACTIONS = Set\.of\((.*?)\);", text, re.S).group(1)
    return set(re.findall(r'"([^"]+)"', block))


def event_actions():
    """The proactive event bus's user surface (`events/<action>` → ProactiveEvents.control), from CONTROL_FIELDS."""
    text = (REPO / "system/assistant/broker/org/agentos/lab/ProactiveEvents.java").read_text(encoding="utf-8")
    block = re.search(r"CONTROL_FIELDS = Map\.ofEntries\((.*?)\);\n", text, re.S).group(1)
    return {"events/" + name for name in re.findall(r'Map\.entry\("([a-zA-Z]+)"', block)}


class SuiteLayout(unittest.TestCase):
    def test_four_apps_and_shared(self):
        self.assertEqual(sorted(p.name for p in APPS_DIR.iterdir() if (p / "AndroidManifest.xml").is_file()), sorted(APPS))
        for path in ("shared/src/org/haipro/suite/Broker.java", "shared/src/org/haipro/suite/Ui.java",
                     "shared/res/drawable/hp_icon_background.xml", "build-suite.sh", "test-host.sh", "README.md"):
            self.assertTrue((APPS_DIR / path).is_file(), path)

    def test_manifests(self):
        for app, (package, _, _) in APPS.items():
            with self.subTest(app=app):
                root = manifest(app)
                self.assertEqual(root.get("package"), package)
                self.assertTrue(int(root.get(ANDROID + "versionCode")) >= 1)
                sdk = root.find("uses-sdk")
                self.assertEqual(sdk.get(ANDROID + "minSdkVersion"), "36")
                self.assertEqual(sdk.get(ANDROID + "targetSdkVersion"), "36")
                application = root.find("application")
                self.assertEqual(application.get(ANDROID + "icon"), "@mipmap/ic_launcher")
                self.assertEqual(application.get(ANDROID + "label"), "@string/app_name")
                self.assertEqual(application.get(ANDROID + "theme"), "@style/Theme.HaiPro")
                self.assertEqual(application.get(ANDROID + "allowBackup"), "false")
                launchers = [a for a in application.findall("activity")
                             if any(c.get(ANDROID + "name") == "android.intent.category.LAUNCHER" for c in a.iter("category"))]
                self.assertEqual(len(launchers), 1)
                self.assertEqual(launchers[0].get(ANDROID + "name"), ".MainActivity")
                self.assertEqual(launchers[0].get(ANDROID + "exported"), "true")
                for activity in application.findall("activity"):
                    if activity is not launchers[0]:
                        self.assertEqual(activity.get(ANDROID + "exported"), "false", "only the launcher activity is exported")
                self.assertFalse(application.findall("provider") + application.findall("service") + application.findall("receiver"))
                main_class = APPS_DIR / app / "src/org/haipro" / app / "MainActivity.java"
                self.assertIn("package " + package + ";", main_class.read_text(encoding="utf-8"))

    def test_permissions_offline_and_minimal(self):
        for app in APPS:
            with self.subTest(app=app):
                permissions = {p.get(ANDROID + "name") for p in manifest(app).findall("uses-permission")}
                self.assertNotIn("android.permission.INTERNET", permissions, "the suite never talks to a network")
                # Pulse reads today's calendar on the phone (asked only when tapped); nothing else asks for anything.
                self.assertEqual(permissions, {"android.permission.READ_CALENDAR"} if app == "pulse" else set())

    def test_package_visibility(self):
        for app in APPS:
            with self.subTest(app=app):
                queries = manifest(app).find("queries")
                providers = {p.get(ANDROID + "authorities") for p in queries.findall("provider")}
                packages = {p.get(ANDROID + "name") for p in queries.findall("package")}
                self.assertIn("org.agentos.agent", packages)
                uses_broker = any("Broker.call(" in p.read_text(encoding="utf-8") for p in java_sources(app) if "/shared/" not in str(p))
                self.assertEqual(OPEN_ACCESS in providers, uses_broker, "query the provider exactly when the app calls the broker")

    def test_labels(self):
        for app, (_, en, zh) in APPS.items():
            with self.subTest(app=app):
                for folder, label in (("values", en), ("values-zh", zh)):
                    strings = ET.parse(APPS_DIR / app / "res" / folder / "strings.xml").getroot()
                    self.assertEqual(strings.find("string[@name='app_name']").text, label)


class FamilyIcon(unittest.TestCase):
    def test_adaptive_icon_shares_the_base(self):
        for app in APPS:
            with self.subTest(app=app):
                icon = ET.parse(APPS_DIR / app / "res/mipmap-anydpi-v26/ic_launcher.xml").getroot()
                self.assertEqual(icon.tag, "adaptive-icon")
                self.assertEqual(icon.find("background").get(ANDROID + "drawable"), "@drawable/hp_icon_background")
                self.assertEqual(icon.find("foreground").get(ANDROID + "drawable"), "@drawable/hp_icon_glyph")
                self.assertEqual(icon.find("monochrome").get(ANDROID + "drawable"), "@drawable/hp_icon_glyph")
                self.assertFalse((APPS_DIR / app / "res/drawable/hp_icon_background.xml").exists(), "the base lives only in shared/")

    def test_base_is_charcoal_with_a_hairline(self):
        base = ET.parse(SHARED / "res/drawable/hp_icon_background.xml").getroot()
        paths = base.findall("path")
        self.assertEqual(paths[0].get(ANDROID + "fillColor"), "#FF0B0B0D")
        self.assertEqual(paths[1].get(ANDROID + "strokeColor"), "#FF2A2A30")

    def test_each_glyph_is_white_line_art_with_one_spark(self):
        glyphs = {}
        for app in APPS:
            with self.subTest(app=app):
                root = ET.parse(APPS_DIR / app / "res/drawable/hp_icon_glyph.xml").getroot()
                self.assertEqual((root.get(ANDROID + "viewportWidth"), root.get(ANDROID + "viewportHeight")), ("108", "108"))
                paths = root.findall("path")
                sparks = [p for p in paths if p.get(ANDROID + "fillColor") == EMBER]
                self.assertEqual(len(sparks), 1, "exactly one ember spark")
                colors = {p.get(ANDROID + "strokeColor") or p.get(ANDROID + "fillColor") for p in paths if p not in sparks}
                self.assertEqual(colors, {"#FFFFFFFF"}, "everything else is white")
                for p in paths:
                    for number in re.findall(r"-?\d+(?:\.\d+)?", p.get(ANDROID + "pathData")):
                        self.assertLessEqual(abs(float(number)), 108)
                glyphs[app] = "".join(p.get(ANDROID + "pathData") for p in paths)
        self.assertEqual(len(set(glyphs.values())), len(APPS), "every app has its own glyph")


class BrokerContract(unittest.TestCase):
    def test_every_called_method_exists_and_is_routed(self):
        actions = broker_actions() | event_actions()
        provider = (REPO / "system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java").read_text(encoding="utf-8")
        called = set()
        for path in java_sources():
            for literal in re.findall(r'"[^"\n]*"', path.read_text(encoding="utf-8")):
                called |= set(re.findall(r"\b(?:brief|daily|assets|workitems|delegate|ambient|ota|inkboard|miniapps|work|pulse|goals|events|remote|heartbeat)"
                                         r"/[a-z][a-z/-]*[a-z]", literal))
        expected = {"daily/front", "daily/editions/get", "daily/editions/list", "daily/editions/seal", "daily/feedback/set",
                    "daily/sources/list", "daily/sources/add", "daily/sources/update", "daily/sources/remove",
                    "delegate/nodes", "ambient/recent", "ota/status", "ota/check",
                    "assets/profile/get", "assets/facts/list", "assets/facts/upsert", "assets/facts/retire",
                    "assets/cards/list", "assets/cards/search", "assets/cards/get", "assets/cards/upsert", "assets/cards/delete",
                    "assets/profile/set", "assets/profile/node", "assets/soul/get", "assets/soul/set",
                    # HaiPro Pulse: 脉搏, 目标, 钩子, 节点.
                    "pulse/get", "pulse/set", "heartbeat/status", "ambient/config",
                    "goals/list", "goals/add", "goals/update", "goals/pause", "goals/resume", "goals/complete", "goals/delete",
                    "events/list", "events/set", "events/delete", "remote/nodes",
                    # HaiPro InkBoard.
                    "inkboard/list", "inkboard/get", "inkboard/archive", "inkboard/unarchive", "inkboard/delete"}
        self.assertTrue(expected <= called, sorted(expected - called))
        for method in sorted(called):
            with self.subTest(method=method):
                self.assertIn(method, actions, "HaiproControl has no such action")
                family = method.split("/")[0] + "/"
                self.assertIn('method.startsWith("' + family + '")', provider, "the open-access provider routes it to the broker")

    def test_layout_never_lets_a_bare_view_fill_the_screen(self):
        # A bare View asked to wrap takes all the height it is offered: on main this pushed every suite app's
        # body off screen (only the header row showed) and turned hairlines into grey blocks.
        ui = (SHARED / "src/org/haipro/suite/Ui.java").read_text(encoding="utf-8")
        self.assertIn("top.addView(flex, new LinearLayout.LayoutParams(0, 0, 1f));", ui)
        self.assertIn("setMeasuredDimension(getDefaultSize(getSuggestedMinimumWidth(), widthSpec), hair);", ui)
        for path in java_sources():
            text = path.read_text(encoding="utf-8")
            with self.subTest(path=str(path.relative_to(APPS_DIR))):
                self.assertNotRegex(text, r"addView\(new View\([a-z]+\), (Ui\.)?weight\(")

    def test_sheet_handles_the_keyboard_itself(self):
        # targetSdk 36 enforces edge-to-edge, so SOFT_INPUT_ADJUST_RESIZE no longer shrinks a dialog.
        sheet = (SHARED / "src/org/haipro/suite/Sheet.java").read_text(encoding="utf-8")
        self.assertIn("WindowInsets.Type.ime()", sheet)
        self.assertNotIn("SOFT_INPUT_ADJUST_RESIZE);", sheet)

    def test_no_invented_names(self):
        text = "\n".join(p.read_text(encoding="utf-8") for p in java_sources())
        for wrong in ('"work/list"', '"miniapps/'):
            self.assertNotIn(wrong, text)

    def test_no_bundled_data_or_network(self):
        for path in java_sources() + list(APPS_DIR.rglob("*.xml")):
            text = path.read_text(encoding="utf-8")
            with self.subTest(path=str(path.relative_to(APPS_DIR))):
                urls = [u for u in re.findall(r"https?://[^\s\"'<>]+", text) if not u.startswith("http://schemas.android.com/")]
                self.assertEqual(urls, [])
                self.assertIsNone(re.search(r"\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b", text), "no IP addresses")
                self.assertIsNone(re.search(r"[\w.+-]+@[\w-]+\.[\w.]+", text.replace("@string/", "").replace("@style/", "")
                                            .replace("@mipmap/", "").replace("@drawable/", "").replace("@color/", "")
                                            .replace("@android:", "").replace("@Override", "").replace("@SuppressLint", "")
                                            .replace("@SuppressWarnings", "").replace("@JavascriptInterface", "")), "no e-mail addresses")

    def test_no_html_mini_app_host(self):
        """HaiPro apps are native APKs only: no suite app embeds a WebView sandbox or talks to a mini-app library."""
        self.assertFalse((APPS_DIR / "tools").exists())
        self.assertFalse((SHARED / "src/org/haipro/suite/core/MiniAppGuard.java").exists())
        for path in java_sources() + list(APPS_DIR.rglob("*.xml")):
            with self.subTest(path=str(path.relative_to(APPS_DIR))):
                text = path.read_text(encoding="utf-8")
                self.assertNotIn("WebView", text)
                self.assertNotIn("miniapps", text)


class InkBoardApp(unittest.TestCase):
    """HaiPro InkBoard plays the Agent's boards (inkboard/*) instead of being a free drawing pad."""
    SRC = APPS_DIR / "inkboard/src/org/haipro/inkboard"

    def test_player_and_catalog(self):
        for name in ("MainActivity.java", "PlayerActivity.java", "InkCanvasView.java", "Ink.java", "Rough.java",
                     "core/Board.java", "core/Layout.java", "core/Timeline.java", "core/Ease.java"):
            self.assertTrue((self.SRC / name).is_file(), name)
        self.assertFalse((self.SRC / "InkView.java").exists(), "the old free-drawing pad is gone")
        canvas = (self.SRC / "InkCanvasView.java").read_text(encoding="utf-8")
        for gesture in ("ScaleGestureDetector", "onScroll", "onDoubleTap"):
            self.assertIn(gesture, canvas)
        player = manifest("inkboard").find("application").findall("activity")
        self.assertEqual([a.get(ANDROID + "name") for a in player], [".MainActivity", ".PlayerActivity"])

    def test_every_broker_prop_type_is_drawn(self):
        store = (REPO / "system/assistant/broker/org/agentos/lab/InkboardStore.java").read_text(encoding="utf-8")
        types = set(re.findall(r'"([a-z_]+)"', re.search(r"static final Set<String> TYPES = Set\.of\((.*?)\);", store, re.S).group(1)))
        ink = (self.SRC / "Ink.java").read_text(encoding="utf-8")
        drawn = set(re.findall(r'case "([a-z_]+)":', re.search(r"static Prop build\((.*?)\n    }\n", ink, re.S).group(1)))
        self.assertEqual(types, drawn)

    def test_core_is_pure_java(self):
        for path in (self.SRC / "core").glob("*.java"):
            self.assertNotIn("import android.", path.read_text(encoding="utf-8"), path.name)


class BuildScript(unittest.TestCase):
    SCRIPT = APPS_DIR / "build-suite.sh"

    def test_syntax_and_steps(self):
        subprocess.run(["bash", "-n", str(self.SCRIPT)], check=True)
        text = self.SCRIPT.read_text(encoding="utf-8")
        for step in ("aapt2\" compile", "aapt2\" link", "javac --release 17", "d8\" --release", "zipalign\"", "apksigner\" sign", "apksigner\" verify"):
            self.assertIn(step, text)
        self.assertIn("APPS=(daily memory inkboard pulse)", text)
        self.assertNotRegex(text, r"rm -rf")

    def test_list(self):
        out = subprocess.run(["bash", str(self.SCRIPT), "--list"], check=True, capture_output=True, text=True).stdout.split()
        self.assertEqual(out, [x for app, (pkg, _, _) in APPS.items() for x in (app, pkg)])

    def test_unknown_app(self):
        result = subprocess.run(["bash", str(self.SCRIPT), "nope"], capture_output=True, text=True)
        self.assertEqual(result.returncode, 2)

    @unittest.skipUnless(os.environ.get("HAIPRO_SUITE_BUILD") == "1", "set HAIPRO_SUITE_BUILD=1 to build with the local Android SDK")
    def test_build_all(self):
        out = REPO / "out" / "haipro-suite-test"
        env = dict(os.environ, HAIPRO_SUITE_OUT=str(out))
        result = subprocess.run(["bash", str(self.SCRIPT)], capture_output=True, text=True, env=env)
        self.assertEqual(result.returncode, 0, result.stderr[-2000:])
        for app in APPS:
            apk = out / (app + ".apk")
            self.assertTrue(apk.is_file())
            self.assertLess(apk.stat().st_size, 256 * 1024, "each APK stays light")
        self.assertIn("apksigner verify: OK", result.stdout)


if __name__ == "__main__":
    unittest.main()
