<!-- pureapi-agents fc2549f30ae8911a9d29afe8d7c8813c1591c4b3975e6f86a3f471606b3a15cf -->
# AGENTS.md

Notes for AI coding agents working on this script.

## What this is

This folder is a PureApi **Scripter** script for the RuneLite (Old School RuneScape) client. The
Scripter plugin compiles every `.java` file in this folder (and its subfolders, for packages) in
memory and runs the result inside the client. There is no build file: don't add Gradle or Maven
files, and don't try to build or run the script outside the client.

- The main class is the one non-abstract subclass of `org.pureapps.api.scripts.Script`. With more
  than one, `@ScriptManifest` picks it.
- Every other file in the folder is a resource. Read it with `openResource("path")` (an
  `InputStream`, or null). It also works when the script is imported from GitHub, which the
  Scripter keeps in memory only: such a script has no folder, so `resource("path")` (a `File`)
  only works for local scripts, and only when the script is trusted (see Sandbox).
- A script can also live in a source folder linked into the Scripter (its Folders button), e.g. a
  project's `src/main/java` with several scripts. Each non-abstract `Script` subclass there is its
  own script, compiled from its package root with the shared code but not the other scripts'
  main files and folders. Resources are also found in the sibling `src/main/resources`.
- `.idea/`, `out/` and `*.iml` are IntelliJ files written by the Scripter's IntelliJ button. Leave
  them alone; they are not compiled.
- With "Hot Reload" on, saving any file recompiles the script and restarts it. A failed compile
  keeps the old version running, and the errors show in the Scripter output.
- The PureApi and RuneLite sources are not in this folder. Look up the PureApi API instead of
  guessing it: in the Scripter's AI chat use the `search_api` and `read_api` tools; as a CLI agent
  read the Javadoc HTML in `~/.runelite/pureapi/javadoc` (start at `allclasses-index.html`, or
  grep `member-search-index.js`; a class's page is `org/pureapps/api/Bank.html` and so on). Open
  the folder in IntelliJ (the Scripter's IntelliJ button) for completion. RuneLite's own classes
  are documented at https://static.runelite.net/runelite-api/apidocs/.

## Sharing code between scripts

A script folder under `~/.runelite/pureapi/scripts` compiles on its own: it can't see another
folder's classes. To share helpers between scripts, keep them all in one source tree and link it
with the Scripter's Folders button (or import it from GitHub). A file that sits outside every
script's own folder is shared, and each script gets it:

```
my-scripts/src/main/java/
  com/me/util/Banking.java      shared: every script gets it
  com/me/fisher/Fisher.java     script 1 (extends Script)
  com/me/fisher/FishSpots.java  only Fisher gets it
  com/me/chopper/Chopper.java   script 2
```

- Give each script `@ScriptManifest(name = "...")`. Without one, scripts that share a root are named
  after their class.
- Each script compiles its own copy of the shared classes in its own class loader, so static fields
  in a helper are not shared between scripts.
- The sandbox checks the shared code too: a helper that uses something the sandbox refuses stops
  every sandboxed script that includes it.
- In a plain script folder, keep helpers in their own files in the folder (see Conventions).

## Script lifecycle

```java
@ScriptManifest(name = "My Script", version = "1.0", description = "...")
public class Main extends Script {
    @Override public void onStart() { }   // once, before the first onLoop
    @Override public void onLoop() { }    // once per game tick (600 ms)
    @Override public void onStop() { }    // once, when the script stops for any reason
}
```

- `onStart`, `onLoop`, `onStop` and `@Subscribe` methods run on the **client thread**. Never sleep,
  wait or block in them: it freezes the game. Do one step per tick and keep state in fields.
- `onLoop` is ticked by PureApi's `StateManager`, so the break handler pauses it. It runs a human
  reaction time (40 to 450 ms) after each game tick, not the moment the tick arrives.
  `setTickTiming(TickTiming.RHYTHM)` (`org.pureapps.api.states.TickTiming`, call it in `onStart`)
  runs it 20 to 150 ms after the tick instead, for tick manipulation.
- Any exception thrown from the script stops it.
- Fields set for you: `api` (the PureApi facade), `client` (RuneLite `Client`), `clientThread`.
- `@Inject` fields and `@Subscribe` methods (RuneLite events from `net.runelite.api.events`) work
  like in a RuneLite plugin.
- Helpers on `Script`: `status(text)` (the overlay's state line), `log(format, args...)` (SLF4J
  style `{}` placeholders, goes to the Scripter output and run log), `stop()`,
  `addOverlay(overlay)` (removed on stop), `openResource(path)`, `resource(path)` (local, trusted
  scripts only).

## Sandbox

Every script runs sandboxed until the user marks it **Trusted** on its Scripter page. Before a
sandboxed script loads, the Scripter checks its bytecode against an allowlist and refuses to start
it if it uses anything else; the output lists each use as `File.java:line: <class or member> is
not allowed in sandboxed scripts`. Write scripts that pass the sandbox:

- Allowed: `java.lang` basics (`String`, `Math`, boxed types, exceptions, `StringBuilder`),
  `java.util` collections, `Optional`, `Random`, `java.util.function`, `java.util.stream`,
  `java.util.regex`, `java.time`, `java.text`, `java.math`, drawing classes from `java.awt`
  (`Graphics2D`, `Color`, `Font`, `Rectangle`, `Point`, `Polygon`, `BasicStroke`, `java.awt.geom`),
  most of `net.runelite.**` (the API, overlays, infoboxes, `ItemManager`, `ItemStats`, `SpriteManager`,
  `NPCManager`, `ChatMessageManager`, `Notifier`, `client.util`, ...), PureApi's `@ShowIf`, `@Divider`,
  `@StartButton`, `@ChoiceList`, `@Inject`, and the PureApi facades on `api`.
- Not allowed: files (`java.io.File`, `java.nio.file`, `resource(path)`: use `openResource(path)`),
  the network, threads and executors (so not `api.waits.waitUntil`), reflection
  (`Class.forName`, `getClassLoader`, `java.lang.reflect`), `System.getProperty`/`getenv`/`exit`,
  `api.config` (use the script's own `@ConfigGroup` interface), Swing and `org.pureapps.api.ui`,
  `ConfigManager`, `EventBus`, `KeyManager`, RuneLite's plugins, web clients (`*Client` classes),
  party and Discord, Swing (`client.ui` frames and components), and the client's hooks, canvas and socket.
- Lambdas, method references, records, enums, `switch` patterns and string concatenation work.
- When a script truly needs something the sandbox refuses, say so to the user: only they can
  trust the script, and they should read its code first.

## Selling scripts

An approved seller can publish a local or linked script to the script store from its Scripter page
(Publish) or the Store view (Sell scripts). Only the compiled classes and the folder's other files
are uploaded, never the `.java` source, `AGENTS.md` or `CLAUDE.md`. Buyers redeem a license key the
seller sells on their own shop. A sold script starts sandboxed for buyers too, so a script that
passes the sandbox is easier to sell. Read resources with `openResource(path)`: store scripts have
no folder on disk.

## Settings

A script can have settings: one public interface in this folder that extends
`net.runelite.client.config.Config` and has `@ConfigGroup("unique-group")`, with `@ConfigItem`
methods like a RuneLite plugin config. Get it with an `@Inject` field of that type. The Scripter
page shows it, and changes apply to a running script at once.
`@ShowIf(key = "otherKey", value = "...")` (`org.pureapps.api.ui.plugins`) on an item or
`@ConfigSection` field shows it only while another item has one of the given raw values,
`@Divider("Label")` draws a divider above an item, and `@StartButton` draws a boolean item as a
Start/Stop button. `@ChoiceList(MyEnum.class)` on a `String` item draws an ordered pick list of the
enum's constants (switches to pick, drag to reorder); the value is the picked `name()`s in order,
comma-separated. An enum implementing `ChoiceList.Status` (`color()`, e.g. `Theme.PRIMARY`) has
each name drawn in its own colour; returning false from its `selectable()` lists that constant last,
switched off (disabled, and dropped from the saved value). They work in sandboxed scripts too.

## PureApi quick reference

Use the facades on `api`. Interaction methods return `true` when the action was sent; check the
game state on a later tick to see if it worked.

- `api.player`: `get()`, `getWorldLocation()` (null with no local player, e.g. on the login screen), `realLocation()` (the real world tile inside an instance, for distances to world tiles), `isMoving()`, `isAnimating()`, `isInteracting()`, `inCutscene()`, `isIronman()`.
- `api.npcs`: `search()` (an `NpcQuery`), `interact(name, action)`, `attack(name)`, `talk(name)`.
- `api.objects`: `search()`, `searchAll()` (every kind of tile object), `interact(name, action)`,
  `interact(tileObject[, action])`. Doors are often walls: also try `api.walls`.
- `api.groundItems`, `api.players`, `api.widgets`: search and interact the same way. Add `.takeable()` to a ground item search before taking: it drops other players' items on ironman accounts, which the game won't let them take (`pickUp` already does). `api.widgets.clickButton(widgetId)` clicks an old button that has no actions (a tanner's "Tan All"), and `api.widgets.clickContinue(widgetId)` an old "Continue..." pause button outside the chat box. `api.widgets.make(output, quantity)` picks a product in the "How many do you wish to make?" dialog; pass the quantity, since without it the dialog's own (often 1) is used.
- `api.inventory`: `contains`, `containsOtherThan(ids or names)` (junk to `depositAllExcept` the same keep list), `count`, `quantity` (`quantity(id)` and `contains(id)` read the inventory container, so they stay right while the GE replaces the inventory panel), `isFull`, `emptySlots`, `interact(name, action)`, `equip(name or id)` (from the Equipment Stats screen's own item panel while that screen is open),
  `eat` (`canEat()`: the game's 3-tick food delay since it confirmed the last eat, or 4 ticks since an unconfirmed eat click by any caller, so no eat is wasted inside the delay; `ticksSinceEat()` counts from the last click), `drink` (also by `Potion`; `Food.pick(api, trip)` picks the best food owned, `Food.pick(api, trip, allowed)` only among some, `Food.forFight(api, style, members, allowed)` the best healer owned for a fight (no Jug of wine in melee: `food.lowersAttack()`, `food.suitsStyle(style)`) with `Food.ownedPieces` counting every food owned as its pieces, e.g. `Food.matching("Lobster, Cooked *")::contains` for names a user typed; `food.edible(api)` counts unnoted ones, `food.noted(api)` finds a noted stack), `equip`, `drop`, `dropAll` (queues every drop at once: fine for a few), `dropNext(name)` (call once a tick to empty many slots: 2 to 4 drops at a time in slot order, each slot once, nothing more while earlier inputs still wait, sent with `sameTick` so they all land in the tick, fewer when they don't fit; returns how many are left; `dropNext(query, action, minPerTick, maxPerTick)` sets the option, e.g. "Release" for salamanders, and the pace), `destroy(id)` (an untradeable item with "Destroy" instead of "Drop": call each tick until gone, it clicks Destroy, then the confirm screen's Yes; `isDestroyConfirmOpen()`), `useOnItem`, `useOnNpc`,
  `useOnObject` (any tile object, doors and other walls too).
- `api.bank`: `isOpen`, `open()`, `openClosest()` (the bank nearest by walking; it walks in the background until `cancelActions()` or the script stops: stopping a script cancels every bank action it started), `openForTrip(tile)` (the bank on the shortest way to `tile`), `close`, `contains`, `count`, `withdraw(name, qty)`,
  `withdrawAll`, `deposit`, `depositAll`, `depositAllExcept`, `equip(id)` (wield from the open bank's inventory), `setNoting`, `cached()` (last seen bank,
  readable while closed), `isUnbankable(id)` (an item the bank refused, or an experience lamp: deposits leave it out).
  A deposit or withdraw of the same item isn't sent again until the last one had time to show in the inventory
  (2 ticks, 4 after an X amount), so calling `withdraw` each tick sends it once.
  `api.bank.reconcile(Loadout)` brings the open bank's inventory to a target one click per call
  (`Loadout.carrying(Map.of(id, qty))`, `Loadout.keeping("*pickaxe")`, `Loadout.nothing().strippingWorn()`),
  returning false once done; use it instead of separate deposit and withdraw calls.
- `api.walker`: `walkTo(worldPoint)` walks on its own thread (doors, transports, teleports);
  `walkToNearest(points)` walks to the one nearest by path (`getLastTarget()` says which);
  poll `isWalking()`, `isAt(point)` and `getState()` from `onLoop`; `cancel()`; `allows(transport)` says
  whether the walker's options let a walk use a transport. Transports with
  a fare (tolls, carts, ships) are used when the inventory holds the coins, or the cached bank does: the walk then
  stops at a bank on the way and withdraws the fares. Just before using a transport the walk checks the fare and
  items are still carried (`Transport.paymentCarried(client)`); if they were banked or dropped since, it plans
  again with one more bank stop allowed, or goes round. A charter back to where the walk has already been
  (`Transport.landsNear(points, radius)`) is avoided. Walks work inside
  instances too: pass real world tiles. Inside an instance `getWorldLocation()` gives instance tiles;
  `Instances.toReal(client, point)` / `toScene(client, real)` / `playerLocation(client)` convert.
  `DesertHeat` sizes waterskins for desert time: `intervalSeconds(wornSlots)`, `waterskins(minutes, interval)`.
  Walks of a player below a `DangerArea`'s safe combat level path around it (e.g. the dark wizards
  south of Varrock, the Draynor jail guards, Lizardman Canyon, the Catacombs of Kourend) unless the
  walk starts or ends inside it. A run-past area (White Wolf Mountain) is crossed instead: the walk
  goes up with run off (`api.run.isHeldOff()`) until the energy covers running across, waits at its
  edge for it, then runs through. A player with fewer Hitpoints than its `getRunPastMinHitpoints()`
  (25 for White Wolf Mountain) goes round it, and when nothing leads round never crosses it
  (`DangerArea.neverCrossed`): the walk waits for a teleport on cooldown that leads round (a minigame
  teleport, `Transport.cooldownMinutesLeft(client)`; `api.walker.isWaitingForCooldown()` meanwhile) or finds no path. `api.walker.searchInputs()`
  closes those areas too, so trip costs priced from it agree with the walk.
- `api.equipment`, `api.skills`, `api.combat`, `api.prayers`, `api.spells`, `api.dialogue`,
  `api.lamps` (`use(skill)` once per tick: rubs an Antique lamp, picks the skill, confirms; `hasLamp()`),
  `api.slayer` (the Slayer task: `hasTask()`, `taskName()` (the game's, e.g. "Cows"), `remaining()`, `initialAmount()`, `task()` (the wiki's `SlayerTask`: monsters that count, `counts(name)`, Slayer/combat levels, quests, items, amount range, weight, `averageAmount()`, `assignable(client)`: the levels and quests met; `SlayerFinisher.byItem(item)` for a finishing item such as the ice cooler, `ready(ratio, scale, maxHp)` once the monster is low enough, `needed(kills)`), `isOnTask(npc)`, `points()`, `streak()`, `area()` (Konar's area; `Slayer.inArea(place, area)`); `getTask(SlayerMaster.TURAEL)` clicks Assignment on the master, then continue the dialogue; `SlayerMaster` (TURAEL, SPRIA, MAZCHNA, VANNAKA, CHAELDAR, KONAR, NIEVE, DURADEL, KRYSTILIA; not Mortimer) has the tile, NPC ids, quest, combat and Slayer levels, `canUse(client)` and `cannotUse(client)` (the reason)),
  `api.farming` (farming patches, `org.pureapps.api.farming`: `state(FarmPatch)` reads a `PatchState` (WEEDS, EMPTY, GROWING, READY, CHECK_HEALTH, GROWN, STUMP, DISEASED, DEAD) from the patch object's form; `rake`, `harvest`, `checkHealth`, `clear`, `cure`, `use(itemId, patch)` for seeds and compost, `payGardener(patch)` (answer "Yes."), `note(itemId)` at the Tool Leprechaun, `leprechaun(distance)` the nearest one (by id, `Farming.LEPRECHAUN_IDS`); one click a call; `FarmRunPlan` works out a run's stops and bank supplies; `CropXp.of(crop)` a crop's planting and harvest experience, growth minutes and `expectedYield(level)`, `CropXp.best(kind, level)` the fastest crop a level may plant),
  `api.shop` (`open(Shops.Shop)` / `owner(shop)` find the owner by NPC id, not name), `api.ge` (`openCollectionBox()` / `collectFromBox(toBank)`: collect finished offers at any bank's banker or booth), `api.trade`, `api.depositBox`, `api.tabs`, `api.run`, `api.camera`,
  `api.keyboard`, `api.teleports`, `api.fairyRings`, `api.stealth` (`follow(npc)` once a tick tails an NPC unseen), `api.herding` (`herd(npc, goal, finalDirection, "Prod")` once a tick drives an animal to a tile with a wielded cattleprod; `canPush(tile, goal, finalDirection)` and `distance(...)` pick which one), `api.sailing` (boats: `isOnBoat()`, `sailTo(tile, within)` once a tick until `ARRIVED` (`sailThrough` to pass a point at full speed; `followCourse(line)` once a tick sails a fixed line of points at full speed, steering 9 tiles ahead along it, until `ARRIVED` at its end, `followCourse(line, hazards)` also sidestepping the tiles in `hazards`, `followCourse(line, hazards, pass)` also passing within 2 tiles of each point in `pass`, `followCourse(line, hazards, pass, reach)` with how far off each such point a sidestep may go (default 2); `setCourseDelay(tiles)` asks for that much more sailing before a hazard no sidestep can round (a bulge in the line); `SeaRoute.course(SeaMap.get(), stops, clearance, bounds)` lays such a line clear of rock), `dock()`, `board()` (or `board(type)` with several boats: the gangplank's Board opens the boat selection), `disembark()`, `buyBoat(type, shipwright)` once a tick through the Boat Emporium, `fastestBoatSlot()` the owned boat that sails fastest, `depositAllToHold()` the cargo hold's Deposit-all, `boatNpc(ids...)` an NPC aboard another boat; `SeaIds` (api.sailing) the ids of things at sea: trial crates, rapids, lightning clouds, Ralph; `CourierTask.isCargo(itemId)` a courier crate; `Shipwreck` (api.data) wreck types, spots, stations and `bestHook`, `BoatPart.named(boat, name)` for facilities, deck objects through `interact(name, action)`), `api.login`, `api.breaks` (`breakFor(ms, reason)` logs out for that long and back in, breaks on or off, e.g. while crops grow),
  `api.config` and `api.activities` (trusted scripts only).
- Several actions in one game tick (tick manipulation: 3-tick mining or fishing, 1.5-tick teaks):
  `api.input.sameTick(step, step, ...)`. Each step is an ordinary API call returning a boolean; their
  clicks are collected, spaced like a practiced hand, and sent only when all of them fit before the
  tick ends. It returns false and sends nothing when a step fails, another action waits, or they
  don't fit (about 2 to 3 clicks on different spots, or 4 to 5 same-spot clicks or keys, fit in a
  tick); try again next tick. Use it with `setTickTiming(TickTiming.RHYTHM)`. `api.input.msLeftInTick()`
  gives the time left. Give each action as its own step, or chain them in one step with `&&`, so a
  failed call stops the rest: a block lambda (`() -> { a(); b(); }`) doesn't compile here, since its
  calls' results would be lost. Plain calls in a row (without `sameTick`) are spaced like a reacting hand, so
  the second often lands a tick later.
  ```java
  @Override public void onStart() { setTickTiming(TickTiming.RHYTHM); }
  @Override public void onLoop() {
      api.input.sameTick(
          () -> api.inventory.useOnItem("Guam leaf", "Swamp tar"),
          () -> api.objects.interact("Granite rock", "Mine"));
  }
  ```
- Run energy: `api.run.enableIfAbove(n)`, or keep a `new AutoRun("MyScript").range(20, 50)` field
  (`org.pureapps.api.AutoRun`) and call `autoRun.tick(api)` from `onLoop`: it turns run on at a
  random energy in the range, picked again each time run turns off.
- `api.activities` (`org.pureapps.api.builder`, trusted scripts only): the account builder's
  activities. An `Activity` serves `Goal`s (`Goal.level(Skill.FISHING, 35)`,
  `Goal.count("Tempoross", 20)`, `Goal.quest(Quest.RUNE_MYSTERIES)`, `Goal.item("Raw trout", 150)` to own
  items, counted with `goal.remaining(api)`, `Goal.food(1000)` / `Goal.rawFood(1000)` to own food healing that many
  Hitpoints in all, any kinds together, `Goal.tutorialIsland()` to finish Tutorial Island), `rate(goal)` returns a
  `Rating` (`Rating.of(xpPerHour, setupMinutes, detail)`, `Rating.unavailable(reason)`, or
  `Rating.needs(ratingOnceMet, Goal.level(Skill.PRAYER, 43), ...)` when only levels or quests are
  missing, which the builder may train first as sub-instructions), `options(goal)` can list more
  `Rating.needs(...)` ratings for a faster way the activity can also skip (e.g. food gathered first), and
  `start`/`tick`/`stop`/`isRunning`/`canInterrupt` run it; `prepareInterrupt()` is called every
  tick while the builder wants to stop it, so it can wind down first (e.g. take traps in). `skills()` names the skills its work trains or
  needs; on a free world the builder never offers an activity using a members-only skill
  (`org.pureapps.api.data.MembersSkills`: Agility, Herblore, Thieving, Fletching, Slayer, Hunter,
  Construction, Farming, Sailing), whatever its place's own members flag says. Attach what a rating would do with
  `rating.with(setup)` (any class implementing `org.pureapps.api.builder.Setup`, often an enum of
  spots): the builder calls `start(goal, chosenRating)`, so read `chosen.setup(MySpot.class)` there
  instead of picking again (`start(goal)` alone is the fallback). Override `progress()` to return a
  number that changes as an activity without xp gets somewhere (e.g. a quest's varp), or the
  builder stops it as stuck after its Stall Minutes. Override `startsAtBank(goal)` to start with the bank left open after that deposit (an activity that withdraws first). Override `keepItems(goal)` to name the items
  (`*` wildcards) the activity uses: whenever a bank is open the builder deposits every other
  inventory item (null, the default, leaves the inventory alone). `upgrades(goal)` can list
  `Upgrade.of(itemId, name, ratingWithIt)` (optionally `.shop(npc, tile, price)`, `.amount(n)` for supplies such
  as food, which arrive noted from the GE, `.perWorld(n)` to buy at most n per world from the shop and hop for the rest, since each one bought raises its price): a better tool or stock of supplies the builder buys first (GE, or shops for ironmen) when the time saved is worth the coins.
  An activity that fights with the player's melee gear returns true from `fights(goal)` and rates
  itself with a piece worn in `rateWithGear(goal, slot, itemId)` (shorter fights, less food): the
  builder then weighs buying better weapons and armour (`GearCandidates`) for it like any upgrade,
  counting what each piece saves every later instruction that fights. A quest script lists every
  fight left in the whole quest in `questFoes(ctx, progress)` (default: `foes`).
  `Brutus` (The Ides of Milk's bull, and the boss in the Lumbridge cow field after it): `Brutus.foe()` for the
  combat model, `isSpecialCue(text)`/`isSlam(text)` for his `*snorts*` (slam) and `*growls*` (charge), and
  `dodgeTile(npc, playerTile, slam)` for the tile to step to; `START_GATES` (Release) and `EXIT_GATES` at `GATE`.
  `Bryophyta` (the moss giantess behind the gate at `GATE` in the Varrock Sewers): `Bryophyta.foe()` for the
  combat model, `is(npc)`/`isGrowthling(npc)`, `finishesGrowthling(itemName)` (an axe or secateurs; she is
  immune while growthlings live), `inLair(realTile)`, and the ids `GATE_ID`, `EXIT_ID`, `AXE_LOGS_ID`,
  `CHEST_ID` and `MOSSY_KEY`.
  `rating.also(Skill.PRAYER, xpPerHour)` lists experience the activity also gives another skill on the way;
  the builder credits it against later level instructions in that skill (`LaterGoals.minutesSaved`), and
  `variants(goal)` can list slower ratings of the same activity with more side-gains (each with its own
  setup), e.g. combat that also buries the bones. `Haul.worthTaking(coinValue, ticks)` says whether a
  drop is worth the time to pick up. Register one with
  `api.activities.register(activity)` in `onStart` and unregister it in `onStop`; PureBuilder
  then picks it when it reaches the goal sooner than the others.
  Shared helpers for ratings: `Travel.minutes(from, to)` (walk minutes, underground counted from
  the surface, capped), `Travel.nearestBank(tile, members)`, `Travel.bankTrip(spot, members)`,
  `Travel.bankOnTheWay(from, to, members, maxDetour, usable)` (a bank passed on a walk);
  `CombatTraining.combatStyleFor(skill)` and `CombatTraining.styleFor(skill, weaponStyle)` (the
  attack style that trains a skill); `food.suits(maxHitpoints)` (heals at most half);
  `Cooking.success(cookingLevel, level, stopBurn)`.
  `TrainingNpc.values()` lists the training spots: the hand-tuned constants (`TrainingNpc.COWS`), then about 1000
  generated from the wiki (`training.tsv`, members spots too, `isMembers()`, `getQuest()`, Slayer monsters with
  `getSlayerLevel()`/`isTaskOnly()` and `slayerRequirement(slayerLevel, api.slayer.task())`); `valueOf(name())` finds one again.
  `CombatTraining.estimate(fighter, TrainingNpc.COWS, foodHeal, members)` estimates combat xp per hour,
  hit chance and food per hour on a training monster (`CombatTraining.fighter(api, itemManager, skill, loadout)`), with the wiki's
  hit formulas (`hitChance(attackRoll, defenceRoll)`, `averageHit(maxHit)`; each monster attacks with its own
  `TrainingNpc.getAttackType()`/`getAttackBonus()`, so armour cuts the food it needs);
  `burying(estimate, xpPerBone)` is the same spot while burying each kill's bones (`Bones`, `TrainingNpc.getDropBones()`), and
  `foodFor(estimate, xp)` is the food a goal eats and `xpPerHourWithFood(estimate, xp, owned, fallbackXpPerHour)` the rate once it runs out.
  `lootAndCook(lootEstimate, lootFedEstimate, fedEstimate, xp, owned, load, tripMinutes, meatCookSuccess(cooking))` rates fighting a monster
  whose raw drop cooks into food (`TrainingNpc.getDropFood()`: chickens, cows) until the food covers the rest at a spot that needs it,
  eating the cooked drops there (`lootFedEstimate`, the same monster with the drop's heal; `isEating()`) when that beats resting.
- `api.combat`: `attackStyles()` (the `AttackStyle` of each combat tab button for the wielded
  weapon), `setAttackStyle(AttackStyle.AGGRESSIVE)`, `setAutocast(CombatSpell.FIRE_STRIKE, false)` (`CombatSpell.maxHit(magicLevel)`: a wind, water or earth spell hits as hard as its tier's highest spell the level unlocks, e.g. Wind Strike 8 from Magic 13),
  `combatStyle()` (`CombatStyle` MELEE, RANGED or MAGIC), `eatIfBelow`, `enableSpec`,
  `setAutoRetaliate`, `isCombatGear(itemId)` (equipment with any combat bonus), `canWield(itemId)` (the wield requirements met, from `Weapons`). For a whole setup, `loadout(CombatStyle.RANGED, AttackStyle.RAPID, 200, true)`
  picks a `CombatLoadout` from the inventory, worn items and cached bank (the melee weapon dealing the most damage per tick with the attack style's own attack types, `WeaponTypes.attackTypes(weaponType, style)`, so a spear, which has no Aggressive button, is never picked for Aggressive; pass a target's Defence level and defence bonuses as two more arguments to pick against it, or a `Foe` as the fifth argument (a flinched `Foe` picks the weapon by damage per swing), and a map of item id to quantity after them to pick as if those were owned too; ammo it
  fires, or the strongest spell the runes pay for plus a staff; falls back to melee; melee also
  wears the best owned `MeleeArmour` the Defence level allows, `getArmour()`); withdraw its
  `getSupplies()`, then call `attack(npc, loadout)` each time the player isn't fighting (one click
  per call: wield, wear armour and ammo, set autocast or attack style, then attack or cast).
  `attackRange(loadout)` gives the tiles a loadout attacks from (10 for spells, the bow's range,
  1 for melee). `Safespots.best(TrainingNpc, range)` gives a training spot's safespot (a tile its melee
  monsters can't reach, with `coverage(range)` of its spawn area attackable from there), and
  `Safespots.holdsAgainst(client, tile, npc, range)` checks one monster against it in the loaded scene.
  `Shops` has every shop (owners, tile, stock, `buys(item)`, `sellPrice(value, held, normal)`, `sellableAbove(held, normal, minPercent, max)` (how many to sell before the price falls below a % of the normal-stock price) and `buyPrice`/`buyCost(value, held, normal, amount)` (each one bought raises the next one's price) from the wiki's
  formula; `Shops.nearest(Shops.buying(item, members), here)`; that skips shops with entry requirements,
  `Shops.buying(item, members, client)` keeps those the player can enter, `getRequirements()` lists them). `Drops.forMonster(name, combatLevel)` has the wiki drop
  table of any monster, the version of that level (`chance(members)`, `averageQuantity()`, value); `LootIncome.estimate(...)` rates the coins per hour
  of selling them. `MeleeArmour` lists free-to-play helms, bodies, legs and shields by tier (`forSlot(slot)`,
  `canWear(defence, questDone)`, `getShop()` for the shopkeeper and tile, `getPrice()`).
  `MoneyMaker` lists free-to-play money making methods (inputs and outputs per action, the wiki's
  actions per hour, GE buy limits; trusted scripts can rate one with `MoneyMaking.estimate(maker,
  ItemPrices::price, coins, remaining)`).
  `CombatPrayer` lists the free-to-play combat prayers (level, stat multiplier, drain;
  `best(stat, level)`, `ticksPerPoint(prayers, prayerBonus)`, `getPrayer()` for `api.prayers.activate`), and
  `Altars.nearest(tile, members)` the nearest altar a bot may pray at (`getTile()`, `getLocation()`).
  `Facilities` lists every skilling facility in the map from the game cache (`Kind`: `COOK`,
  `FURNACE`, `ANVIL`, `PRAYER_ALTAR`, `RUNE_ALTAR`, `SPINNING_WHEEL`, `LOOM`, `POTTERY_WHEEL`,
  `POTTERY_OVEN`, `WATER`): `Facilities.nearest(Kind.FURNACE, tile, members, null)` (or a filter such
  as `Facility::isRange`), `usable(kind, members, filter)`; each has `getTile()`, `getObjectId()`, `getName()`.
  `TreeSpots` lists every Woodcutting tree type (`types()`, `type("Yew tree")`: `getLevel()`, `getXp()`,
  `getLogs()`, `isMembers()`) and every spot where its trees grow, from the game cache:
  `TreeSpots.nearest("Willow tree", tile, members, s -> s.getTrees() >= 4)`,
  `usable(typeName, members, woodcuttingLevel, filter)`; each spot has `getTile()` (its middle tree),
  `getRadius()`, `contains(tile)`, `getTrees()`, `getObjectIds()` and `getOption()` (the chop option:
  "Chop down", "Chop", "Chop-down", "Cut down" or "Cut"), `getQuests()` and `getSkills()` (what the walk
  there needs), `getBlocked()` (no route, or no axes allowed). `TreeSpots.unmet(api, spot)` gives why the
  player can't chop there (quest, level, item, members), or null; `TreeSpots.unmetAccess(api, spot)`
  the same without the tree's own Woodcutting level (for a spot to use once the level is trained).
- `api.mistakes`: the occasional human mistake in place of a click (`MistakeType`: `HESITATE`
  skips it, `MISCLICK_NEAR` walks beside the target, `DOUBLE_CLICK`, `WRONG_NEIGHBOUR`,
  `BANK_MISQUANTITY` withdraws 1). Off unless the user turns it on in the PureApi plugin, or the
  script calls `api.mistakes.configure(new Mistakes.Settings(0.03, EnumSet.of(MistakeType.HESITATE), 20))`
  (reset when the script stops). Wrap actions that must not fail in
  `api.mistakes.suppress(() -> api.inventory.interact("Shark", "Eat"))`. Any `interact` can
  return false or do something else, so check the game next tick; never assume a click landed.
- Every click and key press goes through one input dispatcher, which spaces them like a hand
  (the cursor's travel time plus a press, never under 180 ms between clicks on different spots).
  An `interact` that returns true may send its click up to a few hundred ms later, after the last
  one, and a walk click still waiting is dropped when an action comes. Eating, drinking and
  prayers go before other clicks. So call one action per tick and check its effect on a later
  tick; there is no need to space clicks yourself.
- `api.states`: `priorities(name)` builds a priority selector (`.rule(name, condition, action)`
  in priority order, then `.register()`); `build(name)` builds a state machine. Both are ticked
  every game tick. Stop them in `onStop` with `api.states.stop(name)`. `api.states.runningPlugins()` lists the Pure plugins running now (machine names up to their first `:`). `api.launcherLog.log("MyScript", text)` adds a line to the account's PureLauncher history; keep it to decisions worth reading later. A helper that only assists manual play can call `api.states.setAssist(name, () -> !autoOn)`: while that holds, idle mouse and camera moves stay off.
- `api.quests`: plays a quest written as a `QuestScript` (`org.pureapps.api.quests`):
  `quest()` names RuneLite's `Quest` (a miniquest RuneLite's enum leaves out returns null and
  overrides `id()` with a `QuestId`, e.g. `QuestId.NATURAL_HISTORY_QUIZ` or `QuestId.STRONGHOLD_OF_SECURITY`; read a quest's state with
  `state(client)` or `QuestId.of(quest).getState(client)`, never RuneLite's `Quest.getState`: Priest in Peril is
  FINISHED there only once Drezel has blessed the player for Morytania, varp 302 at 61),
  `progress(client)` reads the quest's varp, `finalProgress()` gives its value once finished (for progress bars), `step(ctx, progress)` returns the next step (build
  them with `QuestSteps.talk`, `talkFrom` (an NPC answered from a set tile, e.g. inside a locked cell), `interactObject`, `useOnObject`, `pickUp`, `buy`, `dig`, `custom`, ...;
  `pickBush(name, tile, done)` for berry bushes, which keep Pick-from while empty; `waitFor(describe, done)`
  for a step that only waits, e.g. a fire burning down, during which the runner fetches other items),
  `afterFinish(ctx)` returns a step to run once the quest is finished (open a reward crate, drop a
  book), or null when nothing is left; `QuestSteps.bankEverything(name)` banks everything carried and
  worn before a Wilderness trip, `QuestSteps.bankStripping(name, keepIds)` banks all but `keepIds`, worn items too (`bankStripping(name, keepIds, carry)` also withdraws `carry`) (override `carriesOnlyOwnItems(ctx, progress)` for that stage so bank visits don't fetch later stages' items back), `QuestSteps.makeRoom(ctx, slots)` drops junk (or the weakest food)
  until that many slots are free (for an object or NPC that hands over several items),
  untradeable items the account held before the quest started (`ctx.heldBeforeStart(id)`) are banked
  like junk, not kept as quest items,
  NPC, object and ground item steps stop the walk and click once their target is reachable near the step's tile,
  a step implementing `QuestSteps.SelfPaced` is ticked even while the player walks or animates (for
  timed puzzles that click every tick; it must pace its own clicks),
  a step implementing `QuestSteps.IgnoresAttackers` deals with attackers itself: the runner's escape, rest and
  recover rules stay out while it runs (it must leave danger by itself, e.g. grab an item past a guard and walk out),
  a step implementing `QuestSteps.WalkInterrupt` is ticked during a walk while `interruptsWalk(ctx)`
  is true (e.g. a monster to attack showed up; the step cancels the walk with `api.walker.cancel()`),
  `items(ctx, progress)` lists `ItemRequirement`s, which the runner takes from the bank or gets
  through their sources (`.gather(...)`, or `.gather(next, usable)` for a source that runs out such as a quest crate, `.spawns(ItemSpawn.f2p(x, y, plane), ItemSpawn.members(...))` to pick it up from the nearest ground spawn the world allows, `.shop(npc, tile, price)`, `.fromShops()` for every `shops.tsv` shop that sells it and the player may use, looked up each time (picked by the walk, shops the walker can't reach last; prefer it to naming a shop), `.ge()`); mark an item the
  quest hands out with `.fromQuest()` so the runner leaves it (and items gathered with it) for the
  quest's steps, mark an item that is only nice to have with `.ifBanked()` (withdrawn when the
  bank has it, e.g. toll coins),
  `combatSpell(ctx, progress)` and `combatStyle(ctx, progress)` fight a stage with a spell or a combat style
  over the options' (e.g. `CombatStyle.RANGED` to shoot a monster from a safespot: on Rapid, a shortbow and iron
  arrows assumed when none are owned, so the quest's items buy the loadout's arrows), `rangedFoes(ctx, progress)`
  lists the foes as shot from a safespot so the builder weighs that Ranged level (`ctx.rangedLevelToWin(foes)`)
  against melee training, and
  `dialogueOptions()` lists the options to pick. `onMessage(ctx, message)` sees each game message
  and dialogue screen, for steps the game keeps no var for (it is lost on restart). `transports()`
  returns a `Predicate<Transport>` for transports the quest's walks may use even when the walker
  plugin turns their kind off (e.g. a ship the quest must sail on). Start it on the client thread with
  `api.quests.start(quest, QuestOptions.defaults(), onStop)`; stop it with `api.quests.stop()`.
  `QuestOptions.builder().tickDelayMin(0).tickDelayMax(2)` adds a random extra wait after each
  action (every `ctx.waitTicks(n)`). The runner turns run on by itself once energy reaches a
  random level from `runEnergyMin` to `runEnergyMax` (20-50); `.autoRun(false)` turns that off.
  `.buryRemains(true)` picks up the bones and demonic ashes the quest's fights drop nearby and
  buries or scatters them between fights. `.allowWilderness(false)` never uses item spawns in the
  Wilderness (`ItemSpawn.wilderness()`); the item comes from its other sources.
  To play several in order, pass `new QuestChain(List.of(questA, questB), continueOnFailure)`
  instead; finished quests are skipped and `chain.getFailures()` lists the ones that failed.
  `chain.stateOf(i)` gives each quest's `QuestChain.Entry` (QUEUED, PLAYING, DONE, SKIPPED, FAILED).
  A quest that fights lists its monsters in `foes(ctx, progress)` as `Foe`s with their wiki stats
  (`Foe.of(name, hitpoints, attack, defence, magic).defence(...).attacks(type, bonus, maxHit, speed)`,
  plus `.flinched(share)` for a monster fought by flinching from a safespot, where only that share
  of the damage lands); while `fights(ctx, progress)` holds the runner works out the food those
  fights need from the combat formulas (`ctx.healToBring()`, `ctx.foodSupplies()`), fetches it, eats
  it in fights at `ctx.eatAt()`, and fails the run before the fight when the food owned is short
  (only the best 18 pieces count, as no more are brought). At bank visits the
  runner deposits every tradeable item no requirement lists; `keepItems(ctx, progress)` names more
  items to keep. `wornGear(ctx, progress)` maps equipment slots to items the quest needs worn (an
  anti-dragon shield): the combat loadout wears them there instead of its own pick, so attacking
  never swaps them off.
  `needs(ctx, progress)` lists what the quest can't get itself as account builder `Goal`s (skill
  levels such as `Goal.level(Skill.SMITHING, 34)`, items such as `Goal.item("Coins", 12000)`); the
  builder trains or gathers the unmet ones before starting the quest. `cannotStart(ctx, progress)`
  gives a reason no goal fixes (e.g. too few quest points), or null. A members' quest overrides
  `members()` to return true; `blocked(ctx, progress)` then also refuses it on a free world. A quest
  another quest needs is a need too: `Goal.quest(Quest.X_MARKS_THE_SPOT)`. When the game answers "You
  do not meet all of the requirements to start" the run fails at once.
- `api.graves`: gets items back after a death. `needsRecovery()` is true after a death (or while a
  grave is up, or a death's items were never collected); call `tick()` each tick then, with nothing
  else running: it walks to the grave and loots it, or once it ran out collects the items from Death
  in Death's Office (Lumbridge graveyard or Edgeville entrance) and leaves through the portal.
- `api.invokeLater(runnable)` runs code on the client thread from another thread.
- `api.waits.waitUntil(condition, timeoutMs)` blocks: only use it off the client thread, which
  only trusted scripts can start.

Queries are fluent filters: `api.npcs.search().withId(NpcID.COW).nearestReachable()` returns an
`Optional`. Find NPCs, objects and items by id (`withId`, RuneLite's gameval `NpcID`/`ObjectID`/`ItemID`),
not by name: names are shared by different things (three different "Outlaw"s) and change. Item names
are only for wildcard matching (`"*port reward bag*"`). For a multiloc
object, `ObjectCompositions.is(id, ids...)` checks its forms and `showsAs(id, ids...)` the form it shows now. `nearest()` is straight-line distance and ignores walls; `nearestReachable()` and
`reachable()` (NPCs, players, objects, ground items) only find things the player can walk to,
except that an NPC, player or object query's `nearestReachable()` falls back to the nearest one on
the player's floor when none can be reached (e.g. behind a closed gate): check
`Reachability.canReach(target)` and walk to it with `api.walker` (which opens doors) instead of
clicking it. An item on a table or other solid tile (`Reachability.isBlocked(tile)`) is only taken
from a side tile with no wall between (`Reachability.openSides(tile)`): the game's Take click won't walk
around a wall to one, so walk there first. The same holds for an object beside the player across a wall (`Reachability.wallBetween(a, b)`, side-by-side tiles): walk to one of its `openSides` first. The facades' `interact(name, ...)` methods already use `nearestReachable()`. An NPC's
`nearestReachable()` and `Reachability.canReach(npc)` also count one across a counter, bars or a
fence (to talk to a shopkeeper); a melee attack can't reach over those, so pick a monster to fight
with `api.npcs.search().withName("Cow").alive().notFoughtByOthers().nearestWalkable()` and check
`Reachability.canWalkNextTo(target)` before attacking (else walk to it, opening the pen's gate).
`notFoughtByOthers()` skips ones another player is fighting (it targets them, they target it, or it
shows a health bar from someone else's hit).

## Conventions

- Prefer names and `net.runelite.api.gameval` constants (`ItemID`, `NpcID`, `ObjectID`,
  `VarbitID`) over magic numbers.
- Write the main loop as "look at the game, do one thing, return". Don't send the same action
  again every tick while the player is still moving or animating from the last one.
- Keep helper classes in their own files in this folder; they are all compiled together.

## Working with the user

- You can't run the game. The user tests the script in the client and tells you what happened.
  Ask them to paste the Scripter output (compile errors, the script's `log` lines, and the stack
  trace when the script stopped) instead of guessing.
- With "Hot Reload" on, every file you save recompiles and restarts the script, so finish a
  change before saving files that depend on each other, and say when it is ready to test.
- The user may prompt you from the Scripter editor's AI chat instead of a terminal. Each prompt
  then ends with an "Editor context" block: the open file, the cursor line, the selected text
  and the current compile problems. "This" or "here" in the prompt usually means the selection or
  the open file. Hot reload waits until your turn ends, and in review mode the user sees a diff of
  each file you changed and may revert it, so keep changes to what was asked.
- Add `log` lines at decisions (what the script saw and what it chose) so the output explains a
  failure.
- Don't add build files, a `src/` layout or tests; the Scripter compiles this folder as it is.
- `CLAUDE.md` in this folder only imports this file. Edit this file, not that one, if notes
  should change; an edited `AGENTS.md` is no longer updated by the Scripter.
