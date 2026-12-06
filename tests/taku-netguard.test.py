#!/usr/bin/env python3
"""Host tests for image/runtime/taku-netguard rules and AOSP netutils_wrapper compliance."""
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SOURCE = (ROOT / 'image/runtime/taku-netguard').read_text(encoding='utf-8')
# Subset of AOSP system/netd/netutils_wrappers/NetUtilsWrapper-1.0.cpp EXPECTED_REGEXPS for iptables.
WRAPPER_ALLOWED = (
    re.compile(r'^/system/bin/ip6?tables -w.* (-A|-C|-D|-F|-I|-N|-X) (oem_.*|nm_.*|qcom_.*)'),
    re.compile(r'^/system/bin/ip6?tables -w .* -j (oem_.*|nm_.*|qcom_.*)'),
)


class TakuNetguardTests(unittest.TestCase):
    def run_netguard(
        self,
        packages_stdout='',
        auto_proxy=False,
        network_proxy=None,
        network_proxy_mode=0o640,
        network_proxy_symlink=False,
        ip6_missing=False,
        ip6_fail=False,
        expect_rc=0,
    ):
        with tempfile.TemporaryDirectory() as tmp:
            base = pathlib.Path(tmp)
            bin_dir = base / 'bin'
            agentos_dir = base / 'agentos'
            bin_dir.mkdir()
            agentos_dir.mkdir()
            log_file = base / 'commands.log'
            if auto_proxy:
                (agentos_dir / 'network-proxy.auto').write_text('', encoding='utf-8')
            if network_proxy_symlink:
                (agentos_dir / 'network-proxy').symlink_to(agentos_dir / 'missing-target')
            elif network_proxy is not None:
                proxy_path = agentos_dir / 'network-proxy'
                proxy_path.write_text(network_proxy, encoding='utf-8')
                proxy_path.chmod(network_proxy_mode)

            cmd_stub = bin_dir / 'cmd'
            cmd_stub.write_text(
                '#!/bin/sh\n'
                'if [ "$1" = package ] && [ "$2" = list ] && [ "$3" = packages ] && [ "$4" = -s ] && [ "$5" = -U ]; then\n'
                '  printf "%s\\n" "$FAKE_PACKAGES"\n'
                '  exit 0\n'
                'fi\n'
                'exit 1\n',
                encoding='utf-8',
            )
            cmd_stub.chmod(0o755)

            for wrapper, real_name in (('iptables-wrapper-1.0', 'iptables'), ('ip6tables-wrapper-1.0', 'ip6tables')):
                if wrapper == 'ip6tables-wrapper-1.0' and ip6_missing:
                    continue
                stub = bin_dir / wrapper
                if wrapper == 'ip6tables-wrapper-1.0' and ip6_fail:
                    stub.write_text('#!/bin/sh\nexit 1\n', encoding='utf-8')
                else:
                    stub.write_text(
                        '#!/bin/sh\n'
                        f'printf "/system/bin/{real_name} %s\\n" "$*" >> "{log_file}"\n'
                        'case " $* " in\n'
                        '  *" -C "*|*" -D "*) exit 1 ;;\n'
                        'esac\n'
                        'exit 0\n',
                        encoding='utf-8',
                    )
                stub.chmod(0o755)

            log_stub = bin_dir / 'log'
            log_stub.write_text('#!/bin/sh\nexit 0\n', encoding='utf-8')
            log_stub.chmod(0o755)

            setprop_stub = bin_dir / 'setprop'
            setprop_stub.write_text(
                f'#!/bin/sh\nprintf "setprop %s\\n" "$*" >> "{log_file}"\n',
                encoding='utf-8',
            )
            setprop_stub.chmod(0o755)

            script = base / 'taku-netguard'
            rewritten = (
                SOURCE.replace('#!/system/bin/sh', '#!/bin/sh', 1)
                .replace('/system/bin/', str(bin_dir) + '/')
                .replace('/data/local/agentos', str(agentos_dir))
                .replace('log -t ', str(log_stub) + ' -t ')
            )
            script.write_text(rewritten, encoding='utf-8')
            script.chmod(0o755)

            result = subprocess.run(
                ['sh', str(script)],
                env={**os.environ, 'FAKE_PACKAGES': packages_stdout},
                capture_output=True,
                text=True,
            )
            self.assertEqual(result.returncode, expect_rc, result.stderr)
            lines = log_file.read_text(encoding='utf-8').splitlines() if log_file.exists() else []
            for line in lines:
                if line.startswith('/system/bin/ip'):
                    self.assertTrue(
                        any(rx.search(line) for rx in WRAPPER_ALLOWED),
                        f'Command rejected by AOSP NetUtilsWrapper-1.0: {line}',
                    )
            return lines

    def test_preinstalled_flclash_guards_port_7890_to_exact_system_uid(self):
        lines = self.run_netguard(
            packages_stdout=(
                'package:org.agentos.agent.evil uid:10999\n'
                'package:org.agentos.agent uid:10120\n'
                'package:com.follow.clash.evil uid:10888\n'
                'package:com.follow.clash uid:10145,110145\n'
            ),
            auto_proxy=True,
        )
        self.assertIn('/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN', lines)
        self.assertIn('/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN', lines)
        self.assertIn('/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 10145 -j RETURN', lines)
        self.assertNotIn('/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 10888 -j RETURN', lines)
        self.assertIn(
            '/system/bin/iptables -w 2 -A oem_taku_proxy -p tcp -m owner --uid-owner 1-4294967294 -j REJECT --reject-with tcp-reset',
            lines,
        )
        self.assertFalse(any('--socket-exists' in l for l in lines))
        self.assertIn('/system/bin/iptables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        self.assertIn('/system/bin/ip6tables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        self.assertIn('setprop sys.taku.netguard_done 1', lines)

    def test_auto_proxy_marker_without_system_flclash_locks_7890_to_root_and_system(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', auto_proxy=True)
        self.assertIn('/system/bin/iptables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        proxy_uid_rules = [l for l in lines if 'oem_taku_proxy' in l and '-j RETURN' in l]
        self.assertEqual(
            proxy_uid_rules,
            [
                '/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN',
                '/system/bin/iptables -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN',
                '/system/bin/ip6tables -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN',
                '/system/bin/ip6tables -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN',
            ],
        )

    def test_non_proxy_build_does_not_block_port_7890_and_cleans_stale_chain(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', auto_proxy=False)
        self.assertFalse(any('-I OUTPUT -o lo -p tcp --sport 7890' in l for l in lines))
        self.assertIn('/system/bin/iptables -w 2 -D OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)
        self.assertIn('/system/bin/iptables -w 2 -X oem_taku_proxy', lines)

    def test_only_broker_loopback_ports_are_guarded(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', auto_proxy=False)
        for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
            for port in (3426, 3428):
                self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --dport {port} -j oem_taku_ai', lines)
                self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --sport {port} -j oem_taku_broker_srv', lines)
        # The removed local model gateway's ports, chains and GID exception must not come back.
        for retired in ('3425', '3427', '3430', 'oem_taku_ai_internal', 'oem_taku_ai_web', '--gid-owner 2950'):
            self.assertFalse(any(retired in line for line in lines), retired)
        self.assertNotIn('org.agentos.agent', SOURCE)

    def test_ipv6_guard_failure_or_absence_fails_closed(self):
        lines_missing = self.run_netguard(ip6_missing=True, expect_rc=1)
        self.assertNotIn('setprop sys.taku.netguard_done 1', lines_missing)
        lines_failed = self.run_netguard(ip6_fail=True, expect_rc=1)
        self.assertNotIn('setprop sys.taku.netguard_done 1', lines_failed)

    def test_manual_loopback_proxy_is_guarded_without_preinstalled_flclash(self):
        for spec, expected_port in (
            ('http://127.0.0.1:8888\n', 8888),
            ('socks5://user:pass@[::1]:1080/path\r\n', 1080),
            ('HTTP://LOCALHOST:9090\n', 9090),
        ):
            with self.subTest(spec=spec.strip()):
                lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', network_proxy=spec)
                for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
                    self.assertIn(
                        f'{tool} -w 2 -I OUTPUT -o lo -p tcp --sport {expected_port} -j oem_taku_proxy',
                        lines,
                    )
                    self.assertIn(f'{tool} -w 2 -A oem_taku_proxy -m owner --uid-owner 0 -j RETURN', lines)
                    self.assertIn(f'{tool} -w 2 -A oem_taku_proxy -m owner --uid-owner 1000 -j RETURN', lines)

    def test_unreadable_or_ambiguous_network_proxy_fails_closed_to_7890(self):
        for kwargs in (
            {'network_proxy': 'http://127.0.0.1:8888\n', 'network_proxy_mode': 0o000},
            {'network_proxy_symlink': True},
            {'network_proxy': 'http://127.0.0.1:badport\n'},
            {'network_proxy': 'not-a-port\n'},
        ):
            with self.subTest(kwargs=kwargs):
                lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', **kwargs)
                self.assertIn('/system/bin/iptables -w 2 -I OUTPUT -o lo -p tcp --sport 7890 -j oem_taku_proxy', lines)

    def test_remote_manual_proxy_does_not_enable_loopback_proxy_guard(self):
        for spec in ('http://10.0.0.2:8080\n', 'http://proxy.example.com:3128\n', ''):
            with self.subTest(spec=spec):
                lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n', network_proxy=spec)
                self.assertFalse(any('-I OUTPUT -o lo -p tcp --sport 8080' in l for l in lines))
                self.assertFalse(any('-I OUTPUT -o lo -p tcp --sport 7890' in l for l in lines))

    def test_loopback_service_listener_identity_for_broker_ports(self):
        lines = self.run_netguard(packages_stdout='package:org.agentos.agent uid:10120\n')
        for tool in ('/system/bin/iptables', '/system/bin/ip6tables'):
            self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --dport 3428 -j oem_taku_ai', lines)
            self.assertIn(
                f'{tool} -w 2 -A oem_taku_broker_srv -p tcp -m owner --uid-owner 1-4294967294 -j REJECT --reject-with tcp-reset',
                lines,
            )
            self.assertIn(f'{tool} -w 2 -A oem_taku_broker_srv -m owner --uid-owner 1000 -j RETURN', lines)
            for port in (3426, 3428):
                self.assertIn(f'{tool} -w 2 -I OUTPUT -o lo -p tcp --sport {port} -j oem_taku_broker_srv', lines)


if __name__ == '__main__':
    unittest.main()
