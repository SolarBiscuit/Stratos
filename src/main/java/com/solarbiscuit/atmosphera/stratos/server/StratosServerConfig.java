package com.solarbiscuit.atmosphera.stratos.server;

import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/**
 * {@code config/Atmosphera/stratos-server.toml}: the weather model's settings. Common config (Forge's COMMON type), so
 * the integrated server of a singleplayer world reads it too. Nothing here touches client classes.
 */
public final class StratosServerConfig {
    public static ForgeConfigSpec.BooleanValue model;
    public static ForgeConfigSpec.DoubleValue drizzle;
    public static ForgeConfigSpec.DoubleValue lightRain;
    public static ForgeConfigSpec.DoubleValue heavyRain;
    public static ForgeConfigSpec.DoubleValue contrast;
    public static ForgeConfigSpec.BooleanValue sandstormEffects;
    public static ForgeConfigSpec.BooleanValue fieldEnabled;
    public static ForgeConfigSpec.ConfigValue<java.util.List<? extends String>> fieldDimensions;
    public static ForgeConfigSpec.IntValue tileBudget;
    public static ForgeConfigSpec.IntValue maxTiles;
    private static ForgeConfigSpec spec;
    /** 0.4.4: kept from Forge's load event, so {@code /stratos reload} can re-read the file itself. */
    private static volatile ModConfig config;

    private StratosServerConfig() {
    }

    public static void register() {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        b.comment("Stratos's weather model (server side; in singleplayer, the world's own server).").push("weather");
        model = b.comment("Decide a kind and intensity for each rain spell and send them to clients. Off: clients "
                + "fall back to vanilla's rain and thunder levels.").define("model", true);
        drizzle = b.comment("Share of rain spells that are drizzle (the rest is split as below; rain takes what is left).")
                .defineInRange("drizzle_share", 0.2, 0.0, 1.0);
        lightRain = b.comment("Share of rain spells that are light rain.").defineInRange("light_rain_share", 0.3, 0.0, 1.0);
        heavyRain = b.comment("Share of rain spells that are heavy rain. Thunder is always a storm.")
                .defineInRange("heavy_rain_share", 0.15, 0.0, 1.0);
        contrast = b.comment("How patchy the rain is: 0 the same everywhere, 1 heavy and light cells side by side "
                + "(about a kilometre across, drifting with the spell).").defineInRange("regional_contrast", 0.35, 0.0, 1.0);
        sandstormEffects = b.comment("0.4.0: in a sandstorm (a rain spell over a dry sandy biome), walking into the wind is "
                + "up to 12% slower and hostile mobs within 64 blocks of the player lose up to 40% of their follow range. "
                + "Off: sandstorms are only seen.").define("sandstorm_effects", true);
        b.pop();
        b.comment("0.5.0: the synoptic cloud field. The server grows, moves and dissolves clouds over the land round "
                + "each player and sends them to clients with Atmosphera 0.16.0 or newer, so every player sees the same sky. "
                + "Saved per dimension in data/stratos_field.dat.").push("field");
        fieldEnabled = b.comment("Run the cloud field. Off: clients draw their own clouds as before.")
                .define("enabled", true);
        fieldDimensions = b.comment("Dimensions with a cloud field (they need a sky). Read when a dimension loads.")
                .defineListAllowEmpty(java.util.List.of("dimensions"), () -> java.util.List.of("minecraft:overworld"),
                        o -> o instanceof String s && net.minecraft.resources.ResourceLocation.isValidResourceLocation(s));
        tileBudget = b.comment("Tiles (2 km across) stepped every second, nearest to a player first. Beyond this, and "
                + "always for the margin tiles outside every player's view, tiles step every second second. About 9-16 "
                + "view tiles and 16-20 margin tiles per player, fewer where players are close together.")
                .defineInRange("tile_budget", 512, 16, 4096);
        maxTiles = b.comment("At most this many tiles are kept (the farthest are dropped and later re-grown); also the "
                + "most saved. 1024 tiles is about 1 MB on disk.").defineInRange("max_tiles", 1024, 16, 8192);
        b.pop();
        spec = b.build();
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, spec,
                com.solarbiscuit.atmosphera.lib.options.AtmosPaths.relative("stratos-server.toml"));
        FMLJavaModLoadingContext.get().getModEventBus().addListener((ModConfigEvent.Loading e) -> {
            if (e.getConfig().getSpec() == spec) {
                config = e.getConfig();
            }
        });
    }

    /**
     * 0.4.4 (B1): re-reads stratos-server.toml from disk now. Forge's file watcher did not apply a saved edit in the
     * 2026-11-16 server test (no reload logged), so {@code /stratos reload} no longer relies on it. Values out of range
     * are corrected and written back, as Forge does. Returns false when the file is not loaded or could not be read.
     */
    public static boolean reloadFromDisk() {
        ModConfig c = config;
        if (c == null || !(c.getConfigData() instanceof CommentedFileConfig file)) {
            return false;
        }
        try {
            file.load();
            if (spec.correct(file) > 0) {
                file.save();
            }
            spec.afterReload();
            return true;
        } catch (RuntimeException e) {
            com.solarbiscuit.atmosphera.stratos.Stratos.LOGGER.warn("Could not reload stratos-server.toml: {}", e.toString());
            return false;
        }
    }

    public static boolean loaded() {
        return spec != null && spec.isLoaded();
    }
}
