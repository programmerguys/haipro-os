// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;

/** Synthetic test bindings only. These never modify the checked source, production
 * globals or real application handlers. Only the private isolated VM gets this setup. */
final class LiveAuthorObservers {
    private LiveAuthorObservers() {}
    private static final Set<String> FORBIDDEN = Set.of("globalThis","observed","eval","prototype","constructor");

    static List<String> paths(JSONArray calls) throws IOException {
        if (calls == null) return List.of();
        if (calls.length() > 8) throw invalid();
        var names = new HashSet<String>();
        var result = new ArrayList<String>();
        for (int i = 0; i < calls.length(); i++) {
            if (!(calls.opt(i) instanceof String path) || path.length() > 195) throw invalid();
            String[] parts = path.split("\\.", -1);
            if (parts.length > 4 || !names.add(parts[parts.length - 1])) throw invalid();
            for (String part : parts) {
                if (!part.matches("[a-zA-Z_$][a-zA-Z0-9_$]{0,47}") || part.startsWith("__")
                        || FORBIDDEN.contains(part)) throw invalid();
            }
            for (String prior : result)
                if (prior.startsWith(path + ".") || path.startsWith(prior + ".")) throw invalid();
            result.add(path);
        }
        return List.copyOf(result);
    }

    private static IOException invalid() { return new IOException("LIVE_AUTHOR_INVALID_TEST"); }

    static String leaf(String path) { return path.substring(path.lastIndexOf('.') + 1); }

    /** Install functions on their actual receivers, never on a guessed global alias.
     * The fixture still supplies the data and the independent expected outcome. */
    static String setup(List<String> paths, String fixture) {
        if (paths.isEmpty()) return fixture;
        StringBuilder code = new StringBuilder(fixture).append("\n;(()=>{\n")
                .append("const latest=Object.create(null),view=Object.create(null),freeze=Object.freeze;\n");
        for (String path : paths) {
            String target = "globalThis." + path;
            String key = "latest." + leaf(path);
            // Do not attach functions to inherited objects. Every intermediate
            // value must be an own property supplied by the synthetic fixture.
            String owner = "globalThis";
            for (int dot = path.indexOf('.'); dot >= 0; dot = path.indexOf('.',dot + 1)) {
                String parent = "globalThis." + path.substring(0,dot);
                String name = parent.substring(owner.length()+1);
                code.append("if(!Object.prototype.hasOwnProperty.call(").append(owner)
                        .append(",'").append(name).append("'))throw Error();\n");
                owner = parent;
            }
            code.append(key).append("=freeze([]);\n")
                    .append("Object.defineProperty(view,'").append(leaf(path))
                    .append("',{enumerable:true,get:()=>").append(key).append("});\n")
                    .append(target).append("=(...args)=>{").append(key).append("=freeze(args);};\n");
        }
        return code.append("Object.defineProperty(globalThis,'observed',")
                .append("{value:freeze(view),writable:false,configurable:false});\n})();\n").toString();
    }
}
