#!/usr/bin/env python3
"""Apply or check the HaiPro OS flavor layer without touching upstream identities.

The flavor layer is additive. Upstream Taku OS pins its product name, Updater
URI and Android package/authority identities with SHA-256 contracts
(`image/product_branding.py`, `image/apply-updater-patches.py`), so this script
never rewrites those files. Instead it:

* validates `flavors/haipro/flavor.json`;
* regenerates the committed OTA channel template
  (`flavors/haipro/ota-manifest.template.json`) from the flavor config;
* renders flavor outputs (branding overlay, OTA manifest) into a git-ignored
  output directory, optionally with `--ota-url` overriding the OTA base URL;
* in `--check` mode, writes nothing and verifies config integrity, template
  drift, protected upstream identities, the built-in skill registration and
  the absence of secrets or private data in the flavor files.

Every write is skipped when the content is already identical, so repeated runs
are idempotent.
"""
import argparse
import ipaddress
import json
import pathlib
import re
import subprocess
import sys
import urllib.parse

FLAVOR_DIR = pathlib.Path(__file__).resolve().parent
DEFAULT_ROOT = FLAVOR_DIR.parents[1]
FLAVOR_SCHEMA = "haipro.flavor/1"
TEMPLATE_SCHEMA = "haipro.ota-channel-template/1"
MANIFEST_SCHEMA = "haipro.ota-manifest/1"
BRANDING_SCHEMA = "haipro.flavor-branding/1"
TEMPLATE_NAME = "ota-manifest.template.json"
UPDATER_PLACEHOLDERS = ("{device}", "{type}", "{incr}")

# Upstream identities a flavor must never change. Renaming any of them breaks
# signature-trusted components, Provider clients and the pinned upstream
# contracts, and makes every future upstream merge conflict.
UPSTREAM_PRODUCT_NAME = "TakuOS"
UPDATER_PACKAGE = "org.lineageos.updater"
ASSISTANT_PACKAGE = "org.agentos.assistant"
PROTECTED_AUTHORITIES = (
    "org.agentos.assistant.open-access",
    "org.agentos.assistant.permissions",
    "org.agentos.assistant.agent-gateway",
    "org.agentos.ai",
)
FORBIDDEN_FLAVOR_KEYS = {"packagename", "applicationid", "authority", "authorities", "shareduserid"}

AGENT_SKILLS = "system/assistant/broker/org/agentos/lab/AgentSkills.java"
SKILLS_DIR = "system/assistant/assets/skills"

# Patterns are written so this source file does not match itself.
SENSITIVE_PATTERNS = (
    (re.compile(r"-----BEGIN (?:[A-Z]+ )*PRIVATE KEY-----"), "private key block"),
    (re.compile(r"\bgh[pousr]_[A-Za-z0-9]{30,}"), "GitHub token"),
    (re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}"), "GitHub fine-grained token"),
    (re.compile(r"\bsk-[A-Za-z0-9_-]{20,}"), "API secret key"),
    (re.compile(r"\bAKIA[0-9A-Z]{16}\b"), "AWS access key"),
    (re.compile(r"\bxox[abprs]-[A-Za-z0-9-]{10,}"), "Slack token"),
    # The loopback address itself (the bridge's default bind) identifies no host; the rest of 127/8 still counts.
    (re.compile(r"\b(?:10\.\d{1,3}|127\.(?!0\.0\.1\b)\d{1,3})\.\d{1,3}\.\d{1,3}\b"), "private IPv4 address"),
    (re.compile(r"\b192\.168\.\d{1,3}\.\d{1,3}\b"), "private IPv4 address"),
    (re.compile(r"\b172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}\b"), "private IPv4 address"),
    (re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}"), "email address"),
    (re.compile(r"(?<![\d.])1[3-9]\d{9}(?![\d.])"), "mobile phone number"),
    (re.compile(r"/Users/[A-Za-z]|/home/[a-z]"), "host-specific home path"),
)
SKIPPED_SCAN_PARTS = {"__pycache__", ".pytest_cache"}


class FlavorError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise FlavorError(message)


def dump(value):
    return json.dumps(value, indent=2, ensure_ascii=False) + "\n"


def read_json(path):
    path = pathlib.Path(path)
    require(path.is_file() and not path.is_symlink(), "Missing or symlinked JSON file: " + str(path))
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except ValueError as error:
        raise FlavorError("Invalid JSON in {}: {}".format(path, error))


def forbidden_keys(value, trail=""):
    found = []
    if isinstance(value, dict):
        for key, item in value.items():
            here = trail + "." + key if trail else key
            if key.replace("_", "").replace("-", "").lower() in FORBIDDEN_FLAVOR_KEYS:
                found.append(here)
            found.extend(forbidden_keys(item, here))
    elif isinstance(value, list):
        for index, item in enumerate(value):
            found.extend(forbidden_keys(item, "{}[{}]".format(trail, index)))
    return found


def normalize_ota_url(url):
    require(isinstance(url, str) and url.strip() == url and url, "OTA base URL must be a non-empty string")
    parts = urllib.parse.urlsplit(url)
    require(parts.scheme == "https", "OTA base URL must use https: " + url)
    require(parts.hostname and not parts.username and not parts.password,
            "OTA base URL needs a host and no embedded credentials")
    require(not parts.query and not parts.fragment, "OTA base URL must not carry a query or fragment")
    require("{" not in url and "}" not in url, "OTA base URL must not contain placeholders")
    host = parts.hostname.lower()
    require(host != "localhost" and not host.endswith((".local", ".localhost", ".internal", ".lan", ".home")),
            "OTA base URL must be publicly resolvable, not a local/internal host: " + host)
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        address = None
    require(address is None or address.is_global, "OTA base URL must not be a private or reserved IP: " + host)
    return url.rstrip("/")


def validate_flavor(flavor):
    require(isinstance(flavor, dict), "Flavor config must be a JSON object")
    require(set(flavor) == {"schema", "id", "name", "upstream", "branding", "ota", "builtinSkills"},
            "Unexpected flavor keys: " + ", ".join(sorted(flavor)))
    require(flavor["schema"] == FLAVOR_SCHEMA, "Unsupported flavor schema")
    require(re.fullmatch(r"[a-z][a-z0-9-]{1,31}", str(flavor["id"])) is not None, "Invalid flavor id")
    require(isinstance(flavor["name"], str) and flavor["name"].strip(), "Flavor name is required")
    require(flavor["upstream"] == "https://github.com/Taku-OS/taku-os", "Flavor upstream must be Taku-OS/taku-os")
    branding = flavor["branding"]
    require(isinstance(branding, dict) and set(branding) == {"displayName", "shortName", "versionPrefix"},
            "Unexpected branding keys")
    for key, value in branding.items():
        require(isinstance(value, str) and value.strip() and len(value) <= 40
                and re.search(r"[\x00-\x1f\"\\<>]", value) is None, "Invalid branding field: " + key)
    ota = flavor["ota"]
    require(isinstance(ota, dict) and set(ota) == {"channel", "otaBaseUrl", "pathTemplate"}, "Unexpected ota keys")
    require(re.fullmatch(r"[a-z][a-z0-9-]{1,31}", str(ota["channel"])) is not None, "Invalid OTA channel")
    require(ota["channel"] != "canary", "The flavor OTA channel must differ from the upstream canary channel")
    normalize_ota_url(ota["otaBaseUrl"])
    path = ota["pathTemplate"]
    require(isinstance(path, str) and path.startswith("/") and "{channel}" in path
            and all(token in path for token in UPDATER_PLACEHOLDERS)
            and set(re.findall(r"\{[^}]*\}", path)) == {"{channel}", *UPDATER_PLACEHOLDERS}
            and "//" not in path and ".." not in path, "Invalid OTA path template")
    skills = flavor["builtinSkills"]
    require(isinstance(skills, list) and skills and len(skills) == len(set(skills))
            and all(isinstance(s, str) and re.fullmatch(r"[a-z0-9][a-z0-9-]{0,63}", s) for s in skills),
            "Invalid builtin skill list")
    require(not any(s.startswith("taku-") for s in skills), "Flavor skills must not use the upstream taku- prefix")
    bad = forbidden_keys(flavor)
    require(not bad, "Flavor config must not override package names or authorities: " + ", ".join(bad))
    return flavor


def load_flavor(root):
    return validate_flavor(read_json(pathlib.Path(root) / "flavors/haipro/flavor.json"))


def load_upstream_branding(root):
    brand = read_json(pathlib.Path(root) / "image/product-branding.json")
    require(isinstance(brand, dict) and brand.get("productName") == UPSTREAM_PRODUCT_NAME,
            "Upstream productName must stay " + UPSTREAM_PRODUCT_NAME + " (pinned by image/product_branding.py)")
    require(isinstance(brand.get("productVersion"), str)
            and re.fullmatch(r"\d+\.\d+\.\d+", brand["productVersion"]) is not None,
            "Upstream productVersion is missing or invalid")
    return brand


def render_template(flavor):
    ota = flavor["ota"]
    return {
        "schema": TEMPLATE_SCHEMA,
        "flavor": flavor["id"],
        "channel": ota["channel"],
        "defaultOtaBaseUrl": normalize_ota_url(ota["otaBaseUrl"]),
        "uriTemplate": "{otaBaseUrl}" + ota["pathTemplate"].replace("{channel}", ota["channel"]),
        "updaterPlaceholders": list(UPDATER_PLACEHOLDERS),
        "updaterPackage": UPDATER_PACKAGE,
        "upstreamUpdaterManifest": "image/updater/manifest.json",
        "signing": {
            "releaseKeys": "external",
            "keyMaterialInRepository": False,
            "guide": "image/sign-release.py",
        },
        "generatedBy": "flavors/haipro/apply-flavor.py",
    }


def render_manifest(flavor, brand, ota_url=None):
    template = render_template(flavor)
    base = normalize_ota_url(ota_url) if ota_url is not None else template["defaultOtaBaseUrl"]
    return {
        "schema": MANIFEST_SCHEMA,
        "flavor": flavor["id"],
        "channel": template["channel"],
        "otaBaseUrl": base,
        "uri": template["uriTemplate"].replace("{otaBaseUrl}", base),
        "productVersion": brand["productVersion"],
        "displayVersion": flavor["branding"]["versionPrefix"] + brand["productVersion"],
        "updaterPackage": UPDATER_PACKAGE,
    }


def render_branding(flavor, brand):
    return {
        "schema": BRANDING_SCHEMA,
        "flavor": flavor["id"],
        "name": flavor["name"],
        "displayName": flavor["branding"]["displayName"],
        "shortName": flavor["branding"]["shortName"],
        "productVersion": brand["productVersion"],
        "displayVersion": flavor["branding"]["versionPrefix"] + brand["productVersion"],
        "upstream": {
            "repository": flavor["upstream"],
            "productName": brand["productName"],
            "productBrandingFile": "image/product-branding.json",
        },
        "builtinSkills": list(flavor["builtinSkills"]),
    }


def builtin_skills(root):
    path = pathlib.Path(root) / AGENT_SKILLS
    require(path.is_file(), "Missing " + AGENT_SKILLS)
    match = re.search(r"List<String>\s+BUILTINS\s*=\s*List\.of\((.*?)\);", path.read_text(encoding="utf-8"), re.S)
    require(match is not None, "Cannot find the BUILTINS list in " + AGENT_SKILLS)
    return re.findall(r'"([^"]+)"', match.group(1))


def skill_frontmatter_name(path):
    text = path.read_text(encoding="utf-8")
    require(text.startswith("---\n"), "Skill frontmatter missing: " + str(path))
    header = text.split("\n---", 1)[0]
    name = re.search(r"^name:\s*(.+)$", header, re.M)
    description = re.search(r"^description:\s*(.+)$", header, re.M)
    require(name is not None and description is not None and description.group(1).strip(),
            "Skill name/description missing: " + str(path))
    return name.group(1).strip().strip("\"'")


def check_protected(root):
    root = pathlib.Path(root)
    errors = []

    def guard(fn):
        try:
            fn()
        except FlavorError as error:
            errors.append(str(error))

    guard(lambda: load_upstream_branding(root))

    def updater():
        manifest = read_json(root / "image/updater/manifest.json")
        require(manifest.get("packageName") == UPDATER_PACKAGE, "Updater packageName must stay " + UPDATER_PACKAGE)
    guard(updater)

    def assistant():
        path = root / "system/assistant/AndroidManifest.xml"
        require(path.is_file(), "Missing assistant AndroidManifest.xml")
        text = path.read_text(encoding="utf-8")
        require('package="' + ASSISTANT_PACKAGE + '"' in text, "Assistant package must stay " + ASSISTANT_PACKAGE)
        declared = set(re.findall(r'android:authorities="([^"]+)"', text))
        missing = [a for a in PROTECTED_AUTHORITIES if a not in declared]
        require(not missing, "Protected Provider authorities changed: " + ", ".join(missing))
    guard(assistant)
    return errors


def check_skills(root, flavor):
    root = pathlib.Path(root)
    errors = []
    try:
        builtins = builtin_skills(root)
    except FlavorError as error:
        return [str(error)]
    if "taku-open-access" not in builtins:
        errors.append("Upstream built-in skills were removed from AgentSkills.BUILTINS")
    for name in flavor["builtinSkills"]:
        if name not in builtins:
            errors.append("Flavor skill is not registered in AgentSkills.BUILTINS: " + name)
        body = root / SKILLS_DIR / name / "SKILL.md"
        if not body.is_file():
            errors.append("Missing skill asset: " + str(body.relative_to(root)))
            continue
        try:
            if skill_frontmatter_name(body) != name:
                errors.append("Skill frontmatter name differs from its directory: " + name)
        except FlavorError as error:
            errors.append(str(error))
    return errors


def scan_targets(root, flavor):
    root = pathlib.Path(root)
    targets = []
    for base in [root / "flavors/haipro", *(root / SKILLS_DIR / name for name in flavor["builtinSkills"])]:
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if path.is_file() and path.suffix != ".pyc" and not SKIPPED_SCAN_PARTS.intersection(path.parts):
                targets.append(path)
    return targets


def scan_sensitive(paths, root):
    findings = []
    for path in paths:
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            findings.append("{}: binary file in flavor layer".format(path.relative_to(root)))
            continue
        for number, line in enumerate(text.splitlines(), 1):
            for pattern, label in SENSITIVE_PATTERNS:
                if pattern.search(line):
                    findings.append("{}:{}: {}".format(path.relative_to(root), number, label))
    return findings


def tracked_scratch(root):
    try:
        output = subprocess.run(["git", "ls-files", "--", ".tmp-verify"], cwd=str(root),
                                capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        return []
    if output.returncode != 0:
        return []
    return [line for line in output.stdout.splitlines() if line]


def write_if_changed(path, text):
    path = pathlib.Path(path)
    if path.is_file() and path.read_text(encoding="utf-8") == text:
        return False
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return True


def check(root, ota_url=None):
    root = pathlib.Path(root)
    errors = []
    try:
        flavor = load_flavor(root)
    except FlavorError as error:
        return [str(error)]
    template_path = root / "flavors/haipro" / TEMPLATE_NAME
    if not template_path.is_file():
        errors.append("Missing " + TEMPLATE_NAME + "; run apply-flavor.py to generate it")
    elif template_path.read_text(encoding="utf-8") != dump(render_template(flavor)):
        errors.append(TEMPLATE_NAME + " drifted from flavor.json; run apply-flavor.py")
    if ota_url is not None:
        try:
            normalize_ota_url(ota_url)
        except FlavorError as error:
            errors.append(str(error))
    errors.extend(check_protected(root))
    errors.extend(check_skills(root, flavor))
    errors.extend(scan_sensitive(scan_targets(root, flavor), root))
    errors.extend("Scratch file tracked by git: " + name for name in tracked_scratch(root))
    return errors


def apply(root, out_dir, ota_url=None):
    root = pathlib.Path(root)
    flavor = load_flavor(root)
    brand = load_upstream_branding(root)
    protected = check_protected(root)
    require(not protected, "; ".join(protected))
    outputs = {
        root / "flavors/haipro" / TEMPLATE_NAME: dump(render_template(flavor)),
        pathlib.Path(out_dir) / "branding.json": dump(render_branding(flavor, brand)),
        pathlib.Path(out_dir) / "ota-manifest.json": dump(render_manifest(flavor, brand, ota_url)),
    }
    return {str(path): write_if_changed(path, text) for path, text in outputs.items()}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="read-only validation; writes nothing")
    parser.add_argument("--ota-url", help="override the OTA base URL (https) for the rendered manifest")
    parser.add_argument("--out", help="output directory for rendered files (default: out/flavors/haipro)")
    parser.add_argument("--root", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    root = pathlib.Path(args.root).resolve() if args.root else DEFAULT_ROOT
    if args.check:
        errors = check(root, args.ota_url)
        if errors:
            print("HaiPro flavor check failed:", file=sys.stderr)
            for error in errors:
                print("  - " + error, file=sys.stderr)
            return 1
        print("HaiPro flavor check passed")
        return 0
    out_dir = pathlib.Path(args.out).resolve() if args.out else root / "out/flavors/haipro"
    try:
        results = apply(root, out_dir, args.ota_url)
    except FlavorError as error:
        print("HaiPro flavor apply failed: " + str(error), file=sys.stderr)
        return 1
    for path, changed in results.items():
        shown = pathlib.Path(path)
        try:
            shown = shown.relative_to(root)
        except ValueError:
            pass
        print(("updated   " if changed else "unchanged ") + str(shown))
    return 0


if __name__ == "__main__":
    sys.exit(main())
