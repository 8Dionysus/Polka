#!/usr/bin/env python3
"""Synthetic service over actual Android Wi-Fi, Android app_process Java HTTPS client.
No app/UI changes, no production creds or folders. Requires verified connected Xiaomi 13T."""
import hashlib,json,math,os,pathlib,platform,re,secrets,socket,ssl,struct,subprocess as sp,sys,tempfile,time,zlib,shutil
here=pathlib.Path(__file__).resolve().parent
BIN=pathlib.Path(sys.argv[1]).resolve(); transport=sys.argv[2];sdk=pathlib.Path(sys.argv[3]); n=int(sys.argv[4]) if len(sys.argv)>4 else 100
def adb(*a,**kw):return sp.run(["adb","-t",transport,*a],check=True,text=True,**kw)
def chk():
    r=adb("shell","getprop ro.product.model; getprop ro.serialno",capture_output=True).stdout.splitlines()
    if len(r)!=2 or r[0]!="2306EPN60G":raise ValueError("Wrong phone model")
    serial=os.environ.get("POLKA_EXPECTED_SERIAL")
    if not serial or r[1]!=serial:raise ValueError("Wrong or unspecified phone serial")
def png():
    w,h=1280,720
    def chunk(t,b):return struct.pack(">I",len(b))+t+b+struct.pack(">I",zlib.crc32(t+b)&0xffffffff)
    raw=b"".join(b"\0"+bytes((x+y)%256 for x in range(w*3)) for y in range(h))
    return b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",w,h,8,2,0,0,0))+chunk(b"IDAT",zlib.compress(raw))+chunk(b"IEND",b"")
def summarize(a):
    a=sorted(a); return {f"p{p}_ms":round(a[math.ceil(len(a)*p/100)-1],3) for p in (50,95,99)}|{"n":len(a)}
chk()
routes=sp.check_output(["ip","-4","route","show","default"],text=True)
m=re.search(r"dev (wl\S+) .*?src (\S+)",routes)
if not m:raise RuntimeError("Host default Wi-Fi route missing")
host=m.group(2)
phone_route=adb("shell",f"ip route get {host}",capture_output=True).stdout
if "dev wlan" not in phone_route:raise RuntimeError("Phone direct WLAN route missing")
with tempfile.TemporaryDirectory(prefix="polka-wifi-") as tmp:
 p=pathlib.Path(tmp); share=p/"share";share.mkdir()
 for i in range(1000):(share/f"document-{i:04}.txt").write_text(f"synthetic document {i}\n")
 (share/"image.png").write_bytes(png())
 blob=bytes(range(256))*(32*1024*1024//256);(share/"blob.bin").write_bytes(blob); digest=hashlib.sha256(blob).hexdigest();del blob
 env=dict(os.environ,HOME=tmp,XDG_CONFIG_HOME=str(p/"config"),XDG_STATE_HOME=str(p/"state"),XDG_CACHE_HOME=str(p/"cache"),XDG_RUNTIME_DIR=tmp)
 with socket.socket() as sock:sock.bind(("0.0.0.0",0));port=sock.getsockname()[1]
 conf=p/"config/polka";conf.mkdir(parents=True);(conf/"polka.toml").write_text(f'port = {port}\n[[folder]]\nid = "test1234"\nname = "Fixture"\npath = "{share}"\n')
 state=p/"state/polka";state.mkdir(parents=True)
 sp.run(["openssl","req","-x509","-newkey","ec","-pkeyopt","ec_paramgen_curve:P-256","-nodes","-subj","/CN=Benchmark","-days","1","-keyout",str(p/"client.key"),"-out",str(p/"client.pem")],check=True,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
 fp=hashlib.sha256(ssl.PEM_cert_to_DER_cert((p/"client.pem").read_text())).hexdigest();(state/"devices.toml").write_text(f'[[device]]\nname="Benchmark"\nfingerprint="{fp}"\n')
 sp.run(["openssl","pkcs12","-export","-inkey",str(p/"client.key"),"-in",str(p/"client.pem"),"-out",str(p/"client.p12"),"-passout","pass:ephemeral","-keypbe","PBE-SHA1-3DES","-certpbe","PBE-SHA1-3DES","-macalg","sha1"],check=True)
 sp.run(["javac","--release","8","-d",str(p),str(here/"Bench.java")],check=True)
 d8=sorted(sdk.glob("build-tools/*/d8"))[-1]
 jar=p/"bench.jar";sp.run([str(d8),"--min-api","28","--output",str(jar),*map(str,p.glob("Bench*.class"))],check=True)
 remote="/data/local/tmp/polka-bench-"+secrets.token_hex(6)
 proc=sp.Popen([BIN,"служба"],env=env,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
 try:
    for i in range(100):
        if (p/"polka-reverse.sock").exists():break
        if proc.poll() is not None:raise RuntimeError("Service exited")
        time.sleep(.05)
    else:raise RuntimeError("Service timeout")
    chk();adb("shell",f"mkdir -m 700 {remote}")
    try:
      shutil.copyfile(state/"server.crt",p/"server.der")
      for f in [jar,p/"server.der",p/"client.p12"]:adb("push",str(f),remote+"/",stdout=sp.DEVNULL)
      adb("shell",f"chmod 600 {remote}/*");chk()
      print("Measuring real WLAN, isolated service",file=sys.stderr,flush=True)
      res=adb("shell",f"CLASSPATH={remote}/bench.jar app_process /system/bin Bench https://{host}:{port} {remote} {n} {digest}",capture_output=True)
      print(res.stderr,file=sys.stderr,end="")
      rows={};trans=[]
      for line in res.stdout.splitlines():
         parts=line.split()
         if parts and parts[0]=="S":rows.setdefault(parts[1],[]).append(float(parts[2]))
         elif parts and parts[0]=="T":trans.append({"ms":float(parts[1]),"bytes":int(parts[2]),"MB_s":round(int(parts[2])/float(parts[1])/1000,2),"sha256":parts[3]})
      if not trans:raise RuntimeError("Missing benchmark transfer")
      out={"scope":"Real Xiaomi 13T Android app_process Java HTTPS client (not Polka UI); direct Wi-Fi WLAN to Fedora isolated service; pinned ephemeral mTLS","host_os":platform.freedesktop_os_release()["PRETTY_NAME"],"fixture_files":1002,"service_sha256":hashlib.sha256(BIN.read_bytes()).hexdigest(),"first_roots_ms":rows["roots"][0],"list":summarize(rows["list?p=test1234"]),"find":summarize(rows["find?p=test1234&q=document-0099"]),"cold_thumb_ms":rows["thumb?p=test1234/image.png&s=320"][0],"cached_thumb":summarize(rows["thumb?p=test1234/image.png&s=320"][1:]),"transfer":trans,"raw_ms":rows}
      print(json.dumps(out,indent=2))
    finally:
      chk();adb("shell",f"rm -rf {remote}")
 finally:
    proc.terminate();proc.wait(timeout=10)
