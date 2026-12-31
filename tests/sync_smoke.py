#!/usr/bin/env python3
"""Fedora sync engine with synthetic phone, conflict/incomplete-file scenarios."""
import importlib.machinery, importlib.util, pathlib, tempfile, os, unittest, hashlib, fcntl
loader=importlib.machinery.SourceFileLoader("polka_desktop",str(pathlib.Path(__file__).resolve().parents[1]/"fedora/polka-desktop"))
spec=importlib.util.spec_from_loader(loader.name,loader)
p=importlib.util.module_from_spec(spec);loader.exec_module(p)
class SyncTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup)
        self.base=pathlib.Path(self.tmp.name);self.local=self.base/"local";self.phone=self.base/"phone";self.local.mkdir();self.phone.mkdir()
        self.oldenv=os.environ.get("XDG_STATE_HOME");os.environ["XDG_STATE_HOME"]=str(self.base/"state")
        self.addCleanup(self.restore)
        self.original=p.request;p.request=self.request
        self.cut=False
        self.online=True
        self.active_share="share"
    def restore(self):
        p.request=self.original
        if self.oldenv is None:os.environ.pop("XDG_STATE_HOME",None)
        else:os.environ["XDG_STATE_HOME"]=self.oldenv
    def request(self,op,peer="",node="",destination=None,size=None,source=None,**kw):
        if op=="devices":return [dict(peer="peer",share=self.active_share,writable=True)] if self.online else []
        a=self.phone if node=="root" else self.phone/node
        def row(f):
            return {"id":str(f.relative_to(self.phone)),"name":f.name,"dir":f.is_dir(),"size":f.stat().st_size,"mtime":0}
        if op=="list":return [row(x) for x in a.iterdir()]
        if op=="hash":return {"hash":p.digest(a)}
        if op=="file":
            pathlib.Path(destination).write_bytes(a.read_bytes()[:1] if self.cut else a.read_bytes())
            return
        if op=="mkdir":
            b=a/kw["name"];b.mkdir();return row(b)
        if op=="upload":
            b=a/kw["name"];data=pathlib.Path(source).read_bytes()
            assert hashlib.sha256(data).hexdigest()==kw["hash"]
            if b.exists():
                assert p.digest(b)==kw["expected"]
                b.rename(b.with_name(b.name+".polka-previous-test"))
            b.write_bytes(data);return {"name":b.name,"hash":kw["hash"]}
        raise AssertionError(op)
    def run_sync(self):return p.sync_pair("peer","root","share",["Test"],self.local)
    def test_bidirectional_updates_conflicts_and_deletions(self):
        (self.local/"a").write_text("A");(self.phone/"b").write_text("B")
        self.assertEqual(self.run_sync(),dict(sent=1,received=1,conflicts=0,unchanged=0))
        (self.local/"a").write_text("A2");(self.phone/"b").write_text("B2")
        self.assertEqual(self.run_sync(),dict(sent=1,received=1,conflicts=0,unchanged=0))
        self.assertEqual((self.phone/"a").read_text(),"A2")
        self.assertEqual((self.local/"b").read_text(),"B2")
        (self.local/"a").write_text("A3 local");(self.phone/"a").write_text("A3 phone")
        self.assertEqual(self.run_sync()["conflicts"],1)
        self.assertEqual((self.local/"a").read_text(),"A3 local")
        self.assertEqual((self.phone/"a").read_text(),"A3 phone")
        self.assertEqual(next(self.local.glob("a.polka-conflict-phone-*")).read_text(),"A3 phone")
        self.assertEqual(next(self.phone.glob("a.polka-conflict-fedora-*")).read_text(),"A3 local")
        self.assertEqual(self.run_sync()["unchanged"],2)
        (self.phone/"b").unlink();self.assertEqual(self.run_sync()["sent"],1)
        self.assertEqual((self.phone/"b").read_text(),"B2")
        (self.phone/"sub").mkdir();(self.phone/"sub"/"nested").write_text("nested")
        self.assertEqual(self.run_sync()["received"],1)
        self.assertEqual((self.local/"sub"/"nested").read_text(),"nested")
    def test_concurrent_edit_before_replacement(self):
        path=self.local/"a";path.write_text("old")
        (self.phone/"a").write_text("old");self.run_sync()
        (self.phone/"a").write_text("remote update")
        rename=p.rename_noreplace
        def race(src,dst):
            if pathlib.Path(src)==path:path.write_text("concurrent local")
            return rename(src,dst)
        p.rename_noreplace=race
        try:
            with self.assertRaises(RuntimeError):self.run_sync()
        finally:p.rename_noreplace=rename
        self.assertEqual(path.read_text(),"concurrent local")
        self.assertEqual((self.phone/"a").read_text(),"remote update")
    def test_concurrent_creation_after_vacancy(self):
        path=self.local/"a";path.write_text("old")
        (self.phone/"a").write_text("old");self.run_sync()
        (self.phone/"a").write_text("remote update")
        rename=p.rename_noreplace
        def race(src,dst):
            result=rename(src,dst)
            if pathlib.Path(src)==path:path.write_text("concurrent replacement")
            return result
        p.rename_noreplace=race
        try:
            with self.assertRaises(RuntimeError):self.run_sync()
        finally:p.rename_noreplace=rename
        self.assertEqual(path.read_text(),"concurrent replacement")
        self.assertEqual(next(self.local.glob("a.polka-previous-*")).read_text(),"old")
        self.assertEqual((self.phone/"a").read_text(),"remote update")
    def test_background_opt_in_schedule_and_backoff(self):
        config=p.remember_pair("peer","share",["Test"],self.local)
        (self.phone/"a").write_text("phone")
        sch=p.SyncScheduler()
        self.assertFalse(sch.tick(now=0))
        self.assertFalse((self.local/"a").exists())
        p.set_background(config,True)
        self.online=False
        self.assertTrue(sch.tick(now=0))
        self.assertEqual(sch.jobs[config]["due"],30)
        self.assertEqual(p.read_json(p.pair_status(config))["state"],"waiting")
        self.assertTrue(sch.tick(now=29))
        self.assertEqual(sch.jobs[config]["failures"],1)
        self.assertTrue(sch.tick(now=30))
        self.assertEqual(sch.jobs[config]["due"],90)
        self.online=True
        self.active_share="different"
        sch.tick(now=90)
        self.assertFalse((self.local/"a").exists())
        self.assertEqual(sch.jobs[config]["due"],210)
        self.active_share="share"
        sch.tick(now=210)
        self.assertEqual((self.local/"a").read_text(),"phone")
        self.assertEqual(sch.jobs[config]["due"],330)
        self.assertEqual(p.read_json(p.pair_status(config))["state"],"ok")
        (self.local/"a").write_text("edited")
        sch.tick(now=329)
        self.assertEqual((self.phone/"a").read_text(),"phone")
        sch.tick(now=330)
        self.assertEqual((self.phone/"a").read_text(),"edited")
        p.set_background(config,False)
        (self.local/"a").write_text("after disable")
        self.assertFalse(sch.tick(now=450))
        self.assertEqual((self.phone/"a").read_text(),"edited")
    def test_background_resolves_subfolder_and_pair_lock(self):
        sub=self.phone/"nested";sub.mkdir();(sub/"phone").write_text("remote")
        config=p.remember_pair("peer","share",["Test","nested"],self.local)
        p.set_background(config,True)
        with open(config.with_suffix(".sync.lock"),"a") as f:
            fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
            sch=p.SyncScheduler();sch.tick(now=0)
            self.assertFalse((self.local/"phone").exists())
            self.assertEqual(p.read_json(p.pair_status(config))["state"],"waiting")
        sch.tick(now=30)
        self.assertEqual((self.local/"phone").read_text(),"remote")
        other=self.base/"other";other.mkdir()
        p.remember_pair("peer","share",["Test","nested"],other)
        self.assertFalse(p.read_json(config)["background"])
    def test_background_rejects_local_folder_redirect(self):
        config=p.remember_pair("peer","share",["Test"],self.local)
        p.set_background(config,True)
        other=self.base/"other";other.mkdir()
        self.local.rename(self.base/"old-local");self.local.symlink_to(other,target_is_directory=True)
        (self.phone/"a").write_text("phone")
        with self.assertRaises(RuntimeError):p.run_saved_pair(config,p.read_json(config))
        self.assertFalse((other/"a").exists())
    def test_background_toggle_service_contract(self):
        config=p.remember_pair("peer","share",["Test"],self.local)
        other=p.remember_pair("peer","share",["Other"],self.local)
        calls=[];old=p.service_command;p.service_command=calls.append
        try:
            p.toggle_background(config,True);p.toggle_background(other,True)
            self.assertEqual(calls,[True,True])
            p.toggle_background(config,False);self.assertEqual(calls,[True,True])
            p.toggle_background(other,False);self.assertEqual(calls,[True,True,False])
            p.toggle_background(config,True);p.stop_all_background()
            self.assertEqual(calls[-2:],[True,False])
            self.assertFalse(any(row["background"] for _,row in p.saved_pairs()))
        finally:p.service_command=old
    def test_disable_during_scan_prevents_publication(self):
        config=p.remember_pair("peer","share",["Test"],self.local)
        p.set_background(config,True)
        (self.phone/"a").write_text("phone")
        original=p.request
        def stop_on_hash(op,*args,**kw):
            result=original(op,*args,**kw)
            if op=="hash":p.set_background(config,False)
            return result
        p.request=stop_on_hash
        try:
            with self.assertRaises(p.SyncCancelled):p.run_saved_pair(config,p.read_json(config))
        finally:p.request=original
        self.assertFalse((self.local/"a").exists())
    def test_interrupted_download(self):
        (self.phone/"broken").write_bytes(b"long payload");self.cut=True
        with self.assertRaises(RuntimeError):self.run_sync()
        self.assertFalse((self.local/"broken").exists())
        self.assertFalse(list(self.local.glob(".polka-part-*")))
        self.cut=False;self.assertEqual(self.run_sync()["received"],1)
        self.assertEqual((self.local/"broken").read_bytes(),b"long payload")
if __name__=="__main__":unittest.main()
