package com.solarbiscuit.atmosphera.stratos;

import com.solarbiscuit.atmosphera.lib.world.SandRule;
import com.solarbiscuit.atmosphera.lib.world.Weather;

/**
 * Sandstorms (0.4.0): a rain spell over dry land blows sand or dust instead. How strong each kind of weather makes them and
 * what they look like; shared by the client's sand pass and the server's effects. Where they blow is the library's
 * {@link SandRule} since 0.7.0 (this class held the rule before), so that every mod of the family agrees. Common code (no
 * client classes).
 */
public final class Sandstorm {
    /** The colors in the air: desert sand, badlands' red sand and the brown dust of savannas and wastelands. */
    private static final float[] SAND = {0.85f, 0.76f, 0.6f};
    private static final float[] RED_SAND = {0.84f, 0.65f, 0.49f};
    private static final float[] DUST = {0.66f, 0.55f, 0.42f};

    private Sandstorm() {
    }

    /** Copies the color of what blows into {@code out}, 3 floats. */
    public static void color(SandRule.Kind kind, float[] out) {
        System.arraycopy(switch (kind) {
            case RED_SAND -> RED_SAND;
            case DUST -> DUST;
            default -> SAND;
        }, 0, out, 0, 3);
    }

    /** How strong a sandstorm the weather kind makes, 0..1 (drizzle a dust haze, a storm the strongest). */
    public static float strength(Weather.Type type) {
        return switch (type) {
            case CLEAR -> 0f;
            case DRIZZLE -> 0.3f;
            case LIGHT_RAIN -> 0.5f;
            case RAIN -> 0.75f;
            case HEAVY_RAIN -> 0.95f;
            case STORM -> 1f;
        };
    }

    /** The share of a sandstorm's effects on players and mobs that a kind has: dust storms half (0.7.0, D6). */
    public static float effect(SandRule.Kind kind) {
        return switch (kind) {
            case NONE -> 0f;
            case SAND, RED_SAND -> 1f;
            case DUST -> 0.5f;
        };
    }

    /**
     * The change of a player's speed (a share, 0 to -0.12) for walking into the wind. {@code storm}: strength times
     * {@link #effect}; {@code into}: 1 straight into the wind, 0 or less with it; {@code wind}: its strength. In steps of
     * 2%: every change is sent to the player's client.
     */
    public static double slowdown(float storm, double into, float wind) {
        return step(-0.12 * storm * Math.max(0.0, Math.min(1.0, into)) * (0.6 + 0.4 * wind), 0.02);
    }

    /**
     * The change of a hostile mob's follow range (a share, 0 to -0.4). 0.7.0: it grows with the wind like the slowdown, in
     * steps of 4%, so a modifier is not replaced at every check.
     */
    public static double senseLoss(float storm, float wind) {
        return step(-0.4 * storm * (0.6 + 0.4 * wind), 0.04);
    }

    private static double step(double value, double size) {
        return Math.round(value / size) * size;
    }
}
