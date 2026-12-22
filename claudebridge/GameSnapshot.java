package claudebridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.runelite.api.Client;
import net.runelite.api.GameObject;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.Tile;
import net.runelite.api.TileItem;
import net.runelite.api.TileObject;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.widgets.Widget;

/** Compact maps of the game state. Client thread only. Every entity is read in its own try. */
final class GameSnapshot {
    static final int SCENE_NPCS = 25;
    static final int SCENE_OBJECTS = 25;
    static final int SCENE_GROUND = 10;

    private final Client client;
    private volatile Supplier<Map<String, Object>> dialogue;

    GameSnapshot(Client client) {
        this.client = client;
    }

    void dialogue(Supplier<Map<String, Object>> d) {
        dialogue = d;
    }

    /** State plus the default scene (incidents). */
    Map<String, Object> full() {
        Map<String, Object> m = state();
        m.put("scene", scene(null, "all", 104, 0));
        return m;
    }

    /** Dialogue, player, inventory and equipment. */
    Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dialogue", dialogue());
        m.put("player", player());
        m.put("inventory", items(InventoryID.INV));
        m.put("equipment", items(InventoryID.WORN));
        return m;
    }

    private Object dialogue() {
        Supplier<Map<String, Object>> d = dialogue;
        if (d == null) return null;
        try {
            return d.get();
        } catch (RuntimeException e) {
            return "error: " + e;
        }
    }

    Map<String, Object> player() {
        Player p = client.getLocalPlayer();
        if (p == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tile", tile(real(p.getLocalLocation(), p.getWorldLocation())));
        m.put("instance", client.getTopLevelWorldView().isInstance());
        m.put("runEnergy", client.getEnergy() / 100);
        m.put("hitpoints", client.getBoostedSkillLevel(Skill.HITPOINTS));
        m.put("animating", p.getAnimation() != -1);
        m.put("moving", p.getPoseAnimation() != p.getIdlePoseAnimation());
        m.put("interacting", p.getInteracting() == null ? null : p.getInteracting().getName());
        return m;
    }

    List<Object> items(int containerId) {
        List<Object> out = new ArrayList<>();
        ItemContainer c = client.getItemContainer(containerId);
        if (c == null) return out;
        for (Item it : c.getItems()) {
            if (it == null || it.getId() <= 0) continue;
            List<Object> row = new ArrayList<>();
            row.add(itemName(it.getId()));
            row.add(it.getId());
            row.add(it.getQuantity());
            out.add(row);
        }
        return out;
    }

    /**
     * Nearest NPCs, objects and ground items within radius tiles. name: case-insensitive
     * substring or null; kind: npc, object, ground or all; limit 0 uses the default caps.
     */
    Map<String, Object> scene(String name, String kind, int radius, int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        Player p = client.getLocalPlayer();
        if (p == null) {
            out.put("error", "not logged in");
            return out;
        }
        WorldView wv = client.getTopLevelWorldView();
        WorldPoint me = p.getWorldLocation();
        String needle = name == null || name.isEmpty() ? null : name.toLowerCase(Locale.ROOT);
        String k = kind == null || kind.isEmpty() ? "all" : kind.toLowerCase(Locale.ROOT);
        if (k.equals("all") || k.equals("npc")) {
            out.put("npcs", nearest(npcs(wv, me, needle, radius), limit > 0 ? limit : SCENE_NPCS));
        }
        if (k.equals("all") || k.equals("object") || k.equals("ground")) {
            List<Row> objects = new ArrayList<>();
            List<Row> ground = new ArrayList<>();
            sceneTiles(wv, me, needle, radius, k.equals("ground") ? null : objects, k.equals("object") ? null : ground);
            if (!k.equals("ground")) out.put("objects", nearest(objects, limit > 0 ? limit : SCENE_OBJECTS));
            if (!k.equals("object")) out.put("ground", nearest(ground, limit > 0 ? limit : SCENE_GROUND));
        }
        return out;
    }

    Map<String, Object> widget(int group, int child) {
        Map<String, Object> m = new LinkedHashMap<>();
        Widget w = client.getWidget(group, child);
        m.put("exists", w != null);
        if (w == null) return m;
        m.put("hidden", w.isHidden());
        m.put("text", w.getText());
        m.put("name", w.getName());
        m.put("actions", actions(w.getActions()));
        return m;
    }

    // ------------------------------------------------------------------ scene

    private static final class Row {
        final int dist;
        final Map<String, Object> m;

        Row(int dist, Map<String, Object> m) {
            this.dist = dist;
            this.m = m;
        }
    }

    private List<Row> npcs(WorldView wv, WorldPoint me, String needle, int radius) {
        List<Row> rows = new ArrayList<>();
        wv.npcs().stream().forEach(n -> {
            try {
                NPCComposition c = n.getTransformedComposition();
                if (c == null) c = n.getComposition();
                String nm = c != null ? c.getName() : n.getName();
                if (!matches(nm, needle)) return;
                int d = me.distanceTo(n.getWorldLocation());
                if (d > radius) return;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", n.getId());
                m.put("name", nm);
                m.put("actions", c == null ? Collections.emptyList() : actions(c.getActions()));
                m.put("tile", tile(real(n.getLocalLocation(), n.getWorldLocation())));
                m.put("distance", d);
                rows.add(new Row(d, m));
            } catch (RuntimeException ignored) {
                // skip this NPC
            }
        });
        return rows;
    }

    private void sceneTiles(WorldView wv, WorldPoint me, String needle, int radius, List<Row> objects, List<Row> ground) {
        Tile[][][] tiles = wv.getScene().getTiles();
        int plane = wv.getPlane();
        if (tiles == null || plane < 0 || plane >= tiles.length) return;
        Set<Long> seen = new HashSet<>();
        for (Tile[] col : tiles[plane]) {
            if (col == null) continue;
            for (Tile t : col) {
                if (t == null) continue;
                try {
                    WorldPoint tw = t.getWorldLocation();
                    int d = me.distanceTo(tw);
                    if (d > radius) continue;
                    if (objects != null) {
                        GameObject[] gos = t.getGameObjects();
                        if (gos != null) for (GameObject go : gos) object(go, me, needle, seen, objects);
                        object(t.getWallObject(), me, needle, seen, objects);
                        object(t.getDecorativeObject(), me, needle, seen, objects);
                        object(t.getGroundObject(), me, needle, seen, objects);
                    }
                    if (ground != null && t.getGroundItems() != null) {
                        for (TileItem ti : t.getGroundItems()) {
                            String nm = itemName(ti.getId());
                            if (!matches(nm, needle)) continue;
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("id", ti.getId());
                            m.put("name", nm);
                            m.put("quantity", ti.getQuantity());
                            m.put("tile", tile(real(t.getLocalLocation(), tw)));
                            m.put("distance", d);
                            ground.add(new Row(d, m));
                        }
                    }
                } catch (RuntimeException ignored) {
                    // skip this tile
                }
            }
        }
    }

    private void object(TileObject o, WorldPoint me, String needle, Set<Long> seen, List<Row> out) {
        if (o == null) return;
        try {
            if (!seen.add(o.getHash())) return;
            ObjectComposition def = client.getObjectDefinition(o.getId());
            if (def == null) return;
            if (def.getImpostorIds() != null) {
                ObjectComposition imp = def.getImpostor();
                if (imp != null) def = imp;
            }
            String nm = def.getName();
            if (nm == null || nm.isEmpty() || nm.equals("null")) return;
            if (!matches(nm, needle)) return;
            int d = me.distanceTo(o.getWorldLocation());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", o.getId());
            m.put("name", nm);
            m.put("actions", actions(def.getActions()));
            m.put("tile", tile(real(o.getLocalLocation(), o.getWorldLocation())));
            m.put("distance", d);
            out.add(new Row(d, m));
        } catch (RuntimeException ignored) {
            // skip this object
        }
    }

    private static List<Object> nearest(List<Row> rows, int cap) {
        rows.sort(Comparator.comparingInt(r -> r.dist));
        List<Object> out = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < cap; i++) out.add(rows.get(i).m);
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private WorldPoint real(LocalPoint lp, WorldPoint wp) {
        if (lp != null && client.getTopLevelWorldView().isInstance()) {
            WorldPoint r = WorldPoint.fromLocalInstance(client, lp);
            if (r != null) return r;
        }
        return wp;
    }

    private String itemName(int id) {
        try {
            ItemComposition d = client.getItemDefinition(id);
            return d == null ? null : d.getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean matches(String name, String needle) {
        return needle == null || (name != null && name.toLowerCase(Locale.ROOT).contains(needle));
    }

    static List<Object> tile(WorldPoint w) {
        if (w == null) return null;
        List<Object> l = new ArrayList<>();
        l.add(w.getX());
        l.add(w.getY());
        l.add(w.getPlane());
        return l;
    }

    static List<Object> actions(String[] a) {
        List<Object> out = new ArrayList<>();
        if (a == null) return out;
        for (String s : a) if (s != null && !s.isEmpty()) out.add(s);
        return out;
    }
}
