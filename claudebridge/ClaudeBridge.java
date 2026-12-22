package claudebridge;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.runelite.api.Client;

/**
 * Lets a Claude Code session watch a script: incident files when something goes wrong, live
 * queries answered on the client thread, and a shared index of the game cache. Create it in
 * onStart, call tick() once per onLoop, close() in onStop. The script must be Trusted.
 * Data: ~/.runelite/pureapi/claude-bridge/data/&lt;script&gt;/ and data/cache/.
 */
public final class ClaudeBridge {
    public static final String VERSION = "0.1.0";
    static final int LOG_LINES = 30;
    static final int THROTTLE_TICKS = 100;
    static final long REQUEST_MAX_AGE_MS = 30_000;

    private final String script;
    private final Client client;
    private final Consumer<String> out;
    private final Path dir;
    private final Path incidents;
    private final Path requests;
    private final Path responses;
    private final ScheduledExecutorService io;
    private final GameSnapshot snap;
    private final CacheDumper dumper;
    private final Deque<String> logLines = new ArrayDeque<>();
    private final Map<String, Integer> lastIncident = new HashMap<>();
    private final ConcurrentLinkedQueue<Request> pending = new ConcurrentLinkedQueue<>();
    private final Set<String> queued = ConcurrentHashMap.newKeySet();

    private volatile Supplier<Map<String, Object>> state;
    private volatile boolean closed;
    private int ticks;
    private int lastProgress;
    private int noProgressTicks = 200;
    private boolean watchdogFired;
    private boolean revisionChecked;
    private Throwable lastError;

    private static final class Request {
        final String id;
        final Map<String, Object> body;
        final long received = System.currentTimeMillis();

        Request(String id, Map<String, Object> body) {
            this.id = id;
            this.body = body;
        }
    }

    /** script: an id for the script, e.g. "quest-speedrunning"; log: where bridge messages go. */
    public ClaudeBridge(String script, Client client, Consumer<String> log) {
        this.script = script.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
        this.client = client;
        this.out = log;
        Path root = defaultRoot();
        this.dir = root.resolve(this.script);
        this.incidents = dir.resolve("incidents");
        this.requests = dir.resolve("requests");
        this.responses = dir.resolve("responses");
        Path cache = root.resolve("cache");
        this.snap = new GameSnapshot(client);
        this.io = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "claude-bridge-io");
            t.setDaemon(true);
            return t;
        });
        this.dumper = new CacheDumper(client, cache, io, this::say);
        io.execute(() -> {
            try {
                for (Path p : new Path[] {incidents, requests, responses, cache}) Files.createDirectories(p);
            } catch (IOException e) {
                say("can't create " + dir + ": " + e);
            }
        });
        io.scheduleWithFixedDelay(this::pollRequests, 600, 600, TimeUnit.MILLISECONDS);
        say("bridge " + VERSION + " for " + this.script + " at " + dir);
    }

    static Path defaultRoot() {
        return Paths.get(System.getProperty("user.home"), ".runelite", "pureapi", "claude-bridge", "data");
    }

    // ------------------------------------------------------------------ configuration

    /** Ticks without progress() before a no_progress incident; 0 turns the watchdog off. Default 200. */
    public ClaudeBridge noProgressTicks(int t) {
        noProgressTicks = Math.max(0, t);
        return this;
    }

    /** Reads the open dialogue (client thread), e.g. speaker, text and options; null when none is open. */
    public ClaudeBridge dialogue(Supplier<Map<String, Object>> d) {
        snap.dialogue(d);
        return this;
    }

    /** Script context for incidents' "extra" default and the state query (client thread). */
    public ClaudeBridge state(Supplier<Map<String, Object>> s) {
        state = s;
        return this;
    }

    // ------------------------------------------------------------------ script calls

    /** Marks progress: resets the no_progress watchdog. */
    public void progress() {
        lastProgress = ticks;
        watchdogFired = false;
    }

    /** Records an error; close() then writes a crash incident with its stack trace. */
    public void error(Throwable t) {
        lastError = t;
    }

    /** Keeps the line for incidents (last 30). Any thread. */
    public void log(String line) {
        synchronized (logLines) {
            logLines.addLast(line);
            while (logLines.size() > LOG_LINES) logLines.removeFirst();
        }
    }

    /** Starts the cache dump (client thread). */
    public void dumpCache() {
        dumper.start();
    }

    public boolean dumping() {
        return dumper.running();
    }

    public String dumpProgress() {
        return dumper.progress();
    }

    /** Once per onLoop (client thread). Never blocks. */
    public void tick() {
        if (closed) return;
        ticks++;
        try {
            if (!revisionChecked && client.getLocalPlayer() != null) {
                revisionChecked = true;
                dumper.startIfStale();
            }
            if (noProgressTicks > 0 && !watchdogFired && ticks - lastProgress >= noProgressTicks) {
                // A throttled incident is retried on later ticks.
                watchdogFired = incident("no_progress", "no progress for " + (ticks - lastProgress) + " ticks", null);
            }
            Request r = pending.poll();
            if (r != null) answer(r);
            dumper.tick();
        } catch (RuntimeException e) {
            say("tick failed: " + e);
        }
    }

    /**
     * Writes an incident (client thread). extra: script context; null uses the state supplier.
     * At most one per trigger per 100 ticks. Returns whether it was written.
     */
    public boolean incident(String trigger, String summary, Map<String, Object> extra) {
        if (closed) return false;
        Integer last = lastIncident.get(trigger);
        if (last != null && ticks - last < THROTTLE_TICKS) return false;
        lastIncident.put(trigger, ticks);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("script", script);
        m.put("trigger", trigger);
        m.put("summary", summary);
        m.put("time", LocalDateTime.now().toString());
        m.put("extra", extra != null ? extra : extra());
        synchronized (logLines) {
            m.put("log", new ArrayList<>(logLines));
        }
        try {
            m.putAll(snap.full());
        } catch (RuntimeException e) {
            m.put("snapshotError", e.toString());
        }
        m.put("resolved", false);
        String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + "-" + trigger + ".json";
        String json = Json.write(m);
        io.execute(() -> write(incidents.resolve(name), json));
        say("incident " + trigger + ": " + summary + " -> " + name);
        return true;
    }

    /** onStop (client thread): writes a crash incident if an error was recorded, then stops the I/O thread. */
    public void close() {
        if (closed) return;
        if (lastError != null) {
            lastIncident.remove("crash");
            Map<String, Object> extra = new LinkedHashMap<>();
            Map<String, Object> ctx = extra();
            if (ctx != null) extra.putAll(ctx);
            StringWriter sw = new StringWriter();
            lastError.printStackTrace(new PrintWriter(sw));
            String trace = sw.toString();
            extra.put("stackTrace", trace.length() > 4000 ? trace.substring(0, 4000) : trace);
            incident("crash", String.valueOf(lastError), extra);
        }
        closed = true;
        dumper.cancel();
        io.shutdown();
    }

    // ------------------------------------------------------------------ requests

    private void pollRequests() {
        if (closed) return;
        long now = System.currentTimeMillis();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(requests, "*.json")) {
            for (Path p : ds) {
                String id = p.getFileName().toString().replaceFirst("\\.json$", "");
                if (queued.contains(id)) continue;
                try {
                    if (now - Files.getLastModifiedTime(p).toMillis() > REQUEST_MAX_AGE_MS) {
                        Files.deleteIfExists(p);
                        continue;
                    }
                    Object body = Json.parse(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                    Files.deleteIfExists(p);
                    if (!(body instanceof Map)) {
                        write(responses.resolve(id + ".json"), Json.write(error("request must be a JSON object")));
                        continue;
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> b = (Map<String, Object>) body;
                    queued.add(id);
                    pending.add(new Request(id, b));
                } catch (IOException | IllegalArgumentException e) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // nothing to do
                    }
                    write(responses.resolve(id + ".json"), Json.write(error("bad request: " + e.getMessage())));
                }
            }
        } catch (NoSuchFileException e) {
            // folders not created yet
        } catch (IOException | RuntimeException | Error e) {
            // Never let an exception cancel the periodic poll.
            say("request poll failed: " + e);
        }
    }

    /** Client thread. */
    private void answer(Request r) {
        queued.remove(r.id);
        if (System.currentTimeMillis() - r.received > REQUEST_MAX_AGE_MS) return; // nobody waits for it any more
        Map<String, Object> res;
        try {
            Object data = handle(r.body);
            res = new LinkedHashMap<>();
            res.put("ok", true);
            res.put("data", data);
        } catch (RuntimeException e) {
            res = error(e.toString());
        }
        String json = Json.write(res);
        io.execute(() -> write(responses.resolve(r.id + ".json"), json));
    }

    private Object handle(Map<String, Object> b) {
        String type = str(b.get("type"));
        switch (type) {
            case "scene":
                return snap.scene(str(b.get("name")), str(b.get("kind")), num(b.get("radius"), 15), num(b.get("limit"), 20));
            case "var": {
                Map<String, Object> m = new LinkedHashMap<>();
                if (b.get("varbit") != null) {
                    int id = num(b.get("varbit"), -1);
                    m.put("varbit", id);
                    m.put("value", client.getVarbitValue(id));
                } else if (b.get("varp") != null) {
                    int id = num(b.get("varp"), -1);
                    m.put("varp", id);
                    m.put("value", client.getVarpValue(id));
                } else {
                    throw new IllegalArgumentException("var needs varbit or varp");
                }
                return m;
            }
            case "state": {
                Map<String, Object> m = snap.state();
                m.put("extra", extra());
                synchronized (logLines) {
                    m.put("log", new ArrayList<>(logLines));
                }
                m.put("cacheDump", dumper.progress());
                return m;
            }
            case "widget":
                return snap.widget(num(b.get("group"), -1), num(b.get("child"), -1));
            case "dump_cache": {
                dumper.start();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("started", true);
                return m;
            }
            case "ping": {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("script", script);
                m.put("version", VERSION);
                m.put("ticks", ticks);
                return m;
            }
            default:
                throw new IllegalArgumentException("unknown request type: " + type);
        }
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, Object> extra() {
        Supplier<Map<String, Object>> s = state;
        if (s == null) return null;
        try {
            return s.get();
        } catch (RuntimeException e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stateError", e.toString());
            return m;
        }
    }

    private static Map<String, Object> error(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static int num(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return o == null ? def : Integer.parseInt(o.toString().trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private void write(Path f, String text) {
        try {
            writeAtomic(f, text);
        } catch (IOException e) {
            say("write failed " + f + ": " + e);
        }
    }

    /** Writes f.tmp then renames it over f, so readers never see a partial file. */
    static void writeAtomic(Path f, String text) throws IOException {
        Files.createDirectories(f.getParent());
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
        try {
            move(tmp, f);
        } catch (java.nio.file.AccessDeniedException e) {
            // Windows refuses to replace a file another process has open (e.g. a reader); retry once.
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            move(tmp, f);
        }
    }

    private static void move(Path tmp, Path f) throws IOException {
        try {
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void say(String msg) {
        try {
            out.accept("[claude-bridge] " + msg);
        } catch (RuntimeException ignored) {
            // logging must never stop the script
        }
    }
}
