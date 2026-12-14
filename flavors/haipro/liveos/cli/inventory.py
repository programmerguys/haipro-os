# SPDX-License-Identifier: Apache-2.0
"""W1 read-only Android metadata. Select one existing adb transport explicitly.

No discovery, connection, privilege changes or service calls. Reports describe
visibility from the adb shell, never package identity, health, or code cutover.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import subprocess
from xml.etree import ElementTree as ET


# Return only known Android service keys. In particular, no arbitrary Binder
# registration, interface descriptor, vendor instance or application name.
SERVICES = frozenset("""
    SurfaceFlinger SurfaceFlingerAIDL accessibility account activity activity_task
    adb alarm android.os.UpdateEngine android.os.UpdateEngineStable apexservice
    app_binding app_hibernation app_integrity appops appwidget audio auth
    autofill backup battery batteryproperties batterystats biometric blob_store
    bluetooth_manager bugreport cached_key_value_server camera_proxy clipboard
    companiondevice connectivity connmetrics consumer_ir content context_hub
    country_detector cpu_monitor credential device_config device_identifiers
    device_policy device_state deviceidle devicestoragemonitor diskstats display
    dnsresolver domain_verification download dropbox drm.drmManager eUICC
    ethernet face feature_flags file_integrity fingerprint font gamemanager
    gpu graphicsstats hardware_properties hdmi_control healthconnect
    incident input input_method inputflinger installer installd jobscheduler
    keyguard keymint keystore2 launcherapps lights locale location lock_settings
    media.audio_flinger media.audio_policy media.camera media.extractor
    media.metrics media.player media.resource_manager media_projection media_router
    media_session meminfo midi mount netd netpolicy netstats network_management
    network_score network_stack nfc notification overlay package package_native
    permission permission_checker permissionmgr persistent_data_block phone
    platform_compat platform_compat_native power powerstats print processinfo
    procstats recovery remote_provisioning restrictions role rollback
    runtime sensor_privacy sensorservice serial servicediscovery settings
    shortcut slice smartspace soundtrigger speech_recognition stats statscompanion
    statusbar storaged storagestats system_config system_server_dumper
    telecom telephony.registry tethering textclassification textservices
    thermalservice time_detector time_zone_detector tracingproxy trust uimode
    update_engine usb user usagestats vibrator vibrator_manager vold vpn_management
    wallpaper webviewupdate wifi wifinl80211 wifip2p wifiscanner window
    android.hardware.audio.core.IModule/default
    android.hardware.camera.provider.ICameraProvider/internal/0
    android.hardware.graphics.composer3.IComposer/default
    android.hardware.health.IHealth/default android.hardware.power.IPower/default
    android.hardware.sensors.ISensors/default android.hardware.thermal.IThermal/default
    android.hardware.vibrator.IVibrator/default android.hardware.wifi.IWifi/default
""".split())
APEX_SUFFIXES = frozenset("""
    adbd adservices appsearch art art.debug btservices cellbroadcast
    configinfrastructure conscrypt cronet devicelock documentsui extservices
    healthfitness i18n ipsec media media.swcodec mediaprovider neuralnetworks
    nfc ondevicepersonalization os.statsd permission profiling remoteprovisioning
    resolv rkpd runtime scheduling sdkext security sepolicy statsd systemui
    telephony tethering tzdata uwb virt virtualization wifi
""".split())
APEX_NAMES = {prefix + suffix for prefix in ("com.android.", "com.google.android.")
              for suffix in APEX_SUFFIXES} | {"com.haipro.runtime"}
HOSTS = {
    "init": "init", "zygote": "zygote", "zygote64": "zygote64", "system_server": "system_server",
    "servicemanager": "servicemanager", "hwservicemanager": "hwservicemanager",
    "surfaceflinger": "surfaceflinger", "audioserver": "audioserver", "cameraserver": "cameraserver",
    "apexd": "apexd", "com.android.systemui": "systemui", "com.android.launcher3": "launcher",
    "org.agentos.agent": "agent", "org.agentos.assistant": "assistant",
    "org.agentos.lab.TaskBroker": "broker", "broker-mux": "broker-mux", "haipro-supervisor": "supervisor",
}
# Filter the process list on the device, then independently check exact names
# locally. Never request process arguments or a list of installed packages.
HOST_PATTERN = "|".join(name.replace(".", r"\.") for name in HOSTS)
BROKER_JAR = "/system_ext/framework/agentos-task-broker.jar"
BROKER_MAIN = "org.agentos.lab.TaskBroker"
BROKER_EXEC = "/system_ext/bin/taku-runtime-start broker"
RUNTIME = Path(__file__).resolve().parents[4] / "image/runtime"
PROBES = {
    "binder_services": "service list",
    "boot_classpath": "printenv BOOTCLASSPATH",
    "system_server_classpath": "printenv SYSTEMSERVERCLASSPATH",
    "kernel_modules": "cut -d ' ' -f1 /proc/modules",
    "active_apex": "cat /apex/apex-info-list.xml",
    "hosts": "ps -A -o UID,NAME | grep -E '[[:space:]](/system/bin/)?(" + HOST_PATTERN + ")[[:space:]]*$'",
    # image/runtime/start invokes app_process without --nice-name. A property
    # observation cannot attribute the UID of an arbitrary app_process to it.
    "broker_init": "getprop init.svc.taku_broker",
    "broker_service": ("grep -hE '^[[:space:]]*(service|on|import|user|seclabel)[[:space:]]' "
                       "/system_ext/etc/init/*taku*runtime*.rc"),
    "broker_launcher": ("grep -E '^[[:space:]]*((export[[:space:]]+)?CLASSPATH=|"
                        "(exec[[:space:]]+)?(/system/bin/)?app_process[[:space:]])' "
                        "/system_ext/bin/taku-runtime-start"),
    "broker_jar": "sha256sum " + BROKER_JAR,
    "system_ext_mount": "grep -E '^[^[:space:]]+[[:space:]]+/system_ext[[:space:]]' /proc/mounts",
}
SERIAL = re.compile(r"[A-Za-z0-9][A-Za-z0-9.:_-]{0,127}")
LIMIT = 1024 * 1024


def _unknown(reason):
    return {"status": "unknown", "reason": reason}


def _items(values, *, filtered=False):
    if not values:
        return _unknown("NO_VISIBLE_SYSTEM_ENTRIES")
    return {"status": "observed", "items": values, "filtered": filtered}


def _services(raw):
    lines = raw.splitlines()
    header = re.fullmatch(r"Found (\d+) services?:", lines[0].strip())
    if not header or int(header[1]) != len(lines) - 1:
        return _unknown("INCOMPLETE_SERVICE_LIST")
    names = set()
    for line in lines[1:]:
        match = re.fullmatch(r"\s*\d+\s+([^\s:]+):\s*\[[^\]]*\]\s*", line)
        if not match:
            return _unknown("INVALID_SERVICE_LIST")
        if match[1] in SERVICES:
            names.add(match[1])
    return _items(sorted(names), filtered=len(names) != len(lines) - 1)


def _apex(raw):
    if "<!DOCTYPE" in raw or "<!ENTITY" in raw:
        return _unknown("INVALID_APEX_METADATA")
    root = ET.fromstring(raw)
    if root.tag != "apex-info-list":
        return _unknown("INVALID_APEX_METADATA")
    names = set()
    filtered = False
    for entry in root.findall("apex-info"):
        if entry.get("isActive") not in ("true", "false") or not entry.get("moduleName"):
            return _unknown("INVALID_APEX_METADATA")
        if entry.get("isActive") == "true":
            name = entry.get("moduleName")
            if name in APEX_NAMES:
                names.add(name)
            else:
                filtered = True
    return _items(sorted(names), filtered=filtered)


def _classpath(raw):
    # Keep Android's order and duplicate references. Only framework jars in
    # read-only system trees and recognized APEX modules can be exposed.
    values = []
    paths = raw.split(":")
    for path in paths:
        match = re.fullmatch(r"/(?:(?:system|system_ext|product)/framework|apex/([^/]+)/javalib)/"
                             r"([a-zA-Z0-9_-]+|android\.test\.(?:base|mock|runner)|org\.apache\.http\.legacy)\.jar", path)
        if match and (match[1] is None or match[1] in APEX_NAMES):
            values.append(path)
    return _items(values, filtered=len(values) != len(paths))


def _modules(raw):
    # The command emits only the first field, never module addresses,
    # refcounts or dependencies. Reject unexpected diagnostics as a whole.
    names = raw.splitlines()
    if not all(re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,63}", name) for name in names):
        return _unknown("INVALID_MODULE_LIST")
    return _items(sorted(set(names)))


def _uid_level(value):
    if not re.fullmatch(r"[0-9]{1,10}", value):
        return "unknown"
    uid = int(value)
    if uid in (0, 1000, 2000):
        return {0: "root", 1000: "system", 2000: "shell"}[uid]
    return "system_service" if uid < 10000 else "application_range"


def _hosts(raw):
    visible = {}
    for line in raw.splitlines():
        fields = line.split()
        if len(fields) != 2:
            continue
        name = fields[1].removeprefix("/system/bin/")
        if name in HOSTS:
            visible.setdefault(HOSTS[name], set()).add(_uid_level(fields[0]))
    if not visible:
        return _unknown("NO_VISIBLE_HOSTS")
    items = {}
    for name in HOSTS.values():
        levels = visible.get(name)
        if not levels:
            items[name] = _unknown("NOT_VISIBLE_BY_NAME")
        else:
            items[name] = {"status": "observed", "present": True,
                           "uid_level": next(iter(levels)) if len(levels) == 1 else "unknown"}
    return {"status": "observed", "items": items,
            "incomplete": any(item.get("uid_level", "unknown") == "unknown" for item in items.values())}


def _broker(raw):
    return ({"status": "observed", "state": raw}
            if raw in {"running", "stopped", "restarting", "stopping"} else _unknown("INVALID_INIT_STATE"))


def _broker_service(raw):
    sections = []
    active = False
    for line in raw.splitlines():
        parts = line.partition("#")[0].split()
        if not parts:
            continue
        if parts[0] in ("service", "on", "import"):
            active = parts[:2] == ["service", "taku_broker"]
            if active:
                entry = " ".join(parts[2:])
                sections.append(dict(service="taku_broker", entry=entry if entry == BROKER_EXEC else "unknown"))
        elif active and parts[0] in ("user", "seclabel"):
            allowed = ("root", "system") if parts[0] == "user" else ("u:r:su:s0", "u:r:taku_broker:s0")
            field = parts[0]
            sections[-1][field] = (parts[1] if len(parts) == 2 and parts[1] in allowed
                                   and field not in sections[-1] else "unknown")
    if len(sections) != 1:
        return _unknown("AMBIGUOUS_OR_MISSING_SERVICE")
    item = sections[0]
    for field in ("user", "seclabel"):
        item.setdefault(field, "unknown")
    return {**(_unknown("SERVICE_FIELDS_UNKNOWN") if "unknown" in item.values() else {"status": "observed"}), **item}


def _launcher(raw):
    classpath, matches = None, []
    for line in raw.splitlines():
        text = line.partition("#")[0].strip()
        assignment = re.fullmatch(r"(?:export\s+)?CLASSPATH=([^\s]+)", text)
        if assignment:
            classpath = assignment[1].strip("\"'")
        elif re.match(r"(?:exec\s+)?(?:/system/bin/)?app_process\s", text):
            if re.fullmatch(r"(?:exec\s+)?(?:/system/bin/)?app_process\s+/system/bin\s+" +
                            re.escape(BROKER_MAIN), text):
                matches.append(classpath)
            classpath = None
    if len(matches) != 1:
        return _unknown("AMBIGUOUS_OR_MISSING_LAUNCHER")
    if matches[0] != BROKER_JAR:
        return dict(_unknown("BROKER_CLASSPATH_UNKNOWN"), main=BROKER_MAIN, classpath="unknown")
    return dict(status="observed", main=BROKER_MAIN, classpath=BROKER_JAR, executable="app_process")


def _jar(raw):
    match = re.fullmatch(r"([0-9a-fA-F]{64})\s+\*?" + re.escape(BROKER_JAR), raw)
    return dict(status="observed", sha256=match[1].lower()) if match else _unknown("INVALID_JAR_DIGEST")


def _mount(raw):
    entries = [fields for fields in map(str.split, raw.splitlines())
               if len(fields) >= 2 and fields[1] == "/system_ext"]
    if not entries:
        return _unknown("MISSING_MOUNT")
    # /proc/mounts lists stacked mounts without a reliable effective-layer
    # ordering. Even a uniform rw option cannot establish permission to write.
    known = {"erofs", "ext4", "f2fs", "overlay", "squashfs", "tmpfs"}
    types, modes = [], set()
    for entry in entries:
        if len(entry) < 4:
            return _unknown("INCOMPLETE_MOUNT")
        types.append(entry[2] if entry[2] in known else "unknown")
        flags = {"ro", "rw"}.intersection(entry[3].split(","))
        if len(flags) != 1:
            return _unknown("UNKNOWN_MOUNT_MODE")
        modes.update(flags)
    summary = dict(count=len(entries), types=types, write_access="unknown")
    if len(modes) != 1:
        return dict(_unknown("MIXED_MOUNT_MODES"), mode="unknown", **summary)
    return dict(status="observed", mode=modes.pop(), **summary)


def _compare_project(inventory, blockers):
    for group, filename, parser in (("broker_service", "taku-runtime.rc", _broker_service),
                                    ("broker_launcher", "start", _launcher)):
        actual = inventory[group]
        try:
            expected = parser((RUNTIME / filename).read_text(encoding="utf-8"))
        except (OSError, UnicodeError):
            expected = {}
        # A changed or unreadable entry point cannot erase a confirmed UID
        # or SELinux-domain mismatch. Keep the probe itself unknown if partial.
        differences = sorted(field for field, value in expected.items()
                             if field != "status" and value != "unknown"
                             and actual.get(field, "unknown") not in (value, "unknown"))
        if differences:
            actual["project_match"] = "mismatch"
            actual["project_differences"] = differences
            blockers.append(group.upper() + "_PROJECT_MISMATCH")
        elif actual["status"] == "observed" and expected.get("status") == "observed":
            actual["project_match"] = "match"
        else:
            actual["project_match"] = "unknown"
            if expected.get("status") != "observed":
                blockers.append(group.upper() + "_PROJECT_BASELINE_UNKNOWN")


PARSERS = {
    "binder_services": _services, "kernel_modules": _modules, "active_apex": _apex,
    "boot_classpath": _classpath, "system_server_classpath": _classpath,
    "hosts": _hosts, "broker_init": _broker,
    "broker_service": _broker_service, "broker_launcher": _launcher,
    "broker_jar": _jar, "system_ext_mount": _mount,
}


def _read(serial, group, runner):
    try:
        proc = runner(["adb", "-s", serial, "shell", PROBES[group]], capture_output=True,
                      text=True, timeout=10, check=False)
    except subprocess.TimeoutExpired:
        return _unknown("TIMEOUT")
    except OSError:
        return _unknown("ADB_UNAVAILABLE")
    except (UnicodeError, subprocess.SubprocessError):
        return _unknown("READ_FAILED")
    raw = (proc.stdout or "").strip()
    errors = (proc.stderr or "").lower()
    if len(raw) > LIMIT:
        return _unknown("OVERSIZE_RESPONSE")
    lowered = raw.lower()
    if any(token in errors or token in lowered for token in
           ("permission denied", "permission denial", "securityexception", "not permitted")):
        return _unknown("PERMISSION_DENIED")
    if proc.returncode:
        if any(token in errors for token in ("offline", "unauthorized", "no devices", "device not found")):
            return _unknown("DEVICE_UNAVAILABLE")
        return _unknown("COMMAND_FAILED")
    if not raw:
        return _unknown("NO_OUTPUT")
    if group in ("kernel_modules", "boot_classpath", "system_server_classpath") and (
            serial in raw.splitlines() or f"/{serial}.jar" in raw or (len(serial) >= 6 and serial in raw)):
        return _unknown("INVALID_RESPONSE")
    try:
        result = PARSERS[group](raw)
    except (ET.ParseError, ValueError, OverflowError):
        return _unknown("INVALID_RESPONSE")
    return result


def inspect_inventory(serial: str, *, runner=None) -> dict:
    """Read static metadata probes from one already selected adb transport."""
    if not isinstance(serial, str) or not SERIAL.fullmatch(serial):
        raise ValueError("An explicit adb serial is required")
    if runner is None:
        runner = subprocess.run
    inventory = {key: _read(serial, key, runner) for key in PROBES}
    missing = [name for name, result in inventory.items() if result["status"] == "unknown"]
    incomplete = inventory["hosts"].get("incomplete", False)
    status = "unknown" if len(missing) == len(inventory) else "partial" if missing or incomplete else "observed"
    blockers = [name.upper() + "_UNKNOWN" for name in missing]
    _compare_project(inventory, blockers)
    if incomplete:
        blockers.append("HOST_VISIBILITY_INCOMPLETE")
    return dict(schema="haipro.live-inventory/1", status=status, accepted=False, hot=False,
                inventory=inventory, attempted=list(PROBES),
                evidence=[key for key in PROBES if key not in missing],
                blockers=blockers + ["DEVICE_CUTOVER_UNVERIFIED"],
                scope="Filtered adb shell metadata. Process names and UID ranges do not prove identity or health.")


class _Parser(argparse.ArgumentParser):
    def error(self, message):
        # argparse normally quotes invalid arguments, including mistyped device identifiers.
        super().error("Supply exactly one valid --serial SERIAL and optionally --json")


def main(argv=None, *, runner=None):
    parser = _Parser(prog="haipro live inventory", description=__doc__, allow_abbrev=False)
    parser.add_argument("--serial", required=True, action="append", metavar="SERIAL",
                        help="An already connected adb transport")
    parser.add_argument("--json", action="store_true", help="Emit one filtered JSON report")
    args = parser.parse_args(argv)
    if len(args.serial) != 1 or not SERIAL.fullmatch(args.serial[0]):
        parser.error("Invalid adb serial")
    report = inspect_inventory(args.serial[0], runner=runner)
    if args.json:
        print(json.dumps(report, sort_keys=True))
    else:
        print("W1 系统元数据 · 仅记录当前 shell 可见项，未验收热替换")
        print(f"采集状态 {report['status']} · 未显示的进程和权限等级仍属未知")
        for key, item in report["inventory"].items():
            print(key, json.dumps(item, sort_keys=True))
    return int(report["status"] == "unknown")


if __name__ == "__main__":
    raise SystemExit(main())
