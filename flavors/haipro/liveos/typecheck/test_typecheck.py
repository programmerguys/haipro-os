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
            if 'effectCalls' in response:
                self.assertTrue(response['probeReady'] and response['callbackVerified'])
                self.assertEqual(response['errors'], [])
                paths = response['effectCalls']
                self.assertTrue(1 <= len(paths) <= 8)
                self.assertEqual(len(paths), len(set(paths)))
                for item in paths:
                    self.assertTrue(1 <= len(item.split('.')) <= 4)
                    for segment in item.split('.'):
                        self.assertRegex(segment, r'^[a-zA-Z_$][a-zA-Z0-9_$]{0,47}$')
                        self.assertFalse(segment.startswith('__'))
                        self.assertNotIn(segment, ('constructor', 'prototype', 'globalThis', 'eval'))
            if 'targets' in response:
                self.assertLessEqual(len(proc.stdout), 32768)
                self.assertEqual(set(response), {'ok', 'errors', 'targets'})
                self.assertTrue(response['ok'])
                self.assertEqual(response['errors'], [])
                self.assertLessEqual(len(response['targets']), 24)
                request = json.loads(payload)
                for row in response['targets']:
                    self.assertEqual(set(row) - {'cues', 'bindings'}, {'id', 'event', 'start', 'end'})
                    if 'bindings' in row:
                        self.assertTrue(2 <= len(row['bindings']) <= 6)
                        for binding in row['bindings']:
                            self.assertEqual(set(binding), {'prop','expr'})
                            self.assertLessEqual(len(binding['prop']),32)
                            self.assertLessEqual(len(binding['expr']),96)
                            self.assertRegex(binding['expr'],r'^[A-Za-z_$][A-Za-z0-9_$]{0,47}(\.[A-Za-z_$][A-Za-z0-9_$]{0,47}){0,3}$')
                    if 'cues' in row:
                        self.assertIsInstance(row['cues'], list)
                        self.assertTrue(1 <= len(row['cues']) <= 4)
                        self.assertEqual(len(row['cues']), len(set(row['cues'])))
                        for cue in row['cues']:
                            self.assertRegex(cue, r'^[a-zA-Z][a-zA-Z_-]{1,39}$')
                    self.assertIn(row['id'], request['targets'])
                    self.assertRegex(row['event'], r'^on[A-Z][A-Za-z0-9_]{0,45}$')
                    self.assertTrue(0 <= row['start'] < row['end'] <= len(request['before'].encode('utf-16-le'))//2)
                    self.assertLessEqual(row['end']-row['start'], 2600)
            elif 'callbackVerified' in response:
                self.assertIs(response['callbackVerified'], True)
                self.assertIn('callbackSpan', json.loads(payload))
            else:
                self.assertEqual(set(response), {'ok', 'errors'})
            for item in response['errors']:
                self.assertLessEqual(set(item), {'code', 'line', 'column', 'member', 'available', 'usageLines', 'callback', 'readBindings'})
                if 'readBindings' in item:
                    self.assertIs(item, response['errors'][0])
                    self.assertTrue(1 <= len(item['readBindings']) <= 2)
                    for binding in item['readBindings']:
                        self.assertEqual(set(binding), {'line', 'name', 'members'})
                        self.assertIn(binding['line'], item['usageLines'])
                        self.assertIsInstance(binding['members'], list)
                        self.assertLessEqual(len(binding['members']), 8)
                        self.assertEqual(len(set(binding['members'])), len(binding['members']))
                        for name in [binding['name'], *binding['members']]:
                            self.assertRegex(name, r'^[A-Za-z_$][A-Za-z0-9_$]{0,47}$')
                            self.assertFalse(name.startswith('__'))
                if 'usageLines' in item:
                    lines = item['usageLines']
                    self.assertTrue(all(type(n) is int and n > 0 for n in lines))
                    self.assertEqual(len(set(lines)), len(lines))
                    self.assertTrue(1 <= len(lines) <= 10)
                self.assertIn(item['code'], [2304, 2339, 2551, 2552, 2448, 7022, 90001])
                self.assertGreater(item['line'], 0)
                self.assertGreater(item['column'], 0)
                if 'member' in item:
                    self.assertRegex(item['member'], r'^[a-zA-Z_$][a-zA-Z0-9_$]{0,95}$')
            return response

    def request(self, before='', after='', path='src/example.tsx'):
        return self.invoke(json.dumps(dict(path=path, before=before, after=after)).encode())

    def locate(self, text, ids, **extra):
        data = dict(path='src/Panel.tsx', before=text, after=text, targets=ids)
        data.update(extra)
        return self.invoke(json.dumps(data).encode())

    def binding_target(self, surroundings):
        text = 'function render(m:any){' + surroundings.replace('@@', '<Tile testID="flag" onTap={()=>go()} />') + '}'
        return self.locate(text,['flag'])['targets'][0].get('bindings')

    def test_controlled_bindings_keep_order_and_closest_pair(self):
        near = '<Choice onSelect={m.actions.pick} ref={widget} selected={m.state.item} color={other}/>'
        far = '<Switch checked={oldFlag} onValueChange={setOldFlag}/>'
        room = ' '*300
        pair = [{'prop':'onSelect','expr':'m.actions.pick'}, {'prop':'ref','expr':'widget'},
                {'prop':'selected','expr':'m.state.item'}]
        for text in ['return <>'+far+room+'@@'+near+'</>', 'return <>'+near+'@@'+room+far+'</>',
                     'const a = @@; const b = '+near+';']:
            self.assertEqual(self.binding_target(text),pair)
        self.assertEqual(self.binding_target('return <>@@'+far+'</>'),
                         [{'prop':'checked','expr':'oldFlag'}, {'prop':'onValueChange','expr':'setOldFlag'}])
        self.assertEqual(self.binding_target('return <>@@<Box text={doc.body} onChangeBody={doc.write}/></>'),
                         [{'prop':'text','expr':'doc.body'}, {'prop':'onChangeBody','expr':'doc.write'}])

    def test_controlled_bindings_never_cross_scope_or_distance(self):
        other = '<Choice onChange={assign} value={old}/>'
        for code in ['const action=@@; function nested(){return '+other+'}',
                     'const action=@@; const nested=()=>'+other+';',
                     'const action=@@; if(flag){const other='+other+';}',
                     'if (flag){const action=@@;} const nested='+other+';',
                     'return <>@@'+(' '*1801)+other+'</>']:
            self.assertIsNone(self.binding_target(code))
        self.assertNotIn('bindings', self.locate(
            'const view=<><Tile testID="flag" onTap={()=>go()}/>'+other+'</>', ['flag'])['targets'][0])

    def test_controlled_bindings_exclude_uncertain_values_and_unpaired_tags(self):
        for attrs in ['value={x}', 'selected={x} onClick={fn}', 'onChange={fn}',
                      'value={x} onChange={fn} {...extra}', 'text={x} text={y} onSelect={fn}',
                      'value={x} onChange={fn} onChange={other}', 'value={x} onChange={v=>save(v)}',
                      'text={x} onChange={optional?.write}', 'value={x} onChange={writer.bind(ctx)}',
                      'value={x} onChange={cb} ref={el=>bind(el)}',
                      'ref={box} value={x} text={txt} selected={ok} checked={yes} onSelect={fn} onChange={foo}']:
            self.assertIsNone(self.binding_target('return <>@@<Box '+attrs+'/></>'), attrs)
        for value in ['"literal"', '{"string"}', '{`value`}', '{foo()}', '{obj[x]}', '{x.y.z.a.b}',
                      '{x.prototype.name}', '{a.__proto__}', '{a.constructor}', '{false}', '{undefined}',
                      '{this.x}', '{a /* note */.b}', '{a'+('a'*48)+'}', '{x ? a : b}']:
            self.assertIsNone(self.binding_target('return <>@@<Box value='+value+' onChange={writer}/></>'),value)
        self.assertIsNone(self.binding_target('return <>@@<One value={x}/><Two onChange={set}/></>'))

    def test_target_static_visual_cues(self):
        source = ('const view=<><Tile testID="panel" onActivate={()=>go()} onClose={()=>hide()}>'
                  '<Glyph name="compass" size={18}/><Badge icon="top-left"></Badge>'
                  '<Glyph name="compass"/><Mark iconName="Light_blue"/>'
                  '<Mark name="moon"/><Glyph name="overflow"/></Tile>'
                  '<Tile testID="other" onActivate={()=>alt()}><Glyph icon="flower"/></Tile></>')
        rows = self.locate(source,['panel','other'])['targets']
        for row in rows[:2]:
            self.assertEqual(row['cues'], ['compass','top-left','Light_blue','moon'])
        self.assertEqual(rows[2]['cues'], ['flower'])

    def test_target_cues_do_not_cross_control_or_content_boundaries(self):
        source = ('const view=<><Glyph icon="before"/><Tile testID="panel" name="parent" onTap={()=>go()}>'
                  'text <Text name="content">secret</Text><Text iconName="label"/>'
                  '<Mark accessibilityLabel="private"/>{/* <Glyph icon="comment"/> */}'
                  '<Box><Glyph icon="descendant"/></Box>{flag && <Glyph icon="conditional"/>}'
                  '<Mark name="nested" testID="child" /><Box testID="inner" onTap={()=>use()}>'
                  '<Glyph name="independent"/></Box><Glyph name="interactive" onPress={work}/>'
                  '</Tile><Glyph name="after"/></>')
        rows = self.locate(source,['panel','inner'])['targets']
        self.assertNotIn('cues', rows[0])
        self.assertEqual(rows[1]['cues'], ['independent'])

    def test_target_cues_ignore_overrides_and_dynamic_values(self):
        for attrs in ['name="guess" {...props}', '{...props} icon="early"', 'name="one" name="two"',
                      'name={state}', 'iconName={"literal"}', 'icon={`literal`}',
                      'name={"a"+"b"}', 'icon={ok ? "true" : "false"}', 'name="ab" size={options.size}',
                      'name="active" onTap={()=>tap()}', 'name="xx" testID={id}', 'iconName="xx" icon={other}',
                      'name="x"', 'icon="1ok"', 'name="p1"', 'name="a b"', 'iconName="a&#45;b"',
                      'name="' + 'a'*41 + '"']:
            with self.subTest(attrs=attrs):
                source = ('const v=<Tile testID="panel" onTap={()=>go()}>'
                          '<Glyph '+attrs+'/><Badge icon="plain"/></Tile>')
                self.assertEqual(self.locate(source,['panel'])['targets'][0]['cues'], ['plain'])

    def test_target_body_utf16_and_event_identity(self):
        text = ('const label="🚴";\r\nconst panel=<Tile onTap={() => /* note */ open("🚲")}'
                ' testID="card-title" style={style} onChange={()=>{\r\n refresh();\r\n}} />;'
                "const other=<Row testID='next-item' onClick={() => (done())}></Row>")
        items = self.locate(text, ['card-title','next-item','absent'])['targets']
        recovered = [(row['id'], row['event'],text.encode('utf-16-le')[
            2*row['start']:2*row['end']].decode('utf-16-le')) for row in items]
        self.assertEqual(recovered, [('card-title','onTap','open("🚲")'),
                                     ('card-title','onChange','{\r\n refresh();\r\n}'),
                                     ('next-item','onClick','(done())')])

    def test_target_rejects_ambiguous_or_dynamic_tags(self):
        ok = '<Widget testID="sound" onToggle={()=>apply()}/>'
        for alias in ['const key="sound";', 'const key=(function(){return "sound"})();', 'const key=`sound`;']:
            view = 'const view=<>{flag && '+ok+'}<Other testID={key} onToggle={()=>other()}/></>;'
            for text in [alias + view, view + alias]:
                self.assertEqual(self.locate(text,['sound'])['targets'],[])
        for attrs in ['testID={key}', 'testID={"sound"}', 'testID={`sound`}',
                      'testID="sound" testID="another"', 'testID="other" testID="sound"',
                      'testID="sound" {...attrs}', '{...p} testID="sound"',
                      'testID="sound" onToggle={alternative}']:
            text = 'const x=<Widget ' + attrs + ' onToggle={()=>apply()}/>;'
            self.assertEqual(self.locate(text,['sound'])['targets'],[])
        for other in ['testID="sound"', 'testID="sound" {...more}', 'testID={"sound"}',
                      'testID={`sound`}', 'testID={flag ? "sound" : "other"}',
                      'testID="s&#111;und"', '{...{testID:"sound"}}']:
            text = 'const v=<>' + ok + '<View '+other+'/></>;'
            self.assertEqual(self.locate(text,['sound'])['targets'],[])
        text = 'const literal=\'' + ok + '\'; // ' + ok + '\n/* '+ok+' */'
        self.assertEqual(self.locate(text,['sound'])['targets'],[])

    def test_target_rejects_non_direct_handlers_and_excess(self):
        for expr in ['clicked', 'obj.clicked', '(e)=>use(e)', 'async ()=>{}',
                     '() => this.ok()', '()=>arguments[0]', '()=>super.run()',
                     'function(){}', 'enabled ? ()=>open() : backup', 'wrap(()=>run())',
                     '()=>{'+(' '*2600)+'}', '(()=>{}) as any']:
            source = 'const view=<Tile testID="row" onTap={'+expr+'}/>;'
            self.assertEqual(self.locate(source,['row'])['targets'],[],expr)
        for name in ['press', 'ontap', 'on', 'on-Hit', 'onTap.more', 'on'+('Z'*47)]:
            source = 'const view=<Tile testID="row" '+name+'={()=>go()}/>;'
            self.assertFalse(self.locate(source,['row']).get('targets'),name)
        text = 'const v=<Box testID="row" '+''.join(f'onA{i}={{()=>{i}}} ' for i in range(25))+'/>;'
        self.assertEqual(self.locate(text,['row']),{'ok':False,'errors':[]})

    def test_nested_targets_have_independent_offsets(self):
        nested = '<Inner testID="inner" onPlay={()=>play("🌌")}/>'
        text = 'const row=<Outer testID="outer" onMake={() => '+nested+'}/>'
        result = self.locate(text,['outer','inner'])
        recovered = [text.encode('utf-16-le')[r['start']*2:r['end']*2].decode('utf-16-le')
                     for r in result['targets']]
        self.assertEqual(recovered, [nested, 'play("🌌")'])

    def test_target_protocol(self):
        text = 'const view=<Tile testID="row" onTap={()=>go()}/>;'
        bad = {'ok':False,'errors':[]}
        for ids in [None, [], 'row', ['row','row'], ['bad4'], ['a'], ['x'*49],
                    ['_abc'], ['a.b'], [False], [{}], ['row'+chr(i+65) for i in range(13)]]:
            self.assertEqual(self.locate(text,ids),bad,ids)
        for extra in [dict(path='src/f.ts'),dict(after=text+' '),dict(callbackSpan='1:2'),dict(mode='test')]:
            self.assertEqual(self.locate(text,['row'],**extra),bad)
        self.assertEqual(self.locate('const a=<View',['row']),bad)
        self.assertEqual(self.invoke(b'{"path":"x.tsx","before":"","after":"","targets":["abc"],"targets":["xyz"]}'),bad)
        self.assertNotIn('targets',self.request(text,text))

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

    def test_usage_lines_follow_the_binding_and_exclude_the_new_body(self):
        source = [
            'interface Job { publish(n:number):void; cancel():void }',
            'function unrelated(p:Job) { p.publish(555); }',
            'function render(p: Job) {',
            '  const holder = { current: 4 };',
            '  const previous = () => {',
            '    p.publish(777);',
            '    return holder.current;',
            '  };',
            '  const wrong = (p:Job) => p.publish(0);',
            '  const another = () => p.cancel();',
            '  const deep = () => () => p.publish(111);',
            '  const tip = "🌅";',
            '  const handler = () => { return 0; };',
            '  const following = () => {',
            '    p.publish(222);',
            '  };',
            '  return handler;',
            '}']
        before = '\r\n'.join(source)
        after = before.replace('return 0;', '\r\n    const holder = p.missing;\r\n    p.publish(holder);\r\n  ')
        result = self.request(before, after)
        self.assertTrue(result['ok'])
        lines = result['errors'][0]['usageLines']
        # The following call has moved down three lines in the candidate.
        self.assertEqual(set(lines[:2]), {6, 18})
        self.assertEqual(lines[2:], [7])  # Never repeat the outer initializer.
        self.assertNotIn('publish(777)', json.dumps(result))

    def read_error(self, lines):
        before = '\r\n'.join(['function view(bus:{notify(n:any):void}, holder:any) {',
                              '  const ref = holder;',
                              '  const sibling = () => {', *lines, '  };',
                              '  const change = () => { return 0; };', '}'])
        after = before.replace('return 0;', 'const ref = bus.absent; bus.notify(ref);')
        return self.request(before, after)['errors'][0]

    def test_read_members_follow_only_local_accesses(self):
        issue = self.read_error([
            '    const sample = ref.active ? ref.item : null;',
            '    sample?.left; sample.left; sample.right;',
            '    { const sample = ref; sample.notMine; }',
            '    const foreign = () => sample.nested;',
            '    function another(){ sample.notHere; }',
            '    sample.method(); sample["indexed"];',
            '    // sample.ignored',
            '    /* sample.note */ "sample.text"; `sample.name`;',
            '    sample.write = true; delete sample.deleted; sample.count++;',
            '    if (sample) { bus.notify(sample.next); }',
        ])
        self.assertEqual(issue['readBindings'],[
            {'line':4, 'name':'sample', 'members':['left', 'right', 'next']}])

    def test_read_members_omit_calls_and_obey_identifier_limits(self):
        for initializer in ['ref.make()', 'new ref.factory()', 'ref.current || ref.get()']:
            issue = self.read_error(['    const input = '+initializer+';', '    input.value;'])
            self.assertIn(4, issue['usageLines'])
            self.assertNotIn('readBindings', issue)
        self.assertNotIn('readBindings', self.read_error(['    const '+('a'*49)+' = ref.current;']))
        issue = self.read_error(['    const input = ref.current;',
                                 '    input.__internal; input.' + 'x'*49 + ';',
                                 '    ' + ' '.join(f'input.value{i};' for i in range(12))])
        self.assertEqual(issue['readBindings'][0]['members'], [f'value{i}' for i in range(8)])
        issue = self.read_error(['    const input = ref.current;', ' ' * 4096 + 'input.distant;'])
        self.assertEqual(issue['readBindings'][0]['members'], [])

    def test_example_rejects_nested_mutations_and_sequences(self):
        for expr in ('(ref.count++, ref.item)', 'ref.arr[ref.index++]', 'ref.arr[--ref.index]',
                     '(delete ref.item) ? null : ref.item', 'ref.item ?? (ref.item = holder.fallback)',
                     '(ref.a, ref.item)', 'ref.item ??= holder.fallback', 'ref.count += 1',
                     'ref.flag &&= holder.ok', 'ref.count--', '++ref.count', 'ref.make(ref.count++)'):
            for example in ([f'    const value = {expr};', '    void value.safe;'],
                            [f'    const value = {expr};', '    bus.notify(value.safe);'],
                            [f'    bus.notify({expr});']):
                with self.subTest(example=example):
                    issue = self.read_error(example)
                    self.assertNotIn('readBindings', issue)
                    self.assertNotIn('usageLines', issue)
        clean = self.read_error(['    const value = !ref.empty ? ref.item : null;',
                                 '    bus.notify(value?.safe);'])
        self.assertEqual(clean['usageLines'], [4,5])
        chain = self.read_error(['    bus.notify(1);', '    ref.done(ref.index++);'])
        self.assertNotIn('usageLines', chain)
        uses = self.read_error(['    const value = ref.item;', '    ref.count += value.later;',
                                '    void value.separate;'])
        self.assertEqual(uses['readBindings'][0]['members'], ['separate'])

    def test_read_members_ignore_wrapped_method_calls(self):
        issue = self.read_error(['    const value = ref.current;',
                                 '    void (value.execute)(); void (value.action as any)();',
                                 '    void (value.task!)?.(); void ((value.work satisfies any))();',
                                 '    new (value.factory as any)(); (value.tag)`x`;',
                                 '    bus.notify((value.field as any));'])
        self.assertEqual(issue['readBindings'], [{'line':4, 'name':'value', 'members':['field']}])

    def test_read_members_exclude_call_chain_local(self):
        issue = self.read_error(['    const payload = ref.item;',
                                 '    bus.notify(payload.tag);',
                                 '    const independent = ref.item;',
                                 '    void independent.hint;'])
        self.assertEqual(issue['usageLines'], [4,5,6])
        self.assertEqual(issue['readBindings'], [{'line':6,'name':'independent','members':['hint']}])

    def test_read_members_only_for_admitted_rows(self):
        issue = self.read_error(['    const first = ref.current;', '    first.far;',
                                 '    const second = ref.current;', '    second.close;',
                                 '    const last = ref.current;'])
        self.assertEqual(issue['usageLines'], [8,6])
        self.assertEqual(issue['readBindings'], [
            {'line':8,'name':'last','members':[]},
            {'line':6,'name':'second','members':['close']},
        ])

    def test_read_members_exclude_changed_uses(self):
        before = ('function view(bus: {}, holder:any) {\n  const ref = holder;\n'
                  '  const previous = () => {\n    const item = ref.current;\n'
                  '    item.original;\n    item.before;\n  };\n'
                  '  const edit = () => { return 0; };\n}')
        after = before.replace('item.before;', 'item.proposed;').replace('return 0;', 'const ref = bus.absent;')
        issue = self.request(before, after)['errors'][0]
        self.assertEqual(issue['readBindings'],[{'line':4,'name':'item','members':['original']}])

    def test_usage_lines_require_preexisting_evidence(self):
        before = ('type Store={save():void};\n'
                  'function screen(m:Store){\n'
                  '  const other = (m:Store) => m.save();\n'
                  '  const action = () => { return 0; };\n'
                  '  return action;\n}')
        after = before.replace('return 0;', 'm.save(); return m.invalid;')
        self.assertNotIn('usageLines', self.request(before, after)['errors'][0])
        self.assertNotIn('usageLines', self.request('', after)['errors'][0])

    def test_usage_lines_ignore_old_errors_and_limit_calls(self):
        source = ['interface Store { add():void; }', 'function show(p:Store){',
                  '  const oldError = p.unknown;']
        for i in range(8):
            source.extend([f'  const ref{i} = () => {{','    p.add();','  };'])
        source.extend(['  const run = () => { return 0; };', '}'])
        before = '\n'.join(source)
        after = before.replace('return 0;', 'p.add(); return p.invalid;')
        result = self.request(before, after)
        self.assertEqual(len(result['errors']), 1)
        self.assertEqual(result['errors'][0]['usageLines'], [26, 23])

    def test_self_referential_local_cannot_shadow_an_outer_binding(self):
        base = 'const value = { n: 1 }; function inner(){ const x = value.n; return x }'
        bad = base.replace('const x = value.n', 'const value = value.n; const x = value')
        issues = self.request(base, bad)['errors']
        self.assertEqual({e['code'] for e in issues}, {2448, 7022})
        self.assertTrue(all('usageLines' not in e for e in issues))
        self.assertEqual(self.request(bad, bad+'  ')['errors'], [])
        self.assertEqual(self.request(base, base.replace('value.n', 'value.n + 1'))['errors'], [])

    def test_arrow_body_offsets_are_utf16_and_exclude_surroundings(self):
        prefix = 'type T={open():void}; const note="🌌"; function view(x:T){ return () => '
        body = '{const id="🖋"; x.callMissing(id)}'
        error = self.request(after=prefix+body+'}')['errors'][0]
        start, end = error['callback']
        self.assertEqual(start,len(prefix.encode('utf-16-le'))//2)
        self.assertEqual(end-start,len(body.encode('utf-16-le'))//2)
        self.assertNotIn('callback', self.request(after=prefix+'x.callMissing()}')['errors'][0])

    def test_probe_only_accepts_plain_zero_argument_body(self):
        for head,body in [('async ()', '{}'), ('(event: unknown)', '{}'), ('({x}: {x:number})','{}'),
                          ('()', '{void this}'), ('()', '{void arguments}')]:
            prefix = 'function owner(){return '+head+' => '
            start = len(prefix)
            response = self.invoke(json.dumps(dict(path='src/Scope.ts',before='',after=prefix+body+'}',
                callbackSpan=f"{start}:{start+len(body)}")).encode())
            self.assertTrue(response['callbackVerified'])
            self.assertNotIn('probeReady',response)

    def callback(self, prefix, body, *, suffix='}', head='()', span=True):
        begin = prefix + 'return ' + head + ' => '
        size = lambda s: len(s.encode('utf-16-le')) // 2
        request = dict(path='src/Scope.ts',before='',after=begin+body+suffix)
        if span:
            request['callbackSpan'] = f'{size(begin)}:{size(begin+body)}'
        return self.invoke(json.dumps(request).encode())

    def test_spies_only_for_outer_effect_calls(self):
        prefix = ('interface Gate {open(n:number):void; close?():void; read():number;}'
                  'function run(g:Gate, setLevel:(n:number)=>void, cond:boolean) {'
                  'const ping=()=>{}; function refresh(){}; const emoji="🚲";')
        body = ('{if (cond) g.open(g.read()); else { g.close?.(); } const n=g.read(); '
                'setLevel(n); g.open(2); ping(); refresh(); void g.read(); return g.read();}')
        response = self.callback(prefix, body)
        self.assertEqual(response['effectCalls'], ['g.open','g.close','setLevel','ping','refresh'])
        self.assertNotIn('effectCalls', self.callback(prefix, body, span=False))
        for head in ('async ()', '(source: string)'):
            self.assertNotIn('effectCalls', self.callback(prefix, body, head=head))
        self.assertNotIn('effectCalls', self.callback(prefix, '{g.open(1); g.absent();}'))

    def test_spies_reject_dynamic_global_and_shadowed_calls(self):
        prefix = ("import {run} from 'external'; declare const observer:()=>void;"
                  "function stage(notify:()=>void, deck:{pop():void}, other:()=>void, "
                  "names:string[], secret:any, key:'pop'){const alias=Object.keys;")
        body = ("{const local=()=>{}; local(); function emit(){} emit(); "
                "{ const notify=()=>{}; notify(); } const nested=()=>{other()}; "
                "deck[key](); deck['pop'](); run(); observer(); JSON.parse('0'); "
                "names.pop(); names.join(); alias({}); secret.jump(); "
                "notify.call(null); notify();}")
        self.assertEqual(self.callback(prefix,body)['effectCalls'], ['notify'])

    def test_spies_ignore_locally_typed_imports_and_global_aliases(self):
        prefix = ("import {external} from 'other'; function fn(){"
                  "const alias:()=>void=external; const names:(obj:any)=>string[]=Object.keys; "
                  "const channel:{emit():void}=external; const send={emit(){}};")
        body = "{alias(); names({}); channel.emit(); send.emit();}"
        self.assertEqual(self.callback(prefix,body)['effectCalls'], ['send.emit'])

    def test_spies_limit_depth_and_count(self):
        prefix = ('function view(panel:{a:{b:{c():void; d:{e():void}}}; '
                  '__proto__():void; prototype():void; constructor():void},'
                  + ','.join(f'x{i}:()=>void' for i in range(12)) + '){')
        body = ('{panel.a.b.c(); panel.a.b.d.e(); panel.__proto__(); panel.prototype(); '
                'panel.constructor(); ' + ''.join(f'x{i}();' for i in range(12)) + '}')
        self.assertEqual(self.callback(prefix,body)['effectCalls'], ['panel.a.b.c',*[f'x{i}' for i in range(7)]])

    def test_exact_callback_span(self):
        prefix = 'declare const Row:any; const name="🧭"; const panel = <Row act={() => '
        suffix = '} />'
        body = '{const marker="🌍"; return marker}'
        size = lambda text: len(text.encode("utf-16-le")) // 2
        start = size(prefix)
        def run(fragment, span=None):
            return self.invoke(json.dumps(dict(path='src/Pane.tsx', before='',
                after=prefix+fragment+suffix, callbackSpan=f"{start}:{start+size(fragment)}" if span is None else span)).encode())
        self.assertEqual(run(body), {'ok':True,'errors':[],'callbackVerified':True,'probeReady':True})
        for block in ('{ const y=y; }','{unknownSymbol();}'):
            result = run(block)
            self.assertTrue(result['callbackVerified'])
            self.assertEqual(result['errors'][0]['callback'], [start, start + size(block)])
        bad = {'ok':False,'errors':[]}
        for span in ('', '1:3', '01:02', f'{start}:{start}', f'+{start}:{start+size(body)}',
                     '0:524289', '0:1:2', '-1:2', '2:x', 3, [], True, f'{start}:{start+len(body)}'):
            self.assertEqual(run(body,span), bad)
        for fragment in ('{} } extra={() => {}', '{ invalid + }', '({a:4})', ' {return 1;}'):
            self.assertEqual(run(fragment), bad)
        payload = b'{"path":"z.ts","before":"","after":"","callbackSpan":"1:2","callbackSpan":"1:2"}'
        self.assertEqual(self.invoke(payload),bad)

    def test_calls_only_in_same_block_without_foreign_arguments(self):
        source = ['interface Ops { emit(v:number):void; }', 'function main(op:Ops, refresh:()=>void, notify:()=>void, signal:()=>void, ignored:()=>void){',
                  '  const tracker = { value:1 };', '  const apply = () => {',
                  '    op.emit(3);', '    refresh();', '    notify();', '    signal();', '    ignored();', '  };',
                  '  const click = (event:number) => {', '    tracker.value = event;',
                  '    op.emit(event);', '  };', '  const run = () => { return 0; };', '}']
        before = '\n'.join(source)
        after = before.replace('return 0;', 'const tracker=op.unknown; op.emit(tracker);')
        err = self.request(before,after)['errors'][0]
        self.assertEqual(err['usageLines'],[5,6,7,8])
        for stop in ('    refresh(); tracker.value = event;', '    tracker.value = event; refresh();', '    // ignored', '    notify("secret");', '    refresh(); // trailing', '', '    tracker.value=4;'):
            modified = before.replace('    refresh();',stop)
            err = self.request(modified,modified.replace('return 0;', 'const tracker=op.unknown; op.emit(tracker);'))['errors'][0]
            self.assertEqual(err['usageLines'],[5])

    def test_examples_require_the_same_lexical_environment(self):
        rows = [
            'interface Ops { value:number; emit(n:number):void; }',
            'function outer(op:Ops, follow:(n:number)=>void){',
            '  const state = {value: 0};',
            '  const previous = () => {',
            '    const next = op.value + state.value;',
            '    op.emit(next);',
            '    follow(next);',
            '  };',
            '  const sibling = () => {',
            '    const {value:foreign} = op;',
            '    const n = state.value + foreign;',
            '    op.emit(foreign);',
            '  };',
            '  const another = () => op.emit(3);',
            '  const read = () => {',
            '    const value = state.value + op.value;',
            '  };',
            '  const run = () => { return 0; };',
            '}']
        def check(lines):
            before = '\n'.join(lines)
            after = before.replace('return 0;', 'const state=op.missing; op.emit(state);')
            return self.request(before,after)['errors'][0].get('usageLines',[])
        self.assertEqual(check(rows),[5,6,7,16])
        for rejected in [
                '    const next = foreign;',
                '    const next = "quoted";',
                '    const next = op.value; // comment',
                '    const next = op.value; follow(1);',
                '    const {value:next} = op;',
                '    let next = op.value;',
                '    const next = op.value;\n',
                '    const next = next;',
                '    const prior = op.value;\n    const next = prior;']:
            with self.subTest(rejected=rejected):
                changed = rows.copy()
                changed[4] = rejected
                self.assertEqual(check(changed),[16 + rejected.count('\n')])
        for collision in ['next:number', '{next}:{next:number}']:
            changed = rows.copy()
            changed[-2] = changed[-2].replace('()', '(' + collision + ')')
            self.assertEqual(check(changed),[16])

    def test_examples_exclude_ambiguous_bindings_and_shorthand(self):
        rows = ['interface Ops { emit(x:unknown):void; }',
                'function outer(op:Ops, value:number, finish:()=>void){',
                '  const safe = () => {',
                '    op.emit({value});',
                '    finish();',
                '  };',
                '  const bad = () => {',
                '    const value = 3;',
                '    op.emit({value});',
                '  };',
                '  const run = () => { return 0; };',
                '}']
        before = '\n'.join(rows)
        after = before.replace('return 0;', 'op.emit(op.missing);')
        self.assertEqual(self.request(before,after)['errors'][0]['usageLines'],[4,5])

    def test_example_budget_never_detaches_an_initializer(self):
        rows = ['interface Ops {emit(n:number):void;}',
                'function outer(op:Ops, follow:(n:number)=>void){']
        for i in range(2):
            rows.extend([f'  const ref{i} = () => {{',
                         ' ' * 299 + 'const tmp = 3;',
                         ' ' * 299 + 'op.emit(tmp);',
                         ' ' * 299 + 'follow(tmp);',
                         '  };'])
        rows.extend(['  const run = () => { return 0; };', '}'])
        before = '\r\n'.join(rows)
        after = before.replace('return 0;', 'op.emit(op.missing);')
        self.assertEqual(self.request(before,after)['errors'][0]['usageLines'],[9,10,11])
        for replacement in (' ' * 359, '/* note */', ' // note'):
            edited = before.replace(' ' * 299 + 'const tmp',replacement + 'const tmp')
            self.assertNotIn('usageLines',self.request(edited,edited.replace(
                'return 0;', 'op.emit(op.missing);'))['errors'][0])

    def test_callback_hook_binding_and_actual_location(self):
        for decl, call, site in [
                ("import {useMemo} from 'react'", "useMemo()", "useMemo"),
                ("import {useMemo as cached} from 'react'", "cached()", "cached"),
                ("import * as Rx from 'react'", "Rx.useMemo()", "useMemo"),
                ("import R from 'react'", "R.useMemo()", "useMemo"),
                ("import * as R from 'react'", "R['useMemo']()", "'useMemo'")]:
            with self.subTest(decl=decl, call=call):
                prefix = decl + "; declare const Box:any;\r\n"
                row = 'const item=<Box onAction={() => { void "🚲"; '+call+'; }} />'
                found = self.request(after=prefix+row)['errors'][0]
                self.assertEqual((found['code'],found['member'],found['line']), (90001,'useMemo',2))
                self.assertEqual(found['column'],len(row[:row.index(site)].encode("utf-16-le"))//2+1)
                self.assertIn('callback',found)
                self.assertEqual(self.request(prefix+row, prefix+'\n'+row)['errors'], [])

    def test_callback_hook_bound_handlers_and_non_hooks(self):
        base = "import R,{useRef as get} from 'react'; declare const Box:any;\n"
        for handler in ('function handle(){get()}', 'const handle=()=>R.useRef()', 'const handle=function(){get()}',
                        'const handle=R.useCallback(()=>{(get as any)(1)},[])'):
            code = base + handler + '; const panel=<Box onChange={handle}/>;'
            self.assertEqual(self.request(after=code)['errors'][0]['code'],90001)
        for code in [
                base + 'function View(){const value=get(); return <Box onChange={()=>value}/>}',
                base + 'const item=<Box onChange={(get:()=>void)=>get()}/>',
                base + 'const item=<Box onChange={()=>{const R={useRef() {}}; R.useRef()}}/>',
                base + 'const item=<Box onChange={()=>R.createElement()}/>',
                base + 'const item=<Box onChange={()=>"R.useRef()"}/>',
                base + 'const item=<Box value={R.useRef()}/>',
                base + 'const item=<Box component={()=>{get();return null}}/>',
                "import {useMemo} from 'other'; declare const Box:any; const x=<Box onTap={()=>useMemo()}/>"]:
            self.assertNotIn(90001,[err['code'] for err in self.request(after=code)['errors']])

    def test_unknown_name_with_suggestion(self):
        base = 'function calculateTotal(){return 1;}\ncalculateTotal();'
        errors = self.request(base,base.replace('\ncalculateTotal()', '\ncalculateTotl()'))['errors']
        self.assertEqual(errors,[{'code':2552,'line':2,'column':1,'member':'calculateTotl'}])

    def test_typo_repair_stays_in_callback(self):
        row = 'declare const Box:any; const b=<Box onPress={()=>{const title=1;void titl}}/>;'
        err = self.request(after=row)['errors'][0]
        self.assertEqual((err['code'],err['callback']),(2552,[row.index('{const'),row.index('}}')+1]))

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
