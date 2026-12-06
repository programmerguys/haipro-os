package org.haipro.suite;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;

/** Hand-offs to the Taku Agent app ({@code org.agentos.agent}), through the entry points it already has. */
public final class Taku {
    public static final String AGENT = "org.agentos.agent";
    private static final String MAIN = AGENT + ".MainActivity";
    /** {@code ConversationDrafts.EXTRA_DRAFT}: text the Agent places in its composer for the owner to send. */
    public static final String EXTRA_DRAFT = "org.agentos.agent.extra.DRAFT";

    private Taku() {}

    /** The App Permission Center page ({@code taku-agent:///app-permissions}), where the owner grants {@code taku.root}. */
    public static boolean openAppPermissions(Activity activity) {
        return start(activity, new Intent(Intent.ACTION_VIEW, Uri.parse("taku-agent:///app-permissions")));
    }

    /**
     * Opens the Agent with {@code text} in its composer. Nothing is sent until the owner presses send, so a
     * suite app never starts an Agent turn on its own.
     */
    public static boolean draft(Activity activity, String text) {
        return start(activity, new Intent(Intent.ACTION_MAIN).putExtra(EXTRA_DRAFT, text));
    }

    private static boolean start(Activity activity, Intent intent) {
        intent.setClassName(AGENT, MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException missing) {
            return false;
        }
    }
}
