#!/usr/bin/env python3
"""Repeatable synthetic Fedora-host mTLS benchmark. Never uses the user's real folders."""
import base64, hashlib, http.client, json, math, os, pathlib, platform, socket, ssl, struct, subprocess, sys, tempfile, time, urllib.parse, zlib
BIN=pathlib.Path(sys.argv[1]).resolve()
N=200
def summary(values):
    a=sorted(values);return {f"p{p}_ms":round(a[math.ceil(len(a)*p/100)-1],3) for p in (50,95,99)}|{"n":len(a)}
def png(width=1280,height=720):
    def chunk(t,b):return struct.pack(">I",len(b))+t+b+struct.pack(">I",zlib.crc32(t+b)&0xffffffff)
    rows=b"".join(b"\0"+bytes((x+y)%256 for x in range(width*3)) for y in range(height))
    return b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",width,height,8,2,0,0,0))+chunk(b"IDAT",zlib.compress(rows))+chunk(b"IEND",b"")
with tempfile.TemporaryDirectory(prefix="polka-bench-") as tmp:
    p=pathlib.Path(tmp);share=p/"share";share.mkdir()
    for n in range(1000):(share/f"document-{n:04}.txt").write_text(f"synthetic document {n}\n")
    (share/"image.png").write_bytes(png())
    blob=bytes(range(256))*(32*1024*1024//256)
    (share/"blob.bin").write_bytes(blob);digest=hashlib.sha256(blob).hexdigest();del blob
    env=dict(os.environ,HOME=tmp,XDG_CONFIG_HOME=str(p/"config"),XDG_STATE_HOME=str(p/"state"),XDG_CACHE_HOME=str(p/"cache"),XDG_RUNTIME_DIR=tmp)
    with socket.socket() as reserve:reserve.bind(("127.0.0.1",0));port=reserve.getsockname()[1]
    conf=p/"config/polka";conf.mkdir(parents=True);(conf/"polka.toml").write_text(f'port = {port}\n[[folder]]\nid = "test1234"\nname = "Fixture"\npath = "{share}"\n')
    state=p/"state/polka";state.mkdir(parents=True)
    subprocess.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256","-nodes","-subj","/CN=Benchmark","-days","1","-keyout",str(p/"client.key"),"-out",str(p/"client.pem")],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    fp=hashlib.sha256(ssl.PEM_cert_to_DER_cert((p/"client.pem").read_text())).hexdigest()
    (state/"devices.toml").write_text(f'[[device]]\nname="Benchmark"\nfingerprint="{fp}"\n')
    proc=subprocess.Popen([BIN,"служба"],env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    try:
        for _ in range(100):
            if (p/"polka-reverse.sock").exists():break
            if proc.poll() is not None:raise RuntimeError("service exited")
            time.sleep(.05)
        ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT);ctx.check_hostname=False;ctx.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert((state/"server.crt").read_bytes()));ctx.load_cert_chain(p/"client.pem",p/"client.key")
        conn=http.client.HTTPSConnection("127.0.0.1",port,context=ctx,timeout=20)
        def req(endpoint,**q):
            start=time.perf_counter_ns()
            conn.request("GET","/v1/"+endpoint+("?"+urllib.parse.urlencode(q) if q else ""))
            r=conn.getresponse();raw=r.read();assert r.status==200,(endpoint,r.status,raw[:100])
            return (time.perf_counter_ns()-start)/1e6,raw
        def rss():
            lines=pathlib.Path(f"/proc/{proc.pid}/status").read_text().splitlines()
            return int(next(l.split()[1] for l in lines if l.startswith("VmRSS:")))*1024
        time.sleep(1)
        idle=rss();cold,roots=req("roots")
        results={"scope":"Fedora host + local TLS loopback; not mobile Wi-Fi","fixture_files":1002,"machine":platform.machine(),"os":platform.freedesktop_os_release()["PRETTY_NAME"],"binary_bytes":BIN.stat().st_size,"idle_rss_bytes":idle,"first_roots_ms":round(cold,3)}
        # Exclude initial warm-up for repeated metadata actions.
        for name,query in [("list",{"p":"test1234"}),("find",{"p":"test1234","q":"document-0099"})]:
            for _ in range(5):req(name,**query)
            results[name]=summary([req(name,**query)[0] for _ in range(N)])
        first,_=req("thumb",p="test1234/image.png",s=320);results["thumbnail_cold_ms"]=round(first,3)
        results["thumbnail_cached"]=summary([req("thumb",p="test1234/image.png",s=320)[0] for _ in range(N)])
        times=[]
        for _ in range(3):
            ms,data=req("file",p="test1234/blob.bin");assert hashlib.sha256(data).hexdigest()==digest;times.append(round(len(data)/(ms/1000)/1e6,2))
        results["transfer_32MiB_MB_s"]=times
        results["post_load_rss_bytes"]=rss()
        _,snap=req("metrics");m=json.loads(snap);assert m["schema"]==1 and m["cache_hits"]==N and m["cache_misses"]==1
        assert m["latency"]["list"]["n"]==205 and m["latency"]["thumb"]["n"]==201
        time.sleep(.8);_,snap=req("metrics");m=json.loads(snap);assert m["system"]["cpu_pct"] is not None and m["system"]["ram_available"]>0
        results["server_latency_us"]=m["latency"]
        results["cache"]={"hits":m["cache_hits"],"misses":m["cache_misses"]}
        # Desktop local socket must export same contract, not a separate engine.
        with socket.socket(socket.AF_UNIX) as sock:
            sock.connect(str(p/"polka-reverse.sock"));sock.sendall(b'{"op":"metrics"}\n')
            with sock.makefile("rb") as f:assert f.read(1)==b"1";local=json.load(f)
        assert local["latency"]==m["latency"]
        print(json.dumps(results,indent=2,ensure_ascii=False))
    finally:proc.terminate();proc.wait(timeout=10)
