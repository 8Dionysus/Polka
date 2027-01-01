#!/usr/bin/env python3
"""Actual native C ABI through the shipped desktop entry point; no user data."""
import hashlib,json,os,pathlib,sqlite3,subprocess,sys,tempfile,importlib.machinery,importlib.util,time

DESKTOP=pathlib.Path(__file__).resolve().parents[1]/"fedora/polka-desktop"
LIB=pathlib.Path(sys.argv[1]).resolve(strict=True)
loader=importlib.machinery.SourceFileLoader("polka_desktop",str(DESKTOP))
spec=importlib.util.spec_from_loader(loader.name,loader);desktop=importlib.util.module_from_spec(spec);loader.exec_module(desktop)
def digest(path):return hashlib.sha256(path.read_bytes()).hexdigest()
with tempfile.TemporaryDirectory(prefix="polka-audit-") as tmp:
    root=pathlib.Path(tmp)
    db=root/"catalog.sqlite";a=root/"private-artifact.html";source=root/"private-evidence.json"
    a.write_text("<html>test</html>");source.write_text("{}")
    st=a.stat();sha=digest(a);source_hash=digest(source)
    with sqlite3.connect(db) as c:
        c.executescript("CREATE TABLE observations(path TEXT PRIMARY KEY,size INTEGER,mtime INTEGER,ctime INTEGER,inode INTEGER,dev INTEGER,sha TEXT,passport TEXT); CREATE TABLE revisions(path TEXT,revision TEXT,passport TEXT)")
        record={"content_hash":"sha256:"+sha,"creator":{"model":"do-not-return-model-name"},
                "provenance_status":{"identity":"hash_bound_owner_claim"},
                "local":{"evidence":[{"kind":"studio_composition","source":source.name,"source_sha256":"sha256:"+source_hash,"declared_subject_sha256":sha,"subject_hash_check":"matches"}]},
                "parents":[{"status":"manifest_claim","source":"outside.html","content_hash":"sha256:"+"1"*64}]}
        c.execute("INSERT INTO observations VALUES(?,?,?,?,?,?,?,?)",(a.name,st.st_size,st.st_mtime_ns,st.st_ctime_ns,st.st_ino,st.st_dev,sha,json.dumps(record)))
    db_hash=digest(db);args=[str(DESKTOP),"--provenance-audit","--library",str(LIB),"--db",str(db),"--root",str(root)]
    def run(verify):
        proc=subprocess.run(args+(["--verify-evidence"] if verify else []),capture_output=True,check=True,timeout=30)
        assert all(secret.encode() not in proc.stdout for secret in (tmp,a.name,source.name,"do-not-return-model-name",sha,source_hash))
        return json.loads(proc.stdout)
    report=run(False)
    assert report["subject_freshness"]=={"fingerprint_current":1}
    assert report["recorded_identity_claims"]=={"hash_bound_owner_claim":1}
    assert report["evidence_sources"]=={} and report["evidence_verification"]=="not_requested"
    assert report["parent_hash_resolution"]=={"not_in_registry":1}
    assert "Source hashing not requested." in desktop.evidence_text(report)
    # The renderer/validator receives only aggregate counters; unknown top-level
    # fields are dropped and arbitrary labels/overclaimed trust are refused.
    assert "leak" not in desktop.validate_audit(dict(report,leak=tmp),False)
    for bad in (dict(report,subject_freshness={tmp:1}),dict(report,derivation_verified=True)):
        try:desktop.validate_audit(bad,False);raise AssertionError("unsafe report accepted")
        except RuntimeError:pass
    report=run(True)
    assert report["evidence_sources"]=={"source_hash_matches":1}
    assert report["composition_binding_review"]=={"source_rehashed_subject_binding_matches_record":1}
    assert report["subject_bytes_rehashed"] is False
    assert "Composition binding matches record 1" in desktop.evidence_text(report)
    # Real file/evidence changes are classified separately; old claims are not
    # promoted and canonical data is not updated by the audit.
    a.write_text("changed");source.write_text("changed")
    report=run(True)
    assert report["subject_freshness"]=={"stale":1}
    assert report["evidence_sources"]=={"source_hash_mismatch":1}
    assert report["composition_binding_review"]=={"source_not_revalidated":1}
    assert "Stale 1" in desktop.evidence_text(report)
    assert digest(db)==db_hash
    # Owner-only config fills local inputs without executing library or reading
    # registry. A pinned run uses an already-checked native library descriptor.
    config_home=root/"config";config_dir=config_home/"polka";config_dir.mkdir(parents=True,mode=0o700)
    os.environ["XDG_CONFIG_HOME"]=str(config_home)
    for key in desktop.AUDIT_ENV:os.environ.pop(key,None)
    cfg=config_dir/"provenance-audit.json"
    assert desktop.local_audit_defaults()==(("","",""),None,None)
    pin=digest(LIB);record={"version":1,"library":str(LIB),"db":str(db),"root":str(root),"library_sha256":pin}
    cfg.write_text(json.dumps(record));cfg.chmod(0o600)
    defaults,got_pin,notice=desktop.local_audit_defaults()
    assert defaults==(str(LIB),str(db),str(root)) and got_pin==pin and notice
    cfg.chmod(0o644);assert desktop.local_audit_defaults()[0]==("","","")
    cfg.chmod(0o600)
    renamed=cfg.with_suffix(".old");cfg.rename(renamed);cfg.symlink_to(renamed)
    assert desktop.local_audit_defaults()[0]==("","","")
    cfg.unlink();renamed.rename(cfg)
    original=cfg.read_text();cfg.write_text(original[:-1]+',"root":"/extra"}')
    assert desktop.local_audit_defaults()[0]==("","","")
    cfg.write_text(original)
    proc=subprocess.run(args+["--library-sha256",pin],capture_output=True,check=True,timeout=30)
    assert json.loads(proc.stdout)["subject_freshness"]=={"stale":1}
    bad=subprocess.run(args+["--library-sha256","0"*64],capture_output=True,timeout=30)
    assert bad.returncode!=0 and not bad.stdout and tmp.encode() not in bad.stderr
    if os.environ.get("POLKA_AUDIT_TEST_GUI")=="1":
        # Optional isolated GTK display smoke; only synthetic data is supplied.
        window=desktop.EvidenceWindow(None);window.present()
        assert [e.get_text() for e in window.entries]==[str(LIB),str(db),str(root)] and window.library_pin==pin
        assert window.verify.get_active() is False and window.busy is False
        window.verify.set_active(True);window.run.emit("clicked")
        deadline=time.monotonic()+10
        context=desktop.GLib.MainContext.default()
        while window.busy and time.monotonic()<deadline:
            while context.pending():context.iteration(False)
            time.sleep(.02)
        assert not window.busy and window.run.get_sensitive()
        assert "Stale 1" in window.body.get_text() and "Mismatch 1" in window.body.get_text()
        window.close()
        print("PASS: isolated GTK window actual click, worker and visible evidence counters")
    missing=subprocess.run(args[:3]+[str(root/"nonexistent.so")]+args[4:],capture_output=True)
    assert missing.returncode!=0 and tmp.encode() not in missing.stderr
    assert not missing.stdout
print("PASS: Polka local evidence CLI -> real C ABI; claims, current/stale, evidence hashes, privacy, read-only; owner-only config and pinned library; renderer")
