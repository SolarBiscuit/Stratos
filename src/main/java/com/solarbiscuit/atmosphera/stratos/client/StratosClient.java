package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.lib.options.AtmosConfig;
import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lib.options.ChangeTier;
import com.solarbiscuit.atmosphera.stratos.Stratos;

/**
 * Stratos's client part: the "Stratos" settings page ({@code config/Atmosphera/stratos-client.toml}), the rain, the snow and
 * the sandstorms. Never loaded on a dedicated server.
 */
public final class StratosClient {
    public static AtmosConfig.FeatureSwitch rain;
    public static AtmosOption<Double> density;
    public static AtmosOption<Double> opacity;
    public static AtmosOption<Boolean> hardwareDepth;
    public static AtmosConfig.FeatureSwitch snow;
    public static AtmosOption<SnowStyle.Quality> snowQuality;
    public static AtmosOption<SnowStyle> snowStyle;
    public static AtmosOption<Double> snowDensity;
    public static AtmosOption<Double> snowSize;
    public static AtmosOption<Double> snowOpacity;
    public static AtmosOption<Double> snowSpeed;
    public static AtmosOption<Double> snowWind;
    public static AtmosOption<Double> snowBursts;
    public static AtmosOption<Double> snowSway;
    public static AtmosOption<Double> snowWhiteout;
    public static AtmosOption<Integer> snowClear;
    public static AtmosOption<Boolean> snowLamps;
    public static AtmosOption<Boolean> snowDust;
    public static AtmosOption<Boolean> snowHalfSize;
    public static AtmosOption<Boolean> snowPartTimers;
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
        config.section("rain", "Rain", "Rain: Stratos draws the rain on the GPU in place of vanilla's streaks.");
        config.cost("0.005 to 0.03 ms of GPU time while it rains, nothing in dry weather.");
        rain = config.featureSwitch("enabled", true, "Stratos rain",
                "Rain falls as fine streaks drawn on the graphics card, as heavy as the weather is (drizzle to "
                        + "downpour), slanted by the wind and stopped by roofs. Off under a shaderpack (it draws its own).");
        density = config.percent("density", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Rain density",
                "How many streaks fall at a given intensity (100% for the look; lower costs less).");
        opacity = config.percent("opacity", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Rain opacity", "How visible each streak is.");
        config.fileOnly(true);
        hardwareDepth = config.toggle("hardware_depth", true, ChangeTier.LIVE, "Hardware depth test",
                "Let the graphics card hide rain behind blocks before it is shaded. Off: each pixel looks the depth up, which "
                        + "costs more. The picture is the same.");
        config.fileOnly(false);
        snowOptions(config);
        // 0.7.0 (D9): sandstorms have a switch and options of their own; they followed the rain's before.
        config.section("sand", "Sandstorms", "Sandstorms: a rain spell over a desert or badlands blows sand, over a savanna or wasteland dust.");
        config.cost("about 0.06 ms of GPU time in a full storm, nothing otherwise.");
        sand = config.featureSwitch("enabled", true, "Sandstorms",
                "While it rains elsewhere, sand blows through deserts and badlands, and dust through savannas and wastelands: "
                        + "grains, a haze, gust fronts and walls of dust in the distance. Off under a shaderpack.");
        sandDensity = config.percent("density", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Sand density",
                "How many grains blow and how many walls of dust stand in the distance (lower costs less).");
        sandSpeed = config.percent("speed", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Sand speed",
                "How fast the grains and the gust fronts move. The wind only sets their direction.");
        sandLayers = config.choice("layers", SandLayers.GRIT, ChangeTier.LIVE, "Sand layers",
                "What a sandstorm is made of; each step adds to the one before.",
                "drifting grains only.", "also short streaks close by and sand hopping over the ground.",
                "also walls of dust in the distance.");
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
        server.wrapToggle(com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig.blizzardEffects,
                "weather.blizzard_effects", "Blizzard effects (server)", "In a blizzard (a thunderstorm where it snows), walking "
                        + "into the wind is up to 12% slower, in heavy snow up to 6%. Off: blizzards are only seen.");
        PrecipitationMap.register();
        RainRenderer.register();
        SnowPass.register();
        // 0.8.5 (SR-16): the pixel snow is cut from the pack's snow.png, so a new pack has it cut again
        net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.get().getModEventBus().addListener(
                (net.minecraftforge.client.event.RegisterClientReloadListenersEvent e) -> e.registerReloadListener(
                        (net.minecraft.server.packs.resources.ResourceManagerReloadListener) packs -> SnowSprites.release()));
        SandstormPass.register();
        SoftLayer.register();
        // 0.7.0 (SR-4): while Stratos is switched off in Atmosphera Home, every mod on this client falls back to vanilla's
        // weather levels; the server's kinds and intensities have no rain here to go with.
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener((com.solarbiscuit.atmosphera.lib.feature.ModuleToggled e) -> {
            if (e.is(Stratos.MOD_ID)) {
                com.solarbiscuit.atmosphera.lib.world.Weather.pauseSynced(!e.enabled());
                if (!e.enabled()) {
                    RainRenderer.release();
                    SnowPass.release();
                    SandstormPass.release();
                    PrecipitationMap.release();
                }
            }
        });
    }

    /** 0.8.0 (SR-11 and "Snow"): the snow's section. The quality is the presets'; the look is the player's. */
    private static void snowOptions(AtmosConfig config) {
        config.section("snow", "Snow", "Snow: Stratos draws the snow on the GPU in place of vanilla's, from flurries to blizzards.");
        config.cost("0.06 to 0.10 ms of GPU time in a full blizzard on a GeForce RTX 2080 Ti, less in light snow, nothing in dry weather.");
        snow = config.featureSwitch("enabled", true, "Stratos snow",
                "Snow falls as single flakes, as heavy as the weather is (flurries to blizzards), carried by the wind and stopped by "
                        + "roofs. On mountains rain turns to sleet and then to snow with height. Off: the game's own snow, also "
                        + "under a shaderpack.");
        config.cost("grows with the number of flakes; see \"Stratos snow\" for a blizzard's.");
        snowQuality = config.choice("quality", SnowStyle.Quality.MEDIUM, ChangeTier.LIVE, "Snow quality",
                "How many flakes fall in a blizzard and what else is drawn.",
                "6,000 flakes.", "14,000 flakes, with eddies in the gusts and light from lamps.",
                "24,000 flakes, also in the distance, and veils of snow in a blizzard.");
        snowStyle = config.choice("style", SnowStyle.STRATOS, ChangeTier.LIVE, "Snow style",
                "How the flakes look.",
                "soft, natural flakes in mixed sizes.", "hard-edged flakes from the resource pack's snow.",
                "six-armed flakes that turn and glint.", "few, big and fluffy.", "very many, very fine.");
        snowDensity = config.percent("density", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Snow amount",
                "How many flakes fall (lower costs less).");
        snowSize = config.percent("size", 1.0, 0.5, 2.0, ChangeTier.LIVE, "Flake size", "How thick the flakes are.");
        snowOpacity = config.percent("opacity", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Snow opacity", "How visible each flake is.");
        snowSpeed = config.percent("speed", 1.0, 0.25, 2.0, ChangeTier.LIVE, "Snow speed", "How fast the flakes fall.");
        snowWind = config.percent("wind", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Wind on snow",
                "How far the wind leans the falling snow. At most 30 degrees, whatever is set.");
        snowBursts = config.percent("bursts", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Gust flurries",
                "How strong the flurries in gusts of wind are: more flakes that swirl together. They grow with the wind.");
        snowSway = config.percent("sway", 1.0, 0.0, 2.0, ChangeTier.LIVE, "Flake sway", "How far each flake sways as it falls.");
        snowWhiteout = config.percent("whiteout", 1.0, 0.0, 1.5, ChangeTier.LIVE, "Blizzard haze",
                "How thick the white haze and the veils of heavy snow and blizzards are (0% turns them off). With Atmosphera, its fog "
                        + "takes the haze's place; it has an option of its own.");
        snowClear = config.slider("clear_zone", 1, 1, 4, 1, ChangeTier.LIVE, "Clear space around you",
                "Blocks around your eyes in which no flakes are drawn.");
        snowLamps = config.toggle("lamp_light", true, ChangeTier.LIVE, "Lamps light the snow",
                "Flakes near torches and lamps glow warm (Medium and High quality).");
        snowDust = config.toggle("diamond_dust", true, ChangeTier.LIVE, "Diamond dust",
                "On clear mornings in frozen land, fine ice crystals glitter in the air.");
        config.fileOnly(true);
        snowHalfSize = config.toggle("half_size", true, ChangeTier.LIVE, "Veils of snow in half size",
                "Draw veils of snow and the haze over them in half size, then fit them to the outlines in the picture. Only without "
                        + "Atmosphera's fog, which takes the haze's place.");
        snowPartTimers = config.toggle("part_timers", false, ChangeTier.LIVE, "Time each part of the snow",
                "For developers: while the library's GPU timers run, time veils, haze and flakes one by one. The timers cost time "
                        + "themselves.");
        config.fileOnly(false);
    }
}
