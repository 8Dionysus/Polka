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
    for attempt in range(6):
        raw = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        if b"</hierarchy>" not in raw:
            time.sleep(1)
            continue
        nodes = ET.fromstring(raw.split(b"</hierarchy>")[0]+b"</hierarchy>")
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
    adb("install","-g",sys.argv[2])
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
        link=f"polka://pair?h=10.0.2.2:{port}&f={fingerprint}&t={token}"
        adb("shell","am","start","-a","android.intent.action.VIEW","-p","work.maister.polka","-d","'"+link+"'")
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
        print(adb("logcat","-b","crash","-d","-t","35").decode(errors="replace"))
        raise
    finally:
        if host.poll() is None:
            host.terminate()
            host.wait(timeout=10)
