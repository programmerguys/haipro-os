// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Presentation only. Never copies example code into the proposed splice.
 * Interpret the compiler's first complete call chain in its relevance order.
 * Preserve raw examples when there is no simple, independent data read. */
final class LiveAuthorExamples {
    private LiveAuthorExamples() {}
    private static final String ID = "[a-zA-Z_$][a-zA-Z0-9_$]{0,47}";
    private static final String PATH = ID + "(?:\\." + ID + "){0,5}";
    private static final Pattern CALL = Pattern.compile("const\\s+(" + ID + ")\\s*=\\s*" + PATH
            + "\\(\\s*(" + PATH + "(?:\\s*,\\s*" + PATH + "){0,7})\\s*\\);?");
    private static final Pattern EFFECT = Pattern.compile(ID + "(?:\\??\\." + ID + "){0,5}(?:\\?\\.)?\\(.*\\);?");

    private static final Pattern REF_METHOD = Pattern.compile("(" + ID + "\\.current\\?\\." + ID + ")(?:\\?\\.)?\\(\\);?");

    /** Only compiler-selected rows outside the edited region have survived
     * LiveAuthorTypes.contextLines and the broker's line and size checks. */
    static String project(Map<Integer,String> lines, JSONArray order, JSONArray bindings) {
        if (bindings == null || bindings.length() != 1 || order == null || order.length() > 10) return "";
        JSONObject binding = bindings.optJSONObject(0);
        if (binding == null || !(binding.opt("line") instanceof Integer row)
                || !(binding.opt("name") instanceof String name) || !name.matches(ID) || name.startsWith("__"))
            return "";
        String read = lines.getOrDefault(row,"").strip();
        if (!read.matches("const\\s+" + Pattern.quote(name) + "\\s*=\\s*.+")) return "";
        JSONArray members = binding.optJSONArray("members");
        if (members == null || members.length() < 1 || members.length() > 8) return "";
        var fields = new LinkedHashSet<String>();
        for (int i = 0; i < members.length(); i++) {
            if (!(members.opt(i) instanceof String field) || !field.matches(ID) || field.startsWith("__")) return "";
            fields.add(name + "." + field);
        }
        for (int i = 0; i < order.length(); i++) {
            if (!(order.opt(i) instanceof Integer at) || at.equals(row)) continue;
            var match = CALL.matcher(lines.getOrDefault(at, "").strip());
            if (!match.matches() || match.group(1).equals(name)) continue;
            var calls = new ArrayList<String>();
            var refMethods = new LinkedHashSet<String>();
            boolean contiguous = true;
            var resultUse = Pattern.compile("(?<![\\w$.])" + Pattern.quote(match.group(1)) + "(?![\\w$])");
            for (int j = i + 1; j < order.length() && j <= i + 4; j++) {
                if (!(order.opt(j) instanceof Integer next) || next != at + j - i) break;
                String call = lines.getOrDefault(next,"").strip();
                if (!EFFECT.matcher(call).matches()) break;
                if (contiguous && resultUse.matcher(call).find()) {
                    calls.add(call);
                } else {
                    contiguous = false;
                    // A subsequent ref method can be relevant to the UI. Expose only
                    // its property path, never an instruction to invoke it.
                    var ref = REF_METHOD.matcher(call);
                    if (ref.matches()) refMethods.add(ref.group(1));
                }
            }
            if (calls.isEmpty()) continue;
            String guide = "Inputs already in scope: " + match.group(2)
                    + "\nAvailable state read from a sibling. The local is not in scope yet:\n" + read
                    + "\nObserved fields of this local: " + String.join(", ", fields)
                    + "\nRead-only examples of calls receiving a computed value. Only use effects the owner requested or the current handler already has:\n"
                    + String.join("\n",calls);
            if (!refMethods.isEmpty())
                guide += "\nOptional ref methods, only if required by the request: " + String.join(", ",refMethods);
            if (guide.length() <= 1800) return guide;
        }
        return "";
    }
}
