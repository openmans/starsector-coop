package coop.combat.live;

import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.ShipAPI;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Counts the shots one hull actually put into an engine, so a "my guns fire too fast" report reads
 * as one line instead of an argument.
 *
 * <p>Two numbers make the diagnosis, and they must be measured on the side that owns the truth:
 *
 * <ul>
 *   <li><b>Authority.</b> The real shots. Every projectile the engine holds whose
 *       {@code getSource()} is the piloted hull, counted once — so the number is per 5 s window and
 *       does not depend on how long a shot lives.</li>
 *   <li><b>Client.</b> The shots its <em>own</em> hull produced. A puppet arena draws the authority's
 *       shots as local projectile entities too ({@code CoopLiveCombatClient.applyProjSpawns} spawns
 *       them with {@code setDamageAmount(0f)} and {@code CollisionClass.NONE}), so "projectiles around
 *       the hull" is not the client's own fire. Zero damage is the marker: a streamed visual never
 *       carries damage, a locally fired shot does. {@code shotsLocal > 0} on a client therefore
 *       means its hull is firing on its own — the double-fire the suppression exists to prevent.</li>
 * </ul>
 *
 * <p>Counting is by object identity in a per-window set: a projectile that leaves the engine between
 * two frames is still counted once, and a long-lived missile is never counted twice.
 */
final class CoopFireRateProbe {

    /** The projectiles this window has already counted. Cleared by {@link #drain()}. */
    private final Set<CombatEntityAPI> counted = Collections.newSetFromMap(new IdentityHashMap<>());

    private int shots;

    /**
     * Takes this frame's projectiles into account.
     *
     * @param projectiles     the engine's list (null is an empty one)
     * @param source          the hull whose shots are being counted
     * @param ownShotsOnly    true on the client: skip the zero-damage visuals that carry the
     *                        authority's fire rather than this hull's
     */
    void sample(Collection<? extends DamagingProjectileAPI> projectiles, ShipAPI source, boolean ownShotsOnly) {
        if (projectiles == null || source == null) {
            return;
        }
        for (DamagingProjectileAPI p : projectiles) {
            if (p == null || counted.contains(p)) {
                continue;
            }
            boolean mine;
            try {
                mine = p.getSource() == source;
            } catch (RuntimeException | LinkageError ignored) {
                mine = false; // an entity the engine refuses to describe is not a shot
            }
            if (!mine || !counted.add(p)) {
                continue;
            }
            if (ownShotsOnly && !carriesDamage(p)) {
                continue;
            }
            shots++;
        }
    }

    private static boolean carriesDamage(DamagingProjectileAPI p) {
        try {
            return p.getDamageAmount() > 0f;
        } catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }

    /** The count since the previous drain, and a fresh window. */
    int drain() {
        int value = shots;
        shots = 0;
        counted.clear();
        return value;
    }

    /**
     * The one line the next live report is grepped for: one per 5 s, per hull, on both sides.
     * {@code shotsLocal} is {@code -1} on the authority, which cannot answer for the client's own
     * engine — it only has the real shots, which is {@code shotsAuthority}.
     */
    static String line(int seatNetId, int shotsLocal, int shotsAuthority,
                       float weaponTimeMult, float engineTimeMult) {
        return "Coop fire rate: netId=" + seatNetId
                + " shotsLocal=" + shotsLocal
                + " shotsAuthority=" + shotsAuthority
                + " weaponTimeMult=" + round(weaponTimeMult)
                + " engineTimeMult=" + round(engineTimeMult);
    }

    /** Two decimals: enough to see a 2x-ified clock, short enough for a log line. */
    static String round(float value) {
        if (!Float.isFinite(value)) {
            return "1.0";
        }
        return String.valueOf(Math.round(value * 100f) / 100f);
    }
}
