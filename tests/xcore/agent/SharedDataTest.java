package xcore.agent;

import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.listeners.*;
import com.fs.starfarer.api.util.TimeoutTrackerMap;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.management.ObjectName;

/** Data the AI shares with scripts and mods, and helper threads that are missing. */
public class SharedDataTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    /** A range listener as a mod would write it: it does not expect a second thread. */
    static final class Listener implements WeaponRangeModifier {
        final Set<String> threads = ConcurrentHashMap.newKeySet();
        final AtomicInteger inside = new AtomicInteger(), most = new AtomicInteger(), calls = new AtomicInteger();
        float percent = 10;
        @Override public float getWeaponRangePercentMod(ShipAPI ship, WeaponAPI weapon) {
            threads.add(Thread.currentThread().getName()); calls.incrementAndGet();
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            Thread.yield();
            inside.decrementAndGet();
            return percent;
        }
        @Override public float getWeaponRangeMultMod(ShipAPI ship, WeaponAPI weapon) { return 2; }
        @Override public float getWeaponRangeFlatMod(ShipAPI ship, WeaponAPI weapon) { return 3; }
    }

    static ShipAPI ship(List<WeaponAPI> weapons, Object... listeners) {
        CombatListenerManagerAPI manager = (CombatListenerManagerAPI) Proxy.newProxyInstance(SharedDataTest.class.getClassLoader(), new Class<?>[]{CombatListenerManagerAPI.class}, (p, m, a) -> null);
        return (ShipAPI) Proxy.newProxyInstance(SharedDataTest.class.getClassLoader(), new Class<?>[]{ShipAPI.class}, (p, m, a) -> switch (m.getName()) {
            case "hasListenerOfClass" -> Arrays.stream(listeners).anyMatch(((Class<?>) a[0])::isInstance);
            case "getListeners" -> Arrays.stream(listeners).filter(((Class<?>) a[0])::isInstance).toList();
            case "getListenerManager" -> manager;
            case "getAllWeapons" -> weapons;
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            default -> null;
        });
    }
    static WeaponAPI weapon(AtomicReference<ShipAPI> ship) {
        return (WeaponAPI) Proxy.newProxyInstance(SharedDataTest.class.getClassLoader(), new Class<?>[]{WeaponAPI.class}, (p, m, a) -> switch (m.getName()) {
            case "getShip" -> ship.get();
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == a[0];
            default -> null;
        });
    }

    static void pass(AiPass.Task... tasks) {
        AiPass.tasks = new ArrayList<>(List.of(tasks));
        AiPass.runAll(3);
        check(AiPass.problems == 0, "a task failed");
    }

    public static void main(String[] a) throws Exception {
        String jar = new File(a[0]).getAbsolutePath().replace('\\', '/');
        ManagementFactory.getPlatformMBeanServer().invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "jvmtiAgentLoad",
            new Object[]{new String[]{"\"" + jar + "=threads=4\""}}, new String[]{String[].class.getName()});
        check(System.getProperty("xcore.status", "").startsWith("on: 4 threads"), "status " + System.getProperty("xcore.status"));
        Local.game();

        Map<?, ?> slots = (Map<?, ?>) AiPass.patches.get("slots");
        check(slots.keySet().stream().anyMatch(k -> k.toString().startsWith("com/fs/starfarer/combat/ai/movement/maneuvers/C.")), "maneuver scratch flag is per thread");

        // Range listeners run on the game's thread only, and the AI sees their answers.
        Listener mod = new Listener();
        AtomicReference<ShipAPI> owner = new AtomicReference<>();
        List<WeaponAPI> weapons = new ArrayList<>();
        for (int i = 0; i < 20; i++) weapons.add(weapon(owner));
        ShipAPI ship = ship(weapons, mod), plain = ship(List.of());
        owner.set(ship);
        Ranges.prepare(List.of(ship, plain));
        int asked = mod.calls.get();
        AiPass.Task ask = () -> {
            for (int i = 0; i < 2000; i++) {
                WeaponAPI w = weapons.get(i % weapons.size());
                check(CombatListenerUtil.getWeaponRangePercentMod(ship, w) == 10 && CombatListenerUtil.getWeaponRangeMultMod(ship, w) == 2
                    && CombatListenerUtil.getWeaponRangeFlatMod(ship, w) == 3 && CombatListenerUtil.getWeaponBaseRangeMultMod(ship, w) == 1, "prepared range");
                check(CombatListenerUtil.getWeaponRangePercentMod(plain, w) == 0 && CombatListenerUtil.getWeaponRangeMultMod(plain, w) == 1, "ship without listeners");
            }
        };
        pass(ask, ask, ask, ask, ask, ask, ask, ask);
        check(mod.calls.get() == asked && mod.threads.equals(Set.of(Thread.currentThread().getName())), "listener asked by " + mod.threads);
        mod.percent = 20;
        check(CombatListenerUtil.getWeaponRangePercentMod(ship, weapons.get(0)) == 20, "outside the pass listeners answer directly");
        mod.percent = 10;

        // A weapon made during the pass is unknown. Threads take turns.
        AtomicReference<ShipAPI> same = new AtomicReference<>(ship);
        AiPass.Task unknown = () -> { WeaponAPI w = weapon(same); for (int i = 0; i < 500; i++) check(CombatListenerUtil.getWeaponRangePercentMod(ship, w) == 10, "unknown weapon"); };
        pass(unknown, unknown, unknown, unknown, unknown, unknown, unknown, unknown);
        check(mod.most.get() == 1, mod.most + " threads in a listener at once");

        // Timed custom data must not lose entries.
        TimeoutTrackerMap<Object, Object> timed = new TimeoutTrackerMap<>();
        AiPass.Task[] add = new AiPass.Task[8];
        for (int t = 0; t < add.length; t++) { int id = t; add[t] = () -> { for (int i = 0; i < 5000; i++) timed.set(id * 5000 + i, true, 1); }; }
        pass(add);
        for (int i = 0; i < 40000; i++) check(timed.contains(i), "timed custom data lost an entry");

        // A helper thread that is gone is replaced, and its work gets done.
        AiPass.workers[1] = new AiPass.Worker(1);
        AtomicInteger done = new AtomicInteger();
        AiPass.Task count = () -> { done.incrementAndGet(); java.util.concurrent.locks.LockSupport.parkNanos(200_000); };
        AiPass.Task[] many = new AiPass.Task[50];
        Arrays.fill(many, count);
        pass(many);
        check(done.get() == 50 && AiPass.workers[1].isAlive(), "missing helper");

        // Many tiny passes, where helpers come too late for most of the work: every task runs exactly once and none is still running afterwards.
        int[] once = new int[12];
        AiPass.Task[] tiny = new AiPass.Task[once.length];
        for (int i = 0; i < tiny.length; i++) { int id = i; tiny[i] = () -> once[id]++; }
        for (int n = 1; n <= 20000; n++) {
            pass(tiny);
            for (int o : once) check(o == n, "a task ran " + o + " times in " + n + " passes");
            if (n % 500 == 0) Thread.sleep(1); // lets the helpers fall asleep
        }

        // Nothing of a battle is kept after it.
        AiPass.battle = new Object();
        AiPass.battleOver();
        check(AiPass.battle == null, "battle is let go");
        for (AiPass.Worker w : AiPass.workers) check(w == null || w.local.table.owner == null && Arrays.stream(w.local.table.key).allMatch(Objects::isNull), "lookup table is let go");

        // A game class that could not be patched later on turns everything off and brings the game's own code back.
        AiPass.patches.put("error", "test");
        check(AiPass.unpatched() && !AiPass.enabled && System.getProperty("xcore.status").startsWith("off: "), "late error");
        Ranges.prepare(List.of(ship));
        View.running = true;
        mod.percent = 30;
        int before = mod.calls.get();
        for (int i = 0; i < 6; i++) check(CombatListenerUtil.getWeaponRangePercentMod(ship, weapons.get(0)) == 30, "original code");
        check(mod.calls.get() == before + 6, "patches are gone");
        View.running = false;
        System.out.println("SharedDataTest passed");
    }
}
