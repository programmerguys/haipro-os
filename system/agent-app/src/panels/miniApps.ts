/**
 * HaiPro Mini Apps: the wire client for the mini-app library and the sandbox bridge protocol.
 *
 * The library lives in the task service (`haipro` control, open-access `miniapps/<operation>`); this app
 * reaches it through the signed gateway action `miniapps` with `{operation, args}`. The gateway admits
 * only the reads and per-app storage (`MINIAPP_OPERATIONS`); publishing, rollback and archive stay with
 * the Agent.
 *
 * A mini app runs in the native `MiniAppActivity` WebView with network, cookies, file and content access
 * off. Its only capability is `window.haipro.storage`, defined by `BRIDGE_SHIM` below and injected into
 * the page by `wrapMiniAppHtml`. The shim talks to the native host through one `postMessage(string)`
 * channel; the host binds every call to the slug it opened, so a page can neither name another app's slug
 * nor reach any gateway action except its own storage.
 */
import {callAgent} from '../native/agent';

export const MINIAPP_OPERATIONS = ['list', 'read', 'storage/get', 'storage/set', 'storage/delete', 'storage/list'] as const;
export type MiniAppOperation = typeof MINIAPP_OPERATIONS[number];

/** Same rule as the task service (`MiniAppStore.SLUG`, no trailing or doubled hyphen). */
export const isMiniAppSlug = (value: unknown): value is string =>
  typeof value === 'string' && /^[a-z][a-z0-9-]{1,27}$/.test(value) && !value.endsWith('-') && !value.includes('--');

/** Same rule as the task service (`MiniAppStore.STORAGE_KEY`). */
export const isStorageKey = (value: unknown): value is string => typeof value === 'string' && /^[A-Za-z0-9_.:-]{1,128}$/.test(value);

export const MAX_VALUE_BYTES = 128 * 1024;

export interface MiniAppSummary {
  slug: string; title: string; subtitle: string; version: number; archived: boolean; updatedAt: number; bytes: number;
}
export interface MiniAppDocument {app: MiniAppSummary; version: number; html: string}

const object = (value: unknown): Record<string, unknown> =>
  value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
const text = (value: unknown): string => typeof value === 'string' ? value : '';
const count = (value: unknown): number => typeof value === 'number' && Number.isFinite(value) ? value : 0;

export function parseMiniApp(raw: unknown): MiniAppSummary | null {
  const value = object(raw);
  if (!isMiniAppSlug(value.slug)) return null;
  return {slug: value.slug, title: text(value.title) || value.slug, subtitle: text(value.subtitle), version: count(value.version),
    archived: value.archived === true, updatedAt: count(value.updatedAt), bytes: count(value.bytes)};
}

/** Live apps, most recently updated first. Malformed rows are dropped rather than shown half-parsed. */
export function parseMiniAppList(raw: unknown): MiniAppSummary[] {
  const apps = object(raw).apps;
  return (Array.isArray(apps) ? apps : []).map(parseMiniApp)
    .filter((app): app is MiniAppSummary => !!app && !app.archived)
    .sort((a, b) => b.updatedAt - a.updatedAt || a.slug.localeCompare(b.slug));
}

const miniapps = <T>(operation: MiniAppOperation, args: Record<string, unknown>) => callAgent<T>('miniapps', {operation, args});

export async function listMiniApps(): Promise<MiniAppSummary[]> {
  return parseMiniAppList(await miniapps<unknown>('list', {}));
}

export async function readMiniApp(slug: string): Promise<MiniAppDocument> {
  if (!isMiniAppSlug(slug)) throw new Error('MINIAPP_SLUG_INVALID');
  const value = object(await miniapps<unknown>('read', {slug}));
  const app = parseMiniApp(value.app);
  if (!app || typeof value.html !== 'string') throw new Error('MINIAPP_READ_INVALID');
  return {app, version: count(value.version), html: value.html};
}

// ---------------------------------------------------------------- sandbox bridge protocol

export const BRIDGE_METHODS = ['get', 'set', 'delete', 'list'] as const;
export type BridgeMethod = typeof BRIDGE_METHODS[number];
export interface BridgeRequest {id: number; method: BridgeMethod; key?: string; value?: string; prefix?: string}

/**
 * Validates one message from the page. Mirrors the native host's check (`MiniAppBridge.request`):
 * exactly `{id, method}` plus the method's own fields, nothing that could name a slug or an action.
 */
export function parseBridgeRequest(message: string): BridgeRequest {
  let raw: unknown;
  try { raw = JSON.parse(message); } catch { throw new Error('BRIDGE_REQUEST_INVALID'); }
  const value = object(raw);
  const id = value.id, method = value.method;
  if (typeof id !== 'number' || !Number.isSafeInteger(id) || id < 1) throw new Error('BRIDGE_REQUEST_INVALID');
  if (!BRIDGE_METHODS.includes(method as BridgeMethod)) throw new Error('BRIDGE_METHOD_UNSUPPORTED');
  const allowed: Record<BridgeMethod, string[]> = {get: ['key'], set: ['key', 'value'], delete: ['key'], list: ['prefix']};
  for (const field of Object.keys(value)) {
    if (field !== 'id' && field !== 'method' && !allowed[method as BridgeMethod].includes(field)) throw new Error('UNSUPPORTED_PARAMETER');
  }
  const request: BridgeRequest = {id, method: method as BridgeMethod};
  if (method !== 'list') {
    if (!isStorageKey(value.key)) throw new Error('MINIAPP_STORAGE_KEY_INVALID');
    request.key = value.key;
  }
  if (method === 'set') {
    if (typeof value.value !== 'string') throw new Error('MINIAPP_STORAGE_VALUE_INVALID');
    request.value = value.value;
  }
  if (method === 'list' && value.prefix !== undefined) {
    if (typeof value.prefix !== 'string' || !/^[A-Za-z0-9_.:-]{0,128}$/.test(value.prefix)) throw new Error('MINIAPP_STORAGE_KEY_INVALID');
    request.prefix = value.prefix;
  }
  return request;
}

/** The gateway call a validated request becomes, bound to the slug the host opened. */
export function bridgeGatewayParams(slug: string, request: BridgeRequest): {operation: MiniAppOperation; args: Record<string, unknown>} {
  if (!isMiniAppSlug(slug)) throw new Error('MINIAPP_SLUG_INVALID');
  const args: Record<string, unknown> = {slug};
  if (request.key !== undefined) args.key = request.key;
  if (request.value !== undefined) args.value = request.value;
  if (request.prefix !== undefined) args.prefix = request.prefix;
  return {operation: `storage/${request.method}` as MiniAppOperation, args};
}

/**
 * The page-side `window.haipro` object. Values are JSON: `set` serializes, `get` parses (a value that is
 * not JSON comes back as its string). Each call resolves or rejects with an `Error` whose `code` is the
 * task service's error code; a reply that never comes rejects with `BRIDGE_TIMEOUT` after 10 s.
 * The native handle is captured and removed from `window` before any page script runs.
 */
export const BRIDGE_SHIM = `(function () {
  'use strict';
  var native = window.__haiproNative;
  try { delete window.__haiproNative; } catch (e) { window.__haiproNative = undefined; }
  if (!native || typeof native.postMessage !== 'function') return;
  var pending = {}, next = 0;
  function call(method, fields) {
    return new Promise(function (resolve, reject) {
      var id = ++next, message = {id: id, method: method};
      for (var name in fields) if (Object.prototype.hasOwnProperty.call(fields, name) && fields[name] !== undefined) message[name] = fields[name];
      var timer = setTimeout(function () { delete pending[id]; var e = new Error('BRIDGE_TIMEOUT'); e.code = 'BRIDGE_TIMEOUT'; reject(e); }, 10000);
      pending[id] = {resolve: resolve, reject: reject, timer: timer};
      native.postMessage(JSON.stringify(message));
    });
  }
  Object.defineProperty(window, '__haiproBridgeReply', {configurable: false, writable: false, value: function (raw) {
    var reply; try { reply = JSON.parse(raw); } catch (e) { return; }
    var entry = reply && pending[reply.id]; if (!entry) return;
    delete pending[reply.id]; clearTimeout(entry.timer);
    if (reply.ok) entry.resolve(reply.result);
    else { var error = new Error(String(reply.code || 'BRIDGE_FAILED')); error.code = String(reply.code || 'BRIDGE_FAILED'); entry.reject(error); }
  }});
  function decode(value) { if (value === null || value === undefined) return null; try { return JSON.parse(value); } catch (e) { return value; } }
  var storage = Object.freeze({
    get: function (key) { return call('get', {key: key}).then(function (r) { return r && r.found ? decode(r.value) : null; }); },
    set: function (key, value) {
      var encoded; try { encoded = JSON.stringify(value === undefined ? null : value); } catch (e) { return Promise.reject(e); }
      return call('set', {key: key, value: encoded}).then(function () { return undefined; });
    },
    delete: function (key) { return call('delete', {key: key}).then(function (r) { return !!(r && r.deleted); }); },
    list: function (prefix) { return call('list', {prefix: prefix}).then(function (r) { return (r && r.keys || []).map(function (k) { return k.key; }); }); }
  });
  Object.defineProperty(window, 'haipro', {configurable: false, writable: false, value: Object.freeze({storage: storage})});
})();`;

/**
 * The document the sandbox loads: the shim first, so `haipro.storage` exists before the app's own
 * scripts, and the app's markup unchanged. The shim goes right after `<head>` (or `<html>`) to keep a
 * leading doctype in place; a fragment without either just gets it in front.
 */
export function wrapMiniAppHtml(html: string): string {
  const tag = `<script>${BRIDGE_SHIM}</script>`;
  const head = /<head(\s[^>]*)?>/i.exec(html);
  if (head) return html.slice(0, head.index + head[0].length) + tag + html.slice(head.index + head[0].length);
  const root = /<html(\s[^>]*)?>/i.exec(html);
  if (root) return html.slice(0, root.index + root[0].length) + `<head>${tag}</head>` + html.slice(root.index + root[0].length);
  return tag + html;
}
