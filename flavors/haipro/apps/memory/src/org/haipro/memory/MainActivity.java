package org.haipro.memory;

import android.view.View;
import android.widget.TextView;
import org.haipro.suite.SuiteActivity;
import org.haipro.suite.Ui;
import org.haipro.suite.core.Envelope;

/**
 * HaiPro Memory & Cards: the owner's personal library in the task service, laid out like Renma's address
 * book. Three tabs over real broker calls, edited in place:
 * <ul>
 *   <li><b>名片夹 Cards</b> ({@link CardsScreen}): instant search over name, firm, role, relation, tags and
 *       notes; relation and tag chips; cards on relation shelves; a full card page with channels, background
 *       and the contact timeline; new / edit / delete and "log a contact"
 *       ({@code assets/cards/list|get|search|upsert|delete}).</li>
 *   <li><b>动态事实 Facts</b> ({@link FactsScreen}): facts in force or archived, by domain, collapsible, each
 *       with its history; new / change / retire / restore ({@code assets/facts/list|upsert|retire}).</li>
 *   <li><b>自我镜像 Self</b> ({@link SelfScreen}): the profile, the pillars and their nodes, each readable in
 *       full and editable one at a time, and the assistant's soul ({@code assets/profile/get|set|node},
 *       {@code assets/soul/get|set}).</li>
 * </ul>
 * Nothing is bundled: until the owner grants {@code taku.root}, the access gate explains exactly what to do.
 */
public final class MainActivity extends SuiteActivity {
    enum Tab { CARDS, FACTS, SELF }

    private Tab tab = Tab.CARDS;
    private TextView addButton;
    private android.widget.LinearLayout footerSlot;
    private int generation;
    private CardsScreen cards;
    private FactsScreen facts;
    private SelfScreen self;

    @Override protected String pageTitle() { return Ui.t("名片夹", "Cards"); }
    @Override protected String pageSubtitle() { return " "; }

    @Override protected void onHeader(Ui.Header h) {
        // The frame's Ui exists from here on (SuiteActivity.onCreate), so the screens are made now.
        cards = new CardsScreen(this);
        facts = new FactsScreen(this);
        self = new SelfScreen(this);
        addButton = h.action("+ " + Ui.t("新建", "New"), v -> {
            if (tab == Tab.CARDS) cards.edit(null); else if (tab == Tab.FACTS) facts.edit(null);
        });
    }

    @Override protected View footer() {
        footerSlot = ui.column();
        drawFooter();
        return footerSlot;
    }

    private void drawFooter() {
        footerSlot.removeAllViews();
        String[] names = {Ui.t("名片夹", "Cards"), Ui.t("动态事实", "Facts"), Ui.t("自我镜像", "Self")};
        footerSlot.addView(ui.tabBar(names, tab.ordinal(), i -> select(Tab.values()[i])), Ui.fill());
    }

    private void select(Tab next) {
        if (next == tab) return;
        tab = next;
        drawFooter();
        load();
    }

    @Override protected void load() {
        generation++;
        String[] titles = {Ui.t("名片夹", "Cards"), Ui.t("动态事实", "Facts"), Ui.t("自我镜像", "Self")};
        header.title.setText(titles[tab.ordinal()]);
        addButton.setVisibility(tab == Tab.SELF ? View.INVISIBLE : View.VISIBLE); // keeps the header height steady
        switch (tab) {
            case CARDS: cards.load(); break;
            case FACTS: facts.load(); break;
            default: self.load(); break;
        }
    }

    /** Coming back from the permission page or another app: reload, unless a detail page is open. */
    @Override protected void onReturn() { if (!hasPage()) load(); }

    @Override protected void onPagesChanged() {
        if (hasPage()) return;
        switch (tab) {
            case CARDS: cards.redraw(); break;
            case FACTS: facts.redraw(); break;
            default: self.redraw(); break;
        }
    }

    // ---------------------------------------------------------------- for the screens (same package)

    Ui ui() { return ui; }
    int generation() { return generation; }
    boolean current(Tab which, int asked) { return tab == which && asked == generation; }
    void subtitle(String text) { header.subtitle.setText(text); }
    /** Redraws a tab from its refreshed cache, when it is showing and no page covers it. */
    void refresh(Tab which) { if (tab == which && !hasPage() && !isFinishing()) onPagesChanged(); }
    void showBody(View view) { show(view); }
    void loading() { showLoading(); }
    void failed(Envelope reply) { fail(reply); }
    void open(View page) { push(page); }
    void reopen(View page) { replaceTop(page); }
    boolean close() { return pop(); }

    /** A toast for a refused write: the human sentence and the code. */
    void refused(Envelope reply) {
        ui.toast(Ui.explain(reply.code) + " · " + reply.code);
    }
}
