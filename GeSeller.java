import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import org.pureapps.api.Api;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A sell offer that prices with the offer screen's "-X%" button (customised to -99%) instead of
 * typing a price: open slot with the item, All, -99%, Confirm. One click per tick, checked on the
 * next tick. When the button can't be found or set to 99, {@link #usable()} turns false and the
 * caller falls back to {@code api.ge.sellAll(name, 1)}.
 */
public class GeSeller {

    public static final int PERCENT = 99;

    private static final Pattern MINUS_PERCENT = Pattern.compile("-\\s*(\\d+)\\s*%");
    private static final int STEP_TIMEOUT_TICKS = 6;
    private static final int CUSTOMISE_TIMEOUT_TICKS = 8;

    private enum Step { OPEN, ALL, CUSTOMISE, TYPE_PERCENT, CHECK_PERCENT, PERCENT, CONFIRM, WAIT_CLOSE }

    private final Api api;
    private final Client client;
    private final Consumer<String> log;

    private boolean usable = true;
    private boolean percentReady;   // the button is known to say -99%
    private boolean layoutLogged;
    private int customiseTries;
    /** The last game chat message (set by the script's ChatMessage subscriber), for failure logs. */
    public String lastGameMessage = "";
    private String lastLayout = "";

    private String itemName;
    private int itemId;
    private Step step;
    private int stepTick;
    private int priceBefore;

    public GeSeller(Api api, Client client, Consumer<String> log) {
        this.api = api;
        this.client = client;
        this.log = log;
    }

    /** False once the -X% button proved unusable: sell with sellAll instead. */
    public boolean usable() {
        return usable;
    }

    public boolean active() {
        return step != null;
    }

    /** The offer screen's widgets as text, kept from the last time it was read (for incidents). */
    public String lastLayout() {
        return lastLayout;
    }

    /** itemId: the unnoted id, used to see whether the item fills more than one inventory slot. */
    public void start(String name, int itemId, int tick) {
        itemName = name;
        this.itemId = itemId;
        lastGameMessage = "";
        go(Step.OPEN, tick);
    }

    public void cancel() {
        step = null;
    }

    /**
     * One step; call each tick while {@link #active()}. Returns false when the flow gave up (the
     * caller counts it as a failed sale).
     */
    public boolean tick(int tick) {
        if (step == null) {
            return true;
        }
        if (!api.ge.isOpen()) {
            log.accept("GE closed during the sell flow for " + itemName);
            step = null;
            return false;
        }
        if (api.ge.isPriceWarningOpen()) {
            api.ge.acceptPriceWarning();
            if (step != Step.WAIT_CLOSE) {
                go(Step.WAIT_CLOSE, tick); // already waiting: keep the clock, so the timeout still ends it
            }
            return true;
        }
        int waited = tick - stepTick;
        switch (step) {
            case OPEN:
                if (api.ge.isSetupOpen()) {
                    go(Step.ALL, tick);
                    return true;
                }
                if (waited > STEP_TIMEOUT_TICKS) {
                    return fail("the sell offer didn't open (setupOpen=" + api.ge.isSetupOpen()
                            + ", chosenItem=" + api.ge.chosenItem() + ", freeSlots=" + api.ge.freeSlots()
                            + ", last game message: '" + lastGameMessage + "')");
                }
                if (waited % 3 == 0 && waited > 0) {
                    // The name click went out but nothing opened (names with "(4)" don't seem to
                    // match): offer the slot by item id instead.
                    boolean sent = offerById();
                    log.accept("Offer by name didn't open " + itemName + "; by id: "
                            + (sent ? "clicked" : "no Offer slot found"));
                } else if (waited == 0) {
                    boolean sent = api.ge.openSellSlot(itemName);
                    if (!sent) {
                        // By name failed (e.g. a members item named "X (Members)" on a free world):
                        // click its slot in the GE inventory panel by id instead.
                        sent = offerById();
                        log.accept("openSellSlot(" + itemName + ") wasn't sent (try at +" + waited
                                + " ticks); by id: " + (sent ? "clicked" : "no Offer slot found"));
                    }
                }
                return true;

            case ALL:
                // One inventory slot: the offer already holds the whole stack, so All is a wasted
                // click. Noted + unnoted stacks (or several unnoted pieces) need it.
                if (slotsHolding(itemId) > 1) {
                    api.ge.clickAllQuantity();
                    go(percentReady ? Step.PERCENT : Step.CHECK_PERCENT, tick + 1);
                } else {
                    go(percentReady ? Step.PERCENT : Step.CHECK_PERCENT, tick);
                    return tick(tick);
                }
                return true;

            case CHECK_PERCENT: {
                if (tick < stepTick) {
                    return true; // give the All click a tick
                }
                Widget button = findMinusButton();
                if (button == null) {
                    return giveUp("no -X% price button found on the offer screen");
                }
                int shown = percentOf(button);
                if (shown == PERCENT) {
                    percentReady = true;
                    go(Step.PERCENT, tick);
                } else if (++customiseTries > 2) {
                    return giveUp("the -X% button still shows -" + shown + "% after customising (game cap?)");
                } else {
                    log.accept("Price button shows -" + shown + "%, customising it to -" + PERCENT + "%");
                    go(Step.CUSTOMISE, tick);
                }
                return true;
            }

            case CUSTOMISE: {
                Widget button = findMinusButton();
                String action = button == null ? null : customiseAction(button);
                if (action == null) {
                    return giveUp("the -X% button has no Customise option");
                }
                api.widgets.interact(button, action);
                go(Step.TYPE_PERCENT, tick);
                return true;
            }

            case TYPE_PERCENT:
                if (waited < 2) {
                    return true; // wait for the chatbox prompt
                }
                api.keyboard.typeAndEnter(String.valueOf(PERCENT));
                go(Step.CHECK_PERCENT, tick + 2);
                if (waited > CUSTOMISE_TIMEOUT_TICKS) {
                    return giveUp("customising the -X% button didn't take");
                }
                return true;

            case PERCENT: {
                Widget button = findMinusButton();
                if (button == null) {
                    return giveUp("the -X% price button disappeared");
                }
                if (waited == 0) {
                    priceBefore = offerPrice();
                    api.widgets.interact(button, firstAction(button));
                    return true;
                }
                int now = offerPrice();
                // A cheap item can already sit at the 1 coin minimum: -99% can't lower it further.
                if (now != priceBefore || now == 1) {
                    go(Step.CONFIRM, tick);
                } else if (waited == 3 || waited == 5) {
                    // The click was dropped or landed before the screen took input: once more.
                    log.accept("Price still " + now + " for " + itemName + ", clicking -" + PERCENT + "% again");
                    api.widgets.interact(button, firstAction(button));
                } else if (waited > STEP_TIMEOUT_TICKS + 2) {
                    // One item's price not moving doesn't mean the button is broken: fail this sale
                    // only (it counts as a try) and keep the -99% route for the rest.
                    return fail("clicking -" + PERCENT + "% didn't change the price (" + priceBefore + " coins)");
                }
                return true;
            }

            case CONFIRM:
                api.ge.confirm();
                go(Step.WAIT_CLOSE, tick);
                return true;

            case WAIT_CLOSE:
                if (!api.ge.isSetupOpen()) {
                    step = null;
                } else if (waited == 3 || waited == 6) {
                    log.accept("Offer screen for " + itemName + " still open, clicking Confirm again");
                    api.ge.confirm();
                } else if (waited > STEP_TIMEOUT_TICKS + 3) {
                    return fail("the offer screen didn't close after Confirm");
                }
                return true;
        }
        return true;
    }

    /** Clicks Offer on the item's slot (noted or not) in the GE's side inventory panel. */
    private boolean offerById() {
        int noted = client.getItemDefinition(itemId).getLinkedNoteId();
        for (int id : new int[] {noted, itemId}) {
            if (id <= 0) {
                continue;
            }
            List<Widget> slots = api.widgets.query().itemId(id).hasAction("Offer").visible().list();
            if (!slots.isEmpty()) {
                return api.widgets.interact(slots.get(0), "Offer");
            }
        }
        return false;
    }

    /** Inventory slots holding the item in either its unnoted or its noted form. */
    private int slotsHolding(int unnotedId) {
        net.runelite.api.ItemContainer inv = client.getItemContainer(net.runelite.api.gameval.InventoryID.INV);
        if (inv == null) {
            return 0;
        }
        int noted = client.getItemDefinition(unnotedId).getLinkedNoteId();
        int slots = 0;
        for (net.runelite.api.Item item : inv.getItems()) {
            if (item.getId() == unnotedId || (noted > 0 && item.getId() == noted)) {
                slots++;
            }
        }
        return slots;
    }

    private void go(Step next, int tick) {
        step = next;
        stepTick = tick;
    }

    private boolean fail(String why) {
        log.accept("Sell flow for " + itemName + " failed: " + why);
        step = null;
        if (api.ge.isSetupOpen()) {
            api.ge.close();
        }
        return false;
    }

    /** The button route doesn't work here: log the layout once and fall back to sellAll. */
    private boolean giveUp(String why) {
        usable = false;
        log.accept("-" + PERCENT + "% button route off (" + why + "), selling at 1gp instead");
        logLayout();
        return fail(why);
    }

    /** The current offer price, read from the offer screen's price text (0 if unreadable). */
    private int offerPrice() {
        Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
        if (setup == null) {
            return 0;
        }
        for (Widget w : descendants(setup)) {
            String t = w.getText();
            if (t != null && t.matches("[\\d,]+ coins?")) { // "1 coin", "1,234 coins"
                return Integer.parseInt(t.replaceAll("[^\\d]", ""));
            }
        }
        // No "N coins" text: compare the whole screen's text instead.
        return layoutText().hashCode();
    }

    /** The clickable "-X%" price button: a widget with actions whose text or action reads -N%. */
    private Widget findMinusButton() {
        Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
        if (setup == null || setup.isHidden()) {
            return null;
        }
        if (!layoutLogged) {
            layoutLogged = true;
            lastLayout = layoutText();
        }
        Widget best = null;
        for (Widget w : descendants(setup)) {
            if (w.isHidden() || w.getActions() == null || firstAction(w) == null) {
                continue;
            }
            int pct = percentOf(w);
            // Prefer a customisable button that isn't the fixed -5% one, else any -N% button.
            if (pct > 0 && (best == null || customiseAction(w) != null && percentOf(best) == 5)) {
                best = w;
            }
        }
        return best;
    }

    /** The N in a button's "-N%" (its own text, its children's, or an action), or -1. */
    private int percentOf(Widget button) {
        List<String> texts = new ArrayList<>();
        texts.add(button.getText());
        for (Widget c : descendants(button)) {
            texts.add(c.getText());
        }
        if (button.getActions() != null) {
            for (String a : button.getActions()) {
                texts.add(a);
            }
        }
        for (String t : texts) {
            if (t == null) {
                continue;
            }
            Matcher m = MINUS_PERCENT.matcher(t.replaceAll("<[^>]*>", ""));
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        return -1;
    }

    private static String customiseAction(Widget w) {
        if (w.getActions() == null) {
            return null;
        }
        for (String a : w.getActions()) {
            if (a != null && (a.toLowerCase().startsWith("custom") || a.toLowerCase().startsWith("set"))) {
                return a;
            }
        }
        return null;
    }

    private static String firstAction(Widget w) {
        if (w.getActions() == null) {
            return null;
        }
        for (String a : w.getActions()) {
            if (a != null && !a.isEmpty()) {
                return a;
            }
        }
        return null;
    }

    private void logLayout() {
        String text = layoutText();
        if (!text.isEmpty()) {
            lastLayout = text;
        }
        log.accept("GE offer screen layout: " + lastLayout);
    }

    /** Every widget under the offer setup with text or actions, as "id[index] 'text' {actions}". */
    private String layoutText() {
        Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
        if (setup == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Widget w : descendants(setup)) {
            String t = w.getText();
            boolean hasText = t != null && !t.isBlank();
            boolean hasActions = firstAction(w) != null;
            if (!hasText && !hasActions) {
                continue;
            }
            sb.append(w.getId() & 0xFFFF).append('[').append(w.getIndex()).append("] ");
            if (hasText) {
                sb.append('\'').append(t).append("' ");
            }
            if (hasActions) {
                sb.append('{');
                for (String a : w.getActions()) {
                    if (a != null && !a.isEmpty()) {
                        sb.append(a).append(';');
                    }
                }
                sb.append("} ");
            }
            sb.append("| ");
        }
        return sb.toString();
    }

    private static List<Widget> descendants(Widget root) {
        List<Widget> out = new ArrayList<>();
        collect(root, out, 0);
        out.remove(root);
        return out;
    }

    private static void collect(Widget w, List<Widget> out, int depth) {
        if (w == null || depth > 6) {
            return;
        }
        out.add(w);
        for (Widget[] group : new Widget[][] {w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()}) {
            if (group != null) {
                for (Widget c : group) {
                    collect(c, out, depth + 1);
                }
            }
        }
    }
}
