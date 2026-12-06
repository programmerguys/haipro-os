#!/usr/bin/env python3
"""Static contract checks for enforcing Taku SELinux policies (Android 17 / API 37)."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SEPOLICY_DIR = ROOT / 'image/sepolicy'


class SepolicyContractTests(unittest.TestCase):
    def read_te(self, name):
        return (SEPOLICY_DIR / name).read_text(encoding='utf-8')

    def test_no_permissive_or_su_domains_in_sepolicy_or_init_rc(self):
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            text = path.read_text(encoding='utf-8')
            self.assertNotRegex(text, r'(?m)^\s*permissive\b', path.name)
            self.assertNotIn('u:r:su:s0', text, path.name)
        text = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        self.assertNotIn('u:r:su:s0', text)

    def test_android17_platform_apps_use_platform_app_all(self):
        """Android 17 splits targetSdk<=36 platform-signed apps into platform_app_36."""
        bare_platform_app = re.compile(r'\bplatform_app\b')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            lines = [line.split('#', 1)[0] for line in path.read_text(encoding='utf-8').splitlines()]
            for index, line in enumerate(lines, 1):
                self.assertIsNone(
                    bare_platform_app.search(line),
                    f'{path.name}:{index} uses bare platform_app instead of platform_app_all (misses platform_app_36)',
                )
        self.assertIn('allow platform_app_all taku_broker:unix_stream_socket connectto;', self.read_te('platform_app.te'))
        broker = self.read_te('taku_broker.te')
        self.assertIn('platform_app_all', broker)
        self.assertIn('mlstrustedsubject', broker)
        display = self.read_te('taku_display.te')
        self.assertIn('platform_app_all', display)
        self.assertIn('mlstrustedsubject', display)
        self.assertIn('mlstrustedobject', self.read_te('file.te'))

    def test_filesystem_socket_and_netguard_rules_present(self):
        self.assertIn('sock_file', self.read_te('taku_broker.te'))
        self.assertIn('sock_file', self.read_te('taku_display.te'))
        self.assertIn('sock_file', self.read_te('taku_system_app.te'))
        broker = self.read_te('taku_broker.te')
        self.assertIn('allow taku_broker taku_system_app:unix_stream_socket connectto;', broker)
        self.assertIn('allow taku_broker self:unix_stream_socket { create_stream_socket_perms connectto };', broker)
        netguard = self.read_te('taku_netguard.te')
        self.assertIn('allow taku_netguard taku_data_file:dir search;', netguard)
        self.assertIn('allow taku_netguard taku_data_file:file { getattr open read };', netguard)
        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        self.assertRegex(runtime_rc, r'service taku_netguard\b[\s\S]*?\bgroup root system shell\b')
        self.assertRegex(runtime_rc, r'service taku_broker\b[\s\S]*?\bgroup system shell inet input graphics\b')
        self.assertRegex(runtime_rc, r'service taku_display\b[\s\S]*?\bgroup system shell inet input graphics\b')

    def test_generic_system_app_and_untrusted_app_have_no_broker_or_data_access(self):
        """C2 (P1-5b) & C3 (P1-6): scope system_app to taku_system_app and block untrusted_app_all."""
        self.assertFalse((SEPOLICY_DIR / 'system_app.te').exists(), 'generic system_app.te must be removed')
        seapp = (SEPOLICY_DIR / 'seapp_contexts').read_text(encoding='utf-8')
        self.assertRegex(
            seapp,
            r'user=system\s+seinfo=platform\s+isPrivApp=true\s+name=org\.agentos\.assistant\s+domain=taku_system_app\s+type=system_app_data_file',
        )
        bare_system_app = re.compile(r'\bsystem_app\b')
        untrusted_rx = re.compile(r'\buntrusted_app(?:_all)?\b')
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            lines = [line.split('#', 1)[0] for line in path.read_text(encoding='utf-8').splitlines()]
            for index, line in enumerate(lines, 1):
                if line.lstrip().startswith('neverallow'):
                    continue
                self.assertIsNone(
                    bare_system_app.search(line),
                    f'{path.name}:{index} grants rules to generic system_app instead of taku_system_app',
                )
                self.assertIsNone(
                    untrusted_rx.search(line),
                    f'{path.name}:{index} must not grant direct broker/data rules to untrusted_app',
                )

    def test_runtime_secret_isolation_and_agent_worker_domain(self):
        """C1 (P1-5a): isolate plaintext secrets in taku_secret_file and Codex in taku_agent_worker."""
        file_te = self.read_te('file.te')
        self.assertRegex(file_te, r'(?m)^type taku_secret_file\b')
        self.assertNotIn('mlstrustedobject', [l for l in file_te.splitlines() if 'taku_secret_file' in l][0])
        self.assertRegex(file_te, r'(?m)^type taku_codex_exec\b')

        fc = (SEPOLICY_DIR / 'file_contexts').read_text(encoding='utf-8')
        for secret_dir in (
            r'/data/local/agentos/acp(/.*)?',
            r'/data/local/agentos/magpie(/.*)?',
            r'/data/local/agentos/ai/credentials(/.*)?',
            r'/data/local/agentos/private(/.*)?',
        ):
            self.assertRegex(fc, re.escape(secret_dir) + r'\s+u:object_r:taku_secret_file:s0')
        for codex_bin in ('codex', 'codex-aarch64-unknown-linux-musl', 'codex-code-mode-host'):
            self.assertRegex(
                fc,
                r'/\(system_ext\|system/system_ext\)/bin/' + re.escape(codex_bin) + r'\s+u:object_r:taku_codex_exec:s0',
            )

        worker = self.read_te('taku_agent_worker.te')
        self.assertIn('domain_auto_trans(taku_broker, taku_codex_exec, taku_agent_worker)', worker)
        self.assertIn('neverallow { taku_agent_worker taku_system_app } taku_secret_file:', worker)
        self.assertIn('neverallow taku_agent_worker taku_system_app:unix_stream_socket connectto;', worker)
        # No allow rule outside the broker policy may reference taku_secret_file.
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            if path.name in ('file.te', 'taku_broker.te'):
                continue
            for index, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
                line = raw.split('#', 1)[0].strip()
                if line.startswith('neverallow'):
                    continue
                self.assertNotIn(
                    'taku_secret_file',
                    line,
                    f'{path.name}:{index} must not allow taku_secret_file outside taku_broker',
                )
        # Broker must transition (not execute_no_trans) Codex binaries.
        broker = self.read_te('taku_broker.te')
        self.assertNotIn('taku_codex_exec', broker)
        self.assertIn('r_dir_file(taku_broker, taku_agent_worker)', broker)
        self.assertIn('allow taku_broker taku_agent_worker:process', broker)
        self.assertIn('allow taku_broker taku_secret_file:dir create_dir_perms;', broker)

        runtime_rc = (ROOT / 'image/runtime/taku-runtime.rc').read_text(encoding='utf-8')
        restore_idx = runtime_rc.index('restorecon_recursive /data/local/agentos')
        for d in ('/data/local/agentos/acp', '/data/local/agentos/ai/credentials', '/data/local/agentos/private'):
            self.assertIn(f'mkdir {d} 0700 system system', runtime_rc[:restore_idx])

        # P1-4: ADB shell direct display access while locked out of secrets and token socket.
        display = self.read_te('taku_display.te')
        self.assertIn('allow shell taku_data_file:dir create_dir_perms;', display)
        self.assertIn('allow shell taku_data_file:{ file lnk_file sock_file } create_file_perms;', display)
        self.assertIn('allow { taku_broker taku_agent_worker taku_system_app } shell:unix_stream_socket connectto;', display)
        self.assertIn('neverallow shell taku_secret_file:', worker)
        self.assertIn('neverallow shell taku_system_app:unix_stream_socket connectto;', worker)
        for line in (
            'mkdir /data/local/agentos 0750 system shell',
            'mkdir /data/local/agentos/virtual-display 0770 system shell',
            'mkdir /data/local/agentos/runtime 0750 system shell',
            'mkdir /data/local/agentos/runtime/sockets 0770 system shell',
            'chmod 3770 /data/local/agentos/runtime/sockets',
            'chmod 0640 /data/local/agentos/network-proxy',
        ):
            self.assertIn(line, runtime_rc[:restore_idx])
        display_host = (ROOT / 'system/display/src/org/agentos/lab/VirtualDisplayHost.java').read_text(encoding='utf-8')
        self.assertIn('exec - root shell -- /system_ext/bin/taku-display-migrate', runtime_rc[restore_idx:])
        self.assertNotRegex(runtime_rc, r'(?:chmod|chown)[^\n]*virtual-display/[^\n]*\.lock')
        migration = self.read_te('taku_display_migrate.te')
        self.assertNotIn('dac_override', migration)
        self.assertIn('shareWithShell(DIR, 03770, 03770, 0700);', display_host)
        self.assertIn('OsConstants.O_NOFOLLOW', display_host)
        self.assertIn('Os.fchmod(hostLock, 0660)', display_host)
        self.assertNotIn('OsConstants.O_TRUNC', display_host)
        self.assertNotIn('shareWithShell(DIR, 0770,', display_host)

        # agy (Antigravity CLI ACP) is the only model runtime. The Broker starts it as its own child,
        # so it runs in taku_broker (net_domain, system UID) and keeps its Google sign-in in the
        # broker-only /data/local/agentos/acp tree, never in worker/app-readable taku_data_file.
        self.assertIn('net_domain(taku_broker)', broker)
        self.assertIn('allow taku_broker { zygote_exec shell_exec toolbox_exec system_file taku_runtime_exec }:file', broker)
        policy = (ROOT / 'system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java').read_text(encoding='utf-8')
        self.assertIn('"/system_ext/bin/agy"', policy)
        self.assertIn('"/data/local/agentos/acp/home"', policy)
        self.assertNotRegex(fc, r'(?m)^/\(system_ext\|system/system_ext\)/bin/agy\s')

    def test_retired_local_model_gateway_is_absent(self):
        """The local model gateway (and its taku_magpie domain) is gone; only agy remains."""
        retired = 'magpie'
        self.assertFalse((SEPOLICY_DIR / 'taku_magpie.te').exists())
        self.assertFalse((ROOT / 'adapters/magpie-runtime').exists())
        for path in sorted(SEPOLICY_DIR.glob('*.te')):
            self.assertNotIn(retired, path.read_text(encoding='utf-8').lower(), path.name)
        for rel in ('Android.bp', 'image/taku-core.mk', 'image/runtime/taku-runtime.rc',
                    'image/runtime/taku-netguard', 'image/runtime-assets.lock.json'):
            text = (ROOT / rel).read_text(encoding='utf-8').lower()
            if rel == 'image/runtime-assets.lock.json':
                # The released TakuAgent APK records its own source inputs; only the asset list matters.
                import json
                text = json.dumps([a['path'] for a in json.loads(text)['assets']])
            self.assertNotIn(retired, text, rel)
        # Upgraded phones may still hold the gateway's provider keys and an old agy profile:
        # file_contexts keeps that tree secret and broker-setup purges it once.
        fc_lines = [l for l in (SEPOLICY_DIR / 'file_contexts').read_text(encoding='utf-8').splitlines() if retired in l]
        self.assertEqual(fc_lines, ['/data/local/agentos/magpie(/.*)?                                     u:object_r:taku_secret_file:s0'])
        start = (ROOT / 'image/runtime/start').read_text(encoding='utf-8')
        setup = start[start.index('    broker-setup)'):start.index('    display)')]
        self.assertIn('rm -rf /data/local/agentos/magpie\n', setup)

if __name__ == '__main__':
    unittest.main()
