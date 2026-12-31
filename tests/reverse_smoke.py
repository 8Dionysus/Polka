#!/usr/bin/env python3
"""Real TLS integration test with an ephemeral phone certificate and isolated Polka host."""
import base64, concurrent.futures, hashlib, http.client, json, os, pathlib, socket, ssl, subprocess, sys, tempfile, time, urllib.parse

BIN=pathlib.Path(sys.argv[1]).resolve()
SAMPLE=b"Polka reverse fixture\x00"*220000
with tempfile.TemporaryDirectory(prefix="polka-qa-") as tmp:
    p=pathlib.Path(tmp)
    env=dict(os.environ,HOME=tmp,XDG_CONFIG_HOME=str(p/"config"),XDG_STATE_HOME=str(p/"state"),XDG_RUNTIME_DIR=tmp)
    with socket.socket() as reserv:
        reserv.bind(("127.0.0.1",0));port=reserv.getsockname()[1]
    conf=p/"config"/"polka";conf.mkdir(parents=True);(conf/"polka.toml").write_text(f"port = {port}\n")
    for tag in ("phone","stranger"):
        subprocess.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256","-nodes","-subj",f"/CN={tag}","-days","1","-keyout",str(p/f"{tag}.key"),"-out",str(p/f"{tag}.pem")],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    # Device admission is the same persisted fingerprint used by the real pairing endpoint.
    fp=hashlib.sha256(ssl.PEM_cert_to_DER_cert((p/"phone.pem").read_text())).hexdigest()
    state=p/"state"/"polka";state.mkdir(parents=True)
    (state/"devices.toml").write_text(f'[[device]]\nname="Test phone"\nfingerprint="{fp}"\n')
    proc=subprocess.Popen([BIN,"служба"],env=env,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    try:
        for _ in range(100):
            if (p/"polka-reverse.sock").exists():break
            if proc.poll() is not None:raise RuntimeError(proc.stdout.read())
            time.sleep(.1)
        def phone(method,path,body=None,tag="phone"):
            ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);ctx.check_hostname=False
            ctx.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert((state/"server.crt").read_bytes()))
            ctx.load_cert_chain(p/f"{tag}.pem",p/f"{tag}.key")
            c=http.client.HTTPSConnection("127.0.0.1",port,context=ctx,timeout=40)
            try:
                c.request(method,"/v1/reverse/"+path,body=body)
                r=c.getresponse();return r.status,r.read()
            finally:c.close()
        def local(op, node="root", data=None, **kw):
            with socket.socket(socket.AF_UNIX) as s:
                s.settimeout(650 if op=="upload" else 40);s.connect(str(p/"polka-reverse.sock"))
                s.sendall(json.dumps(dict(op=op,peer=fp,node=node,**kw)).encode()+b"\n")
                if data is not None:s.sendall(data);s.shutdown(socket.SHUT_WR)
                with s.makefile("rb") as f:return f.read(1),f.read()
        assert phone("GET","poll?label=No",tag="stranger")[0]==401
        assert json.loads(local("devices")[1])==[]
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            def roundtrip(op,node,result):
                poll=pool.submit(phone,"GET","poll?label=Documents")
                for _ in range(100):
                    if json.loads(local("devices")[1]):break
                    time.sleep(.05)
                req=pool.submit(local,op,node)
                code,data=poll.result();assert code==200,(code,data)
                job=json.loads(data);assert job["op"]==op and job["node"]==node
                assert phone("POST","answer?"+urllib.parse.urlencode(dict(id=job["id"],ok="true")),result)[0]==204
                assert req.result()==(b"1",result)
            listing=json.dumps([dict(id="f",name="test.bin",dir=False,size=len(SAMPLE),mtime=1)]).encode()
            roundtrip("list","root",listing)
            roundtrip("file","f",SAMPLE)
            roundtrip("list","root",b"[]")
            assert local("upload",data=b"",name="denied",size=0)[0]==b"0"
            poll=pool.submit(phone,"GET","poll?label=Documents&writable=true&share=abc")
            for _ in range(100):
                if json.loads(local("devices")[1])[0].get("writable"):break
                time.sleep(.05)
            req=pool.submit(local,"upload","root",data=SAMPLE,name="uploaded.bin",size=len(SAMPLE),hash=hashlib.sha256(SAMPLE).hexdigest(),share="abc")
            code,data=poll.result();assert code==200,(code,data)
            job=json.loads(data);assert job["op"]=="upload" and job["size"]==len(SAMPLE)
            payload="payload?"+urllib.parse.urlencode(dict(id=job["id"]))
            assert phone("GET",payload,tag="stranger")[0]==401
            assert phone("GET",payload)==(200,SAMPLE)
            assert phone("GET",payload)[0]==404
            result=b'{"name":"uploaded.bin"}'
            assert phone("POST","answer?"+urllib.parse.urlencode(dict(id=job["id"],ok="true")),result)[0]==204
            assert req.result()==(b"1",result)
            assert local("list",share="another")[0]==b"0"

            assert phone("POST","stop",b"")[0]==204
            assert json.loads(local("devices")[1])==[]
            assert local("list")[0]==b"0"
        assert (p/"polka-reverse.sock").stat().st_mode & 0o777==0o600
        print("PASS: unauthorized client, live list, exact 4.6 MB download, refresh, read-only rejection, exact TLS upload, unauthorized payload, stale share rejection, stop, private socket.")
    finally:
        proc.terminate();proc.wait(timeout=10)
