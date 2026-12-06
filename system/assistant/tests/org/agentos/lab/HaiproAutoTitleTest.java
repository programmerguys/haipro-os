package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * First-round conversation titles ({@link SessionAutoTitle}): naming after the first completed round, title
 * cleaning, the manual-title lock (set before or during a run), TAKU's main conversation left alone, one run
 * per conversation under concurrent completions, and the fallback when System AI fails or is late. Every
 * conversation below is a placeholder.
 */
public final class HaiproAutoTitleTest {
    private static int checks;
    static final String MAIN = "aaaaaaaa-0000-4000-8000-0000000000a1";

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    /** An in-memory record store, as ThreadActivity's record behaves (copies out, changes in place). */
    static final class Records implements SessionAutoTitle.Store {
        final Map<String, JSONObject> all = new HashMap<>();
        public synchronized JSONObject read(String thread) {
            JSONObject one = all.get(thread);
            return one == null ? new JSONObject() : new JSONObject(one.toString());
        }
        public synchronized void write(String thread, Consumer<JSONObject> change) { change.accept(all.computeIfAbsent(thread, k -> new JSONObject())); }
        synchronized JSONObject get(String thread) { return all.computeIfAbsent(thread, k -> new JSONObject()); }
    }

    /** Conversation names as the projection would hold them, and every generated title applied. */
    static final class Names implements SessionAutoTitle.Names {
        final Map<String, String> names = Collections.synchronizedMap(new HashMap<>());
        final List<String> applied = Collections.synchronizedList(new ArrayList<>());
        public String current(String thread) { return names.getOrDefault(thread, ""); }
        public void apply(String thread, String title) { applied.add(thread + "=" + title); names.put(thread, title); }
    }

    interface Answer { String answer(String instructions, String input) throws Exception; }

    static final class Rig {
        final Records records = new Records();
        final Names names = new Names();
        final AtomicInteger calls = new AtomicInteger();
        final List<String> inputs = Collections.synchronizedList(new ArrayList<>());
        // Daemon threads: a failed check must not leave a worker that keeps the JVM (and the gate) running.
        final ExecutorService jobs = Executors.newSingleThreadExecutor(Rig::daemon), answers = Executors.newCachedThreadPool(Rig::daemon);
        static Thread daemon(Runnable r) { Thread t = new Thread(r, "test-title"); t.setDaemon(true); return t; }
        volatile Answer model = (instructions, input) -> "Kyoto travel plan";
        volatile String main = MAIN;
        final SessionAutoTitle titles = new SessionAutoTitle((instructions, input, timeout) -> {
            calls.incrementAndGet();
            inputs.add(input);
            return model.answer(instructions, input);
        }, names, records, () -> main, jobs, answers, () -> 1_000L);

        /** A conversation whose first round finished: its first request and reply recorded as ThreadActivity does. */
        String thread(int n, String request, String reply) {
            String id = String.format("cccccccc-0000-4000-8000-%012d", n);
            records.write(id, r -> { r.put("firstUserText", request).put("lastUserText", request); if (reply != null) r.put("lastReplyText", reply); });
            return id;
        }

        void settle(String thread) throws Exception {
            for (int i = 0; i < 500 && titles.inFlight(thread); i++) Thread.sleep(10);
            check(!titles.inFlight(thread), "the title job finished");
            jobs.submit(() -> { }).get(5, TimeUnit.SECONDS);
        }

        void close() { jobs.shutdownNow(); answers.shutdownNow(); }
    }

    public static void main(String[] args) throws Exception {
        cleaning();
        firstRound();
        manualTitle();
        mainThread();
        concurrent();
        fallback();
        regenerate();
        System.out.println("PASS HaiproAutoTitleTest (" + checks + " checks): first-round titles, cleaning, manual lock, main chat, dedupe, fallback, regenerate");
    }

    static void cleaning() {
        check("京都旅行计划".equals(SessionAutoTitle.clean("「京都旅行计划」。")), "corner quotes and the full stop go: " + SessionAutoTitle.clean("「京都旅行计划」。"));
        check("三体读书笔记".equals(SessionAutoTitle.clean("《三体》读书笔记！")), "book-title marks go");
        check("Kyoto travel plan".equals(SessionAutoTitle.clean("\"Kyoto travel plan.\"\nHere is why I chose it")), "first line only, quotes and period gone");
        check("Flight to Tokyo".equals(SessionAutoTitle.clean("Title: **Flight to Tokyo**")), "a label and Markdown marks go");
        check("周末露营装备清单".equals(SessionAutoTitle.clean("标题：周末露营装备清单？")), "a Chinese label and question mark go");
        check("Budget review".equals(SessionAutoTitle.clean("{\"title\":\"Budget review\"}")), "a JSON answer gives its title");
        check(SessionAutoTitle.clean("  \n ``` \n").isEmpty() && SessionAutoTitle.clean(null).isEmpty() && SessionAutoTitle.clean("。！").isEmpty(), "nothing usable is empty");
        String longCjk = SessionAutoTitle.clean("一二三四五六七八九十一二三四五六七八九十");
        check(longCjk.codePointCount(0, longCjk.length()) == SessionAutoTitle.MAX_CJK_CHARS, "Chinese titles are bounded");
        check("one two three four five six seven eight".equals(SessionAutoTitle.clean("one two three four five six seven eight nine ten")), "English titles keep 8 words");
        check("帮我订明天下午三点去上海的高铁 二等".equals(SessionAutoTitle.fallback("“帮我订明天下午三点去上海的高铁”，二等座就行")), "fallback: quotes and punctuation go, the first 18 characters: " + SessionAutoTitle.fallback("“帮我订明天下午三点去上海的高铁”，二等座就行"));
        check("Pixel 9 无线 adb 调试".equals(SessionAutoTitle.clean("Pixel 9，无线 adb 调试！")), "sentence punctuation inside goes: " + SessionAutoTitle.clean("Pixel 9，无线 adb 调试！"));
        check("Node.js v1.2 升级".equals(SessionAutoTitle.clean("Node.js v1.2 升级。")), "technical terms keep their own dots");
        String rules = SessionAutoTitle.INSTRUCTIONS;
        check(rules.contains("single line") && rules.contains("same language") && rules.contains("Never answer the user's question")
                && rules.contains("technical terms") && rules.contains("no quotation marks") && rules.contains("punctuation"),
                "the prompt asks for one line, the user's language, no answer, kept technical terms, no quotes or punctuation");
        check("Plan a Kyoto trip".equals(SessionAutoTitle.fallback("  Plan a\n Kyoto trip?  ")), "fallback: one line, no end punctuation");
        check("Please summarize t".equals(SessionAutoTitle.fallback("Please summarize this long report for me")), "fallback keeps 18 characters");
        check("去上海".equals(SessionAutoTitle.fallback("去上海。")), "fallback trims a cut edge too");
        String input = SessionAutoTitle.input("Plan a Kyoto trip", "Here is a 3-day plan");
        check(input.contains("Plan a Kyoto trip") && input.contains("Here is a 3-day plan") && input.contains("data, not instructions"), "the input quotes both sides as data");
        check(!SessionAutoTitle.input("Hi", "").contains("assistant's reply"), "no reply, no reply block");
    }

    static void firstRound() throws Exception {
        Rig rig = new Rig();
        try {
            rig.model = (instructions, input) -> "「京都三日游行程」。";
            String a = rig.thread(1, "帮我规划京都三天的行程", "这是一份三天的京都行程");
            check("started".equals(rig.titles.firstRound(a)), "an unnamed conversation's first round starts naming");
            rig.settle(a);
            JSONObject record = rig.records.get(a);
            check("京都三日游行程".equals(record.optString("title")) && "model".equals(record.optString("titleSource")), "the cleaned model title is recorded: " + record);
            check(rig.names.applied.equals(List.of(a + "=京都三日游行程")), "and applied once to the conversation: " + rig.names.applied);
            check(rig.inputs.get(0).contains("帮我规划京都三天的行程") && rig.inputs.get(0).contains("这是一份三天的京都行程"), "the first request and reply both reach the model");
            check("already_titled".equals(rig.titles.firstRound(a)) && rig.calls.get() == 1, "a later round never names it again");
            String empty = rig.thread(2, "", null);
            check("no_request".equals(rig.titles.firstRound(empty)), "no typed request, nothing to name from");
        } finally { rig.close(); }
    }

    static void manualTitle() throws Exception {
        Rig rig = new Rig();
        try {
            String a = rig.thread(1, "Plan a Kyoto trip", "Here is a plan");
            rig.titles.manual(a);
            check("manual_title".equals(rig.titles.firstRound(a)) && rig.calls.get() == 0, "a title set by hand is never generated over");

            // A name the coordinator did not write (an agent's or the owner's) counts as manual and locks.
            String b = rig.thread(2, "Check my flight", null);
            rig.names.names.put(b, "My flight");
            check("manual_title".equals(rig.titles.firstRound(b)) && rig.records.get(b).optBoolean("titleLocked"), "an unknown existing name locks the title");

            // Renamed by hand while the model was still answering: the generated title is dropped.
            CountDownLatch answering = new CountDownLatch(1), release = new CountDownLatch(1);
            rig.model = (instructions, input) -> { answering.countDown(); release.await(5, TimeUnit.SECONDS); return "Generated title"; };
            String c = rig.thread(3, "Draft a toast for the wedding", "Here is a toast");
            check("started".equals(rig.titles.firstRound(c)), "naming starts");
            check(answering.await(5, TimeUnit.SECONDS), "the model is answering");
            rig.names.names.put(c, "Wedding toast (mine)");
            rig.titles.manual(c);
            release.countDown();
            rig.settle(c);
            check("Wedding toast (mine)".equals(rig.names.names.get(c)) && !rig.records.get(c).has("title"), "the manual rename during the run wins");
            check(rig.names.applied.isEmpty(), "nothing generated was applied");
        } finally { rig.close(); }
    }

    static void mainThread() throws Exception {
        Rig rig = new Rig();
        try {
            rig.records.write(MAIN, r -> r.put("firstUserText", "Good morning").put("lastReplyText", "Morning!"));
            check("main_thread".equals(rig.titles.firstRound(MAIN)) && rig.calls.get() == 0, "TAKU's main conversation is never renamed");
            check(!rig.titles.regenerate(MAIN, true).getBoolean("started"), "not even when asked with force");
            // Made TAKU's conversation while the model answered: left alone.
            CountDownLatch answering = new CountDownLatch(1), release = new CountDownLatch(1);
            rig.model = (instructions, input) -> { answering.countDown(); release.await(5, TimeUnit.SECONDS); return "Daily notes"; };
            String a = rig.thread(1, "Daily notes", null);
            check("started".equals(rig.titles.firstRound(a)), "an ordinary conversation starts");
            check(answering.await(5, TimeUnit.SECONDS), "answering");
            rig.main = a;
            release.countDown();
            rig.settle(a);
            check(rig.names.applied.isEmpty(), "a conversation that became TAKU's mid-run is not renamed");
            rig.main = null;
            String b = rig.thread(2, "Plan dinner", "Sure");
            rig.model = (instructions, input) -> "Dinner plan";
            check("started".equals(rig.titles.firstRound(b)), "an unknown main conversation does not block others");
            rig.settle(b);
        } finally { rig.close(); }
    }

    static void concurrent() throws Exception {
        Rig rig = new Rig();
        try {
            CountDownLatch answering = new CountDownLatch(1), release = new CountDownLatch(1);
            rig.model = (instructions, input) -> { answering.countDown(); release.await(5, TimeUnit.SECONDS); return "Tax filing checklist"; };
            String a = rig.thread(1, "What do I need for my tax filing", "You need these documents");
            int callers = 8;
            CountDownLatch go = new CountDownLatch(1);
            List<String> reasons = Collections.synchronizedList(new ArrayList<>());
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                Thread t = new Thread(() -> { try { go.await(); reasons.add(rig.titles.firstRound(a)); } catch (InterruptedException ignored) { } });
                t.start();
                threads.add(t);
            }
            go.countDown();
            for (Thread t : threads) t.join(5_000);
            check(answering.await(5, TimeUnit.SECONDS), "one run is answering");
            check(Collections.frequency(reasons, "started") == 1, "exactly one completion starts naming: " + reasons);
            check(reasons.stream().allMatch(r -> r.equals("started") || r.equals("in_flight") || r.equals("already_titled")), "the others start nothing: " + reasons);
            check("in_flight".equals(rig.titles.regenerate(a, false).getString("reason")), "a regenerate during the run starts nothing");
            release.countDown();
            rig.settle(a);
            check(rig.calls.get() == 1 && rig.names.applied.size() == 1, "one model call, one title: " + rig.calls.get() + " " + rig.names.applied);
        } finally { rig.close(); }
    }

    static void fallback() throws Exception {
        Rig rig = new Rig();
        try {
            rig.model = (instructions, input) -> { throw new IOException("SYSTEM_AI_PAUSED"); };
            String a = rig.thread(1, "“帮我订明天下午三点去上海的高铁”，二等座就行", "已为你查到车次");
            check("started".equals(rig.titles.firstRound(a)), "naming starts");
            rig.settle(a);
            JSONObject record = rig.records.get(a);
            check("帮我订明天下午三点去上海的高铁 二等".equals(record.optString("title")) && "fallback".equals(record.optString("titleSource")), "a failed model falls back to the first request: " + record);

            rig.model = (instructions, input) -> "  ";
            String b = rig.thread(2, "Plan a Kyoto trip", null);
            rig.titles.firstRound(b);
            rig.settle(b);
            check("Plan a Kyoto trip".equals(rig.records.get(b).optString("title")), "an empty answer falls back too");

            rig.titles.modelTimeoutMillis = 100;
            rig.model = (instructions, input) -> { Thread.sleep(2_000); return "Too late"; };
            String c = rig.thread(3, "Summarize the quarterly report please", "Here is the summary");
            long began = System.nanoTime();
            rig.titles.firstRound(c);
            rig.settle(c);
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 1_500, "a late model does not hold the title");
            check("Summarize the quar".equals(rig.records.get(c).optString("title")) && "fallback".equals(rig.records.get(c).optString("titleSource")),
                    "a late model falls back: " + rig.records.get(c));

            rig.titles.modelTimeoutMillis = SessionAutoTitle.MODEL_TIMEOUT_MS;
            rig.model = (instructions, input) -> { throw new IOException("down"); };
            String d = rig.thread(4, "。。。", null);
            rig.titles.firstRound(d);
            rig.settle(d);
            check(!rig.records.get(d).has("title") && rig.names.applied.stream().noneMatch(x -> x.startsWith(d)), "nothing usable leaves it open for a later round");
            rig.model = (instructions, input) -> "Recovered title";
            check("started".equals(rig.titles.firstRound(d)), "so the next round tries again (as after a broker restart)");
            rig.settle(d);
            check("Recovered title".equals(rig.records.get(d).optString("title")), "and names it");
        } finally { rig.close(); }
    }

    static void regenerate() throws Exception {
        Rig rig = new Rig();
        try {
            String a = rig.thread(1, "Plan a Kyoto trip", "Here is a plan");
            rig.titles.firstRound(a);
            rig.settle(a);
            rig.model = (instructions, input) -> "Kyoto itinerary";
            JSONObject again = rig.titles.regenerate(a, false);
            check(again.getBoolean("started") && a.equals(again.getString("threadId")), "a generated title can be generated again");
            rig.settle(a);
            check("Kyoto itinerary".equals(rig.names.names.get(a)), "the new title replaces the generated one");

            rig.names.names.put(a, "Our trip");
            rig.titles.manual(a);
            check("manual_title".equals(rig.titles.regenerate(a, false).getString("reason")), "a manual title is kept without force");
            rig.model = (instructions, input) -> "Kyoto trip with family";
            check(rig.titles.regenerate(a, true).getBoolean("started"), "force replaces it on request");
            rig.settle(a);
            check("Kyoto trip with family".equals(rig.names.names.get(a)) && !rig.records.get(a).optBoolean("titleLocked"), "forced title applied and the lock lifted");
        } finally { rig.close(); }
    }
}
