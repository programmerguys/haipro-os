// Preflight for generated setup pages and desktops. Never import or execute the candidate.
// This catches common generation mistakes, not arbitrary hostile JavaScript.
import {Buffer} from 'node:buffer';
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

import ts from 'typescript';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const setup = {dir: 'liveonboard', module: 'Onboard', component: 'Onboard', props: 'OnboardProps', contract: './contract'};
const home = {dir: 'livehome', module: 'GeneratedDesktop', component: 'Desktop', props: 'DesktopProps', contract: './desktopContract'};
const limit = 512 * 1024;
const options = ts.convertCompilerOptionsFromJson({
  target: 'es2022', module: 'esnext', moduleResolution: 'bundler', jsx: 'react-jsx',
  strict: true, allowSyntheticDefaultImports: true, noEmit: true, types: [],
  skipLibCheck: true, customConditions: ['react-native'],
}, root).options;
// Resolve OS APIs against the real host's module graph and TypeScript declarations.
// Availability and runtime permissions belong to the operating system.
// These predicates are available in the kit's pinned compiler but omitted from its public typings.
const predicates = /** @type {typeof ts & {
  isAssignmentOperator(kind: ts.SyntaxKind): boolean,
  isDeclarationName(node: ts.Node): boolean,
}} */ (ts);

// A desktop can use the app host or implement its own local interactions.
function hasAction(node) {
  if (ts.isCallExpression(node) || ts.isPostfixUnaryExpression(node) ||
      (ts.isBinaryExpression(node) && predicates.isAssignmentOperator(node.operatorToken.kind))) return true;
  return ts.forEachChild(node, hasAction);
}

function interactive(node) {
  if (ts.isJsxSpreadAttribute(node)) {
    return ts.isPropertyAccessExpression(node.expression) && node.expression.name.text === 'panHandlers';
  }
  if (!ts.isJsxAttribute(node) || !ts.isIdentifier(node.name) ||
      !/^on(Press|LongPress|Select|Change|ValueChange|SubmitEditing|Touch|Responder|AccessibilityAction)/.test(node.name.text)) {
    return false;
  }
  const fn = node.initializer && ts.isJsxExpression(node.initializer) && node.initializer.expression;
  if (!fn || fn.kind === ts.SyntaxKind.NullKeyword) return false;
  if (ts.isIdentifier(fn)) return fn.text !== 'undefined';
  return ts.isPropertyAccessExpression(fn) || hasAction(fn);
}

function preflight(file, target, question, localActions) {
  if (file.referencedFiles.length || file.typeReferenceDirectives.length || file.libReferenceDirectives.length
      || file.hasNoDefaultLib || /@(?:ts-(?:nocheck|ignore|expect-error)|jsx\w*)\b/i.test(file.text)) {
    return '不要添加编译指令或忽略类型错误';
  }
  const names = new Set();
  const aliases = new Map();
  const requiredImport = '请用 import type {' + target.props + '} from "' + target.contract + '"';
  let contract = false;
  let control = false;
  function visit(node) {
    if (target === home && ts.isJsxAttribute(node) && ts.isIdentifier(node.name) &&
        ['onPress','onSelect','onChange'].includes(node.name.text)) {
      const fn = node.initializer && ts.isJsxExpression(node.initializer) && node.initializer.expression;
      if (fn && (ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) &&
          ts.isBlock(fn.body) && !fn.body.statements.length) return '需要可互动的控件，按钮的点击事件为空';
    }
    // The embedding host may provide components which own their input state.
    // Only actual JSX tags in that host's trusted catalog count as controls.
    if (target === home && localActions?.size && (ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node)) &&
        ts.isIdentifier(node.tagName) && localActions.has(node.tagName.text)) control = true;
    if (target === home && (interactive(node) || (ts.isJsxSelfClosingElement(node) &&
        ts.isPropertyAccessExpression(node.tagName) && node.tagName.name.text === 'Shortcut'))) control = true;
    if (ts.isImportDeclaration(node)) {
      const name = ts.isStringLiteral(node.moduleSpecifier) ? node.moduleSpecifier.text : undefined;
      const clause = node.importClause;
      if (name === '../livekit') {
        if (!clause || clause.name || !clause.namedBindings || !ts.isNamedImports(clause.namedBindings)) {
          return '从 ../livekit 按名称导入实际使用的设计原语';
        }
      } else if (name === target.contract) {
        const bindings = clause?.namedBindings;
        if (!bindings || clause.name || !ts.isNamedImports(bindings) || !bindings.elements.length
            || !bindings.elements.every(e => (clause.isTypeOnly || e.isTypeOnly) && (e.propertyName ?? e.name).text === target.props)) {
          return requiredImport;
        }
        contract = true;
      }
    }
    if (ts.isImportEqualsDeclaration(node) || ts.isModuleDeclaration(node)
        || (ts.isExportDeclaration(node) && node.moduleSpecifier)) {
      return '使用标准模块导入与组件默认导出';
    }
    if (ts.isIdentifier(node)) {
      if (!ts.isBindingElement(node.parent) && (target !== home || !predicates.isDeclarationName(node))) names.add(node.text);
    }
    if (ts.isBindingElement(node) && ts.isIdentifier(node.name) && node.propertyName && !ts.isComputedPropertyName(node.propertyName)) {
      aliases.set(node.name.text, node.propertyName.text);
    }
    return ts.forEachChild(node, visit);
  }
  const error = visit(file);
  if (error) return error;
  if (!contract) return requiredImport;
  for (const [alias, original] of aliases) if (names.has(alias)) names.add(original);
  if (target === home) {
    if (control || names.has('apps') || names.has('openApp') || names.has('openAllApps')) return null;
    return '桌面需要使用 apps、openApp、openAllApps 或提供可互动的控件';
  }
  if (!names.has('enter')) return '提供用户可点按的 enter 入口';
  if ((question || names.has('save')) && !(names.has('save') && names.has('lastAnswer'))) {
    return '在用户确认后通过 save 保存 lastAnswer 的 question 和 answer';
  }
  return null;
}

// Draw names only from the trusted kit's public declarations. A candidate may
// use aliases, private JSX props and literal values, none of which belong here.
function kitHint(d, program) {
  function enclosing(n) {
    if (n.pos > d.start || n.end <= d.start) return;
    const nested = ts.forEachChild(n, enclosing);
    if (nested) return nested;
    if (ts.isImportDeclaration(n) || ts.isJsxOpeningElement(n) || ts.isJsxSelfClosingElement(n)) return n;
  }
  const node = enclosing(d.file);
  if (!node) return '';
  const kit = program.getSourceFile(path.join(root, 'src/livekit/index.ts'));
  if (!kit) return '';
  const checker = program.getTypeChecker();
  const index = checker.getSymbolAtLocation(kit);
  if (!index) return '';
  const api = checker.getExportsOfModule(index)
    .filter(s => s.declarations?.some(n => ts.isExportSpecifier(n) && n.getSourceFile() === kit));
  if (ts.isImportDeclaration(node)) {
    return ts.isStringLiteral(node.moduleSpecifier) && node.moduleSpecifier.text === '../livekit' && api.length ?
      '。../livekit 可导入 ' + api.map(s => s.name).join(', ') : '';
  }
  if (!ts.isIdentifier(node.tagName)) return '';
  const binding = checker.getSymbolAtLocation(node.tagName)?.declarations?.find(ts.isImportSpecifier);
  if (binding?.parent.parent.parent.moduleSpecifier.text !== '../livekit') return '';
  const component = api.find(s => s.name === (binding.propertyName ?? binding.name).text);
  if (!component) return '';
  const param = checker.getTypeOfSymbolAtLocation(component, kit).getCallSignatures()[0]?.parameters[0];
  if (!param) return '';
  const props = checker.getTypeOfSymbolAtLocation(param, kit).getProperties()
    .filter(s => s.declarations?.some(n => ts.isPropertySignature(n) &&
      n.getSourceFile().fileName.startsWith(path.dirname(kit.fileName) + path.sep)))
    .map(s => s.name + (s.flags & ts.SymbolFlags.Optional ? '?' : ''));
  // A multiline JSX tag is one edit target. Report coordinates only when
  // the whole tag occupies its own lines. Never copy user JSX to stderr.
  let span = '';
  const target = ts.isJsxSelfClosingElement(node) ? node :
    ts.isJsxOpeningElement(node) && ts.isJsxElement(node.parent) &&
    !props.some(key => key === 'children' || key === 'children?') ? node.parent : null;
  if (target && target.getWidth(d.file) <= 2200) {
    const start = target.getStart(d.file);
    const end = target.getEnd();
    const text = d.file.text;
    const before = text.slice(text.lastIndexOf('\n', start-1)+1, start);
    const newline = text.indexOf('\n', end);
    const after = text.slice(end, newline < 0 ? text.length : newline);
    const first = d.file.getLineAndCharacterOfPosition(start).line+1;
    const last = d.file.getLineAndCharacterOfPosition(end).line+1;
    if (first < last && last-first < 50 && !before.trim() && !after.trim()) span = ' [jsx:' + first + '-' + last + ']';
  }
  return props.length ? '。' + component.name + ' 属性（? 可选）' + props.join(', ') + span : '';
}

// Do not print TS messageText. Diagnostics can contain answers, source fragments or photo bytes.
function diagnostic(d, target, page, mount, program) {
  if (d.file?.fileName === mount) return '请默认导出接收 ' + target.props + ' 的 React 组件';
  const pos = d.file?.fileName === page && d.start !== undefined ? d.file.getLineAndCharacterOfPosition(d.start) : null;
  const hint = ({
    2304: '名称未定义', 2305: '导入项不存在', 2322: '赋值类型不匹配', 2339: '属性不存在',
    2345: '参数类型不匹配', 2551: '该属性在当前版本不存在', 2554: '请检查参数数量',
    2739: '请补齐必填属性', 2741: '缺少必填属性', 2769: '组件属性或调用参数不匹配',
    7006: '请显式注明参数类型', 7053: '请将索引收窄为对象实际拥有的键',
  })[d.code] ?? '请修正 TSX 语法和类型';
  const detail = pos && program ? kitHint(d, program) : '';
  return 'TS' + d.code + (pos ? ' L' + (pos.line + 1) + ':' + (pos.character + 1) : '') + ' ' + hint + detail;
}

// Give a generated first draft one chance to fix a statically known, unreadable
// label. No code execution, guessed theme, or inference through dynamic styles.
function contrastHint(file) {
  const objects = new Map();
  for (const stmt of file.statements) {
    if (!ts.isVariableStatement(stmt)) continue;
    for (const d of stmt.declarationList.declarations) {
      const init = d.initializer;
      if (!init || !ts.isCallExpression(init) || init.expression.getText(file) !== 'StyleSheet.create' ||
          !init.arguments.length || !ts.isObjectLiteralExpression(init.arguments[0])) continue;
      for (const p of init.arguments[0].properties) {
        if (ts.isPropertyAssignment(p) && ts.isObjectLiteralExpression(p.initializer)) {
          objects.set(d.name.getText(file) + '.' + p.name.getText(file), p.initializer);
        }
      }
    }
  }
  function paint(tag) {
    const attrs = tag.attributes.properties;
    if (attrs.some(ts.isJsxSpreadAttribute)) return {};
    const a = attrs.find(x => ts.isJsxAttribute(x) && x.name.getText(file) === 'style');
    const expr = a?.initializer && ts.isJsxExpression(a.initializer) && a.initializer.expression;
    if (!expr) return {};
    const obj = ts.isObjectLiteralExpression(expr) ? expr : objects.get(expr.getText(file));
    const styles = {};
    for (const p of obj?.properties ?? []) {
      if (!ts.isPropertyAssignment(p) || ts.isComputedPropertyName(p.name)) return {};
      const key = p.name.getText(file);
      if (key === 'opacity') return {};
      if (key !== 'color' && key !== 'backgroundColor') continue;
      if (!ts.isStringLiteral(p.initializer) || !/^#[0-9a-f]{6}$/i.test(p.initializer.text)) return {};
      styles[key] = p.initializer.text;
    }
    return styles;
  }
  function light(hex) {
    const [r,g,b] = hex.slice(1).match(/../g).map(s => parseInt(s,16) / 255)
      .map(v => v <= .04045 ? v / 12.92 : ((v + .055) / 1.055) ** 2.4);
    return .2126*r + .7152*g + .0722*b;
  }
  function visit(node) {
    if (ts.isJsxElement(node) && node.openingElement.tagName.getText(file) === 'Text' &&
        ts.isJsxElement(node.parent) && /^(Pressable|TouchableOpacity|TouchableHighlight|View)$/.test(node.parent.openingElement.tagName.getText(file))) {
      const fg = paint(node.openingElement);
      const bg = fg.backgroundColor ?? paint(node.parent.openingElement).backgroundColor;
      if (fg.color && bg) {
        const ratio = (light(fg.color) + .05) / (light(bg) + .05);
        // Even a large label needs 3:1. Small text gets the stricter guidance in the prompt.
        if (Math.max(ratio,1/ratio) < 3) {
          const line = file.getLineAndCharacterOfPosition(node.getStart(file)).line + 1;
          return 'L' + line + ' 文字 ' + fg.color + ' 与背景 ' + bg + ' 难以区分。为该控件单独设置反差清晰的文字颜色，保留其他控件。';
        }
      }
    }
    return ts.forEachChild(node, visit);
  }
  return visit(file) ?? null;
}

// Mechanical lowering for source forms emitted by single-response generation.
// Only rewrite expressions with matching compiler diagnostics. No regex edits of
// source, bypass of the checker, or interpretation of a model-supplied program.
function normalize(file, checker, diagnostics) {
  const issues = diagnostics.filter(d => d.file === file && d.start != null);
  const edits = [];
  const contains = (n,code) => issues.some(d => d.code === code && d.start >= n.getStart(file) && d.start < n.end);
  function visit(n) {
    // Plain MDX is JavaScript, so a helper parameter can have no TS
    // annotation. Infer a numeric index only from an actual array access
    // through the same symbol. Every call site is then checked again.
    if (ts.isParameter(n) && ts.isIdentifier(n.name) && !n.type && contains(n,7006) &&
        (ts.isArrowFunction(n.parent) || ts.isFunctionDeclaration(n.parent)) && n.parent.body) {
      const sym=checker.getSymbolAtLocation(n.name);
      function indexUse(node) {
        if (ts.isElementAccessExpression(node) && ts.isIdentifier(node.argumentExpression) &&
            checker.getSymbolAtLocation(node.argumentExpression) === sym &&
            checker.isArrayType(checker.getTypeAtLocation(node.expression))) return true;
        return ts.forEachChild(node,indexUse);
      }
      if (sym && indexUse(n.parent.body)) {
        const bare=ts.isArrowFunction(n.parent) && file.text[n.parent.parameters.pos-1]!=='(';
        const id=n.name.getText(file);
        edits.push([n.name.getStart(file),n.name.end,bare?'('+id+': number)':id+': number']);
      }
    }
    if (ts.isPropertyAccessExpression(n) && n.name.text === 'absoluteFillObject' &&
        ts.isSpreadAssignment(n.parent) && ts.isIdentifier(n.expression) && contains(n,2551)) {
      const original = checker.getSymbolAtLocation(n.expression)?.declarations?.[0];
      if (original && ts.isImportSpecifier(original) &&
          (original.propertyName ?? original.name).text === 'StyleSheet' &&
          ts.isStringLiteral(original.parent.parent.parent.moduleSpecifier) &&
          original.parent.parent.parent.moduleSpecifier.text === 'react-native') {
        edits.push([n.name.getStart(file), n.name.end, 'absoluteFill']);
      }
    }
    // Infer the exact string keys of inline literal rows. The const assertion
    // adds no runtime code. Missing keys, invalid values, or mutations still fail.
    if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) &&
        n.expression.name.text === 'map' && ts.isArrayLiteralExpression(n.expression.expression) &&
        n.arguments.length === 1 && ts.isArrowFunction(n.arguments[0]) && contains(n.arguments[0],7053)) {
      const list = n.expression.expression;
      if (list.elements.length && list.elements.every(el => ts.isObjectLiteralExpression(el) &&
          el.properties.every(p => ts.isPropertyAssignment(p) && !ts.isComputedPropertyName(p.name) &&
            (ts.isStringLiteral(p.initializer) || ts.isNumericLiteral(p.initializer))))) {
        edits.push([list.getStart(file), list.end, '(' + list.getText(file) + ' as const)']);
      }
    }
    ts.forEachChild(n,visit);
  }
  visit(file);
  return edits.sort((a,b)=>b[0]-a[0]).reduce((text,[start,end,replacement]) =>
    text.slice(0,start) + replacement + text.slice(end),file.text);
}

export function check(source, {question = false, desktop = false, review = false, prepared = undefined, localActions = new Set()} = {}) {
  if (question && desktop) return '桌面不需要回答问题';
  if (!source.trim() || Buffer.byteLength(source) > limit) return '源码为空或超出 512 KiB';
  const target = desktop ? home : setup;
  const folder = path.join(root, 'src', target.dir);
  const page = path.join(folder, target.module + '.tsx');
  const mount = path.join(folder, 'CheckGenerated' + target.component + '.tsx');
  const parsed = /** @type {ts.SourceFile & {parseDiagnostics: readonly ts.Diagnostic[]}} */ (
    ts.createSourceFile(page, source, options.target, true, ts.ScriptKind.TSX));
  if (parsed.parseDiagnostics.length) return diagnostic(parsed.parseDiagnostics[0], target, page, mount);
  const problem = preflight(parsed, target, question, localActions);
  if (problem) return problem;

  const {component, props, contract} = target;
  const files = new Map([
    [page, source],
    [mount, [
      `import ${component} from "./${target.module}";`,
      `import type {${props}} from "${contract}";`,
      `declare const props: ${props};`,
      desktop ? `const view: import("react").FunctionComponent<${props}> = ${component};` : '',
      `const screen = <${component} {...props} />;`,
    ].join('\n')],
  ]);
  const host = ts.createCompilerHost(options);
  const {readFile, fileExists} = host;
  host.fileExists = name => files.has(name) || fileExists(name);
  host.readFile = name => files.get(name) ?? readFile(name);
  const program = ts.createProgram([...files.keys()], options, host);
  const diagnostics = ts.getPreEmitDiagnostics(program);
  if (prepared && diagnostics.length) {
    const file = program.getSourceFile(page);
    const next = file && normalize(file, program.getTypeChecker(), diagnostics);
    if (next && next !== source) {
      const error = check(next, {question, desktop, review, localActions});
      if (!error) prepared(next);
      return error;
    }
  }
  const describe = d => diagnostic(d, target, page, mount, program);
  return diagnostics.length ? diagnostics.slice(0, 3).map(describe).join(' / ') : review ? contrastHint(parsed) : null;
}

function main(args) {
  // --prepare is opt-in. The caller supplies a disposable candidate, not a repo file.
  const prepare = args[0] === '--prepare';
  if (prepare) args = args.slice(1);
  const review = args[0] === '--review';
  if (review) args = args.slice(1);
  const question = args[0] === '--question';
  const desktop = args[0] === '--desktop';
  const index = question || desktop ? 1 : 0;
  const input = args[index];
  if (!input || args.length !== index + 1) return 'Usage: node onboard-check.mjs [--prepare] [--review] [--question|--desktop] FILE.tsx';
  const file = fs.statSync(input);
  if (!file.isFile() || file.size > limit) return '需要不超过 512 KiB 的 TSX 文件';
  const prepared = prepare ? code => fs.writeFileSync(input + '.prepared', code, {mode:0o600,flag:'wx'}) : undefined;
  return check(fs.readFileSync(input, 'utf8'), {question, desktop, review, prepared});
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  let issue;
  try { issue = main(process.argv.slice(2)); } catch { issue = '预检失败，检查文件和本地 TypeScript 环境'; }
  if (issue) {
    console.error(issue);
    process.exitCode = 1;
  } else {
    console.log('ONBOARD_OK');
  }
}
