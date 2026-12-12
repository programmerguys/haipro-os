// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.policy;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Host-side entry to the kernel ({@code haipro live policy …} runs this through
 * {@code flavors/haipro/liveos/cli/policy.py}). Every command prints JSON on stdout.
 *
 * <pre>
 *   lint    [--spec DIR] [--port PORT.json] FILE…     tables or ports; exit 0 when all pass, 1 otherwise
 *   replay  --port P --trace T --recorded R --candidate C   haipro.policy-replay/1 report; exit 0
 *   diff    [--spec DIR] [--port P] A.json B.json     rule-level differences; exit 0 same, 1 different
 *   gen-builtins --spec DIR --out Builtins.java [--check]   exit 1 when --check finds drift
 * </pre>
 * Without {@code --port}, a table's port is {@code DIR/ports/<port.id>.json}. Exit 2 is a usage or I/O error.
 */
public final class PolicyCli {
    private PolicyCli() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.println("usage: PolicyCli lint|replay|diff|gen-builtins …");
            return 2;
        }
        Map<String, String> opts = new LinkedHashMap<>();
        List<String> files = new ArrayList<>();
        LinkedHashSet<String> flags = new LinkedHashSet<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--check")) {
                flags.add(a);
            } else if (a.startsWith("--")) {
                if (i + 1 >= args.length) {
                    err.println("missing value for " + a);
                    return 2;
                }
                opts.put(a.substring(2), args[++i]);
            } else {
                files.add(a);
            }
        }
        try {
            switch (args[0]) {
                case "lint": return lint(opts, files, out);
                case "replay": return replay(opts, out);
                case "diff": return diff(opts, files, out);
                case "gen-builtins": return genBuiltins(opts, flags.contains("--check"), out, err);
                default:
                    err.println("unknown command " + args[0]);
                    return 2;
            }
        } catch (IOException e) {
            err.println("error: " + e.getMessage());
            return 2;
        } catch (PolicyRejected r) {
            LinkedHashMap<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("code", r.code);
            m.put("detail", r.detail);
            out.println(MiniJson.write(m, 2));
            return 1;
        }
    }

    // ---- lint ---------------------------------------------------------------------------------------------------------

    private static int lint(Map<String, String> opts, List<String> files, PrintStream out) throws IOException {
        if (files.isEmpty()) throw new IOException("lint needs at least one file");
        List<Object> results = new ArrayList<>();
        boolean allOk = true;
        for (String f : files) {
            LinkedHashMap<String, Object> r = new LinkedHashMap<>();
            r.put("file", f);
            byte[] bytes = Files.readAllBytes(Paths.get(f));
            try {
                if (PortSpec.SCHEMA.equals(peek(bytes, "schema"))) {
                    PortSpec port = PortSpec.parse(bytes);
                    r.put("ok", true);
                    r.put("kind", "port");
                    r.put("id", port.id);
                    r.put("abi", (long) port.abi);
                } else {
                    PortSpec port = portFor(opts, bytes);
                    PolicyTable t = PolicyParser.parse(bytes, port);
                    r.put("ok", true);
                    r.put("kind", t.kind);
                    r.put("id", t.id);
                    r.put("digest", t.digest);
                    r.put("seq", t.seq);
                    if (t.fsm != null) r.put("rules", (long) t.fsm.rules.length);
                }
            } catch (PolicyRejected e) {
                allOk = false;
                r.put("ok", false);
                r.put("code", e.code);
                r.put("detail", e.detail);
            }
            results.add(r);
        }
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("ok", allOk);
        m.put("results", results);
        out.println(MiniJson.write(m, 2));
        return allOk ? 0 : 1;
    }

    /** Best-effort read of a top-level string (or {@code port.id}) without validating; null if unreadable. */
    private static String peek(byte[] bytes, String key) {
        try {
            Object root = MiniJson.parse(bytes, PolicyParser.MAX_BYTES);
            if (!(root instanceof Map)) return null;
            Object v = ((Map<?, ?>) root).get(key);
            if ("port.id".equals(key)) {
                Object port = ((Map<?, ?>) root).get("port");
                v = port instanceof Map ? ((Map<?, ?>) port).get("id") : null;
            }
            return v instanceof String ? (String) v : null;
        } catch (PolicyRejected e) {
            return null;
        }
    }

    private static PortSpec portFor(Map<String, String> opts, byte[] table) throws IOException, PolicyRejected {
        if (opts.containsKey("port")) return PortSpec.parse(Files.readAllBytes(Paths.get(opts.get("port"))));
        if (!opts.containsKey("spec")) throw new IOException("--port or --spec is required");
        String id = peek(table, "port.id");
        if (id == null) id = peek(table, "id");
        if (id == null) {
            // Let the parser say what is wrong with the table, against any port.
            MiniJson.parse(table, PolicyParser.MAX_BYTES);
            throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "$.port.id is missing");
        }
        Path p = Paths.get(opts.get("spec"), "ports", id + ".json");
        if (!id.matches("[a-z][a-z0-9.-]{0,95}") || !Files.isRegularFile(p)) {
            throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "no port spec for \"" + PolicyParser.clip(id) + "\" under " + opts.get("spec"));
        }
        return PortSpec.parse(Files.readAllBytes(p));
    }

    // ---- replay -------------------------------------------------------------------------------------------------------

    private static int replay(Map<String, String> opts, PrintStream out) throws IOException, PolicyRejected {
        for (String k : new String[] {"port", "trace", "recorded", "candidate"}) {
            if (!opts.containsKey(k)) throw new IOException("replay needs --" + k);
        }
        PortSpec port = PortSpec.parse(Files.readAllBytes(Paths.get(opts.get("port"))));
        PolicyTable recorded = PolicyParser.parse(Files.readAllBytes(Paths.get(opts.get("recorded"))), port);
        PolicyTable candidate = PolicyParser.parse(Files.readAllBytes(Paths.get(opts.get("candidate"))), port);
        byte[] bytes = Files.readAllBytes(Paths.get(opts.get("trace")));
        if ("decision".equals(port.kind)) {
            out.println(MiniJson.write(PolicyReplay.Decisions.replay(PolicyReplay.Decisions.read(bytes, port),
                    Map.of(recorded.digest, recorded), candidate, opts.get("trace-id")), 2));
        } else {
            if (opts.containsKey("trace-id")) throw new IOException("--trace-id only applies to a decision");
            out.println(PolicyReplay.run(bytes, port, recorded, candidate).toJson());
        }
        return 0;
    }

    // ---- diff ---------------------------------------------------------------------------------------------------------

    private static int diff(Map<String, String> opts, List<String> files, PrintStream out) throws IOException, PolicyRejected {
        if (files.size() != 2) throw new IOException("diff needs two tables");
        byte[] a = Files.readAllBytes(Paths.get(files.get(0)));
        byte[] b = Files.readAllBytes(Paths.get(files.get(1)));
        PortSpec port = portFor(opts, a);
        Map<String, Object> d = diff(PolicyParser.parse(a, port), PolicyParser.parse(b, port));
        out.println(MiniJson.write(d, 2));
        return Boolean.TRUE.equals(d.get("same")) ? 0 : 1;
    }

    /** Rule-level difference of two tables of the same port. */
    public static Map<String, Object> diff(PolicyTable a, PolicyTable b) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id);
        m.put("a", a.digest);
        m.put("b", b.digest);
        m.put("same", a.digest.equals(b.digest));
        if (a.fsm == null || b.fsm == null) {
            m.put("a.table", MiniJson.parseQuiet(a.canonicalBytes()));
            m.put("b.table", MiniJson.parseQuiet(b.canonicalBytes()));
            return m;
        }
        PolicyTable.Fsm fa = a.fsm, fb = b.fsm;
        m.put("states", setDiff(java.util.Arrays.asList(fa.states), java.util.Arrays.asList(fb.states)));
        if (fa.initial != fb.initial || !fa.states[fa.initial].equals(fb.states[fb.initial])) {
            m.put("initial", map("a", fa.states[fa.initial], "b", fb.states[fb.initial]));
        }
        LinkedHashMap<String, Object> flags = new LinkedHashMap<>();
        List<String> added = new ArrayList<>(), removed = new ArrayList<>(), changed = new ArrayList<>();
        for (int i = 0; i < fa.flagNames.length; i++) {
            Integer j = fb.flagIndex.get(fa.flagNames[i]);
            if (j == null) removed.add(fa.flagNames[i]);
            else if (((fa.flagDefaults >> i) & 1) != ((fb.flagDefaults >> j) & 1)) changed.add(fa.flagNames[i]);
        }
        for (String f : fb.flagNames) if (!fa.flagIndex.containsKey(f)) added.add(f);
        flags.put("added", new ArrayList<Object>(added));
        flags.put("removed", new ArrayList<Object>(removed));
        flags.put("defaultChanged", new ArrayList<Object>(changed));
        m.put("flags", flags);
        List<String> ra = opList(a.port, fa.resetOps, fa.resetArgs), rb = opList(b.port, fb.resetOps, fb.resetArgs);
        if (!ra.equals(rb)) m.put("resetOps", map("a", new ArrayList<Object>(ra), "b", new ArrayList<Object>(rb)));
        LinkedHashMap<String, Object> events = new LinkedHashMap<>();
        for (int e = 0; e < a.port.eventCount(); e++) {
            List<String> la = ruleTexts(fa.byEvent[e]), lb = ruleTexts(fb.byEvent[e]);
            if (la.equals(lb)) continue;
            events.put(a.port.eventName(e), lcsDiff(la, lb));
        }
        m.put("events", events);
        return m;
    }

    private static List<String> opList(PortSpec port, int[] ops, long[] args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ops.length; i++) {
            out.add(port.opTypes[ops[i]] == PortSpec.T_NONE ? port.ops[ops[i]] : port.ops[ops[i]] + ":" + args[i]);
        }
        return out;
    }

    private static List<String> ruleTexts(PolicyTable.Rule[] rules) {
        List<String> out = new ArrayList<>();
        for (PolicyTable.Rule r : rules) out.add(new String(MiniJson.canonical(r.source), StandardCharsets.UTF_8));
        return out;
    }

    private static Map<String, Object> setDiff(List<String> a, List<String> b) {
        List<Object> added = new ArrayList<>(), removed = new ArrayList<>();
        for (String s : b) if (!a.contains(s)) added.add(s);
        for (String s : a) if (!b.contains(s)) removed.add(s);
        return map("added", added, "removed", removed);
    }

    /** Longest-common-subsequence edit script, in order: {@code "- rule"}, {@code "+ rule"}, {@code "  rule"}. */
    private static List<Object> lcsDiff(List<String> a, List<String> b) {
        int[][] l = new int[a.size() + 1][b.size() + 1];
        for (int i = a.size() - 1; i >= 0; i--) {
            for (int j = b.size() - 1; j >= 0; j--) {
                l[i][j] = a.get(i).equals(b.get(j)) ? l[i + 1][j + 1] + 1 : Math.max(l[i + 1][j], l[i][j + 1]);
            }
        }
        List<Object> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < a.size() || j < b.size()) {
            if (i < a.size() && j < b.size() && a.get(i).equals(b.get(j))) {
                out.add("  " + a.get(i++));
                j++;
            } else if (j < b.size() && (i == a.size() || l[i][j + 1] >= l[i + 1][j])) {
                out.add("+ " + b.get(j++));
            } else {
                out.add("- " + a.get(i++));
            }
        }
        return out;
    }

    private static Map<String, Object> map(Object... kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    // ---- gen-builtins -------------------------------------------------------------------------------------------------

    public static final String BUILTINS_MANIFEST = "builtins.json";
    public static final String BUILTINS_SCHEMA = "haipro.policy-builtins/1";

    private static int genBuiltins(Map<String, String> opts, boolean check, PrintStream out, PrintStream err)
            throws IOException, PolicyRejected {
        if (!opts.containsKey("spec") || !opts.containsKey("out")) throw new IOException("gen-builtins needs --spec and --out");
        String source = generateBuiltins(Paths.get(opts.get("spec")));
        Path target = Paths.get(opts.get("out"));
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("out", opts.get("out"));
        if (check) {
            String have = Files.isRegularFile(target) ? new String(Files.readAllBytes(target), StandardCharsets.UTF_8) : "";
            boolean same = have.equals(source);
            m.put("ok", same);
            m.put("check", same ? "Builtins.java matches spec/" : "Builtins.java is stale: run `haipro live policy gen-builtins`");
            out.println(MiniJson.write(m, 2));
            return same ? 0 : 1;
        }
        Files.write(target, source.getBytes(StandardCharsets.UTF_8));
        m.put("ok", true);
        m.put("bytes", (long) source.length());
        out.println(MiniJson.write(m, 2));
        return 0;
    }

    /**
     * The source of {@code Builtins.java} for the ports listed in {@code SPEC/builtins.json}: each port and its
     * table under {@code ports/<id>.json} and {@code tables/<id>.json}, validated and embedded canonically.
     */
    public static String generateBuiltins(Path spec) throws IOException, PolicyRejected {
        Map<String, Object> manifest = PolicyParser.obj(
            MiniJson.parse(Files.readAllBytes(spec.resolve(BUILTINS_MANIFEST)), PolicyParser.MAX_BYTES), "$");
        if (!BUILTINS_SCHEMA.equals(manifest.get("schema"))) {
            throw new PolicyRejected(PolicyRejected.SCHEMA_UNSUPPORTED, "builtins.json schema must be " + BUILTINS_SCHEMA);
        }
        PolicyParser.only(manifest, "$", "schema", "ids", "note");
        List<Object> ids = PolicyParser.list(PolicyParser.req(manifest, "ids", "$"), "$.ids");
        StringBuilder consts = new StringBuilder(), ports = new StringBuilder(), tables = new StringBuilder(),
            digests = new StringBuilder(), idList = new StringBuilder();
        for (Object o : ids) {
            if (!(o instanceof String)) throw new PolicyRejected(PolicyRejected.JSON_INVALID, "$.ids must hold strings");
            String id = (String) o;
            PolicyParser.portId(id, "$.ids");
            PortSpec port = PortSpec.parse(Files.readAllBytes(spec.resolve("ports").resolve(id + ".json")));
            if (!port.id.equals(id)) throw new PolicyRejected(PolicyRejected.ID_MISMATCH, "ports/" + id + ".json declares " + port.id);
            PolicyTable table = PolicyParser.parse(Files.readAllBytes(spec.resolve("tables").resolve(id + ".json")), port);
            if (table.seq != 0) throw new PolicyRejected(PolicyRejected.ARG_INVALID, "tables/" + id + ".json must not carry a bus section");
            String c = constName(id);
            consts.append("\n    /** ").append(id).append(": port abi ").append(port.abi).append(", host ").append(port.host)
                .append(", ").append(port.kind);
            if (table.fsm != null) consts.append(", ").append(table.fsm.rules.length).append(" rules");
            consts.append(". */\n");
            consts.append("    public static final String ").append(c).append("_PORT =\n").append(literal(port.canonicalBytes())).append(";\n");
            consts.append("    public static final String ").append(c).append("_TABLE =\n").append(literal(table.canonicalBytes())).append(";\n");
            consts.append("    public static final String ").append(c).append("_DIGEST = \"").append(table.digest).append("\";\n");
            idList.append(idList.length() == 0 ? "" : ", ").append('"').append(id).append('"');
            ports.append("            case \"").append(id).append("\": return utf8(").append(c).append("_PORT);\n");
            tables.append("            case \"").append(id).append("\": return utf8(").append(c).append("_TABLE);\n");
            digests.append("            case \"").append(id).append("\": return ").append(c).append("_DIGEST;\n");
        }
        return "// SPDX-License-Identifier: Apache-2.0\n"
            + "// GENERATED by `haipro live policy gen-builtins` from spec/live-policy/{builtins.json,ports/,tables/}.\n"
            + "// Do not edit; `bash system/live-kernel/test.sh` fails when this file and spec/ disagree.\n"
            + "package com.haipro.live.policy;\n\n"
            + "import java.nio.charset.StandardCharsets;\n\n"
            + "/** Port specs and built-in tables compiled into every host (canonical JSON, see {@link MiniJson#canonical}). */\n"
            + "public final class Builtins {\n"
            + "    private Builtins() {}\n\n"
            + "    /** Port ids with a built-in table. */\n"
            + "    public static final String[] IDS = {" + idList + "};\n"
            + consts
            + "\n    /** The port spec for {@code id}, or null. */\n"
            + "    public static byte[] port(String id) {\n        switch (id) {\n" + ports
            + "            default: return null;\n        }\n    }\n\n"
            + "    /** The built-in table for {@code id}, or null. */\n"
            + "    public static byte[] table(String id) {\n        switch (id) {\n" + tables
            + "            default: return null;\n        }\n    }\n\n"
            + "    /** The digest of the built-in table for {@code id}, or null. */\n"
            + "    public static String digest(String id) {\n        switch (id) {\n" + digests
            + "            default: return null;\n        }\n    }\n\n"
            + "    private static byte[] utf8(String s) {\n        return s.getBytes(StandardCharsets.UTF_8);\n    }\n"
            + "}\n";
    }

    private static String constName(String id) {
        StringBuilder sb = new StringBuilder();
        for (char ch : id.toCharArray()) sb.append(Character.isLetterOrDigit(ch) ? Character.toUpperCase(ch) : '_');
        return sb.toString();
    }

    /** A Java string literal, ASCII only, split into lines of about 100 characters. */
    private static String literal(byte[] utf8) {
        String s = new String(utf8, StandardCharsets.UTF_8);
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"') tokens.add("\\\"");
            else if (ch == '\\') tokens.add("\\\\");
            else if (ch < 0x20 || ch > 0x7e) tokens.add(String.format("\\u%04x", (int) ch));
            else tokens.add(String.valueOf(ch));
        }
        StringBuilder out = new StringBuilder("        \"");
        int line = 0;
        for (String t : tokens) {
            if (line + t.length() > 100) {
                out.append("\"\n        + \"");
                line = 0;
            }
            out.append(t);
            line += t.length();
        }
        return out.append('"').toString();
    }
}
