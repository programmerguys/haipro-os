// SPDX-License-Identifier: Apache-2.0
import com.haipro.live.policy.Builtins;
import com.haipro.live.policy.PolicySlot;
import com.haipro.live.policy.PortSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * DoD ①: the 28 event-sequence tests of {@code ImeFocusProxyTest.kt} through #177, transliterated line by line onto
 * FsmMachine + the built-in table from {@link Builtins}. Same names, same calls, same intermediate assertions, same
 * logs, same end states. The two source-text tests of that file ({@code homeScreenFeedsActivityLifecycleToTheShell},
 * {@code shellReReadsWindowFocusOnAttach}) check Kotlin call sites, not the policy, and stay in A2.
 *
 * <p>Each sequence also runs against {@link ImeFocusReference} (the Kotlin, transliterated), so a typo in a
 * transliteration cannot make both sides agree by accident.
 */
public final class ImeFocusEquivalenceTest {
    interface Seq { void run(ImeModel proxy, List<String> log); }

    static PolicySlot builtinSlot() throws Exception {
        String id = "home.minusone.ime-focus";
        return PolicySlot.fixed(PortSpec.parse(Builtins.port(id)), Builtins.table(id));
    }

    static void shown(ImeModel proxy, List<String> log) {
        proxy.onShellVisible(true);
        proxy.onRemoteImeRequest(true);
        proxy.onImeInsets(true);
        log.clear();
    }

    /** #177 expands an embedded-focus claim into three existing port events. */
    static void request(ImeModel proxy, boolean show, boolean embeddedWindowFocused) {
        boolean claim = show && embeddedWindowFocused && "IDLE".equals(proxy.state());
        if (claim) proxy.onHostWindowFocus(true);
        proxy.onRemoteImeRequest(show);
        if (claim && !"IDLE".equals(proxy.state())) proxy.onHostWindowFocus(false);
    }

    static List<String> l(String... s) { return Arrays.asList(s); }
    static final List<String> EMPTY = Collections.emptyList();

    static int sequences;
    static final java.util.Set<String> names = new java.util.TreeSet<>();

    static void seq(String name, Seq body) {
        sequences++;
        names.add(name);
        Check.test(name + " [kernel+builtin]", () -> {
            ImeHarness h = new ImeHarness(builtinSlot());
            body.run(h, h.log);
        });
        Check.test(name + " [reference]", () -> {
            ImeFocusReference r = new ImeFocusReference(true);
            body.run(r, r.log);
        });
    }

    public static void main(String[] args) {
        seq("requestGrantsFocusAndInsetsConfirmTheKeyboard", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(true);
            Check.eq("REQUESTED", proxy.state(), "state");
            Check.eq(l("grant"), log, "log");
            proxy.onImeInsets(true);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(l("grant", "report=true"), log, "log");
        });
        seq("repeatedRequestsAreIdempotent", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(true);
            proxy.onRemoteImeRequest(true);
            proxy.onImeInsets(true);
            proxy.onImeInsets(true);
            proxy.onRemoteImeRequest(true);
            Check.eq(l("grant", "report=true"), log, "log");
        });
        seq("requestWhileOffScreenIsRefused", (proxy, log) -> {
            proxy.onRemoteImeRequest(true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("report=false"), log, "log");
        });
        seq("requestWithoutWindowFocusIsRefused", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onHostWindowFocus(false);
            proxy.onRemoteImeRequest(true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("report=false"), log, "log");
            proxy.onHostWindowFocus(true);
            proxy.onRemoteImeRequest(true);
            Check.eq("REQUESTED", proxy.state(), "state");
        });
        seq("remoteReleaseHidesAndRevokes", (proxy, log) -> {
            shown(proxy, log);
            proxy.onRemoteImeRequest(false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("handoffFocusLossKeepsTheKeyboard", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(true);
            proxy.onHostWindowFocus(false); // before the insets arrive
            proxy.onImeInsets(true);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(l("grant", "report=true"), log, "log");
        });
        seq("handoffFocusLossAfterTheInsetsKeepsTheKeyboard", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(EMPTY, log, "log");
        });
        seq("tappingTheFieldTwiceAfterTheHandoffStaysShown", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            proxy.onRemoteImeRequest(true);
            proxy.onRemoteImeRequest(true);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(EMPTY, log, "log");
        });
        seq("pausingHomeAfterTheHandoffClosesTheKeyboardAndResumeAllowsItAgain", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            proxy.onHostActive(false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
            log.clear();
            proxy.onRemoteImeRequest(true); // refused while paused
            Check.eq(l("report=false"), log, "log");
            log.clear();
            proxy.onHostActive(true);
            proxy.onHostWindowFocus(true);
            proxy.onRemoteImeRequest(true);
            Check.eq("REQUESTED", proxy.state(), "state");
            Check.eq(l("grant"), log, "log");
        });
        seq("swipingAwayAfterTheHandoffClosesTheKeyboardAndPagingBackReopensIt", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            proxy.onShellVisible(false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
            log.clear();
            proxy.onHostWindowFocus(true); // revoke handed focus back to Home's window
            Check.eq(EMPTY, log, "log");
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(true);
            proxy.onHostWindowFocus(false);
            proxy.onImeInsets(true);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(l("grant", "report=true"), log, "log");
        });
        seq("detachAfterTheHandoffClosesTheKeyboard", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            proxy.onHostDetached();
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("focusReturningToHomeAfterTheHandoffClosesTheKeyboard", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            proxy.onHostWindowFocus(true); // the embedded window lost focus back to Home
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("embeddedFieldBlurringAfterTheHandoffClosesTheKeyboard", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostWindowFocus(false);
            proxy.onRemoteImeRequest(false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("windowFocusLostWhileIdleRefusesTheNextRequest", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onHostWindowFocus(false); // shade / recents with no field focused
            proxy.onRemoteImeRequest(true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("report=false"), log, "log");
        });
        seq("swipingThePageAwayClosesTheKeyboard", (proxy, log) -> {
            shown(proxy, log);
            proxy.onShellVisible(false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("pendingRequestIsCancelledWhenThePageLeaves", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(true);
            log.clear();
            proxy.onShellVisible(false);
            proxy.onImeInsets(true); // a late inset must not resurrect it
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("userDismissingTheKeyboardHandsFocusBack", (proxy, log) -> {
            shown(proxy, log);
            proxy.onImeInsets(false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "report=false"), log, "log");
        });
        seq("insetsFlickerBeforeTheKeyboardOpensIsIgnored", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(true);
            proxy.onImeInsets(false);
            Check.eq("REQUESTED", proxy.state(), "state");
        });
        seq("surfaceLossClearsFocusWithoutTalkingToTheDeadProvider", (proxy, log) -> {
            shown(proxy, log);
            proxy.onSurfaceLost();
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide"), log, "log");
        });
        seq("reattachWithWindowFocusAllowsTheKeyboardAgain", (proxy, log) -> {
            shown(proxy, log);
            proxy.onHostDetached();
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
            log.clear();
            proxy.onHostAttached(true);
            proxy.onRemoteImeRequest(true);
            Check.eq("REQUESTED", proxy.state(), "state");
            Check.eq(l("grant"), log, "log");
            proxy.onImeInsets(true);
            Check.eq("SHOWN", proxy.state(), "state");
        });
        seq("reattachWithoutWindowFocusStillRefuses", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onHostDetached();
            proxy.onHostAttached(false);
            proxy.onRemoteImeRequest(true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("report=false"), log, "log");
        });
        seq("releaseWhileIdleDoesNothing", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onRemoteImeRequest(false);
            proxy.onHostWindowFocus(false);
            proxy.onShellVisible(false);
            proxy.onHostActive(false);
            proxy.onHostDetached();
            proxy.onSurfaceLost();
            proxy.onImeInsets(false);
            Check.ok(log.isEmpty(), "log empty: " + log);
        });
        seq("requestFromAFocusedEmbeddedWindowIsGrantedAfterHomeWindowLostFocus", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onHostWindowFocus(false);
            request(proxy, true, true);
            Check.eq("REQUESTED", proxy.state(), "state");
            Check.eq(l("grant"), log, "log");
            proxy.onImeInsets(true);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(l("grant", "report=true"), log, "log");
            Check.ok(!log.contains("report=false"), "never told provider the keyboard is off");
        });
        seq("focusReturningToHomeAfterAnEmbeddedWindowClaimClosesTheKeyboard", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onHostWindowFocus(false);
            request(proxy, true, true);
            proxy.onImeInsets(true);
            log.clear();
            proxy.onHostWindowFocus(true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        seq("restatedVisibleInsetsSettleAGrantAndAreInertOtherwise", (proxy, log) -> {
            proxy.onImeInsets(true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.ok(log.isEmpty(), "empty");
            proxy.onShellVisible(true);
            proxy.onHostWindowFocus(false);
            request(proxy, true, true);
            proxy.onImeInsets(true);
            proxy.onImeInsets(true);
            Check.eq("SHOWN", proxy.state(), "state");
            Check.eq(l("grant", "report=true"), log, "log");
        });
        seq("embeddedWindowFocusDoesNotOverrideAnOffScreenPageOrAPausedHome", (proxy, log) -> {
            proxy.onHostWindowFocus(false);
            request(proxy, true, true);
            Check.eq("IDLE", proxy.state(), "offscreen");
            Check.eq(l("report=false"), log, "log");
            log.clear();
            proxy.onShellVisible(true);
            proxy.onHostActive(false);
            request(proxy, true, true);
            Check.eq("IDLE", proxy.state(), "paused");
            Check.eq(l("report=false"), log, "log");
        });
        seq("requestWithoutAnyWindowFocusIsStillRefused", (proxy, log) -> {
            proxy.onShellVisible(true);
            proxy.onHostWindowFocus(false);
            request(proxy, true, false);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("report=false"), log, "log");
        });
        seq("releaseFromAFocusedEmbeddedWindowStillRevokes", (proxy, log) -> {
            shown(proxy, log);
            request(proxy, false, true);
            Check.eq("IDLE", proxy.state(), "state");
            Check.eq(l("revoke", "hide", "report=false"), log, "log");
        });
        Check.test("28 sequences transliterated", () -> Check.eq(28, sequences, "sequence count"));
        Check.test("ImeFocusProxyTest.kt still has 30 tests (28 sequences + 2 source checks)", () -> {
            java.nio.file.Path kt = Check.spec().resolve("../../system/agent-app/modules/taku-home/android/src/test/java/org/agentos/agent/home/minusone/ImeFocusProxyTest.kt");
            String src = new String(java.nio.file.Files.readAllBytes(kt), java.nio.charset.StandardCharsets.UTF_8);
            int n = src.split("@Test fun ", -1).length - 1;
            Check.eq(30, n, "@Test count in ImeFocusProxyTest.kt");
            java.util.Set<String> kotlin = new java.util.TreeSet<>();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("@Test fun (\\w+)").matcher(src);
            while (m.find()) kotlin.add(m.group(1));
            kotlin.remove("homeScreenFeedsActivityLifecycleToTheShell");
            kotlin.remove("shellReReadsWindowFocusOnAttach");
            Check.eq(kotlin, names, "transliterated test names");
        });
        Check.finish("ImeFocusEquivalenceTest");
    }
}
