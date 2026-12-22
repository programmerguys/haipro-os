// Parse MDX v3 as a document. Lower Markdown to the same React Native elements as
// explicit JSX; leave JavaScript unevaluated for the ordinary TypeScript/Metro path.
import {Buffer} from 'node:buffer';
import {createProcessor} from '@mdx-js/mdx';
import ts from 'typescript';

const parser = createProcessor({format: 'mdx'});
const contract = {
  home: ['Desktop', 'DesktopProps', './desktopContract'],
  onboarding: ['Onboard', 'OnboardProps', './contract'],
  controls: ['Controls', 'ControlsProps', './contract'],
  lock: ['Lock', 'LockProps', './contract'],
  application: ['SysApps', 'SysAppsProps', './contract'],
  assistant: ['Chat', 'ChatProps', './contract'],
  minusone: ['MinusOne', 'MinusOneProps', './contract'],
};
const imports = [
  ['react', 'useState useRef useMemo useEffect useCallback useReducer'],
  ['react-native', 'View Text Pressable Image ScrollView TextInput Linking'],
  ['../livekit', 'Action Canvas CheckMark Ink Label Metric Now Row Stack Tile Pill Glyph Field Surface Choice Gauge AppMenu Badge Trail Spark Segments Dial Stepper Focus Bars Ruler Rings Rail Grid clock useElapsed Svg Circle Path Rect Line G Defs LinearGradient RadialGradient Stop Ellipse Polygon Polyline ClipPath'],
];
export const surfaces = Object.keys(contract);

function fail(kind, node) {
  const start = node?.position?.start ?? node?.place?.start ?? node?.place;
  const location = start && Number.isInteger(start.line) ? ' L'+start.line+':'+(start.column||1) : '';
  throw new Error('MDX_'+kind+location);
}

function bindings(source) {
  const file=ts.createSourceFile('document.tsx',source,ts.ScriptTarget.Latest,true,ts.ScriptKind.TSX);
  const bound = new Set();
  const used = new Set();
  for (const n of file.statements) {
    if (ts.isImportDeclaration(n)) {
      const c = n.importClause;
      if (c?.name) bound.add(c.name.text);
      const group = c?.namedBindings;
      if (group && ts.isNamedImports(group)) for (const item of group.elements) bound.add(item.name.text);
      else if (group) bound.add(group.name.text);
    }
    if (ts.isFunctionDeclaration(n) && n.name) bound.add(n.name.text);
    if (ts.isVariableStatement(n)) for (const decl of n.declarationList.declarations) {
      if (ts.isIdentifier(decl.name)) bound.add(decl.name.text);
    }
  }
  function visit(node) {
    if (ts.isIdentifier(node) && !(ts.isPropertyAccessExpression(node.parent) && node.parent.name===node)) {
      used.add(node.text);
    }
    ts.forEachChild(node, visit);
  }
  visit(file);
  return imports.flatMap(([lib, candidates]) => {
    const names=candidates.split(' ').filter(name => used.has(name) && !bound.has(name));
    return names.length ? ["import {"+names.join(', ')+"} from '"+lib+"';"] : [];
  });
}

export function compileNative(surface, source) {
  if (!Object.hasOwn(contract,surface)) fail('TARGET');
  if (typeof source !== 'string' || !source.trim() || Buffer.byteLength(source)>256*1024 || source.includes('\0')) fail('SIZE');
  source=source.replace(/\r\n?/g,'\n');
  let doc;
  try { doc=parser.parse(source); } catch (e) { fail('PARSE',e); }
  const [name,type,path]=contract[surface];
  const modules=[];
  let hook=false, valueHelper=false;
  const hosts = new Set(['Canvas','Stack','Tile','Row','Surface','View','Pressable','ScrollView','Focus']);
  const literalKinds = new Set(['text','strong','emphasis','inlineCode','link','break']);
  const literal=v=>'{'+JSON.stringify(v)+'}';
  const verbatim=n=>source.slice(n.position.start.offset,n.position.end.offset);
  function block(nodes) {
    let body='', inline='';
    function flush(){ if(inline.trim()) body+='<Ink>'+inline+'</Ink>'; inline=''; }
    for (const n of nodes) {
      if(literalKinds.has(n.type)) {
        if(n.type!=='text'||n.value.trim()||inline) inline+=native(n,true);
      } else {
        flush();
        if ((n.type==='mdxFlowExpression'||n.type==='mdxTextExpression') &&
            !/^\s*\/\*/.test(n.value)) {
          // Android cannot mount raw scalar children of a View. Preserve
          // React elements, lists and callbacks without introducing a View.
          valueHelper=true;
          body+='{mdxValue('+n.value+')}';
        } else body+=native(n);
      }
    }
    flush();
    return body;
  }
  function native(node,text=false) {
    const children=(inline=text)=>(node.children??[]).map(n=>native(n,inline)).join('');
    switch (node.type) {
      case 'mdxjsEsm':
        if (node.data.estree.body.some(n=>n.type==='ExportDefaultDeclaration' ||
            n.specifiers?.some(s=>s.exported?.name==='default'))) fail('CONTRACT',node);
        let declaration=node.value;
        for (const n of node.data.estree.body) {
          const fn=n.declaration;
          if (fn?.type==='FunctionDeclaration' && fn.id?.name==='usePage') {
            if (hook || fn.async || fn.generator || fn.params.length>1 || (fn.params.length && fn.params[0].type!=='Identifier')) fail('CONTRACT',node);
            hook=fn.params.length?'props':'empty';
            if(fn.params.length) {
              const end=fn.params[0].end-node.position.start.offset;
              declaration=declaration.slice(0,end)+': '+type+declaration.slice(end);
            }
          }
        }
        modules.push(declaration);
        return '';
      case 'root': return block(node.children);
      case 'mdxJsxTextElement':
      case 'mdxJsxFlowElement': {
        const tag=node.name??'';
        const attrs=node.attributes.map(a=>' '+verbatim(a)).join('');
        const inline=['Ink','Label','Text'].includes(tag);
        const inside=hosts.has(tag) || !tag ? block(node.children) : children(inline);
        if (!inside && tag && /\/>\s*$/.test(verbatim(node))) return '<'+tag+attrs+' />';
        return '<'+tag+attrs+'>'+inside+'</'+tag+'>';
      }
      case 'mdxFlowExpression':
      case 'mdxTextExpression': return '{'+node.value+'}';
      case 'paragraph': {
        if (text) return children(true);
        if (node.children.some(c=>['image','mdxJsxTextElement','mdxTextExpression'].includes(c.type))) return block(node.children);
        return '<Ink>'+children(true)+'</Ink>';
      }
      case 'heading': return '<Ink weight="bold" size={'+[0,34,26,21,19,17,16][node.depth]+'}>'+children(true)+'</Ink>';
      case 'text': return !text && !node.value.trim() ? '' : literal(node.value);
      case 'break': return literal('\n');
      case 'strong': return '<Text style={{fontWeight:"700"}}>'+children(true)+'</Text>';
      case 'emphasis': return '<Text style={{fontStyle:"italic"}}>'+children(true)+'</Text>';
      case 'inlineCode':
      case 'code': return '<Text style={{fontFamily:"monospace"}}>'+literal(node.value)+'</Text>';
      case 'link': return '<Text accessibilityRole="link" style={{textDecorationLine:"underline"}} onPress={()=>void Linking.openURL('+
        JSON.stringify(node.url)+')}>'+children(true)+'</Text>';
      case 'image': return '<Image accessible accessibilityLabel='+literal(node.alt||'')+' source={{uri:'+JSON.stringify(node.url)+
        '}} resizeMode="cover" style={{width:"100%",aspectRatio:1.6}} />';
      case 'blockquote': return '<Stack style={{borderLeftWidth:2,paddingLeft:12}}>'+children(false)+'</Stack>';
      case 'list': {
        // MDX parses a line like "+ 20 g" as a list even inside a text
        // control. Preserve a standalone sign or signed scalar there, without emitting a
        // Stack inside native text. Real block lists keep their semantics.
        const value = verbatim(node).trim();
        if (text && node.children.length === 1 && /^[+-](?:[ \t]+\d[\d.,]*(?:[ \t]*[\p{L}%°/]+)?)?$/u.test(value)) {
          return literal(value);
        }
        return '<Stack>'+node.children.map((item,i)=>'<Row align="start"><Ink>'+
        literal(node.ordered?String((node.start??1)+i)+'.':'•')+'</Ink><Stack grow>'+native(item)+'</Stack></Row>').join('')+'</Stack>';
      }
      case 'listItem': return children(false);
      case 'thematicBreak': return '<View style={{height:1,backgroundColor:"rgba(115,125,135,.36)"}} />';
      default: return fail('UNSUPPORTED',node);
    }
  }
  const screen=native(doc);
  if (!screen.trim()) fail('EMPTY');
  const body=[...modules,
    ...(valueHelper ? ["function mdxValue(value: import('react').ReactNode) { return typeof value === 'number' || typeof value === 'string' ? <Ink>{value}</Ink> : value; }"] : []),
    'export default function '+name+'(props: '+type+') {',
    ...(hook ? ['  const ui = usePage('+(hook==='props'?'props':'')+');'] : []),
    '  return <>'+screen+'</>;','}',surface==='home'?'Desktop.ownsCanvas = true;':''].join('\n');
  return ["import type {"+type+"} from '"+path+"';",...bindings(body),body,''].join('\n');
}
