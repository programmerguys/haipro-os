// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code shell/*} (spec §2.8): the phone's own entry to the shell warm-cut lane, a thin wrapper over the on-device
 * guard {@code haipro-shell-guard} (PR A4, {@code flavors/haipro/liveos/shell/guard.sh}). The guard does every swap,
 * watch and rollback; this class only validates arguments, checks the one physical precondition the guard cannot
 * (the candidate's signing certificate equals the installed one: SystemUI shares {@code android.uid.systemui}, and a
 * foreign certificate means no SystemUI after the next boot), and turns the guard's one JSON line into an answer.
 *
 * <table>
 *   <tr><td>{@code shell/units}</td><td>—</td><td>{@code {units:[{unit, package, active, goldenSha, captured}]}}</td></tr>
 *   <tr><td>{@code shell/status}</td><td>{@code unit?}</td><td>the guard's status line</td></tr>
 *   <tr><td>{@code shell/stage}</td><td>{@code unit, path, sha256?}</td><td>{@code {staged, sha256, cert}}</td></tr>
 *   <tr><td>{@code shell/cut}</td><td>{@code unit, class?, detach?}</td><td>the guard's result ({@code outcome}, timings)</td></tr>
 *   <tr><td>{@code shell/rollback}</td><td>{@code unit, to: prev|golden}</td><td>the guard's result</td></tr>
 * </table>
 *
 * <p>A synchronous {@code shell/cut} blocks for the whole trial (start + commit window, about 15 s); pass
 * {@code detach:true} to get {@code {detached, id}} back at once and poll {@code shell/status {unit, id}}. Guard
 * refusals come back as {@code SHELL_<CODE>} errors (e.g. {@code SHELL_QUARANTINED}). No guard binary on the device:
 * every action answers {@code SHELL_LANE_UNAVAILABLE}.
 *
 * <p>A shell change made here is not a ledger commit; the evolve reconciler sees it on its next pass and records it
 * (actor {@code external}). Use {@code evolve/commit} with {@code lane:"shell"} for an undoable change.
 */
final class ShellLaneActions implements LiveOsFamilies.Family {
    static final String UNAVAILABLE = "SHELL_LANE_UNAVAILABLE";
    static final String DEFAULT_GUARD = "/system_ext/bin/haipro-shell-guard";
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9._/@+-]{1,511}");
    private static final Pattern CLASS = Pattern.compile("code-only|res-drift|manifest");

    /** Runs the guard. Swappable for host tests. */
    interface Guard {
        boolean installed();
        Result run(long timeoutMs, String... args) throws Exception;

        final class Result {
            final int exit;
            final JSONObject json;
            Result(int exit, JSONObject json) { this.exit = exit; this.json = json; }
        }

        /** The real guard: {@code /system/bin/sh <guard> args...}, last JSON line of stdout. */
        static Guard binary(File script) {
            return new Guard() {
                public boolean installed() { return script.isFile(); }
                public Result run(long timeoutMs, String... args) throws Exception {
                    List<String> command = new ArrayList<>();
                    command.add(new File("/system/bin/sh").isFile() ? "/system/bin/sh" : "sh");
                    command.add(script.getPath());
                    for (String arg : args) command.add(arg);
                    Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
                    process.getOutputStream().close();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    Thread reader = new Thread(() -> copy(process.getInputStream(), out), "shell-guard-out");
                    reader.setDaemon(true);
                    reader.start();
                    Thread drain = new Thread(() -> copy(process.getErrorStream(), new ByteArrayOutputStream()), "shell-guard-err");
                    drain.setDaemon(true);
                    drain.start();
                    if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                        // The guard keeps going on its own (pending.json is its memory); only our wait ends.
                        throw new IOException("SHELL_GUARD_TIMEOUT:" + String.join(" ", args));
                    }
                    reader.join(2000);
                    return new Result(process.exitValue(), lastJsonLine(out.toString(StandardCharsets.UTF_8.name())));
                }
            };
        }
    }

    final Guard guard;

    ShellLaneActions(File haiproDirectory) { this(Guard.binary(new File(System.getProperty("haipro.shell.guard", DEFAULT_GUARD)))); }

    ShellLaneActions(Guard guard) { this.guard = guard; }

    @Override
    public JSONObject control(String action, JSONObject spec, String caller) throws Exception {
        if (!guard.installed()) throw new IllegalStateException(UNAVAILABLE);
        JSONObject request = spec == null ? new JSONObject() : spec;
        switch (action) {
            case "shell/units": return units();
            case "shell/status": {
                String unit = optionalUnit(request);
                String id = request.optString("id", "");
                List<String> args = new ArrayList<>(List.of("status"));
                if (unit != null) args.add(unit);
                if (!id.isEmpty()) {
                    if (unit == null || !id.matches("[A-Za-z0-9._:@-]{1,64}")) throw new IllegalArgumentException("SHELL_ARGS_INVALID:id");
                    args.add("--id"); args.add(id);
                }
                return answer(guard.run(20_000, args.toArray(new String[0])), false);
            }
            case "shell/stage": {
                String unit = unit(request);
                String path = request.optString("path", "");
                if (!PATH.matcher(path).matches() || path.contains("/../")) throw new IllegalArgumentException("SHELL_ARGS_INVALID:path");
                File apk = new File(path);
                if (!apk.isFile()) throw new IllegalArgumentException("SHELL_STAGE_MISSING:" + path);
                String sha = request.optString("sha256", "");
                if (sha.isEmpty()) sha = sha256(apk);
                else if (!SHA.matcher(sha).matches()) throw new IllegalArgumentException("SHELL_ARGS_INVALID:sha256");
                String target = target(unit);
                String mismatch = certificateMismatch(apk, target);
                if (mismatch != null) throw new IllegalArgumentException(mismatch);
                JSONObject staged = answer(guard.run(120_000, "stage", unit, path, sha), true);
                return staged.put("cert", target.isEmpty() ? "unchecked" : certificate(apk) == null ? "unverified" : "match");
            }
            case "shell/cut": {
                String unit = unit(request);
                List<String> args = new ArrayList<>(List.of("cut", unit, "--pusher", "broker"));
                String kind = request.optString("class", "");
                if (!kind.isEmpty()) {
                    if (!CLASS.matcher(kind).matches()) throw new IllegalArgumentException("SHELL_ARGS_INVALID:class");
                    args.add("--class"); args.add(kind);
                }
                if (request.optBoolean("detach")) args.add("--detach");
                return answer(guard.run(request.optBoolean("detach") ? 20_000 : 60_000, args.toArray(new String[0])), true);
            }
            case "shell/rollback": {
                String unit = unit(request);
                String to = request.optString("to", "prev");
                if (!"prev".equals(to) && !"golden".equals(to)) throw new IllegalArgumentException("SHELL_ARGS_INVALID:to");
                return answer(guard.run(60_000, "rollback", unit, to), true);
            }
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private JSONObject units() throws Exception {
        JSONObject status = answer(guard.run(20_000, "status"), false);
        JSONArray rows = new JSONArray();
        JSONObject units = status.optJSONObject("units");
        if (units != null) {
            for (Iterator<String> it = units.keys(); it.hasNext(); ) {
                String unit = it.next();
                JSONObject state = units.getJSONObject(unit).optJSONObject("state");
                if (state == null) state = new JSONObject();
                rows.put(new JSONObject().put("unit", unit).put("package", state.optString("package"))
                        .put("active", state.optString("active", "golden")).put("goldenSha", state.optString("goldenSha"))
                        .put("captured", !state.optString("goldenSha").isEmpty())
                        .put("pending", units.getJSONObject(unit).opt("pending") instanceof JSONObject));
            }
        }
        return new JSONObject().put("units", rows).put("bootAttempts", status.optInt("bootAttempts"))
                .put("evolveCleanRequested", status.optBoolean("evolveCleanRequested"));
    }

    /** The installed APK path the guard recorded for a unit ("" when golden is not captured yet). */
    private String target(String unit) throws Exception {
        JSONObject status = guard.run(20_000, "status", unit).json;
        JSONObject state = status.optJSONObject("unit");
        return state == null ? "" : state.optString("target", "");
    }

    /**
     * The guard's answer: {@code ok:false} becomes {@code SHELL_<code>[:detail]}. Rollback exit codes (10, 11, 12)
     * are answers, not errors: {@code outcome} says where the unit ended up.
     */
    private static JSONObject answer(Guard.Result result, boolean mutating) throws Exception {
        JSONObject json = result.json;
        if (!json.optBoolean("ok", json.has("outcome"))) {
            String code = json.optString("code", "GUARD_FAILED");
            if (code.isEmpty()) code = "GUARD_FAILED";
            String detail = json.optString("detail", "");
            throw new IllegalStateException("SHELL_" + code + (detail.isEmpty() ? "" : ":" + detail));
        }
        if (mutating) json.put("exit", result.exit);
        return json;
    }

    private static String unit(JSONObject request) {
        String unit = optionalUnit(request);
        if (unit == null) throw new IllegalArgumentException("SHELL_ARGS_INVALID:unit");
        return unit;
    }

    private static String optionalUnit(JSONObject request) {
        String unit = request.optString("unit", "");
        if (unit.isEmpty()) return null;
        if (!EvolveLane.SHELL_UNIT.matcher(unit).matches()) throw new IllegalArgumentException("SHELL_ARGS_INVALID:unit");
        return unit;
    }

    static JSONObject lastJsonLine(String output) {
        String[] lines = output.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.startsWith("{")) continue;
            try { return new JSONObject(line); } catch (Exception notJson) { /* keep looking */ }
        }
        try { return new JSONObject().put("ok", false).put("code", "GUARD_NO_ANSWER"); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static void copy(InputStream in, ByteArrayOutputStream out) {
        byte[] buffer = new byte[4096];
        try (InputStream source = in) {
            int n;
            while ((n = source.read(buffer)) != -1) if (out.size() < 1 << 20) out.write(buffer, 0, n);
        } catch (IOException closed) { /* process gone */ }
    }

    static String sha256(File file) throws IOException {
        java.security.MessageDigest digest = EvolveObjects.digest();
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        return EvolveObjects.hex(digest.digest());
    }

    // ------------------------------------------------------------------ signing certificate check

    /**
     * {@code SHELL_CERT_MISMATCH} when both APKs carry an APK Signature Scheme v2/v3 block and their first signer
     * certificates differ; null when they match, when the installed path is unknown, or when either has no v2/v3
     * block (then the result is unverified and the guard's own checks decide).
     */
    static String certificateMismatch(File candidate, String installedPath) {
        if (installedPath == null || installedPath.isEmpty()) return null;
        File installed = new File(installedPath);
        if (!installed.isFile()) return null;
        String a = certificate(candidate), b = certificate(installed);
        if (a == null || b == null) return null;
        return a.equals(b) ? null : "SHELL_CERT_MISMATCH:" + a.substring(0, 16) + "!=" + b.substring(0, 16);
    }

    private static final int V2_ID = 0x7109871a, V3_ID = 0xf05368c0, V31_ID = 0x1b93ad61;

    /** SHA-256 of the first signer's first certificate in the APK Signing Block (v3.1 → v3 → v2), or null. */
    static String certificate(File apk) {
        try (RandomAccessFile file = new RandomAccessFile(apk, "r")) {
            long length = file.length();
            if (length < 22) return null;
            int tail = (int) Math.min(length, 65_557);
            byte[] end = new byte[tail];
            file.seek(length - tail);
            file.readFully(end);
            ByteBuffer eocd = ByteBuffer.wrap(end).order(ByteOrder.LITTLE_ENDIAN);
            int at = -1;
            for (int i = tail - 22; i >= 0; i--) if (eocd.getInt(i) == 0x06054b50) { at = i; break; }
            if (at < 0) return null;
            long cdOffset = eocd.getInt(at + 16) & 0xffffffffL;
            if (cdOffset < 32 || cdOffset > length) return null;
            byte[] footer = new byte[24];
            file.seek(cdOffset - 24);
            file.readFully(footer);
            ByteBuffer f = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN);
            if (!"APK Sig Block 42".equals(new String(footer, 8, 16, StandardCharsets.US_ASCII))) return null;
            long blockSize = f.getLong(0);
            if (blockSize < 24 || blockSize > Math.min(cdOffset, 64L << 20)) return null;
            byte[] block = new byte[(int) blockSize - 24 + 8];
            file.seek(cdOffset - blockSize - 8 + 8);
            file.readFully(block, 0, (int) blockSize - 24);
            ByteBuffer pairs = ByteBuffer.wrap(block, 0, (int) blockSize - 24).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer v2 = null, v3 = null, v31 = null;
            while (pairs.remaining() >= 12) {
                long size = pairs.getLong();
                if (size < 4 || size > pairs.remaining()) return null;
                int id = pairs.getInt();
                ByteBuffer value = slice(pairs, (int) size - 4);
                if (id == V2_ID) v2 = value; else if (id == V3_ID) v3 = value; else if (id == V31_ID) v31 = value;
            }
            ByteBuffer scheme = v31 != null ? v31 : v3 != null ? v3 : v2;
            if (scheme == null) return null;
            ByteBuffer signers = lengthPrefixed(scheme);
            ByteBuffer signer = lengthPrefixed(signers);
            ByteBuffer signedData = lengthPrefixed(signer);
            lengthPrefixed(signedData); // digests
            ByteBuffer certificates = lengthPrefixed(signedData);
            ByteBuffer first = lengthPrefixed(certificates);
            byte[] der = new byte[first.remaining()];
            first.get(der);
            return EvolveObjects.sha256(der);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static ByteBuffer lengthPrefixed(ByteBuffer source) {
        int size = source.getInt();
        if (size < 0 || size > source.remaining()) throw new IllegalArgumentException("bad length " + size);
        return slice(source, size);
    }

    private static ByteBuffer slice(ByteBuffer source, int size) {
        ByteBuffer out = source.slice().order(ByteOrder.LITTLE_ENDIAN);
        ((java.nio.Buffer) out).limit(size);
        ((java.nio.Buffer) source).position(source.position() + size);
        return out;
    }
}
