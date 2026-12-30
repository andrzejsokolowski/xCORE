package xcore.agent;

import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.listeners.*;
import java.util.*;

/**
 * Weapon range changes made by listeners, which hullmods, skills and other mods add to a ship. Every range check of the
 * AI asks them, and mods do not expect to be asked by several threads. So the game's thread asks once per frame, before
 * the AI runs, and the AI uses those answers.
 */
public final class Ranges {
    /** Written before the threads are woken, only read while they run. */
    private static final IdentityHashMap<Object, float[]> weapons = new IdentityHashMap<>();
    private static final IdentityHashMap<Object, Boolean> ships = new IdentityHashMap<>();

    static void clear() { weapons.clear(); ships.clear(); }

    /** On the game's thread, right before the AI runs. */
    static void prepare(List<ShipAPI> all) {
        clear();
        for (ShipAPI ship : all) {
            boolean range = ship.hasListenerOfClass(WeaponRangeModifier.class), base = ship.hasListenerOfClass(WeaponBaseRangeModifier.class);
            ships.put(ship, range || base);
            if (range || base) for (WeaponAPI weapon : ship.getAllWeapons()) try {
                float[] r = new float[6];
                for (int kind = 0; kind < 6; kind++) r[kind] = (kind < 3 ? range : base) ? ask(ship, weapon, kind) : none(kind);
                weapons.put(weapon, r);
            } catch (RuntimeException e) { /* The AI may never ask about this weapon. If it does, it gets the same error. */ }
            // Worked out on first use, which can run hullmod scripts.
            if (ship.getFleetMember() != null) try { ship.getFleetMember().getMemberStrength(); } catch (RuntimeException e) { /* same here */ }
        }
    }

    /** Percent and flat changes of 0, factor of 1. */
    private static float none(int kind) { return kind % 3 == 1 ? 1 : 0; }

    private static float ask(ShipAPI ship, WeaponAPI weapon, int kind) {
        return switch (kind) {
            case 0 -> CombatListenerUtil.getWeaponRangePercentMod(ship, weapon);
            case 1 -> CombatListenerUtil.getWeaponRangeMultMod(ship, weapon);
            case 2 -> CombatListenerUtil.getWeaponRangeFlatMod(ship, weapon);
            case 3 -> CombatListenerUtil.getWeaponBaseRangePercentMod(ship, weapon);
            case 4 -> CombatListenerUtil.getWeaponBaseRangeMultMod(ship, weapon);
            default -> CombatListenerUtil.getWeaponBaseRangeFlatMod(ship, weapon);
        };
    }

    /** Called first in each of the methods above. NaN means "ask the listeners as usual". */
    public static float get(ShipAPI ship, WeaponAPI weapon, int kind) {
        if (!View.running || ship == null) return Float.NaN;
        float[] r = weapons.get(weapon);
        if (r != null && weapon.getShip() == ship) return r[kind];
        if (ships.get(ship) == Boolean.FALSE) return none(kind);
        // A weapon or ship made during this pass. One thread at a time may ask about it.
        Local l = Local.get();
        if (l.direct) return Float.NaN;
        AiPass.lock();
        l.direct = true;
        try { return ask(ship, weapon, kind); } finally { l.direct = false; AiPass.unlock(); }
    }
}
