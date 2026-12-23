import net.runelite.api.Client;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.widgets.Widget;
import org.pureapps.api.util.Reachability;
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
            Map.entry("Burning amulet", 5));

    /**
     * The only charged versions sold (uncharged ones, with no "(n)", sell too). Every other charged
     * version of a jewellery piece stays in the bank: it sells slowly or not at all.
     */
    private static final Map<String, java.util.Set<Integer>> SOLD_CHARGES = Map.ofEntries(
            Map.entry("Ring of dueling", java.util.Set.of(8)),
            Map.entry("Games necklace", java.util.Set.of(8)),
            Map.entry("Ring of wealth", java.util.Set.of(5)),
            Map.entry("Amulet of glory", java.util.Set.of(4, 6)),
            Map.entry("Skills necklace", java.util.Set.of(6)),
            Map.entry("Combat bracelet", java.util.Set.of(4, 6)),
            Map.entry("Necklace of passage", java.util.Set.of(5)),
            Map.entry("Burning amulet", java.util.Set.of(5)));

    /** Charged jewellery that is never sold in any charged version. */
    private static final java.util.Set<String> BANKED_JEWELLERY = java.util.Set.of(
            "Digsite pendant", "Slayer ring", "Ring of returning", "Amulet of eternal glory");

    private static final int NEAR_NPC = 2;

    /** The experts' "you have nothing for me" replies. */
    private static final Pattern NOTHING_TO_DO = Pattern.compile(
            "(?i)nothing (that )?I can (combine|decant)|(don't|do not) have anything (to|I can) (decant|combine)|nothing to (decant|combine)");

    /** Where the experts stand in the GE (seen in the scene). */
    private static final WorldPoint BOB_TILE = new WorldPoint(3156, 3481, 0);
    private static final WorldPoint MATT_TILE = new WorldPoint(3173, 3481, 0);

    private static final Pattern DOSE = Pattern.compile("^(.*?)\\s?\\((\\d)\\)$");

    private enum Kind { POTION, JEWELLERY }

    private enum Step { BOB, MATT }

    private static final int CLICK_RETRY_TICKS = 6;
    private static final int NPC_TIMEOUT_TICKS = 50; // includes the walk across the GE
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
    private boolean decantLayoutLogged;
    private boolean bobDone;   // Bob said there's nothing to decant: skip him for the rest of the run
    private boolean mattDone;  // likewise Murky Matt
    private int decantClicks;
    private WorldPoint walkTarget;

    public Decanter(Api api, Client client, ItemManager itemManager, Consumer<String> log) {
        this.api = api;
        this.client = client;
        this.itemManager = itemManager;
        this.log = log;
    }

    /** Whether the item (unnoted id) should be decanted before it's sold. */
    public boolean isCandidate(int id) {
        Kind kind = kindOf(id);
        return kind == Kind.POTION ? !bobDone : kind == Kind.JEWELLERY && !mattDone;
    }

    /**
     * The decanting kind of an item, or null. The experts only combine two or more partly used
     * pieces of the same thing ("Arrr, ye've got nothing that I can combine" otherwise), so a lone
     * partial piece in the bank and inventory together isn't one.
     */
    private Kind kindOf(int id) {
        Partial p = partialOf(id);
        if (p == null) {
            return null;
        }
        return partialPieces().getOrDefault(p.kind + ":" + p.base, 0L) >= 2 ? p.kind : null;
    }

    private static final class Partial {
        final Kind kind;
        final String base;

        Partial(Kind kind, String base) {
            this.kind = kind;
            this.base = base;
        }
    }

    /** What the item is a partly used piece of (unnoted id), ignoring how many there are. */
    private Partial partialOf(int id) {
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
            // A version already sold as it is (e.g. glory (4)) isn't taken to Matt.
            return n > 0 && n < full && !SOLD_CHARGES.get(base).contains(n) ? new Partial(Kind.JEWELLERY, base) : null;
        }
        if (BANKED_JEWELLERY.contains(base)) {
            return null;
        }
        if (n >= 1 && n <= 3 && !base.startsWith("Waterskin") && fullPotionExists(m.group(1))) {
            return new Partial(Kind.POTION, base);
        }
        return null;
    }

    private Map<String, Long> pieceCounts = new HashMap<>();
    private int pieceCountTick = -1;

    /** Partly used pieces held in the bank and inventory together, by kind and base name (per tick). */
    private Map<String, Long> partialPieces() {
        int now = client.getTickCount();
        if (now == pieceCountTick) {
            return pieceCounts;
        }
        Map<String, Long> counts = new HashMap<>();
        for (org.pureapps.api.models.BankItem item : api.bank.cached().list()) {
            addPieces(counts, item.getId(), item.getQuantity());
        }
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv != null) {
            for (Item item : inv.getItems()) {
                addPieces(counts, item.getId(), item.getQuantity());
            }
        }
        pieceCounts = counts;
        pieceCountTick = now;
        return counts;
    }

    private void addPieces(Map<String, Long> counts, int rawId, long quantity) {
        if (rawId <= 0 || quantity <= 0) {
            return;
        }
        Partial p = partialOf(itemManager.canonicalize(rawId));
        if (p != null) {
            counts.merge(p.kind + ":" + p.base, quantity, Long::sum);
        }
    }

    /**
     * Whether a charged jewellery piece is one of the versions sold: true for those, false for
     * every other charged version (banked), null when the name isn't charged jewellery.
     */
    public static Boolean jewellerySold(String cleanName) {
        if (cleanName == null) {
            return null;
        }
        Matcher m = DOSE.matcher(cleanName);
        if (!m.matches()) {
            return null;
        }
        String base = m.group(1).trim();
        int n = Integer.parseInt(m.group(2));
        java.util.Set<Integer> sold = SOLD_CHARGES.get(base);
        if (sold != null) {
            return sold.contains(n);
        }
        return BANKED_JEWELLERY.contains(base) ? Boolean.FALSE : null;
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
        stopWalk();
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
        Widget four = client.getWidget(InterfaceID.Decant.DECANT_4);
        if (four != null && !four.isHidden()) {
            stopWalk();
            sawDialogue = true;
            if (!decantLayoutLogged) {
                decantLayoutLogged = true;
                log.accept("Decant box layout: " + layout(client.getWidget(InterfaceID.Decant.UNIVERSE)));
            }
            if (decantClicks >= 6) {
                // Neither the op nor the key took: close the box and sell the potions as they are.
                Widget close = client.getWidget(InterfaceID.Decant.CLOSE_BUTTON);
                String closeAction = close == null ? null : firstAction(close);
                if (closeAction != null) {
                    api.widgets.interact(close, closeAction);
                }
                log.accept("Decant box: 4 doses never took after " + decantClicks + " tries, closing it and moving on");
                next(tick);
                return;
            }
            if (tick - lastClickTick >= 3) {
                // DECANT_4 itself has no actions: the clickable op sits on it or one of its children.
                Widget target = null;
                String action = null;
                for (Widget w : descendants(four)) {
                    String a = firstAction(w);
                    if (a != null && !w.isHidden()) {
                        target = w;
                        action = a;
                        break;
                    }
                }
                boolean sent;
                String how;
                if (target != null && decantClicks < 3) {
                    sent = api.widgets.interact(target, action);
                    how = "action '" + action + "' on " + (target.getId() & 0xFFFF) + "[" + target.getIndex() + "]";
                } else {
                    // No op found (or clicks didn't take): the box's number-key shortcut.
                    api.keyboard.type("4");
                    sent = true;
                    how = "key 4";
                }
                decantClicks++;
                log.accept("Decant box: 4 doses via " + how + (sent ? "" : " (not sent)"));
                lastClickTick = tick;
            }
            return;
        }

        // Other dose choices may use the skill-multi box.
        if (api.widgets.isSkillMultiOpen()) {
            stopWalk();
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
            stopWalk();
            sawDialogue = true;
            logScreen();
            String text = api.dialogue.getText();
            if (text != null && NOTHING_TO_DO.matcher(text.replaceAll("<[^>]*>", " ")).find()) {
                // "Arrr, ye've got nothing that I can combine." Nothing more to do here: close the
                // chat and move on. What's left is sold or banked as it is (Main.markDecanted).
                String who = step == Step.BOB ? "Bob Barter" : "Murky Matt";
                log.accept(who + " has nothing to decant for us; not asking him again this run");
                if (step == Step.BOB) {
                    bobDone = true;
                } else {
                    mattDone = true;
                }
                if (api.dialogue.canContinue()) {
                    api.dialogue.continueDialogue();
                }
                next(tick);
                return;
            }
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
        // Find the expert in the client's own NPC list, by id or by name: the PureApi id query
        // came back empty for Murky Matt while he stood 9 tiles away.
        NPC npc = findExpert(npcId, who);
        WorldPoint me = api.player.getWorldLocation();
        if (npc == null || npc.getWorldLocation() == null || me == null) {
            // Not found: walk to where he stands; he shows up on the way.
            WorldPoint home = step == Step.BOB ? BOB_TILE : MATT_TILE;
            if (!api.walker.isWalking() && !api.player.isMoving() && tick - lastClickTick >= CLICK_RETRY_TICKS) {
                lastClickTick = tick;
                walkTarget = home;
                api.walker.walkTo(home);
                log.accept(who + " not found in the scene (" + loadedNpcs()
                        + " NPCs loaded); walking to his spot " + home);
            }
            return;
        }
        WorldPoint at = npc.getWorldLocation();
        boolean near = me.getPlane() == at.getPlane() && me.distanceTo(at) <= NEAR_NPC;

        // First walk to a tile beside him, then click him from there.
        if (!near) {
            if (!api.walker.isWalking() && !api.player.isMoving() && tick - lastClickTick >= CLICK_RETRY_TICKS) {
                lastClickTick = tick;
                WorldPoint target = standTile(npc);
                if (target == null) {
                    log.accept("Decant at " + who + ": no tile to stand on near " + at);
                    return;
                }
                walkTarget = target;
                api.walker.walkTo(target);
                log.accept("Walking to " + who + " (" + target + ")");
            }
            return;
        }
        stopWalk(); // close enough: no need to finish the walk
        if (!api.player.isMoving() && !api.walker.isWalking() && tick - lastClickTick >= CLICK_RETRY_TICKS) {
            lastClickTick = tick;
            boolean sent = api.npcs.interact(npc, "Decant");
            log.accept("Decant at " + who + (sent ? "" : " (click not sent)"));
        }
    }

    private int loadedNpcs() {
        int n = 0;
        for (NPC ignored : client.getTopLevelWorldView().npcs()) {
            n++;
        }
        return n;
    }

    /** The nearest NPC with this id, or whose name starts with who (e.g. "Murky Matt (runes)"). */
    private NPC findExpert(int npcId, String who) {
        WorldPoint me = api.player.getWorldLocation();
        NPC best = null;
        int bestDist = Integer.MAX_VALUE;
        for (NPC n : client.getTopLevelWorldView().npcs()) {
            if (n == null || n.getWorldLocation() == null) {
                continue;
            }
            String name = n.getName() == null ? "" : n.getName().replaceAll("<[^>]*>", "");
            if (n.getId() != npcId && !name.startsWith(who)) {
                continue;
            }
            int d = me == null ? 0 : me.distanceTo(n.getWorldLocation());
            if (d < bestDist) {
                best = n;
                bestDist = d;
            }
        }
        return best;
    }

    /** A tile beside the NPC to stand on: across his counter, else a free tile next to him. */
    private WorldPoint standTile(NPC npc) {
        WorldPoint at = npc.getWorldLocation();
        WorldPoint counter = Reachability.counterTile(npc);
        if (counter != null) {
            return counter;
        }
        return Reachability.nearestTile(t -> t.getPlane() == at.getPlane() && !t.equals(at) && t.distanceTo(at) <= 1);
    }

    private void stopWalk() {
        if (walkTarget != null) {
            api.walker.cancel();
            walkTarget = null;
        }
    }

    private void next(int tick) {
        stopWalk();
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
        decantClicks = 0;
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

    /** Every widget under root with text or actions, as "child[index] 'text' {actions}". */
    private static String layout(Widget root) {
        StringBuilder sb = new StringBuilder();
        for (Widget w : descendants(root)) {
            String t = w.getText();
            String a = firstAction(w);
            if ((t == null || t.isBlank()) && a == null && w.getName() == null) {
                continue;
            }
            sb.append(w.getId() & 0xFFFF).append('[').append(w.getIndex()).append(']');
            if (w.getName() != null && !w.getName().isBlank()) {
                sb.append(" name='").append(w.getName()).append('\'');
            }
            if (t != null && !t.isBlank()) {
                sb.append(" '").append(t).append('\'');
            }
            if (w.getActions() != null) {
                sb.append(" {");
                for (String x : w.getActions()) {
                    if (x != null && !x.isEmpty()) {
                        sb.append(x).append(';');
                    }
                }
                sb.append('}');
            }
            sb.append(" | ");
        }
        return sb.toString();
    }

    /** root and everything under it (static, dynamic and nested children). */
    private static List<Widget> descendants(Widget root) {
        List<Widget> out = new java.util.ArrayList<>();
        collect(root, out, 0);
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

    private void logScreen() {
        String screen = "speaker=" + api.dialogue.getSpeaker() + " text=" + api.dialogue.getText()
                + " options=" + (api.dialogue.hasOptions() ? api.dialogue.getOptions() : "[]");
        if (!screen.equals(lastScreen)) {
            lastScreen = screen;
            log.accept("Decant dialogue: " + screen);
        }
    }

    private boolean carries(Kind kind) {
        if (kind == Kind.POTION ? bobDone : mattDone) {
            return false;
        }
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
