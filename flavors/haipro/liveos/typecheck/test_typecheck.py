#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run an already built host helper with isolated, synthetic inputs."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


class SemanticCheck(unittest.TestCase):
    def invoke(self, payload):
        with tempfile.TemporaryDirectory() as directory:
            # This disk file must not be visible to the in-memory TypeScript host.
            Path(directory, 'fixture.d.ts').write_text('declare const outsideDisk: number')
            proc = subprocess.run([EXE], cwd=directory, input=payload, capture_output=True, timeout=25, env={})
            self.assertEqual(proc.returncode, 0)
            self.assertEqual(proc.stderr, b'')
            response = json.loads(proc.stdout)
            self.assertEqual(set(response), {'ok', 'errors'})
            for item in response['errors']:
                self.assertLessEqual(set(item), {'code', 'line', 'column', 'member', 'available'})
                self.assertIn(item['code'], [2304, 2339, 2551])
                self.assertGreater(item['line'], 0)
                self.assertGreater(item['column'], 0)
                if 'member' in item:
                    self.assertRegex(item['member'], r'^[a-zA-Z_$][a-zA-Z0-9_$]{0,95}$')
            return response

    def request(self, before='', after='', path='src/example.tsx'):
        return self.invoke(json.dumps(dict(path=path, before=before, after=after)).encode())

    def test_local_parameter(self):
        for kind in ['interface Options { caption: string }', 'type Options = { caption: string }']:
            before = kind + '\nexport function render(a: Options) {return a.caption}'
            for name, code in [('otherValue', 2339), ('captio', 2551)]:
                with self.subTest(kind=kind, name=name):
                    response = self.request(before, before.replace('a.caption', 'a.' + name))
                    self.assertEqual(response, {'ok': True, 'errors': [
                        {'code': code, 'member': name, 'available': ['caption'], 'line': 2, 'column': 46}]})
            self.assertEqual(self.request(before, before.replace('a.caption', 'a.caption.trim()')),
                             {'ok': True, 'errors': []})

    def test_member_hints(self):
        src = 'type P={ready:boolean; onOpen():void; "not a name":number}; declare const x:P|undefined; x?.missing'
        err = self.request(after=src)['errors'][0]
        self.assertEqual(set(err['available']), {'ready', 'onOpen'})
        self.assertNotIn('available', self.request(after='let a=""; a.notThere')['errors'][0])
        text = 'interface P {' + ''.join(f'field{i}:string;' for i in range(48)) + '}; declare const p:P; p.invalid; p.again'
        items = self.request(after=text)['errors']
        self.assertEqual(len(items[0]['available']), 12)
        self.assertNotIn('available',items[1])

    def test_wide_receivers_use_semantics_not_declaration_order(self):
        members = ''.join(f'field{i}: string;' for i in range(60))
        src = ('interface Options {' + members + 'action?: () => void; discard(): void; }\n'
               'function show(data: Options) {\n'
               '  function inner(data: Options) { return data.field44 }\n'
               '  const previous = data.field58; return data.unknown; }')
        err = self.request(after=src)['errors'][0]
        self.assertEqual(err['code'], 2339)
        self.assertIn('action', err['available'])
        self.assertIn('discard', err['available'])
        self.assertIn('field58', err['available'])
        self.assertNotIn('field44', err['available'])
        self.assertEqual(len(err['available']), 12)
        self.assertEqual(self.request(after=src)['errors'][0], err)

    def test_extra_methods_cannot_consume_the_state_slots(self):
        methods = ''.join(f'act{i}():void;' for i in range(32))
        text = f'interface P {{{methods}done:boolean}} declare const x:P; x.missing'
        names = self.request(after=text)['errors'][0]['available']
        self.assertIn('done', names)
        self.assertEqual(len(names), 12)

    def test_jsx_identifier(self):
        base = 'interface P {title:string}\nfunction C(p:P){return <span>{p.title}</span>}'
        changed = base.replace('p.title', 'p.title + unknownBinding')
        self.assertEqual(self.request(base, changed)['errors'][0]['member'], 'unknownBinding')

    def test_utf16_column(self):
        after = 'const a = 1\r\n"🚀"; missingThing()'
        self.assertEqual(self.request(after=after, path='src/math.ts'),
                         {'ok': True, 'errors': [{'code': 2304, 'line': 2, 'column': 7, 'member': 'missingThing'}]})

    def test_baseline_and_multiplicity(self):
        self.assertEqual(self.request('absent()', '\n\nabsent()'), {'ok': True, 'errors': []})
        result = self.request('absent()', 'absent()\nabsent()')
        self.assertEqual(result['errors'], [{'code': 2304, 'member': 'absent', 'line': 2, 'column': 1}])
        self.assertEqual(self.request('absent()', 'other()')['errors'][0]['member'], 'other')

    def test_isolated_host(self):
        text = '/// <reference path="./fixture.d.ts" />\nconst value = outsideDisk'
        self.assertEqual(self.request(after=text)['errors'][0]['member'], 'outsideDisk')

    def test_protocol_failures(self):
        bad = {'ok': False, 'errors': []}
        base = b'{"path":"a.ts","before":"","after":""}'
        for source in [base + base, base[:-1] + b',"after":""}', base[:-1] + b',"flag":false}',
                       b'{"path":"a.ts","after":"x"}', b'{"path":"a.ts","before":null,"after":""}', b'\xff']:
            self.assertEqual(self.invoke(source), bad)
        for path in ['../source.ts', '/test.ts', 'src\\test.ts', 'src/unknown.js', 'file://input.tsx']:
            self.assertEqual(self.request(path=path), bad)
        self.assertEqual(self.request(after=' ' * (512 * 1024 + 1)), bad)
        self.assertEqual(self.request(after='const broken ='), bad)
        self.assertEqual(self.request(after=';\n'.join('void missing' + str(i) for i in range(65))), bad)

    def test_no_source_echo(self):
        result = self.request(after='const marker = "do-not-echo"; void 缺失名称')
        self.assertTrue(result['ok'])
        self.assertEqual(len(result['errors']), 1)
        self.assertNotIn('member', result['errors'][0])
        self.assertNotIn('do-not-echo', json.dumps(result))


if __name__ == '__main__':
    EXE = Path(sys.argv.pop(1)).resolve(strict=True)
    unittest.main()
