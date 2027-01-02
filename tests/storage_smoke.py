#!/usr/bin/env python3
"""Isolated mTLS storage tests. Temporary service, no external endpoints."""
import hashlib,http.client,json,os,pathlib,socket,ssl,subprocess,sys,tempfile,time,urllib.parse

BIN=pathlib.Path(sys.argv[1]).resolve()

with tempfile.TemporaryDirectory(prefix="polka-storage-") as tmp:
    p=pathlib.Path(tmp); share=p/"share"; share.mkdir()
    file=share/"artifact.html"; file.write_text("<html><title>Fixture</title></html>")
    (p/"outside").write_text("outside")
    (share/"escape").symlink_to(p/"outside")
    (share/"unknown").write_text("not catalogued")
    env=dict(os.environ,HOME=tmp,XDG_CONFIG_HOME=str(p/"config"),XDG_STATE_HOME=str(p/"state"),XDG_CACHE_HOME=str(p/"cache"),XDG_RUNTIME_DIR=tmp)
    with socket.socket() as reserve:reserve.bind(("127.0.0.1",0));port=reserve.getsockname()[1]
    conf=p/"config/polka";conf.mkdir(parents=True);(conf/"polka.toml").write_text(f'port = {port}\n[[folder]]\nid = "fixture"\nname = "Fixture"\npath = "{share}"\n')
    second=p/"second";second.mkdir()
    (second/"copy.html").write_bytes(file.read_bytes())
    with (conf/"polka.toml").open("a") as f:
        f.write(f'[[folder]]\nid="other"\nname="Other"\npath="{second}"\n')
    state=p/"state/polka";state.mkdir(parents=True)
    for tag in ("client","stranger"):
        subprocess.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256","-nodes","-subj",f"/CN={tag}","-days","1","-keyout",str(p/f"{tag}.key"),"-out",str(p/f"{tag}.pem")],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    fp=hashlib.sha256(ssl.PEM_cert_to_DER_cert((p/"client.pem").read_text())).hexdigest()
    (state/"devices.toml").write_text(f'[[device]]\nname="Test"\nfingerprint="{fp}"\n')
    def start():
        proc=subprocess.Popen([BIN,"служба"],env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        for _ in range(100):
            if proc.poll() is not None:raise RuntimeError("host exited")
            try:
                with socket.create_connection(("127.0.0.1",port),timeout=.2):return proc
            except OSError:time.sleep(.1)
        proc.terminate();raise RuntimeError("host timed out")
    def req(endpoint, tag="client", data=None, headers=None, method=None, **params):
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);ctx.check_hostname=False
        ctx.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert((state/"server.crt").read_bytes()))
        ctx.load_cert_chain(p/f"{tag}.pem",p/f"{tag}.key")
        c=http.client.HTTPSConnection("127.0.0.1",port,context=ctx,timeout=10)
        try:
            c.request(method or ("GET" if data is None else "PUT"), "/v1/"+endpoint+"?"+urllib.parse.urlencode(params),data,headers or {})
            r=c.getresponse()
            return r.status,r.read(),r.getheader("ETag")
        finally:
            c.close()

    proc=start()
    try:
        address="fixture/artifact.html"
        for endpoint in ("scan","inspect"):
            assert req(endpoint,tag="stranger",p=address)[0]==401
        for path in ("fixture/escape","fixture/../outside","denied/file"):
            assert req("inspect",p=path,s=1)[0] != 200
        status,raw,_=req("scan",p="",q="ext:html text:fixture")
        assert status==200,raw
        rows=[json.loads(line) for line in raw.splitlines()]
        assert rows[-1]["end"] and rows[-1]["hits"]==2,rows
        assert {r["parent"] for r in rows if "name" in r}=={"fixture","other"}
        status,raw,_=req("scan",p="",q="*",s=1)
        assert status==200 and json.loads(raw.splitlines()[-1])["groups"]==1,raw
        body=file.read_bytes()
        checksum=hashlib.sha256(body).hexdigest()
        status,raw,_=req("inspect",p=address,s=1)
        assert status==200 and json.loads(raw)["sha256"]==checksum,raw
        status,first,tag=req("file",p=address,headers={"Range":"bytes=0-3"})
        assert status==206 and first==body[:4] and tag
        status,rest,_=req("file",p=address,headers={"Range":"bytes=4-","If-Range":tag})
        assert status==206 and first+rest==body
        old=file.stat()
        file.write_bytes(body.upper())
        os.utime(file,ns=(old.st_atime_ns,old.st_mtime_ns))
        status,whole,_=req("file",p=address,headers={"Range":"bytes=4-","If-Range":tag})
        assert status==200 and whole==body.upper()
        params=dict(p="other",name="test.html",size=len(body),sha256=checksum)
        assert req("file",data=body.upper(),**params)[0]!=200
        assert not (second/"test.html").exists()
        assert req("file",data=body,**params)[0]==200
        assert (second/"test.html").read_bytes()==body
        assert not list(second.glob(".polka-*"))
        stale=json.loads(req("inspect",p=address)[1])["version"]
        file.write_bytes(b"edited since copy")
        op=dict(method="POST",op="rename",p=address,to="moved.html")
        assert req("op",expected=stale,**op)[0]!=200
        assert file.exists()
        fresh=json.loads(req("inspect",p=address)[1])["version"]
        assert req("op",expected=fresh,**op)[0]==200
        assert (share/"moved.html").read_bytes()==b"edited since copy"
        print("PASS storage mTLS, scope, search, duplicates, digest, resume, upload integrity")
    finally:
        proc.terminate()
        proc.wait(timeout=10)
