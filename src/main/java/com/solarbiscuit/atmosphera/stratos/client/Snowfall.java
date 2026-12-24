package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.lib.world.Weather;

/**
 * The arithmetic of falling snow that needs no game (0.8.0): what each kind of weather makes of it, the wind's lean, the gusts
 * and the number of flakes. Pure functions, tested by the family's unit tests. The drift wraps as the sand's does
 * ({@link SandMotion#DRIFT_WRAP}).
 */
public final class Snowfall {
    /** 30 degrees off vertical at most (its tangent: blocks sideways for each block of fall), whatever the wind and options. */
    public static final float MAX_LEAN = 0.5773f;
    /** Flakes drawn at most, whatever the options. */
    public static final int MAX_FLAKES = 48000;
    /** The boxes the flakes repeat in, width and height in blocks. The same as {@code SNOW_BOX} in the shader. */
    static final int[][] BOXES = {{24, 24}, {48, 32}, {96, 48}};

    private Snowfall() {
    }

    /** The share of a blizzard's flakes: flurries, steady snow, heavy snow, blizzard. */
    public static float amount(Weather.Type type) {
        return switch (type) {
            case CLEAR -> 0f;
            case DRIZZLE -> 0.14f;
            case LIGHT_RAIN -> 0.28f;
            case RAIN -> 0.5f;
            case HEAVY_RAIN -> 0.78f;
            case STORM -> 1f;
        };
    }

    /** How much of a whiteout it makes, 0 to 1. */
    public static float whiteout(Weather.Type type) {
        return switch (type) {
            case CLEAR, DRIZZLE -> 0f;
            case LIGHT_RAIN -> 0.06f;
            case RAIN -> 0.2f;
            case HEAVY_RAIN -> 0.5f;
            case STORM -> 1f;
        };
    }

    /** Blocks a second the flakes fall. */
    public static float pace(Weather.Type type) {
        return switch (type) {
            case CLEAR, DRIZZLE -> 1.0f;
            case LIGHT_RAIN -> 1.15f;
            case RAIN -> 1.4f;
            case HEAVY_RAIN -> 1.9f;
            case STORM -> 3.2f;
        };
    }

    /**
     * Blocks sideways for each block of fall. {@code strength} and {@code gust}: the wind's, 0 to 1; {@code style} and
     * {@code influence}: factors. The limit comes last, so no option goes past it.
     */
    public static float lean(float strength, float gust, float style, float influence) {
        float lean = (0.04f + 0.5f * strength * (0.4f + 0.6f * strength) + 0.12f * gust) * style * influence;
        return Math.max(0f, Math.min(MAX_LEAN, lean));
    }

    /** How strong the bursts in the gust fronts are, 0 to 1.5: the stronger the wind, the larger the flurries. */
    public static float bursts(float strength, float gust, float option) {
        return Math.max(0f, Math.min(1.5f, (0.1f + 0.6f * strength + 0.3f * gust) * option));
    }

    public static int count(int flakes, float amount, float style, float density) {
        return (int) Math.max(0f, Math.min(MAX_FLAKES, flakes * amount * style * density));
    }

    /** The end of a box's flakes in the list of all: the near box has more than its share, since there each flake shows. */
    public static int boxEnd(int count, int boxes, int box) {
        if (box >= boxes - 1) {
            return count;
        }
        float share = boxes == 2 ? 0.42f : box == 0 ? 0.3f : 0.65f;
        return (int) (count * share);
    }

    /** How far a clear, cold morning lets ice glitter in the air, 0 to 1: from sunrise until the sun is some way up. */
    public static float morning(long dayTime) {
        long time = Math.floorMod(dayTime, 24000L);
        float t = time > 12000L ? time - 24000L : time;
        return smooth(-300f, 500f, t) * (1f - smooth(3000f, 4500f, t));
    }

    private static float smooth(float a, float b, float x) {
        float t = Math.max(0f, Math.min(1f, (x - a) / (b - a)));
        return t * t * (3f - 2f * t);
    }
}
