import net.runelite.api.ChatMessageType;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.events.ChatMessage;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.WorldType;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InventoryID;
import net.runelite.client.game.ItemManager;
import org.pureapps.api.GrandExchange;
import org.pureapps.api.models.BankItem;
import org.pureapps.api.models.EquippedItem;
import org.pureapps.api.data.BankLocation;
import org.pureapps.api.scripts.Script;
import org.pureapps.api.scripts.ScriptManifest;

import claudebridge.ClaudeBridge;

import javax.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cleans out the bank by selling every tradeable item on the Grand Exchange for 1gp each.
 * Loop: withdraw a batch of tradeables as notes (one per free GE slot), sell each with "All" at 1gp,
 * collect the coins to the bank, repeat until nothing sellable is left.
 */
@ScriptManifest(name = "Bank Seller", version = "1.0",
        description = "Sells every tradeable bank item on the Grand Exchange for 1gp each.")
public class Main extends Script {

    private static final int PRICE = 1;
    private static final int COINS = 995;           // ItemID.COINS
    private static final int PLATINUM_TOKEN = 13204; // ItemID.PLATINUM
    private static final int GE_RADIUS = 15;
    private static final int SELL_VERIFY_TICKS = 8;  // ticks after a sell queue ends to see its offer
    private static final int SELL_QUEUE_MAX_TICKS = 60;
    private static final int WITHDRAW_TIMEOUT_TICKS = 10; // clicks queue behind each other
    private static final int MAX_WITHDRAW_ATTEMPTS = 2;
    private static final int MAX_SELL_ATTEMPTS = 2;
    private static final int COLLECT_RETRY_TICKS = 3;
    private static final int NOTE_CLICK_GAP_TICKS = 4;

    @Inject private BankSellerConfig config;
    @Inject private ItemManager itemManager;

    /** Unnoted ids this session gave up on (sale refused, stuck, withdraw failed). */
    private final Set<Integer> skipped = new HashSet<>();
    private final Map<Integer, Integer> sellAttempts = new HashMap<>();
    private final Map<Integer, Integer> withdrawFails = new HashMap<>();
    /** Unnoted id -> tick its sell flow ended, until its offer is seen (or it failed). */
    private final Map<Integer, Integer> pendingSales = new HashMap<>();
    /** Items already logged as having no GE price. */
    private final Set<Integer> noGePrice = new HashSet<>();
    /** Members items logged as tried despite the free world's untradeable flag. */
    private final Set<Integer> membersTried = new HashSet<>();
    /** Unnoted id -> tick a withdraw was sent, until it shows in the inventory. */
    private final Map<Integer, Integer> withdrawing = new HashMap<>();
    /** GE slot -> tick its current sell offer was first seen. */
    private final Map<Integer, Integer> offerSeen = new HashMap<>();

    private ClaudeBridge bridge;
    private GeSeller geSeller;
    private Decanter decanter;
    private boolean decanterWasActive;
    /** Items already taken to a decanter (or found not to need it): sold as they are now. */
    private final Set<Integer> decantDone = new HashSet<>();
    private final Set<Integer> jewelleryBanked = new HashSet<>();
    private final Set<Integer> droppedIds = new HashSet<>();
    private boolean layoutReported;
    private String step = "start";
    private WorldPoint geTile;
    private boolean walkSent;
    private boolean bankChecked;     // bank was opened and read this session
    private boolean depositedJunk;   // the per-visit deposit pass is done
    private boolean wornBlocked;     // last bank visit had no room for the worn items
    private int lastEquipDepositTick = -100;
    private int lastNoteClickTick = -100;
    private int lastInvDepositTick = -100;
    private int invDepositClicks;    // per bank visit
    private int equipDepositClicks;  // per bank visit
    private boolean bankFull;        // the bank had no free slot when last open
    private int collectToBankTries;  // "Collect to bank" clicks while offers stayed uncollected
    private int lastCollectTick = -100;
    private int pendingSaleId = -1;  // unnoted id of the last sellAll submitted
    private int pendingSaleTick;
    private int sold;
    private int dropped;             // cheap stacks dropped instead of sold
    private int lastDropTick = -100;

    @Override
    public void onStart() {
        geTile = BankLocation.GRAND_EXCHANGE.getWorldPoint();
        geSeller = new GeSeller(api, client, line -> say("{}", line));
        decanter = new Decanter(api, client, itemManager, line -> say("{}", line));
        // Offers at 1gp normally fill in seconds; 10 minutes without progress means we're stuck.
        bridge = new ClaudeBridge("bank-seller", client, this::log)
                .noProgressTicks(1000)
                .state(() -> Map.of(
                        "step", step,
                        "pendingSale", pendingSaleId == -1 ? "none" : name(pendingSaleId),
                        "geFreeSlots", api.ge.freeSlots(),
                        "activeOffers", activeOffers(),
                        "withdrawing", describe(withdrawing.keySet()),
                        "skipped", describe(skipped),
                        "bankChecked", bankChecked,
                        "wornBlocked", wornBlocked,
                        "offersPlaced", sold));
        say("Started. Keep list: '{}', max value: {}, stuck minutes: {}, drop stacks under: {}",
                config.keepItems(), config.maxValue(), config.stuckMinutes(),
                config.dropCheap() ? config.dropBelow() + "gp" : "off");
    }

    @Override
    public void onLoop() {
        bridge.tick();
        WorldPoint here = api.player.getWorldLocation();
        if (here == null) {
            return;
        }
        int tick = client.getTickCount();

        // ---- Travel to the GE ----
        if (here.distanceTo(geTile) > GE_RADIUS) {
            if (!api.walker.isWalking()) {
                if (walkSent) {
                    say("Walk to the GE ended at {}, walking again", here);
                }
                api.walker.walkTo(geTile);
                walkSent = true;
            }
            setStatus("Walking to the Grand Exchange");
            bridge.progress(); // a long walk is progress, not a stall
            return;
        }
        if (api.walker.isWalking()) {
            setStatus("Walking");
            return;
        }

        if (api.bank.isPinRequested()) {
            setStatus("Waiting for bank PIN");
            return;
        }

        // ---- Our -99% sell flow, one click a tick ----
        if (geSeller.active()) {
            pendingSales.replaceAll((k, v) -> tick);
            boolean wasUsable = geSeller.usable();
            if (!geSeller.tick(tick) && pendingSaleId != -1) {
                if (wasUsable && !geSeller.usable()) {
                    // The button route is off, not the item: don't count this try against it.
                    sellAttempts.merge(pendingSaleId, -1, Integer::sum);
                } else {
                    failSale(pendingSaleId);
                }
                pendingSales.remove(pendingSaleId);
                pendingSaleId = -1;
            }
            if (!geSeller.usable() && !layoutReported) {
                layoutReported = true;
                bridge.incident("ge_layout", "-99% price button route unusable, fell back to 1gp; offer screen layout attached",
                        Map.of("layout", geSeller.lastLayout()));
            }
            setStatus("Selling " + (pendingSaleId == -1 ? "" : name(pendingSaleId)) + " at -" + GeSeller.PERCENT + "%");
            return;
        }

        // ---- A sell flow is running in the background ----
        if (api.actions.isRunning(GrandExchange.SELL_QUEUE)) {
            if (pendingSaleId != -1 && tick - pendingSaleTick > SELL_QUEUE_MAX_TICKS) {
                say("Sell flow for {} took too long, cancelling", name(pendingSaleId));
                api.actions.cancel(GrandExchange.SELL_QUEUE);
                failSale(pendingSaleId);
                pendingSales.remove(pendingSaleId);
                pendingSaleId = -1;
            }
            // Verification windows start once the flow ends, not while it's still clicking.
            pendingSales.replaceAll((k, v) -> tick);
            setStatus("Selling " + (pendingSaleId == -1 ? "" : name(pendingSaleId)));
            return;
        }
        if (api.ge.isPriceWarningOpen()) {
            say("Accepting the price warning");
            api.ge.acceptPriceWarning();
            return;
        }

        trackOffers(tick);
        List<Integer> carried = carriedSellables();
        verifyPendingSales(tick, carried);
        int freeGe = api.ge.freeSlots();
        // Carried items not already on their way into an offer.
        List<Integer> toList = new ArrayList<>(carried);
        toList.removeAll(pendingSales.keySet());

        // ---- Collect finished offers (coins and cancelled items) ----
        // Only once every slot is taken, or nothing is left to list: one Collect click then frees
        // all slots, instead of a click after each sale.
        // A full bank refuses "Collect to bank" for anything needing a new slot (e.g. coins with
        // no coins stack yet), so then collect to the inventory: coins take one slot and are
        // banked on a later visit once there's room.
        if (api.ge.hasCompletedOffers() && !api.bank.isOpen() && (freeGe == 0 || toList.isEmpty())) {
            if (openGe() && tick - lastCollectTick >= COLLECT_RETRY_TICKS) {
                boolean toBank = !bankFull && collectToBankTries < 2;
                if (!toBank && api.inventory.emptySlots() == 0 && !api.inventory.contains(COINS)) {
                    setStatus("No room to collect");
                    bridge.incident("collect_blocked",
                            "Bank and inventory full: finished offers can't be collected", null);
                    stop();
                    return;
                }
                if (toBank) {
                    collectToBankTries++;
                } else if (collectToBankTries >= 2 && !bankFull) {
                    say("Collect to bank didn't clear the offers (bank full?), collecting to inventory");
                }
                setStatus(toBank ? "Collecting to bank" : "Collecting to inventory (bank full)");
                api.ge.collectAll(toBank);
                lastCollectTick = tick;
                bridge.progress();
            }
            return;
        }
        collectToBankTries = 0;

        // ---- Cancel offers that won't fill at 1gp ----
        int stuck = stuckSlot(tick);
        if (stuck != -1) {
            if (openGe()) {
                GrandExchangeOffer offer = client.getGrandExchangeOffers()[stuck];
                say("Offer for {} in slot {} hasn't sold after {} min, aborting and skipping it",
                        name(offer.getItemId()), stuck, config.stuckMinutes());
                skipped.add(offer.getItemId());
                api.ge.abort(stuck);
                offerSeen.remove(stuck);
            }
            return;
        }

        // ---- Bank: deposit junk, withdraw the next batch as notes ----
        if (api.bank.isOpen()) {
            bankChecked = true;
            boolean full = api.bank.freeSlots() == 0;
            if (full != bankFull) {
                say("Bank is {}", full ? "full: finished offers will be collected to the inventory" : "no longer full");
                bankFull = full;
            }
            if (!depositedJunk) {
                // Bank whatever there is room for; sellables get sold from the bank afterwards.
                // Items without room stay carried: sellables are sold from the inventory, the rest
                // wait for a later visit once selling has freed bank slots.
                // One "Deposit inventory" and one "Deposit worn items" click (the game banks what
                // fits), each given 3 ticks to show and tried at most twice a visit.
                if (carriedDepositable() != -1 && invDepositClicks < 2) {
                    if (tick - lastInvDepositTick >= 3) {
                        say("Deposit inventory");
                        setStatus("Depositing inventory");
                        api.bank.depositInventory();
                        lastInvDepositTick = tick;
                        invDepositClicks++;
                    }
                    return;
                }
                List<Integer> worn = wornIds();
                if (!worn.isEmpty() && equipDepositClicks < 2 && worn.stream().anyMatch(api.bank::canDeposit)) {
                    if (tick - lastEquipDepositTick >= 3) {
                        say("Deposit worn items");
                        setStatus("Depositing worn items");
                        api.bank.depositEquipment();
                        lastEquipDepositTick = tick;
                        equipDepositClicks++;
                    }
                    return;
                }
                wornBlocked = !worn.isEmpty();
                if (wornBlocked) {
                    say("Bank has no room for every worn item; selling the tradeable ones off the body first");
                }
                depositedJunk = true;
            }
            expireWithdraws(tick, carried);
            // Fill the inventory with notes; they're sold one by one as GE slots free up. Keep a slot
            // empty for collecting coins and cancelled offers to the inventory (full bank).
            int reserve = api.inventory.contains(COINS) ? 0 : 1;
            boolean room = api.inventory.emptySlots() > reserve;
            // With worn sellables to take off, keep inventory slots free for them: sell those first.
            boolean wornFirst = wornBlocked && wornSellable() != null && api.inventory.emptySlots() > 0;
            if (!wornFirst && room) {
                Integer next = nextBankCandidate(carried);
                if (next != null && withdrawing.isEmpty()) {
                    // withdrawAll(true, ..) alone has handed over unnoted items: switch the bank's
                    // Note mode on first, so each item takes one slot.
                    // The Note state shows a tick or two after the click: clicking again meanwhile
                    // toggles it back off. One click, then wait for it before withdrawing.
                    if (!api.bank.isNoting()) {
                        if (tick - lastNoteClickTick >= NOTE_CLICK_GAP_TICKS) {
                            say("Turning on note mode");
                            api.bank.enableNoting();
                            lastNoteClickTick = tick;
                        }
                        setStatus("Turning on note mode");
                        return;
                    }
                    say("Withdrawing {} x{} as notes", name(next), api.bank.cached().withId(next).quantity());
                    setStatus("Withdrawing " + name(next));
                    boolean sent = api.bank.withdrawAll(true, next);
                    // Track it either way: a withdraw that keeps failing times out and is skipped.
                    withdrawing.put(next, tick);
                    if (!sent) {
                        say("Withdraw of {} wasn't sent", name(next));
                    }
                    return;
                }
            }
            if (!withdrawing.isEmpty()) {
                setStatus("Waiting for withdraws");
                return;
            }
            if (carried.isEmpty() && !wornFirst && activeOffers() == 0 && nextBankCandidate(carried) == null) {
                finish();
                return;
            }
            if (carried.isEmpty() && activeOffers() == 0 && !room) {
                say("Bank and inventory are both full of items that can't be sold or banked; "
                        + "free a bank slot or an inventory slot and start again");
                setStatus("Stuck: bank and inventory full");
                bridge.incident("bank_full", "Bank and inventory both full of unsellable, unbankable items", null);
                api.bank.close();
                stop();
                return;
            }
            setStatus("Closing bank");
            api.bank.close();
            return;
        }

        // ---- First visit: bank the inventory and worn items before selling anything ----
        if (!bankChecked) {
            openBank();
            return;
        }

        // ---- Decant partly used potions and jewellery before selling them ----
        if (decanter.active()) {
            decanterWasActive = true;
            if (api.ge.isOpen()) {
                api.ge.close();
                return;
            }
            setStatus("Decanting");
            decanter.tick(tick);
            bridge.progress();
            return;
        }
        if (decanterWasActive) {
            decanterWasActive = false;
            markDecanted(); // leftovers (a stray 1-dose) are sold as they are
        }
        if (carriedNeedsDecant()) {
            if (api.ge.isOpen()) {
                api.ge.close();
                return;
            }
            if (!decanter.start(tick)) {
                markDecanted();
            }
            return;
        }

        // ---- Bank had no room for worn items: take tradeable ones off to sell them ----
        if (wornBlocked && api.inventory.emptySlots() > 0) {
            EquippedItem piece = wornSellable();
            if (piece != null) {
                if (api.ge.isOpen()) {
                    api.ge.close();
                    return;
                }
                say("Taking off {} to sell it", name(piece.getId()));
                setStatus("Removing " + name(piece.getId()));
                api.equipment.unequip(piece.getSlot());
                return;
            }
        }

        // ---- Drop stacks too cheap to be worth a GE slot (setting) ----
        List<Integer> cheap = cheapCarried(toList);
        if (!cheap.isEmpty()) {
            if (api.ge.isOpen()) {
                api.ge.close();
                return;
            }
            setStatus("Dropping cheap items");
            if (tick - lastDropTick >= 3 && !api.player.isMoving()) {
                List<Integer> ids = new ArrayList<>();
                for (int id : cheap) {
                    say("Dropping {} x{} (worth {}gp, under {}gp)", name(id), carriedQuantity(id),
                            stackValue(id), config.dropBelow());
                    ids.add(id);
                    int noted = itemManager.getItemComposition(id).getLinkedNoteId();
                    if (noted > 0) {
                        ids.add(noted);
                    }
                    if (droppedIds.add(id)) {
                        dropped++;
                    }
                }
                api.inventory.dropAll(ids.stream().mapToInt(Integer::intValue).toArray());
                lastDropTick = tick;
                bridge.progress();
            }
            return;
        }

        // ---- Sell what we carry ----
        if (!toList.isEmpty() && freeGe > 0) {
            if (!openGe()) {
                return;
            }
            if (api.ge.isSetupOpen()) {
                // A half-done offer screen from an interrupted flow: back out to the slots first.
                api.ge.close();
                return;
            }
            int id = toList.get(0);
            String itemName = name(id);
            setStatus("Selling " + itemName);
            if (geSeller.usable()) {
                say("Selling all {} at -{}% (GE slots free: {})", itemName, GeSeller.PERCENT, freeGe);
                geSeller.start(itemName, id, tick);
            } else {
                say("Selling all {} at {}gp (GE slots free: {})", itemName, PRICE, freeGe);
                api.ge.sellAll(itemName, PRICE);
            }
            pendingSaleId = id;
            pendingSaleTick = tick;
            pendingSales.put(id, tick);
            sellAttempts.merge(id, 1, Integer::sum);
            return;
        }
        if (!pendingSales.isEmpty()) {
            setStatus("Checking offers");
            return; // wait for the last sales' offers before banking or collecting more
        }

        // ---- Nothing carried to sell (or no free slot) ----
        if (freeGe > 0 && (!bankChecked || nextBankCandidate(carried) != null)) {
            openBank();
            return;
        }
        if (activeOffers() > 0) {
            setStatus("Waiting for " + activeOffers() + " offer(s) to sell");
            return;
        }
        // Bank holds nothing sellable and no offers are up: one last bank visit deposits leftovers.
        openBank();
    }

    @Subscribe
    public void onChatMessage(ChatMessage event) {
        if (geSeller != null && event.getType() == ChatMessageType.GAMEMESSAGE) {
            geSeller.lastGameMessage = event.getMessage();
        }
    }

    @Override
    public void onStop() {
        api.walker.cancel();
        api.actions.cancel(GrandExchange.SELL_QUEUE);
        if (geSeller != null) {
            geSeller.cancel();
        }
        if (decanter != null) {
            decanter.cancel();
        }
        say("Stopped. Offers placed: {}, stacks dropped: {}, items skipped: {}", sold, dropped, skipped.size());
        if (bridge != null) {
            bridge.close();
        }
    }

    // ------------------------------------------------------------------------------------------

    private void finish() {
        say("Bank cleaned: no tradeable items left to sell. Offers placed: {}. Stacks dropped: {}. Skipped: {}",
                sold, dropped, describe(skipped));
        setStatus("Done");
        api.bank.close();
        stop();
    }

    /** True while still waiting to see whether the last sale placed an offer. */
    /**
     * Checks the sales placed so far without holding up the next one: a sale worked once its
     * offer shows or the item has left the inventory; it failed if the item is still carried with
     * no offer after SELL_VERIFY_TICKS.
     */
    private void verifyPendingSales(int tick, List<Integer> carried) {
        pendingSales.entrySet().removeIf(e -> {
            int id = e.getKey();
            if (hasOfferFor(id) || !carried.contains(id)) {
                say("Offer placed for {}", name(id));
                sold++;
                bridge.progress();
                return true;
            }
            if (tick - e.getValue() < SELL_VERIFY_TICKS) {
                return false;
            }
            say("No offer appeared for {}", name(id));
            failSale(id);
            return true;
        });
        if (pendingSaleId != -1 && !pendingSales.containsKey(pendingSaleId)) {
            pendingSaleId = -1;
        }
    }

    private void failSale(int id) {
        String msg = geSeller == null ? "" : geSeller.lastGameMessage;
        if (msg != null && msg.contains("can't trade that item on the Grand Exchange")) {
            // The game's own verdict: not GE-tradeable, though RuneLite lists a price for it.
            say("{}: the game says it can't go on the GE; leaving it in the bank", name(id));
            skipped.add(id);
            depositedJunk = false;
            geSeller.lastGameMessage = "";
            return;
        }
        if (sellAttempts.getOrDefault(id, 0) >= MAX_SELL_ATTEMPTS) {
            say("Giving up on {} after {} tries; it goes back to the bank", name(id), MAX_SELL_ATTEMPTS);
            skipped.add(id);
            bridge.incident("sale_failed", "No GE offer could be placed for " + name(id)
                    + " after " + MAX_SELL_ATTEMPTS + " tries; skipped", Map.of("itemId", id));
            depositedJunk = false; // deposit it on the next bank visit
        }
    }

    private int activeOffers() {
        int n = 0;
        for (GrandExchangeOffer offer : client.getGrandExchangeOffers()) {
            if (offer != null && offer.getState() != GrandExchangeOfferState.EMPTY) {
                n++;
            }
        }
        return n;
    }

    private boolean hasOfferFor(int id) {
        for (GrandExchangeOffer offer : client.getGrandExchangeOffers()) {
            if (offer != null && offer.getState() != GrandExchangeOfferState.EMPTY && offer.getItemId() == id) {
                return true;
            }
        }
        return false;
    }

    private void trackOffers(int tick) {
        GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
        for (int slot = 0; slot < offers.length; slot++) {
            GrandExchangeOffer o = offers[slot];
            if (o != null && o.getState() == GrandExchangeOfferState.SELLING) {
                offerSeen.putIfAbsent(slot, tick);
            } else {
                offerSeen.remove(slot);
            }
        }
    }

    private int stuckSlot(int tick) {
        int minutes = config.stuckMinutes();
        if (minutes <= 0) {
            return -1;
        }
        int limit = minutes * 100; // 100 ticks a minute
        for (Map.Entry<Integer, Integer> e : offerSeen.entrySet()) {
            if (tick - e.getValue() > limit) {
                return e.getKey();
            }
        }
        return -1;
    }

    private void expireWithdraws(int tick, List<Integer> carried) {
        withdrawing.entrySet().removeIf(e -> {
            if (carried.contains(e.getKey())) {
                return true;
            }
            if (tick - e.getValue() > WITHDRAW_TIMEOUT_TICKS) {
                if (api.inventory.emptySlots() == 0) {
                    // No room was the reason, not the item: try it again on a later batch.
                    say("Withdraw of {} didn't fit (inventory full), retrying later", name(e.getKey()));
                    return true;
                }
                int fails = withdrawFails.merge(e.getKey(), 1, Integer::sum);
                if (fails < MAX_WITHDRAW_ATTEMPTS) {
                    // A lone lost click: try the item again before giving up on it.
                    say("Withdraw of {} didn't arrive, retrying", name(e.getKey()));
                    return true;
                }
                say("Withdraw of {} didn't arrive after {} tries, skipping it", name(e.getKey()), fails);
                skipped.add(e.getKey());
                bridge.incident("withdraw_failed", "Noted withdraw of " + name(e.getKey())
                        + " never reached the inventory; skipped", Map.of("itemId", e.getKey()));
                return true;
            }
            return false;
        });
    }

    /** Carried sellables (not already being offered) whose whole stack is under the drop value. */
    private List<Integer> cheapCarried(List<Integer> toList) {
        List<Integer> cheap = new ArrayList<>();
        if (!config.dropCheap() || config.dropBelow() <= 0) {
            return cheap;
        }
        for (int id : toList) {
            if (!needsDecant(id) && stackValue(id) < config.dropBelow()) {
                cheap.add(id);
            }
        }
        return cheap;
    }

    private long stackValue(int id) {
        return (long) itemManager.getItemPrice(id) * carriedQuantity(id);
    }

    /** How many of the item (unnoted id) are carried, noted and unnoted together. */
    private long carriedQuantity(int id) {
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv == null) {
            return 0;
        }
        int noted = itemManager.getItemComposition(id).getLinkedNoteId();
        long n = 0;
        for (Item item : inv.getItems()) {
            if (item.getId() == id || (noted > 0 && item.getId() == noted)) {
                n += item.getQuantity();
            }
        }
        return n;
    }

    /** Carried items that still need a decanter. */
    private boolean carriedNeedsDecant() {
        for (int id : carriedSellables()) {
            if (needsDecant(id)) {
                return true;
            }
        }
        return false;
    }

    private boolean needsDecant(int id) {
        return !decantDone.contains(id) && decanter.isCandidate(id);
    }

    private void markDecanted() {
        for (int id : carriedSellables()) {
            if (decanter.isCandidate(id)) {
                decantDone.add(id);
                if (Boolean.FALSE.equals(Decanter.jewellerySold(cleanName(itemManager.getItemComposition(id).getName())))) {
                    depositedJunk = false; // leftover partly charged jewellery: bank it next visit
                }
            }
        }
    }

    /** The next bank item to withdraw for selling (items to decant first), or null. */
    private Integer nextBankCandidate(List<Integer> carried) {
        Integer plain = null;
        for (BankItem item : api.bank.cached().list()) {
            if (item.getQuantity() <= 0) {
                continue;
            }
            int id = itemManager.canonicalize(item.getId());
            if (carried.contains(id) || withdrawing.containsKey(id) || !isSellable(id)) {
                continue;
            }
            if (needsDecant(id)) {
                return id;
            }
            if (plain == null) {
                plain = id;
            }
        }
        return plain;
    }

    /** Unnoted ids of sellable items carried, in inventory order, each once. */
    private List<Integer> carriedSellables() {
        Set<Integer> ids = new LinkedHashSet<>();
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv != null) {
            for (Item item : inv.getItems()) {
                if (item.getId() <= 0 || item.getQuantity() <= 0) {
                    continue;
                }
                int id = itemManager.canonicalize(item.getId());
                if (isSellable(id)) {
                    ids.add(id);
                }
            }
        }
        return new ArrayList<>(ids);
    }

    /** A carried item id (as held, noted or not) the bank has room for, or -1. */
    private int carriedDepositable() {
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv == null) {
            return -1;
        }
        for (Item item : inv.getItems()) {
            if (item.getId() <= 0 || item.getQuantity() <= 0) {
                continue;
            }
            if (!api.bank.isUnbankable(item.getId()) && api.bank.canDeposit(item.getId())) {
                return item.getId();
            }
        }
        return -1;
    }

    private List<Integer> wornIds() {
        List<Integer> ids = new ArrayList<>();
        for (EquippedItem piece : api.equipment.items().list()) {
            if (piece.getId() > 0) {
                ids.add(piece.getId());
            }
        }
        return ids;
    }

    /** A worn item that should be sold, or null. */
    private EquippedItem wornSellable() {
        for (EquippedItem piece : api.equipment.items().list()) {
            if (piece.getId() > 0 && isSellable(itemManager.canonicalize(piece.getId()))) {
                return piece;
            }
        }
        return null;
    }

    /** Whether an unnoted item id should be sold: tradeable, sellable here, not kept by the settings. */
    private boolean isSellable(int id) {
        if (id == COINS || id == PLATINUM_TOKEN || skipped.contains(id)) {
            return false;
        }
        ItemComposition comp = itemManager.getItemComposition(id);
        // On a free world the client strips members items' definitions, tradeable flag included,
        // so for those the GE price below is the test. A members item the GE still refuses fails
        // twice and is skipped (failSale).
        boolean membersOnF2p = comp.isMembers() && !client.getWorldType().contains(WorldType.MEMBERS);
        if (!comp.isTradeable() && !membersOnF2p) {
            return false;
        }
        if (membersOnF2p && !comp.isTradeable() && membersTried.add(id)) {
            say("{} is a members item (flagged untradeable on this free world); trying it on the GE", comp.getName());
        }
        // isTradeable() means player-to-player: a 2/3 cake passes it but the GE won't take it.
        // RuneLite's prices come from GE data, so an item with no price isn't sold on the GE.
        long price = itemManager.getItemPrice(id);
        if (price <= 0) {
            if (noGePrice.add(id)) {
                say("Leaving {} in the bank: tradeable, but has no GE price (not sold on the GE)", comp.getName());
            }
            return false;
        }
        // Members items are tried on free worlds too: the GE often takes them. One it refuses
        // fails twice and is skipped (failSale).
        String itemName = cleanName(comp.getName());
        if (itemName == null || itemName.isEmpty() || "null".equalsIgnoreCase(itemName)) {
            return false;
        }
        if (!api.tradeRestrictions.canSell(itemName)) {
            return false;
        }
        if (isKept(itemName)) {
            return false;
        }
        // Charged jewellery: only the listed versions sell. A partly charged piece of a listed kind
        // is still taken out for Murky Matt; whatever he leaves of it goes back to the bank.
        Boolean jewellery = Decanter.jewellerySold(itemName);
        if (Boolean.FALSE.equals(jewellery) && !needsDecant(id)) {
            if (jewelleryBanked.add(id)) {
                say("Leaving {} in the bank: only full or listed jewellery charges are sold", itemName);
            }
            return false;
        }
        int maxValue = config.maxValue();
        return maxValue <= 0 || price <= maxValue;
    }

    private boolean isKept(String itemName) {
        String keep = config.keepItems();
        if (keep == null || keep.isBlank()) {
            return false;
        }
        for (String raw : keep.split(",")) {
            String pattern = raw.trim();
            if (pattern.isEmpty()) {
                continue;
            }
            String regex = "(?i)" + Pattern.quote(pattern).replace("*", "\\E.*\\Q");
            if (itemName.matches(regex)) {
                return true;
            }
        }
        return false;
    }

    /** Opens the GE (closing the bank first); true once it is open. */
    private boolean openGe() {
        if (api.ge.isOpen()) {
            return true;
        }
        if (api.bank.isOpen()) {
            api.bank.close();
            return false;
        }
        setStatus("Opening Grand Exchange");
        api.ge.open();
        return false;
    }

    private void openBank() {
        if (api.bank.isOpening()) {
            setStatus("Opening bank");
            return;
        }
        if (api.ge.isOpen()) {
            api.ge.close();
            return;
        }
        setStatus("Opening bank");
        depositedJunk = false;
        invDepositClicks = 0;
        equipDepositClicks = 0;
        if (!api.bank.open()) {
            api.bank.openClosest();
        }
    }

    /** log() that also keeps the line for bridge incidents. */
    private void say(String format, Object... args) {
        log(format, args);
        if (bridge != null) {
            StringBuilder sb = new StringBuilder();
            int arg = 0, from = 0, at;
            while ((at = format.indexOf("{}", from)) >= 0) {
                sb.append(format, from, at).append(arg < args.length ? String.valueOf(args[arg++]) : "{}");
                from = at + 2;
            }
            bridge.log(sb.append(format.substring(from)).toString());
        }
    }

    /** The overlay's status line, also kept as the bridge's "step". */
    private void setStatus(String text) {
        step = text;
        status(text);
    }

    private String name(int id) {
        return cleanName(itemManager.getItemComposition(id).getName());
    }

    /** On a free world the client names members items "X (Members)"; the GE and bank use "X". */
    static String cleanName(String name) {
        return name == null ? null : name.replaceAll("\\s*\\(Members\\)$", "");
    }

    private String describe(Set<Integer> ids) {
        List<String> names = new ArrayList<>();
        for (int id : ids) {
            names.add(name(id));
        }
        return names.isEmpty() ? "none" : String.join(", ", names);
    }
}
