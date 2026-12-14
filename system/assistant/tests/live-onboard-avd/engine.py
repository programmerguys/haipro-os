"""Android-only onboarding engine for the dedicated AVD. No event or result files."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import tempfile

_HERE = Path(__file__).resolve().parent
_ROOT = _HERE.parents[3]
_LAB = _ROOT / "system/assistant/broker/org/agentos/lab"
_OUT = _ROOT / "out/live-onboard-qa/engine"
_SDK = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or Path.home() / "Library/Android/sdk")
_JAVA = Path(os.getenv("JAVA_HOME") or "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home")
_ADB = [str(_SDK / "platform-tools/adb"), "-s", "emulator-5576"]
_PACKAGE = "lab.liveos.device"
_BASE = "/data/user/0/" + _PACKAGE


def prepare() -> Path:
    """Package the signed Android test runner, retaining the existing agy app and its settings."""
    _OUT.mkdir(mode=0o700, parents=True, exist_ok=True)
    sources = [_HERE / name for name in ('AndroidAgy.java','Generate.java','InstrumentedGeneration.java')]
    sources += [_LAB / 'OnboardGenerator.java',_LAB / 'OnboardPhotos.java']
    manifest = _HERE / 'AndroidManifest.xml'
    android = _SDK / 'platforms/android-37.0/android.jar'
    tools = _SDK / 'build-tools/37.0.0'
    signer = Path.home() / 'Library/Caches/LiveOS-Onboarding-AVD-20261214/debug-sign'
    def build(*args):
        subprocess.run(list(args), check=True, timeout=150, env=dict(os.environ, JAVA_HOME=str(_JAVA)),
                       stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    with (_OUT / '.compile.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        digest = hashlib.sha256()
        for source in [Path(__file__),manifest,*sources]:
            digest.update(source.read_bytes())
        apk = _OUT / (digest.hexdigest() + '.apk')
        if not apk.is_file():
            import zipfile
            with tempfile.TemporaryDirectory(dir=_OUT) as tmp:
                folder = Path(tmp)
                classes = folder / 'classes'
                classes.mkdir()
                build(_JAVA / 'bin/javac','--release','17','-encoding','UTF-8','-classpath',android,'-d',classes,*sources)
                build(tools / 'd8','--release','--min-api','33','--lib',android,'--output',folder,
                      *sorted(classes.rglob('*.class')))
                base = folder / 'base.apk'
                build(tools / 'aapt2','link','-I',android,'--manifest',manifest,'-o',base)
                with zipfile.ZipFile(base,'a') as archive:
                    archive.write(folder/'classes.dex','classes.dex')
                build(tools / 'zipalign','-f','4',base,folder/'aligned.apk')
                build(tools / 'apksigner','sign','--ks',signer/'device.p12','--ks-key-alias','device',
                      '--ks-pass','file:'+str(signer/'debug.pass'),'--v4-signing-enabled','false','--out',
                      folder/'signed.apk',folder/'aligned.apk')
                build(tools / 'apksigner','verify',folder/'signed.apk')
                (folder/'signed.apk').replace(apk)
    return apk


def _adb(args, data=b"", seconds=28):
    try:
        response = subprocess.run([*_ADB, *args], input=data, capture_output=True, timeout=seconds)
    except subprocess.TimeoutExpired:
        raise RuntimeError("ONBOARD_DEVICE_TIMEOUT") from None
    if response.returncode:
        raise RuntimeError("ONBOARD_DEVICE_COMMAND_FAILED")
    return response.stdout


def _check_target():
    if _adb(["emu", "avd", "name"]).splitlines()[:1] != [b"LiveOS_Onboard_Agy"]:
        raise RuntimeError("ONBOARD_WRONG_AVD")


def generate(event: dict, instructions: str, timeout=410) -> dict:
    # An instrumentation run owns its application process until return.
    with (_OUT / ".generate.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        return _run(event, instructions, timeout)


def _run(event: dict, instructions: str, timeout: int) -> dict:
    """Return text, visual, ms and calls. Supply only the current authorized event."""
    if not isinstance(event, dict) or not isinstance(instructions, str) or not instructions.strip():
        raise ValueError("ONBOARD_INVALID_INPUT")
    payload = json.dumps(dict(event=event, instructions=instructions), ensure_ascii=False,
                         allow_nan=False).encode()
    _check_target()
    job = secrets.token_hex(12)
    name = _BASE + '/cache/live-onboard-' + job
    incoming, outgoing = name+'.in.json', name+'.out.json'
    def app(*args, data=b''):
        return _adb(['shell','-T',shlex.join(['run-as',_PACKAGE,*args])],data,30)
    try:
        app('sh','-c','umask 077; cat > "$1"','request',incoming,data=payload)
        _adb(['shell','am','instrument','-w','-e','job',job,
              'lab.liveos.onboardtest/org.agentos.lab.InstrumentedGeneration'],seconds=timeout)
        line = app('cat',outgoing)
    finally:
        _check_target()
        app('rm','-f',incoming,outgoing)
    try:
        result = json.loads(line)
    except (ValueError, UnicodeError):
        raise RuntimeError("ONBOARD_INVALID_RESPONSE") from None
    if not isinstance(result, dict):
        raise RuntimeError("ONBOARD_INVALID_RESPONSE")
    if not isinstance(result.get("text"), str) or not result["text"].strip():
        code = result.get("error", "")
        if isinstance(code, str) and re.fullmatch(r"(AGY|ONBOARD)_[A-Z_]+", code):
            raise RuntimeError(code)
        raise RuntimeError("ONBOARD_INVALID_RESPONSE")
    return result


if __name__ == "__main__":
    prepare()
