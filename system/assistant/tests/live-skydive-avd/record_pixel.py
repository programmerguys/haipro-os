"""Optional real-time silent Pixel QA replay. Capture only the isolated stage and remove the scratch clip."""
import subprocess
import secrets
import threading
import time
import sys
from pathlib import Path
from pixel_check import Physical, main


def run():
    device = Physical()
    device._target()
    out = Path(sys.argv[1])
    if out.exists() or Path.cwd() not in out.resolve().parents:
        raise RuntimeError("Fresh QA directory required")
    filename = "/data/local/tmp/stage-" + secrets.token_hex(12) + ".mp4"
    cmd = "umask 077; echo $$; exec screenrecord --size 540x1212 --bit-rate 4800000 --time-limit 135 " + filename
    recording = subprocess.Popen(device.ADB+["shell","-T",cmd], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    pid = recording.stdout.readline().strip().decode()
    if not pid.isdigit():
        recording.terminate()
        raise RuntimeError("Invalid capture pid")
    stop = threading.Event()
    lost = threading.Event()
    def close():
        device.shell(f'if test "$(cat /proc/{pid}/comm 2>/dev/null)" = screenrecord && '
                     f'grep -Fq -- {filename} /proc/{pid}/cmdline; then kill -INT {pid}; fi')
    def monitor():
        while not stop.wait(.55):
            try:
                device._target()
            except RuntimeError:
                lost.set()
                close()
                return
    watcher=threading.Thread(target=monitor,daemon=True)
    watcher.start()
    ok=False
    try:
        time.sleep(.3)
        main()
        device._target()
        ok=True
    finally:
        stop.set()
        watcher.join(timeout=5)
        try:
            close()
            recording.wait(timeout=10)
            if ok and not lost.is_set() and recording.returncode==0:
                device._cmd(device.ADB+['pull',filename,str(out/'phone.mp4')],timeout=35)
        finally:
            device.shell('rm -f '+filename)


if __name__=="__main__":
    run()

