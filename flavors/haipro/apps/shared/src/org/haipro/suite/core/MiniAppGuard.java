package org.haipro.suite.core;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * The HaiPro Tools sandbox protocol, kept byte-compatible with the Taku Agent's {@code MiniAppActivity}
 * ({@code MiniAppBridge.kt} and {@code BRIDGE_SHIM} in {@code src/panels/miniApps.ts}) so one mini app runs
 * the same in both hosts.
 *
 * <p>A page sends {@code {id, method, key?, value?, prefix?}}. Whatever it sends, the only call it can become
 * is one {@code miniapps/storage/<method>} on the slug this host opened; unknown fields (a {@code slug}, an
 * {@code action}, an {@code op}) are refused, never ignored, so a page can never address another app.
 */
public final class MiniAppGuard {
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9-]{1,27}");
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9_.:-]{0,128}");
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "get", Set.of("key"), "set", Set.of("key", "value"), "delete", Set.of("key"), "list", Set.of("prefix"));
    public static final int MAX_MESSAGE = 300_000;
    /** The open-access provider caps one request at 48,000 characters ({@code AgentGatewayProtocol.MAX_REQUEST}). */
    public static final int MAX_REQUEST = 48_000;

    /** A refused page message; {@link #code} goes back to the page as the rejection's {@code code}. */
    public static final class Refused extends Exception {
        public final String code;
        public Refused(String code) { super(code); this.code = code; }
    }

    /** One validated storage call: the open-access method and its flat arguments. */
    public static final class Call {
        public final String method;
        public final JSONObject args;
        Call(String method, JSONObject args) { this.method = method; this.args = args; }
    }

    private MiniAppGuard() {}

    public static boolean isSlug(String value) {
        return value != null && SLUG.matcher(value).matches() && !value.endsWith("-") && !value.contains("--");
    }

    /** The request id, or 0 when the message has none (its reply could not be routed and is dropped). */
    public static long id(String message) {
        try {
            Object value = new JSONObject(message).opt("id");
            if (value instanceof Number n && n.doubleValue() == n.longValue() && n.longValue() > 0) return n.longValue();
        } catch (Exception malformed) { /* no id */ }
        return 0;
    }

    /** Validates one page message and binds it to {@code slug}. */
    public static Call request(String slug, String message) throws Refused {
        if (!isSlug(slug)) throw new Refused("MINIAPP_SLUG_INVALID");
        if (message == null || message.length() > MAX_MESSAGE) throw new Refused("BRIDGE_REQUEST_TOO_LARGE");
        JSONObject input;
        try { input = new JSONObject(message); } catch (Exception malformed) { throw new Refused("BRIDGE_REQUEST_INVALID"); }
        if (id(message) <= 0) throw new Refused("BRIDGE_REQUEST_INVALID");
        if (!(input.opt("method") instanceof String method)) throw new Refused("BRIDGE_METHOD_UNSUPPORTED");
        Set<String> allowed = FIELDS.get(method);
        if (allowed == null) throw new Refused("BRIDGE_METHOD_UNSUPPORTED");
        for (Iterator<String> keys = input.keys(); keys.hasNext(); ) {
            String field = keys.next();
            if (!field.equals("id") && !field.equals("method") && !allowed.contains(field)) throw new Refused("UNSUPPORTED_PARAMETER");
        }
        JSONObject args = new JSONObject();
        try {
            args.put("slug", slug);
            if (!method.equals("list")) {
                if (!(input.opt("key") instanceof String key) || !KEY.matcher(key).matches()) throw new Refused("MINIAPP_STORAGE_KEY_INVALID");
                args.put("key", key);
            }
            if (method.equals("set")) {
                if (!(input.opt("value") instanceof String value)) throw new Refused("MINIAPP_STORAGE_VALUE_INVALID");
                args.put("value", value);
            }
            if (method.equals("list") && input.has("prefix")) {
                if (!(input.opt("prefix") instanceof String prefix) || !PREFIX.matcher(prefix).matches()) throw new Refused("MINIAPP_STORAGE_KEY_INVALID");
                args.put("prefix", prefix);
            }
        } catch (Refused refused) {
            throw refused;
        } catch (Exception impossible) {
            throw new Refused("BRIDGE_REQUEST_INVALID");
        }
        if (args.toString().length() > MAX_REQUEST) throw new Refused("MINIAPP_STORAGE_VALUE_TOO_LARGE");
        return new Call("miniapps/storage/" + method, args);
    }

    /** The page's reply from an open-access envelope. */
    public static String reply(long id, Envelope envelope) {
        if (!envelope.ok || envelope.result == null) return failure(id, envelope.ok ? "GATEWAY_UNAVAILABLE" : envelope.code);
        try { return new JSONObject().put("id", id).put("ok", true).put("result", envelope.result).toString(); }
        catch (Exception impossible) { return failure(id, "GATEWAY_UNAVAILABLE"); }
    }

    public static String failure(long id, String code) {
        try { return new JSONObject().put("id", id).put("ok", false).put("code", Envelope.code(code)).toString(); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /** The same page-side shim as the Taku Agent: {@code window.haipro.storage}, native handle removed first. */
    public static final String SHIM = "(function () {\n"
            + "  'use strict';\n"
            + "  var native = window.__haiproNative;\n"
            + "  try { delete window.__haiproNative; } catch (e) { window.__haiproNative = undefined; }\n"
            + "  if (!native || typeof native.postMessage !== 'function') return;\n"
            + "  var pending = {}, next = 0;\n"
            + "  function call(method, fields) {\n"
            + "    return new Promise(function (resolve, reject) {\n"
            + "      var id = ++next, message = {id: id, method: method};\n"
            + "      for (var name in fields) if (Object.prototype.hasOwnProperty.call(fields, name) && fields[name] !== undefined) message[name] = fields[name];\n"
            + "      var timer = setTimeout(function () { delete pending[id]; var e = new Error('BRIDGE_TIMEOUT'); e.code = 'BRIDGE_TIMEOUT'; reject(e); }, 10000);\n"
            + "      pending[id] = {resolve: resolve, reject: reject, timer: timer};\n"
            + "      native.postMessage(JSON.stringify(message));\n"
            + "    });\n"
            + "  }\n"
            + "  Object.defineProperty(window, '__haiproBridgeReply', {configurable: false, writable: false, value: function (raw) {\n"
            + "    var reply; try { reply = JSON.parse(raw); } catch (e) { return; }\n"
            + "    var entry = reply && pending[reply.id]; if (!entry) return;\n"
            + "    delete pending[reply.id]; clearTimeout(entry.timer);\n"
            + "    if (reply.ok) entry.resolve(reply.result);\n"
            + "    else { var error = new Error(String(reply.code || 'BRIDGE_FAILED')); error.code = String(reply.code || 'BRIDGE_FAILED'); entry.reject(error); }\n"
            + "  }});\n"
            + "  function decode(value) { if (value === null || value === undefined) return null; try { return JSON.parse(value); } catch (e) { return value; } }\n"
            + "  var storage = Object.freeze({\n"
            + "    get: function (key) { return call('get', {key: key}).then(function (r) { return r && r.found ? decode(r.value) : null; }); },\n"
            + "    set: function (key, value) {\n"
            + "      var encoded; try { encoded = JSON.stringify(value === undefined ? null : value); } catch (e) { return Promise.reject(e); }\n"
            + "      return call('set', {key: key, value: encoded}).then(function () { return undefined; });\n"
            + "    },\n"
            + "    delete: function (key) { return call('delete', {key: key}).then(function (r) { return !!(r && r.deleted); }); },\n"
            + "    list: function (prefix) { return call('list', {prefix: prefix}).then(function (r) { return (r && r.keys || []).map(function (k) { return k.key; }); }); }\n"
            + "  });\n"
            + "  Object.defineProperty(window, 'haipro', {configurable: false, writable: false, value: Object.freeze({storage: storage})});\n"
            + "})();";

    private static final Pattern HEAD = Pattern.compile("<head(\\s[^>]*)?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML = Pattern.compile("<html(\\s[^>]*)?>", Pattern.CASE_INSENSITIVE);

    /** The shim right after {@code <head>} (or {@code <html>}), so a leading doctype stays in place. */
    public static String wrap(String html) {
        String tag = "<script>" + SHIM + "</script>";
        Matcher head = HEAD.matcher(html);
        if (head.find()) return html.substring(0, head.end()) + tag + html.substring(head.end());
        Matcher root = HTML.matcher(html);
        if (root.find()) return html.substring(0, root.end()) + "<head>" + tag + "</head>" + html.substring(root.end());
        return tag + html;
    }
}
