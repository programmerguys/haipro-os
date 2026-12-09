// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.FsmMachine;
import com.haipro.live.policy.PolicyHost;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PolicyTable;
import com.haipro.live.policy.PortSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** DoD ⑤: table switch keeps state names, runs resetOps when the state is gone, keeps flags by name; and RCU. */
public final class MigrationTest {
    /** The new table with SHOWN removed (rules that mention SHOWN dropped or rewritten). */
    static String noShown() {
        String t = Check.text("tables/home.minusone.ime-focus.json");
        t = t.replace("\"states\": [\"IDLE\", \"REQUESTED\", \"SHOWN\"]", "\"states\": [\"IDLE\", \"REQUESTED\"]");
        t = t.replace("{ \"on\": \"imeInsets\", \"if\": { \"arg\": 1, \"state\": \"REQUESTED\" }, \"goto\": \"SHOWN\", \"do\": [\"reportImeShown:1\"] },", "");
        t = t.replace("{ \"on\": \"imeInsets\", \"if\": { \"arg\": 0, \"state\": \"SHOWN\" },\n        \"set\": { \"handedOff\": false }, \"goto\": \"IDLE\", \"do\": [\"revokeEmbeddedFocus\", \"reportImeShown:0\"] },", "");
        t = t.replace("\"resetOps\": [\"revokeEmbeddedFocus\", \"hideIme\"]", "\"resetOps\": [\"revokeEmbeddedFocus\", \"hideIme\", \"reportImeShown:0\"]");
        if (t.contains("SHOWN")) throw new AssertionError("fixture still mentions SHOWN");
        return t;
    }

    public static void main(String[] args) {
        PortSpec port = Check.imePort();
        PolicyTable newT = Check.newTable(port), oldT = Check.oldTable(port);

        Check.test("state name kept, flags kept by name, dropped flags default on the way back", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            ImeHarness h = new ImeHarness(slot);
            h.onShellVisible(true);
            h.onRemoteImeRequest(true);
            h.onImeInsets(true);
            h.onHostWindowFocus(false); // handedOff = true
            h.onHostActive(true);
            Check.eq("SHOWN", h.state(), "shown");
            Check.ok(h.machine.flag("handedOff"), "handedOff");
            h.log.clear();
            io.put("home.minusone.ime-focus.json", oldT.bytes());
            host.onFileEvent("home.minusone.ime-focus.json");
            Check.eq("SHOWN", h.state(), "the machine has not switched yet: no event since");
            h.onImeInsets(true); // first event on the old table: no rule for insets(1) in SHOWN
            Check.eq(oldT.digest, h.machine.table().digest, "switched");
            Check.eq("SHOWN", h.state(), "SHOWN exists in the old table: kept");
            Check.ok(h.log.isEmpty(), "no resetOps when the state survives: " + h.log);
            Check.ok(h.machine.flag("shellVisible") && h.machine.flag("windowFocused"), "shared flags kept");
            Check.ok(!h.machine.flag("handedOff"), "old table has no handedOff");
            io.put("home.minusone.ime-focus.json", newT.bytes());
            host.onFileEvent("home.minusone.ime-focus.json");
            h.machine.refresh();
            Check.eq("SHOWN", h.state(), "kept again");
            Check.ok(!h.machine.flag("handedOff"), "handedOff back at its default");
            Check.ok(h.machine.flag("hostActive"), "hostActive back at its default (true)");
        });
        Check.test("state missing in the new table: resetOps run, then initial", () -> {
            PolicyTable cut = Check.table(port, Check.utf8(noShown()));
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            ImeHarness h = new ImeHarness(slot);
            h.onShellVisible(true);
            h.onRemoteImeRequest(true);
            h.onImeInsets(true);
            h.log.clear();
            io.put("home.minusone.ime-focus.json", cut.bytes());
            host.onFileEvent("home.minusone.ime-focus.json");
            h.onHostAttached(true);
            Check.eq(Arrays.asList("revoke", "hide", "report=false"), h.log, "the NEW table's resetOps");
            Check.eq("IDLE", h.state(), "initial");
            Check.ok(h.machine.flag("shellVisible"), "flags kept by name across a reset too");
        });
        Check.test("a swap during a rule takes effect at the next event, never mid-rule (RCU)", () -> {
            FakeIo io = new FakeIo();
            PolicyHost host = new PolicyHost("agent", io);
            PolicySlot slot = host.register(port, newT.bytes());
            io.put("home.minusone.ime-focus.json", oldT.bytes());
            List<String> log = new ArrayList<>();
            FsmMachine[] box = new FsmMachine[1];
            box[0] = new FsmMachine(slot, (op, arg) -> {
                log.add(op + ":" + box[0].table().digest.substring(0, 6));
                if (op.equals("grantEmbeddedFocus")) {
                    host.onFileEvent("home.minusone.ime-focus.json"); // another thread would do this
                    box[0].dispatch("hostWindowFocus", 0);              // re-entrant: queued
                }
            }, null, null);
            box[0].dispatch("shellVisible", 1);
            box[0].dispatch("remoteImeRequest", 1);
            String n = newT.digest.substring(0, 6), o = oldT.digest.substring(0, 6);
            Check.eq(Arrays.asList("grantEmbeddedFocus:" + n, "revokeEmbeddedFocus:" + o, "hideIme:" + o, "reportImeShown:" + o), log,
                "grant ran on the new table; the queued handoff ran on the old one (and flashed)");
            Check.eq("IDLE", box[0].state(), "state");
        });
        Check.finish("MigrationTest");
    }
}
