# SPDX-License-Identifier: Apache-2.0
"""Shared code for the HaiPro OTA tools (Python standard library; Ed25519 through the `openssl` CLI).

The manifest is a signed envelope, identical to what ``OtaUpdateManager.java`` on the phone verifies::

    {"schema": "haipro.ota-signed/1",
     "payload": "<exact JSON text>",
     "signature": {"alg": "hmac-sha256" | "ed25519", "keyId": "...", "value": "..."}}

The signature covers the exact UTF-8 bytes of ``payload`` (no re-serialisation on either side):
HMAC-SHA256 as lowercase hex, or Ed25519 as base64 of the 64-byte signature. ``keyId`` is
``hmac:`` + the first 16 hex digits of SHA-256(secret), or ``ed25519:`` + the first 16 hex digits of
SHA-256(SubjectPublicKeyInfo DER). Keys are never stored in the repository: the HMAC secret is an
owner-only file of at least 32 characters, the Ed25519 private key an owner-only PEM file.
"""
import base64
import hashlib
import hmac
import json
import os
import pathlib
import re
import shutil
import stat
import subprocess
import tempfile
import urllib.parse

MANIFEST_SCHEMA = "haipro.ota-manifest/1"
ENVELOPE_SCHEMA = "haipro.ota-signed/1"
ALG_HMAC = "hmac-sha256"
ALG_ED25519 = "ed25519"
FLAVOR = "haipro"
CHANNEL = "haipro"
TOPIC = "ota.apply"
REPORT_TASK = "ota.report"
MIN_SECRET_CHARS = 32
MAX_PAYLOAD_CHARS = 48_000
MAX_ARTIFACT_BYTES = 1 << 30
# Component -> (standard file name, Android package or None). Install order on the phone: APKs, then the Broker.
COMPONENTS = {
    "broker": ("agentos-task-broker.jar", None),
    "assistant": ("AgentOSAssistant.apk", "org.agentos.assistant"),
    "agent": ("TakuAgent.apk", "org.agentos.agent"),
}
# Standard build outputs, relative to the repository root (same as hotpush-wifi.sh).
STANDARD_OUTPUTS = {
    "broker": "system/assistant/out/task-broker.jar",
    "assistant": "system/assistant/out/AgentOSAssistant.apk",
    "agent": "system/agent-app/out/TakuAgent.apk",
}
FILE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}\Z")
SHA256 = re.compile(r"[0-9a-f]{64}\Z")
GIT_SHA = re.compile(r"[0-9a-f]{7,40}\Z")
REQUEST_ID = re.compile(r"[A-Za-z0-9_.:-]{8,128}\Z")
REPORT_STATES = ("succeeded", "failed", "rolled_back", "rollback_failed", "rejected", "up_to_date", "verified")


class OtaError(Exception):
    def __init__(self, code):
        super().__init__(code)
        self.code = code


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def owner_only(path, code):
    mode = pathlib.Path(path).stat().st_mode
    if mode & (stat.S_IRWXG | stat.S_IRWXO):
        raise OtaError(code)


# ---------------------------------------------------------------- keys

def detect_alg(key_path):
    head = pathlib.Path(key_path).read_bytes()[:64]
    return ALG_ED25519 if head.startswith(b"-----BEGIN") else ALG_HMAC


def load_hmac_secret(path):
    """Owner-only file, 32 to 4096 characters (trimmed), like the phone reads it."""
    path = pathlib.Path(path)
    if not path.is_file():
        raise OtaError("SECRET_MISSING")
    owner_only(path, "SECRET_PERMISSIONS")
    if path.stat().st_size > 4096:
        raise OtaError("SECRET_INVALID")
    value = path.read_text(encoding="utf-8").strip()
    if len(value) < MIN_SECRET_CHARS:
        raise OtaError("SECRET_WEAK")
    return value.encode("utf-8")


def openssl_binary():
    """An `openssl` that can do Ed25519 (OPENSSL env first; macOS LibreSSL may not), or None."""
    candidates = [os.environ.get("OPENSSL"), shutil.which("openssl"), "/opt/homebrew/opt/openssl@3/bin/openssl",
                  "/usr/local/opt/openssl@3/bin/openssl"]
    for candidate in candidates:
        if not candidate or not os.path.exists(candidate):
            continue
        probe = subprocess.run([candidate, "genpkey", "-algorithm", "ed25519"], capture_output=True)
        if probe.returncode == 0 and b"PRIVATE KEY" in probe.stdout:
            return candidate
    return None


def _openssl():
    binary = openssl_binary()
    if not binary:
        raise OtaError("OPENSSL_ED25519_UNAVAILABLE")
    return binary


def ed25519_public_der(key_path):
    owner_only(key_path, "SIGNING_KEY_PERMISSIONS")
    result = subprocess.run([_openssl(), "pkey", "-in", str(key_path), "-pubout", "-outform", "DER"], capture_output=True)
    if result.returncode != 0 or len(result.stdout) != 44:
        raise OtaError("SIGNING_KEY_INVALID")
    return result.stdout


def key_id(alg, key_path=None, public_key=None):
    if alg == ALG_HMAC:
        return "hmac:" + hashlib.sha256(load_hmac_secret(key_path)).hexdigest()[:16]
    der = base64.b64decode(public_key) if public_key else ed25519_public_der(key_path)
    return "ed25519:" + hashlib.sha256(der).hexdigest()[:16]


def generate_key(alg, out_path):
    """Write a new key to an owner-only file that must not exist yet (never overwrites)."""
    out = pathlib.Path(out_path)
    if out.exists():
        raise OtaError("KEY_EXISTS")
    out.parent.mkdir(parents=True, exist_ok=True)
    if alg == ALG_HMAC:
        import secrets
        data = (secrets.token_hex(32) + "\n").encode("ascii")
    else:
        result = subprocess.run([_openssl(), "genpkey", "-algorithm", "ed25519"], capture_output=True)
        if result.returncode != 0:
            raise OtaError("KEYGEN_FAILED")
        data = result.stdout
    fd = os.open(str(out), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(data)
    return out


# ---------------------------------------------------------------- manifest

def validate_base_url(url):
    """http(s), no credentials, query or fragment; the phone adds its own trust rules (https or trustedHosts)."""
    parts = urllib.parse.urlsplit(url or "")
    if parts.scheme not in ("https", "http") or not parts.hostname or parts.username or parts.password \
            or parts.query or parts.fragment or not re.fullmatch(r"(/[A-Za-z0-9_.-]+)*/?", parts.path or "") or "/../" in (parts.path + "/"):
        raise OtaError("BASE_URL_INVALID")
    return url.rstrip("/")


def build_payload(git_sha, version, created_at, base_url, artifacts):
    """artifacts: {component: {"file", "sha256", "size"}}; returns the exact payload text."""
    if not GIT_SHA.match(git_sha or ""):
        raise OtaError("GIT_SHA_INVALID")
    payload = {"schema": MANIFEST_SCHEMA, "flavor": FLAVOR, "channel": CHANNEL, "gitSha": git_sha,
               "version": str(version)[:64], "createdAt": int(created_at), "artifacts": artifacts}
    if base_url:
        payload["baseUrl"] = validate_base_url(base_url)
    text = json.dumps(payload, separators=(",", ":"), ensure_ascii=False, sort_keys=True)
    validate_payload(text)
    return text


def validate_payload(text):
    try:
        payload = json.loads(text)
    except ValueError:
        raise OtaError("MANIFEST_INVALID")
    if not isinstance(payload, dict) or payload.get("schema") != MANIFEST_SCHEMA or payload.get("flavor") != FLAVOR:
        raise OtaError("MANIFEST_INVALID")
    if not GIT_SHA.match(str(payload.get("gitSha", ""))) or not isinstance(payload.get("createdAt"), int) or payload["createdAt"] <= 0:
        raise OtaError("MANIFEST_INVALID")
    artifacts = payload.get("artifacts")
    if not isinstance(artifacts, dict) or not artifacts:
        raise OtaError("MANIFEST_EMPTY")
    for name, artifact in artifacts.items():
        if name not in COMPONENTS or not isinstance(artifact, dict):
            raise OtaError("MANIFEST_COMPONENT_INVALID")
        if not FILE_NAME.match(str(artifact.get("file", ""))) or not SHA256.match(str(artifact.get("sha256", ""))) \
                or not isinstance(artifact.get("size"), int) or not 0 < artifact["size"] <= MAX_ARTIFACT_BYTES or "url" in artifact:
            raise OtaError("MANIFEST_ARTIFACT_INVALID")
        package = COMPONENTS[name][1]
        if package and artifact.get("package", package) != package:
            raise OtaError("MANIFEST_PACKAGE_INVALID")
    if len(text) > MAX_PAYLOAD_CHARS:
        raise OtaError("MANIFEST_TOO_LARGE")
    return payload


def sign(payload_text, alg, key_path):
    data = payload_text.encode("utf-8")
    if alg == ALG_HMAC:
        value = hmac.new(load_hmac_secret(key_path), data, hashlib.sha256).hexdigest()
    elif alg == ALG_ED25519:
        owner_only(key_path, "SIGNING_KEY_PERMISSIONS")
        with tempfile.TemporaryDirectory() as scratch:
            source = pathlib.Path(scratch, "payload")
            source.write_bytes(data)
            result = subprocess.run([_openssl(), "pkeyutl", "-sign", "-inkey", str(key_path), "-rawin", "-in", str(source)], capture_output=True)
        if result.returncode != 0 or len(result.stdout) != 64:
            raise OtaError("SIGN_FAILED")
        value = base64.b64encode(result.stdout).decode("ascii")
    else:
        raise OtaError("ALG_INVALID")
    return {"schema": ENVELOPE_SCHEMA, "payload": payload_text,
            "signature": {"alg": alg, "keyId": key_id(alg, key_path), "value": value}}


def verify(envelope, alg, key_path=None, public_key=None):
    """Check the envelope the way the phone does; returns the payload dict or raises OtaError."""
    if not isinstance(envelope, dict) or envelope.get("schema") != ENVELOPE_SCHEMA:
        raise OtaError("MANIFEST_INVALID")
    text, signature = envelope.get("payload"), envelope.get("signature")
    if not isinstance(text, str) or not text or len(text) > MAX_PAYLOAD_CHARS or not isinstance(signature, dict):
        raise OtaError("MANIFEST_INVALID")
    if signature.get("alg") != alg:
        raise OtaError("SIGNATURE_ALG_MISMATCH")
    if signature.get("keyId") != key_id(alg, key_path, public_key):
        raise OtaError("KEY_MISMATCH")
    data = text.encode("utf-8")
    if alg == ALG_HMAC:
        expected = hmac.new(load_hmac_secret(key_path), data, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, str(signature.get("value", ""))):
            raise OtaError("SIGNATURE_INVALID")
    else:
        try:
            raw = base64.b64decode(str(signature.get("value", "")), validate=True)
        except ValueError:
            raise OtaError("SIGNATURE_INVALID")
        der = base64.b64decode(public_key) if public_key else ed25519_public_der(key_path)
        with tempfile.TemporaryDirectory() as scratch:
            pub = pathlib.Path(scratch, "pub.der")
            pub.write_bytes(der)
            source = pathlib.Path(scratch, "payload")
            source.write_bytes(data)
            sig = pathlib.Path(scratch, "sig")
            sig.write_bytes(raw)
            result = subprocess.run([_openssl(), "pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", str(pub), "-rawin",
                                     "-in", str(source), "-sigfile", str(sig)], capture_output=True)
        if result.returncode != 0:
            raise OtaError("SIGNATURE_INVALID")
    return validate_payload(text)


def check_artifacts(payload, directory):
    """Every artifact the payload names must be in ``directory`` with the signed size and SHA-256."""
    for name, artifact in payload["artifacts"].items():
        path = pathlib.Path(directory, artifact["file"])
        if not path.is_file() or path.is_symlink():
            raise OtaError("ARTIFACT_MISSING:" + name)
        if path.stat().st_size != artifact["size"]:
            raise OtaError("SIZE_MISMATCH:" + name)
        if sha256_file(path) != artifact["sha256"]:
            raise OtaError("SHA256_MISMATCH:" + name)


def load_bridge():
    """The node bridge module (its file name has a hyphen), for signing events the same way."""
    import importlib.util
    path = pathlib.Path(__file__).resolve().parents[1] / "bridge" / "haipro-node-bridge.py"
    spec = importlib.util.spec_from_file_location("haipro_node_bridge", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module
