#!/usr/bin/env python3
"""Bounded real TLS + Fedora background daemon test, never uses the user's service."""
import hashlib, http.client, importlib.machinery, importlib.util, json, os, pathlib, socket, ssl, subprocess, sys, tempfile, threading, time, urllib.parse
BIN=pathlib.Path(sys.argv[1]).resolve()
DESKTOP=pathlib.Path(__file__).resolve().parents[1]/"fedora/polka-desktop"
loader=importlib.machinery.SourceFileLoader("polka_desktop",str(DESKTOP))
spec=importlib.util.spec_from_loader(loader.name,loader);mod=importlib.util.module_from_spec(spec);loader.exec_module(mod)

with tempfile.TemporaryDirectory(prefix="polka-background-qa-") as tmp:
    p=pathlib.Path(tmp)
    env=dict(os.environ,HOME=tmp,XDG_CONFIG_HOME=str(p/"config"),XDG_STATE_HOME=str(p/"state"),XDG_RUNTIME_DIR=tmp)
    for key in ("DISPLAY","WAYLAND_DISPLAY","XAUTHORITY"):env.pop(key,None)
    os.environ.update(XDG_STATE_HOME=str(p/"state"),XDG_RUNTIME_DIR=tmp)
    with socket.socket() as reserv:
        reserv.bind(("127.0.0.1",0));port=reserv.getsockname()[1]
    conf=p/"config"/"polka";conf.mkdir(parents=True);(conf/"polka.toml").write_text(f"port = {port}\n")
    subprocess.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256","-nodes","-subj","/CN=Background test phone","-days","1","-keyout",str(p/"phone.key"),"-out",str(p/"phone.pem")],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    fp=hashlib.sha256(ssl.PEM_cert_to_DER_cert((p/"phone.pem").read_text())).hexdigest()
    state=p/"state"/"polka";state.mkdir(parents=True)
    (state/"devices.toml").write_text(f'[[device]]\nname="Test phone"\nfingerprint="{fp}"\n')
    host=subprocess.Popen([BIN,"служба"],env=env,stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
    daemon=None
    stop=threading.Event();thread=None;errors=[]
    try:
        for _ in range(100):
            if (p/"polka-reverse.sock").exists():break
            if host.poll() is not None:raise RuntimeError("Host exited")
            time.sleep(.1)
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);ctx.check_hostname=False
        ctx.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert((state/"server.crt").read_bytes()))
        ctx.load_cert_chain(p/"phone.pem",p/"phone.key")
        def phone(method,path,body=None):
            c=http.client.HTTPSConnection("127.0.0.1",port,context=ctx,timeout=40)
            try:
                c.request(method,"/v1/reverse/"+path,body=body);r=c.getresponse();return r.status,r.read()
            finally:c.close()
        local=p/"fedora";local.mkdir();(local/"fedora.txt").write_bytes(b"Fedora fixture")
        # A synthetic phone folder behind actual paired TLS, with opaque current node IDs.
        files={"phone.txt":b"Phone fixture"};ids={"phone-id":"phone.txt"}
        def serve_phone():
            try:
                while not stop.is_set():
                    code,data=phone("GET","poll?label=Documents&writable=true&share=fixture-share")
                    if code==204:continue
                    assert code==200,(code,data)
                    j=json.loads(data);op=j["op"];node=j["node"];ok=True
                    if op=="list" and node=="root":
                        result=json.dumps([dict(id=id,name=name,dir=False,size=len(files[name]),mtime=1) for id,name in ids.items()]).encode()
                    elif op=="hash" and node in ids:result=json.dumps(dict(hash=hashlib.sha256(files[ids[node]]).hexdigest())).encode()
                    elif op=="file" and node in ids:result=files[ids[node]]
                    elif op=="upload" and node=="root":
                        status,payload=phone("GET","payload?"+urllib.parse.urlencode(dict(id=j["id"])))
                        assert status==200 and hashlib.sha256(payload).hexdigest()==j["hash"]
                        assert j["name"] not in files
                        name=j["name"];files[name]=payload;ids["fedora-id"]=name
                        result=json.dumps(dict(name=name,hash=j["hash"])).encode()
                    else:ok=False;result=b"Unexpected operation"
                    assert phone("POST","answer?"+urllib.parse.urlencode(dict(id=j["id"],ok=str(ok).lower())),result)[0]==204
            except Exception as err:
                if not stop.is_set():errors.append(err)
        pair=mod.remember_pair(fp,"fixture-share",["Documents"],local)
        # Off by default: daemon exits and cannot modify files.
        subprocess.run([sys.executable,DESKTOP,"--sync-daemon"],env=env,check=True,timeout=10)
        assert not (local/"phone.txt").exists()
        mod.set_background(pair,True)
        daemon=subprocess.Popen([sys.executable,DESKTOP,"--sync-daemon"],env=env)
        until=time.monotonic()+10
        while time.monotonic()<until:
            if mod.read_json(mod.pair_status(pair),{}).get("state")=="waiting":break
            time.sleep(.1)
        else:raise RuntimeError("Offline pair was not recorded")
        thread=threading.Thread(target=serve_phone,daemon=True);thread.start()
        until=time.monotonic()+55
        while time.monotonic()<until:
            if errors:raise errors[0]
            if mod.read_json(mod.pair_status(pair),{}).get("state")=="ok":break
            time.sleep(.2)
        else:raise RuntimeError("Daemon did not retry/synchronize")
        assert (local/"phone.txt").read_bytes()==b"Phone fixture"
        assert files["fedora.txt"]==b"Fedora fixture"
        mod.set_background(pair,False)
        daemon.wait(timeout=10)
        assert daemon.returncode==0
        print("PASS: background default off, offline backoff, actual daemon retry over paired TLS, both directions, disable exits daemon; no production systemd service touched.")
    finally:
        stop.set()
        if daemon is not None and daemon.poll() is None:daemon.terminate();daemon.wait(timeout=10)
        host.terminate();host.wait(timeout=10)
        if thread:thread.join(timeout=2)
