package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

/** The conversation list's activity record: latest request, unread replies, read marks and titles. */
public final class ThreadActivityTest {
    private static final String A = "0f0e0d0c-0b0a-4908-8706-050403020100";
    private static final String B = "1f0e0d0c-0b0a-4908-8706-050403020100";
    private static final String C = "2f0e0d0c-0b0a-4908-8706-050403020100";

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static JSONObject user(String thread, String text) throws Exception {
        return new JSONObject().put("threadId", thread).put("item", new JSONObject().put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text))));
    }

    /** agy's turn/started (AgyAcpRuntime.Turn#started): the user's message rides only in the turn's items. */
    private static JSONObject agyStarted(String thread, String text) throws Exception {
        JSONObject user = new JSONObject().put("id", "t-user").put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)));
        return new JSONObject().put("threadId", thread)
                .put("turn", new JSONObject().put("id", "t").put("status", "inProgress").put("items", new JSONArray().put(user)));
    }

    private static JSONObject turn(String thread, String status) throws Exception {
        return new JSONObject().put("threadId", thread).put("turn", new JSONObject().put("id", "t").put("status", status));
    }

    private static JSONObject row(String thread) throws Exception {
        return ThreadActivity.fields(thread, new JSONObject().put("id", thread).put("name", ""));
    }

    public static void main(String[] args) throws Exception {
        ThreadActivity.reset(new JSONObject());
        check(!row(A).has("lastUserText") && !row(A).getBoolean("unread"), "a thread seen before the record starts read");

        // Named threads never ask for a title, so no model run starts on the host.
        ThreadActivity.event("item/completed", user(A, "Plan a\n  Kyoto trip"), true, 1_000);
        check("Plan a Kyoto trip".equals(row(A).getString("lastUserText")), "the latest request, on one line");
        check(row(A).getLong("lastUserAt") == 1_000 && !row(A).getBoolean("unread"), "a request alone is not unread");

        ThreadActivity.event("turn/completed", turn(A, "completed"), true, 2_000);
        check(row(A).getBoolean("unread") && row(A).getLong("lastReplyAt") == 2_000, "a finished reply is unread");

        JSONObject read = ThreadActivity.markRead(A, 3_000);
        check(!read.getBoolean("unread") && read.getLong("readAt") == 3_000 && A.equals(read.getString("threadId")), "markRead clears it");

        ThreadActivity.event("turn/completed", turn(A, "interrupted"), true, 4_000);
        check(!row(A).getBoolean("unread"), "a turn the user stopped brings no new message");
        ThreadActivity.event("turn/completed", turn(A, "failed"), true, 5_000);
        check(row(A).getBoolean("unread"), "a failed turn has an error to read");

        ThreadActivity.event("item/completed", user(A, "Check the flight on Nov 2"), true, 6_000);
        check("Check the flight on Nov 2".equals(row(A).getString("lastUserText")), "the newest request replaces the older");

        JSONObject attachmentOnly = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "userMessage")
                .put("content", new JSONArray().put(new JSONObject().put("type", "localImage").put("path", "/x.png"))));
        ThreadActivity.event("item/completed", attachmentOnly, true, 7_000);
        check(row(A).getLong("lastUserAt") == 6_000, "a message without text keeps the last request");

        StringBuilder long_ = new StringBuilder();
        for (int i = 0; i < 100; i++) long_.append("word ");
        ThreadActivity.event("item/completed", user(A, long_.toString()), true, 8_000);
        check(row(A).getString("lastUserText").length() == ThreadActivity.MAX_TEXT && row(A).getString("lastUserText").endsWith("…"), "long requests are clipped");

        ThreadActivity.event("item/completed", user("not-a-thread", "x"), true, 9_000);
        ThreadActivity.event("item/started", user(B, "x"), true, 9_000);
        check(!row(B).has("lastUserText"), "only completed user items of real threads count");

        ThreadActivity.reset(new JSONObject().put(B, new JSONObject().put("title", "Kyoto travel plan")));
        check("Kyoto travel plan".equals(row(B).getString("name")), "an unnamed row takes the generated title");
        JSONObject own = ThreadActivity.fields(B, new JSONObject().put("id", B).put("name", "My trip"));
        check("My trip".equals(own.getString("name")), "a title the user set wins");

        ThreadActivity.reset(new JSONObject());
        JSONObject reply = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "final_answer").put("text", "## Done\n**The overall layout** is ready for review.\ntaku-menu-app:org.x"));
        ThreadActivity.event("item/completed", reply, true, 10_000);
        check("Done The overall layout is ready for review.".equals(row(A).getString("lastReplyText")), "the final answer, plain: " + row(A).optString("lastReplyText"));
        JSONObject commentary = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "commentary").put("text", "Let me check"));
        ThreadActivity.event("item/completed", commentary, true, 11_000);
        check(row(A).getString("lastReplyText").startsWith("Done"), "commentary between tools is not the reply");
        check(!row(A).has("lastUserText"), "a reply is not the user's request");

        // TurnStep: what a running turn is doing, for the pinned Task capsules.
        JSONObject state = new JSONObject();
        TurnStep.observe(state, "turn/started", new JSONObject().put("threadId", A).put("turn", new JSONObject().put("id", "t")));
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "reasoning").put("id", "r1")));
        for (String delta : new String[]{"**Searching ", "for hotels**\n\nI will look"})
            TurnStep.observe(state, "item/reasoning/summaryTextDelta", new JSONObject().put("itemId", "r1").put("summaryIndex", 0).put("delta", delta));
        check("Searching for hotels".equals(state.getJSONObject("step").getString("title")), "the reasoning heading names the step");
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "webSearch").put("id", "w")));
        check("webSearch".equals(state.getJSONObject("step").getString("type"))
                && "Searching for hotels".equals(state.getJSONObject("step").getString("title")), "a tool keeps the heading that explains it");
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "dynamicToolCall")
                .put("tool", "panels_create").put("namespace", "taku_phone")));
        check("panels_create".equals(state.getJSONObject("step").getString("tool")), "a tool call keeps its own name");
        TurnStep.observe(state, "item/started", new JSONObject().put("item", new JSONObject().put("type", "userMessage")));
        check("dynamicToolCall".equals(state.getJSONObject("step").getString("type")), "the user's own message is not a step");
        TurnStep.observe(state, "turn/completed", new JSONObject().put("turn", new JSONObject().put("id", "t")));
        check(!state.has("step") && !state.has("stepSummary"), "the step ends with its turn");

        // Review fixes: Android reads a JSON-null name as "null"; runtime notes are not typed text;
        // only paired emphasis marks are Markdown.
        check(!ThreadActivity.hasName(new JSONObject().put("name", JSONObject.NULL)), "a JSON-null name is no name");
        check(!ThreadActivity.hasName(new JSONObject().put("name", "null")), "Android's text \"null\" is no name");
        check(!ThreadActivity.hasName(new JSONObject().put("name", "  ")) && !ThreadActivity.hasName(new JSONObject()), "blank or absent is no name");
        check(ThreadActivity.hasName(new JSONObject().put("name", "My trip")), "a real name");
        ThreadActivity.reset(new JSONObject().put(B, new JSONObject().put("title", "Kyoto travel plan")));
        check("Kyoto travel plan".equals(ThreadActivity.fields(B, new JSONObject().put("id", B).put("name", "null")).getString("name")),
                "a generated title replaces Android's \"null\"");
        JSONObject noted = new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "userMessage").put("content", new JSONArray()
                .put(new JSONObject().put("type", "text").put("text", "Which seat?"))
                .put(new JSONObject().put("type", "text").put("text", "The user's message replies to an earlier reply from Taku (quote: reply, id: r1). Quoted:\nYour flight is booked"))
                .put(new JSONObject().put("type", "text").put("text", "The user attached the plugin \"Maps\" (id: maps) to this message."))
                .put(new JSONObject().put("type", "text").put("text", "User-selected attachment: a.pdf\nLocal path: /data/user/0/org.agentos.assistant/files/composer-attachments/x/a.pdf"))));
        check("Which seat?".equals(ThreadActivity.userText(noted.getJSONObject("item"))), "runtime notes are left out: " + ThreadActivity.userText(noted.getJSONObject("item")));
        JSONObject file = new JSONObject().put("type", "agentMessage").put("phase", "final_answer")
                .put("text", "Saved to report_2026_q4.csv, *done* and __checked__; a*b and `snake_case` too.");
        check("Saved to report_2026_q4.csv, done and checked; a*b and snake_case too.".equals(ThreadActivity.replyText(file)),
                "only paired marks go: " + ThreadActivity.replyText(file));
        JSONObject nullTool = new JSONObject();
        TurnStep.observe(nullTool, "item/started", new JSONObject().put("item", new JSONObject().put("type", "webSearch").put("tool", JSONObject.NULL).put("server", "null")));
        check(!nullTool.getJSONObject("step").has("tool") && !nullTool.getJSONObject("step").has("server"), "a null tool name is no name");

        // Issue #131 F01: a reply is its readable text; the reply protocol is never shown.
        String protocol = "@taku.reply/1\n{\"catalogVersion\":\"taku-chat-feed-1\",\"root\":\"card\"}";
        check(ThreadActivity.readable(protocol).isEmpty() && ThreadActivity.readable("```\n" + protocol + "\n```").isEmpty(), "protocol text is never a reply");
        ThreadActivity.reset(new JSONObject());
        ThreadActivity.event("item/completed", new JSONObject().put("threadId", A).put("item", new JSONObject().put("type", "agentMessage")
                .put("phase", "final_answer").put("text", protocol)), true, 1);
        check(!row(A).has("lastReplyText"), "a raw protocol item is not recorded");
        ThreadActivity.event("turn/completed", turn(A, "completed"), true, 2, "The overall layout is **ready** for review.");
        check("The overall layout is ready for review.".equals(row(A).getString("lastReplyText")), "the turn's readable reply is recorded");
        // F01 / F02 for records saved by earlier builds: repaired as they load.
        JSONObject old = new JSONObject()
                .put(A, new JSONObject().put("lastUserText", "Reply only: Quote received. The user's message replies to the card (quote: card, id: c1). Quoted: Hi")
                        .put("lastReplyText", protocol))
                .put(B, new JSONObject().put("lastUserText", "The user attached the plugin \"Maps\" (id: maps) to this message.").put("lastReplyText", "Fine"));
        check(ThreadActivity.repair(old), "old records change");
        check("Reply only: Quote received.".equals(old.getJSONObject(A).getString("lastUserText")), "the request keeps only what was typed");
        check(!old.getJSONObject(A).has("lastReplyText") && old.getJSONObject(A).getBoolean("replyPending"), "a protocol reply waits to be rebuilt");
        check(!old.getJSONObject(B).has("lastUserText") && "Fine".equals(old.getJSONObject(B).getString("lastReplyText")), "a note-only request goes; a readable reply stays");
        check(!ThreadActivity.repair(old), "repair is idempotent");
        ThreadActivity.reset(old);
        check(ThreadActivity.replyPending(A), "pending until the list rebuilds it");
        ThreadActivity.restoreReply(A, "## Done\nThe overall layout is ready");
        check(!ThreadActivity.replyPending(A) && "Done The overall layout is ready".equals(row(A).getString("lastReplyText")), "rebuilt from the conversation");
        ThreadActivity.restoreReply(B, protocol);
        check("Fine".equals(row(B).getString("lastReplyText")), "an unreadable rebuild keeps nothing new");

        // First-round titles: the first request is kept for the title; naming starts only when an unnamed
        // conversation's turn completed, through the record ThreadActivity owns (SessionAutoTitle has the policy).
        java.util.List<String> applied = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.List<String> inputs = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        // Daemon threads, and the model on its own runner like production: a title job waits for the model's
        // answer, so one shared single thread would only ever see the timeout (and a failed check must not
        // leave a non-daemon worker keeping the JVM alive).
        java.util.concurrent.ThreadFactory daemon = r -> { Thread t = new Thread(r, "test-title"); t.setDaemon(true); return t; };
        java.util.concurrent.ExecutorService jobs = java.util.concurrent.Executors.newSingleThreadExecutor(daemon);
        java.util.concurrent.ExecutorService answers = java.util.concurrent.Executors.newCachedThreadPool(daemon);
        SessionAutoTitle titles = new SessionAutoTitle((instructions, input, timeout) -> { inputs.add(input); return "“Kyoto travel plan.”"; },
                new SessionAutoTitle.Names() {
                    public String current(String thread) { return ""; }
                    public void apply(String thread, String title) { applied.add(thread + "=" + title); }
                }, ThreadActivity.STORE, () -> null, jobs, answers, () -> 42L);
        titles.modelTimeoutMillis = 5_000;
        ThreadActivity.useAutoTitle(titles);
        try {
            ThreadActivity.reset(new JSONObject());
            ThreadActivity.event("item/completed", user(A, "Plan a Kyoto trip"), false, 1);
            ThreadActivity.event("item/completed", user(A, "Make it four days"), false, 2);
            check("Plan a Kyoto trip".equals(ThreadActivity.STORE.read(A).optString("firstUserText")), "the first request is kept for the title");
            ThreadActivity.event("turn/completed", turn(A, "failed"), false, 3);
            ThreadActivity.event("turn/completed", turn(A, "completed"), true, 4, "Here is a plan");
            check(inputs.isEmpty() && !ThreadActivity.STORE.read(A).has("title"), "a failed turn or a named conversation starts nothing");
            ThreadActivity.event("turn/completed", turn(A, "completed"), false, 5, "Here is a four-day plan");
            for (int i = 0; i < 200 && titles.inFlight(A); i++) Thread.sleep(10);
            jobs.submit(() -> { }).get();
            check("Kyoto travel plan".equals(ThreadActivity.STORE.read(A).optString("title")) && applied.equals(java.util.List.of(A + "=Kyoto travel plan")),
                    "the first completed round is named once: " + applied);
            check(inputs.size() == 1 && inputs.get(0).contains("Plan a Kyoto trip") && inputs.get(0).contains("four-day plan"), "from the first request and the reply");
            check("Kyoto travel plan".equals(row(A).getString("name")), "the unnamed row shows it");
            ThreadActivity.event("turn/completed", turn(A, "completed"), false, 6, "More");
            jobs.submit(() -> { }).get();
            check(inputs.size() == 1, "later rounds never ask again");
            // agy (the default runtime) never sends item/completed for the user's message.
            ThreadActivity.event("turn/started", agyStarted(C, "下周去杭州玩两天，推荐三个景点"), false, 7);
            ThreadActivity.event("turn/started", agyStarted(C, "再加一个夜景"), false, 8);
            ThreadActivity.event("item/completed", user(C, "再加一个夜景"), false, 9);
            JSONObject agy = ThreadActivity.STORE.read(C);
            check("下周去杭州玩两天，推荐三个景点".equals(agy.optString("firstUserText")) && "再加一个夜景".equals(agy.optString("lastUserText")),
                    "agy's turn/started records the first and latest request: " + agy);
            check("再加一个夜景".equals(row(C).optString("lastUserText")), "and the list shows agy's latest request");
            ThreadActivity.event("turn/completed", turn(C, "completed"), false, 10, "九溪烟树、浴鹄湾、北山街");
            for (int i = 0; i < 200 && titles.inFlight(C); i++) Thread.sleep(10);
            jobs.submit(() -> { }).get();
            check(applied.contains(C + "=Kyoto travel plan") && inputs.size() == 2 && inputs.get(1).contains("下周去杭州"),
                    "an agy conversation is named after its first round: " + applied);
            ThreadActivity.titleSetByUser(B);
            check(ThreadActivity.STORE.read(B).optBoolean("titleLocked"), "a rename by hand locks the title");
        } finally {
            jobs.shutdownNow();
            answers.shutdownNow();
            ThreadActivity.useAutoTitle(null);
        }

        try { ThreadActivity.markRead("../x", 1); check(false, "markRead checks the identifier"); }
        catch (IllegalArgumentException expected) { }
        System.out.println("PASS ThreadActivityTest: latest request and reply, unread replies, read marks, titles, turn steps");
    }
}
