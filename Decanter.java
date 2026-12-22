import net.runelite.api.Client;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.NpcID;
import net.runelite.client.game.ItemManager;
import net.runelite.http.api.item.ItemPrice;
import org.pureapps.api.Api;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Before selling, tops up partly used items at the GE's decanters: potions under 4 doses at Bob
 * Barter (herbs), charged jewellery under full charge at Murky Matt (runes). Full potions and
 * jewellery sell far better (partly charged jewellery often can't go on the GE at all).
 * One step per tick; dialogue screens are logged so the option choice can be tuned.
 */
public class Decanter {

    /** Chargeable jewellery the GE's rune expert combines, with each one's full charge. */
    private static final Map<String, Integer> JEWELLERY = Map.ofEntries(
            Map.entry("Games necklace", 8),
            Map.entry("Ring of dueling", 8),
            Map.entry("Skills necklace", 6),
            Map.entry("Amulet of glory", 6),
            Map.entry("Combat bracelet", 6),
            Map.entry("Ring of wealth", 5),
            Map.entry("Necklace of passage", 5),
            Map.entry("Digsite pendant", 5),
            Map.entry("Burning amulet", 5),
            Map.entry("Slayer ring", 8),
            Map.entry("Ring of returning", 5));

    private static final Pattern DOSE = Pattern.compile("^(.*?)\\s?\\((\\d)\\)$");

    private enum Kind { POTION, JEWELLERY }

    private enum Step { BOB, MATT }

    private static final int CLICK_RETRY_TICKS = 6;
    private static final int NPC_TIMEOUT_TICKS = 30;
    private static final int SETTLE_TICKS = 3;

    private final Api api;
    private final Client client;
    private final ItemManager itemManager;
    private final Consumer<String> log;

    private final Map<String, Boolean> hasFullPotion = new HashMap<>();

    private Step step;
    private int stepTick;
    private int lastClickTick;
    private int lastChangeTick;
    private boolean sawDialogue;
    private String lastScreen = "";
    private String invBefore = "";

    public Decanter(Api api, Client client, ItemManager itemManager, Consumer<String> log) {
        this.api = api;
        this.client = client;
        this.itemManager = itemManager;
        this.log = log;
    }

    /** Whether the item (unnoted id) should be decanted before it's sold. */
    public boolean isCandidate(int id) {
        return kindOf(id) != null;
    }

    private Kind kindOf(int id) {
        String name = Main.cleanName(itemManager.getItemComposition(id).getName());
        if (name == null) {
            return null;
        }
        Matcher m = DOSE.matcher(name);
        if (!m.matches()) {
            return null;
        }
        String base = m.group(1).trim();
        int n = Integer.parseInt(m.group(2));
        Integer full = JEWELLERY.get(base);
        if (full != null) {
            return n > 0 && n < full ? Kind.JEWELLERY : null;
        }
        if (n >= 1 && n <= 3 && !base.startsWith("Waterskin") && fullPotionExists(m.group(1))) {
            return Kind.POTION;
        }
        return null;
    }

    /** Whether "base(4)" is a GE item, i.e. this really is a potion that decants to 4 doses. */
    private boolean fullPotionExists(String rawBase) {
        String full = rawBase + "(4)";
        return hasFullPotion.computeIfAbsent(full, f -> {
            List<ItemPrice> found = itemManager.search(f);
            return found.stream().anyMatch(p -> p.getName().equalsIgnoreCase(f));
        });
    }

    public boolean active() {
        return step != null;
    }

    /** Starts a decanting trip for what's carried; false when nothing carried needs it. */
    public boolean start(int tick) {
        boolean potions = carries(Kind.POTION);
        boolean jewellery = carries(Kind.JEWELLERY);
        if (!potions && !jewellery) {
            return false;
        }
        go(potions ? Step.BOB : Step.MATT, tick);
        log.accept("Decanting before selling: " + (potions ? "potions at Bob Barter" : "")
                + (potions && jewellery ? ", " : "") + (jewellery ? "jewellery at Murky Matt" : ""));
        return true;
    }

    public void cancel() {
        step = null;
    }

    /** One step; call each tick while {@link #active()}. */
    public void tick(int tick) {
        if (step == null) {
            return;
        }
        String inv = inventoryKey();
        if (!inv.equals(invBefore)) {
            invBefore = inv;
            lastChangeTick = tick;
        }

        // Bob's "Decant all potions to:" box (interface 582): pick 4 doses.
        net.runelite.api.widgets.Widget four = client.getWidget(net.runelite.api.gameval.InterfaceID.Decant.DECANT_4);
        if (four != null && !four.isHidden()) {
            sawDialogue = true;
            if (tick - lastClickTick >= 2) {
                String[] actions = four.getActions();
                String action = null;
                if (actions != null) {
                    for (String a : actions) {
                        if (a != null && !a.isEmpty()) {
                            action = a;
                            break;
                        }
                    }
                }
                boolean sent = action != null
                        ? api.widgets.interact(four, action)
                        : api.widgets.clickButton(net.runelite.api.gameval.InterfaceID.Decant.DECANT_4);
                log.accept("Decant box: clicked 4 doses (" + (action != null ? "action '" + action + "'" : "button")
                        + (sent ? "" : ", not sent") + ")");
                lastClickTick = tick;
            }
            return;
        }

        // Other dose choices may use the skill-multi box.
        if (api.widgets.isSkillMultiOpen()) {
            sawDialogue = true;
            List<String> options = multiOptions();
            String screen = "choice box options=" + options;
            if (!screen.equals(lastScreen)) {
                lastScreen = screen;
                log.accept("Decant " + screen);
            }
            if (tick - lastClickTick >= 2) {
                String fourOption = options.stream().filter(o -> o.contains("4")).findFirst().orElse(null);
                boolean sent = fourOption != null && api.widgets.make(fourOption);
                if (!sent) {
                    api.keyboard.type(step == Step.BOB ? "4" : "1"); // the box's number-key shortcut
                }
                log.accept("Chose " + (sent ? "'" + fourOption + "'" : "key " + (step == Step.BOB ? "4" : "1")));
                lastClickTick = tick;
            }
            return;
        }

        if (api.dialogue.isOpen()) {
            sawDialogue = true;
            logScreen();
            if (step == Step.BOB) {
                api.dialogue.handle("4-dose", "4 dose", "four", "(4)", "4");
            } else {
                api.dialogue.handle("jewel", "combine", "yes", "charge");
            }
            return;
        }

        int npcId = step == Step.BOB ? NpcID.GE_EXPERT_HERBS : NpcID.GE_EXPERT_RUNES;
        String who = step == Step.BOB ? "Bob Barter" : "Murky Matt";
        boolean changed = lastChangeTick > stepTick;
        if (changed && tick - lastChangeTick >= SETTLE_TICKS || sawDialogue && tick - lastClickTick > 10) {
            log.accept(who + " done (inventory " + (changed ? "changed" : "unchanged") + ")");
            next(tick);
            return;
        }
        if (tick - stepTick > NPC_TIMEOUT_TICKS) {
            log.accept(who + " didn't decant anything in " + NPC_TIMEOUT_TICKS + " ticks, moving on");
            next(tick);
            return;
        }
        if (!api.player.isMoving() && tick - lastClickTick >= CLICK_RETRY_TICKS) {
            boolean sent = api.npcs.interact(npcId, "Decant");
            lastClickTick = tick;
            log.accept("Decant at " + who + (sent ? "" : " (click not sent)"));
        }
    }

    private void next(int tick) {
        if (step == Step.BOB && carries(Kind.JEWELLERY)) {
            go(Step.MATT, tick);
        } else {
            step = null;
        }
    }

    private void go(Step s, int tick) {
        step = s;
        stepTick = tick;
        lastClickTick = -100;
        lastChangeTick = tick;
        sawDialogue = false;
        invBefore = inventoryKey();
    }

    /** The names of the skill-multi box's choices (interface 270), e.g. "4 dose". */
    private List<String> multiOptions() {
        List<String> names = new java.util.ArrayList<>();
        for (net.runelite.api.widgets.Widget w : api.widgets.query().group(270).visible().list()) {
            String n = w.getName();
            if (n != null && !n.isBlank() && w.getActions() != null) {
                String clean = n.replaceAll("<[^>]*>", "").trim();
                if (!clean.isEmpty() && !names.contains(clean)) {
                    names.add(clean);
                }
            }
        }
        return names;
    }

    private void logScreen() {
        String screen = "speaker=" + api.dialogue.getSpeaker() + " text=" + api.dialogue.getText()
                + " options=" + (api.dialogue.hasOptions() ? api.dialogue.getOptions() : "[]");
        if (!screen.equals(lastScreen)) {
            lastScreen = screen;
            log.accept("Decant dialogue: " + screen);
        }
    }

    private boolean carries(Kind kind) {
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv == null) {
            return false;
        }
        for (Item item : inv.getItems()) {
            if (item.getId() > 0 && kindOf(itemManager.canonicalize(item.getId())) == kind) {
                return true;
            }
        }
        return false;
    }

    private String inventoryKey() {
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Item item : inv.getItems()) {
            sb.append(item.getId()).append('x').append(item.getQuantity()).append(',');
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return step == null ? "idle" : step + " " + Arrays.toString(new int[] {stepTick, lastClickTick});
    }
}
