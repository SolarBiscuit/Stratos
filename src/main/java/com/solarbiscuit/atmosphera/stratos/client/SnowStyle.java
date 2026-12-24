package com.solarbiscuit.atmosphera.stratos.client;

/**
 * How the snow looks and moves (0.8.0, {@code snow.style}). One renderer draws them all: a style is a shape in the pixel shader
 * and a set of factors on size, number, fall, sway and wind.
 */
public enum SnowStyle {
    /** Soft, natural flakes in mixed sizes. */
    STRATOS(1f, 1f, 1f, 1f, 1f, 0.35f),
    /** Hard-edged flakes on a pixel grid, cut from the resource pack's {@code snow.png} ({@link SnowSprites}). */
    PIXEL(0.95f, 0.8f, 1f, 0.6f, 0.9f, 0f),
    /** Six-armed flakes that turn and glint; points of light in the distance. */
    CRYSTAL(1.3f, 0.7f, 0.8f, 0.8f, 0.9f, 0f),
    /** Few, big and fluffy, on a slow, wide sway. */
    STORYBOOK(2f, 0.35f, 0.6f, 1.8f, 0.6f, 0f),
    /** Very many, very fine, the first to follow the wind; short streaks in a blizzard. */
    POWDER(0.55f, 1.6f, 1.1f, 0.5f, 1.4f, 1f);

    final float size;
    final float count;
    final float fall;
    final float sway;
    final float wind;
    /** How much longer than wide a flake gets along its way in a full blizzard (1: twice as long). */
    final float streak;

    SnowStyle(float size, float count, float fall, float sway, float wind, float streak) {
        this.size = size;
        this.count = count;
        this.fall = fall;
        this.sway = sway;
        this.wind = wind;
        this.streak = streak;
    }

    /** What the snow is drawn from ({@code snow.quality}). */
    public enum Quality {
        /** Flakes near by, and a haze in a blizzard. */
        LOW(6000, 2, false, false, false),
        /** More flakes, eddies in the gusts, light from lamps. */
        MEDIUM(14000, 2, true, true, false),
        /** Also flakes in the distance and veils of snow. */
        HIGH(24000, 3, true, true, true);

        /** Flakes in a full blizzard at 100% density. */
        final int flakes;
        /** Boxes of flakes round the camera: 24, 48 and 96 blocks wide. */
        final int shells;
        final boolean eddies;
        final boolean lamps;
        final boolean veils;

        Quality(int flakes, int shells, boolean eddies, boolean lamps, boolean veils) {
            this.flakes = flakes;
            this.shells = shells;
            this.eddies = eddies;
            this.lamps = lamps;
            this.veils = veils;
        }
    }
}
