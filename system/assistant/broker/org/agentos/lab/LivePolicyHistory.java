// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code <policy>/history/<id>/<seq>.json}: the last {@link #KEEP} stamped versions of each table (spec §1.6).
 *
 * <p>Boundaries this class is strict about (spec §5.12, A3):
 * <ul>
 *   <li>Only canonical names count: {@code [1-9][0-9]{0,17}.json} (no sign, no leading zero, below 10^18 so it fits a
 *       long). Anything else in the directory (junk, a hand-copied {@code 0042.json}, a sub-directory) is neither
 *       listed nor deleted; a symbolic link is never followed and never counted.</li>
 *   <li>Ordering is numeric: seq 10 is newer than seq 9, whatever the names sort like.</li>
 *   <li>Pruning keeps exactly the {@link #KEEP} highest seqs, plus the seq the truth points at even if it fell out
 *       (it never should: the truth is always the newest, but a recovery must not delete what it points at).</li>
 *   <li>Pruning only runs after the new version is durable, so a crash leaves at most {@code KEEP + 1} entries; the
 *       next prune is idempotent. Temporary files a killed writer left ({@code .<seq>.json.<nonce>.tmp}) are removed.</li>
 * </ul>
 */
final class LivePolicyHistory {
    static final int KEEP = 16;
    static final Pattern NAME = Pattern.compile("[1-9][0-9]{0,17}\\.json");
    static final Pattern STALE_TMP = Pattern.compile("\\.[1-9][0-9]{0,17}\\.json\\.[0-9a-f]{1,16}\\.tmp");

    private final String root;
    private final LivePolicyHosts.FileOps ops;

    LivePolicyHistory(String root, LivePolicyHosts.FileOps ops) {
        this.root = root;
        this.ops = ops;
    }

    String dir(String id) {
        return root + "/" + id;
    }

    /** Durably records {@code stamped} as {@code seq}, then prunes. */
    void record(String id, long seq, byte[] stamped) throws IOException {
        if (seq <= 0) throw new IllegalArgumentException("seq " + seq);
        ops.mkdirs(dir(id));
        ops.writeDurable(dir(id) + "/" + seq + ".json", stamped);
        prune(id, seq);
    }

    /** Seqs on record, newest first. */
    List<Long> seqs(String id) {
        List<Long> out = new ArrayList<>();
        for (String name : ops.list(dir(id))) {
            if (!NAME.matcher(name).matches()) continue;
            try {
                LivePolicyHosts.Stat s = ops.lstat(dir(id) + "/" + name);
                if (s == null || !s.regular) continue;
            } catch (IOException e) {
                continue;
            }
            out.add(Long.parseLong(name.substring(0, name.length() - 5)));
        }
        out.sort(Collections.reverseOrder());
        return out;
    }

    /** The stamped bytes of {@code seq}; null when not on record. */
    byte[] read(String id, long seq, int max) throws IOException {
        if (seq <= 0) return null;
        return ops.readNoFollow(dir(id) + "/" + seq + ".json", max);
    }

    /** Deletes all but the {@link #KEEP} newest canonical entries (never {@code keepSeq}); returns how many went. */
    int prune(String id, long keepSeq) {
        List<Long> seqs = seqs(id);
        int deleted = 0;
        for (int i = KEEP; i < seqs.size(); i++) {
            long seq = seqs.get(i);
            if (seq == keepSeq) continue;
            if (ops.delete(dir(id) + "/" + seq + ".json")) deleted++;
        }
        for (String name : ops.list(dir(id))) {
            if (STALE_TMP.matcher(name).matches()) ops.delete(dir(id) + "/" + name);
        }
        if (deleted > 0) ops.syncDir(dir(id));
        return deleted;
    }
}
