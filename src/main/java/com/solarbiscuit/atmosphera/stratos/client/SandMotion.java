package com.solarbiscuit.atmosphera.stratos.client;

/**
 * The arithmetic of blowing sand and slanted rain that needs no game (0.7.0): the drift's wrap, the gust fronts and the
 * slant's limit. {@link SandGlsl#COMMON} repeats {@link #band} for the shaders. Pure functions, tested by the family's unit
 * tests.
 */
public final class SandMotion {
    /**
     * The drift wraps at this many blocks. A grain drifts at 0.75 to 1.25 times it in steps of 1/8, a dust wall at 0.65
     * times it; 3840 times each of those is a whole number of grain tiles (48 blocks) or wall tiles (192), so the wrap
     * moves nothing.
     */
    public static final double DRIFT_WRAP = 3840.0;
    public static final double GRAIN_TILE = 48.0;
    public static final double WALL_TILE = 192.0;
    public static final double WALL_SPEED = 0.65;
    /** Blocks from one gust front to the next. */
    public static final double BAND_SPACING = 96.0;
    /** Fronts that differ in depth before they repeat: the phase wraps here. */
    public static final double BAND_CYCLES = 64.0;
    /** Blocks a second a front moves: about three a minute pass a standing player. */
    public static final double BAND_SPEED = 4.8;
    /** SR-10: rain at most 15 degrees off vertical (its tangent: blocks sideways for each block of fall). */
    public static final float MAX_RAIN_SLANT = 0.268f;

    private SandMotion() {
    }

    public static double wrap(double v, double m) {
        return v - Math.floor(v / m) * m;
    }

    /**
     * The fronts' phase at the camera after a frame, in fronts (0 to {@link #BAND_CYCLES}). {@code along}: how far the
     * camera moved downwind (blocks). The phase is kept at the camera, so a turn of the wind swings the fronts around the
     * viewer instead of moving them past.
     */
    public static double bandPhase(double phase, double along, double seconds, double speed) {
        return wrap(phase + (along - BAND_SPEED * speed * seconds) / BAND_SPACING, BAND_CYCLES);
    }

    /**
     * How deep in a gust front a phase is, 0 to 1. Each front is 24 to 48 blocks deep, its downwind face sharp and its
     * tail long. The same as {@code sand_band} in the shaders.
     */
    public static float band(double phase) {
        double wrapped = wrap(phase, BAND_CYCLES);
        double index = Math.floor(wrapped);
        float x = (float) (wrapped - index);
        double h = index * 0.61803398875;
        float depth = 0.25f + 0.25f * (float) (h - Math.floor(h));
        float low = 0.5f - 0.5f * depth;
        float high = 0.5f + 0.5f * depth;
        return smooth(low, low + 0.6f * depth, x) * (1f - smooth(high - 0.06f, high, x));
    }

    /** The rain's slant from the wind, before each streak's own variation; the shader limits the result once more. */
    public static float rainSlant(float strength, float gust, float kind) {
        float slant = MAX_RAIN_SLANT * 0.8f * (0.17f + 0.61f * strength + 0.22f * gust) * kind;
        return Math.max(0f, Math.min(MAX_RAIN_SLANT, slant));
    }

    /**
     * SR-9: how much of the storm's haze reaches a place under a roof, 0 to 1. {@code open} of the eight directions around
     * the eye lead to open sky within a few blocks; {@code skyLight} is the sky light at the eye (0 to 15). A ruin or an
     * overhang stays in the storm, a house with one open door, a deep porch or a cave does not.
     */
    public static float openness(int open, int skyLight) {
        return smooth(0.1f, 0.5f, open / 8f) * Math.max(0f, Math.min(1f, skyLight / 12f));
    }

    private static float smooth(float a, float b, float x) {
        float t = Math.max(0f, Math.min(1f, (x - a) / (b - a)));
        return t * t * (3f - 2f * t);
    }
}
