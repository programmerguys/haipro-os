"""Offline unit tests for pixel_live provider routing and incremental region validation."""
import io
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import pixel_live  # noqa: E402


class DeepSeekConfigTests(unittest.TestCase):
    def test_prefers_direct_env_when_no_port_forced(self):
        transport, key, port, detail = pixel_live.read_deepseek_config(
            False, None, False, env={'DEEPSEEK_API_KEY': 'ds-test'}, gateway_probe=lambda _p: True
        )
        self.assertEqual((transport, key, port), ('direct', 'ds-test', None))
        self.assertIn('DEEPSEEK_API_KEY', detail)
        self.assertNotIn('ds-test', detail)

    def test_uses_gateway_env_when_port_listening(self):
        transport, key, port, detail = pixel_live.read_deepseek_config(
            False, None, False, env={'MAGPIE_API_KEY': 'gw-test'}, gateway_probe=lambda p: p == 13445
        )
        self.assertEqual((transport, key, port), ('gateway', 'gw-test', 13445))
        self.assertIn('MAGPIE_API_KEY', detail)
        self.assertNotIn('gw-test', detail)

    def test_reports_listening_gateway_missing_key(self):
        transport, key, port, detail = pixel_live.read_deepseek_config(
            False, None, False, env={}, gateway_probe=lambda p: p == 13445
        )
        self.assertEqual((transport, key, port), (None, None, 13445))
        self.assertIn('listening', detail)
        self.assertIn('MAGPIE_API_KEY', detail)

    def test_explicit_flash_port_requires_gateway_key(self):
        transport, key, port, detail = pixel_live.read_deepseek_config(
            False, 13445, False, env={'DEEPSEEK_API_KEY': 'ds-only'}, gateway_probe=lambda _p: True
        )
        self.assertEqual((transport, key, port), (None, None, 13445))
        self.assertIn('DEEPSEEK_GATEWAY_KEY', detail)

    def test_stdin_direct_and_gateway(self):
        with patch.object(sys, 'stdin', io.StringIO('stdin-key\n')):
            with patch.object(sys.stdin, 'isatty', return_value=False):
                self.assertEqual(
                    pixel_live.read_deepseek_config(True, None, True, gateway_probe=lambda _p: False)[:3],
                    ('direct', 'stdin-key', None),
                )
        with patch.object(sys, 'stdin', io.StringIO('gw-stdin\n')):
            with patch.object(sys.stdin, 'isatty', return_value=False):
                self.assertEqual(
                    pixel_live.read_deepseek_config(True, 13445, False, gateway_probe=lambda p: p == 13445)[:3],
                    ('gateway', 'gw-stdin', 13445),
                )


class RuntimeResolutionTests(unittest.TestCase):
    def test_auto_mode_prefers_deepseek_and_skips_codex_quota_when_missing(self):
        ds_ready = ('direct', 'k', None, 'env:DEEPSEEK_API_KEY')
        ds_missing = (None, None, 13445, 'missing key')
        codex_calls = []

        def codex_ok():
            codex_calls.append(1)
            return {'ready': True, 'type': 'chatgpt', 'planType': 'promax'}

        self.assertEqual(pixel_live.resolve_runtime('auto', 'auto', ds_ready, codex_ok)[:2], ('live', 'deepseek'))
        self.assertEqual(codex_calls, [])

        self.assertEqual(pixel_live.resolve_runtime('auto', 'auto', ds_missing, codex_ok)[:2], ('replay', None))
        self.assertEqual(codex_calls, [])

    def test_live_auto_falls_back_to_codex_when_deepseek_missing(self):
        ds_missing = (None, None, 13445, 'missing key')
        mode, provider, reason = pixel_live.resolve_runtime(
            'live', 'auto', ds_missing, lambda: {'ready': True, 'type': 'chatgpt', 'planType': 'promax'}
        )
        self.assertEqual((mode, provider), ('live', 'codex'))
        self.assertIn('codex app-server', reason)

    def test_explicit_providers_never_silently_reroute(self):
        ds_missing = (None, None, 13445, 'missing key')
        with self.assertRaisesRegex(ValueError, 'DeepSeek provider unavailable'):
            pixel_live.resolve_runtime('live', 'deepseek', ds_missing, lambda: {'ready': True})
        with self.assertRaisesRegex(ValueError, 'Codex app-server'):
            pixel_live.resolve_runtime('auto', 'codex', ds_missing, lambda: {'ready': False})


class StreamTransportTests(unittest.TestCase):
    def test_gateway_uses_loopback_v1_chat_and_model_alias(self):
        seen = {}

        class FakeResp:
            status = 200

            def __iter__(self):
                yield b'data: {"model":"deepseek-flash","choices":[{"delta":{"content":"a: <Text>1</Text>\\n"}}]}\n'
                yield b'data: [DONE]\n'

            def read(self, _n=-1):
                return b''

        class FakeConn:
            def __init__(self, host, port=None, timeout=None):
                seen['host'] = host
                seen['port'] = port

            def request(self, method, path, body, headers):
                seen['method'] = method
                seen['path'] = path
                seen['body'] = json.loads(body)
                seen['auth'] = headers.get('Authorization')

            def getresponse(self):
                return FakeResp()

            def close(self):
                seen['closed'] = True

        partials = []
        with patch.object(pixel_live.http.client, 'HTTPConnection', FakeConn):
            out = pixel_live.stream_deepseek_chat('gw-secret', [{'role': 'user', 'content': 'hi'}], partials.append, tunnel_port=13445)
        self.assertEqual((seen['host'], seen['port'], seen['path']), ('127.0.0.1', 13445, '/v1/chat/completions'))
        self.assertEqual(seen['body']['model'], 'deepseek/deepseek-flash')
        self.assertEqual(seen['auth'], 'Bearer gw-secret')
        self.assertTrue(seen['closed'])
        self.assertEqual(out, 'a: <Text>1</Text>\n')
        self.assertEqual(partials, ['a: <Text>1</Text>\n'])

    def test_rejects_unexpected_response_model(self):
        class BadResp:
            status = 200

            def __iter__(self):
                yield b'data: {"model":"other-model","choices":[{"delta":{"content":"x"}}]}\n'

        class FakeConn:
            def __init__(self, *_a, **_kw):
                pass

            def request(self, *_a, **_kw):
                pass

            def getresponse(self):
                return BadResp()

            def close(self):
                pass

        with patch.object(pixel_live.http.client, 'HTTPSConnection', FakeConn):
            with self.assertRaisesRegex(RuntimeError, 'Unexpected provider response model'):
                pixel_live.stream_deepseek_chat('k', [], lambda _p: None)


class RegionHelpersTests(unittest.TestCase):
    def test_split_defers_next_and_followup_preserves_control(self):
        src = (
            'input: <View><Text>盈亏 {(100 - ui.p) * 10} 元</Text><Scrub label="回补价" min={90} max={110} step={1} value={ui.p} onChange={ui.setP} /></View>\n'
            'intro: <Text>说明</Text>\n'
            'q: <Next label="为什么会亏损？" />\n'
        )
        final_src, final_mod = pixel_live.compile_validated_regions(
            src, 1, {}, 100, lambda s, _start: s.encode('utf-8')
        )
        self.assertEqual(pixel_live.split_incremental_batches(final_src), (['input', 'intro'], ['q']))
        self.assertEqual(set(final_mod), {'input', 'intro', 'q'})

        follow = (
            'input: <View><Text>改动被忽略</Text><Scrub label="回补价" min={90} max={110} step={1} value={ui.p} onChange={ui.setP} /></View>\n'
            'intro: <Text>新解释</Text>\n'
            'q: <Next label="涨到多少翻倍？" />\n'
        )
        f_src, _ = pixel_live.compile_validated_regions(
            follow, 2, final_src, 100, lambda s, _start: s.encode('utf-8')
        )
        self.assertNotIn('input', f_src)
        self.assertEqual(set(f_src), {'intro', 'q'})


if __name__ == '__main__':
    unittest.main()
