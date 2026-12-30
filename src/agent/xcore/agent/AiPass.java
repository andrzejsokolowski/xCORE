package xcore.agent;

import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.combat.ai.AI;
import java.lang.invoke.MethodHandle;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;

/**
 * Runs the engine's "Advancing entity AI" pass, which happens before any entity moves, on several threads.
 * Then does the target searches that automatic weapons are due to make this frame, also on several threads.
 */
public final class AiPass {
    static final Set<String> PARALLEL = Set.of("com.fs.starfarer.combat.ai.BasicShipAI", "com.fs.starfarer.combat.ai.FighterAI");

    // ---- shared data: one lock for fleet orders and engine add/remove lists, per-thread copies of AI scratch statics
    static final ReentrantLock LOCK = new ReentrantLock();
    public static void lock() { LOCK.lock(); }
    public static void unlock() { LOCK.unlock(); }
    public static Object getO(int i) { return Local.get().scratch.o[i]; }
    public static void setO(Object v, int i) { Local.get().scratch.o[i] = v; }
    public static float getF(int i) { return Local.get().scratch.f[i]; }
    public static void setF(float v, int i) { Local.get().scratch.f[i] = v; }
    public static boolean getZ(int i) { return Local.get().scratch.z[i]; }
    public static void setZ(boolean v, int i) { Local.get().scratch.z[i] = v; }

    // ---- settings and status
    static volatile boolean enabled;
    static int fixed;
    static Tuner tuner;
    static final int FAIL_AT = Integer.getInteger("xcore.failtest", -1); // test aids
    static final boolean STRESS = Boolean.getBoolean("xcore.stress");

    static void enable(int threads) {
        int processors = Runtime.getRuntime().availableProcessors();
        fixed = threads <= 0 ? 0 : Math.min(threads, processors);
        tuner = new Tuner(processors);
        if (fixed == 1 || processors < 2) { status("off: this computer has one processor"); return; }
        workers = new Worker[(fixed > 0 ? fixed : tuner.steps[tuner.steps.length - 1]) - 1];
        ticket = new AtomicIntegerArray(workers.length);
        enabled = true;
        status(fixed > 0 ? "on: " + fixed + " threads (set by you)" : "on: " + tuner.chosen + " threads, measuring in the next large battle");
    }

    /** The mod reads this to tell the player what is going on. */
    static void status(String s) { System.setProperty("xcore.status", s); System.out.println("XCORE " + s); }

    /** The patcher's notes, and how to give the game its own code back. */
    static Map<String, Object> patches = Map.of();
    static Runnable undo;
    /** Game classes are also patched as they load. One that could not be would share data with the others unprotected. */
    static boolean unpatched() {
        Object error = patches.get("error");
        if (error == null) return false;
        enabled = false;
        if (undo != null) undo.run();
        status("off: a game class that loaded later could not be patched (" + error + ")");
        return true;
    }

    // ---- benchmark aid: change version every frame and time the whole simulation step of each
    static final boolean BENCH = Boolean.getBoolean("xcore.bench");
    static final String[] VERSION = {"all off", "AI split", "+ lookup", "+ aiming"};
    static int version = 3, frame;
    static long stepStart;
    static final ArrayList<ArrayList<Long>> steps = new ArrayList<>(List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>()));
    public static void stepBegin() { frame++; version = (frame + frame / 4) % 4; NearbySet.fast = version >= 2; stepStart = System.nanoTime(); }
    public static void stepEnd() {
        steps.get(version).add(System.nanoTime() - stepStart);
        if (frame % 400 != 0) return;
        StringBuilder b = new StringBuilder("XCORE step median/mean ms:");
        for (int i = 0; i < 4; i++) {
            ArrayList<Long> l = steps.get(i); Collections.sort(l);
            b.append(String.format(Locale.ROOT, "  %s %.2f/%.2f", VERSION[i], l.get(l.size() / 2) / 1e6, l.stream().mapToLong(x -> x).average().orElse(0) / 1e6)); l.clear();
        }
        System.out.println(b);
    }

    // ---- the pass
    interface Task { void run(); }
    static void failed(Throwable t) { if (failure == null) failure = t; }
    static final class Group implements Task { final ArrayList<AI> ai = new ArrayList<>(); float[] dt = new float[8];
        void add(AI a, float d) { if (ai.size() == dt.length) dt = Arrays.copyOf(dt, dt.length * 2); dt[ai.size()] = d; ai.add(a); }
        @Override public void run() {
            for (int k = 0; k < ai.size(); k++) try {
                View.begin(ai.get(k), battle);
                if (FAIL_AT >= 0 && pass >= FAIL_AT) throw new IllegalStateException("fallback test");
                ai.get(k).advance(dt[k]);
            } catch (Throwable t) { failed(t); }
        }
    }
    static final ArrayList<Task> groups = new ArrayList<>();
    static final IdentityHashMap<Object, Group> byLeader = new IdentityHashMap<>();
    static final Group serial = new Group();
    static final AtomicInteger next = new AtomicInteger(), busy = new AtomicInteger();
    static volatile Throwable failure;
    static Worker[] workers;
    static AtomicIntegerArray ticket;
    static volatile int pass;

    static long start, wall;
    static int count, passes, used;

    /** Called where the engine would call ai.advance(dt). */
    public static void ai(AI ai, float dt, Object entity) {
        if (!enabled) { ai.advance(dt); return; }
        if (count++ == 0) { start = System.nanoTime(); Local.game(); }
        if (!(entity instanceof ShipAPI ship) || !PARALLEL.contains(ai.getClass().getName())
            || modded(ship.getSystem()) || modded(ship.getPhaseCloak())) { serial.add(ai, dt); return; }
        // Wing members read each other's plans, and so do the parts of a station. Keep each set in its original order.
        Object leader = ship.getWing();
        if (leader == null) leader = ship.getParentStation();
        if (leader == null) leader = ship;
        Group g = byLeader.get(leader);
        if (g == null) { g = new Group(); byLeader.put(leader, g); groups.add(g); }
        g.add(ai, dt);
    }

    /** Ship systems added or replaced by mods can run mod scripts inside the ship's AI. Those stay on the main thread. */
    static boolean modded(ShipSystemAPI system) {
        return system != null && system.getSpecAPI() != null && system.getSpecAPI().getSourceMod() != null;
    }

    /** Called right after the engine's AI loop. Returns once every AI has finished. */
    public static void endPass() {
        if (count == 0) return;
        count = 0;
        boolean large = groups.size() >= 16;
        int threads = fixed > 0 ? fixed : large ? tuner.threads() : tuner.chosen;
        int helpers = version == 0 ? 0 : Math.min(threads, groups.size()) - 1;
        CombatEngineAPI now = com.fs.starfarer.api.Global.getCombatEngine();
        if (now != battle) { forget(); battle = now; }
        boolean late = unpatched();
        try {
            if (late) helpers = 0; else Ranges.prepare(now.getShips());
            tasks = groups;
            runAll(helpers);
            for (int i = 0; i < serial.ai.size(); i++) serial.ai.get(i).advance(serial.dt[i]);
        } finally {
            groups.clear(); byLeader.clear(); serial.ai.clear();
        }
        if (enabled) aimPass(threads);
        if (!enabled) return;
        if (!large) return;
        long t = System.nanoTime() - start;
        if (fixed == 0 && tuner.record(t)) {
            String s = "on: " + tuner.chosen + (tuner.chosen == 1 ? " thread (more did not help here" : " threads (chosen automatically");
            status(s + (tuner.chosen > 1 && tuner.serialMs > 0 ? String.format(Locale.ROOT, ", ship AI %.1f ms instead of %.1f ms per frame)", tuner.chosenMs, tuner.serialMs) : ")"));
        }
        wall += t; used += threads;
        if (++passes == 200) {
            if (Boolean.getBoolean("xcore.verbose")) System.out.printf(Locale.ROOT, "XCORE ai pass %.2f ms, average threads %.1f%n", wall / 2e8, used / 200.0);
            passes = 0; wall = 0; used = 0;
        }
    }

    /** Called when the game ends a battle. Its ships would otherwise stay in memory until the next one. */
    public static void battleOver() { if (!View.running) forget(); }
    private static void forget() {
        battle = null;
        due.clear(); searched.clear(); Ranges.clear();
        Local.forgetGame();
        if (workers != null) for (Worker w : workers) if (w != null) w.local.forget();
    }

    /** Runs every task on this thread and the given number of helpers, and returns when all are finished. */
    static void runAll(int helpers) {
        next.set(0);
        pass++;
        View.running = true;
        if (helpers > 0) {
            busy.set(helpers);
            for (int i = 0; i < helpers; i++) { ticket.set(i, pass); if (!wake(i)) busy.decrementAndGet(); }
        }
        try { work(); } finally {
            while (helpers > 0 && busy.get() > 0) Thread.onSpinWait();
            View.running = false;
        }
        if (failure != null) problem();
    }

    static int problems, recent, since;
    /** One AI step failed and was skipped, which is harmless on its own. Turn off if it keeps happening. */
    static void problem() {
        Throwable t = failure;
        failure = null;
        if (pass - since > 5000) { since = pass; recent = 0; }
        if (++problems <= 5 || STRESS) { System.err.println("XCORE skipped one AI step (" + problems + ")"); t.printStackTrace(); }
        StackTraceElement[] at = t.getStackTrace();
        System.setProperty("xcore.problem", problems + " skipped AI steps, last: " + t + (at.length > 0 ? " at " + at[0] : ""));
        if (++recent > 3 && !STRESS) {
            enabled = false;
            status("off: repeated errors (" + t + "), the game is using its normal AI until restarted");
        }
    }

    // ---- automatic weapons: each one looks for a target on its own timer, inside the ship's movement step
    static MethodHandle search;
    static final class Aim implements Task { final ArrayList<Object> ai = new ArrayList<>();
        @Override public void run() { for (Object a : ai) try { View.begin(null, battle); search.invokeExact(a); } catch (Throwable t) { failed(t); } } }
    static final ArrayList<Object> due = new ArrayList<>();
    static final Set<Object> searched = Collections.newSetFromMap(new IdentityHashMap<>());
    static final ArrayList<Task> aims = new ArrayList<>();
    static final IdentityHashMap<Object, Aim> byShip = new IdentityHashMap<>();
    static Object battle;

    /** Called at the end of a weapon AI's step. If its timer will run out next frame, its search can be done early. */
    public static void aimed(Object ai, float elapsed, float interval, float dt) {
        if (enabled && elapsed + dt >= interval) due.add(ai);
    }

    /** Called where a weapon AI would search. True if that was already done this frame. */
    public static boolean searched(Object ai) { return !searched.isEmpty() && searched.remove(ai); }

    static void aimPass(int threads) {
        searched.clear();
        if (due.size() < 8 || version < 3) { due.clear(); return; } // not worth waking other threads
        for (Object a : due) {
            ShipAPI ship = ((AutofireAIPlugin) a).getWeapon().getShip();
            if (ship == null || !ship.isAlive() || !searched.add(a)) continue;
            Aim t = byShip.get(ship);
            if (t == null) { t = new Aim(); byShip.put(ship, t); aims.add(t); }
            t.ai.add(a);
        }
        due.clear();
        tasks = aims;
        try { runAll(Math.min(threads, aims.size()) - 1); } finally { aims.clear(); byShip.clear(); }
    }

    static volatile ArrayList<Task> tasks;
    static void work() {
        Object[] cached = Local.get().scratch.o;
        cached[0] = null; // the cached ship list is only valid for one pass
        ArrayList<Task> todo = tasks;
        for (int i; (i = next.getAndIncrement()) < todo.size(); ) todo.get(i).run();
        cached[0] = null;
    }

    /** False if there is no such thread and none can be started, for example without memory. The others then do its work. */
    static boolean wake(int index) {
        Worker w = workers[index];
        if (w != null && w.isAlive()) { LockSupport.unpark(w); return true; }
        try {
            w = new Worker(index);
            w.start();
            workers[index] = w;
            return true;
        } catch (Throwable t) {
            workers[index] = null;
            if (!missing) { missing = true; System.err.println("XCORE could not start a thread and goes on with fewer: " + t); }
            return false;
        }
    }
    static boolean missing;

    static final class Worker extends Thread {
        final Local local = new Local();
        private final int index;
        Worker(int index) {
            super(null, null, "xCORE-" + (index + 1), 4 << 20);
            this.index = index;
            setDaemon(true);
            setContextClassLoader(Thread.currentThread().getContextClassLoader());
        }
        @Override public void run() {
            int seen = 0;
            while (true) {
                int now;
                while ((now = ticket.get(index)) == seen) LockSupport.park();
                seen = now;
                // Must never end without counting down, or the game would wait for it forever.
                try { work(); } catch (Throwable t) { failed(t); } finally { busy.decrementAndGet(); }
            }
        }
    }
}
