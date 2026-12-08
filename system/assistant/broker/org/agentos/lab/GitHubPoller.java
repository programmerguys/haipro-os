package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The phone's own GitHub PR / review / CI watcher: Bots hear about their repositories' pull requests, reviews and CI results
 * without any Mac being on. Runs inside the Broker on its own daemon thread ({@link #start}), never on a caller's thread.
 *
 * <p><b>What is watched.</b> The union of every active Bot's {@code githubRepos} and the {@code owner/repo} sender filters of
 * enabled {@code github} triggers ({@link ProjectSupervisorStore#watchedGithubRepos}). Polling happens only while the poller is
 * enabled <i>and</i> a read-only personal access token is configured (no anonymous 60/h polling; private repositories work).
 *
 * <p><b>Per repository, per round</b> (every {@code intervalSeconds}, default 300, 120–3600):
 * <ol>
 *   <li>{@code GET /repos/{repo}/pulls?state=all&sort=updated&direction=desc&per_page=20}: {@code pr.opened}, {@code pr.updated}
 *       (head SHA moved), {@code pr.merged}, {@code pr.closed}, {@code pr.reopened};
 *   <li>reviews of the open pull requests whose {@code updated_at} moved: newly submitted {@code APPROVED},
 *       {@code CHANGES_REQUESTED} and {@code COMMENTED} reviews (never {@code PENDING} drafts, nor the author's own replies);
 *   <li>check runs (and the combined commit status) of each open pull request's head SHA, folded into
 *       {@code none | pending | success | failure}: only a move to a terminal state is told ({@code ci.failed}, {@code ci.passed}),
 *       pending is never repeated.
 * </ol>
 * Every request is conditional ({@code If-None-Match} with the endpoint's stored ETag): a {@code 304} is skipped without parsing,
 * costs no quota and produces nothing. A repository's first round only records a baseline (open pull requests, reviews, CI
 * states, ETags) and tells nothing; only later rounds report real changes.
 *
 * <p><b>Limits and failures.</b> A {@code 403}/{@code 429} with {@code Retry-After}, or with {@code X-RateLimit-Remaining: 0},
 * pauses every request until the reset; a nearly exhausted quota pauses before it runs out. Network failures and
 * {@code 5xx} back that repository off alone (1m, 2m, 5m, 15m, 30m) until a round succeeds again. A {@code 401} pauses polling
 * until the token is replaced.
 *
 * <p><b>Delivery.</b> Each change becomes one standard event ({@code source: "github"}, {@code origin: "phone"},
 * {@code channel}/{@code repo}: {@code owner/repo}, {@code sender}: the author, {@code priority} {@code high} for CI failures and
 * requested changes, {@code metadata: {repo, prNumber, eventKind, headSha, url}}) handed to {@link BotEventTriggerRouter#route}.
 * Outside text (titles, review bodies, check names) is clipped and sanitized here and fenced with a fresh nonce by the router.
 * Each event carries a stable {@code dedupeKey} ({@code gh:<repo>:pr:<n>:opened | sha:<sha8> | merged:<sha8> | closed:<t> |
 * reopened:<t> | review:<id> | ci:<sha8>:<failed|passed>}) remembered across restarts, so nothing wakes a Bot twice.
 *
 * <p><b>State.</b> {@code <runtime>/haipro/github-poller-state.json} (ETags, snapshots, cursors, dedupe keys, backoff, the last
 * rate-limit reading and the owner's settings), never {@code supervisors.json}. The token lives only in
 * {@code <runtime>/haipro/secrets/github-pat.token} (directory 0700, file 0600, written atomically); it is never put in the
 * state file, a status answer, an error or a log line.
 *
 * <p><b>Calls</b> ({@code haipro} actions, root-scoped on open access, owner-only on the Agent gateway):
 * {@code github/status} → {@code {ok, enabled, tokenConfigured, polling, intervalSeconds, lastPollAtMs?, lastOutcome?,
 * pausedUntilMs?, pauseReason?, rateLimit?, watchedRepos}}; {@code github/config} ({@code enabled?, intervalSeconds?, pollNow?})
 * → the status; {@code github/token/set} ({@code token}) → {@code {ok, configured: true}}; {@code github/token/clear} →
 * {@code {ok, configured: false}}.
 */
final class GitHubPoller {
    static final int VERSION = 1;
    static final String SCHEMA = "haipro.github-poller/1", STATE_NAME = "github-poller-state";
    static final String API = "https://api.github.com";
    static final Set<String> ACTIONS = Set.of("github/status", "github/config", "github/token/set", "github/token/clear");
    static final int DEFAULT_INTERVAL_SECONDS = 300, MIN_INTERVAL_SECONDS = 120, MAX_INTERVAL_SECONDS = 3600;
    static final long[] BACKOFF_MS = {60_000L, 120_000L, 300_000L, 900_000L, 1_800_000L};
    static final long UNAUTHORIZED_PAUSE_MS = 30 * 60_000L, TICK_SECONDS = 30;
    static final int PER_PAGE = 20, MAX_OPEN_TRACKED = 10, MAX_PRS = 60, MAX_SEEN = 2000, LOW_QUOTA = 5;
    static final long SEEN_TTL_MS = 30L * 24 * 3600_000L, NO_CI_WINDOW_MS = 3600_000L, FAILED_CI_WINDOW_MS = 24 * 3600_000L;
    static final Set<String> REVIEW_STATES = Set.of("APPROVED", "CHANGES_REQUESTED", "COMMENTED");
    static final Set<String> FAILED_CONCLUSIONS = Set.of("failure", "timed_out", "cancelled", "action_required", "startup_failure");
    /** A fine-grained ({@code github_pat_}) or classic ({@code ghp_}, …) token, or a legacy 40-hex one. */
    static final String TOKEN_PATTERN = "gh[pousr]_[A-Za-z0-9]{20,251}|github_pat_[A-Za-z0-9_]{20,240}|[0-9a-f]{40}";

    // ---------------------------------------------------------------- collaborators

    /** One HTTP GET (production: {@link #HTTP}). Header names in the answer are lower-case. */
    interface Http { Response get(String url, Map<String, String> headers) throws IOException; }

    static final class Response {
        final int status;
        final Map<String, String> headers;
        final String body;
        Response(int status, Map<String, String> headers, String body) {
            this.status = status;
            Map<String, String> lower = new HashMap<>();
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet())
                if (e.getKey() != null) lower.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            this.headers = lower;
            this.body = body == null ? "" : body;
        }
        String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }
    }

    /** The repositories to watch, lower-case name to spelling (production: {@link ProjectSupervisorStore#watchedGithubRepos}). */
    interface Repos { SortedMap<String, String> watched() throws Exception; }

    /** Where events go (production: {@link BotEventTriggerRouter#route} for every Bot). */
    interface Sink { void deliver(JSONObject event) throws Exception; }

    static final int MAX_BODY = 2 * 1024 * 1024;

    /** HttpURLConnection, bounded timeouts and body size; the token travels only in the Authorization header. */
    static final Http HTTP = (url, headers) -> {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(20_000);
            connection.setUseCaches(false);
            for (Map.Entry<String, String> header : headers.entrySet()) connection.setRequestProperty(header.getKey(), header.getValue());
            int status = connection.getResponseCode();
            Map<String, String> answer = new HashMap<>();
            for (Map.Entry<String, List<String>> field : connection.getHeaderFields().entrySet())
                if (field.getKey() != null && field.getValue() != null && !field.getValue().isEmpty()) answer.put(field.getKey(), field.getValue().get(0));
            String body = "";
            if (status == 200) {
                try (InputStream in = connection.getInputStream()) { body = read(in); }
            } else {
                InputStream error = connection.getErrorStream();
                if (error != null) try (InputStream in = error) { byte[] sink = new byte[4096]; for (int n = 0, read; n < 65_536 && (read = in.read(sink)) >= 0; n += read) { } }  // Drained, never shown.
            }
            return new Response(status, answer, body);
        } finally { connection.disconnect(); }
    };

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) >= 0; ) {
            if (out.size() + n > MAX_BODY) throw new IOException("GITHUB_RESPONSE_TOO_LARGE");
            out.write(buffer, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- the token file

    /** The read-only PAT, alone in {@code secrets/github-pat.token}: directory 0700, file 0600, replaced atomically. */
    static final class TokenStore {
        final File directory, file;

        TokenStore(File secretsDirectory) {
            this.directory = secretsDirectory;
            this.file = new File(secretsDirectory, "github-pat.token");
        }

        boolean configured() { return file.isFile() && file.length() > 0; }

        /** The token, or null when none is stored (or it cannot be read). */
        String read() {
            try {
                if (!file.isFile()) return null;
                if (file.length() > 512) return null;
                String token = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
                return token.isEmpty() ? null : token;
            } catch (IOException unreadable) { return null; }
        }

        void write(String token) throws IOException {
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("GITHUB_TOKEN_STORE_UNAVAILABLE");
            HaiproStateFile.owner(directory, "rwx------");
            byte[] nonce = new byte[6];
            new SecureRandom().nextBytes(nonce);
            Path tmp = new File(directory, ".github-pat.token." + RemoteNodeBridge.hex(nonce) + ".tmp").toPath();
            byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
            try {
                FileChannel channel;
                try {
                    channel = FileChannel.open(tmp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                } catch (UnsupportedOperationException noPosix) {
                    channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                }
                try (FileChannel out = channel) {
                    HaiproStateFile.owner(tmp.toFile(), "rw-------");
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) out.write(buffer);
                    out.force(true);
                }
                try { Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException | FileAlreadyExistsException fallback) {
                    Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                HaiproStateFile.owner(file, "rw-------");
            } catch (IOException failed) {
                throw new IOException("GITHUB_TOKEN_STORE_FAILED");  // Never the cause: it could name paths or content.
            } finally {
                java.util.Arrays.fill(bytes, (byte) 0);
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* Already moved. */ }
            }
        }

        void clear() throws IOException {
            try { Files.deleteIfExists(file.toPath()); }
            catch (IOException failed) { throw new IOException("GITHUB_TOKEN_STORE_FAILED"); }
        }
    }

    // ---------------------------------------------------------------- failures inside a round

    /** Every request pauses until {@code untilMs} ({@code reason}: rate_limited, unauthorized). */
    static final class Pause extends Exception {
        final long untilMs;
        final String reason;
        Pause(long untilMs, String reason) { super(reason, null, false, false); this.untilMs = untilMs; this.reason = reason; }
    }

    /** This repository backs off ({@code code}: NETWORK, SERVER_5xx, NOT_FOUND, FORBIDDEN, HTTP_nnn, INVALID_RESPONSE). */
    static final class RepoFailure extends Exception {
        RepoFailure(String code) { super(code, null, false, false); }
    }

    // ---------------------------------------------------------------- the poller

    private final ProactiveEventBus.Persistence persistence;
    final TokenStore tokens;
    private final Http http;
    private final LongSupplier clock;
    private final String api;
    private final ReentrantLock rounds = new ReentrantLock();
    private JSONObject state;
    private volatile boolean pollNow;
    private ScheduledExecutorService executor;
    volatile Repos repos;
    volatile Sink sink;

    GitHubPoller(ProactiveEventBus.Persistence persistence, TokenStore tokens, Http http, LongSupplier clock, String api) throws Exception {
        this.persistence = persistence;
        this.tokens = tokens;
        this.http = http;
        this.clock = clock;
        this.api = api.endsWith("/") ? api.substring(0, api.length() - 1) : api;
        JSONObject loaded = persistence.load();
        if (loaded != null && !SCHEMA.equals(loaded.optString("schema", SCHEMA))) loaded = null;
        state = loaded == null ? new JSONObject().put("version", VERSION).put("schema", SCHEMA) : loaded.put("schema", SCHEMA);
    }

    /** Production: polls on its own daemon thread, every {@link #TICK_SECONDS}; a round runs for each repository that is due. */
    synchronized void start() {
        if (executor != null) return;
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "haipro-github-poll");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::tickQuietly, 45, TICK_SECONDS, TimeUnit.SECONDS);
    }

    private void wake() {
        ScheduledExecutorService running;
        synchronized (this) { running = executor; }
        if (running != null) running.execute(this::tickQuietly);
    }

    void tickQuietly() {
        try { tick(); }
        catch (Throwable failure) { System.err.println("HaiPro GitHub poller: " + ErrorCodes.publicCode(failure.getMessage(), "GITHUB_POLL_FAILED")); }
    }

    // ---------------------------------------------------------------- settings and status

    private synchronized JSONObject config() throws Exception {
        JSONObject config = state.optJSONObject("config");
        return config == null ? new JSONObject() : config;
    }

    boolean enabled() throws Exception { return config().optBoolean("enabled", true); }

    int intervalSeconds() throws Exception {
        int value = config().optInt("intervalSeconds", DEFAULT_INTERVAL_SECONDS);
        return Math.max(MIN_INTERVAL_SECONDS, Math.min(MAX_INTERVAL_SECONDS, value));
    }

    JSONObject control(String action, JSONObject spec) throws Exception {
        switch (action) {
            case "github/status":
                WorkItemStore.only(spec, Set.of());
                return status();
            case "github/config": return configure(spec);
            case "github/token/set": {
                WorkItemStore.only(spec, Set.of("token"));
                if (!(spec.opt("token") instanceof String raw)) throw new IllegalArgumentException("GITHUB_TOKEN_INVALID");
                String token = raw.trim();
                if (!token.matches(TOKEN_PATTERN)) throw new IllegalArgumentException("GITHUB_TOKEN_INVALID");
                tokens.write(token);
                edit(GitHubPoller::liftUnauthorized);
                requestPoll();
                return new JSONObject().put("ok", true).put("configured", true);
            }
            case "github/token/clear":
                WorkItemStore.only(spec, Set.of());
                tokens.clear();
                edit(GitHubPoller::liftUnauthorized);
                return new JSONObject().put("ok", true).put("configured", false);
            default: throw new IllegalArgumentException("HAIPRO_ACTION_INVALID");
        }
    }

    private JSONObject configure(JSONObject spec) throws Exception {
        WorkItemStore.only(spec, Set.of("enabled", "intervalSeconds", "pollNow"));
        Boolean enabled = null, now = null;
        Integer interval = null;
        if (spec.has("enabled")) {
            if (!(spec.opt("enabled") instanceof Boolean flag)) throw new IllegalArgumentException("GITHUB_CONFIG_INVALID:enabled");
            enabled = flag;
        }
        if (spec.has("pollNow")) {
            if (!(spec.opt("pollNow") instanceof Boolean flag)) throw new IllegalArgumentException("GITHUB_CONFIG_INVALID:pollNow");
            now = flag;
        }
        if (spec.has("intervalSeconds")) {
            if (!(spec.opt("intervalSeconds") instanceof Number n) || n.doubleValue() != n.intValue()
                    || n.intValue() < MIN_INTERVAL_SECONDS || n.intValue() > MAX_INTERVAL_SECONDS)
                throw new IllegalArgumentException("GITHUB_CONFIG_INVALID:intervalSeconds");
            interval = n.intValue();
        }
        Boolean on = enabled;
        Integer every = interval;
        if (on != null || every != null) edit(s -> {
            JSONObject config = s.optJSONObject("config");
            if (config == null) config = new JSONObject();
            if (on != null) config.put("enabled", on.booleanValue());
            if (every != null) config.put("intervalSeconds", every.intValue());
            s.put("config", config);
        });
        if (Boolean.TRUE.equals(now)) requestPoll();
        return status();
    }

    /** A new or cleared token ends the pause a rejected one caused. */
    private static void liftUnauthorized(JSONObject s) {
        if (!"unauthorized".equals(s.optString("pauseReason"))) return;
        s.remove("pausedUntilMs");
        s.remove("pauseReason");
    }

    /** The next tick polls every repository that is not backing off (a rate-limit pause still holds). */
    void requestPoll() {
        pollNow = true;
        wake();
    }

    /** What the owner sees; never the token or any part of it. */
    JSONObject status() throws Exception {
        boolean configured = tokens.configured();
        JSONObject snapshot;
        synchronized (this) { snapshot = new JSONObject(state.toString()); }
        boolean enabled = enabled();
        JSONObject out = new JSONObject().put("ok", true).put("enabled", enabled).put("tokenConfigured", configured)
                .put("polling", enabled && configured).put("intervalSeconds", intervalSeconds());
        if (snapshot.optLong("lastPollAtMs") > 0) out.put("lastPollAtMs", snapshot.getLong("lastPollAtMs"));
        if (!snapshot.optString("lastOutcome").isEmpty()) out.put("lastOutcome", snapshot.getString("lastOutcome"));
        long now = clock.getAsLong();
        if (snapshot.optLong("pausedUntilMs") > now)
            out.put("pausedUntilMs", snapshot.getLong("pausedUntilMs")).put("pauseReason", snapshot.optString("pauseReason"));
        JSONObject rate = snapshot.optJSONObject("rateLimit");
        if (rate != null) {
            JSONObject shown = new JSONObject();
            if (rate.has("limit")) shown.put("limit", rate.getInt("limit"));
            if (rate.has("remaining")) shown.put("remaining", rate.getInt("remaining"));
            if (rate.has("resetAtMs")) shown.put("resetAt", rate.getLong("resetAtMs"));
            if (rate.has("observedAtMs")) shown.put("observedAtMs", rate.getLong("observedAtMs"));
            out.put("rateLimit", shown);
        }
        SortedMap<String, String> watched = watchedQuietly();
        JSONObject stored = snapshot.optJSONObject("repos");
        JSONArray rows = new JSONArray();
        for (Map.Entry<String, String> entry : watched.entrySet()) {
            JSONObject repo = stored == null ? null : stored.optJSONObject(entry.getKey());
            JSONObject row = new JSONObject().put("repo", entry.getValue()).put("seeded", repo != null && repo.has("seededAtMs"));
            if (repo != null) {
                row.put("openPullRequests", openCount(repo));
                for (String key : new String[]{"lastPolledAtMs", "lastEventAtMs", "nextAttemptAtMs"})
                    if (repo.optLong(key) > 0) row.put(key, repo.getLong(key));
                if (repo.optInt("failures") > 0) row.put("failures", repo.getInt("failures"));
                if (!repo.optString("lastError").isEmpty()) row.put("lastError", repo.getString("lastError"));
            }
            rows.put(row);
        }
        return out.put("watchedRepos", rows);
    }

    private SortedMap<String, String> watchedQuietly() {
        Repos source = repos;
        if (source == null) return new TreeMap<>();
        try {
            SortedMap<String, String> out = new TreeMap<>();
            for (Map.Entry<String, String> entry : source.watched().entrySet())
                if (ProjectSupervisorStore.validRepo(entry.getValue())) out.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
            return out;
        } catch (Exception unavailable) { return new TreeMap<>(); }
    }

    private static int openCount(JSONObject repo) throws Exception {
        JSONObject prs = repo.optJSONObject("prs");
        int open = 0;
        if (prs != null) for (Iterator<String> it = prs.keys(); it.hasNext(); )
            if ("open".equals(field(prs, it.next(), "state"))) open++;
        return open;
    }

    // ---------------------------------------------------------------- state

    private interface Edit { void apply(JSONObject state) throws Exception; }

    private synchronized void edit(Edit edit) throws Exception {
        JSONObject next = new JSONObject(state.toString());
        edit.apply(next);
        persistence.save(next);
        state = next;
    }

    private synchronized JSONObject snapshot() throws Exception { return new JSONObject(state.toString()); }

    // ---------------------------------------------------------------- rounds

    /**
     * One pass: every watched repository that is due is polled ({@code intervalSeconds} after its last round, or at its backoff
     * time after a failure, or now after {@link #requestPoll}). Returns what happened ({@code {outcome, polled, events}}).
     */
    JSONObject tick() throws Exception {
        if (!rounds.tryLock()) return new JSONObject().put("outcome", "busy");
        try { return round(); }
        finally { rounds.unlock(); }
    }

    private JSONObject round() throws Exception {
        long now = clock.getAsLong();
        boolean forced = pollNow;
        JSONObject out = new JSONObject().put("polled", 0).put("events", 0);
        if (!enabled()) return out.put("outcome", "disabled");
        String token = tokens.read();
        if (token == null) return out.put("outcome", "no_token");
        JSONObject current = snapshot();
        if (current.optLong("pausedUntilMs") > now) return out.put("outcome", current.optString("pauseReason", "paused"));
        SortedMap<String, String> watched = watchedQuietly();
        // Repositories no Bot watches any more are forgotten (a later watch seeds them afresh); written only when one goes.
        JSONObject known = current.optJSONObject("repos");
        boolean stale = false;
        if (known != null) for (String key : keys(known)) stale |= !watched.containsKey(key);
        if (stale) edit(s -> {
            JSONObject stored = s.optJSONObject("repos");
            if (stored == null) return;
            for (String key : keys(stored)) if (!watched.containsKey(key)) stored.remove(key);
        });
        pollNow = false;
        long intervalMs = intervalSeconds() * 1000L;
        int polled = 0, events = 0;
        String outcome = "idle";
        for (Map.Entry<String, String> entry : watched.entrySet()) {
            JSONObject repos = snapshot().optJSONObject("repos");
            JSONObject repo = repos == null ? null : repos.optJSONObject(entry.getKey());
            boolean failing = repo != null && repo.optInt("failures") > 0;
            long due = repo == null ? Long.MIN_VALUE
                    : failing ? repo.optLong("nextAttemptAtMs") : (forced ? Long.MIN_VALUE : repo.optLong("lastPolledAtMs") + intervalMs);
            if (now < due) continue;
            polled++;
            try {
                events += pollRepo(entry.getKey(), entry.getValue(), token, now);
                if (!"partial".equals(outcome)) outcome = "ok";
            } catch (Pause pause) {
                pendingPause = null;
                edit(s -> s.put("pausedUntilMs", pause.untilMs).put("pauseReason", pause.reason));
                outcome = pause.reason;
                break;
            } catch (RepoFailure failure) {
                backoff(entry.getKey(), entry.getValue(), failure.getMessage(), now);
                outcome = "partial";
            }
        }
        Pause low = pendingPause;
        if (low != null) {
            pendingPause = null;
            edit(s -> s.put("pausedUntilMs", low.untilMs).put("pauseReason", low.reason));
            if (!"partial".equals(outcome)) outcome = low.reason;
        }
        String finalOutcome = outcome;
        int count = polled;
        if (polled > 0) edit(s -> s.put("lastPollAtMs", now).put("lastOutcome", finalOutcome));
        return out.put("outcome", count == 0 ? "not_due" : finalOutcome).put("polled", count).put("events", events);
    }

    private void backoff(String key, String name, String code, long now) throws Exception {
        edit(s -> {
            JSONObject repo = repoState(s, key, name);
            int failures = repo.optInt("failures") + 1;
            long wait = BACKOFF_MS[Math.min(failures, BACKOFF_MS.length) - 1];
            repo.put("failures", failures).put("nextAttemptAtMs", now + wait).put("lastError", code);
        });
    }

    private static JSONObject repoState(JSONObject s, String key, String name) throws Exception {
        JSONObject stored = s.optJSONObject("repos");
        if (stored == null) { stored = new JSONObject(); s.put("repos", stored); }
        JSONObject repo = stored.optJSONObject(key);
        if (repo == null) { repo = new JSONObject().put("name", name); stored.put(key, repo); }
        return repo;
    }

    /** One repository's round; returns how many events it delivered. */
    private int pollRepo(String key, String name, String token, long now) throws Exception {
        JSONObject snap = snapshot();
        JSONObject stored = snap.optJSONObject("repos");
        JSONObject repo = stored == null || stored.optJSONObject(key) == null ? new JSONObject().put("name", name)
                : new JSONObject(stored.getJSONObject(key).toString());
        boolean seeding = !repo.has("seededAtMs");
        long seededAt = repo.optLong("seededAtMs", now);
        JSONObject etags = repo.optJSONObject("etags");
        if (etags == null) etags = new JSONObject();
        JSONObject prs = repo.optJSONObject("prs");
        if (prs == null) prs = new JSONObject();
        List<JSONObject> found = new ArrayList<>();
        Set<String> usedEtags = new LinkedHashSet<>();

        // 1. Pull requests.
        usedEtags.add("pulls");
        Response pulls = get("/repos/" + name + "/pulls?state=all&sort=updated&direction=desc&per_page=" + PER_PAGE, etags, "pulls", token);
        if (pulls.status == 200) {
            JSONArray list = array(pulls.body);
            for (int i = 0; i < list.length(); i++) {
                JSONObject pr = list.optJSONObject(i);
                if (pr == null || pr.optInt("number") <= 0) continue;
                diffPull(name, prs, pr, seeding, seededAt, found);
            }
        }

        // 2. Reviews and 3. CI of the open pull requests (the most recently updated first).
        List<String> open = new ArrayList<>();
        for (String number : keys(prs)) if ("open".equals(field(prs, number, "state"))) open.add(number);
        JSONObject all = prs;
        open.sort(Comparator.comparing((String n) -> field(all, n, "updatedAt")).reversed());
        for (int i = 0; i < open.size() && i < MAX_OPEN_TRACKED; i++) {
            String number = open.get(i);
            JSONObject pr = prs.getJSONObject(number);
            boolean quiet = seeding || !pr.optBoolean("baselined", true);
            if (!pr.optString("updatedAt").equals(pr.optString("reviewsCheckedAt"))) {
                usedEtags.add("reviews:" + number);
                Response reviews = get("/repos/" + name + "/pulls/" + number + "/reviews?per_page=100", etags, "reviews:" + number, token);
                if (reviews.status == 200) diffReviews(name, number, pr, array(reviews.body), quiet, found);
                pr.put("reviewsCheckedAt", pr.optString("updatedAt"));
            }
            String sha = pr.optString("headSha");
            if (!sha.matches("[0-9a-f]{7,64}")) continue;
            JSONObject ci = pr.optJSONObject("ci");
            if (ci == null || !sha.equals(ci.optString("sha"))) {
                ci = new JSONObject().put("sha", sha).put("state", "unknown").put("firstSeenAtMs", now);
                pr.put("ci", ci);
            }
            if (!ciDue(ci, now)) { usedEtags.add("checks:" + sha); usedEtags.add("status:" + sha); continue; }
            usedEtags.add("checks:" + sha);
            usedEtags.add("status:" + sha);
            Response checks = get("/repos/" + name + "/commits/" + sha + "/check-runs?per_page=100", etags, "checks:" + sha, token);
            if (checks.status == 200) foldChecks(ci, object(checks.body));
            Response status = get("/repos/" + name + "/commits/" + sha + "/status", etags, "status:" + sha, token);
            if (status.status == 200) foldStatus(ci, object(status.body));
            diffCi(name, number, pr, ci, quiet, found);
        }
        for (String number : open) prs.getJSONObject(number).put("baselined", true);

        // Bounded memory: the newest pull requests stay, and only the ETags still in use.
        pruneSnapshot(prs);
        for (String etag : keys(etags)) if (!usedEtags.contains(etag) && !etag.equals("pulls")) etags.remove(etag);
        repo.put("etags", etags).put("prs", prs).put("lastPolledAtMs", now).put("failures", 0).remove("nextAttemptAtMs");
        repo.remove("lastError");
        if (seeding) repo.put("seededAtMs", now);

        // Remembered before delivery: a crash afterwards never wakes a Bot twice.
        List<JSONObject> fresh = new ArrayList<>();
        JSONObject committed = repo;
        edit(s -> {
            JSONObject seen = prunedSeen(s.optJSONObject("seen"), now);
            for (JSONObject event : found) {
                String dedupe = event.getString("dedupeKey");
                if (seen.has(dedupe)) continue;
                seen.put(dedupe, now);
                fresh.add(event);
            }
            if (!fresh.isEmpty()) committed.put("lastEventAtMs", now);
            JSONObject repos = s.optJSONObject("repos");
            if (repos == null) { repos = new JSONObject(); s.put("repos", repos); }
            repos.put(key, committed);
            s.put("seen", trimSeen(seen));
        });
        Sink target = sink;
        if (target != null) for (JSONObject event : fresh) {
            try { target.deliver(event); }
            catch (Exception failed) { System.err.println("HaiPro GitHub poller: delivery failed: " + ErrorCodes.publicCode(failed.getMessage(), "GITHUB_DELIVERY_FAILED")); }
        }
        return fresh.size();
    }

    /** Whether a head SHA's CI is worth asking about again: pending, unknown, a recent failure (re-runs), or no CI yet (briefly). */
    static boolean ciDue(JSONObject ci, long now) {
        String state = ci.optString("state");
        long age = now - ci.optLong("firstSeenAtMs", now);
        return switch (state) {
            case "success" -> false;
            case "failure" -> age < FAILED_CI_WINDOW_MS;
            case "none" -> age < NO_CI_WINDOW_MS;
            default -> true;
        };
    }

    private Response get(String path, JSONObject etags, String etagKey, String token) throws Exception {
        Pause waiting = pendingPause;
        if (waiting != null) throw waiting;
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept", "application/vnd.github+json");
        headers.put("X-GitHub-Api-Version", "2022-11-28");
        headers.put("User-Agent", "HaiPro-Broker");
        headers.put("Authorization", "Bearer " + token);
        String etag = etags.optString(etagKey);
        if (!etag.isEmpty()) headers.put("If-None-Match", etag);
        Response response;
        try { response = http.get(api + path, headers); }
        catch (IOException offline) { throw new RepoFailure("NETWORK"); }
        catch (RuntimeException broken) { throw new RepoFailure("NETWORK"); }
        long now = clock.getAsLong();
        recordRate(response, now);
        int status = response.status;
        if (status == 200 || status == 304) {
            Integer remaining = number(response.header("x-ratelimit-remaining"));
            Long reset = number64(response.header("x-ratelimit-reset"));
            // The answer is used; later requests wait for the reset instead of running the quota dry.
            if (remaining != null && remaining <= LOW_QUOTA && reset != null && reset * 1000L > now)
                pendingPause = new Pause(reset * 1000L + 1000L, "rate_limited");
        }
        if (status == 304) return response;
        if (status == 403 || status == 429) {
            Long until = pauseUntil(response, now);
            if (until != null) throw new Pause(until, "rate_limited");
            throw new RepoFailure("FORBIDDEN");
        }
        if (status == 401) throw new Pause(now + UNAUTHORIZED_PAUSE_MS, "unauthorized");
        if (status >= 500) throw new RepoFailure("SERVER_" + status);
        if (status == 404) throw new RepoFailure("NOT_FOUND");
        if (status != 200) throw new RepoFailure("HTTP_" + status);
        String fresh = response.header("etag");
        if (fresh != null && !fresh.isBlank() && fresh.length() <= 200) etags.put(etagKey, fresh.trim());
        else etags.remove(etagKey);
        return response;
    }

    /** A quota nearly exhausted by the last answer: the round goes on with that answer and pauses afterwards. */
    private volatile Pause pendingPause;

    /** When a 403/429 lets requests resume, or null when it is no rate limit (Retry-After wins, then the quota reset). */
    static Long pauseUntil(Response response, long now) {
        Long retry = number64(response.header("retry-after"));
        if (retry != null && retry >= 0) return now + Math.min(retry, 3600L) * 1000L;
        Integer remaining = number(response.header("x-ratelimit-remaining"));
        Long reset = number64(response.header("x-ratelimit-reset"));
        if (remaining != null && remaining == 0) return reset != null && reset * 1000L > now ? reset * 1000L + 1000L : now + 60_000L;
        if (response.status == 429) return now + 60_000L;
        return null;
    }

    private void recordRate(Response response, long now) throws Exception {
        Integer limit = number(response.header("x-ratelimit-limit")), remaining = number(response.header("x-ratelimit-remaining"));
        Long reset = number64(response.header("x-ratelimit-reset"));
        if (remaining == null) return;
        // Kept in memory only: the round's own commit (or the next settings change) writes it, never one fsync per answer.
        try {
            JSONObject rate = new JSONObject().put("remaining", remaining).put("observedAtMs", now);
            if (limit != null) rate.put("limit", limit);
            if (reset != null) rate.put("resetAtMs", reset * 1000L);
            synchronized (this) { state.put("rateLimit", rate); }
        } catch (Exception unsaved) { /* Shown on the next answer. */ }
    }

    private static Integer number(String value) {
        if (value == null) return null;
        try { return Integer.parseInt(value.trim()); } catch (NumberFormatException bad) { return null; }
    }

    private static Long number64(String value) {
        if (value == null) return null;
        try { return Long.parseLong(value.trim()); } catch (NumberFormatException bad) { return null; }
    }

    private static JSONArray array(String body) throws Exception {
        try { return new JSONArray(body); } catch (Exception bad) { throw new RepoFailure("INVALID_RESPONSE"); }
    }

    private static JSONObject object(String body) throws Exception {
        try { return new JSONObject(body); } catch (Exception bad) { throw new RepoFailure("INVALID_RESPONSE"); }
    }

    // ---------------------------------------------------------------- transitions

    private static void diffPull(String repo, JSONObject prs, JSONObject pr, boolean seeding, long seededAt, List<JSONObject> found) throws Exception {
        String number = String.valueOf(pr.getInt("number"));
        JSONObject head = pr.optJSONObject("head");
        JSONObject user = pr.optJSONObject("user");
        String sha = head == null ? "" : head.optString("sha").toLowerCase(Locale.ROOT);
        boolean merged = !pr.optString("merged_at").isEmpty() && !pr.isNull("merged_at");
        String state = "closed".equals(pr.optString("state")) ? "closed" : "open";
        JSONObject row = new JSONObject().put("state", state).put("merged", merged).put("headSha", sha)
                .put("updatedAt", pr.optString("updated_at")).put("title", ProactiveEventSources.clip(pr.optString("title"), 200, false))
                .put("author", user == null ? "" : ProactiveEventSources.clip(user.optString("login"), 60, false))
                .put("url", safeUrl(pr.optString("html_url"))).put("draft", pr.optBoolean("draft"));
        JSONObject before = prs.optJSONObject(number);
        if (before != null) {
            for (String key : new String[]{"reviewsCheckedAt", "reviewCursor", "ci", "baselined"}) if (before.has(key)) row.put(key, before.get(key));
            prs.put(number, row);
        } else prs.put(number, row);
        if (seeding) return;
        if (before == null) {
            // First sight after the baseline: news only if it happened after it (an old PR merely updated is no news).
            long created = millis(pr.optString("created_at")), closed = millis(pr.optString("closed_at")), mergedAt = millis(pr.optString("merged_at"));
            boolean fresh = created > seededAt;
            if (!fresh) row.put("baselined", false);
            if ("open".equals(state) && fresh) found.add(event(repo, row, number, "pr.opened", "opened", false));
            else if (merged && mergedAt > seededAt) {
                if (fresh) found.add(event(repo, row, number, "pr.opened", "opened", false));
                found.add(event(repo, row, number, "pr.merged", "merged:" + sha8(sha), false));
            } else if ("closed".equals(state) && !merged && closed > seededAt) {
                if (fresh) found.add(event(repo, row, number, "pr.opened", "opened", false));
                found.add(event(repo, row, number, "pr.closed", "closed:" + closed / 1000, false));
            }
            return;
        }
        String was = before.optString("state");
        if ("open".equals(was) && "open".equals(state)) {
            if (!sha.isEmpty() && !sha.equals(before.optString("headSha"))) found.add(event(repo, row, number, "pr.updated", "sha:" + sha8(sha), false));
        } else if ("open".equals(was) && "closed".equals(state)) {
            if (merged) found.add(event(repo, row, number, "pr.merged", "merged:" + sha8(sha), false));
            else found.add(event(repo, row, number, "pr.closed", "closed:" + millis(pr.optString("closed_at")) / 1000, false));
        } else if ("closed".equals(was) && "open".equals(state)) {
            found.add(event(repo, row, number, "pr.reopened", "reopened:" + millis(pr.optString("updated_at")) / 1000, false));
        } else if ("closed".equals(was) && merged && !before.optBoolean("merged")) {
            found.add(event(repo, row, number, "pr.merged", "merged:" + sha8(sha), false));
        }
    }

    private static void diffReviews(String repo, String number, JSONObject pr, JSONArray reviews, boolean quiet, List<JSONObject> found) throws Exception {
        long cursor = pr.optLong("reviewCursor"), highest = cursor;
        for (int i = 0; i < reviews.length(); i++) {
            JSONObject review = reviews.optJSONObject(i);
            if (review == null) continue;
            long id = review.optLong("id");
            if (id <= 0) continue;
            String state = review.optString("state");
            if ("PENDING".equals(state)) continue;  // A draft: not submitted, never told, never counted.
            highest = Math.max(highest, id);
            if (id <= cursor || quiet || !REVIEW_STATES.contains(state)) continue;
            JSONObject user = review.optJSONObject("user");
            String who = user == null ? "" : user.optString("login");
            if ("COMMENTED".equals(state) && !who.isEmpty() && who.equalsIgnoreCase(pr.optString("author"))) continue;  // The author's replies.
            JSONObject event = event(repo, pr, number, "review." + state.toLowerCase(Locale.ROOT), "review:" + id, "CHANGES_REQUESTED".equals(state));
            String label = switch (state) {
                case "APPROVED" -> "approved";
                case "CHANGES_REQUESTED" -> "requested changes on";
                default -> "commented on";
            };
            event.put("sender", clean(who, 60));
            event.put("title", clean("PR #" + number + " review: " + who + " " + label + " \"" + pr.optString("title") + "\"", BotEventTriggerRouter.MAX_TITLE));
            String body = review.optString("body").trim();
            event.put("text", clean((who + " " + label + " " + repo + "#" + number + (body.isEmpty() ? "." : ": " + body)), 400));
            event.put("summary", event.getString("text"));
            String url = safeUrl(review.optString("html_url"));
            if (!url.isEmpty()) { event.put("url", url); event.getJSONObject("metadata").put("url", url); }
            found.add(event);
        }
        pr.put("reviewCursor", highest);
    }

    /** Folds check runs into {@code ci.checks} ({@code none | pending | success | failure}) and the failed check names. */
    static void foldChecks(JSONObject ci, JSONObject body) throws Exception {
        JSONArray runs = body.optJSONArray("check_runs");
        String state = "none";
        JSONArray failed = new JSONArray();
        boolean pending = false, failure = false, success = false;
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run == null) continue;
            if (!"completed".equals(run.optString("status"))) { pending = true; continue; }
            String conclusion = run.optString("conclusion");
            if (FAILED_CONCLUSIONS.contains(conclusion)) {
                failure = true;
                if (failed.length() < 5) failed.put(clean(run.optString("name"), 80));
            } else success = true;
        }
        if (failure) state = "failure";
        else if (pending) state = "pending";
        else if (success) state = "success";
        ci.put("checks", state).put("failedChecks", failed);
    }

    /** Folds the combined commit status into {@code ci.status}; a commit without statuses has none (GitHub calls that pending). */
    static void foldStatus(JSONObject ci, JSONObject body) throws Exception {
        JSONArray statuses = body.optJSONArray("statuses");
        int total = body.optInt("total_count", statuses == null ? 0 : statuses.length());
        String state = total <= 0 ? "none" : switch (body.optString("state")) {
            case "success" -> "success";
            case "failure", "error" -> "failure";
            default -> "pending";
        };
        ci.put("status", state);
        if ("failure".equals(state) && statuses != null) {
            JSONArray failed = ci.optJSONArray("failedChecks");
            if (failed == null) failed = new JSONArray();
            for (int i = 0; i < statuses.length() && failed.length() < 5; i++) {
                JSONObject one = statuses.optJSONObject(i);
                if (one != null && Set.of("failure", "error").contains(one.optString("state"))) failed.put(clean(one.optString("context"), 80));
            }
            ci.put("failedChecks", failed);
        }
    }

    /** Both sources together: any failure fails, anything still running is pending, then success; nothing at all is none. */
    static String combined(JSONObject ci) {
        List<String> states = List.of(ci.optString("checks", "none"), ci.optString("status", "none"));
        if (states.contains("failure")) return "failure";
        if (states.contains("pending")) return "pending";
        if (states.contains("success")) return "success";
        return "none";
    }

    private static void diffCi(String repo, String number, JSONObject pr, JSONObject ci, boolean quiet, List<JSONObject> found) throws Exception {
        String before = ci.optString("state", "unknown"), now = combined(ci);
        ci.put("state", now);
        if (quiet || now.equals(before) || !Set.of("success", "failure").contains(now)) return;
        boolean failed = "failure".equals(now);
        String sha = ci.optString("sha");
        JSONObject event = event(repo, pr, number, failed ? "ci.failed" : "ci.passed", "ci:" + sha8(sha) + ":" + (failed ? "failed" : "passed"), failed);
        event.put("title", clean("PR #" + number + " CI " + (failed ? "failed" : "passed") + " (" + sha8(sha) + "): " + pr.optString("title"),
                BotEventTriggerRouter.MAX_TITLE));
        StringBuilder text = new StringBuilder("CI ").append(failed ? "failed" : "passed").append(" on ").append(repo).append('#').append(number)
                .append(" at ").append(sha8(sha));
        JSONArray names = ci.optJSONArray("failedChecks");
        if (failed && names != null && names.length() > 0) {
            text.append(". Failing: ");
            for (int i = 0; i < names.length(); i++) text.append(i > 0 ? ", " : "").append(names.optString(i));
        }
        event.put("text", clean(text.toString(), 400)).put("summary", event.getString("text"));
        found.add(event);
    }

    /** One standard event for the router (and anything reading the hub's shape). */
    static JSONObject event(String repo, JSONObject pr, String number, String kind, String suffix, boolean high) throws Exception {
        String title = pr.optString("title"), author = pr.optString("author"), sha = pr.optString("headSha");
        String headline = switch (kind) {
            case "pr.opened" -> "PR #" + number + " opened" + (pr.optBoolean("draft") ? " (draft)" : "") + ": " + title;
            case "pr.updated" -> "PR #" + number + " updated (" + sha8(sha) + "): " + title;
            case "pr.merged" -> "PR #" + number + " merged: " + title;
            case "pr.closed" -> "PR #" + number + " closed without merging: " + title;
            case "pr.reopened" -> "PR #" + number + " reopened: " + title;
            default -> "PR #" + number + ": " + title;
        };
        String text = switch (kind) {
            case "pr.opened" -> author + " opened " + repo + "#" + number + ".";
            case "pr.updated" -> "New commits on " + repo + "#" + number + " (head " + sha8(sha) + ").";
            case "pr.merged" -> repo + "#" + number + " was merged.";
            case "pr.closed" -> repo + "#" + number + " was closed without merging.";
            case "pr.reopened" -> repo + "#" + number + " was reopened.";
            default -> repo + "#" + number;
        };
        String url = pr.optString("url");
        JSONObject metadata = new JSONObject().put("repo", repo).put("prNumber", Integer.parseInt(number)).put("eventKind", kind)
                .put("headSha", sha).put("url", url);
        String cleanText = clean(text, 400);
        return new JSONObject().put("source", "github").put("origin", "phone").put("families", new JSONArray().put("github"))
                .put("title", clean(headline, BotEventTriggerRouter.MAX_TITLE)).put("text", cleanText).put("summary", cleanText)
                .put("sender", clean(author, 60)).put("channel", repo).put("repo", repo).put("url", url).put("appPackage", "")
                .put("fromProjectId", "").put("priority", high ? BotEventTriggerRouter.HIGH : "normal")
                .put("dedupeKey", "gh:" + repo.toLowerCase(Locale.ROOT) + ":pr:" + number + ":" + suffix)
                .put("metadata", metadata).put("timestamp", 0);
    }

    /** Outside text made inert for a prompt: the router's own sanitizer (no control characters, markers or fences). */
    static String clean(String value, int max) { return BotEventTriggerRouter.sanitize(value, max, false); }

    /** Only GitHub web links are kept. */
    static String safeUrl(String value) {
        if (value == null || value.length() > 300 || !value.matches("https://github\\.com/[A-Za-z0-9_./#?=&%-]+")) return "";
        return value;
    }

    static String sha8(String sha) { return sha == null ? "" : sha.length() > 8 ? sha.substring(0, 8) : sha; }

    private static long millis(String iso) {
        if (iso == null || iso.isEmpty() || "null".equals(iso)) return 0;
        try { return Instant.parse(iso).toEpochMilli(); } catch (Exception bad) { return 0; }
    }

    /** [object][key][name] as text, "" when any part is missing (never throws: usable in comparators). */
    static String field(JSONObject object, String key, String name) {
        JSONObject inner = object.optJSONObject(key);
        return inner == null ? "" : inner.optString(name);
    }

    /** The keys of [object] (Android's org.json has no {@code keySet}). */
    static List<String> keys(JSONObject object) {
        List<String> out = new ArrayList<>();
        for (Iterator<String> it = object.keys(); it.hasNext(); ) out.add(it.next());
        return out;
    }

    private static void pruneSnapshot(JSONObject prs) throws Exception {
        if (prs.length() <= MAX_PRS) return;
        List<String> numbers = keys(prs);
        // Open ones stay first, then the most recently updated.
        numbers.sort(Comparator.<String>comparingInt(n -> "open".equals(field(prs, n, "state")) ? 0 : 1)
                .thenComparing(Comparator.<String, String>comparing(n -> field(prs, n, "updatedAt")).reversed()));
        for (int i = MAX_PRS; i < numbers.size(); i++) prs.remove(numbers.get(i));
    }

    private static JSONObject prunedSeen(JSONObject seen, long now) throws Exception {
        JSONObject kept = new JSONObject();
        if (seen == null) return kept;
        for (String key : keys(seen)) {
            long at = seen.optLong(key);
            if (now - at < SEEN_TTL_MS && at <= now + 60_000L) kept.put(key, at);
        }
        return kept;
    }

    private static JSONObject trimSeen(JSONObject seen) throws Exception {
        if (seen.length() <= MAX_SEEN) return seen;
        List<String> keys = keys(seen);
        keys.sort((a, b) -> Long.compare(seen.optLong(b), seen.optLong(a)));
        JSONObject kept = new JSONObject();
        for (int i = 0; i < MAX_SEEN; i++) kept.put(keys.get(i), seen.optLong(keys.get(i)));
        return kept;
    }
}
