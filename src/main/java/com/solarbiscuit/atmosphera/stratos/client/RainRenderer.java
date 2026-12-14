package com.solarbiscuit.atmosphera.stratos.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.GpuTimers;
import com.solarbiscuit.atmosphera.lib.gpu.PostPasses;
import com.solarbiscuit.atmosphera.lib.gpu.PostProgram;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import com.solarbiscuit.atmosphera.stratos.Sandstorm;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.extensions.IForgeDimensionSpecialEffects;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;

/**
 * The rain (0.2.0 "Fall"): one instanced draw of thin streaks, built and animated in the vertex shader, so the CPU
 * builds no vertices (vanilla rebuilds up to about 1,800 quads a frame on the render thread).
 * <ul>
 *   <li>Each streak's place is a hash of its index in a 48x48-block tile that wraps round the camera, fixed in the
 *   world, so the rain does not slide as you walk; it falls through a 44-block column above and below the eye.</li>
 *   <li>How many streaks: the Weather service's intensity (drizzle a few, a downpour many), times the density option.</li>
 *   <li>Slant: the shared wind ({@code Wind.sample}, Gale's when installed), so Gale's tilt of vanilla's rain is not
 *   needed for these streaks.</li>
 *   <li>Roofs: a streak below the column's rain top (the library's column field) is not drawn; the scene's depth
 *   hides streaks behind terrain. 0.5.4: decided once per streak in the vertex shader where the column field settles
 *   it (a streak under a roof is not drawn at all, one in the open skips the test in its pixels).</li>
 *   <li>The streak's alpha profile comes from the resource pack's {@code rain.png}, so rain packs still change it.</li>
 * </ul>
 * Vanilla still draws snow, and its rain where Stratos does not. 0.5.4: while Stratos drew the rain last frame and no
 * column vanilla would fill with snow is near, vanilla's whole weather loop is skipped ({@link #ownsAllPrecipitation});
 * near snow only its rain columns are ({@link #replacesVanilla}). The far rain is Atmosphera's rain shafts under raining
 * clouds. Splash particles and sounds stay vanilla's ({@code tickRain}), so particle mods see the same particles as
 * without Stratos. Off under a shaderpack (the feature defers).
 */
public final class RainRenderer {
    private static final ResourceLocation RAIN = new ResourceLocation("textures/environment/rain.png");
    /** 0.4.0: heavy rain and storms draw more streaks (12000 before). */
    private static final int MAX_STREAKS = 16000;
    /**
     * Sand grains at full sandstorm, before the density option. 0.5.1 (SR-2): 2000 round grains (was 6000 streaks,
     * which read as rain); the haze carries the storm's density.
     */
    private static final int SAND_GRAINS = 2000;
    /**
     * 0.5.4: the sand's drift wraps at this many blocks. Each grain drifts at 0.75 to 1.25 times it in steps of 1/8,
     * and 384 times any of those is a whole number of 48-block tiles, so the wrap moves no grain.
     */
    private static final double SAND_WRAP = 384.0;
    /** 0.4.0: the sandstorm's strength here, eased over about 5 s. */
    private static float sandLevel;
    private static AtmosFeature feature;
    /** 0.4.3: the shared post-program holder (lib 0.11.0). 0.5.4: the vertex stage reads the column field too. */
    private static final PostProgram PROGRAM = new PostProgram(Stratos.LOGGER, "Stratos rain", "Stratos rain",
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + RainRenderer.VERTEX,
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + RainRenderer.FRAGMENT,
            "u_Depth", "u_Rain", "atmos_ColumnField", "u_ViewProj", "u_Cam", "u_Wind", "u_Col", "u_Kind", "u_Drift");
    private static int vao;
    /** 0.5.4: the program whose samplers are set (they never change, so once per compile; was every frame). */
    private static int samplersSet;
    /** The frame this pass last drew rain. 0.5.4: rain only (was any draw, so sand alone hid vanilla's rain nearby). */
    private static long rainFrame = -1;
    private static final Weather.Sample WEATHER = new Weather.Sample();
    private static final WindVector WIND = new WindVector();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static final BlockPos.MutableBlockPos SNOW_POS = new BlockPos.MutableBlockPos();
    private static final Object COLUMN_OWNER = new Object();

    // 0.5.4: the climate at the camera, read 4 times a second or after a 2-block move (was every frame).
    private static float probeAge = Float.MAX_VALUE;
    private static double probeX, probeY, probeZ;
    private static Biome.Precipitation precipitation = Biome.Precipitation.NONE;
    private static boolean sandy;
    /** The colour of the last sandy biome probed, so sand leaving a desert keeps its colour while it settles. */
    private static final float[] SAND_COLOUR = new float[3];
    /** 0.5.4: the sand's drift along the wind so far, added up here (blocks, wrapped at {@link #SAND_WRAP}). */
    private static double sandDriftX, sandDriftZ;

    // 0.5.4: vanilla's snow near the camera, by vanilla's own rule, two rows of its box a frame.
    private static int snowRow;
    /** Rows checked in a row without snow; 0 after snow, a jump of the camera or a frame without rain. */
    private static int cleanRows;
    private static int sweepSpan = 1;
    private static double sweepX, sweepZ;
    private static Class<?> effectsClass;
    private static boolean effectsOwnWeather;
    private static boolean hybridAquatic;

    private RainRenderer() {
    }

    static void register() {
        feature = AtmosFeature.builder(Stratos.MOD_ID, "rain")
                .provides(Capability.POST_PROCESS)
                .uses(AtmosFeature.Uses.WORLD_PASS)
                .switchedBy(StratosClient.rain)
                .register();
        PostPasses.register(feature, PostPasses.Stage.CLOUDS, 20, "stratos_rain", RainRenderer::render);
        com.solarbiscuit.atmosphera.lib.options.AtmosReload.register(Stratos.MOD_ID, RainRenderer::release);
        // 0.5.4: nothing carried into the next level (the sand of a desert drew in the Nether for a few seconds).
        AtmosClient.onLeaveLevel(RainRenderer::leaveLevel);
        SAND_COLOUR[0] = 0.85f;
        SAND_COLOUR[1] = 0.76f;
        SAND_COLOUR[2] = 0.6f;
        // 0.5.6: through the lib, which also answers outside the game (the offline shader check stopped here since 0.5.4).
        hybridAquatic = com.solarbiscuit.atmosphera.lib.compat.AtmosCompat.isLoadedAny("hybrid_aquatic");
    }

    /**
     * Whether vanilla's rain columns should be left out this frame: the pass drew the rain last frame or this one.
     * Render thread.
     */
    public static boolean replacesVanilla() {
        return feature != null && feature.isActive() && AtmosClient.frame() - rainFrame <= 1;
    }

    /**
     * 0.5.4: whether vanilla's whole {@code renderSnowAndRain} can be skipped: Stratos drew the rain, and vanilla would
     * draw nothing else here. Not while any column within reach of vanilla's loop gets snow (checked by vanilla's rule
     * over two full sweeps), while the dimension draws its own weather (Forge's {@code renderSnowAndRain} hook), or below
     * sea level with Hybrid Aquatic (its marine snow hooks the same method). Skipping saves vanilla's 441 biome and
     * height reads and as many random-generator allocations a frame. Render thread.
     */
    public static boolean ownsAllPrecipitation() {
        if (cleanRows < 2 * sweepSpan || !replacesVanilla()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) {
            return false;
        }
        if (hybridAquatic && mc.gameRenderer.getMainCamera().getPosition().y < level.getSeaLevel()) {
            return false;
        }
        return !ownWeather(level.effects());
    }

    /** True when the dimension's effects override Forge's weather hook (once per effects class, by reflection). */
    private static boolean ownWeather(DimensionSpecialEffects effects) {
        Class<?> type = effects.getClass();
        if (type != effectsClass) {
            boolean own;
            try {
                own = type.getMethod("renderSnowAndRain", ClientLevel.class, int.class, float.class, LightTexture.class,
                        double.class, double.class, double.class).getDeclaringClass() != IForgeDimensionSpecialEffects.class;
            } catch (ReflectiveOperationException | RuntimeException e) {
                own = true;
            }
            effectsClass = type;
            effectsOwnWeather = own;
        }
        return effectsOwnWeather;
    }

    private static void render(PostPasses.Context ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || PROGRAM.failed() || Minecraft.useShaderTransparency()) {
            cleanRows = 0;
            return;
        }
        float partial = ctx.partialTick();
        float rain = level.getRainLevel(partial);
        float dt = (float) Math.min(0.25, Math.max(0.0, AtmosClock.deltaSeconds()));
        boolean sky = level.dimensionType().hasSkyLight();
        if (!sky || (rain <= 0.01f && sandLevel <= 0.01f)) {
            // 0.5.2 (PF-STR-1): clear weather and no sand left: the sand target below is 0 whatever the biome or
            // wind, so skip the biome, weather and wind reads (every frame in fair weather) and only ease the sand out.
            // 0.5.4: no weather at all where the sky has no light (the Nether, the End).
            sandLevel = sky ? AtmosMath.approach(sandLevel, 0f, dt, 5f) : 0f;
            probeAge = Float.MAX_VALUE;
            cleanRows = 0;
            return;
        }
        Vec3 camera = ctx.camera();
        probeClimate(level, camera, dt);
        Weather.current(level, partial, WEATHER);
        Weather.Type kind = WEATHER.modelled ? WEATHER.type : Weather.Type.RAIN;
        Wind.sample(level, camera.x, camera.y, camera.z, partial, WIND);
        // 0.4.0: a rain spell over a dry sandy biome blows sand (Sandstorm), eased in and out over about 5 s. 0.5.4:
        // out of the sandy biome it settles over about 2 s (it stopped at the border).
        float sandTarget = sandy && rain > 0.01f
                ? Sandstorm.strength(kind) * (0.6f + 0.4f * WIND.strength) * Math.min(1f, rain * 1.5f)
                : 0f;
        sandLevel = AtmosMath.approach(sandLevel, sandTarget, dt, sandy ? 5f : 2f);
        boolean drawRain = rain >= 0.01f && precipitation == Biome.Precipitation.RAIN;
        boolean drawSand = sandLevel > 0.01f;
        if (drawSand) {
            driftSand(dt);
        }
        if ((!drawRain && !drawSand) || mc.gameRenderer.getMainCamera().getFluidInCamera() != FogType.NONE) {
            // Snow (or a dry biome with no storm) here: vanilla draws it.
            cleanRows = 0;
            return;
        }
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable() || !compile()) {
            cleanRows = 0;
            return;
        }
        ColumnField.use(COLUMN_OWNER, level, 256);
        float intensity = Math.max(WEATHER.intensity, 0.05f);
        // 0.4.0: the look of each kind of rain (count, length, width, opacity, darkness, fall speed, slant).
        float countK = 1f, lenK = 1f, widthK = 1f, alphaK = 1f, dark = 1f, speedK = 1f, slantK = 1f;
        switch (kind) {
            case DRIZZLE -> {
                countK = 0.6f;
                lenK = 0.6f;
                widthK = 0.8f;
                alphaK = 0.7f;
                speedK = 0.85f;
            }
            case LIGHT_RAIN -> {
                countK = 0.8f;
                lenK = 0.85f;
                alphaK = 0.85f;
            }
            case HEAVY_RAIN, STORM -> {
                countK = 1.35f;
                lenK = 1.25f;
                widthK = 1.1f;
                alphaK = 1.15f;
                dark = 0.8f;
                slantK = kind == Weather.Type.STORM ? 1.3f : 1f;
            }
            default -> {
            }
        }
        float density = StratosClient.density.get().floatValue();
        int rainCount = drawRain ? (int) Math.min(MAX_STREAKS, 9000f * intensity * countK * density) : 0;
        int sandCount = drawSand ? (int) (SAND_GRAINS * sandLevel * density) : 0;
        if (rainCount <= 0 && sandCount <= 0) {
            cleanRows = 0;
            return;
        }
        FrameUniforms.update(AtmosClient.frame());
        GlStateSnapshot saved = GlStateSnapshot.save();
        try {
            if (!RenderTargets.bindColorOnly(scene)) {
                cleanRows = 0;
                return;
            }
            GpuTimers.begin("stratos_rain_draw");
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, scene.depthTexture());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, mc.getTextureManager().getTexture(RAIN).getId());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, ColumnField.ready() ? ColumnField.texture() : 0);
            GlCalls.useProgram(PROGRAM.id());
            if (samplersSet != PROGRAM.id()) {
                GL20C.glUniform1i(PROGRAM.u(0), 12);
                GL20C.glUniform1i(PROGRAM.u(1), 13);
                GL20C.glUniform1i(PROGRAM.u(2), 14);
                samplersSet = PROGRAM.id();
            }
            GL20C.glUniformMatrix4fv(PROGRAM.u(3), false, com.solarbiscuit.atmosphera.lib.gpu.GlScratch.mat4(ctx.viewProjection()));
            double t = AtmosClock.worldSeconds(level, partial);
            // The camera's place within the 48-block tile (double precision here, small floats in the shader).
            GL20C.glUniform4f(PROGRAM.u(4), (float) floorMod(camera.x, 48.0), (float) camera.y, (float) floorMod(camera.z, 48.0),
                    (float) (t % 3600.0));
            float opacity = StratosClient.opacity.get().floatValue();
            float column = ColumnField.ready() ? 1f : 0f;
            float daylight = level.getSkyDarken(partial);
            GL11C.glEnable(GL11C.GL_BLEND);
            GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
            GlCalls.bindVertexArray(vao);
            if (rainCount > 0) {
                float slant = (0.15f + 0.55f * WIND.strength + 0.2f * WIND.gust) * slantK;
                float[] fog = RenderSystem.getShaderFogColor();
                GL20C.glUniform4f(PROGRAM.u(5), WIND.dirX * slant, WIND.dirZ * slant, column,
                        0.5f * opacity * alphaK * Math.min(1f, rain * 1.5f));
                GL20C.glUniform4f(PROGRAM.u(6), fog[0] * daylight, fog[1] * daylight, fog[2] * daylight, dark);
                GL20C.glUniform4f(PROGRAM.u(7), lenK, widthK, speedK, 0f);
                // 0.5.4: four corners a streak as a strip (was six vertices).
                GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, rainCount);
                rainFrame = AtmosClient.frame();
            }
            if (sandCount > 0) {
                // Sand: the wind's direction (not the slant), the sand's colour in the day's light, faster in a storm.
                // 0.5.1 (SR-2): round grains drifting at 2-6 blocks a second (was 8-20), gusting by up to 40%.
                float light = 0.25f + 0.75f * daylight;
                float r = SAND_COLOUR[0] * light, g = SAND_COLOUR[1] * light, b = SAND_COLOUR[2] * light;
                GL20C.glUniform4f(PROGRAM.u(5), WIND.dirX, WIND.dirZ, column, 0.7f * opacity * Math.min(1f, 0.4f + sandLevel));
                // 0.5.1 (SR-2): first a thin sand haze over the view (one full-screen triangle, u_Kind.w 2): up to 30%
                // in the distance and in the sky at full storm, half of it within about 30 blocks. The grains go on top.
                GL20C.glUniform4f(PROGRAM.u(6), r, g, b, 0.3f * opacity * sandLevel);
                GL20C.glUniform4f(PROGRAM.u(7), 0.012f + 0.02f * sandLevel, 0f, 0f, 2f);
                GlCalls.drawArrays(GL11C.GL_TRIANGLES, 0, 3);
                GL20C.glUniform4f(PROGRAM.u(6), r, g, b, 1f);
                GL20C.glUniform4f(PROGRAM.u(7), 0.15f + 0.25f * WIND.gust, 1f, 2f + 4f * sandLevel, 1f);
                GL20C.glUniform4f(PROGRAM.u(8), (float) sandDriftX, (float) sandDriftZ, 0f, 0f);
                GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, sandCount);
            }
            GL11C.glDisable(GL11C.GL_BLEND);
            GpuTimers.end("stratos_rain_draw");
        } finally {
            for (int unit = 12; unit <= 14; unit++) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
                GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            }
            saved.restore();
        }
        if (rainCount > 0) {
            sweepSnow(level, camera);
        } else {
            cleanRows = 0;
        }
    }

    /** 0.5.4: the camera's biome, its precipitation and whether it is sandy, 4 times a second or after a 2-block move. */
    private static void probeClimate(ClientLevel level, Vec3 camera, float dt) {
        probeAge += dt;
        double dx = camera.x - probeX, dy = camera.y - probeY, dz = camera.z - probeZ;
        if (probeAge < 0.25f && dx * dx + dy * dy + dz * dz < 4.0) {
            return;
        }
        probeAge = 0f;
        probeX = camera.x;
        probeY = camera.y;
        probeZ = camera.z;
        POS.set(camera.x, camera.y, camera.z);
        Holder<Biome> biome = level.getBiome(POS);
        precipitation = biome.value().getPrecipitationAt(POS);
        sandy = precipitation == Biome.Precipitation.NONE && Sandstorm.sandy(biome, POS);
        if (sandy) {
            Sandstorm.colour(biome, SAND_COLOUR);
        }
    }

    /**
     * 0.5.4: adds this frame's drift along the wind (2 to 6 blocks a second, faster in a stronger storm). The grains
     * move by this sum, so a turn of the wind or a change of strength moves none of them at once (they moved by speed
     * times the clock, metres in a frame at any change).
     */
    private static void driftSand(float dt) {
        double dx = WIND.dirX, dz = WIND.dirZ;
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 1e-6) {
            dx = 1.0;
            dz = 0.0;
        } else {
            dx /= len;
            dz /= len;
        }
        double step = (2.0 + 4.0 * sandLevel) * dt;
        sandDriftX = floorMod(sandDriftX + dx * step, SAND_WRAP);
        sandDriftZ = floorMod(sandDriftZ + dz * step, SAND_WRAP);
    }

    /**
     * 0.5.4: two rows a frame of the box vanilla's weather loop covers (10 columns round the camera, 5 with Fast
     * graphics), 2 wider: whether vanilla would draw snow in any of their columns, by its rule (the biome at the eye,
     * the precipitation at the lower end of the column's drawn span).
     */
    private static void sweepSnow(ClientLevel level, Vec3 camera) {
        int radius = Minecraft.useFancyGraphics() ? 10 : 5;
        int reach = radius + 2;
        int span = 2 * reach + 1;
        double jx = camera.x - sweepX, jz = camera.z - sweepZ;
        if (span != sweepSpan || jx * jx + jz * jz > 64.0) {
            cleanRows = 0;
        }
        sweepSpan = span;
        sweepX = camera.x;
        sweepZ = camera.z;
        int cx = Mth.floor(camera.x), cy = Mth.floor(camera.y), cz = Mth.floor(camera.z);
        for (int n = 0; n < 2; n++) {
            snowRow = (snowRow + 1) % span;
            int z = cz - reach + snowRow;
            boolean snow = false;
            for (int x = cx - reach; x <= cx + reach && !snow; x++) {
                SNOW_POS.set(x, camera.y, z);
                Biome biome = level.getBiome(SNOW_POS).value();
                if (!biome.hasPrecipitation()) {
                    continue;
                }
                int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                int low = Math.max(cy - radius, ground);
                if (low == Math.max(cy + radius, ground)) {
                    continue;
                }
                SNOW_POS.set(x, low, z);
                snow = biome.getPrecipitationAt(SNOW_POS) == Biome.Precipitation.SNOW;
            }
            cleanRows = snow ? 0 : Math.min(cleanRows + 1, 1 << 20);
        }
    }

    /** 0.5.4: leaving a level: its sand, its probes and the frame of its last rain stay behind. Main thread. */
    private static void leaveLevel() {
        sandLevel = 0f;
        rainFrame = -1;
        probeAge = Float.MAX_VALUE;
        precipitation = Biome.Precipitation.NONE;
        sandy = false;
        sandDriftX = 0.0;
        sandDriftZ = 0.0;
        cleanRows = 0;
        effectsClass = null;
    }

    private static double floorMod(double v, double m) {
        return v - Math.floor(v / m) * m;
    }

    /** The program and the empty vertex array the streaks are drawn with; false when the program did not compile. */
    private static boolean compile() {
        if (!PROGRAM.ready()) {
            return false;
        }
        if (vao == 0) {
            vao = GpuResources.vertexArray("Stratos rain");
        }
        return true;
    }

    /** Frees the program (the lib's shader reload). */
    public static void release() {
        PROGRAM.release();
        samplersSet = 0;
        if (vao != 0) {
            GpuResources.deleteVertexArray(vao);
            vao = 0;
        }
    }

    /**
     * Streaks from gl_InstanceID and gl_VertexID alone (no vertex buffer). 0.5.4: after the lib's header and the column
     * field's functions, for the roof test once per streak.
     */
    static final String VERTEX = """
            uniform mat4 u_ViewProj;
            uniform vec4 u_Cam;    // xyz: the camera's place in the 48-block tile (x, z) and its world y; w: seconds
                                   // (wrapping hourly)
            uniform vec4 u_Wind;   // xy: slant (horizontal blocks per block of fall; sand: the wind's direction),
                                   // z: 1 = column field bound, w: alpha
            uniform vec4 u_Kind;   // 0.4.0: x length, y width, z fall speed (sand: drift speed), w 1 = sand;
                                   // 0.5.1: sand x gust share, w 2 = the sand haze (x 1 / reach in blocks)
            uniform vec4 u_Drift;  // 0.5.4: sand: xy its drift along the wind so far (blocks, wrapped at 384)
            out vec2 v_Uv;
            out vec3 v_Rel;
            out float v_Fade;
            out float v_Variant;
            flat out float v_Roof; // 0.5.4: 1 = the pixels test the roof, 0 = in the open

            // One cycle an hour, in radians a second. 0.5.4: every motion below repeats a whole number of times an hour,
            // so the hourly wrap of u_Cam.w moves nothing (each streak and grain jumped once an hour).
            const float RAIN_HOUR = 6.2831853 / 3600.0;

            uint rain_hash(uint x) {
                x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
                return x;
            }
            float rain_unit(uint h) {
                return float(h >> 8) / 16777216.0;
            }

            // 0.5.4: the roof test once for a whole quad (each vertex works it out the same way from the four corners):
            // -1 under the roof in every column it touches (not drawn), 0 above every one of them (the pixels skip the
            // test), 1 otherwise (the pixels test it). Exact: the pixels lie within the corners' columns and heights.
            float rain_shelter(vec3 a, vec3 b, vec3 c, vec3 d) {
                if (u_Wind.z < 0.5) {
                    return 0.0;
                }
                vec2 lo = floor(min(min(a.xz, b.xz), min(c.xz, d.xz)) + atmos_CameraPos.xz);
                vec2 hi = floor(max(max(a.xz, b.xz), max(c.xz, d.xz)) + atmos_CameraPos.xz);
                // 0.5.6: a span that is not a number leaves here too, and the loops below count whole numbers. They counted
                // in world coordinates: past 2^24, or at infinity, adding 1 changes nothing and the loop never ended (the
                // driver then resets the GPU).
                if (!(hi.x - lo.x <= 1.5 && hi.y - lo.y <= 1.5)) {
                    return 1.0;
                }
                float yLo = min(min(a.y, b.y), min(c.y, d.y)) + atmos_CameraPos.y;
                float yHi = max(max(a.y, b.y), max(c.y, d.y)) + atmos_CameraPos.y;
                bool allUnder = true;
                bool allOpen = true;
                for (int j = 0; j < 2; j++) {
                    float z = lo.y + float(j);
                    if (z > hi.y) {
                        break;
                    }
                    for (int i = 0; i < 2; i++) {
                        float x = lo.x + float(i);
                        if (x > hi.x) {
                            break;
                        }
                        float top = atmos_rainTop(vec3(x + 0.5 - atmos_CameraPos.x, 0.0, z + 0.5 - atmos_CameraPos.z));
                        if (top <= ATMOS_NO_COLUMN || top <= yLo) {
                            allUnder = false;
                        } else if (top > yHi) {
                            allOpen = false;
                        } else {
                            return 1.0;
                        }
                    }
                }
                return allUnder ? -1.0 : allOpen ? 0.0 : 1.0;
            }

            void main() {
                uint id = uint(gl_InstanceID);
                uint h = rain_hash(id * 2654435761u + 17u);
                // A fixed place in the world's 48-block tiles, wrapped into the tile round the camera.
                vec2 p = vec2(rain_unit(h), rain_unit(rain_hash(h))) * 48.0;
                // 0.5.4: a strip of four corners (was two triangles of six).
                vec2 q = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1));
                if (u_Kind.w > 1.5) {
                    // 0.5.1: the sand haze, one triangle over the screen (the fragment shader reads the depth).
                    vec2 f = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                    v_Uv = f;
                    v_Rel = vec3(0.0);
                    v_Variant = 1.0;
                    v_Roof = 0.0;
                    // A third of the haze while the camera is under a roof (0.5.4: here once, was in every pixel).
                    float roof = u_Wind.z > 0.5 ? atmos_rainTop(vec3(0.0)) : ATMOS_NO_COLUMN;
                    v_Fade = roof > ATMOS_NO_COLUMN && atmos_CameraPos.y < roof ? 0.33 : 1.0;
                    gl_Position = vec4(f * 2.0 - 1.0, 0.0, 1.0);
                    return;
                }
                if (u_Kind.w > 0.5) {
                    // 0.5.1 (SR-2) sandstorm: small round grains (was 0.4.0's streaks, which read as rain) drifting along
                    // the wind at their own speed, gusting by patch, each on a slow swirl with a small bob, most of them
                    // low over the ground. A camera-facing quad of a few pixels (its size grows with distance).
                    vec2 wdir = normalize(u_Wind.xy + vec2(1e-4, 0.0));
                    vec2 perp = vec2(-wdir.y, wdir.x);
                    float t = u_Cam.w;
                    // 0.5.4: 0.75-1.25 times the drift added up on the CPU (u_Drift), in steps of 1/8 (see SAND_WRAP);
                    // was speed times the clock, so a turn of the wind moved every grain by metres.
                    float k = 0.75 + 0.125 * floor(rain_unit(rain_hash(h + 1u)) * 4.999);
                    // Gusts: a slow swell along the wind per 16-block patch (344 cycles an hour, about 0.6 a second).
                    vec2 cell = floor(p / 16.0);
                    float cellPhase = fract(sin(dot(cell, vec2(12.9898, 78.233))) * 43758.5453) * 6.2832;
                    float gw = 344.0 * RAIN_HOUR;
                    float surge = -k * u_Kind.z * u_Kind.x / gw * cos(gw * t + cellPhase);
                    // Swirl: a small circle across and along the wind (0.6-1.5 a second, whole cycles an hour).
                    float sr = 0.25 + 0.6 * rain_unit(rain_hash(h + 3u));
                    float sw = (344.0 + floor(516.0 * rain_unit(rain_hash(h + 4u)))) * RAIN_HOUR;
                    float sp = float(h & 1023u) * 0.0061;
                    vec2 swirl = (wdir * cos(t * sw + sp) + perp * sin(t * sw + sp)) * sr;
                    vec2 srel = mod(p + u_Drift.xy * k + wdir * surge + swirl - u_Cam.xz + 24.0, 48.0) - 24.0;
                    float hy = rain_unit(rain_hash(h + 2u));
                    float sy = -2.5 + 10.0 * hy * hy + 0.35 * sin(t * (630.0 * RAIN_HOUR + sw) + sp * 1.7);
                    vec3 c = vec3(srel.x, sy, srel.y);
                    float dist = max(length(c), 1e-3);
                    vec3 view = c / dist;
                    vec3 side = normalize(cross(view, vec3(0.0, 1.0, 0.0)) + vec3(1e-4, 0.0, 0.0));
                    vec3 up = cross(side, view);
                    float size = max(0.012, 0.0035 * dist) * (0.6 + 0.8 * rain_unit(rain_hash(h + 5u))) * u_Kind.y;
                    vec3 spos = c + (side * (q.x - 0.5) + up * (q.y - 0.5)) * size;
                    v_Uv = q;
                    v_Rel = spos;
                    // Brightness per grain (0.75-1.15).
                    v_Variant = 0.75 + 0.4 * rain_unit(rain_hash(h + 6u));
                    v_Fade = smoothstep(0.6, 2.0, dist) * (1.0 - smoothstep(18.0, 24.0, length(c.xz)));
                    // 0.5.4: not drawn when too faint for any pixel to show (the fragment's own cut-off) or under a roof.
                    vec3 hs = side * (0.5 * size), hu = up * (0.5 * size);
                    v_Roof = v_Fade * u_Wind.w < 0.003 ? -1.0 : rain_shelter(c - hs - hu, c + hs - hu, c - hs + hu, c + hs + hu);
                    gl_Position = v_Roof < -0.5 ? vec4(2.0, 2.0, 2.0, 1.0) : u_ViewProj * vec4(spos, 1.0);
                    return;
                }
                vec2 rel = mod(p - u_Cam.xz + 24.0, 48.0) - 24.0;
                // Falling at 8-11 blocks a second through a 44-block column round the eye. 0.5.4: rounded to a whole
                // number of 44-block falls an hour.
                float speed = (8.0 + 3.0 * rain_unit(rain_hash(h + 1u))) * u_Kind.z;
                speed = max(floor(speed * (3600.0 / 44.0) + 0.5), 1.0) * (44.0 / 3600.0);
                float phase = rain_unit(rain_hash(h + 2u));
                float y = 22.0 - mod(u_Cam.w * speed + phase * 44.0, 44.0);
                float len = (0.55 + 0.4 * rain_unit(rain_hash(h + 3u))) * u_Kind.x;
                // 0.2.2: each streak has its own slant (+-25%), and a slow gust swell per 16-block patch of the tile
                // tilts the rain there more or less over time, so the angle varies across the view.
                vec2 cell = floor(p / 16.0);
                float cellPhase = fract(sin(dot(cell, vec2(12.9898, 78.233))) * 43758.5453) * 6.2832;
                float swell = 1.0 + 0.3 * sin(u_Cam.w * (401.0 * RAIN_HOUR) + cellPhase);
                vec2 slant = u_Wind.xy * (0.75 + 0.5 * rain_unit(rain_hash(h + 4u))) * swell;
                // The tail points upwind (up and back along the fall); the drop moves downwind as it falls (0.2.1 had
                // the sign the other way: streaks drifted upwind and looked as if falling backwards).
                vec3 fall = normalize(vec3(-slant.x, 1.0, -slant.y));
                vec3 base = vec3(rel.x, y, rel.y) - vec3(slant.x, 0.0, slant.y) * y;
                // A thin quad along the fall, turned to face the eye.
                vec3 side = normalize(cross(fall, normalize(base) + vec3(0.0, 1e-4, 0.0)));
                float width = (0.022 + 0.0025 * length(base)) * u_Kind.y;
                vec3 pos = base + side * (q.x - 0.5) * width + fall * q.y * len;
                v_Uv = q;
                v_Rel = pos;
                v_Variant = float(h & 3u);
                // Thin out near the camera (vanilla's splashes and the screen edge) and far away.
                float d = length(base.xz);
                v_Fade = smoothstep(0.6, 2.0, length(base)) * (1.0 - smoothstep(18.0, 24.0, d));
                // 0.5.4: not drawn when too faint for any pixel to show (beyond 24 blocks: about a fifth of the tile) or
                // under a roof; streaks in the open skip the roof test in their pixels.
                vec3 hw = side * (0.5 * width), fl = fall * len;
                v_Roof = v_Fade * u_Wind.w < 0.003 ? -1.0 : rain_shelter(base - hw, base + hw, base - hw + fl, base + hw + fl);
                gl_Position = v_Roof < -0.5 ? vec4(2.0, 2.0, 2.0, 1.0) : u_ViewProj * vec4(pos, 1.0);
            }
            """;

    static final String FRAGMENT = """
            uniform sampler2D u_Depth;
            uniform sampler2D u_Rain;
            uniform vec4 u_Wind;
            uniform vec4 u_Col;    // rgb: the light of the air (fog colour times daylight); w: 0.4.0 darkness (rain)
            uniform vec4 u_Kind;   // 0.4.0: w 1 = sand
            in vec2 v_Uv;
            in vec3 v_Rel;
            in float v_Fade;
            in float v_Variant;
            flat in float v_Roof;
            out vec4 fragColor;

            void main() {
                float scene = texelFetch(u_Depth, ivec2(gl_FragCoord.xy), 0).r;
                if (u_Kind.w > 1.5) {
                    // 0.5.1 (SR-2): the sand haze, by view depth (sky: the full amount, u_Col.w); a third of it while the
                    // camera is under a roof (v_Fade, 0.5.4).
                    float dist = scene >= 1.0 ? 1e4 : atmos_Proj.y / ((scene * 2.0 - 1.0) + atmos_Proj.x);
                    float ha = u_Col.w * v_Fade * (1.0 - exp(-max(dist, 0.0) * u_Kind.x));
                    if (ha < 0.003) {
                        discard;
                    }
                    fragColor = vec4(u_Col.rgb, ha);
                    return;
                }
                // Behind the scene: hidden.
                if (gl_FragCoord.z > scene) {
                    discard;
                }
                // Under a roof (below the column's rain top): no rain. 0.5.4: only where the vertex stage left it open.
                if (v_Roof > 0.5) {
                    float top = atmos_rainTop(v_Rel);
                    if (top > ATMOS_NO_COLUMN && v_Rel.y + atmos_CameraPos.y < top) {
                        discard;
                    }
                }
                if (u_Kind.w > 0.5) {
                    // Sand: a round grain with a soft edge (0.5.1; was a streak), its own brightness.
                    vec2 g = v_Uv * 2.0 - 1.0;
                    float sa = smoothstep(1.0, 0.35, dot(g, g)) * u_Wind.w * v_Fade;
                    if (sa < 0.003) {
                        discard;
                    }
                    fragColor = vec4(u_Col.rgb * v_Variant, sa);
                    return;
                }
                // The streak's own profile, modulated by the resource pack's rain texture (0.2.1: the texture alone is
                // mostly transparent between its drops, so most streaks drew nothing).
                vec2 uv = vec2((v_Variant + v_Uv.x) * 0.25, v_Uv.y * 0.25);
                float a = mix(0.55, 1.0, texture(u_Rain, uv).a) * (1.0 - abs(v_Uv.x * 2.0 - 1.0));
                a *= u_Wind.w * v_Fade * smoothstep(0.0, 0.2, v_Uv.y) * smoothstep(1.0, 0.7, v_Uv.y);
                if (a < 0.003) {
                    discard;
                }
                // 0.4.0: heavy rain and storms a little darker (u_Col.w).
                fragColor = vec4(mix(u_Col.rgb, vec3(0.75, 0.8, 0.88), 0.35) * u_Col.w, a);
            }
            """;
}
