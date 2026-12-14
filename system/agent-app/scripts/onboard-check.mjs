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
const packages = new Set(['react', 'react-native', 'react-native-svg']);
const forbidden = new Set([
  'fetch', 'XMLHttpRequest', 'WebSocket', 'EventSource', 'WebView', 'Worker', 'navigator', 'window',
  'document', 'global', 'globalThis', 'process', 'localStorage', 'sessionStorage', 'AsyncStorage',
  'NativeModules', 'NativeEventEmitter', 'TurboModuleRegistry', 'DeviceEventEmitter', 'AppRegistry',
  'requireNativeComponent', 'codegenNativeComponent', 'UIManager', 'Linking', 'Clipboard', 'PermissionsAndroid',
  'Share', 'Settings', 'DevSettings', 'CameraRoll', 'PushNotificationIOS', 'Networking', 'FileReader',
  'SvgUri', 'SvgCssUri', 'SvgFromUri', 'SvgXml', 'SvgCss', 'SvgFromXml', 'prefetch', 'getSizeWithHeaders',
  'eval', 'Function', 'require', '__r', 'module', 'exports', 'console',
]);
const jpeg = /^data:image\/jpeg;base64,\/9j\/[a-z0-9+/]{12,}={0,2}$/i;
const approvedImage = value => value.length <= 130000 && jpeg.test(value);
const external = /\b(?:https?|ftp|file|intent|javascript|blob|content):(?:\/|\\)|^\s*data:|livephoto:/i;

// A desktop can use the app host or implement its own local interactions.
function hasAction(node) {
  if (ts.isCallExpression(node) || ts.isPostfixUnaryExpression(node) ||
      (ts.isBinaryExpression(node) && ts.isAssignmentOperator(node.operatorToken.kind))) return true;
  return ts.forEachChild(node, hasAction);
}

function interactive(node) {
  if (ts.isJsxSpreadAttribute(node)) {
    return ts.isPropertyAccessExpression(node.expression) && node.expression.name.text === 'panHandlers';
  }
  if (!ts.isJsxAttribute(node) || !/^on(Press|LongPress|Change|ValueChange|SubmitEditing|Touch|Responder|AccessibilityAction)/.test(node.name.text)) {
    return false;
  }
  const fn = node.initializer?.expression;
  if (!fn || fn.kind === ts.SyntaxKind.NullKeyword) return false;
  if (ts.isIdentifier(fn)) return fn.text !== 'undefined';
  return ts.isPropertyAccessExpression(fn) || hasAction(fn);
}

function preflight(file, target, question) {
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
    if (target === home && interactive(node)) control = true;
    if (ts.isImportDeclaration(node)) {
      const name = node.moduleSpecifier.text;
      const clause = node.importClause;
      if (name === target.contract) {
        const bindings = clause?.namedBindings;
        if (!bindings || clause.name || !ts.isNamedImports(bindings) || !bindings.elements.length
            || !bindings.elements.every(e => (clause.isTypeOnly || e.isTypeOnly) && (e.propertyName ?? e.name).text === target.props)) {
          return requiredImport;
        }
        contract = true;
      } else if (!packages.has(name) || !clause) {
        return '仅可导入 react、react-native、react-native-svg 和 ' + target.contract + ' 类型';
      }
    }
    if (ts.isImportEqualsDeclaration(node) || ts.isImportTypeNode(node) || ts.isModuleDeclaration(node)
        || node.kind === ts.SyntaxKind.ImportKeyword || (ts.isExportDeclaration(node) && node.moduleSpecifier)) {
      return '不要动态加载、外部导出或声明外部模块';
    }
    if (ts.isIdentifier(node)) {
      if (forbidden.has(node.text)) return '不要调用网络、设备接口、原生模块、日志或动态代码';
      if (!ts.isBindingElement(node.parent) && (target !== home || !ts.isDeclarationName(node))) names.add(node.text);
    }
    if (ts.isBindingElement(node) && ts.isIdentifier(node.name) && node.propertyName) {
      aliases.set(node.name.text, node.propertyName.text);
    }
    if (ts.isStringLiteralLike(node) || ts.isTemplateLiteralToken(node)) {
      if (external.test(node.text) && !approvedImage(node.text)) return '图片只能使用本轮提供的 JPEG，不能写外部地址';
      if (ts.isElementAccessExpression(node.parent) && forbidden.has(node.text)) return '不要间接调用设备或网络接口';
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

// Do not print TS messageText. Diagnostics can contain answers, source fragments or photo bytes.
function diagnostic(d, target, page, mount) {
  if (d.file?.fileName === mount) return '请默认导出接收 ' + target.props + ' 的 React 组件';
  const pos = d.file?.fileName === page && d.start !== undefined ? d.file.getLineAndCharacterOfPosition(d.start) : null;
  const hint = ({
    2304: '名称未定义', 2305: '导入项不存在', 2322: '赋值类型不匹配', 2339: '属性不存在',
    2345: '参数类型不匹配', 2551: '该属性在当前版本不存在', 2554: '请检查参数数量',
    2769: '组件属性或调用参数不匹配', 7006: '请显式注明参数类型',
  })[d.code] ?? '请修正 TSX 语法和类型';
  return 'TS' + d.code + (pos ? ' L' + (pos.line + 1) + ':' + (pos.character + 1) : '') + ' ' + hint;
}

export function check(source, {question = false, desktop = false} = {}) {
  if (question && desktop) return '桌面不需要回答问题';
  if (!source.trim() || Buffer.byteLength(source) > limit) return '源码为空或超出 512 KiB';
  const target = desktop ? home : setup;
  const folder = path.join(root, 'src', target.dir);
  const page = path.join(folder, target.module + '.tsx');
  const mount = path.join(folder, 'CheckGenerated' + target.component + '.tsx');
  const describe = d => diagnostic(d, target, page, mount);
  const parsed = ts.createSourceFile(page, source, options.target, true, ts.ScriptKind.TSX);
  if (parsed.parseDiagnostics.length) return describe(parsed.parseDiagnostics[0]);
  const problem = preflight(parsed, target, question);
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
  return diagnostics.length ? diagnostics.slice(0, 3).map(describe).join(' / ') : null;
}

function main(args) {
  const question = args[0] === '--question';
  const desktop = args[0] === '--desktop';
  const index = question || desktop ? 1 : 0;
  const input = args[index];
  if (!input || args.length !== index + 1) return 'Usage: node onboard-check.mjs [--question|--desktop] FILE.tsx';
  const file = fs.statSync(input);
  if (!file.isFile() || file.size > limit) return '需要不超过 512 KiB 的 TSX 文件';
  return check(fs.readFileSync(input, 'utf8'), {question, desktop});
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
