"""Offline tests for streaming MDX with document-scoped components."""
import unittest

from stream_prefix import Prefix, project


HOOK = 'export function usePage() {return {n:3}}\n\n'
LABEL = '''export function CountLabel({n = 0, suffix = ""}) {
  return (
    <View>
      <Text>{n}{suffix}</Text>
    </View>
  )
}

'''
TILE = '''export function TileBody({children = null}) {
  return <View>{children}</View>
}

'''


class CustomTagsTests(unittest.TestCase):
    def test_no_prefix_from_helper_jsx_at_any_packet_boundary(self):
        source = HOOK + LABEL + '<View><CountLabel n={ui.n} suffix="份" />'
        for cut in range(len(source)):
            self.assertIsNone(project(source[:cut]), cut)
        self.assertEqual(project(source), Prefix(source, '</View>'))
        self.assertEqual(project(source + '</View>'), Prefix(source + '</View>', ''))

    def test_nested_custom_and_native_tags_synthesize_only_closers(self):
        first = HOOK + LABEL + TILE + '<View>\n<TileBody>\n<CountLabel n={ui.n}/>'
        partial = project(first + '\n<StepControl value={ui.')
        self.assertEqual(partial, Prefix(first, '\n</TileBody>\n</View>'))
        second = first + '\n<StepControl value={ui.n}/>'
        self.assertEqual(project(second + '</Wrong>'), Prefix(second, partial.closers))
        self.assertEqual(project(second + partial.closers).document, second + partial.closers)

    def test_empty_children_wait_for_matching_end_tag(self):
        for child in ('<CountLabel n={ui.n}></CountLabel>', '<Next label="查看"></Next>'):
            source = HOOK + LABEL + '<View>' + child
            self.assertIsNone(project(source[:-1]))
            self.assertEqual(project(source), Prefix(source, '</View>'))

    def test_jsx_map_is_atomic_and_comparisons_stay_js(self):
        source = (HOOK + LABEL + '<View>{[1,2].map(n => '
                  'n < ui.n ? /* key */ <CountLabel key={n} n={n / 2}/> : null)}')
        self.assertIsNone(project(source[:-1]))
        self.assertEqual(project(source), Prefix(source, '</View>'))
        self.assertIsNone(project(source.replace('<CountLabel key', '<Unknown key')))

    def test_later_function_waits_for_its_next_real_view(self):
        first = HOOK + '<View><Text>先显示</Text></View>'
        tail = '\n\n' + LABEL + '<View><CountLabel n={ui.n}/>'
        for cut in range(len(tail)):
            self.assertEqual(project(first + tail[:cut]), Prefix(first, ''), cut)
        self.assertEqual(project(first + tail), Prefix(first + tail, '</View>'))

    def test_only_top_level_exports_in_the_current_document_bind(self):
        view = '<View><CountLabel n={ui.n}/>'
        self.assertIsNotNone(project(HOOK + LABEL + view))
        for source in (
            HOOK + view,
            HOOK + view + '</View>\n\n' + LABEL,
            HOOK + LABEL + '<View><CountLabelMore/>',
            HOOK + LABEL + '<CountLabel/>',
            HOOK + LABEL + '<View><usePage/>',
            HOOK + LABEL + '<View>{ui.n > 0 && <Undeclared/>}',
            HOOK + 'function CountLabel() {return <View/>}\n\n' + view,
            HOOK + 'export function usePage() {return {}}\n\n' + view,
            'export function usePage(){function CountLabel(){} return {}}\n\n' + view,
            'export function usePage(){return {n:"export function CountLabel() {}"}}\n\n' + view,
            'export function usePage(){/* } export function CountLabel() {} */return {}}\n\n' + view,
        ):
            with self.subTest(source=source):
                self.assertIsNone(project(source))

    def test_nested_templates_literals_comments_and_jsx_are_opaque(self):
        head = r'''export function usePage() {
  const s = `x${`y${"}"}`}\`z
<View><Text>export function Fake() {}</Text></View>`
  return {s}
}

export function Detail({label = ['x)', '}'].join(''), f = (x = 0) => ({x})}) {
  // } <View><Text>not a page</Text></View>
  const parts = /[)}]/.test(label) ? [label] : []
  return (
    <View>{parts.map((v,i) => <Text key={i}>don't split {v}</Text>)}</View>
  )
}

'''
        tag = r'''<Detail label={`x${ui.s ? `>${"}"}` : "x\"}"}`} />'''
        source = head + '<View>' + tag
        for cut in range(len(source)):
            self.assertIsNone(project(source[:cut]), cut)
        self.assertEqual(project(source), Prefix(source, '</View>'))
        self.assertIsNone(project(head + '<View><Fake/>'))

    def test_unfinished_or_unknown_tail_keeps_exact_last_boundary(self):
        ready = HOOK + LABEL + '<View><CountLabel n={ui.n}/>'
        for tail in (
            '<CountLabel n={ui.n', '<CountLabel suffix=">}', '<CountLabel n={(ui.n}',
            '<CountLabel n={1 /* } */', '<CountLabel n={`a${{n:1}.n}',
            '<NoSuchTag/>', '</CountLabel>', '</View invalid>', '<CountLabel></NoSuchTag>',
            '{[1].map(n => <CountLabel n={n}/>)', '<Pressable onPress={ui.inc}>',
        ):
            with self.subTest(tail=tail):
                self.assertEqual(project(ready + tail), Prefix(ready, '</View>'))

    def test_helper_can_refer_to_another_export_before_the_view(self):
        wrapper = 'export function Total() {return <CountLabel n={1}/>}\n\n'
        view = '<View><Total/>'
        self.assertIsNone(project(HOOK + wrapper + view))
        source = HOOK + wrapper + LABEL + view
        self.assertEqual(project(source), Prefix(source, '</View>'))

    def test_next_intent_is_never_guessed_or_rewritten(self):
        head = HOOK + '<View>'
        next_tag = '<Next label="继续" intent="逐人查看 > 支出" />'
        for cut in range(len(next_tag)):
            self.assertIsNone(project(head + next_tag[:cut]), cut)
        self.assertEqual(project(head + next_tag), Prefix(head + next_tag, '</View>'))

    def test_next_with_nested_content_waits_for_its_real_closing_tag(self):
        head = HOOK + LABEL + '<View>'
        ready = head + '<Text>先展示</Text>'
        action = ('<Next label="查看" intent="查看详情">\n'
                  '<View><Text>一部分</Text><CountLabel n={ui.n}/></View>\n'
                  '<Text>{ui.n}</Text>\n</Next>')
        for cut in range(len(action)):
            self.assertIsNone(project(head + action[:cut]), cut)
            self.assertEqual(project(ready + action[:cut]), Prefix(ready, '</View>'), cut)
        self.assertEqual(project(ready + action), Prefix(ready + action, '\n</View>'))
        self.assertEqual(project(ready + action + action[:-1]), Prefix(ready + action, '\n</View>'))

    def test_unmatched_action_retains_the_last_safe_boundary(self):
        ready = HOOK + '<View><Next label="先选"/>'
        for tail in ('<Next label="后选"><View/><Text>部分</Text></Pressable>',
                     '<Next label="后选"><View><Text>部分</Text></Next>'):
            self.assertEqual(project(ready + tail), Prefix(ready, '</View>'))


if __name__ == '__main__':
    unittest.main()

class DragPreviewTests(unittest.TestCase):
    def test_drag_region_is_atomic(self):
        start=HOOK+'<View><Text>Title</Text>'
        partial=start+'<Scrub value={0.5} label="Range" onChange={()=>{}}><View><Text>5</Text></View>'
        self.assertEqual(project(partial).source,start)
        self.assertIn('</Scrub>', project(partial+'</Scrub>').source)
