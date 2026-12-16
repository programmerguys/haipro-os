#!/usr/bin/env python3
"""Ensure CI scans the initial tree as well as subsequent introduced commits."""
import os
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / 'scripts/ci-secret-scan.sh'
SCANNER = shutil.which('gitleaks')


@unittest.skipUnless(SCANNER, 'Install the CI-pinned gitleaks for detector tests')
class SecretScanAllowlist(unittest.TestCase):
    def test_allowlist_requires_both_exact_value_and_reviewed_path(self):
        self.assert_path_bound_allowlist(
            'docs/reviews/half-marathon-panels-2026-10-20/artifacts.json',
            '8d6eeb9f4d1056b583670e46e5dc21d27363f4ff5148ff9b9b0badb2c38c1566')

    def test_runtime_asset_digest_exception_is_exact_and_path_bound(self):
        for digest in (
                '56d2d3c9a73137ca1d84d335e355f83b5acebe2db26e72517b66ce216255aad7',
                '4a3cd2d45986a0b63081ad4c9eee63ca3e3cecfe9adcfa470cbfb9f83543ebb2',
                '78882e1d0704ea3b41acabd85821b2bdb42bcc0040f7132a95e932484a540c81',
                '1775f09d44951b8875bae7c509bb769763f5e6d7656035f73a973a6d0ef8c485',
                '28d5cd9b3a847349cbe89368ea48705f66ea9027c3cc914cbde0e3e44969c0a6',
                'e477ecb5d0f02776f9ffb5f3f13d7f049cc7863b552b259bd1e9fb4cc0322652',
                'f35ce69c73c1f6f55275c439d13277722e4c2f0185116c1b0aaf86d52f101a61'):
            with self.subTest(digest=digest):
                self.assert_path_bound_allowlist('image/runtime-assets.lock.json', digest)

    def test_audio_provider_digest_exception_is_exact_and_path_bound(self):
        for digest in (
                'f02875f8a2d7a74122617cce82a8f2e5e85114fb8a73e957d88eb3e777674ea9',
                '633a2d4ef93e9a6a7138766adce7bd2a1196516bb5adfedf843aed4338a4fed0',
                '77fee8e5e5dd96b3547119e6159292c648e99e065c54c97777722e3ce710b9a4'):
            with self.subTest(digest=digest):
                self.assert_path_bound_allowlist('system/audio-engine/rom-input-lock.json', digest)

    def test_live_policy_digest_constant_is_shape_and_path_bound(self):
        config = SCRIPT.parents[1] / '.gitleaks.toml'
        # A digest the generic detector does flag (the reviewed FUSION_SIDEKEY table digest).
        digest = 'b53fa565723636d323149aae967260f25d2f25c98e4e946e50703cafa147b95c'
        reviewed = 'system/live-kernel/java/com/haipro/live/policy/Builtins.java'
        cases = (
            (reviewed, f'    public static final String FUSION_SIDEKEY_PARAMS_DIGEST = "{digest}";\n', 0),
            ('image/island/systemui-probe.patch',
             f'+    public static final String SYSTEMUI_ISLAND_ACCESS_DIGEST = "{digest}";\n', 0),
            # Same value under a non-digest name, or a non-hex value, stays detectable.
            (reviewed, f'    public static final String FUSION_SIDEKEY_API_KEY = "{digest}";\n', 1),
            (reviewed, '    public static final String FUSION_SIDEKEY_DIGEST = '
             '"A7xQ9mK2pL8vR4tN6wY1zB3cD5eF0gH7jS9uV2iO4kM8nP1qW6rT3yU5xE0aZ7s";\n', 1),
            # Same line at an unreviewed path stays detectable.
            ('system/other/Builtins.java',
             f'    public static final String FUSION_SIDEKEY_PARAMS_DIGEST = "{digest}";\n', 1),
        )
        for path_text, line, expected in cases:
            with self.subTest(path=path_text, line=line), tempfile.TemporaryDirectory() as directory:
                root = Path(directory) / 'source'
                path = root / path_text
                path.parent.mkdir(parents=True)
                path.write_text(line)
                report = Path(directory) / 'report.json'
                result = subprocess.run([
                    SCANNER, 'dir', '.', '--config', str(config),
                    '--redact=100', '--no-banner', '--report-format', 'json',
                    '--report-path', str(report)], cwd=root, capture_output=True, text=True)
                self.assertEqual(len(json.loads(report.read_text())), expected, result.stderr)

    def assert_path_bound_allowlist(self, reviewed_path, known):
        config = SCRIPT.parents[1] / '.gitleaks.toml'
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / 'source'
            path = root / reviewed_path
            path.parent.mkdir(parents=True)
            fresh = hashlib.sha256(b'synthetic secret scanner regression fixture').hexdigest()

            def scan(value, expected):
                path.write_text('    "api": "' + value + '",\n')
                report = base / 'report.json'
                result = subprocess.run([
                    SCANNER, 'dir', '.', '--config', str(config),
                    '--redact=100', '--no-banner', '--report-format', 'json',
                    '--report-path', str(report)], cwd=root, capture_output=True, text=True)
                findings = json.loads(report.read_text())
                self.assertEqual(result.returncode, int(expected > 0), result.stderr)
                self.assertEqual(len(findings), expected)

            scan(known, 0)
            scan(fresh, 1)
            path.unlink()
            path = path.with_name('unreviewed.json')
            scan(known, 1)
            path.unlink()
            path = root / 'nested' / reviewed_path
            path.parent.mkdir(parents=True)
            scan(known, 1)


class SecretScanScope(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.git('init', '-q')
        self.git('config', 'user.name', 'Test')
        self.git('config', 'user.email', 'test@example.invalid')
        self.first = self.commit('initial')
        self.git('update-ref', 'refs/remotes/origin/main', self.first)
        bin_dir = self.root / 'bin'
        bin_dir.mkdir()
        scanner = bin_dir / 'gitleaks'
        scanner.write_text('''#!/bin/bash
set -euo pipefail
for arg in "$@"; do
  case "$arg" in
    --log-opts=*) git rev-list "${arg#--log-opts=}" > "$SCAN_RESULT" ;;
  esac
done
''')
        scanner.chmod(0o755)
        self.env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ['PATH'],
                        SCAN_RESULT=str(self.root / 'scanned'))
        self.env.pop('SCAN_BASE', None)
        self.env.pop('SCAN_HEAD', None)
        self.env.pop('GITHUB_EVENT_NAME', None)
        self.env.pop('GITHUB_EVENT_PATH', None)

    def git(self, *args):
        return subprocess.check_output(['git', *args], cwd=self.root, text=True).strip()

    def commit(self, text):
        (self.root / 'content').write_text(text)
        self.git('add', 'content')
        self.git('commit', '-qm', text)
        return self.git('rev-parse', 'HEAD')

    def scan(self, **env):
        result = subprocess.run(['bash', str(SCRIPT)], cwd=self.root,
                                env=dict(self.env, **env), capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        return set((self.root / 'scanned').read_text().splitlines())

    def test_initial_commit_with_no_before_sha(self):
        self.assertEqual(self.scan(), {self.first})

    def test_initial_commit_with_zero_before_sha(self):
        self.assertEqual(self.scan(SCAN_BASE='0' * 40), {self.first})

    def test_new_branch_scans_reachable_history(self):
        second = self.commit('second')
        self.assertEqual(self.scan(SCAN_BASE='0' * 40), {self.first, second})

    def test_update_scans_only_introduced_commits(self):
        second = self.commit('second')
        self.assertEqual(self.scan(SCAN_BASE=self.first, SCAN_HEAD=second), {second})

    def push_env(self, before, after, forced=True):
        event = self.root / 'push.json'
        event.write_text(json.dumps({'forced': forced, 'before': before, 'after': after}))
        return dict(GITHUB_EVENT_NAME='push', GITHUB_EVENT_PATH=str(event))

    def test_force_push_uses_available_base(self):
        previous = self.commit('previous tip')
        self.git('reset', '--hard', self.first)
        rewritten = self.commit('rewritten tip')
        self.assertEqual(self.scan(SCAN_BASE=previous, SCAN_HEAD=rewritten,
                                   **self.push_env(previous, rewritten)), {rewritten})

    def test_force_push_with_missing_base_scans_all_reachable_commits(self):
        second = self.commit('second')
        missing = 'f' * 40
        self.assertEqual(self.scan(SCAN_BASE=missing, SCAN_HEAD=second,
                                   **self.push_env(missing, second)), {self.first, second})

    def test_missing_base_requires_matching_forced_push_event(self):
        second = self.commit('second')
        missing = 'f' * 40
        for before, after, forced, event_name in (
                (missing, second, False, 'push'),
                (missing, second, True, 'pull_request'),
                ('e' * 40, second, True, 'push'),
                (missing, self.first, True, 'push')):
            with self.subTest(before=before, after=after, forced=forced, event_name=event_name):
                env = dict(self.env, **self.push_env(before, after, forced))
                env.update(SCAN_BASE=missing, SCAN_HEAD=second, GITHUB_EVENT_NAME=event_name)
                result = subprocess.run(['bash', str(SCRIPT)], cwd=self.root, env=env, capture_output=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.root / 'scanned').exists())

    def test_unknown_nonzero_base_fails_instead_of_silently_skipping(self):
        result = subprocess.run(['bash', str(SCRIPT)], cwd=self.root,
                                env=dict(self.env, SCAN_BASE='f' * 40), capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse((self.root / 'scanned').exists())


if __name__ == '__main__':
    unittest.main()
