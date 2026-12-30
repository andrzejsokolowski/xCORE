package xcore.agent;

import java.io.File;
import java.lang.instrument.*;
import java.lang.reflect.*;
import java.net.*;
import java.util.*;

/** Loaded into the running game by the mod. Checks every patch first, then applies all of them or none. */
public class Agent {
    static final String C = "com.fs.starfarer.combat.", API = "com.fs.starfarer.api.combat.";
    /** Classes whose static fields the AI uses as scratch space. */
    static final Set<String> SCRATCH = Set.of(C + "ai.N", C + "ai.movement.maneuvers.C");
    static final String[] TARGETS = {C + "CombatEngine", C + "tasks.CombatTaskManager", C + "ai.N", API + "MutableStat",
        API + "StatBonus", API + "ShipwideAIFlags", "com.fs.util.container.repo.ObjectRepository",
        "com.fs.starfarer.campaign.fleet.FleetMember", "com.fs.starfarer.loading.specs.HullVariantSpec", C + "ai.O00O", C + "E.G$o", C + "entities.Ship",
        C + "ai.BasicShipAI", C + "ai.FighterAI", C + "ai.movement.maneuvers.oooO", C + "ai.movement.maneuvers.C",
        C + "systems.WeaponGroup", API + "listeners.CombatListenerUtil", "com.fs.starfarer.api.util.TimeoutTrackerMap",
        "com.fs.starfarer.api.impl.combat.threat.ConstructionSwarmSystemScript"};

    public static void agentmain(String args, Instrumentation inst) {
        if (System.getProperty("xcore.status") != null) return;
        System.setProperty("xcore.status", "starting");
        try {
            install(args == null ? "" : args, inst);
        } catch (Throwable t) {
            t.printStackTrace();
            AiPass.status("off: " + (t.getMessage() == null ? t.toString() : t.getMessage()));
        }
    }

    static void install(String args, Instrumentation inst) throws Exception {
        int threads = 0;
        String chosen = System.getProperty("xcore.threads", args.startsWith("threads=") ? args.substring(8) : "0");
        try { threads = Integer.parseInt(chosen.trim()); } catch (NumberFormatException e) { System.out.println("XCORE ignoring thread setting " + chosen); }
        if (threads == 1) { AiPass.status("off: set to 1 thread in the settings"); return; }

        ClassLoader game = Agent.class.getClassLoader();
        List<Class<?>> classes = new ArrayList<>();
        for (String t : TARGETS) {
            try { classes.add(Class.forName(t, SCRATCH.contains(t), game)); }
            catch (ClassNotFoundException e) { throw new IllegalStateException("this game version is not supported (" + t + ")"); }
        }
        // Loaded classes that share the AI's scratch data. Classes loaded later are patched as they load.
        for (Class<?> c : inst.getAllLoadedClasses())
            if (c.getName().startsWith(C) && !c.isArray() && !c.isHidden() && c.getClassLoader() == classes.get(0).getClassLoader()
                && inst.isModifiableClass(c) && !classes.contains(c)) classes.add(c);

        File dir = new File(Agent.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParentFile();
        URL[] urls = {new File(dir, "lib/asm-9.1.jar").toURI().toURL(), new File(dir, "lib/asm-tree-9.1.jar").toURI().toURL(),
                      new File(dir, "lib/patcher.jar").toURI().toURL()};
        Map<String, Object> shared = new java.util.concurrent.ConcurrentHashMap<>();
        // ASM lives in its own class loader so it cannot clash with other mods.
        ClassFileTransformer patcher = (ClassFileTransformer) new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())
            .loadClass("xcore.patch.Patcher").getConstructor(Map.class).newInstance(shared);
        Class<?>[] all = classes.toArray(new Class<?>[0]);
        inst.addTransformer(patcher, true);
        boolean ok = false;
        try {
            inst.retransformClasses(all);                       // check only
            check(shared);
            for (String s : SCRATCH) copyScratch((Map<?, ?>) shared.get("slots"), Class.forName(s, true, game));
            AiPass.search = search(Class.forName(C + "ai.O00O", false, game), (String) shared.get("search"));
            shared.put("apply", true);
            inst.retransformClasses(all);
            check(shared);
            ok = true;
        } finally {
            if (!ok) {
                inst.removeTransformer(patcher);
                if (shared.containsKey("apply")) inst.retransformClasses(all);
            }
        }
        AiPass.patches = shared;
        AiPass.undo = () -> {
            inst.removeTransformer(patcher);
            Set<?> done = (Set<?>) shared.get("patched");
            try {
                for (Class<?> c : inst.getAllLoadedClasses()) if (done.contains(c.getName().replace('.', '/')) && inst.isModifiableClass(c)) inst.retransformClasses(c);
            } catch (UnmodifiableClassException e) { e.printStackTrace(); }
        };
        AiPass.enable(threads);
    }

    static java.lang.invoke.MethodHandle search(Class<?> c, String name) throws Exception {
        for (Method m : c.getDeclaredMethods()) if (m.getName().equals(name) && m.getParameterCount() == 0 && m.getReturnType() == void.class) {
            m.setAccessible(true);
            return java.lang.invoke.MethodHandles.lookup().unreflect(m).asType(java.lang.invoke.MethodType.methodType(void.class, Object.class));
        }
        throw new IllegalStateException("this game version is not supported (weapon targeting)");
    }

    static void check(Map<String, Object> shared) {
        if (shared.get("error") != null) throw new IllegalStateException("this game version is not supported (" + shared.get("error") + ")");
        Set<?> done = (Set<?>) shared.get("patched");
        for (String t : TARGETS) if (!done.contains(t.replace('.', '/'))) throw new IllegalStateException("could not patch " + t);
    }

    /** The class is already initialized, so carry its current values over to the per-thread copies. */
    static void copyScratch(Map<?, ?> slots, Class<?> c) throws Exception {
        for (Field f : c.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            Integer slot = (Integer) slots.get(c.getName().replace('.', '/') + "." + f.getName() + (f.getType() == float.class ? "F" : f.getType() == boolean.class ? "Z" : "?"));
            if (slot == null) continue;
            f.setAccessible(true);
            if (f.getType() == float.class) Local.INITIAL.f[slot] = f.getFloat(null); else Local.INITIAL.z[slot] = f.getBoolean(null);
        }
    }
}
