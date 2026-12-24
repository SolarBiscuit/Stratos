package com.solarbiscuit.atmosphera.stratos;

import com.solarbiscuit.atmosphera.lib.world.Weather;

/**
 * Blizzards on the server (0.8.0): how strong each kind of weather makes one where it snows. The client's picture has rules of its
 * own ({@code Snowfall}); this is for the effects. Common code (no client classes).
 */
public final class Blizzard {
    private Blizzard() {
    }

    /** 0 for ordinary snow, 0.5 for heavy snow, 1 for a blizzard (a thunderstorm where it snows). */
    public static float strength(Weather.Type type) {
        return switch (type) {
            case HEAVY_RAIN -> 0.5f;
            case STORM -> 1f;
            default -> 0f;
        };
    }
}
