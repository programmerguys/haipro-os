// SPDX-License-Identifier: Apache-2.0
package com.haipro.live.state;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * Host tests of {@code com.haipro.live.state} (PR B1). Run from the repository root by
 * {@code system/live-kernel/test-state.sh}; {@code --regen-golden} rewrites the HCS1 interop golden that the
 * Gradle test {@code StateLogInteropTest} checks HotCutStateSnapshot against.
 */
public final class StateKernelTests {
    private static int passed;
    private static final List<String> failures = new ArrayList<>();
    private static File tmp;
    private static final File FIXTURES = new File("spec/live-state/fixtures");
    static final File GOLDEN = new File(FIXTURES, "hcs1/interop.kv");

    public static void main(String[] args) throws Exception {
        tmp = Files.createTempDirectory("state-kernel").toFile();
        boolean regen = Arrays.asList(args).contains("--regen-golden");
        try {
            stateLogBasics();
            stateLogValidation();
            tornTail();
            halfRecordBeyondHeader();
            badHeaders();
            compaction();
            compactionRenameFails();
            compactionDirectorySyncFails();
            openDirectorySyncFails();
            staleCompactFile();
            logFull();
            concurrentWriters();
            golden(regen);
            envelope();
            typedCells();
            trialDowngrade();
            rollbackKeepsTrialInput();
            quarantine();
            quarantineFull();
            rawApi();
            ttl();
            migrationGoldens();
            nativeGoldens();
            cellSpecRules();
            cellsJsonParity();
            keys();
            benchmark();
        } finally {
            deleteTree(tmp);
        }
        System.out.println("state kernel: " + passed + " checks passed, " + failures.size() + " failed");
        for (String f : failures) System.out.println("  FAIL " + f);
        if (!failures.isEmpty()) System.exit(1);
    }

    // ------------------------------------------------------------------------------------------------ StateLog

    static void stateLogBasics() {
        File f = new File(tmp, "basics/state.kv");
        StateLog log = new StateLog(f, 4096);
        log.put("a", bytes("1"));
        log.put("b", bytes("2"));
        log.put("a", bytes("3"));
        log.remove("b");
        log.remove("missing");
        check(text(log.get("a")).equals("3"), "last write wins");
        check(log.get("b") == null, "removed key is gone");
        check(log.keys("").equals(Collections.singletonList("a")), "keys");
        int used = log.usedBytes();
        log.put("a", bytes("3"));
        check(log.usedBytes() == used, "an unchanged value appends nothing");
        log.close();
        StateLog again = new StateLog(f, 4096);
        check(text(again.get("a")).equals("3") && again.get("b") == null && again.droppedOnOpen() == 0, "reopen sees the same state");
        byte[] copy = again.get("a");
        copy[0] = 'x';
        check(text(again.get("a")).equals("3"), "get returns a copy");
        again.close();
        expectCode(StateException.CLOSED, () -> again.put("z", bytes("1")), "a closed log refuses writes");
    }

    static void stateLogValidation() {
        StateLog log = new StateLog(new File(tmp, "validation/state.kv"), 4096);
        expectCode(StateException.KEY_INVALID, () -> log.put("", bytes("x")), "empty key");
        expectCode(StateException.KEY_INVALID, () -> log.put(repeat('k', 257), bytes("x")), "257-byte key");
        expectCode(StateException.KEY_INVALID, () -> log.put("bad\uD800", bytes("x")), "lone surrogate key");
        log.put(repeat('k', 256), bytes("x"));
        check(log.get(repeat('k', 256)) != null, "256-byte key accepted");
        log.put("emoji/😀", bytes("x"));
        check(log.get("emoji/😀") != null, "surrogate pair key accepted");
        expectCode(StateException.VALUE_TOO_LARGE, () -> log.put("big", new byte[StateLog.MAX_VALUE_BYTES + 1]), "value over 16 KB");
        log.put("max", new byte[StateLog.MAX_VALUE_BYTES]);
        check(log.get("max").length == StateLog.MAX_VALUE_BYTES, "16 KB value accepted (log grows)");
        log.close();
    }

    static void tornTail() throws IOException {
        File f = new File(tmp, "torn/state.kv");
        StateLog log = new StateLog(f, 4096);
        log.put("one", bytes("first"));
        log.put("two", bytes("second"));
        int beforeThird = log.usedBytes();
        log.put("three", bytes("third"));
        int used = log.usedBytes();
        log.close();
        // Flip the last byte of the third record: the header covers it, the CRC does not match.
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.seek(used - 1);
            int b = raf.read();
            raf.seek(used - 1);
            raf.write(b ^ 0x5A);
        }
        StateLog reopened = new StateLog(f, 4096);
        check(reopened.droppedOnOpen() == 1, "the torn record is dropped");
        check(text(reopened.get("one")).equals("first") && text(reopened.get("two")).equals("second"), "records before it survive");
        check(reopened.get("three") == null, "the torn record is not read");
        check(reopened.usedBytes() == beforeThird, "the header rewinds to the last good record");
        reopened.put("four", bytes("after"));
        reopened.close();
        StateLog third = new StateLog(f, 4096);
        check(third.droppedOnOpen() == 0 && text(third.get("four")).equals("after"), "appends after a torn tail are clean");
        third.close();
    }

    static void halfRecordBeyondHeader() throws IOException {
        File f = new File(tmp, "half/state.kv");
        StateLog log = new StateLog(f, 4096);
        log.put("kept", bytes("yes"));
        int used = log.usedBytes();
        log.close();
        // A process killed between the record and the header: bytes past `used`, header unchanged.
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.seek(used);
            raf.write(record("ghost", bytes("never committed")));
        }
        StateLog reopened = new StateLog(f, 4096);
        check(reopened.droppedOnOpen() == 0 && reopened.get("ghost") == null && text(reopened.get("kept")).equals("yes"),
            "a record past the header is ignored without counting as torn");
        reopened.put("next", bytes("overwrites the ghost bytes"));
        reopened.close();
        StateLog third = new StateLog(f, 4096);
        check(third.get("ghost") == null && text(third.get("next")).equals("overwrites the ghost bytes"), "the ghost stays dead");
        third.close();
    }

    static void badHeaders() throws IOException {
        File garbage = new File(tmp, "garbage/state.kv");
        garbage.getParentFile().mkdirs();
        Files.write(garbage.toPath(), bytes("this is not an HCS1 file at all"));
        StateLog log = new StateLog(garbage, 4096);
        check(log.keys("").isEmpty() && log.droppedOnOpen() == 0, "no magic: an empty log");
        log.put("k", bytes("v"));
        log.close();
        check(text(new StateLog(garbage, 4096).get("k")).equals("v"), "and it is usable");
        File overDeclared = new File(tmp, "over/state.kv");
        StateLog a = new StateLog(overDeclared, 4096);
        a.put("k", bytes("v"));
        a.close();
        try (RandomAccessFile raf = new RandomAccessFile(overDeclared, "rw")) {
            raf.seek(4);
            raf.write(le32(1 << 30));
        }
        StateLog b = new StateLog(overDeclared, 4096);
        check(b.droppedOnOpen() == 1 && b.keys("").isEmpty(), "used past the file: reset, counted");
        b.close();
    }

    static void compaction() {
        File f = new File(tmp, "compact/state.kv");
        StateLog log = new StateLog(f, 1024);
        for (int i = 0; i < 400; i++) log.put("k/" + (i % 5), bytes("value-" + i + "-" + repeat('p', 20)));
        check(log.compactions() > 0, "the log compacted");
        check(log.capacity() == 1024, "five small live values fit the original size");
        for (int k = 0; k < 5; k++) check(text(log.get("k/" + k)).startsWith("value-" + (395 + k) + "-"), "latest value of k/" + k);
        for (int i = 0; i < 60; i++) log.put("grow/" + i, bytes(repeat('g', 40)));
        check(log.capacity() > 1024, "the file doubles when live data passes half of it");
        log.close();
        StateLog reopened = new StateLog(f, 1024);
        check(reopened.keys("grow/").size() == 60 && text(reopened.get("k/4")).startsWith("value-399-"), "compacted log reopens intact");
        check(!new File(f.getParentFile(), "state.kv.compact").exists(), "no temp file left");
        reopened.close();
    }

    static void compactionRenameFails() {
        File f = new File(tmp, "rename/state.kv");
        AtomicBoolean fail = new AtomicBoolean(false);
        StateLog log = new StateLog(f, 512, (temp, target) -> !fail.get() && temp.renameTo(target));
        Map<String, String> expected = new LinkedHashMap<>();
        int i = 0;
        // Fill without compacting yet.
        while (log.usedBytes() + 60 < log.capacity()) {
            String k = "k/" + i, v = "v" + i + repeat('x', 30);
            log.put(k, bytes(v));
            expected.put(k, v);
            i++;
        }
        fail.set(true);
        boolean threw = false;
        try {
            for (int j = 0; j < 20; j++) log.put("over/" + j, bytes(repeat('y', 40)));
        } catch (StateException e) {
            threw = StateException.IO.equals(e.code);
        }
        check(threw, "a compaction whose rename fails reports STATE_IO");
        for (Map.Entry<String, String> e : expected.entrySet()) {
            if (!text(log.get(e.getKey())).equals(e.getValue())) {
                check(false, "memory still matches the old log after a failed compaction");
                break;
            }
        }
        check(!new File(f.getParentFile(), "state.kv.compact").exists(), "the failed temp file is removed");
        log.close();
        StateLog reopened = new StateLog(f, 512);
        boolean intact = true;
        for (Map.Entry<String, String> e : expected.entrySet()) intact &= e.getValue().equals(text(reopened.get(e.getKey())));
        check(intact && reopened.droppedOnOpen() == 0, "after a crash mid-compaction the old log is complete");
        reopened.close();
    }

    /** The rename succeeded but the directory fsync after it failed (EIO): fail closed, lose nothing. */
    static void compactionDirectorySyncFails() {
        File f = new File(tmp, "dirsync/state.kv");
        AtomicBoolean fail = new AtomicBoolean(false);
        List<File> synced = new ArrayList<>();
        StateLog log = new StateLog(f, 512, File::renameTo, dir -> {
            synced.add(dir);
            if (fail.get()) throw new IOException("Input/output error");
            StateLog.FSYNC_DIRECTORY.sync(dir);
        });
        check(synced.size() == 1 && synced.get(0).equals(f.getAbsoluteFile().getParentFile()), "open fsyncs the log's directory");
        Map<String, String> expected = new LinkedHashMap<>();
        int i = 0;
        while (log.usedBytes() + 60 < log.capacity()) {
            String k = "k/" + i, v = "v" + i + repeat('x', 30);
            log.put(k, bytes(v));
            expected.put(k, v);
            i++;
        }
        fail.set(true);
        String code = null;
        try {
            for (int j = 0; j < 20; j++) log.put("over/" + j, bytes(repeat('y', 40)));
        } catch (StateException e) {
            code = e.code;
        }
        check(StateException.IO.equals(code), "a compaction whose directory fsync fails reports STATE_IO, not silence");
        check(synced.size() == 2, "the directory fsync ran after the rename");
        check(log.compactions() == 0, "a compaction whose rename is not durable does not count");
        expectCode(StateException.CLOSED, () -> log.put("after", bytes("x")), "no write lands after a failed directory fsync");
        expectCode(StateException.CLOSED, () -> log.remove("k/0"), "nor a tombstone");
        boolean memory = true;
        for (Map.Entry<String, String> e : expected.entrySet()) memory &= e.getValue().equals(text(log.get(e.getKey())));
        check(memory && log.get("over/0") == null, "memory keeps exactly the values both logs hold");
        check(!new File(f.getParentFile(), "state.kv.compact").exists(), "the temp file was renamed, not left over");
        log.close();
        fail.set(false);
        StateLog reopened = new StateLog(f, 512, File::renameTo, dir -> {
            synced.add(dir);
            StateLog.FSYNC_DIRECTORY.sync(dir);
        });
        check(synced.size() == 3, "reopening fsyncs the directory before the first write");
        boolean intact = true;
        for (Map.Entry<String, String> e : expected.entrySet()) intact &= e.getValue().equals(text(reopened.get(e.getKey())));
        check(intact && reopened.droppedOnOpen() == 0 && reopened.get("over/0") == null, "the renamed-in log is complete");
        reopened.put("after", bytes("x"));
        check("x".equals(text(reopened.get("after"))), "the reopened log takes writes again");
        reopened.close();

        // A filesystem without directory fsync (EINVAL / ENOTSUP) is skipped by the real sync; EIO never is.
        check(StateLog.directorySyncUnsupported(new IOException("Invalid argument")), "EINVAL means unsupported");
        check(StateLog.directorySyncUnsupported(new IOException("Operation not supported")), "ENOTSUP means unsupported");
        check(!StateLog.directorySyncUnsupported(new IOException("Input/output error")), "EIO is a real error");
        check(!StateLog.directorySyncUnsupported(new IOException("No space left on device")), "ENOSPC is a real error");
        check(!StateLog.directorySyncUnsupported(new IOException((String) null)), "no message is a real error");
        boolean realSync = true;
        try {
            StateLog.FSYNC_DIRECTORY.sync(f.getAbsoluteFile().getParentFile());
        } catch (IOException e) {
            realSync = false;
        }
        check(realSync, "the real directory fsync works on this host");
    }

    static void openDirectorySyncFails() {
        File f = new File(tmp, "dirsync-open/state.kv");
        expectCode(StateException.IO, () -> new StateLog(f, 512, File::renameTo, dir -> {
            throw new IOException("Input/output error");
        }), "open fails loudly when the directory fsync fails");
        StateLog ok = new StateLog(f, 512);
        ok.put("k", bytes("v"));
        check("v".equals(text(ok.get("k"))), "a later open with a working disk is usable");
        ok.close();
    }

    static void staleCompactFile() throws IOException {
        File f = new File(tmp, "stale/state.kv");
        StateLog log = new StateLog(f, 4096);
        log.put("k", bytes("v"));
        log.close();
        File stale = new File(f.getParentFile(), "state.kv.compact");
        Files.write(stale.toPath(), new byte[] {1, 2, 3});
        StateLog reopened = new StateLog(f, 4096);
        check(!stale.exists() && text(reopened.get("k")).equals("v"), "a leftover .compact from a power cut is discarded");
        reopened.close();
    }

    static void logFull() {
        StateLog log = new StateLog(new File(tmp, "full/state.kv"), 64 * 1024);
        int i = 0;
        boolean full = false;
        try {
            for (; i < 400; i++) log.put("big/" + i, new byte[StateLog.MAX_VALUE_BYTES]);
        } catch (StateException e) {
            full = StateException.LOG_FULL.equals(e.code);
        }
        check(full && i > 100, "past 4 MB of live data: STATE_LOG_FULL (after " + i + " values)");
        check(log.get("big/0") != null && log.get("big/" + (i - 1)) != null && log.get("big/" + i) == null, "values before it are intact");
        log.close();
    }

    static void concurrentWriters() throws Exception {
        File f = new File(tmp, "threads/state.kv");
        StateLog log = new StateLog(f, 2048);
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            final int id = t;
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 1500; i++) log.put("t" + id + "/" + (i % 50), bytes(id + ":" + i));
            });
            threads[t].start();
        }
        for (Thread t : threads) t.join();
        log.close();
        StateLog reopened = new StateLog(f, 2048);
        boolean ok = reopened.keys("").size() == 200;
        for (int t = 0; t < 4; t++) for (int k = 0; k < 50; k++) ok &= text(reopened.get("t" + t + "/" + k)).equals(t + ":" + (1450 + k));
        check(ok && reopened.droppedOnOpen() == 0, "4 threads x 1500 writes: every key holds its last write after reopen");
        reopened.close();
    }

    /** The same operations HotCutStateSnapshot replays in StateLogInteropTest (Gradle). Keep the two in sync. */
    static void interopOps(StateLog log) {
        log.put("draft/s1", bytes("\u00011\u0001hello"));
        log.put("scroll/v1", bytes("{\"mode\":\"bottom\"}"));
        log.put("session/current", bytes("thr_1"));
        log.remove("scroll/v1");
        log.put("draft/s1", bytes("\u00012\u0001hello world 你好"));
        for (int i = 0; i < 40; i++) log.put("k/" + (i % 5), bytes("value-" + i + "-" + repeat('p', 20)));
        log.put("live_state/enveloped", Envelope.encode(1, 7, 1733800000000L, bytes("{\"id\":\"thr_1\"}")));
    }

    static void golden(boolean regen) throws IOException {
        File f = new File(tmp, "golden/state.kv");
        StateLog log = new StateLog(f, 1024);
        interopOps(log);
        check(log.compactions() > 0, "the interop sequence includes a compaction");
        log.close();
        byte[] produced = Files.readAllBytes(f.toPath());
        if (regen) {
            GOLDEN.getParentFile().mkdirs();
            Files.write(GOLDEN.toPath(), produced);
            System.out.println("regenerated " + GOLDEN);
        }
        check(GOLDEN.isFile(), "golden " + GOLDEN + " exists (run test-state.sh --regen-golden)");
        if (!GOLDEN.isFile()) return;
        check(Arrays.equals(produced, Files.readAllBytes(GOLDEN.toPath())), "StateLog writes the golden byte for byte");
        File copy = new File(tmp, "golden-read/state.kv");
        copy.getParentFile().mkdirs();
        Files.copy(GOLDEN.toPath(), copy.toPath());
        StateLog read = new StateLog(copy, 1024);
        check(text(read.get("draft/s1")).equals("\u00012\u0001hello world 你好") && read.get("scroll/v1") == null
            && text(read.get("session/current")).equals("thr_1") && text(read.get("k/4")).startsWith("value-39-"), "StateLog reads the golden");
        Envelope e = Envelope.decode(read.get("live_state/enveloped"));
        check(e != null && e.version == 1 && e.epoch == 7 && e.writtenAtMs == 1733800000000L, "the enveloped golden value");
        read.close();
        // An independent byte-level encoding of the format: the first record after a fresh header.
        File one = new File(tmp, "golden-one/state.kv");
        StateLog single = new StateLog(one, 64);
        single.put("ab", bytes("xyz"));
        single.close();
        byte[] raw = Files.readAllBytes(one.toPath());
        byte[] rec = record("ab", bytes("xyz"));
        ByteBuffer expected = ByteBuffer.allocate(8 + rec.length).order(ByteOrder.LITTLE_ENDIAN);
        expected.putInt(0x31534348).putInt(8 + rec.length).put(rec);
        check(Arrays.equals(Arrays.copyOf(raw, 8 + rec.length), expected.array()), "HCS1 bytes match the documented layout");
    }

    // ------------------------------------------------------------------------------------------------ Envelope

    static void envelope() {
        byte[] v = Envelope.encode(513, -2, 1733800000123L, bytes("{}"));
        Envelope e = Envelope.decode(v);
        check(v.length == 15 && (v[0] & 0xFF) == 0xC1, "envelope header is 13 bytes and starts with 0xC1");
        check(e.version == 513 && e.epoch == 0xFFFFFFFEL && e.writtenAtMs == 1733800000123L && text(e.payload).equals("{}") && !e.legacy,
            "envelope round trip (u16 version, u32 epoch, u48 time)");
        Envelope bare = Envelope.decode(bytes("thr_1"));
        check(bare.legacy && bare.version == 0 && bare.epoch == 0 && text(bare.payload).equals("thr_1"), "a bare value reads as version 0");
        check(Envelope.decode(new byte[] {(byte) 0xC1, 1, 0}) == null, "a short 0xC1 value is torn");
        check(Envelope.decode(Envelope.encode(1, 0, Long.MAX_VALUE, new byte[0])).writtenAtMs == Envelope.MAX_WRITTEN_AT, "time clamps to u48");
        check(Envelope.decode(Envelope.encode(1, 0, -5, new byte[0])).writtenAtMs == 0, "negative time clamps to 0");
        expectCode(StateException.BAD_VERSION, () -> Envelope.encode(65536, 0, 0, new byte[0]), "version above u16");
        expectCode(StateException.VALUE_TOO_LARGE, () -> Envelope.encode(1, 0, 0, new byte[Envelope.MAX_PAYLOAD_BYTES + 1]), "payload past 16 KB - 13");
        check(Envelope.encode(1, 0, 0, new byte[Envelope.MAX_PAYLOAD_BYTES]).length == StateLog.MAX_VALUE_BYTES, "a full envelope is exactly one HCS1 value");
    }

    // ------------------------------------------------------------------------------------------------ StateCells

    static final class Clock {
        final AtomicLong now = new AtomicLong(1_733_800_000_000L);
    }

    static StateCells cells(String name, Clock clock, AtomicBoolean trial) {
        return new StateCells(new StateLog(new File(tmp, name + "/agent.kv"), 4096), "test", 9, clock.now::get, trial::get);
    }

    static void typedCells() {
        Clock clock = new Clock();
        StateCells cells = cells("typed", clock, new AtomicBoolean(false));
        StateCells.Cell<Integer> pager = cells.cell("home/pager", AgentCells.HOME_PAGER);
        check(pager.get() == null && StateCells.ABSENT.equals(pager.meta().reason), "absent cell");
        pager.set(-1);
        check(pager.get() == -1, "typed round trip");
        StateCells.Meta meta = pager.meta();
        check(meta.present() && meta.version == 1 && meta.epoch == 9 && meta.writtenAtMs == clock.now.get(), "meta: version, epoch, time");
        expectCode(StateException.ENCODE_FAILED, () -> pager.set(99), "the codec refuses an out-of-range page");
        check(pager.get() == -1, "a refused write leaves the old value");
        pager.set(null);
        check(pager.get() == null, "null clears");
        cells.log().put("home/pager", Envelope.encode(1, 0, clock.now.get(), bytes("{\"page\":\"x\"}")));
        check(pager.get() == null && StateCells.CORRUPT.equals(pager.meta().reason), "an undecodable payload reads as absent (CORRUPT)");
        cells.log().put("home/pager", new byte[] {(byte) 0xC1, 0});
        check(pager.get() == null && StateCells.TORN.equals(pager.meta().reason), "a torn envelope reads as absent (TORN)");
        StateCells.Cell<Integer> tooBig = cells.cell("x/big", new CellSpec<>("x.big", 1, 1, 4, 0,
            Codec.<Integer>builder(p -> 0, n -> bytes("12345")).build()));
        expectCode(StateException.VALUE_TOO_LARGE, () -> tooBig.set(1), "maxBytes is enforced");
    }

    /** The test-only {@code _test.counter} codec of spec/live-state/fixtures/_test.counter. */
    @SuppressWarnings("unchecked")
    static Codec<Map<String, Object>> counterCodec() {
        return Codec.<Map<String, Object>>builder(p -> {
            Map<String, Object> v = StateJson.object(text(p));
            Object count = v.get("count");
            if (!(count instanceof Map) || !(((Map<String, Object>) count).get("value") instanceof Long)) throw new IllegalArgumentException("count");
            return v;
        }, v -> bytes(StateJson.write(v)))
            .migrate(1, p -> {
                Map<String, Object> v = StateJson.object(text(p));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("count", v.get("n"));
                out.put("unit", v.get("unit") instanceof String ? v.get("unit") : "item");
                return bytes(StateJson.write(out));
            })
            .migrate(2, p -> {
                Map<String, Object> v = StateJson.object(text(p));
                Map<String, Object> count = new LinkedHashMap<>();
                count.put("value", v.get("count"));
                count.put("unit", v.containsKey("unit") ? v.get("unit") : "item");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("count", count);
                return bytes(StateJson.write(out));
            })
            .downgrade(3, p -> {
                Map<String, Object> count = (Map<String, Object>) StateJson.object(text(p)).get("count");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("count", count.get("value"));
                out.put("unit", count.get("unit"));
                return bytes(StateJson.write(out));
            })
            .downgrade(2, p -> {
                Map<String, Object> v = StateJson.object(text(p));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("n", v.get("count"));
                out.put("unit", v.get("unit")); // an extra the v1 reader ignores; keeps the round trip lossless
                return bytes(StateJson.write(out));
            })
            .build();
    }

    static CellSpec<Map<String, Object>> counter(int version) {
        // A generation that writes `version`. Its decoder needs the v3 shape, so older generations decode via
        // their own view: v2 code reads v2 payloads, which the v3 decoder cannot; give it a v2 decoder.
        if (version == 3) return new CellSpec<>("_test.counter", 3, 1, 512, 0, counterCodec());
        Codec<Map<String, Object>> v2 = Codec.<Map<String, Object>>builder(p -> {
            Map<String, Object> v = StateJson.object(text(p));
            if (!(v.get("count") instanceof Long)) throw new IllegalArgumentException("count");
            return v;
        }, v -> bytes(StateJson.write(v)))
            .migrate(1, p -> {
                Map<String, Object> v = StateJson.object(text(p));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("count", v.get("n"));
                out.put("unit", v.get("unit") instanceof String ? v.get("unit") : "item");
                return bytes(StateJson.write(out));
            })
            .downgrade(2, p -> {
                Map<String, Object> v = StateJson.object(text(p));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("n", v.get("count"));
                out.put("unit", v.get("unit")); // an extra the v1 reader ignores; keeps the round trip lossless
                return bytes(StateJson.write(out));
            }).build();
        return new CellSpec<>("_test.counter", 2, 1, 512, 0, v2);
    }

    static Map<String, Object> v3(long value, String unit) {
        Map<String, Object> count = new LinkedHashMap<>();
        count.put("value", value);
        count.put("unit", unit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", count);
        return out;
    }

    static Map<String, Object> v2(long value, String unit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", value);
        out.put("unit", unit);
        return out;
    }

    static void trialDowngrade() {
        Clock clock = new Clock();
        AtomicBoolean trial = new AtomicBoolean(true);
        StateCells cells = cells("trial", clock, trial);
        StateCells.Cell<Map<String, Object>> c = cells.cell("counter", counter(3));
        c.set(v3(4, "km"));
        check(c.meta().version == 2, "in trial a v3 cell is written as v2");
        check(StateJson.same(c.get(), v3(4, "km")), "and reads back as the same v3 value");
        trial.set(false);
        c.set(v3(5, "km"));
        check(c.meta().version == 3, "after commit it is written as v3");
        int raw = cells.putRaw("raw", 2, bytes("{\"b\":2}"), 1, bytes("{\"a\":1}"));
        check(raw == 2, "putRaw out of trial writes the current version");
        trial.set(true);
        raw = cells.putRaw("raw", 2, bytes("{\"b\":2}"), 1, bytes("{\"a\":1}"));
        check(raw == 1 && text(cells.getRaw("raw", 2).payload).equals("{\"a\":1}"), "putRaw in trial writes the previous version");
        raw = cells.putRaw("raw", 2, bytes("{\"b\":2}"), -1, null);
        check(raw == 2, "putRaw in trial without a previous encoding writes the current version");
    }

    /** Spec §3.3 rule 5: what was typed during the trial survives the rollback, and the roll forward. */
    static void rollbackKeepsTrialInput() {
        Clock clock = new Clock();
        AtomicBoolean trial = new AtomicBoolean(true);
        File f = new File(tmp, "rollback/agent.kv");
        StateCells newGen = new StateCells(new StateLog(f, 4096), "test", 2, clock.now::get, trial::get);
        newGen.cell("counter", counter(3)).set(v3(42, "km"));
        newGen.log().close();
        // The watchdog rolls back: the v2 generation starts on the same file.
        clock.now.addAndGet(3000);
        StateCells oldGen = new StateCells(new StateLog(f, 4096), "test", 1, clock.now::get, () -> false);
        StateCells.Cell<Map<String, Object>> old = oldGen.cell("counter", counter(2));
        check(StateJson.same(old.get(), v2(42, "km")), "the rolled-back generation reads the trial-time input");
        check(oldGen.parkedCount() == 0, "nothing was quarantined");
        old.set(v2(43, "km"));
        oldGen.log().close();
        clock.now.addAndGet(1000);
        StateCells forward = new StateCells(new StateLog(f, 4096), "test", 3, clock.now::get, () -> false);
        check(StateJson.same(forward.cell("counter", counter(3)).get(), v3(43, "km")), "rolling forward migrates what the old generation wrote");
        forward.log().close();
    }

    static void quarantine() {
        Clock clock = new Clock();
        File f = new File(tmp, "quarantine/agent.kv");
        StateCells newGen = new StateCells(new StateLog(f, 4096), "test", 3, clock.now::get, () -> false);
        newGen.cell("counter", counter(3)).set(v3(7, "km"));
        newGen.cell("other", counter(3)).set(v3(8, "km"));
        newGen.log().close();
        clock.now.addAndGet(1000);
        StateCells oldGen = new StateCells(new StateLog(f, 4096), "test", 2, clock.now::get, () -> false);
        StateCells.Cell<Map<String, Object>> c = oldGen.cell("counter", counter(2));
        check(c.get() == null, "an unknown major version reads as absent");
        check(StateCells.UNKNOWN_VERSION.equals(c.meta().reason), "reason UNKNOWN_VERSION");
        check(oldGen.log().get("counter") == null && oldGen.log().get("quarantine/counter@3") != null, "moved to quarantine/counter@3, not deleted");
        check(oldGen.keys("").equals(Collections.singletonList("other")), "keys() hides parked values");
        check(oldGen.keys("quarantine/").size() == 1, "unless asked for");
        // The old generation writes `other` after parking it: its later write must win on roll forward.
        clock.now.addAndGet(1000);
        oldGen.cell("other", counter(2)).set(v2(9, "km"));
        check(oldGen.log().get("quarantine/other@3") != null, "a write over a newer value parks it first");
        oldGen.log().close();
        clock.now.addAndGet(1000);
        StateCells forward = new StateCells(new StateLog(f, 4096), "test", 4, clock.now::get, () -> false);
        check(StateJson.same(forward.cell("counter", counter(3)).get(), v3(7, "km")), "rolling forward claims the parked value back");
        check(StateJson.same(forward.cell("other", counter(3)).get(), v3(9, "km")), "a later write by the old generation wins");
        check(forward.parkedCount() == 0 && forward.keys("quarantine/").isEmpty(), "the quarantine empties once claimed");
        forward.log().close();
    }

    static void quarantineFull() {
        Clock clock = new Clock();
        StateCells cells = cells("qfull", clock, new AtomicBoolean(false));
        for (int i = 0; i < StateCells.QUARANTINE_MAX + 1; i++) cells.putRaw("k/" + i, 5, bytes("v5-" + i), -1, null);
        for (int i = 0; i < StateCells.QUARANTINE_MAX; i++) cells.getRaw("k/" + i, 4);
        check(cells.parkedCount() == StateCells.QUARANTINE_MAX, "64 values parked");
        String last = "k/" + StateCells.QUARANTINE_MAX;
        StateCells.Raw r = cells.getRaw(last, 4);
        check(!r.found && StateCells.UNKNOWN_VERSION.equals(r.reason) && r.parkedVersion == 5, "the 65th reads as unknown");
        check(text(cells.log().get(last)).length() > 0 && cells.log().get("quarantine/" + last + "@5") == null, "and stays where it is");
        expectCode(StateException.QUARANTINE_FULL, () -> cells.putRaw(last, 4, bytes("old"), -1, null), "a write over it is refused");
        expectCode(StateException.QUARANTINE_FULL, () -> cells.removeRaw(last, 4), "so is a clear");
        check(Envelope.decode(cells.log().get(last)).version == 5, "the newer value is intact");
        cells.putRaw("k/0", 5, bytes("again"), -1, null);
        cells.getRaw("k/0", 4);
        check(cells.parkedCount() == StateCells.QUARANTINE_MAX, "re-parking the same key and version reuses its slot");
        check(text(Envelope.decode(cells.log().get("quarantine/k/0@5")).payload).equals("again"), "keeping the later write");
    }

    static void rawApi() {
        Clock clock = new Clock();
        StateCells cells = cells("raw", clock, new AtomicBoolean(false));
        cells.putRaw("panel/main", 1, bytes("{\"open\":[\"sidebar\"]}"), -1, null);
        StateCells.Raw r = cells.getRaw("panel/main", 1);
        check(r.found && r.version == 1 && r.epoch == 9 && text(r.payload).contains("sidebar"), "raw round trip");
        cells.putRaw("panel/main", 2, bytes("{\"open\":[]}"), -1, null);
        cells.removeRaw("panel/main", 1);
        check(cells.log().get("panel/main") == null && cells.log().get("quarantine/panel/main@2") != null, "a clear by an older reader parks the newer value");
        cells.putRaw("panel/x", 1, bytes("{}"), -1, null);
        cells.removeRaw("panel/x", 1);
        check(!cells.getRaw("panel/x", 1).found, "removeRaw");
        cells.log().put("bare", bytes("legacy"));
        StateCells.Raw bare = cells.getRaw("bare", 0);
        check(bare.found && bare.version == 0 && text(bare.payload).equals("legacy"), "a bare value is version 0 to the raw API");
        expectCode(StateException.KEY_INVALID, () -> cells.getRaw("quarantine/x", 1), "quarantine keys are not cell keys");
        expectCode(StateException.BAD_VERSION, () -> cells.getRaw("x", -1), "negative version");
        List<StateCells.Entry> dump = cells.dump();
        check(dump.size() == 2 && dump.get(0).key.equals("quarantine/panel/main@2"), "dump lists parked and live values");
    }

    static void ttl() {
        Clock clock = new Clock();
        StateCells cells = cells("ttl", clock, new AtomicBoolean(false));
        StateCells.Cell<Integer> pager = cells.cell("home/pager", AgentCells.HOME_PAGER); // 10 min
        pager.set(2);
        clock.now.addAndGet(10 * 60_000L);
        check(pager.get() == 2, "exactly at the TTL it is still fresh");
        clock.now.addAndGet(1);
        check(pager.get() == null && StateCells.EXPIRED.equals(pager.meta().reason), "past the TTL it reads as absent");
        clock.now.addAndGet(-(10 * 60_000L + 1));
        pager.set(3);
        clock.now.addAndGet(-5 * 60_000L);
        check(pager.get() == 3, "a clock set back within the TTL keeps it");
        clock.now.addAndGet(-6 * 60_000L);
        check(pager.get() == null, "a clock set back past the TTL: age unknown, reads as absent");
        check(cells.sweep(AgentCells::ttlFor) == 0 && cells.log().get("home/pager") != null, "sweep never deletes a value written in the future");
        clock.now.addAndGet(30 * 60_000L);
        cells.putRaw("session/current", 1, bytes("{\"id\":\"t\"}"), -1, null);
        cells.putRaw("composer/s1/focus", 1, bytes("{}"), -1, null);
        cells.putRaw("composer/s1/focus2", 7, bytes("{}"), -1, null);
        cells.getRaw("composer/s1/focus2", 1); // parked
        cells.log().put("legacy/x", bytes("bare"));
        clock.now.addAndGet(48 * 3_600_000L);
        int removed = cells.sweep(AgentCells::ttlFor);
        check(removed == 2, "sweep removes the two expired TTL cells (home/pager, composer focus): " + removed);
        check(cells.log().get("session/current") != null && cells.log().get("legacy/x") != null, "cells without a TTL and bare values stay");
        check(cells.log().get("quarantine/composer/s1/focus2@7") != null, "parked values are never swept");
    }

    static void migrationGoldens() throws IOException {
        Codec<Map<String, Object>> codec = counterCodec();
        int cases = 0;
        for (int v = 1; v <= 3; v++) {
            Map<String, Object> doc = fixture("_test.counter", v);
            for (Object o : (List<?>) doc.get("cases")) {
                Map<?, ?> c = (Map<?, ?>) o;
                String name = "_test.counter v" + v + " " + c.get("name");
                byte[] payload = bytes(StateJson.write(c.get("payload")));
                try {
                    byte[] latest = codec.upgrade(payload, v, 3);
                    check(StateJson.same(StateJson.parse(text(codec.encode(codec.decode(latest)))), c.get("latest")), name + ": migrates to the latest golden");
                    if (c.containsKey("down")) {
                        byte[] down = codec.downgrade(payload, v);
                        check(StateJson.same(StateJson.parse(text(down)), c.get("down")), name + ": downgrade golden");
                        check(StateJson.same(StateJson.parse(text(codec.upgrade(down, v - 1, v))), c.get("payload")), name + ": downgrade then migrate is lossless");
                    }
                } catch (Exception e) {
                    check(false, name + ": " + e);
                }
                cases++;
            }
        }
        check(cases >= 6, "counter goldens walked: " + cases);
        Clock clock = new Clock();
        StateCells cells = cells("lazy", clock, new AtomicBoolean(false));
        cells.putRaw("counter", 1, bytes("{\"n\":11}"), -1, null);
        StateCells.Cell<Map<String, Object>> c = cells.cell("counter", counter(3));
        check(StateJson.same(c.get(), v3(11, "item")), "a v1 value reads as v3");
        check(Envelope.decode(cells.log().get("counter")).version == 1, "lazy: the migrated value is not written back");
        CellSpec<Map<String, Object>> v3Only = new CellSpec<>("_test.counter", 3, 3, 512, 0, counterCodec());
        check(cells.cell("counter", v3Only).get() == null && StateCells.TOO_OLD.equals(cells.cell("counter", v3Only).meta().reason), "below minRead reads as TOO_OLD");
    }

    static void nativeGoldens() throws IOException {
        for (Map.Entry<String, CellSpec<?>> e : AgentCells.nativeSpecs().entrySet()) {
            CellSpec<?> spec = e.getValue();
            Map<String, Object> doc = fixture(spec.type, spec.version);
            for (Object o : (List<?>) doc.get("cases")) {
                Map<?, ?> c = (Map<?, ?>) o;
                String name = spec.type + " v" + spec.version + " " + c.get("name");
                Object decoded;
                try {
                    decoded = encodeDecode(spec, bytes(StateJson.write(c.get("payload"))));
                } catch (Exception ex) {
                    decoded = null;
                }
                check(StateJson.same(decoded, c.get("latest")), name);
            }
        }
    }

    private static <T> Object encodeDecode(CellSpec<T> spec, byte[] payload) throws Exception {
        T value = spec.codec.decode(spec.codec.upgrade(payload, spec.version, spec.version));
        return StateJson.parse(text(spec.codec.encode(value)));
    }

    static void cellSpecRules() {
        Codec<String> noHistory = Codec.utf8();
        expectIae(() -> new CellSpec<>("a.b", 2, 1, 10, 0, noHistory), "v2 readable from v1 without a migration is refused");
        Codec<String> upOnly = Codec.builder(p -> "", (String s) -> new byte[0]).migrate(1, p -> p).build();
        expectIae(() -> new CellSpec<>("a.b", 2, 1, 10, 0, upOnly), "v2 without a downgrade is refused (rule 2)");
        expectIae(() -> new CellSpec<>("a.b", 1, 2, 10, 0, noHistory), "minRead above version");
        expectIae(() -> new CellSpec<>("a.b", 1, 1, Envelope.MAX_PAYLOAD_BYTES + 1, 0, noHistory), "maxBytes above 16 KB - 13");
        expectIae(() -> new CellSpec<>("A", 1, 1, 10, 0, noHistory), "bad type name");
        new CellSpec<>("a.b", 1, 1, 10, 0, noHistory);
        check(true, "v1 without history is fine");
    }

    @SuppressWarnings("unchecked")
    static void cellsJsonParity() throws IOException {
        Map<String, Object> spec = StateJson.object(new String(Files.readAllBytes(new File("spec/live-state/cells.json").toPath()), StandardCharsets.UTF_8));
        check("haipro.live-state.cells/1".equals(spec.get("schema")) && AgentCells.UNIT.equals(spec.get("unit")), "cells.json schema and unit");
        List<Object> cellsJson = (List<Object>) spec.get("cells");
        check(cellsJson.size() == AgentCells.ALL.size(), "cells.json and AgentCells list the same number of cells");
        for (int i = 0; i < Math.min(cellsJson.size(), AgentCells.ALL.size()); i++) {
            Map<String, Object> j = (Map<String, Object>) cellsJson.get(i);
            AgentCells.Entry a = AgentCells.ALL.get(i);
            boolean same = a.type.equals(j.get("type")) && a.key.equals(j.get("key")) && a.writer.equals(j.get("writer"))
                && a.file.equals(j.get("file")) && a.envelope == (Boolean) j.get("envelope") && a.version == ((Long) j.get("version"))
                && a.minRead == ((Long) j.get("minRead")) && a.maxBytes == ((Long) j.get("maxBytes")) && a.ttlMs == ((Long) j.get("ttlMs"))
                && a.stage.equals(j.get("stage")) && a.compare == (Boolean) j.get("compare");
            check(same, "cells.json[" + i + "] == AgentCells " + a.type);
            for (int v = a.minRead; v <= a.version; v++) {
                check(new File(FIXTURES, a.type + "/v" + v + ".json").isFile(), "golden " + a.type + "/v" + v + ".json exists");
            }
        }
        for (Map.Entry<String, CellSpec<?>> e : AgentCells.nativeSpecs().entrySet()) {
            AgentCells.Entry entry = null;
            for (AgentCells.Entry a : AgentCells.ALL) if (a.type.equals(e.getKey())) entry = a;
            CellSpec<?> s = e.getValue();
            check(entry != null && entry.version == s.version && entry.minRead == s.minRead && entry.maxBytes == s.maxBytes && entry.ttlMs == s.ttlMs,
                "native spec " + e.getKey() + " matches its table row");
        }
        List<Object> order = (List<Object>) spec.get("restoreOrder");
        check(order.equals(Arrays.asList("session", "route", "panel", "composer", "focus", "stream")), "restore order (spec §3.4)");
    }

    static void keys() {
        check(AgentCells.match("composer/thr_1/focus").type.equals("composer.focus"), "middle placeholder");
        check(AgentCells.match("composer/thr_1/attachments").type.equals("composer.attachments"), "attachments");
        check(AgentCells.match("panel/thr_1/chat").type.equals("panel.open"), "a trailing placeholder takes the rest");
        check(AgentCells.match("composer/a/b/focus") == null, "a middle placeholder is one segment");
        check(AgentCells.match("draft/s1") == null, "hot_cut keys are not agent.kv keys");
        check(AgentCells.ttlFor("stream/t") == 3_600_000L && AgentCells.ttlFor("unknown/key") == 0, "ttlFor");
        check(AgentCells.maxBytesFor("home/pager") == 64 && AgentCells.maxBytesFor("future/cell") == Envelope.MAX_PAYLOAD_BYTES, "maxBytesFor");
        Clock clock = new Clock();
        StateCells cells = cells("keys", clock, new AtomicBoolean(false));
        expectCode(StateException.KEY_INVALID, () -> cells.cell(repeat('k', 201), AgentCells.HOME_PAGER), "cell keys are at most 200 bytes");
        cells.cell(repeat('k', 200), AgentCells.HOME_PAGER).set(1);
        cells.putRaw(repeat('k', 200), 9, bytes("{}"), -1, null);
        cells.getRaw(repeat('k', 200), 1);
        check(cells.parkedCount() == 1, "so a 200-byte key still parks (quarantine key fits 256)");
    }

    static void benchmark() {
        StateCells cells = new StateCells(new StateLog(new File(tmp, "bench/agent.kv"), StateLog.INITIAL_CAPACITY), "bench", 1,
            System::currentTimeMillis, () -> false);
        int n = 20_000;
        // Every write differs (a selection that moves), so each one really appends and the log compacts.
        byte[][] payloads = new byte[n][];
        for (int i = 0; i < n; i++) payloads[i] = bytes("{\"focused\":true,\"selStart\":" + i + ",\"selEnd\":" + i + ",\"imeVisible\":true,\"pad\":\"" + repeat('x', 30) + "\"}");
        byte[] payload = payloads[0];
        long[] put = new long[n], get = new long[n];
        for (int i = 0; i < 2000; i++) cells.putRaw("warm/" + (i % 8), 1, payload, -1, null);
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            cells.putRaw("composer/s" + (i % 8) + "/focus", 1, payloads[i], -1, null);
            long t1 = System.nanoTime();
            cells.getRaw("composer/s" + (i % 8) + "/focus", 1);
            long t2 = System.nanoTime();
            put[i] = t1 - t0;
            get[i] = t2 - t1;
        }
        Arrays.sort(put);
        Arrays.sort(get);
        System.out.printf("bench (JVM, logic evidence only): putRaw p50 %.1f us p95 %.1f us p99 %.1f us max %.1f us; getRaw p50 %.1f us p99 %.1f us; %d compactions%n",
            put[n / 2] / 1e3, put[n * 95 / 100] / 1e3, put[n * 99 / 100] / 1e3, put[n - 1] / 1e3, get[n / 2] / 1e3, get[n * 99 / 100] / 1e3,
            cells.log().compactions());
        check(cells.log().compactions() > 0, "the benchmark crossed compactions");
        check(put[n / 2] < 200_000, "putRaw p50 under 200 us on the host JVM");
    }

    // ------------------------------------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    static Map<String, Object> fixture(String type, int version) throws IOException {
        File f = new File(FIXTURES, type + "/v" + version + ".json");
        Map<String, Object> doc = StateJson.object(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        check(type.equals(doc.get("type")) && Long.valueOf(version).equals(doc.get("version")), f + " names its type and version");
        return doc;
    }

    static byte[] record(String key, byte[] value) {
        byte[] k = key.getBytes(StandardCharsets.UTF_8);
        ByteBuffer body = ByteBuffer.allocate(6 + k.length + value.length).order(ByteOrder.LITTLE_ENDIAN);
        body.putShort((short) k.length).putInt(value.length).put(k).put(value);
        CRC32 crc = new CRC32();
        crc.update(body.array());
        return ByteBuffer.allocate(4 + body.capacity()).order(ByteOrder.LITTLE_ENDIAN).putInt((int) crc.getValue()).put(body.array()).array();
    }

    static byte[] le32(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String text(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    static String repeat(char c, int n) {
        char[] a = new char[n];
        Arrays.fill(a, c);
        return new String(a);
    }

    static void check(boolean ok, String what) {
        if (ok) passed++;
        else failures.add(what);
    }

    static void expectCode(String code, Runnable r, String what) {
        try {
            r.run();
            failures.add(what + ": no " + code);
        } catch (StateException e) {
            check(code.equals(e.code) && code.equals(e.getMessage()), what + " (" + e.code + ")");
        } catch (RuntimeException e) {
            failures.add(what + ": " + e);
        }
    }

    static void expectIae(Runnable r, String what) {
        try {
            r.run();
            failures.add(what + ": accepted");
        } catch (IllegalArgumentException e) {
            passed++;
        }
    }

    static void deleteTree(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        f.delete();
    }
}
