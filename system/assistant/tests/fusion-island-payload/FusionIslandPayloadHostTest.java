// SPDX-License-Identifier: Apache-2.0
import com.android.systemui.taku.island.IslandPayload;
import com.android.systemui.taku.island.IslandPayload.Publisher;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONObject;

/**
 * Fusion FM-1: every golden in spec/fusion/fixtures/island/ (the payloads FusionIslandPayloads builds, checked by
 * FusionIslandPayloadTest) through SystemUI's own validator. Accepted from Taku Agent (platform-signed
 * org.agentos.agent); rejected from a third party and from an unsigned "org.agentos.agent" (the assistant template is
 * Taku Agent's only). Run by test-fusion-island-payload-host.sh.
 */
public final class FusionIslandPayloadHostTest {
    private static final Publisher TAKU = new Publisher("org.agentos.agent", true);
    private static final Publisher THIRD = new Publisher("org.example.delivery", false);
    private static final Publisher FAKE_TAKU = new Publisher("org.agentos.agent", false);

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (files == null || files.length < 6) throw new AssertionError("expected at least six goldens in " + dir);
        Arrays.sort(files);
        int checks = 0;
        for (File file : files) {
            JSONObject fixture = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (!fixture.has("payload") || fixture.isNull("payload")) throw new AssertionError(file.getName() + ": no payload golden");
            String payload = fixture.getJSONObject("payload").toString();
            IslandPayload.Result taku = IslandPayload.parse(payload, TAKU);
            if (!taku.isValid()) throw new AssertionError(file.getName() + " rejected from Taku Agent: " + taku.error);
            for (Publisher other : new Publisher[] {THIRD, FAKE_TAKU}) {
                IslandPayload.Result result = IslandPayload.parse(payload, other);
                if (result.isValid() || !"reserved_template".equals(result.error))
                    throw new AssertionError(file.getName() + " from " + other.packageName + " (platform " + other.platform + "): " + result.error);
            }
            System.out.println("  ok   " + file.getName() + ": accepted from Taku Agent, reserved_template for others");
            checks += 3;
        }
        System.out.println("FusionIslandPayloadHostTest: " + checks + " checks passed");
    }
}
