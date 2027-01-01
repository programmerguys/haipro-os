package org.agentos.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

public final class AgentGatewayProtocolTest {
    private static final String THREAD = "00000000-0000-4000-8000-000000000001";
    private static final String KEY = "00000000-0000-4000-8000-000000000002";
    private static int assertions;
    private interface Checked { void run() throws Exception; }
    private static void check(boolean value) { assertions++; if (!value) throw new AssertionError(); }
    private static void rejects(Checked check) throws Exception {
        assertions++; try { check.run(); } catch (Exception expected) { return; }
        throw new AssertionError("Expected rejection");
    }
    private static void rejectsWithCode(String code, Checked check) throws Exception {
        assertions++;
        try { check.run(); }
        catch (java.io.IOException expected) {
            if (code.equals(expected.getMessage())) return;
            throw new AssertionError("Expected " + code + ", got " + expected.getMessage(), expected);
        }
        throw new AssertionError("Expected " + code);
    }
    private static void primaryReplies() throws Exception {
        JSONObject provenance = new JSONObject().put("kind", "primary-assistant-reply").put("threadId", THREAD)
                .put("turnId", "turn").put("contractHash", "a".repeat(64)).put("anchorOrdinal", 1)
                .put("anchorHash", "b".repeat(64)).put("sourceItemIds", new JSONArray().put("source-a").put("source-b"));
        JSONObject reply = new JSONObject().put("schema", "taku.main-reply/1").put("id", "reply-1").put("key", "primary-card")
                .put("revision", 3).put("readableText", "Coffee\nTotal 12.50 USD").put("provenance", provenance)
                .put("lifecycle", new JSONObject().put("phase", "completed"))
                .put("card", new JSONObject().put("request", new JSONObject().put("version", 2).put("key", "primary-card").put("mode", "card")
                        .put("title", "Coffee").put("summary", "Total 12.50 USD").put("blocks", new JSONArray()).put("actions", new JSONArray()))
                        .put("view", new JSONObject().put("catalogVersion", "taku-ui-1").put("signature", "fixture")
                                .put("metrics", new JSONObject().put("level", "primary").put("ms", 0).put("inputTokens", JSONObject.NULL).put("llmUsage", JSONObject.NULL)))
                        .put("assembly", new JSONObject()));
        reply.getJSONObject("card").getJSONObject("view").put("spec", new JSONObject().put("root", "root").put("elements", new JSONObject()
                .put("root", new JSONObject().put("type", "Card").put("props", new JSONObject().put("title", new JSONObject().put("$state", "/data/title")))
                        .put("children", new JSONArray().put("authorization")))
                .put("authorization", new JSONObject().put("type", "Text").put("props", new JSONObject().put("text", new JSONObject().put("$state", "/data/summary")))
                        .put("children", new JSONArray()))));
        JSONArray items = new JSONArray().put(new JSONObject().put("id", "source-a").put("type", "agentMessage")
                .put("replyId", "reply-1").put("text", reply.getString("readableText")))
                .put(new JSONObject().put("id", "source-b").put("type", "agentMessage").put("text", ""));
        JSONObject event = new JSONObject().put("schema", "taku.session-events/1").put("brokerEpoch", KEY).put("threadId", THREAD)
                .put("seq", 12).put("method", "session/reply").put("params", new JSONObject().put("turnId", "turn").put("reply", reply).put("items", items));
        JSONObject visible = AgentGatewayProtocol.sessionEvent(event, THREAD).getJSONObject("params");
        check(visible.length() == 3 && visible.getJSONObject("reply").similar(reply) && visible.getJSONArray("items").similar(items));
        JSONObject nativeTurn = new JSONObject().put("id", "turn").put("mainReplies", new JSONObject().put("reply-1", reply)).put("items", items);
        JSONObject nativeThread = new JSONObject().put("id", THREAD).put("turns", new JSONArray().put(nativeTurn)).put("accessToken", "private");
        JSONObject snapshot = AgentGatewayProtocol.threadView(nativeThread);
        check(!snapshot.has("accessToken") && snapshot.getJSONArray("turns").getJSONObject(0).getJSONObject("mainReplies").getJSONObject("reply-1").similar(reply));
        JSONObject terminal = new JSONObject(event.toString()).put("method", "turn/completed").put("params", new JSONObject().put("turn", nativeTurn));
        check(AgentGatewayProtocol.sessionEvent(terminal, THREAD).getJSONObject("params").getJSONObject("turn").getJSONObject("mainReplies").getJSONObject("reply-1").similar(reply));
        JSONObject baseline = new JSONObject(event.toString()).put("method", "session/snapshot").put("params", new JSONObject().put("thread", nativeThread));
        check(AgentGatewayProtocol.sessionEvent(baseline, THREAD).getJSONObject("params").getJSONObject("thread").getJSONArray("turns")
                .getJSONObject(0).getJSONObject("mainReplies").getJSONObject("reply-1").similar(reply));
        JSONObject wrong = new JSONObject(event.toString());
        wrong.getJSONObject("params").getJSONObject("reply").getJSONObject("provenance").put("turnId", "other");
        rejects(() -> AgentGatewayProtocol.sessionEvent(wrong, THREAD));
        JSONObject missingItems = new JSONObject(event.toString()); missingItems.getJSONObject("params").remove("items");
        rejects(() -> AgentGatewayProtocol.sessionEvent(missingItems, THREAD));
        JSONObject extra = new JSONObject(event.toString()); extra.getJSONObject("params").put("request", new JSONObject());
        rejects(() -> AgentGatewayProtocol.sessionEvent(extra, THREAD));
        JSONObject input = new JSONObject().put("threadId", THREAD).put("turnId", "turn").put("replyId", "reply-1");
        JSONObject canonical = new JSONObject().put("ok", true).put("threadId", THREAD).put("turnId", "turn").put("reply", reply);
        int[] reads = {0};
        AgentGatewayProtocol.NativeRead nativeRead = request -> {
            reads[0]++;
            check(request.length() == 5 && request.getString("op").equals("mainReply") && request.getString("action").equals("read"));
            check(request.getString("threadId").equals(THREAD) && request.getString("turnId").equals("turn") && request.getString("replyId").equals("reply-1"));
            return canonical;
        };
        JSONObject read = AgentGatewayProtocol.replyRead(input, nativeRead);
        check(read.getJSONObject("reply").similar(visible.getJSONObject("reply")) && reads[0] == 1);
        for (String field : new String[]{"request", "view", "limit", "action"}) {
            JSONObject invalid = new JSONObject(input.toString()).put(field, "untrusted");
            check(AgentGatewayProtocol.replyRead(invalid, nativeRead).getJSONObject("error").getString("code").equals("INVALID_ARGUMENT"));
        }
        for (JSONObject invalid : new JSONObject[]{new JSONObject(input.toString()).put("threadId", "../thread"),
                new JSONObject(input.toString()).put("turnId", 3), new JSONObject(input.toString()).put("replyId", JSONObject.NULL),
                new JSONObject(input.toString()).put("replyId", "x".repeat(161)), new JSONObject().put("threadId", THREAD)})
            check(AgentGatewayProtocol.replyRead(invalid, nativeRead).getJSONObject("error").getString("code").equals("INVALID_ARGUMENT"));
        check(reads[0] == 1);
        for (String code : new String[]{"THREAD_UNAVAILABLE", "TURN_UNAVAILABLE", "REPLY_UNAVAILABLE", "INVALID_ARGUMENT"}) {
            JSONObject error = AgentGatewayProtocol.replyReadError(code);
            check(AgentGatewayProtocol.replyRead(input, request -> error).similar(error));
        }
        check(AgentGatewayProtocol.replyRead(input, request -> {throw new java.io.IOException("socket lost");})
                .getJSONObject("error").getString("code").equals("REPLY_UNAVAILABLE"));
        check(AgentGatewayProtocol.replyRead(input, request -> {throw new java.io.IOException();})
                .getJSONObject("error").getString("code").equals("REPLY_UNAVAILABLE"));
        JSONObject summaries = AgentGatewayProtocol.replyRead(new JSONObject().put("threadId", THREAD).put("turnId", "turn"), request -> {
            check(request.length() == 4 && !request.has("replyId"));
            return new JSONObject().put("ok", true).put("threadId", THREAD).put("turnId", "turn").put("replies", new JSONArray()
                    .put(new JSONObject().put("id", "reply-1").put("readableText", "Coffee\nTotal 12.50 USD").put("hasCard", true)));
        });
        check(summaries.getJSONArray("replies").length() == 1 && !summaries.has("reply"));
        JSONObject protectedRead = new JSONObject(input.toString()).put("action", "read");
        check(AgentGatewayProtocol.request("mainReply", protectedRead.toString()).getString("replyId").equals("reply-1"));
        rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request("mainReply", new JSONObject(protectedRead.toString()).put("action", "write").toString()));
    }
    public static void main(String[] args) throws Exception {
        // BUG-0063: TAKU's conversation is one shared record; "" (no thread yet) is a value, not a missing ID.
        check(AgentGatewayProtocol.request("readMainThread", "{}").length() == 0);
        check(AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"\"}").getString("threadId").isEmpty());
        check(AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"0f0e0d0c-0b0a-4908-8706-050403020100\"}").has("threadId"));
        rejects(() -> AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"not-a-thread\"}"));
        rejects(() -> AgentGatewayProtocol.request("setMainThread", "{}"));
        rejects(() -> AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"\",\"extra\":1}"));
        rejects(() -> AgentGatewayProtocol.request("readMainThread", "{\"threadId\":\"0f0e0d0c-0b0a-4908-8706-050403020100\"}"));
        JSONObject send = new JSONObject().put("threadId", THREAD).put("requestId", KEY).put("text", "Hello");
        check(AgentGatewayProtocol.request("sendMessage", send.toString()).getString("text").equals("Hello"));
        JSONObject live = new JSONObject(send.toString()).put("taskId", "12345");
        for (String action : new String[]{"live/task-read", "live/task-replace", "live/task-cancel"}) {
            check(AgentGatewayProtocol.request(action, live.toString()).similar(live));
            for (String field : new String[]{"threadId", "taskId", "requestId", "text"}) {
                JSONObject missing = new JSONObject(live.toString()); missing.remove(field);
                rejects(() -> AgentGatewayProtocol.request(action, missing.toString()));
                JSONObject wrongType = new JSONObject(live.toString()).put(field, 12);
                rejects(() -> AgentGatewayProtocol.request(action, wrongType.toString()));
            }
            for (String field : new String[]{"turnId", "action", "permissionMode", "goalActive"})
                rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put(field, "untrusted").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("threadId", "../thread").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("requestId", "../receipt").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("taskId", "../12345").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("taskId", "1".repeat(21)).toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("text", " ").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("text", "x".repeat(16001)).toString()));
        }
        rejects(() -> AgentGatewayProtocol.request("rpc", "{}"));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("command", "sh").toString()));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("text", " ").toString()));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("threadId", "../../secret").toString()));
        rejects(() -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("refresh", "true").toString()));
        rejects(() -> AgentGatewayProtocol.request("openSettings", "{\"page\":\"file:///data\"}"));
        check(AgentGatewayProtocol.request("bindSystemAiModel", "{\"scene\":\"memory.text\",\"model\":\"gemini-4-neon\"}").getString("model").equals("gemini-4-neon"));
        rejects(() -> AgentGatewayProtocol.request("bindSystemAiModel", "{\"scene\":\"memory.text\",\"model\":\"gemini-4-neon\",\"credentials\":\"secret\"}"));
        rejects(() -> AgentGatewayProtocol.request("readSystemAi", "{\"command\":\"settings\"}"));
        check(AgentGatewayProtocol.request("readAccount", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("readAccount", "{\"refreshToken\":true}"));
        check(AgentGatewayProtocol.request("readJev", "{}").length() == 0);
        // Removed with the retired gateway and its extra providers: refused as unknown actions.
        for (String retired : new String[]{"bindSystemAi", "reorderSystemAi", "deleteSystemAiGroup",
                "connectChatGpt", "cancelChatGpt", "connectJev", "enableJev", "takuAccountRead", "takuAccountLogin",
                "takuAccountGoogle", "takuAccountCancel", "takuAccountRefresh", "takuAccountLogout", "takuAccountClearExpired",
                "accounts/login", "accounts/cancel", "accounts/keys", "accounts/saveKey", "accounts/removeKey"})
            rejectsWithCode("UNSUPPORTED_ACTION", () -> AgentGatewayProtocol.request(retired, "{}"));
        check(AgentGatewayProtocol.request("openSettings", "{\"page\":\"account\"}").getString("page").equals("account"));
        rejectsWithCode("INVALID_SETTINGS_PAGE", () -> AgentGatewayProtocol.request("openSettings", "{\"page\":\"login\"}"));
        rejectsWithCode("UNSUPPORTED_PLUGIN_OPERATION", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"rpc\"}"));
        rejectsWithCode("INVALID_argument", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"show\",\"argument\":\"\"}"));
        rejectsWithCode("INVALID_name", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"call-tool\",\"name\":false}"));
        rejectsWithCode("INVALID_arguments", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"call-tool\",\"arguments\":[]}"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"ping\",\"command\":\"sh\"}"));
        // The Proactivity page's view of the event bus: the GUI operations only, `args` left to the task service.
        for (String operation : new String[]{"status", "list", "set", "delete", "authorize", "proposals", "confirm", "decline", "log"})
            check(AgentGatewayProtocol.request("events", new JSONObject().put("operation", operation).put("args", new JSONObject()).toString()).getString("operation").equals(operation));
        JSONObject binding = AgentGatewayProtocol.request("events", new JSONObject().put("operation", "set").put("args", new JSONObject()
                .put("threadId", THREAD).put("source", "calendar").put("matchKey", "*").put("doNotDisturb", JSONObject.NULL)).toString()).getJSONObject("args");
        check(binding.getString("source").equals("calendar") && binding.has("doNotDisturb") && binding.isNull("doNotDisturb"));
        // Producing events, purging a conversation and the buffer stay with the Agent interface.
        for (String operation : new String[]{"publish", "purge", "buffer", "clearBuffer", "rpc", "wait"})
            rejectsWithCode("UNSUPPORTED_EVENT_OPERATION", () -> AgentGatewayProtocol.request("events", new JSONObject().put("operation", operation).put("args", new JSONObject()).toString()));
        // A request can never name the native operation or its action itself.
        for (String key : new String[]{"op", "action"})
            rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("events", new JSONObject().put("operation", "list").put("args", new JSONObject().put(key, "appPermissions")).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("events", "{\"operation\":\"list\",\"args\":{},\"threadId\":\"" + THREAD + "\"}"));
        rejectsWithCode("INVALID_operation", () -> AgentGatewayProtocol.request("events", "{\"operation\":7,\"args\":{}}"));
        rejects(() -> AgentGatewayProtocol.request("events", "{\"operation\":\"list\"}"));
        rejects(() -> AgentGatewayProtocol.request("events", "{\"operation\":\"list\",\"args\":[]}"));
        rejectsWithCode("UNSUPPORTED_ACTION", () -> AgentGatewayProtocol.request("events/list", "{}"));
        // The chat's delegation cards and the Task surface: read, refresh and stop delegated work, browse the computers'
        // outside conversations, adopt one as a native run and keep talking to it; starting fresh work stays with the Agent.
        for (String operation : new String[]{"list", "status", "events", "cancel", "adopt", "send", "sessions_list", "sessions_read"})
            check(AgentGatewayProtocol.request("delegates", new JSONObject().put("operation", operation).put("args", new JSONObject()).toString()).getString("operation").equals(operation));
        JSONObject adoptCall = AgentGatewayProtocol.delegateExchange("adopt", new JSONObject().put("nodeId", "mac-mini").put("source", "codex")
                .put("sourceSessionId", "019a0000-0000-7000-8000-00000000c0de").put("prompt", "continue"));
        check(adoptCall.getString("op").equals("haipro") && adoptCall.getString("action").equals("delegate/adopt")
                && adoptCall.getString("source").equals("codex") && adoptCall.getString("prompt").equals("continue"));
        check(AgentGatewayProtocol.delegateExchange("send", new JSONObject().put("taskId", "dg_0123456789abcdef01234567").put("prompt", "more"))
                .getString("action").equals("delegate/send"));
        // delegates list: the chat timeline cards' read, passed to delegate/list with its filters unchanged.
        JSONObject delegateList = AgentGatewayProtocol.delegateExchange("list", new JSONObject().put("limit", 50).put("refresh", true).put("status", "running"));
        check(delegateList.getString("op").equals("haipro") && delegateList.getString("action").equals("delegate/list") && delegateList.getInt("limit") == 50
                && delegateList.getBoolean("refresh") && delegateList.getString("status").equals("running") && delegateList.length() == 5);
        JSONObject listCall = AgentGatewayProtocol.delegateExchange("sessions_list", new JSONObject().put("source", "claude").put("limit", 20));
        check(listCall.getString("action").equals("sessions/list") && listCall.getString("scope").equals("remote") && listCall.getString("source").equals("claude"));
        JSONObject readCall = AgentGatewayProtocol.delegateExchange("sessions_read", new JSONObject().put("scope", "remote").put("source", "t3")
                .put("sessionId", "thread-alpha").put("nodeId", "mac-mini"));
        check(readCall.getString("action").equals("sessions/read") && readCall.getString("scope").equals("remote"));
        // Only the computers' conversations: never this phone's own (scope local / all) through this surface.
        for (String scope : new String[]{"local", "all"})
            rejectsWithCode("UNSUPPORTED_SESSION_SCOPE", () -> AgentGatewayProtocol.request("delegates", new JSONObject().put("operation", "sessions_list")
                    .put("args", new JSONObject().put("scope", scope)).toString()));
        rejectsWithCode("UNSUPPORTED_SESSION_SCOPE", () -> AgentGatewayProtocol.delegateExchange("sessions_read", new JSONObject().put("scope", 1)));
        for (String operation : new String[]{"start", "nodes", "../start", "cleanup", "capabilities", "sessions_send", "sessions_stop", "sessions/list"})
            rejectsWithCode("UNSUPPORTED_DELEGATE_OPERATION", () -> AgentGatewayProtocol.request("delegates", new JSONObject().put("operation", operation).put("args", new JSONObject()).toString()));
        for (String key : new String[]{"op", "action"})
            for (String operation : new String[]{"cancel", "adopt", "sessions_list"})
                rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("delegates", new JSONObject().put("operation", operation).put("args", new JSONObject().put(key, "delegate/start")).toString()));
        rejects(() -> AgentGatewayProtocol.request("delegates", "{\"operation\":\"list\"}"));
        // v2.0 Projects / Supervisors: a flat {op, ...fields} request per operation, owner-only, mapped onto projects/<op>.
        String pid = "proj_0123456789abcdef";
        check(AgentGatewayProtocol.ACTIONS.contains("projects") && AgentGatewayProtocol.PROJECT_OPERATIONS.equals(java.util.Set.of("list", "create", "update", "delete", "tasks", "overview")));
        JSONObject projectList = AgentGatewayProtocol.projectExchange(new JSONObject().put("op", "list"));
        check(projectList.getString("op").equals("haipro") && projectList.getString("action").equals("projects/list") && projectList.length() == 2);
        JSONObject projectCreate = AgentGatewayProtocol.projectExchange(new JSONObject(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create")
                .put("name", "Renma").put("icon", "hammer").put("defaultNodeId", "mac-mini").put("defaultCwd", "/srv/work")
                .put("paths", new JSONArray().put("/srv/work").put("/srv/api")).put("defaultProvider", "claude")
                .put("defaultModel", "claude-opus-5-5").put("systemPrompt", "iOS only").toString()).toString()));
        check(projectCreate.getString("action").equals("projects/create") && projectCreate.getString("name").equals("Renma")
                && projectCreate.getJSONArray("paths").length() == 2
                && projectCreate.getString("systemPrompt").equals("iOS only") && projectCreate.getString("op").equals("haipro"));
        JSONObject projectUpdate = AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("archived", true)
                .put("defaultCwd", JSONObject.NULL).put("paths", JSONObject.NULL).put("name", "Renma iOS").toString());
        check(projectUpdate.getBoolean("archived") && projectUpdate.isNull("defaultCwd") && projectUpdate.isNull("paths"));
        rejectsWithCode("INVALID_paths", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A")
                .put("paths", "/not-an-array").toString()));
        JSONArray manyPaths = new JSONArray();
        for (int i = 0; i < 64; i++) manyPaths.put("/srv/repo-" + i);
        check(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "Many")
                .put("paths", manyPaths).toString()).getJSONArray("paths").length() == 64);
        // The Bot settings sheet saves heartbeat, triggers and watched GitHub repositories through the same update.
        JSONObject botUpdate = AgentGatewayProtocol.projectExchange(new JSONObject(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update")
                .put("id", pid).put("pulse", new JSONObject().put("enabled", true)).put("triggers", new JSONArray().put(new JSONObject().put("source", "github")))
                .put("githubRepos", new JSONArray().put("programmerguys/haipro-os").put("Taku-OS/taku-os")).toString()).toString()));
        check(botUpdate.getString("action").equals("projects/update") && botUpdate.getJSONArray("githubRepos").length() == 2
                && botUpdate.getJSONObject("pulse").getBoolean("enabled") && botUpdate.getJSONArray("triggers").length() == 1);
        check(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("githubRepos", JSONObject.NULL)
                .put("triggers", JSONObject.NULL).put("pulse", JSONObject.NULL).toString()).isNull("githubRepos"));
        check(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A")
                .put("githubRepos", new JSONArray().put("owner/app")).toString()).getJSONArray("githubRepos").length() == 1);
        rejectsWithCode("INVALID_githubRepos", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid)
                .put("githubRepos", "owner/app").toString()));
        rejectsWithCode("INVALID_githubRepos", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid)
                .put("githubRepos", new JSONArray().put(3)).toString()));
        // No cap on how many repositories or triggers a Bot has: the gateway passes any number through.
        JSONArray manyRepos = new JSONArray(), manyGithubTriggers = new JSONArray();
        for (int i = 0; i < 64; i++) { manyRepos.put("owner/r" + i); manyGithubTriggers.put(new JSONObject().put("source", "github")); }
        JSONObject many = AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid)
                .put("githubRepos", manyRepos).put("triggers", manyGithubTriggers).toString());
        check(many.getJSONArray("githubRepos").length() == 64 && many.getJSONArray("triggers").length() == 64);
        rejectsWithCode("INVALID_pulse", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("pulse", "on").toString()));
        rejectsWithCode("INVALID_triggers", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("triggers", "x").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A")
                .put("pulse", new JSONObject()).toString()));
        // Read-only haipro-connect node list: strictly empty args, no mutation or validation params.
        check(AgentGatewayProtocol.ACTIONS.contains("remote/nodes"));
        check(AgentGatewayProtocol.request("remote/nodes", "{}").length() == 0);
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("remote/nodes", new JSONObject().put("validate", new JSONObject()).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("remote/nodes", new JSONObject().put("action", "remote/dispatch").toString()));
        // The GitHub watcher: owner-only actions mapped onto haipro github/<op>; the token never rides in the argument string.
        check(AgentGatewayProtocol.ACTIONS.containsAll(AgentGatewayProtocol.GITHUB_ACTIONS));
        JSONObject githubStatus = AgentGatewayProtocol.githubExchange("github/status", AgentGatewayProtocol.request("github/status", "{}"), null);
        check(githubStatus.getString("op").equals("haipro") && githubStatus.getString("action").equals("github/status") && githubStatus.length() == 2);
        JSONObject githubConfig = AgentGatewayProtocol.githubExchange("github/config", AgentGatewayProtocol.request("github/config",
                new JSONObject().put("enabled", true).put("intervalSeconds", 600).put("pollNow", true).toString()), null);
        check(githubConfig.getInt("intervalSeconds") == 600 && githubConfig.getBoolean("pollNow") && githubConfig.getString("action").equals("github/config"));
        rejectsWithCode("INVALID_intervalSeconds", () -> AgentGatewayProtocol.request("github/config", new JSONObject().put("intervalSeconds", 60).toString()));
        rejectsWithCode("INVALID_intervalSeconds", () -> AgentGatewayProtocol.request("github/config", new JSONObject().put("intervalSeconds", 1.5).toString()));
        rejectsWithCode("INVALID_enabled", () -> AgentGatewayProtocol.request("github/config", new JSONObject().put("enabled", "yes").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("github/token/set", new JSONObject().put("token", "ghp_x").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("github/status", new JSONObject().put("action", "github/token/clear").toString()));
        rejectsWithCode("KEY_SOURCE_REQUIRED", () -> AgentGatewayProtocol.githubExchange("github/token/set", new JSONObject(), null));
        JSONObject tokenSet = AgentGatewayProtocol.githubExchange("github/token/set", AgentGatewayProtocol.request("github/token/set", "{}"), " ghp_fromdescriptor \n");
        check(tokenSet.getString("token").equals("ghp_fromdescriptor") && tokenSet.getString("action").equals("github/token/set"));
        check(!AgentGatewayProtocol.githubExchange("github/token/clear", new JSONObject(), "ghp_ignored").has("token"));
        check(AgentGatewayProtocol.projectExchange(new JSONObject().put("op", "delete").put("id", pid)).getString("action").equals("projects/delete"));
        JSONObject projectTasks = AgentGatewayProtocol.projectExchange(new JSONObject(AgentGatewayProtocol.request("projects",
                new JSONObject().put("op", "tasks").put("projectId", JSONObject.NULL).put("limit", 50).toString()).toString()));
        check(projectTasks.getString("action").equals("projects/tasks") && projectTasks.isNull("projectId") && projectTasks.getInt("limit") == 50);
        check(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "tasks").put("projectId", pid).toString()).getString("projectId").equals(pid));
        check(AgentGatewayProtocol.request("projects", "{\"op\":\"tasks\"}").getString("op").equals("tasks"));
        for (String operation : new String[]{"archive", "LIST", "../list", "get", ""})
            rejectsWithCode("UNSUPPORTED_PROJECT_OPERATION", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", operation).toString()));
        rejectsWithCode("UNSUPPORTED_PROJECT_OPERATION", () -> AgentGatewayProtocol.request("projects", "{}"));
        rejectsWithCode("UNSUPPORTED_PROJECT_OPERATION", () -> AgentGatewayProtocol.request("projects", "{\"op\":3}"));
        // A request never names the native action, nor fields another operation (or the store) owns.
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "list").put("action", "projects/delete").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "list").put("id", pid).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A").put("archived", true).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A").put("conversationId", THREAD).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("latestSummary", "x").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "delete").put("id", pid).put("name", "x").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "tasks").put("status", "running").toString()));
        // Field shapes; the task service validates the values themselves.
        rejectsWithCode("INVALID_name", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").toString()));
        rejectsWithCode("INVALID_name", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", " ").toString()));
        rejectsWithCode("INVALID_name", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("name", JSONObject.NULL).toString()));
        rejectsWithCode("INVALID_icon", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A").put("icon", 7).toString()));
        rejectsWithCode("INVALID_systemPrompt", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A")
                .put("systemPrompt", "x".repeat(4001)).toString()));
        rejectsWithCode("INVALID_defaultCwd", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A")
                .put("defaultCwd", JSONObject.NULL).toString()));
        rejectsWithCode("INVALID_archived", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("archived", "true").toString()));
        JSONObject projectPin = AgentGatewayProtocol.projectExchange(new JSONObject().put("op", "update").put("id", pid).put("pinned", true));
        check(projectPin.getString("action").equals("projects/update") && projectPin.getBoolean("pinned") && !projectPin.has("archived"));
        check(!AgentGatewayProtocol.projectExchange(new JSONObject().put("op", "update").put("id", pid).put("pinned", false)).getBoolean("pinned"));
        rejectsWithCode("INVALID_pinned", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("pinned", "true").toString()));
        rejectsWithCode("INVALID_pinned", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("pinned", JSONObject.NULL).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "create").put("name", "A").put("pinned", true).toString()));
        for (Object limit : new Object[]{0, 101, 1.5, "10"})
            rejectsWithCode("INVALID_limit", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "tasks").put("limit", limit).toString()));
        for (Object id : new Object[]{"proj_xyz", "dg_0123456789abcdef", 12, JSONObject.NULL})
            rejectsWithCode("INVALID_PROJECT_ID", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "delete").put("id", id).toString()));
        rejectsWithCode("INVALID_PROJECT_ID", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("name", "x").toString()));
        rejectsWithCode("INVALID_PROJECT_ID", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "tasks").put("projectId", "nope").toString()));
        // CE-01: projects/overview, pulse on update, triggers on create & update (matching BotSettingsSheet payloads).
        JSONObject projectOverview = AgentGatewayProtocol.projectExchange(new JSONObject(AgentGatewayProtocol.request("projects", "{\"op\":\"overview\"}").toString()));
        check(projectOverview.getString("op").equals("haipro") && projectOverview.getString("action").equals("projects/overview") && projectOverview.length() == 2);
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "overview").put("id", pid).toString()));
        JSONObject pulsePayload = new JSONObject().put("enabled", true).put("intervalMinutes", 30).put("quietHours", "23:00-08:00");
        JSONArray triggersPayload = new JSONArray().put(new JSONObject().put("id", "trg_a1b2c3d4").put("enabled", true).put("source", "lark")
                .put("appPackage", "com.ss.android.lark").put("keywords", new JSONArray().put("发布")).put("senderFilter", "ops")
                .put("cooldownSeconds", 60).put("respectQuietHours", true).put("instruction", "Check release status"));
        JSONObject botSettingsUpdate = AgentGatewayProtocol.projectExchange(new JSONObject(AgentGatewayProtocol.request("projects",
                new JSONObject().put("op", "update").put("id", pid).put("pulse", pulsePayload).put("triggers", triggersPayload).toString()).toString()));
        check(botSettingsUpdate.getString("action").equals("projects/update")
                && botSettingsUpdate.getJSONObject("pulse").getInt("intervalMinutes") == 30
                && botSettingsUpdate.getJSONArray("triggers").length() == 1);
        JSONObject clearPulseAndTriggers = AgentGatewayProtocol.request("projects",
                new JSONObject().put("op", "update").put("id", pid).put("pulse", JSONObject.NULL).put("triggers", JSONObject.NULL).toString());
        check(clearPulseAndTriggers.isNull("pulse") && clearPulseAndTriggers.isNull("triggers"));
        JSONObject createWithTriggers = AgentGatewayProtocol.projectExchange(new JSONObject(AgentGatewayProtocol.request("projects",
                new JSONObject().put("op", "create").put("name", "Ops Bot").put("triggers", triggersPayload).toString()).toString()));
        check(createWithTriggers.getString("action").equals("projects/create") && createWithTriggers.getJSONArray("triggers").length() == 1);
        check(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid)
                .put("pulse", new JSONObject().put("quietHours", "")).toString()).getJSONObject("pulse").getString("quietHours").isEmpty());
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("projects",
                new JSONObject().put("op", "create").put("name", "A").put("pulse", pulsePayload).toString()));
        for (Object badPulse : new Object[]{"on", new JSONArray(), new JSONObject().put("unknown", 1),
                new JSONObject().put("enabled", "yes"), new JSONObject().put("intervalMinutes", 5),
                new JSONObject().put("intervalMinutes", 1441), new JSONObject().put("intervalMinutes", 30.5),
                new JSONObject().put("quietHours", "25:00-08:00"), new JSONObject().put("quietHours", 123)})
            rejectsWithCode("INVALID_pulse", () -> AgentGatewayProtocol.request("projects",
                    new JSONObject().put("op", "update").put("id", pid).put("pulse", badPulse).toString()));
        for (Object badTriggers : new Object[]{"none", new JSONObject(), new JSONArray().put("not-an-object"),
                new JSONArray().put(new JSONObject().put("source", "email")),
                new JSONArray().put(new JSONObject().put("source", "lark").put("extra", 1)),
                new JSONArray().put(new JSONObject().put("source", "lark").put("enabled", "true")),
                new JSONArray().put(new JSONObject().put("source", "lark").put("cooldownSeconds", -1)),
                new JSONArray().put(new JSONObject().put("source", "lark").put("keywords", "single")),
                new JSONArray().put(new JSONObject().put("source", "lark").put("keywords", new JSONArray().put(7)))})
            rejectsWithCode("INVALID_triggers", () -> AgentGatewayProtocol.request("projects",
                    new JSONObject().put("op", "update").put("id", pid).put("triggers", badTriggers).toString()));
        // No count caps: any number of triggers, and any number of keywords per trigger (each keyword still at most 60 chars);
        // only the request's byte size is bounded (REQUEST_TOO_LARGE).
        JSONArray manyKeywords = new JSONArray(), manyTriggers = new JSONArray();
        for (int i = 0; i < 30; i++) manyKeywords.put("kw" + i);
        for (int i = 0; i < 64; i++) manyTriggers.put(new JSONObject().put("source", "custom").put("keywords", manyKeywords));
        check(AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid).put("triggers", manyTriggers).toString())
                .getJSONArray("triggers").length() == 64);
        rejectsWithCode("INVALID_triggers", () -> AgentGatewayProtocol.request("projects", new JSONObject().put("op", "update").put("id", pid)
                .put("triggers", new JSONArray().put(new JSONObject().put("source", "custom").put("keywords", new JSONArray().put("x".repeat(61))))).toString()));
        rejectsWithCode("UNSUPPORTED_ACTION", () -> AgentGatewayProtocol.request("projects/list", "{}"));
        // Artifacts & controlled read-only file access (`artifacts/*`, `files/read`).
        for (String act : new String[]{"artifacts/publish", "artifacts/mark", "artifacts/list", "artifacts/read", "files/read"}) {
            check(AgentGatewayProtocol.ACTIONS.contains(act));
        }
        JSONObject artPub = AgentGatewayProtocol.artifactFileExchange("artifacts/publish",
                AgentGatewayProtocol.request("artifacts/publish", new JSONObject()
                        .put("conversationId", THREAD).put("title", "Report").put("content", "# Hello").toString()));
        check(artPub.getString("op").equals("haipro") && artPub.getString("action").equals("artifacts/publish")
                && artPub.getString("title").equals("Report"));
        check(AgentGatewayProtocol.limit("artifacts/publish") >= 2_500_000);
        JSONObject fileRead = AgentGatewayProtocol.artifactFileExchange("files/read",
                AgentGatewayProtocol.request("files/read", new JSONObject().put("path", "/tmp/a.md").put("nodeId", "mac-mini").toString()));
        check(fileRead.getString("op").equals("haipro") && fileRead.getString("action").equals("files/read")
                && fileRead.getString("nodeId").equals("mac-mini"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("artifacts/list", new JSONObject().put("op", "haipro").toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("files/read", new JSONObject().put("path", "/tmp/a.md").put("extra", 1).toString()));
        rejectsWithCode("INVALID_path", () -> AgentGatewayProtocol.request("files/read", new JSONObject().put("path", " ").toString()));
        // HaiPro hosts no HTML mini apps any more (apps are native APKs): the gateway has no `miniapps` action.
        rejectsWithCode("UNSUPPORTED_ACTION", () -> AgentGatewayProtocol.request("miniapps", "{\"operation\":\"list\",\"args\":{}}"));
        rejectsWithCode("UNSUPPORTED_ACTION", () -> AgentGatewayProtocol.request("miniapps/list", "{}"));
        rejects(() -> AgentGatewayProtocol.request("steer", new JSONObject().put("threadId", THREAD)
                .put("expectedTurnId", "turn-1").put("text", "extra").toString()));
        rejects(() -> AgentGatewayProtocol.request("cancelQueued", new JSONObject().put("threadId", THREAD)
                .put("taskId", "../ready").toString()));
        check(AgentGatewayProtocol.request("cancelQueued", new JSONObject().put("threadId", THREAD)
                .put("taskId", "12345").toString()).getString("taskId").equals("12345"));
        JSONObject threadWorkspaces = new JSONObject().put("threadId", THREAD);
        JSONObject homeWorkspaces = new JSONObject().put("scope", "home");
        check(AgentGatewayProtocol.request("getWorkspaces", threadWorkspaces.toString()).similar(threadWorkspaces));
        check(AgentGatewayProtocol.request("getWorkspaces", homeWorkspaces.toString()).similar(homeWorkspaces));
        rejects(() -> AgentGatewayProtocol.request("getWorkspaces", "{}"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("getWorkspaces",
                new JSONObject().put("scope", "home").put("threadId", THREAD).toString()));
        for (Object scope : new Object[]{"desktop", "", true, JSONObject.NULL}) {
            rejectsWithCode("INVALID_WORKSPACE_SCOPE", () -> AgentGatewayProtocol.request("getWorkspaces",
                    new JSONObject().put("scope", scope).toString()));
        }
        rejects(() -> AgentGatewayProtocol.request("openWorkspace", new JSONObject().put("threadId", THREAD)
                .put("screenKey", "default").put("generation", KEY).toString()));
        JSONObject workspaceLease = new JSONObject().put("threadId", THREAD)
                .put("screenKey", "task-0123456789abcdef0123").put("generation", KEY);
        check(AgentGatewayProtocol.request("openWorkspace", workspaceLease.toString()).similar(workspaceLease));
        JSONObject homeWorkspace = new JSONObject(workspaceLease.toString()).put("source", "home");
        check(AgentGatewayProtocol.request("openWorkspace", homeWorkspace.toString()).similar(homeWorkspace));
        for (Object source : new Object[]{"session", "", true, JSONObject.NULL}) {
            homeWorkspace.put("source", source);
            rejectsWithCode("INVALID_WORKSPACE_SOURCE",
                    () -> AgentGatewayProtocol.request("openWorkspace", homeWorkspace.toString()));
        }
        JSONObject question = new JSONObject().put("key", KEY).put("method", "phone/confirmAction")
                .put("params", new JSONObject().put("threadId", THREAD));
        JSONObject auth = new JSONObject().put("key", "auth").put("method", "account/chatgptAuthTokens/refresh")
                .put("params", new JSONObject().put("threadId", THREAD).put("accessToken", "sensitive"));
        JSONObject other = new JSONObject(question.toString()); other.getJSONObject("params").put("threadId", KEY);
        JSONObject state = new JSONObject().put("ready", true).put("requests", new JSONArray().put(question).put(auth).put(other))
                .put("credentials", new JSONObject().put("accessToken", "sensitive"));
        JSONObject view = AgentGatewayProtocol.nativeView(state, THREAD);
        check(view.getJSONArray("requests").length() == 1);
        check(view.getInt("unsupportedRequestCount") == 1);
        check(!view.has("credentials"));
        check(AgentGatewayProtocol.pending(state, THREAD, KEY).getString("method").equals("phone/confirmAction"));
        rejects(() -> AgentGatewayProtocol.pending(state, KEY, "auth"));
        rejects(() -> AgentGatewayProtocol.pending(state, THREAD, "auth"));
        JSONObject cleaned = (JSONObject) AgentGatewayProtocol.clean(new JSONObject().put("text", "ordinary conversation")
                .put("nested", new JSONObject().put("AccessToken", "secret").put("api_key", "secret").put("value", 1)), 0);
        check(cleaned.getJSONObject("nested").length() == 1);
        check(cleaned.getString("text").equals("ordinary conversation"));
        JSONObject secretQuestion = new JSONObject().put("key", KEY).put("method", "item/tool/requestUserInput")
                .put("params", new JSONObject().put("threadId", THREAD).put("questions", new JSONArray()
                        .put(new JSONObject().put("id", "secret").put("isSecret", true))));
        JSONObject secretState = new JSONObject().put("requests", new JSONArray().put(secretQuestion));
        check(AgentGatewayProtocol.nativeView(secretState, THREAD).getJSONArray("requests").length() == 0);
        rejects(() -> AgentGatewayProtocol.pending(secretState, THREAD, KEY));
        check(((JSONObject) AgentGatewayProtocol.clean(new JSONObject().put("access_token", "secret"), 0)).length() == 0);
        JSONObject globalAuth = new JSONObject(auth.toString()); globalAuth.getJSONObject("params").remove("threadId");
        JSONObject globalView = AgentGatewayProtocol.nativeView(new JSONObject().put("requests", new JSONArray().put(globalAuth)), THREAD);
        check(globalView.getInt("unsupportedRequestCount") == 1 && globalView.getJSONArray("requests").length() == 0);
        JSONObject subscribe = new JSONObject().put("threadId", THREAD).put("brokerEpoch", KEY).put("afterSeq", 12);
        check(AgentGatewayProtocol.request("subscribeSession", subscribe.toString()).getLong("afterSeq") == 12);
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("afterSeq", -1).toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("afterSeq", "12").toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("afterSeq", 1.5).toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject().put("threadId", THREAD).put("afterSeq", 1).toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("method", "account/read").toString()));
        check(AgentGatewayProtocol.request("unsubscribeSession", new JSONObject().put("subscriptionId", KEY).toString()).getString("subscriptionId").equals(KEY));
        check(AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("statusOnly", true).toString()).getBoolean("statusOnly"));
        rejects(() -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("statusOnly", true).put("refresh", true).toString()));
        JSONObject delta = new JSONObject().put("schema", "taku.session-events/1").put("brokerEpoch", KEY).put("threadId", THREAD)
                .put("seq", 1).put("method", "item/agentMessage/delta").put("params", new JSONObject().put("turnId", "turn")
                        .put("itemId", "item").put("delta", "中文🙂").put("authorization", "secret").put("extra", "private"));
        String typed = "Notes\n\n[taku.menu-context/1]\nmy own words";
        for (String key : new String[]{"threadName", "name"}) {
            JSONObject rename = new JSONObject(delta.toString()).put("method", "thread/name/updated")
                    .put("params", new JSONObject().put(key, "Lunch\n\n[taku.menu-co"));
            check(AgentGatewayProtocol.sessionEvent(rename, THREAD).getJSONObject("params").getString(key).equals("Lunch"));
            rename.getJSONObject("params").put(key, typed);
            check(AgentGatewayProtocol.sessionEvent(rename, THREAD).getJSONObject("params").getString(key).equals(typed));
        }
        JSONObject visibleDelta = AgentGatewayProtocol.sessionEvent(delta, THREAD);
        check(visibleDelta.getJSONObject("params").length() == 3 && visibleDelta.getJSONObject("params").getString("delta").equals("中文🙂"));
        rejects(() -> AgentGatewayProtocol.sessionEvent(delta, KEY));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(delta.toString()).put("method", "account/updated"), THREAD));
        // A public reasoning summary streams by its own event; raw reasoning content has none.
        JSONObject thought = new JSONObject(delta.toString()).put("method", "item/reasoning/summaryTextDelta").put("params", new JSONObject().put("turnId", "turn")
                .put("itemId", "rs_1").put("summaryIndex", 1).put("delta", "**Weighing** 中文🙂").put("threadId", THREAD).put("extra", "private"));
        JSONObject visibleThought = AgentGatewayProtocol.sessionEvent(thought, THREAD).getJSONObject("params");
        check(visibleThought.length() == 4 && visibleThought.getString("delta").equals("**Weighing** 中文🙂") && visibleThought.getInt("summaryIndex") == 1
                && visibleThought.getString("itemId").equals("rs_1"));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(thought.toString()).put("method", "item/reasoning/textDelta"), THREAD));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(thought.toString()).put("method", "item/reasoning/summaryPartAdded"), THREAD));
        JSONObject thinking = new JSONObject(delta.toString()).put("method", "item/completed").put("params", new JSONObject().put("turnId", "turn").put("completedAtMs", 22_500)
                .put("item", new JSONObject().put("id", "rs_1").put("type", "reasoning").put("summary", new JSONArray().put("Final thought")).put("durationMs", 21_500)));
        JSONObject visibleThinking = AgentGatewayProtocol.sessionEvent(thinking, THREAD).getJSONObject("params");
        check(visibleThinking.length() == 2 && visibleThinking.getJSONObject("item").getJSONArray("summary").getString(0).equals("Final thought")
                && visibleThinking.getJSONObject("item").getInt("durationMs") == 21_500);
        JSONObject streamSnapshot = new JSONObject(delta.toString()).put("method", "session/snapshot").put("params", new JSONObject().put("thread",
                new JSONObject().put("id", THREAD).put("turns", new JSONArray()).put("accessToken", "secret")));
        check(!AgentGatewayProtocol.sessionEvent(streamSnapshot, THREAD).getJSONObject("params").getJSONObject("thread").has("accessToken"));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(streamSnapshot.toString()).put("params", new JSONObject().put("thread", new JSONObject().put("id", KEY))), THREAD));
        // Generated UI: bounded Jev questions, a larger fence only for the catalog prompt and saved layouts.
        JSONObject uiQuestion = new JSONObject().put("type", "choice").put("instructions", "Pick the root").put("criteria", new JSONObject().put("card", "A card"));
        JSONObject decide = new JSONObject().put("state", new JSONObject()).put("questions", new JSONObject().put("root", uiQuestion));
        check(AgentGatewayProtocol.request("decide", decide.toString()).has("questions"));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject()).toString()));
        JSONObject manyOptions = new JSONObject();
        for (int i = 0; i < 241; i++) manyOptions.put("option_" + i, "Option " + i);
        check(AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject()
                .put("reaction", new JSONObject(uiQuestion.toString()).put("criteria", manyOptions))).toString()).has("questions"));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject()
                .put("root", new JSONObject(uiQuestion.toString()).put("criteria", new JSONObject()))).toString()));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject().put("root", new JSONObject(uiQuestion.toString()).put("type", "noul"))).toString()));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("model", "other").toString()));
        JSONObject generate = new JSONObject().put("requestId", KEY).put("instructions", "x".repeat(70_000)).put("prompt", "Water tracker").put("catalogVersion", "taku-ui-1");
        rejects(() -> AgentGatewayProtocol.request("generateUi", generate.toString()));
        check(AgentGatewayProtocol.request("generateUi", new JSONObject(generate.toString()).put("instructions", "x".repeat(59_000)).toString()).has("prompt"));
        rejects(() -> AgentGatewayProtocol.request("generateUi", new JSONObject(generate.toString()).put("instructions", "x").put("catalogVersion", "../v").toString()));
        JSONObject pin = new JSONObject().put("source",new JSONObject().put("kind","matter").put("matterId",THREAD+"/coffee-weekday")).put("requestId",KEY);
        check(PanelProtocol.parse("panels/pin",pin).getJSONObject("source").getString("matterId").equals(THREAD+"/coffee-weekday"));
        rejects(() -> PanelProtocol.parse("panels/pin",new JSONObject(pin.toString()).put("request",new JSONObject())));
        rejects(() -> PanelProtocol.parse("panels/pin",new JSONObject(pin.toString()).put("source",new JSONObject().put("kind","matter").put("matterId",THREAD+"/../escape"))));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("text", "x".repeat(60_000)).toString()));
        check(PanelProtocol.parse("panels/list",new JSONObject().put("cursor",JSONObject.NULL)).length()==1);
        check(PanelProtocol.INSTANCE.describe().getString("version").equals("taku.panels/1"));
        for(Object limit:new Object[]{0,101,1.5,"2"})rejects(()->PanelProtocol.parse("panels/list",new JSONObject().put("limit",limit)));
        rejects(()->PanelProtocol.parse("panels/rename",new JSONObject().put("panelId",THREAD).put("requestId",KEY).put("expectedMetadataRevision",-1).put("title","name")));
        check(PanelProtocol.parse("panels/rename",new JSONObject().put("panelId",THREAD).put("requestId",KEY).put("expectedMetadataRevision",0).put("title","  "+"𐐀".repeat(120)+"  ")).getString("title").codePointCount(0,240)==120);
        check(AgentGatewayProtocol.request("setAppPermissionScope",
                new JSONObject().put("packageName", "com.macedonga.visor").put("scope", "taku.root").put("allowed", true).toString())
                .getString("scope").equals("taku.root"));
        check(AgentGatewayProtocol.request("setAppPermissionScope",
                new JSONObject().put("packageName", "com.macedonga.visor").put("scope", "memory.read").put("allowed", false).toString())
                .getString("scope").equals("memory.read"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("setAppPermissionScope",
                new JSONObject().put("packageName", "com.macedonga.visor").put("scope", "taku.root").put("allowed", true).put("extra", 1).toString()));
        check(AgentGatewayProtocol.request("getWorkspaces",
                new JSONObject().put("scope", "home").toString()).getString("scope").equals("home"));
        rejectsWithCode("INVALID_WORKSPACE_SCOPE", () -> AgentGatewayProtocol.request("getWorkspaces",
                new JSONObject().put("scope", "taku.root").toString()));
        primaryReplies();
        System.out.println("AgentGatewayProtocolTest: " + assertions + " assertions passed");
    }
}
