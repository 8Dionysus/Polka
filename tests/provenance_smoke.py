#!/usr/bin/env python3
"""Isolated mTLS provenance integration; accepts local engine checkout, no personal registry."""
import hashlib,http.client,json,os,pathlib,socket,ssl,subprocess,sys,tempfile,time,urllib.parse

BIN=pathlib.Path(sys.argv[1]).resolve()
ENGINE=pathlib.Path(sys.argv[2]).resolve()
with tempfile.TemporaryDirectory(prefix="polka-origin-") as tmp:
    p=pathlib.Path(tmp); share=p/"share"; share.mkdir()
    file=share/"artifact.html"; file.write_text("<html><title>Fixture</title></html>")
    (p/"outside").write_text("outside")
    (share/"escape").symlink_to(p/"outside")
    (share/"unknown").write_text("not catalogued")
    selection=p/"selection.json";selection.write_text('[{"path":"artifact.html"}]')
    db=p/"registry.sqlite"
    subprocess.run([sys.executable,str(ENGINE/"provenance.py"),"--root",str(share),"--db",str(db),"scan",str(selection)],check=True,stdout=subprocess.DEVNULL)
    wrapper=p/"bridge.py"
    wrapper.write_text("#!/usr/bin/env python3\nimport sys,json,pathlib\nsys.path.insert(0,"+repr(str(ENGINE))+")\nfrom bridge import observe\nprint(json.dumps(observe(sys.argv[1],pathlib.Path("+repr(str(share))+"),pathlib.Path("+repr(str(db))+"))))\n")
    wrapper.chmod(0o700)
    env=dict(os.environ,HOME=tmp,XDG_CONFIG_HOME=str(p/"config"),XDG_STATE_HOME=str(p/"state"),XDG_CACHE_HOME=str(p/"cache"),XDG_RUNTIME_DIR=tmp,POLKA_PROVENANCE_BRIDGE=str(wrapper))
    with socket.socket() as reserve:reserve.bind(("127.0.0.1",0));port=reserve.getsockname()[1]
    conf=p/"config/polka";conf.mkdir(parents=True);(conf/"polka.toml").write_text(f'port = {port}\n[[folder]]\nid = "fixture"\nname = "Fixture"\npath = "{share}"\n')
    state=p/"state/polka";state.mkdir(parents=True)
    for tag in ("client","stranger"):
        subprocess.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256","-nodes","-subj",f"/CN={tag}","-days","1","-keyout",str(p/f"{tag}.key"),"-out",str(p/f"{tag}.pem")],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    fp=hashlib.sha256(ssl.PEM_cert_to_DER_cert((p/"client.pem").read_text())).hexdigest()
    (state/"devices.toml").write_text(f'[[device]]\nname="Test"\nfingerprint="{fp}"\n')
    def start(with_bridge):
        e=env.copy()
        if not with_bridge:e.pop("POLKA_PROVENANCE_BRIDGE")
        proc=subprocess.Popen([BIN,"служба"],env=e,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        for _ in range(100):
            if proc.poll() is not None:raise RuntimeError("host exited")
            try:
                with socket.create_connection(("127.0.0.1",port),timeout=.2):return proc
            except OSError:time.sleep(.1)
        proc.terminate();raise RuntimeError("host timed out")
    def req(path,tag="client"):
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);ctx.check_hostname=False
        ctx.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert((state/"server.crt").read_bytes()))
        ctx.load_cert_chain(p/f"{tag}.pem",p/f"{tag}.key")
        c=http.client.HTTPSConnection("127.0.0.1",port,context=ctx,timeout=10)
        try:
            c.request("GET","/v1/provenance?"+urllib.parse.urlencode({"p":path}))
            r=c.getresponse();return r.status,r.read()
        finally:c.close()
    proc=start(True)
    try:
        assert req("fixture/artifact.html","stranger")[0]==401
        status,raw=req("fixture/artifact.html");assert status==200,(status,raw)
        record=json.loads(raw)
        assert record["schema"]=="abyss.provenance.polka/1"
        assert record["content_hash"]=="sha256:"+hashlib.sha256(file.read_bytes()).hexdigest()
        assert str(p).encode() not in raw and b'artifact.html' not in raw
        for path in ("fixture/unknown","fixture/escape","fixture/../outside","other/artifact.html","fixture"):
            assert req(path)[0] in (400,403,404,409,422),(path,req(path))
        file.write_text("<html>changed</html>")
        assert req("fixture/artifact.html")[0]==404
    finally:proc.terminate();proc.wait(timeout=10)
    proc=start(False)
    try:assert req("fixture/artifact.html")[0]==404
    finally:proc.terminate();proc.wait(timeout=10)
    print("PASS: real passport via mTLS and authorized fd, unknown client, confined path, unknown/stale record, opt-in disabled")
