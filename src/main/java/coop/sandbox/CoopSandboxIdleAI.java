package coop.sandbox;

import com.fs.starfarer.api.combat.ShipAIConfig;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;

/**
 * R11: the "AI off" state of a sandbox hull.
 *
 * <p>A hull nobody is flying is normally flown by the game's combat AI, which means a hull the player
 * spawned as a test target starts manoeuvring and shooting on its own. "AI off" has to mean exactly
 * that: no commands, no fire, no shield changes. The engine only accepts a {@link ShipAIPlugin}, so
 * this is a plugin that does nothing - the smallest honest implementation.
 *
 * <p>It owns a {@link ShipwideAIFlags} and a {@link ShipAIConfig} because the engine reads both off
 * the AI object and a null there is a crash, not a quiet ship. Installing it also stops the hull: a
 * target that keeps drifting from its spawn is not parked, and a test that has to chase its target
 * is not a test.
 */
public final class CoopSandboxIdleAI implements ShipAIPlugin {

    private final ShipwideAIFlags flags = new ShipwideAIFlags();
    private final ShipAIConfig config = new ShipAIConfig();

    public CoopSandboxIdleAI(ShipAPI ship) {
        if (ship != null) {
            try {
                ship.getVelocity().set(0f, 0f);
                ship.setAngularVelocity(0f);
            } catch (RuntimeException | LinkageError ignored) {
                // A hull that refuses to stop still refuses to fire; the toggle has done its job.
            }
        }
    }

    @Override
    public void setDoNotFireDelay(float amount) {
    }

    @Override
    public void forceCircumstanceEvaluation() {
    }

    @Override
    public void advance(float amount) {
        // Deliberately empty: no movement, no fire, no system, no vent.
    }

    @Override
    public boolean needsRefit() {
        return false;
    }

    @Override
    public ShipwideAIFlags getAIFlags() {
        return flags;
    }

    @Override
    public void cancelCurrentManeuver() {
    }

    @Override
    public ShipAIConfig getConfig() {
        return config;
    }
}
