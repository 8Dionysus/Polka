"""Run only against a disposable CI AVD. No preexisting device state."""
import base64
import hashlib
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import tempfile
import time
import tomllib
import xml.etree.ElementTree as ET


def adb(*args):
    return subprocess.check_output(["adb", "-s", "emulator-5554", *args], timeout=40)


def find(label, tap=False, hold=False):
    for attempt in range(12):
        raw = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        if b"</hierarchy>" not in raw:
            time.sleep(1)
            continue
        nodes = ET.fromstring(raw.split(b"</hierarchy>")[0]+b"</hierarchy>")
        if any("Launcher isn" in n.get("text","") or "System UI isn" in n.get("text","")
               for n in nodes.iter("node")):
            for button in nodes.iter("node"):
                if button.get("text")=="Wait":
                    l,t,r,b=map(int,re.findall(r"\d+",button.get("bounds")))
                    adb("shell","input","tap",str((l+r)//2),str((t+b)//2))
                    time.sleep(3)
                    break
            continue
        for el in nodes.iter("node"):
            if label not in (el.get("text"), el.get("content-desc")):
                continue
            if tap or hold:
                l,t,r,b = map(int,re.findall(r"\d+",el.get("bounds")))
                x,y = str((l+r)//2),str((t+b)//2)
                if hold:
                    adb("shell","input","swipe",x,y,x,y,"730")
                else:
                    adb("shell","input","tap",x,y)
                time.sleep(.6)
            print("OK",label,flush=True)
            return
        if attempt == 2:
            for el in nodes.iter("node"):
                if el.get("scrollable")=="true":
                    l,t,r,b = map(int,re.findall(r"\d+",el.get("bounds")))
                    x = str((l+r)//2)
                    adb("shell","input","swipe",x,str((t+3*b)//4),x,str((3*t+b)//4),"350")
                    break
        print("Visible", [n.get("text") or n.get("content-desc") for n in nodes.iter("node")
                         if n.get("text") or n.get("content-desc")][:40])
        time.sleep(1)
    raise AssertionError(label)


if os.environ.get("GITHUB_ACTIONS") != "true":
    raise SystemExit("This test installs a debug APK on a disposable Actions emulator only.")
binary = Path(sys.argv[1]).resolve()
with tempfile.TemporaryDirectory() as home:
    root = Path(home)
    fixture = root/"Fixture"
    fixture.mkdir()
    (fixture/"sample.txt").write_text("Hello Polka!")
    env = dict(os.environ,HOME=home,XDG_CONFIG_HOME=home+"/config",XDG_STATE_HOME=home+"/state",
               XDG_CACHE_HOME=home+"/cache",XDG_RUNTIME_DIR=home)
    adb("shell","wm","size","720x1440")
    adb("shell","wm","density","280")
    for setting in ("window_animation_scale","transition_animation_scale","animator_duration_scale"):
        adb("shell","settings","put","global",setting,"0")
    adb("shell","wm","dismiss-keyguard")
    adb("install","-g",sys.argv[2])
    adb("shell","cmd","package","compile","-m","speed","-f","work.maister.polka")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1",0))
        port=sock.getsockname()[1]
    conf=root/"config/polka"
    conf.mkdir(parents=True)
    (conf/"polka.toml").write_text(f'port = {port}\n[[folder]]\nid = "fixture"\nname = "Fixture"\npath = "{fixture}"\n')
    host=subprocess.Popen([binary,"служба"], env=env)
    try:
        for _ in range(80):
            try:
                with socket.create_connection(("127.0.0.1",port),timeout=.2):
                    break
            except OSError:
                time.sleep(.2)
        subprocess.run([binary,"телефон"],env=env,check=True,stdout=subprocess.DEVNULL)
        state=root/"state/polka"
        token=tomllib.loads((state/"invite.toml").read_text())["token"]
        fingerprint=base64.urlsafe_b64encode(hashlib.sha256((state/"server.crt").read_bytes()).digest()).decode().rstrip("=")
        adb("reverse",f"tcp:{port}",f"tcp:{port}")
        link=f"polka://pair?h=127.0.0.1:{port}&f={fingerprint}&t={token}"
        for trial in range(2):
            adb("shell","am","start","-W","-a","android.intent.action.VIEW","-n","work.maister.polka/.MainActivity","-d","'"+link+"'")
            for _ in range(12):
                if (state/"devices.toml").exists():
                    break
                time.sleep(1)
            if (state/"devices.toml").exists() or not (state/"invite.toml").exists():
                break
        print("Paired", (state/"devices.toml").exists())
        time.sleep(3)
        find("Полки",tap=True)
        find("Закрыть",tap=True)
        find("Fixture",tap=True)
        find("sample.txt",hold=True)
        find("Свойства и полки",tap=True)
        find("Сохранить офлайн",tap=True)
        find("Копия проверена и сохранена")
        host.terminate()
        host.wait(timeout=10)
        find("Офлайн",tap=True)
        find("fixture/sample.txt")
        find("Проверить",tap=True)
        find("Копия цела")
        print("PASS: Android 35 pairing, shelf, selection, verified copy, offline listing")
    except Exception:
        print(adb("shell","dumpsys","activity","top").decode(errors="replace").split("ACTIVITY ")[-1].splitlines()[0])
        print(adb("logcat","-b","crash","-d","-t","35").decode(errors="replace"))
        raise
    finally:
        if host.poll() is None:
            host.terminate()
            host.wait(timeout=10)
