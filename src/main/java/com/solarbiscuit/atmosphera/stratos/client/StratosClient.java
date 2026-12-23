package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.lib.options.AtmosConfig;
import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lib.options.ChangeTier;
import com.solarbiscuit.atmosphera.stratos.Stratos;

/**
 * Stratos's client part: the "Stratos" settings page ({@code config/Atmosphera/stratos-client.toml}), the rain and the
 * sandstorms. Never loaded on a dedicated server.
 */
public final class StratosClient {
    public static AtmosConfig.FeatureSwitch rain;
    public static AtmosOption<Double> density;
    public static AtmosOption<Double> opacity;
    public static AtmosOption<Boolean> hardwareDepth;
    public static AtmosConfig.FeatureSwitch sand;
    public static AtmosOption<Double> sandDensity;
    public static AtmosOption<Double> sandSpeed;
    public static AtmosOption<SandLayers> sandLayers;
    public static AtmosOption<Double> sandHaze;
    public static AtmosOption<Boolean> sandHalfSize;
    public static AtmosOption<Boolean> sandPartTimers;

    /** What a sandstorm is drawn from; each step adds to the one before. */
    public enum SandLayers {
        /** Drifting grains (and the haze). */
        GRAINS,
        /** Grains close by as short streaks, and sand hopping over the ground. */
        GRIT,
        /** Walls of dust in the distance. */
        WALLS
    }

    private StratosClient() {
    }

    public static void init() {
        AtmosConfig config = AtmosConfig.create(Stratos.MOD_ID, "Stratos");
        config.section("rain", "Rain", "Rain: Stratos draws the rain on the GPU in place of vanilla's streaks (snow stays vanilla's).");
        rain = config.featureSwitch("enabled", true, "Stratos rain",
                "Rain falls as fine streaks drawn on the graphics card, as heavy as the weather is (drizzle to "
                        + "downpour), slanted by the wind and stopped by roofs. Off under a shaderpack (it draws its own).");
        density = config.percent("density", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Rain density",
                "How many streaks fall at a given intensity (100% for the look; lower costs less).");
        opacity = config.percent("opacity", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Rain opacity", "How visible each streak is.");
        config.fileOnly(true);
        hardwareDepth = config.toggle("hardware_depth", true, ChangeTier.LIVE, "Hardware depth test",
                "Let the graphics card hide rain behind blocks before it is shaded. Off: each pixel looks the depth up, as "
                        + "before 0.7.0. The picture is the same.");
        config.fileOnly(false);
        // 0.7.0 (D9): sandstorms have a switch and options of their own; they followed the rain's before.
        config.section("sand", "Sandstorms", "Sandstorms: a rain spell over a desert or badlands blows sand, over a savanna or wasteland dust.");
        sand = config.featureSwitch("enabled", true, "Sandstorms",
                "While it rains elsewhere, sand blows through deserts and badlands, and dust through savannas and wastelands: "
                        + "grains, a haze, gust fronts and walls of dust in the distance. Off under a shaderpack.");
        sandDensity = config.percent("density", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Sand density",
                "How many grains blow and how many walls of dust stand in the distance (lower costs less).");
        sandSpeed = config.percent("speed", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Sand speed",
                "How fast the grains and the gust fronts move. The wind only sets their direction.");
        sandLayers = config.choice("layers", SandLayers.GRIT, ChangeTier.LIVE, "Sand layers",
                "Grains: drifting grains only. Grit: also short streaks close by and sand hopping over the ground. Walls: also "
                        + "walls of dust in the distance.");
        sandHaze = config.percent("haze", 1.0, 0.0, 1.5, ChangeTier.LIVE, "Sandstorm haze",
                "How thick the tan haze of a sandstorm is (0% turns it off). Atmosphera's own sandstorm fog is not changed.");
        config.fileOnly(true);
        sandHalfSize = config.toggle("half_size", true, ChangeTier.LIVE, "Walls of dust in half size",
                "Draw walls of dust and the haze behind them in half size, then fit them to the outlines in the picture. Off: "
                        + "in full size, which costs more and looks the same.");
        sandPartTimers = config.toggle("part_timers", false, ChangeTier.LIVE, "Time each part of a sandstorm",
                "For developers: while the library's GPU timers run, time walls, haze and grains one by one. The timers cost time "
                        + "themselves.");
        config.fileOnly(false);
        config.register();
        // 0.3.1: the weather model's server settings, shown to the host of a singleplayer or LAN world.
        AtmosConfig server = AtmosConfig.serverView(Stratos.MOD_ID, "Stratos");
        server.wrapToggle(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.model, "weather.model",
                "Weather model (server)", "Decide a kind and intensity for each rain spell in this world. Off: vanilla's "
                        + "rain and thunder levels.");
        server.wrapPercent(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.drizzle, 0.0, 1.0,
                "weather.drizzle_share", "Drizzle share", "Share of rain spells that are drizzle.");
        server.wrapPercent(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.lightRain, 0.0, 1.0,
                "weather.light_rain_share", "Light rain share", "Share of rain spells that are light rain.");
        server.wrapPercent(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.heavyRain, 0.0, 1.0,
                "weather.heavy_rain_share", "Heavy rain share", "Share of rain spells that are heavy rain (thunder is always a storm).");
        server.wrapPercent(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.contrast, 0.0, 1.0,
                "weather.regional_contrast", "Regional contrast", "How patchy the rain is: 0% the same everywhere, 100% "
                        + "heavy and light cells side by side.");
        server.wrapToggle(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.sandstormEffects,
                "weather.sandstorm_effects", "Sandstorm effects (server)", "In a sandstorm (rain over a dry sandy biome), "
                        + "walking into the wind is up to 12% slower and hostile mobs nearby lose up to 40% of their follow "
                        + "range; dust storms do half of it. Off: sandstorms are only seen.");
        PrecipitationMap.register();
        RainRenderer.register();
        SandstormPass.register();
        // 0.7.0 (SR-4): while Stratos is switched off in Atmosphera Home, every mod on this client falls back to vanilla's
        // weather levels; the server's kinds and intensities have no rain here to go with.
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener((com.solarbiscuit.atmosphera.lib.feature.ModuleToggled e) -> {
            if (e.is(Stratos.MOD_ID)) {
                com.solarbiscuit.atmosphera.lib.world.Weather.pauseSynced(!e.enabled());
                if (!e.enabled()) {
                    RainRenderer.release();
                    SandstormPass.release();
                    PrecipitationMap.release();
                }
            }
        });
    }
}
