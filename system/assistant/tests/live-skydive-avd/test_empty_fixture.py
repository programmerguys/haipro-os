"""No adb calls. The signed activation boundary is replaced with an in-memory observer."""
from contextlib import nullcontext
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import empty_fixture
import fixture


class Blank(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        home = Path(tmp.name).resolve()
        app = home / "app"
        root = home / "warm/skydive-loop"
        backup = home / "backup"
        for directory in [root, backup, app / "scripts", app / "src/livehome", app / "src/liveonboard"]:
            directory.mkdir(parents=True)
        self.root = root
        self.ui = SimpleNamespace(
            HERE=home, APP=app, BACK=backup, ADB=["adb", "-s", "emulator-5588"],
            PAGE=app / "src/livehome/GeneratedDesktop.tsx",
            HARNESS=app / "src/liveonboard/Onboard.tsx", CHECK=app / "scripts/onboard-check.mjs",
            _target=lambda: None, _replace=Path.write_bytes, _lock=nullcontext,
            _check=lambda text: self.assertEqual(text, empty_fixture.source()),
            source=lambda: self.ui.PAGE.read_text(),
        )
        manifest = {}
        paths = [self.ui.PAGE, self.ui.CHECK, self.ui.HARNESS, *(app / f for f in fixture.MODULES)]
        for path in paths:
            if path != self.ui.PAGE:
                path.write_bytes(b"original")
                manifest[str(path.relative_to(app))] = sha256(path.read_bytes()).hexdigest()
            else:
                manifest[str(path.relative_to(app))] = None
        (backup / "manifest.json").write_text(json.dumps(manifest))
        (home / "harness.tsx").write_bytes(fixture.SCOPE)
        (root / "original-harness.tsx").write_bytes(fixture.SCOPE)
        (app / fixture.WORKER).write_bytes(b"worker")
        (root / "original-worker.cjs").write_bytes(b"worker")
        self.publisher = app / "scripts/live-hotpush.mjs"
        self.publisher.write_bytes((fixture.APP_SOURCE / "scripts/live-hotpush.mjs").read_bytes())
        self.session = app / fixture.SESSION
        self.signer = app / fixture.SIGNER
        self.old_session = b"// original desktop session\n"
        self.session.write_bytes(self.old_session)
        digest = patch.object(fixture, "SESSION_BASE_SHA", sha256(self.old_session).hexdigest())
        digest.start()
        self.addCleanup(digest.stop)

    def test_empty_seed_and_compiler_imports(self):
        code = empty_fixture.source()
        self.assertIn('props.openAllApps', code)
        self.assertNotRegex(code, r'Clock|Elapsed|Timer|Text|Metric|Action|setInterval|initialState')
        # The fast compiler requires an exact match of runtime dependencies.
        script = r"""
const {createRequire} = require('node:module');
const root = process.argv[1];
const {createChecker} = require(root+'/scripts/live-check-worker.cjs');
const {transform} = require(root+'/scripts/live-desktop-builder.cjs');
const swc = createRequire(root+'/package.json')('@swc/core');
const source = require('node:fs').readFileSync(0, 'utf8');
const issue = createChecker(root)(source);
if (issue) throw Error(issue);
const deps = new Map(['react','react-native','../livekit','react/jsx-runtime'].map((s,i)=>[s,i]));
transform(swc, source, {id:7, deps:[1,2,3,4]}, deps);
"""
        subprocess.run(["node", "-e", script, str(fixture.APP_SOURCE)], input=code,
                       text=True, check=True, timeout=30)

    def test_session_isolation(self):
        previous, original = fixture._prepare(self.ui, self.root, empty=True)
        fresh, _ = fixture._prepare(self.ui, self.root, empty=True)
        self.assertNotEqual(previous[self.ui.HARNESS], fresh[self.ui.HARNESS])
        self.assertIsNone(original[self.ui.PAGE])
        self.assertIn(self.publisher, previous)
        self.assertEqual(original[self.session], self.old_session)
        self.assertIsNone(original[self.signer])
        self.assertEqual(previous[self.session], (fixture.APP_SOURCE / fixture.SESSION).read_bytes())
        self.assertEqual(previous[self.signer], (fixture.APP_SOURCE / fixture.SIGNER).read_bytes())
        self.assertEqual(previous[self.ui.PAGE], empty_fixture.source().encode())
        with self.assertRaises(ValueError):
            fixture._prepare(self.ui, self.root, object(), empty=True)
        self.publisher.write_bytes(b"unrecognized publisher")
        with self.assertRaisesRegex(RuntimeError, "QA_PUBLISHER_CHANGED"):
            fixture._prepare(self.ui, self.root, empty=True)

    def test_nonempty_mount_leaves_session_and_signer_alone(self):
        base = self.root / "base"
        base.mkdir()
        (base / "ready.tsx").write_bytes(b"sample")
        (base / "status.json").write_text(json.dumps({"sha": sha256(b"sample").hexdigest()}))
        self.session.write_bytes(b"foreign session")
        self.signer.write_bytes(b"foreign signer")
        files, original = fixture._prepare(self.ui, self.root)
        for path in (self.session, self.signer):
            self.assertNotIn(path, files)
            self.assertNotIn(path, original)

    def test_session_and_signer_preconditions(self):
        self.session.unlink()
        with self.assertRaisesRegex(RuntimeError, "QA_FIXTURE_SESSION_CHANGED"):
            fixture._prepare(self.ui, self.root, empty=True)
        self.session.write_bytes(b"foreign script")
        with self.assertRaisesRegex(RuntimeError, "QA_FIXTURE_SESSION_CHANGED"):
            fixture._prepare(self.ui, self.root, empty=True)
        self.session.write_bytes(self.old_session)
        self.signer.write_bytes(b"")
        with self.assertRaisesRegex(RuntimeError, "QA_FIXTURE_SIGNER_CHANGED"):
            fixture._prepare(self.ui, self.root, empty=True)
        self.signer.unlink()
        self.signer.symlink_to(self.root / "missing")
        with self.assertRaisesRegex(RuntimeError, "QA_FIXTURE_SYMLINK"):
            fixture._prepare(self.ui, self.root, empty=True)
        self.assertFalse(self.ui.PAGE.exists())

    def test_matching_scripts_stay_in_place(self):
        paths = (self.session, self.signer)
        for path in paths:
            path.write_bytes((fixture.APP_SOURCE / "scripts" / path.name).read_bytes())
        before = [p.stat().st_mtime_ns for p in paths]
        with patch.dict(sys.modules, {"liveui": self.ui}), patch.object(Path, "cwd", return_value=self.root), \
                patch.object(fixture, "_cut"):
            with empty_fixture.mounted(self.root / "matching"):
                self.assertEqual([p.stat().st_mtime_ns for p in paths], before)
        self.assertEqual([p.stat().st_mtime_ns for p in paths], before)

    def test_known_stages_restored_after_failure(self):
        run = self.root / "run"
        with patch.dict(sys.modules, {"liveui": self.ui}), patch.object(Path, "cwd", return_value=self.root), \
                patch.object(fixture, "_cut") as cut:
            with self.assertRaisesRegex(ValueError, "abort"):
                with empty_fixture.mounted(run) as out:
                    self.assertEqual(out, run)
                    self.assertEqual(self.ui.PAGE.read_text(), empty_fixture.source())
                    self.assertEqual(self.session.read_bytes(), (fixture.APP_SOURCE / fixture.SESSION).read_bytes())
                    self.assertEqual(self.signer.read_bytes(), (fixture.APP_SOURCE / fixture.SIGNER).read_bytes())
                    for name in ("01", "02", "03"):
                        (run / name).mkdir()
                        (run / name / "ready.tsx").write_text(name)
                        self.ui.PAGE.write_text(name)
                    raise ValueError("abort")
            self.assertEqual([args.args[1].name for args in cut.call_args_list], ["mount", "restore"])
        self.assertFalse(self.ui.PAGE.exists())
        self.assertEqual(self.session.read_bytes(), self.old_session)
        self.assertFalse(self.signer.exists())
        self.assertEqual(self.ui.HARNESS.read_bytes(), b"original")
        self.assertEqual((self.ui.APP / fixture.WORKER).read_bytes(), b"worker")

    def test_restore_retries_only_a_verified_rollback_to_our_slot(self):
        for state, build_id, pending, count in [("ROLLED_BACK","mine",None,2),
                                                 ("ROLLED_BACK","foreign",None,1),
                                                 ("ROLLED_BACK","mine",{},1),
                                                 ("TRIAL","mine",None,1)]:
            with self.subTest(state=state,build_id=build_id,pending=pending), TemporaryDirectory() as td:
                root=Path(td)
                evidence=root/"fixture"
                (evidence/"mount").mkdir(parents=True)
                (evidence/"mount/commit.json").write_text(json.dumps(dict(
                    status="COMMITTED",outcome="cut",buildId="mine")))
                def fail_once(ui, folder):
                    if folder.name=="restore":
                        folder.mkdir()
                        (folder/"commit.json").write_text(json.dumps(dict(status=state,outcome="rollback")))
                        raise RuntimeError("rolled back")
                self.ui._cmd=lambda _:json.dumps(dict(status="COMMITTED",pending=pending,launch={"buildId":build_id}))
                with patch.object(fixture,"_cut",side_effect=fail_once) as cut:
                    if count==1:
                        with self.assertRaisesRegex(RuntimeError,"rolled back"):
                            fixture._restore_cut(self.ui,root)
                    else:
                        fixture._restore_cut(self.ui,root)
                    self.assertEqual(cut.call_count,count)

    def test_foreign_editor_is_not_overwritten(self):
        staged, original = fixture._prepare(self.ui, self.root, empty=True)
        self.ui.PAGE.write_bytes(b"foreign")
        with self.assertRaisesRegex(RuntimeError, "QA_FIXTURE_OWNERSHIP_LOST"):
            fixture._restore(self.ui, self.root, staged, original)
        self.assertEqual(self.ui.PAGE.read_bytes(), b"foreign")


if __name__ == "__main__":
    unittest.main()
