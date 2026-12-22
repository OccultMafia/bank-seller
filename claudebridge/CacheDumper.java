package claudebridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import net.runelite.api.Client;
import net.runelite.api.ItemComposition;
import net.runelite.api.NPCComposition;
import net.runelite.api.ObjectComposition;

/**
 * Dumps item, NPC and object definitions to TSV files, PER_TICK ids per tick on the client
 * thread; files are written on the I/O executor. A kind ends after GAP ids in a row with no
 * definition, or at MAX_ID.
 */
final class CacheDumper {
    static final int PER_TICK = 2000;
    static final int GAP = 10000;
    static final int MAX_ID = 200000;

    enum Kind {
        ITEMS("id\tname\tactions\tmembers\tnoted\tplaceholder"),
        NPCS("id\tname\tactions\tcombat\tsize"),
        OBJECTS("id\tname\tactions\tsize");

        final String header;

        Kind(String header) {
            this.header = header;
        }

        String file() {
            return name().toLowerCase(Locale.ROOT) + ".tsv";
        }
    }

    private final Client client;
    private final Path dir;
    private final Executor io;
    private final Consumer<String> say;
    private final Map<String, Object> counts = new LinkedHashMap<>();
    private volatile boolean wantStart;
    private boolean running;
    private Kind kind;
    private int id;
    private int gap;
    private int rows;
    private StringBuilder buf;

    CacheDumper(Client client, Path dir, Executor io, Consumer<String> say) {
        this.client = client;
        this.dir = dir;
        this.io = io;
        this.say = say;
    }

    boolean running() {
        return running;
    }

    String progress() {
        return running ? kind.name().toLowerCase(Locale.ROOT) + " id " + id : "idle";
    }

    /** Client thread. */
    void start() {
        if (running) return;
        running = true;
        counts.clear();
        kind = Kind.ITEMS;
        begin();
        say.accept("cache dump started");
    }

    /** Client thread: starts a dump on a later tick when meta.json is missing or from another revision. */
    void startIfStale() {
        int rev = client.getRevision();
        io.execute(() -> {
            try {
                Path meta = dir.resolve("meta.json");
                if (!Files.isRegularFile(meta)) {
                    wantStart = true;
                    return;
                }
                Object m = Json.parse(new String(Files.readAllBytes(meta), StandardCharsets.UTF_8));
                Object r = m instanceof Map ? ((Map<?, ?>) m).get("revision") : null;
                if (!(r instanceof Number) || ((Number) r).intValue() != rev) wantStart = true;
            } catch (IOException | IllegalArgumentException e) {
                wantStart = true;
            }
        });
    }

    void cancel() {
        running = false;
    }

    /** Client thread, once per tick. */
    void tick() {
        if (wantStart) {
            wantStart = false;
            start();
        }
        if (!running) return;
        for (int n = 0; n < PER_TICK; n++) {
            String row = row(kind, id);
            if (row != null) {
                buf.append(row).append('\n');
                rows++;
                gap = 0;
            } else {
                gap++;
            }
            id++;
            if (gap >= GAP || id >= MAX_ID) {
                finishKind();
                return;
            }
        }
    }

    private void begin() {
        id = 0;
        gap = 0;
        rows = 0;
        buf = new StringBuilder(kind.header).append('\n');
    }

    private void finishKind() {
        String text = buf.toString();
        Path f = dir.resolve(kind.file());
        io.execute(() -> write(f, text));
        counts.put(kind.name().toLowerCase(Locale.ROOT), rows);
        if (kind.ordinal() + 1 < Kind.values().length) {
            kind = Kind.values()[kind.ordinal() + 1];
            begin();
            return;
        }
        running = false;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("revision", client.getRevision());
        meta.put("time", LocalDateTime.now().toString());
        meta.put("counts", new LinkedHashMap<>(counts));
        String json = Json.write(meta);
        io.execute(() -> write(dir.resolve("meta.json"), json));
        say.accept("cache dump done: " + counts);
    }

    private void write(Path f, String text) {
        try {
            ClaudeBridge.writeAtomic(f, text);
        } catch (IOException e) {
            say.accept("cache write failed " + f + ": " + e);
        }
    }

    private String row(Kind k, int i) {
        try {
            switch (k) {
                case ITEMS: {
                    ItemComposition d = client.getItemDefinition(i);
                    if (d == null || empty(d.getName(), d.getInventoryActions())) return null;
                    return i + "\t" + clean(d.getName()) + "\t" + join(d.getInventoryActions()) + "\t" + d.isMembers()
                            + "\t" + (d.getNote() != -1) + "\t" + (d.getPlaceholderTemplateId() != -1);
                }
                case NPCS: {
                    NPCComposition d = client.getNpcDefinition(i);
                    if (d == null || empty(d.getName(), d.getActions())) return null;
                    return i + "\t" + clean(d.getName()) + "\t" + join(d.getActions()) + "\t" + d.getCombatLevel()
                            + "\t" + d.getSize();
                }
                default: {
                    ObjectComposition d = client.getObjectDefinition(i);
                    if (d == null || empty(d.getName(), d.getActions())) return null;
                    return i + "\t" + clean(d.getName()) + "\t" + join(d.getActions()) + "\t" + d.getSizeX() + "x" + d.getSizeY();
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean empty(String name, String[] actions) {
        boolean noName = name == null || name.isEmpty() || name.equals("null");
        return noName && join(actions).isEmpty();
    }

    private static String join(String[] a) {
        if (a == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String s : a) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(clean(s));
        }
        return sb.toString();
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
