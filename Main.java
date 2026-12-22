import net.runelite.api.GrandExchangeOffer;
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
import org.pureapps.api.data.BankLocation;
import org.pureapps.api.scripts.Script;
import org.pureapps.api.scripts.ScriptManifest;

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
    private static final int WITHDRAW_TIMEOUT_TICKS = 6;
    private static final int MAX_SELL_ATTEMPTS = 2;

    @Inject private BankSellerConfig config;
    @Inject private ItemManager itemManager;

    /** Unnoted ids this session gave up on (sale refused, stuck, withdraw failed). */
    private final Set<Integer> skipped = new HashSet<>();
    private final Map<Integer, Integer> sellAttempts = new HashMap<>();
    /** Unnoted id -> tick a withdraw was sent, until it shows in the inventory. */
    private final Map<Integer, Integer> withdrawing = new HashMap<>();
    /** GE slot -> tick its current sell offer was first seen. */
    private final Map<Integer, Integer> offerSeen = new HashMap<>();

    private WorldPoint geTile;
    private boolean walkSent;
    private boolean bankChecked;     // bank was opened and read this session
    private boolean depositedJunk;   // the per-visit deposit of non-sellables is done
    private int pendingSaleId = -1;  // unnoted id of the last sellAll submitted
    private int pendingSaleTick;
    private boolean sawSellQueue;
    private int sold;

    @Override
    public void onStart() {
        geTile = BankLocation.GRAND_EXCHANGE.getWorldPoint();
        log("Started. Keep list: '{}', max value: {}, stuck minutes: {}",
                config.keepItems(), config.maxValue(), config.stuckMinutes());
    }

    @Override
    public void onLoop() {
        WorldPoint here = api.player.getWorldLocation();
        if (here == null) {
            return;
        }
        int tick = client.getTickCount();

        // ---- Travel to the GE ----
        if (here.distanceTo(geTile) > GE_RADIUS) {
            if (!api.walker.isWalking()) {
                if (walkSent) {
                    log("Walk to the GE ended at {}, walking again", here);
                }
                api.walker.walkTo(geTile);
                walkSent = true;
            }
            status("Walking to the Grand Exchange");
            return;
        }
        if (api.walker.isWalking()) {
            status("Walking");
            return;
        }

        if (api.bank.isPinRequested()) {
            status("Waiting for bank PIN");
            return;
        }

        // ---- A sell flow is running in the background ----
        if (api.actions.isRunning(GrandExchange.SELL_QUEUE)) {
            sawSellQueue = true;
            if (pendingSaleId != -1 && tick - pendingSaleTick > SELL_QUEUE_MAX_TICKS) {
                log("Sell flow for {} took too long, cancelling", name(pendingSaleId));
                api.actions.cancel(GrandExchange.SELL_QUEUE);
                failSale(pendingSaleId);
                pendingSaleId = -1;
            }
            status("Selling " + (pendingSaleId == -1 ? "" : name(pendingSaleId)));
            return;
        }
        if (api.ge.isPriceWarningOpen()) {
            log("Accepting the price warning");
            api.ge.acceptPriceWarning();
            return;
        }
        if (pendingSaleId != -1 && checkPendingSale(tick)) {
            return;
        }

        trackOffers(tick);

        // ---- Collect finished offers (coins and cancelled items) to the bank ----
        if (api.ge.hasCompletedOffers()) {
            if (openGe()) {
                status("Collecting to bank");
                api.ge.collectAll(true);
            }
            return;
        }

        // ---- Cancel offers that won't fill at 1gp ----
        int stuck = stuckSlot(tick);
        if (stuck != -1) {
            if (openGe()) {
                GrandExchangeOffer offer = client.getGrandExchangeOffers()[stuck];
                log("Offer for {} in slot {} hasn't sold after {} min, aborting and skipping it",
                        name(offer.getItemId()), stuck, config.stuckMinutes());
                skipped.add(offer.getItemId());
                api.ge.abort(stuck);
                offerSeen.remove(stuck);
            }
            return;
        }

        List<Integer> carried = carriedSellables();
        int freeGe = api.ge.freeSlots();

        // ---- Bank: deposit junk, withdraw the next batch as notes ----
        if (api.bank.isOpen()) {
            bankChecked = true;
            if (!depositedJunk) {
                int junk = carriedJunk();
                if (junk != -1) {
                    status("Depositing " + name(junk));
                    api.bank.depositAll(junk);
                    return;
                }
                depositedJunk = true;
            }
            expireWithdraws(tick, carried);
            int wanted = Math.min(freeGe, carried.size() + api.inventory.emptySlots());
            if (carried.size() + withdrawing.size() < wanted) {
                Integer next = nextBankCandidate(carried);
                if (next != null) {
                    log("Withdrawing {} x{} as notes", name(next), api.bank.cached().withId(next).quantity());
                    status("Withdrawing " + name(next));
                    boolean sent = api.bank.withdrawAll(true, next);
                    // Track it either way: a withdraw that keeps failing times out and is skipped.
                    withdrawing.put(next, tick);
                    if (!sent) {
                        log("Withdraw of {} wasn't sent", name(next));
                    }
                    return;
                }
            }
            if (!withdrawing.isEmpty()) {
                status("Waiting for withdraws");
                return;
            }
            if (carried.isEmpty() && activeOffers() == 0 && nextBankCandidate(carried) == null) {
                finish();
                return;
            }
            status("Closing bank");
            api.bank.close();
            return;
        }

        // ---- Sell what we carry ----
        if (!carried.isEmpty() && freeGe > 0) {
            if (!openGe()) {
                return;
            }
            if (api.ge.isSetupOpen()) {
                // A half-done offer screen from an interrupted flow: back out to the slots first.
                api.ge.close();
                return;
            }
            int id = carried.get(0);
            String itemName = name(id);
            log("Selling all {} at {}gp (GE slots free: {})", itemName, PRICE, freeGe);
            status("Selling " + itemName);
            api.ge.sellAll(itemName, PRICE);
            pendingSaleId = id;
            pendingSaleTick = tick;
            sawSellQueue = false;
            sellAttempts.merge(id, 1, Integer::sum);
            return;
        }

        // ---- Nothing carried to sell (or no free slot) ----
        if (freeGe > 0 && (!bankChecked || nextBankCandidate(carried) != null)) {
            openBank();
            return;
        }
        if (activeOffers() > 0) {
            status("Waiting for " + activeOffers() + " offer(s) to sell");
            return;
        }
        // Bank holds nothing sellable and no offers are up: one last bank visit deposits leftovers.
        openBank();
    }

    @Override
    public void onStop() {
        api.walker.cancel();
        api.actions.cancel(GrandExchange.SELL_QUEUE);
        log("Stopped. Offers placed: {}, items skipped: {}", sold, skipped.size());
    }

    // ------------------------------------------------------------------------------------------

    private void finish() {
        log("Bank cleaned: no tradeable items left to sell. Offers placed: {}. Skipped: {}",
                sold, describe(skipped));
        status("Done");
        api.bank.close();
        stop();
    }

    /** True while still waiting to see whether the last sale placed an offer. */
    private boolean checkPendingSale(int tick) {
        int id = pendingSaleId;
        if (hasOfferFor(id)) {
            log("Offer placed for {}", name(id));
            sold++;
            pendingSaleId = -1;
            return false;
        }
        if (tick - pendingSaleTick < SELL_VERIFY_TICKS) {
            status("Checking offer for " + name(id));
            return true;
        }
        log("No offer appeared for {} (queue seen: {})", name(id), sawSellQueue);
        failSale(id);
        pendingSaleId = -1;
        if (api.ge.isSetupOpen()) {
            api.ge.close();
        }
        return true;
    }

    private void failSale(int id) {
        if (sellAttempts.getOrDefault(id, 0) >= MAX_SELL_ATTEMPTS) {
            log("Giving up on {} after {} tries; it goes back to the bank", name(id), MAX_SELL_ATTEMPTS);
            skipped.add(id);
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
                log("Withdraw of {} didn't arrive, skipping it", name(e.getKey()));
                skipped.add(e.getKey());
                return true;
            }
            return false;
        });
    }

    /** The next bank item to withdraw for selling, or null. */
    private Integer nextBankCandidate(List<Integer> carried) {
        for (BankItem item : api.bank.cached().list()) {
            if (item.getQuantity() <= 0) {
                continue; // placeholder
            }
            int id = itemManager.canonicalize(item.getId());
            if (carried.contains(id) || withdrawing.containsKey(id)) {
                continue;
            }
            if (isSellable(id)) {
                return id;
            }
        }
        return null;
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

    /** A carried item id (as held, noted or not) that we won't sell, or -1. */
    private int carriedJunk() {
        ItemContainer inv = client.getItemContainer(InventoryID.INV);
        if (inv == null) {
            return -1;
        }
        for (Item item : inv.getItems()) {
            if (item.getId() <= 0 || item.getQuantity() <= 0) {
                continue;
            }
            if (!isSellable(itemManager.canonicalize(item.getId())) && !api.bank.isUnbankable(item.getId())) {
                return item.getId();
            }
        }
        return -1;
    }

    /** Whether an unnoted item id should be sold: tradeable, sellable here, not kept by the settings. */
    private boolean isSellable(int id) {
        if (id == COINS || id == PLATINUM_TOKEN || skipped.contains(id)) {
            return false;
        }
        ItemComposition comp = itemManager.getItemComposition(id);
        if (!comp.isTradeable()) {
            return false;
        }
        if (comp.isMembers() && !client.getWorldType().contains(WorldType.MEMBERS)) {
            return false;
        }
        String itemName = comp.getName();
        if (itemName == null || itemName.isEmpty() || "null".equalsIgnoreCase(itemName)) {
            return false;
        }
        if (!api.tradeRestrictions.canSell(itemName)) {
            return false;
        }
        if (isKept(itemName)) {
            return false;
        }
        int maxValue = config.maxValue();
        return maxValue <= 0 || itemManager.getItemPrice(id) <= maxValue;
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
        status("Opening Grand Exchange");
        api.ge.open();
        return false;
    }

    private void openBank() {
        if (api.bank.isOpening()) {
            status("Opening bank");
            return;
        }
        if (api.ge.isOpen()) {
            api.ge.close();
            return;
        }
        status("Opening bank");
        depositedJunk = false;
        if (!api.bank.open()) {
            api.bank.openClosest();
        }
    }

    private String name(int id) {
        return itemManager.getItemComposition(id).getName();
    }

    private String describe(Set<Integer> ids) {
        List<String> names = new ArrayList<>();
        for (int id : ids) {
            names.add(name(id));
        }
        return names.isEmpty() ? "none" : String.join(", ", names);
    }
}
