// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.LiveUiHostTest.*;

/** Simulates only the port. Selection, source checks, grammar and proof validation run in the real session. */
final class LiveAuthorTargetSessionTest {
    private static final String PATH = "src/inventory/Counter.tsx";
    private static final String ID = "inventory-count";
    private static final String PREFIX = "const title = '库存🧭';\r\nconst row = <Button testID=\"" + ID + "\" onPress={() => ";
    private static final String OLD = "meter.record(0)";
    private static final String SUFFIX = "} onLongPress={() => meter.reset()} />;\r\n";
    private static final String SOURCE = PREFIX + OLD + SUFFIX;
    private static final String BODY = "{ meter.record(meter.value + 1); }";
    private static final String SETUP = "globalThis.meter = {value: 27, record: n => globalThis.latest = n};";
    private static final String CHECK = "globalThis.latest === 28";
    private static final String PLAN = "b".repeat(64);
    private static final String WRONG = "f".repeat(64);
    private static final List<String> CONTROLS = List.of(ID + " " + PATH + ":2");

    private enum Case {
        PUBLISH, DECLINE, SKIP, EXPLORE, ORDINARY, ZERO, TOO_HIGH, STRING_INDEX, REDIRECT,
        WRONG_PATH, WRONG_HASH, CHANGED_SOURCE, WRONG_OFFSET, NO_PLAN, EARLY_PUBLISH,
        BAD_BODY, BAD_FIXTURE, BAD_PREFLIGHT, BAD_PROBE, BAD_PID, BAD_UID, BAD_STATUS,
        INVALID_FIXTURE, TIMEOUT
    }

    private static String hash(String s) throws Exception { return HotPatchSigner.sha256Hex(utf8(s)); }

    private static final class Port implements LiveAuthorSession.Port {
        final Case scenario;
        final LiveAuthorTarget target;
        int predictions, reads, previews, probes, publications;
        JSONObject exercise;

        Port(Case scenario) throws Exception {
            this.scenario = scenario;
            int offset = PREFIX.length() + (scenario == Case.WRONG_OFFSET ? 1 : 0);
            target = new LiveAuthorTarget(PATH,hash(SOURCE),ID,"onPress",offset,offset+OLD.length(),
                    OLD,PREFIX + ">>>BODY<<<" + SUFFIX,List.of(),List.of());
        }

        @Override public boolean testsCallbacks() { return true; }
        @Override public List<String> controls() { return CONTROLS; }
        @Override public List<LiveAuthorTarget> targets(List<String> controls) {
            eq(CONTROLS,controls,"resolve the current visible controls");
            return scenario == Case.ORDINARY ? List.of() : List.of(target);
        }

        boolean ordinary() { return scenario == Case.EXPLORE || scenario == Case.ORDINARY; }

        @Override public JSONObject predict(String prompt, String grammar) {
            predictions++;
            JSONObject cmd = new JSONObject();
            if (predictions == 1 && scenario != Case.ORDINARY) {
                eq(LiveAuthorLanguage.targetGrammar(1),grammar,"select only existing targets");
                check(prompt.contains(ID) && prompt.contains("onPress"),"show the event and control together");
                if (scenario == Case.EXPLORE) cmd.put("tool","explore");
                else {
                    Object index = switch (scenario) {
                        case ZERO -> 0;
                        case TOO_HIGH -> 2;
                        case STRING_INDEX -> "1";
                        default -> 1;
                    };
                    cmd.put("tool","target").put("index",index);
                    if (scenario == Case.REDIRECT) cmd.put("path","src/other.tsx");
                }
            } else if (ordinary()) {
                switch (predictions - (scenario == Case.EXPLORE ? 1 : 0)) {
                    case 1 -> {
                        check(grammar.contains("read") && !grammar.contains("target"),"restore open exploration");
                        cmd.put("tool","read").put("path",PATH).put("line",1);
                    }
                    case 2 -> cmd.put("tool","edit").put("path",PATH).put("before","库存").put("after","存量");
                    case 3 -> cmd.put("tool","publish").put("expect","存量");
                    default -> throw new AssertionError("unexpected general tool");
                }
            } else if (predictions == 2) {
                eq(1,reads,"verify the target against source before generating code");
                eq(LiveAuthorLanguage.repairGrammar("rewrite",true),grammar,"only the selected body is writable");
                check(prompt.contains(OLD) && prompt.contains(">>>BODY<<<"),"preserve the original operation");
                return new JSONObject().put("text",scenario == Case.SKIP ? "SKIP" : BODY).put("finish_reason","eog");
            } else if (predictions == 3) {
                eq(1,previews,"preview first");
                eq(LiveAuthorLanguage.exerciseGrammar(),grammar,"no publication before the test");
                if (scenario == Case.EARLY_PUBLISH) cmd.put("tool","publish").put("expect","");
                else cmd.put("tool","exercise").put("setup",SETUP).put("check",CHECK);
            } else if (predictions == 4) {
                check(scenario == Case.PUBLISH || scenario == Case.DECLINE,"unverified proof reached confirmation");
                eq(1,probes,"verify through the phone tool before confirmation");
                eq(LiveAuthorLanguage.verifyGrammar(),grammar,"explicit confirmation or withdrawal");
                if (scenario == Case.DECLINE) cmd.put("tool","stop").put("reason","withdraw");
                else cmd.put("tool","publish").put("expect","");
            } else throw new AssertionError("unexpected model call " + scenario);
            return new JSONObject().put("text",cmd.toString()).put("finish_reason","eog");
        }

        @Override public JSONObject tool(String operation, JSONObject args) throws Exception {
            eq(PATH,args.getString("path"),"selection cannot redirect source access");
            if (ordinary() && "slice".equals(operation)) return LiveUiSource.slice(PATH,SOURCE,hash(SOURCE),args);
            eq("read",operation,"only read the selected source");
            reads++;
            return new JSONObject().put("path",scenario == Case.WRONG_PATH ? "src/other.tsx" : PATH)
                    .put("sha256",scenario == Case.WRONG_HASH ? WRONG : hash(SOURCE))
                    .put("content",scenario == Case.CHANGED_SOURCE ? SOURCE + " " : SOURCE);
        }

        @Override public JSONObject preview(Map<String,String> files) {
            throw new AssertionError("target preview requires a span");
        }
        @Override public JSONObject preview(Map<String,String> files,LiveAuthorTypes.Span span) {
            eq(Map.of(PATH,PREFIX + BODY + SUFFIX),files,"retain adjacent handlers and all other source");
            eq(new LiveAuthorTypes.Span(PATH,PREFIX.length(),PREFIX.length()+BODY.length()),span,"UTF-16 span");
            eq(1,++previews,"one preview only");
            return new JSONObject().put("outcome","checked").put("planDigest",scenario == Case.NO_PLAN ? "" : PLAN);
        }
        @Override public JSONObject verifyTarget(LiveAuthorTarget selected,String body,String setup,
                                                  String assertion,String digest) throws Exception {
            eq(target,selected,"same target");
            eq(BODY,body,"actual candidate");
            eq(SETUP,setup,"raw fixture");
            eq(CHECK,assertion,"assertion");
            eq(PLAN,digest,"bind the test to this preview");
            eq(1,++probes,"one shared native verification");
            String initial = ";\n"+setup+"\n;(\n"+assertion+"\n) === false";
            String wire = "LIVEOS-CALLBACK/1\n" + new JSONObject()
                    .put("setup",setup).put("body",body).put("check",assertion);
            String status = switch (scenario) {
                case BAD_STATUS -> "ok";
                case TIMEOUT -> "timeout";
                default -> "passed";
            };
            return new JSONObject().put("status",status)
                    .put("fixtureState",scenario == Case.INVALID_FIXTURE ? "failed" : "passed")
                    .put("bodySha256",scenario == Case.BAD_BODY ? WRONG : hash(body))
                    .put("fixtureSha256",scenario == Case.BAD_FIXTURE ? WRONG :
                            hash(new JSONArray().put(setup).put(assertion).toString()))
                    .put("fixtureProbeSha256",scenario == Case.BAD_PREFLIGHT ? WRONG : hash(initial))
                    .put("probeSha256",scenario == Case.BAD_PROBE ? WRONG : hash(wire))
                    .put("pid",scenario == Case.BAD_PID ? 0 : 298)
                    .put("isolatedUid",scenario == Case.BAD_UID ? 1000 : 99003);
        }
        @Override public JSONObject exercise(byte[] input) {
            throw new AssertionError("never repeat the native test through the local-only port");
        }
        @Override public JSONObject publish(Map<String,String> files,String expect) {
            if (ordinary()) {
                eq(Map.of(PATH,SOURCE.replace("库存","存量")),files,"general edits are still possible");
                eq(0,probes,"no target verification for a general edit");
            } else {
                eq(Case.PUBLISH,scenario,"only publish after explicit confirmation");
                eq(4,predictions,"test proof alone cannot publish");
                eq(Map.of(PATH,PREFIX + BODY + SUFFIX),files,"only publish the verified splice");
            }
            eq(1,++publications,"at most one handoff");
            return new JSONObject().put("outcome","committed").put("verified",true)
                    .put("recorded",true).put("revId","r1").put("checkedPlanDigest",PLAN);
        }
        @Override public void step(JSONObject event) {
            if ("exercise".equals(event.opt("tool"))) exercise = event;
            String text = event.toString();
            check(!text.contains("meter.record") && !text.contains("globalThis.latest"),"no code in traces");
        }
    }

    static void run() throws Exception {
        for (Case scenario : Case.values()) {
            Port port = new Port(scenario);
            String expected = switch (scenario) {
                case ZERO, TOO_HIGH, STRING_INDEX, REDIRECT -> "LIVE_AUTHOR_INVALID_TARGET";
                case WRONG_PATH, WRONG_HASH, CHANGED_SOURCE, WRONG_OFFSET -> "LIVE_UI_WRITE_CONFLICT";
                case NO_PLAN -> "LIVE_AUTHOR_REPAIR_NOT_CONFIRMED";
                case EARLY_PUBLISH -> "LIVE_AUTHOR_INVALID_TEST";
                case BAD_BODY, BAD_FIXTURE, BAD_PREFLIGHT -> "LIVE_AUTHOR_PHONE_UNCONFIRMED";
                case BAD_PROBE, BAD_PID, BAD_UID, BAD_STATUS -> "LIVE_AUTHOR_PROBE_UNCONFIRMED";
                default -> null;
            };
            try {
                new LiveAuthorSession(port).execute(port.ordinary() ? "Rename the inventory title" : "Increment the count","");
                check(expected == null,"expected a refusal for " + scenario);
            } catch (IOException failure) {
                if (expected == null) throw failure;
                eq(expected,failure.getMessage(),"specific refusal for " + scenario);
            }
            eq(scenario == Case.PUBLISH || port.ordinary() ? 1 : 0,port.publications,"publication count " + scenario);
            if (scenario == Case.SKIP) eq(0,port.previews,"abstention leaves no proposal");
            if (scenario == Case.PUBLISH || scenario == Case.DECLINE) {
                eq(4,port.predictions,"confirm or decline after testing");
                eq("taku_phone.live_ui",port.exercise.getString("toolPath"),"shared verification path");
                eq("passed",port.exercise.getString("state"),"independent success receipt");
            }
            if (scenario == Case.INVALID_FIXTURE) eq("invalid_fixture",port.exercise.getString("state"),"bad preflight");
            if (scenario == Case.TIMEOUT) eq("timeout",port.exercise.getString("state"),"timed out test");
        }
    }
}
