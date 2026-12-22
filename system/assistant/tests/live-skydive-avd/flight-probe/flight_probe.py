"""Bounded, read-only UI snapshots. Only for LiveOS_RN_Onboard (emulator-5588)."""
from contextlib import contextmanager, suppress
import re
import secrets
import socket
import struct
import subprocess
import threading
import time
import xml.etree.ElementTree as ET

SERIAL = "emulator-5588"
ADB = ("adb", "-s", SERIAL)
JOURNEY = "org.haipro.liveos.journey"
HOME = "org.agentos.agent"
PACKAGE = "org.haipro.liveos.flightprobe"
_SELECT = {JOURNEY: b"\x01", HOME: b"\x02"}
_ERRORS = {-1:"NO_ROOT", -2:"WRONG_APP", -3:"PROTECTED", -4:"WINDOW_CHANGED", -5:"LIMIT"}


class ProbeError(RuntimeError):
    pass


def _adb(*args):
    try:
        return subprocess.check_output((*ADB, *args), timeout=8, stderr=subprocess.DEVNULL, text=True).strip()
    except (subprocess.SubprocessError, OSError):
        raise ProbeError("QA_ADB_FAILED") from None


def _guard():
    name = _adb("emu", "avd", "name").splitlines()
    if not name or name[0] != "LiveOS_RN_Onboard":
        raise ProbeError("WRONG_AVD")
    cmd = ('test "$(getprop ro.kernel.qemu)" = 1 && test "$(getprop ro.hardware)" = ranchu && '
           'test "$(getprop sys.boot_completed)" = 1 && test "$(am get-current-user)" = 0 && '
           'test "$(settings get secure taku_onboarding_test_mode)" = 1 && echo READY')
    if _adb("shell", cmd) != "READY":
        raise ProbeError("NOT_READY")


def _read(sock, count, deadline):
    data = bytearray()
    while len(data) < count:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError()
        sock.settimeout(remaining)
        part = sock.recv(count-len(data))
        if not part:
            raise ConnectionError()
        data.extend(part)
    return bytes(data)


def _parse(raw, expected):
    if expected not in _SELECT or b"<!DOCTYPE" in raw or len(raw)>196608:
        raise ProbeError("INVALID_REPLY")
    try:
        root = ET.fromstring(raw)
    except ET.ParseError:
        raise ProbeError("INVALID_XML") from None
    if root.tag != "hierarchy" or len(root)==0:
        raise ProbeError("NO_TREE")
    for n in root.iter():
        if n is root:
            continue
        if (n.tag != "node" or n.get("package")!=expected or n.get("editable")!="false" or
                n.get("password")!="false" or not re.fullmatch(r"\[\d+,\d+\]\[\d+,\d+\]", n.get("bounds",""))):
            raise ProbeError("INVALID_NODE")
    return root


class Probe:
    def __init__(self,sock):
        self.sock=sock
        self.lock=threading.Lock()

    def tree(self,package):
        if package not in _SELECT:
            raise ProbeError("INVALID_PACKAGE")
        with self.lock:
            if self.sock is None:
                raise ProbeError("CLOSED")
            try:
                end=time.monotonic()+5
                self.sock.settimeout(5)
                self.sock.sendall(_SELECT[package])
                length=struct.unpack(">i",_read(self.sock,4,end))[0]
                if length in _ERRORS:
                    raise ProbeError(_ERRORS[length])
                if not 0<length<=196608:
                    self._close()
                    raise ProbeError("INVALID_LENGTH")
                return _parse(_read(self.sock,length,end),package)
            except OSError:
                self._close()
                raise ProbeError("PROBE_IO") from None

    def _close(self):
        if self.sock is not None:
            self.sock.close()
            self.sock=None

    def close(self):
        with self.lock:
            if self.sock is not None:
                with suppress(OSError):
                    self.sock.sendall(b"\x00")
                self._close()


def _connect(port, proc, channel):
    deadline=time.monotonic()+16
    while time.monotonic()<deadline and proc.poll() is None:
        sock=socket.socket()
        try:
            sock.settimeout(1)
            sock.connect(("127.0.0.1",port))
            sock.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)
            sock.sendall(channel.encode("ascii"))
            if _read(sock,4,min(time.monotonic()+2,deadline))!=b"FP10":
                raise ConnectionError()
            return Probe(sock)
        except OSError:
            sock.close()
            time.sleep(.065)
    raise ProbeError("START_FAILED")


@contextmanager
def connected():
    _guard()
    channel="flightprobe"+secrets.token_hex(16)
    tcp=_adb("forward","tcp:0","localabstract:"+channel)
    if not tcp.isdecimal() or not 1<=int(tcp)<=65535:
        raise ProbeError("INVALID_FORWARD")
    proc=probe=None
    try:
        proc=subprocess.Popen((*ADB,"shell","am","instrument","--user","0","-w",
            "-e","serial",SERIAL,"-e","channel",channel,PACKAGE+"/.FlightProbe"),
            stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        probe=_connect(int(tcp),proc,channel)
        yield probe
    finally:
        try:
            if probe is not None:
                probe.close()
            if proc is not None:
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    # Only our dedicated, foreground-less instrumentation package.
                    with suppress(ProbeError):
                        _guard()
                        _adb("shell","am","force-stop","--user","0",PACKAGE)
                    if proc.poll() is None:
                        proc.kill()
                    proc.wait(timeout=3)
        finally:
            _adb("forward","--remove","tcp:"+tcp)
