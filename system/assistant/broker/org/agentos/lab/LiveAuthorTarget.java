// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** A read-only navigation candidate. The compiler proves JSX ownership; only
 * locally read, hash-matched source may supply code or surrounding context. */
record LiveAuthorTarget(String path, String hash, String id, String event, int start, int end,
                        String body, String context, List<String> cues, List<String> bindings) {
    private static final String SLOT = ">>>BODY<<<";
    private static final int CONTEXT = 1300;
    private static final Pattern LOCATION = Pattern.compile("([A-Za-z][A-Za-z_-]{2,47}) ([^\\s:]+):([1-9][0-9]{0,5})");
    private static final Pattern ID = Pattern.compile("\\btestID[\\t ]*=[\\t ]*([\"'])([A-Za-z][A-Za-z_-]{2,47})\\1");
    private static final Pattern ARROW = Pattern.compile("\\b(on[A-Z][A-Za-z0-9_]{0,45})\\s*=\\s*\\{\\s*\\(\\s*\\)\\s*=>\\s*\\z");
    private static final Pattern OTHER_TAG = Pattern.compile("</|/>|<[A-Za-z]");
    private static final Pattern BREAK = Pattern.compile("\\r\\n|[\\r\\n\\u2028\\u2029]");

    static List<LiveAuthorTarget> resolve(String path, String hash, String source,
                                          List<String> controls, JSONObject result) {
        if (source == null || source.isEmpty() || source.length() > LiveUiWorkspace.MAX_FILE_BYTES
                || path == null || !path.endsWith(".tsx") || hash == null || hash.length() != 64
                || controls == null || controls.isEmpty() || controls.size() > 12 || result == null
                || !Boolean.TRUE.equals(result.opt("ok")) || !(result.opt("errors") instanceof JSONArray errors)
                || errors.length() != 0 || !(result.opt("targets") instanceof JSONArray rows)
                || rows.length() == 0 || rows.length() > 24 || source.contains(SLOT)) return List.of();
        try {
            LiveUiWorkspace.checkPath(path);
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(source)) return List.of();
            byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > LiveUiWorkspace.MAX_FILE_BYTES || !hash.equals(HotPatchSigner.sha256Hex(bytes)))
                return List.of();
        } catch (Exception invalid) { return List.of(); }

        var expected = new HashMap<String,Integer>();
        var seen = new HashSet<String>();
        for (String hit : controls) {
            if (hit == null || hit.length() > 300) return List.of();
            var m = LOCATION.matcher(hit);
            if (!m.matches()) return List.of();
            String name = m.group(1);
            if (!seen.add(name)) expected.remove(name);
            else if (path.equals(m.group(2))) expected.put(name,Integer.parseInt(m.group(3)));
        }
        if (expected.isEmpty()) return List.of();
        var positions = new HashMap<String,Integer>();
        var stops = new HashMap<String,Integer>();
        var ids = ID.matcher(source);
        var breaks = BREAK.matcher(source);
        int line = 1;
        boolean next = breaks.find();
        while (ids.find()) {
            String name = ids.group(2);
            if (!expected.containsKey(name)) continue;
            while (next && breaks.end() <= ids.start()) {
                line++;
                next = breaks.find();
            }
            stops.put(name,ids.end());
            if (line != expected.get(name) || positions.putIfAbsent(name,ids.start()) != null)
                expected.remove(name);
        }
        var candidates = new ArrayList<LiveAuthorTarget>();
        var pairs = new HashSet<String>();
        var ambiguous = new HashSet<String>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.length() != 4 + (row.has("cues") ? 1 : 0) + (row.has("bindings") ? 1 : 0) || !(row.opt("id") instanceof String id)
                    || !(row.opt("event") instanceof String event) || !(row.opt("start") instanceof Integer start)
                    || !(row.opt("end") instanceof Integer end) || id.length() > 48 || event.length() > 48)
                return List.of();
            if (!expected.containsKey(id) || !positions.containsKey(id)) continue;
            if (!pairs.add(id + ":" + event)) ambiguous.add(id + ":" + event);
            if (start < 0 || end > source.length() || end <= start || end-start > 2600
                    || !boundary(source,start) || !boundary(source,end)) continue;
            var arrow = ARROW.matcher(source).region(Math.max(0,start-256),start);
            if (!arrow.find() || !event.equals(arrow.group(1))) continue;
            int close = end;
            while (close < source.length() && Character.isWhitespace(source.charAt(close))) close++;
            if (close == source.length() || source.charAt(close) != '}') continue;
            String body = source.substring(start,end);
            if (body.startsWith("{") && !body.endsWith("}")) continue;
            if (body.isBlank() || !body.equals(body.strip()) || source.indexOf(body) != start
                    || source.indexOf(body,start+1) != -1) continue;
            int idAt = positions.get(id);
            int idEnd = stops.get(id);
            if (idEnd <= arrow.start()) {
                if (OTHER_TAG.matcher(source).region(idEnd,arrow.start()).find()) continue;
            } else if (idAt <= close || OTHER_TAG.matcher(source).region(close+1,idAt).find()) continue;
            int from = Math.max(0,start-540);
            int to = Math.min(source.length(),end+CONTEXT-SLOT.length()-(start-from));
            if (!boundary(source,from)) from++;
            if (!boundary(source,to)) to--;
            if (idAt < from || idEnd > to) continue;
            String context = source.substring(from,start) + SLOT + source.substring(end,to);
            var cues = new ArrayList<String>();
            if (row.has("cues")) {
                JSONArray values = row.optJSONArray("cues");
                if (values == null || values.length()>4) return List.of();
                for (int j=0; j<values.length(); j++) {
                    if (!(values.opt(j) instanceof String cue) || !cue.matches("[a-zA-Z][a-zA-Z_-]{1,39}"))
                        return List.of();
                    if ((context.contains("\""+cue+"\"") || context.contains("'"+cue+"'")) && !cues.contains(cue))
                        cues.add(cue);
                }
            }
            var bindings = new ArrayList<String>();
            if (row.has("bindings")) {
                JSONArray entries = row.optJSONArray("bindings");
                if (entries == null || entries.length() > 6) return List.of();
                var properties = new HashSet<String>();
                boolean value = false, writer = false;
                for (int j=0; j<entries.length(); j++) {
                    JSONObject binding = entries.optJSONObject(j);
                    if (binding == null || binding.length()!=2 || !(binding.opt("prop") instanceof String prop)
                            || !(binding.opt("expr") instanceof String expr) || !properties.add(prop)
                            || !expr.matches("[a-zA-Z_$][a-zA-Z_$0-9]{0,47}(?:\\.[a-zA-Z_$][a-zA-Z_$0-9]{0,47}){0,3}"))
                        return List.of();
                    if (!source.contains(expr) || expr.length()>96 || expr.matches(".*(?:^|\\.)(?:__[^.]*|prototype|constructor)(?:\\.|$).*"))
                        return List.of();
                    if (prop.matches("value|checked|selected|text|selectedValue|selectedIndex|isChecked|isSelected")) value = true;
                    else if (prop.matches("onChange(?:[A-Z][A-Za-z]{0,23})?|onValueChange|onSelect")) writer = true;
                    else if (!prop.equals("ref")) return List.of();
                    bindings.add(prop+" = "+expr);
                }
                if (!value || !writer) return List.of();
            }
            candidates.add(new LiveAuthorTarget(path,hash,id,event,start,end,body,context,List.copyOf(cues),List.copyOf(bindings)));
        }
        candidates.removeIf(t -> ambiguous.contains(t.id+":"+t.event));
        return List.copyOf(candidates.subList(0,Math.min(candidates.size(),12)));
    }

    private static boolean boundary(String text, int pos) {
        return pos == text.length() || (!Character.isLowSurrogate(text.charAt(pos))
                && !(pos > 0 && text.charAt(pos) == '\n' && text.charAt(pos-1) == '\r'));
    }
}
