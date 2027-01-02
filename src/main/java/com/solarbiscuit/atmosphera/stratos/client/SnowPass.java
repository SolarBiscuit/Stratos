package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.client.CameraFluid;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlScratch;
import com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.GpuTimers;
import com.solarbiscuit.atmosphera.lib.gpu.PostPasses;
import com.solarbiscuit.atmosphera.lib.gpu.PostProgram;
import com.solarbiscuit.atmosphera.lib.gpu.PostUnits;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.options.AtmosReload;
import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader;
import com.solarbiscuit.atmosphera.lib.world.SnowSignal;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;

/**
 * The snow (0.8.0 "Snow"), a pass of its own between the rain and the sandstorm, in place of vanilla's snow: flakes in five
 * styles ({@link SnowStyle}), and in heavy snow a white haze and veils. Everything is worked out in the shaders
 * ({@link SnowGlsl}) from a few numbers kept here; no particles, no vertex buffers, nothing allocated per frame.
 * <ul>
 *   <li><b>How much:</b> the weather's kind: flurries in drizzle and light rain, steady snow, heavy snow, a blizzard in a
 *   thunderstorm. It rises over about 4 s and settles over about 3 s.</li>
 *   <li><b>Where:</b> {@link PrecipitationMap}, flake by flake: above a column's snow line, with sleet around it.</li>
 *   <li><b>Wind:</b> the shared wind ({@code Wind.sample}, Gale's when installed, with its shelter, land and height) leans the
 *   fall, at most 30 degrees off vertical. Gust fronts bring bursts: more flakes that swirl round together, the stronger the
 *   wind the larger.</li>
 *   <li><b>Whiteout:</b> stated through {@link SnowSignal}; Atmosphera's fog makes it, and the haze here only without that fog.</li>
 *   <li><b>Diamond dust:</b> on clear mornings in frozen land a few ice crystals glitter near the camera.</li>
 * </ul>
 * Off under a shaderpack and with Fabulous graphics, as the rain; vanilla's snow is then back. Render thread only.
 */
public final class SnowPass {
    /** 0.8.1: 11, a little denser each; 18 overlapped and took over half of High's time in a blizzard. */
    private static final int VEILS = 11;
    private static final float VEIL_OPACITY = 0.7f;
    /** The haze of a full whiteout: the most it covers. It covers the whole screen, so ordinary snow (up to this level) has none. */
    private static final float HAZE = 0.42f;
    private static final float HAZE_FROM = 0.25f;
    private static final int DUST_FLAKES = 7000;
    /** From this share on, another mod's fog makes the whiteout and there is no haze: two would cost twice and look like one. */
    private static final float FOG_CARRIES = 0.5f;
    private static final float RISE = 4f;
    private static final float SETTLE = 3f;
    /** After this many frames without the pass, what was eased belongs to the past. */
    private static final int GAP = 2;
    /** How far up flakes are drawn, for the question whether any fall. */
    private static final double HEIGHT = 36.0;
    /** The most the drawn part of the snow is moved up, in box heights: a quarter of it is then below the camera. */
    private static final float LIFT = 0.25f;
    /** Wraps the veils' pattern, which does not repeat (one jump in many hours of blizzard), while floats still tell it apart. */
    private static final double VEIL_WRAP = 100000.0;

    private static final int UNIT_SPRITES = 3;
    private static final int COMMON = SoftLayer.COMMON;

    private static final PostProgram FLAKES = new PostProgram(Stratos.LOGGER, "Stratos snow", "Stratos snow",
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + PrecipitationMap.GLSL + SandGlsl.COMMON + SnowGlsl.FLAKE_VERTEX,
            () -> SnowGlsl.FLAKE_FRAGMENT,
            "u_Cam", "u_Wind", "u_Band", "u_ViewProj", "u_Drift", "u_Cull", "u_MapAt", "u_Flake", "u_Ends", "u_Style",
            "atmos_ColumnField", "u_Map", "u_Sprites")
            .early(SnowPass::active);
    private static final PostProgram VEIL = new PostProgram(Stratos.LOGGER, "Stratos snow veils", "Stratos snow veils",
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + PrecipitationMap.GLSL + SandGlsl.COMMON + SnowGlsl.VEIL_VERTEX,
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + SandGlsl.COMMON + SnowGlsl.VEIL_FRAGMENT,
            "u_Cam", "u_Wind", "u_Band", "u_ViewProj", "u_Drift", "u_Cull", "u_MapAt", "u_Flake", "u_Lens",
            "atmos_ColumnField", "u_Map", "u_Depth")
            .early(SnowPass::veiled);
    /** The programs whose samplers are set: they never change, so once per compile. */
    private static int flakesSet;
    private static int veilSet;
    private static int vao;

    private static AtmosFeature feature;
    private static final Weather.Sample WEATHER = new Weather.Sample();
    private static final WindVector WIND = new WindVector();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static final Object COLUMN_OWNER = new Object();
    private static final SoftLayer.Storm STORM = new SoftLayer.Storm();
    private static final Shelter SHELTER = new Shelter();

    private static long lastFrame = -1;
    /** The frame the snow was last this pass's, whether flakes were in view or not. */
    private static long snowFrame = -1;
    private static boolean resumed;
    /** Flakes near by (a share of a blizzard's), the whiteout at the camera, and the blizzard's share in the flakes' look. */
    private static float near;
    private static float here;
    private static float blizzard;
    private static float pace = 1f;
    private static float open = 1f;
    private static float lift = LIFT;
    private static float strength;
    private static float gust;
    private static float windX = 1f;
    private static float windZ;
    private static double driftX;
    private static double driftZ;
    private static double fallen;
    private static double veilFall;
    private static double phase;
    private static double lastX = Double.NaN;
    private static double lastZ = Double.NaN;
    /** Diamond dust: how much, eased; what the last look at the biome said, and its age in seconds. */
    private static float dust;
    private static float dustTarget;
    private static float dustAge = Float.MAX_VALUE;

    private SnowPass() {
    }

    static void register() {
        feature = AtmosFeature.builder(Stratos.MOD_ID, "snow")
                .provides(Capability.PRECIPITATION)
                .uses(AtmosFeature.Uses.WORLD_PASS)
                .switchedBy(StratosClient.snow)
                .register();
        PostPasses.register(feature, PostPasses.Stage.CLOUDS, 21, "stratos_snow", SnowPass::render);
        AtmosReload.register(Stratos.MOD_ID, SnowPass::release);
        AtmosClient.onLeaveLevel(SnowPass::reset);
    }

    static boolean active() {
        return feature != null && feature.isActive();
    }

    /** Whether the options let a blizzard draw veils. */
    static boolean veiled() {
        return active() && StratosClient.snowQuality.get().veils && StratosClient.snowWhiteout.get() > 0.0;
    }

    /** Whether vanilla's snow columns should be left out this frame: the snow was this pass's last frame or this one. */
    public static boolean replacesVanilla() {
        return feature != null && feature.isActive() && AtmosClient.frame() - snowFrame <= 1;
    }

    /** Nothing of the snow is carried into the next level, or over a time the pass did not run. */
    private static void reset() {
        near = here = blizzard = gust = 0f;
        dust = dustTarget = 0f;
        dustAge = Float.MAX_VALUE;
        open = 1f;
        SHELTER.reset();
        lastFrame = snowFrame = -1;
        lastX = lastZ = Double.NaN;
    }

    private static void render(PostPasses.Context ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || FLAKES.failed() || Minecraft.useShaderTransparency()) {
            return;
        }
        long frame = AtmosClient.frame();
        if (frame - lastFrame > GAP) {
            reset();
            resumed = true;
        }
        lastFrame = frame;
        float partial = ctx.partialTick();
        float dt = (float) Math.min(0.25, Math.max(0.0, AtmosClock.deltaSeconds()));
        boolean sky = level.dimensionType().hasSkyLight();
        float rain = sky ? level.getRainLevel(partial) : 0f;
        Vec3 camera = ctx.camera();
        boolean dry = rain <= 0.01f && near <= 0.004f && here <= 0.01f;
        if (dry) {
            near = here = 0f;
            SoftLayer.idle();
            SnowSignal.set(frame, 0f);
        }
        if (sky) {
            glitter(level, camera, dt, rain);
        }
        if (dry && dust <= 0.01f) {
            resumed = false;
            return;
        }
        boolean dryAir = CameraFluid.get(mc.gameRenderer.getMainCamera()) == FogType.NONE;
        if (!dry) {
            PrecipitationMap.update(level, camera, dt);
            step(level, camera, partial, rain, dt);
            SnowSignal.set(frame, here);
        } else if (dust > 0.01f) {
            wind(level, camera, partial, dt, 0.35f, false);
        }
        resumed = false;
        if (!dryAir || near <= 0.004f && dust <= 0.01f && rain <= 0.01f) {
            return;
        }
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable() || !FLAKES.ready()) {
            return;
        }
        if (!dry) {
            snowFrame = frame;
        }
        if (near <= 0.004f && here <= 0.01f && dust <= 0.01f) {
            return;
        }
        ColumnField.use(COLUMN_OWNER, level, 256);
        if (here > 0.01f) {
            open = SHELTER.step(level, camera, dt);
        }
        draw(ctx, scene, level, camera);
    }

    /** Eases the snow's levels and moves it on. */
    private static void step(ClientLevel level, Vec3 camera, float partial, float rain, float dt) {
        Weather.current(level, partial, WEATHER);
        Weather.Type type = WEATHER.rainType();
        float wet = rain > 0.01f ? Math.min(1f, rain * 1.5f) : 0f;
        SnowStyle.Quality quality = StratosClient.snowQuality.get();
        boolean falls = PrecipitationMap.snowWithin(camera, quality.shells > 2 ? 48.0 : 24.0, HEIGHT);
        float nearTarget = falls ? Snowfall.amount(type) * wet : 0f;
        float hereTarget = Snowfall.whiteout(type) * wet * PrecipitationMap.snowAt(camera);
        float blizzardTarget = type == Weather.Type.STORM ? 1f : type == Weather.Type.HEAVY_RAIN ? 0.4f : 0f;
        float paceTarget = Snowfall.pace(type);
        near = resumed ? nearTarget : AtmosMath.approach(near, nearTarget, dt, nearTarget > near ? RISE : SETTLE);
        here = resumed ? hereTarget : AtmosMath.approach(here, hereTarget, dt, hereTarget > here ? RISE : SETTLE);
        blizzard = resumed ? blizzardTarget : AtmosMath.approach(blizzard, blizzardTarget, dt, RISE);
        pace = resumed ? paceTarget : AtmosMath.approach(pace, paceTarget, dt, RISE);
        wind(level, camera, partial, dt, pace, true);
    }

    /** Moves the snow with the wind and down. {@code falling} blocks a second, before the style and the option. */
    private static void wind(ClientLevel level, Vec3 camera, float partial, float dt, float falling, boolean styled) {
        Wind.sample(level, camera.x, camera.y, camera.z, partial, WIND);
        float length = Mth.sqrt(WIND.dirX * WIND.dirX + WIND.dirZ * WIND.dirZ);
        if (length > 1e-4f) {
            windX = WIND.dirX / length;
            windZ = WIND.dirZ / length;
        }
        // Eased, so that a step behind a wall or into a forest does not turn all flakes at once.
        strength = resumed ? WIND.strength : AtmosMath.approach(strength, Mth.clamp(WIND.strength, 0f, 1f), dt, 2f);
        gust = resumed ? WIND.gust : AtmosMath.approach(gust, Mth.clamp(WIND.gust, 0f, 1f), dt, 2f);
        double fall = falling * (styled ? StratosClient.snowStyle.get().fall * StratosClient.snowSpeed.get() : 1.0) * dt;
        double sideways = fall * lean(styled);
        fallen = SandMotion.wrap(fallen + fall, SandMotion.DRIFT_WRAP);
        veilFall = SandMotion.wrap(veilFall + fall, VEIL_WRAP);
        driftX = SandMotion.wrap(driftX + windX * sideways, SandMotion.DRIFT_WRAP);
        driftZ = SandMotion.wrap(driftZ + windZ * sideways, SandMotion.DRIFT_WRAP);
        double movedX = camera.x - lastX;
        double movedZ = camera.z - lastZ;
        lastX = camera.x;
        lastZ = camera.z;
        int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING, Mth.floor(camera.x), Mth.floor(camera.z));
        float liftTarget = LIFT * (1f - (float) Mth.clamp((camera.y - ground - 6.0) / 14.0, 0.0, 1.0));
        lift = resumed ? liftTarget : AtmosMath.approach(lift, liftTarget, dt, 1.5f);
        double along = movedX * movedX + movedZ * movedZ < 32.0 * 32.0 ? movedX * windX + movedZ * windZ : 0.0;
        phase = SandMotion.bandPhase(phase, along, dt, 0.7 + 0.6 * strength);
    }

    private static float lean(boolean styled) {
        return Snowfall.lean(strength, gust, styled ? StratosClient.snowStyle.get().wind : 1f, StratosClient.snowWind.get().floatValue());
    }

    /** Diamond dust: whether ice glitters here now, looked up 4 times a second and eased. */
    private static void glitter(ClientLevel level, Vec3 camera, float dt, float rain) {
        dustAge += dt;
        if (dustAge >= 0.25f) {
            dustAge = 0f;
            float morning = StratosClient.snowDust.get() && rain < 0.2f ? Snowfall.morning(level.getDayTime()) : 0f;
            if (morning > 0f) {
                Biome biome = level.getBiome(POS.set(camera.x, camera.y, camera.z)).value();
                // Frozen land: snowy plains and taiga, ice spikes, frozen peaks and rivers; not a cold forest.
                if (biome.getBaseTemperature() > 0.05f || biome.getPrecipitationAt(POS) != Biome.Precipitation.SNOW) {
                    morning = 0f;
                }
            }
            dustTarget = morning * (1f - 5f * Math.min(rain, 0.2f));
        }
        dust = AtmosMath.approach(dust, dustTarget, dt, SETTLE);
        if (dustTarget == 0f && dust < 0.01f) {
            dust = 0f;
        }
    }

    private static void draw(PostPasses.Context ctx, RenderTargets.Scene scene, ClientLevel level, Vec3 camera) {
        SnowStyle.Quality quality = StratosClient.snowQuality.get();
        SnowStyle style = StratosClient.snowStyle.get();
        float density = StratosClient.snowDensity.get().floatValue();
        float whiteout = StratosClient.snowWhiteout.get().floatValue();
        int flakes = near > 0.004f ? Snowfall.count(quality.flakes, near, style.count, density) : 0;
        int glints = flakes == 0 || dust > 0.3f ? (int) (DUST_FLAKES * dust) : 0;
        int veils = quality.veils && blizzard * near > 0.05f && whiteout > 0f && VEIL.ready() ? VEILS : 0;
        float cover = Math.min(0.75f, HAZE * Math.max(0f, here - HAZE_FROM) / (1f - HAZE_FROM) * open * whiteout);
        long frame = AtmosClient.frame();
        float fogShare = SnowSignal.fogShare(frame);
        boolean haze = cover > 0.003f && fogShare < FOG_CARRIES && SoftLayer.hazeReady();
        if (flakes == 0 && glints == 0 && veils == 0 && !haze) {
            return;
        }
        if (vao == 0) {
            vao = GpuResources.vertexArray("Stratos snow");
        }
        // As the sandstorm: veils and the haze over them in half size; one of the two alone in full size (the spread costs as much).
        boolean half = veils > 0 && haze && StratosClient.snowHalfSize.get() && SoftLayer.halfReady(scene);
        boolean parts = StratosClient.snowPartTimers.get();
        FrameUniforms.update(frame);
        STORM.camera = camera;
        STORM.seconds = (float) (AtmosClock.worldSeconds(level, ctx.partialTick()) % 3600.0);
        STORM.windX = windX;
        STORM.windZ = windZ;
        STORM.phase = phase;
        STORM.bands = 1f;
        STORM.fogShare = fogShare;
        Matrix4f projection = ctx.projection();
        float depthA = FrameUniforms.depthM22(projection);
        float depthB = FrameUniforms.depthM32(projection);
        int sprites = style == SnowStyle.PIXEL && flakes > 0 ? SnowSprites.texture() : 0;
        GlStateSnapshot saved = GlStateSnapshot.save();
        GpuTimers.begin("stratos_snow_draw");
        try {
            SandstormPass.bind(SoftLayer.UNIT_COLUMN, ColumnField.ready() ? ColumnField.texture() : 0);
            SandstormPass.bind(SoftLayer.UNIT_MAP, PrecipitationMap.texture());
            GL11C.glEnable(GL11C.GL_BLEND);
            GlCalls.bindVertexArray(vao);
            if ((veils > 0 || haze) && SoftLayer.open(scene, half)) {
                SandstormPass.bind(SoftLayer.UNIT_DEPTH, scene.depthTexture());
                if (veils > 0) {
                    part(parts, true, "stratos_snow_veils");
                    veils(ctx, scene, camera, half, depthA, depthB, VEIL_OPACITY * blizzard * near * open * Math.min(1.25f, whiteout), veils);
                    part(parts, false, "stratos_snow_veils");
                }
                if (haze) {
                    part(parts, true, "stratos_snow_haze");
                    SoftLayer.haze(ctx, STORM, half, depthA, depthB, 0.9f, 0.93f, 0.97f, cover, 0.01f + 0.035f * here);
                    part(parts, false, "stratos_snow_haze");
                }
                if (half) {
                    if (RenderTargets.bindColorOnly(scene)) {
                        SoftLayer.spread(depthA, depthB);
                    }
                }
                // Not bound while the flakes draw into the framebuffer it belongs to.
                SandstormPass.bind(SoftLayer.UNIT_DEPTH, 0);
            }
            SoftLayer.blendOver();
            if (flakes > 0 || glints > 0) {
                SandstormPass.hardwareDepth(scene);
                part(parts, true, "stratos_snow_flakes");
                SandstormPass.bind(UNIT_SPRITES, sprites);
                useFlakes(ctx, scene, camera);
                if (flakes > 0) {
                    float size = style.size * StratosClient.snowSize.get().floatValue();
                    // Bursts pass by whole boxes away too, so their strength is the wind's at the camera.
                    float bursts = Snowfall.bursts(strength, gust, StratosClient.snowBursts.get().floatValue());
                    flakes(style.ordinal(), size, style.sway * StratosClient.snowSway.get().floatValue(), bursts, lean(true),
                            style.streak * blizzard * Math.min(1f, 0.4f + strength), 0.85f * StratosClient.snowOpacity.get().floatValue(),
                            Snowfall.boxEnd(flakes, quality.shells, 0), Snowfall.boxEnd(flakes, quality.shells, 1), 0f,
                            quality.lamps && StratosClient.snowLamps.get(), quality.eddies);
                    GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, flakes);
                }
                if (glints > 0) {
                    flakes(SnowGlsl.DIAMOND_DUST, 0.4f, 1f, 0f, lean(false), 0f, Math.min(1f, 1.2f * dust), glints, glints, 2f, false, false);
                    GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, glints);
                }
                part(parts, false, "stratos_snow_flakes");
            }
        } finally {
            GpuTimers.end("stratos_snow_draw");
            SandstormPass.bind(SoftLayer.UNIT_DEPTH, 0);
            SandstormPass.bind(SoftLayer.UNIT_COLUMN, 0);
            SandstormPass.bind(SoftLayer.UNIT_MAP, 0);
            SandstormPass.bind(UNIT_SPRITES, 0);
            saved.restore();
        }
    }

    private static void part(boolean timed, boolean begin, String section) {
        if (timed) {
            if (begin) {
                GpuTimers.begin(section);
            } else {
                GpuTimers.end(section);
            }
        }
    }

    private static void useFlakes(PostPasses.Context ctx, RenderTargets.Scene scene, Vec3 camera) {
        GlCalls.useProgram(FLAKES.id());
        if (flakesSet != FLAKES.id()) {
            flakesSet = FLAKES.id();
            GL20C.glUniform1i(FLAKES.u(10), PostUnits.unit(SoftLayer.UNIT_COLUMN));
            GL20C.glUniform1i(FLAKES.u(11), PostUnits.unit(SoftLayer.UNIT_MAP));
            GL20C.glUniform1i(FLAKES.u(12), PostUnits.unit(UNIT_SPRITES));
        }
        SoftLayer.common(FLAKES, STORM, false);
        Matrix4f m = ctx.viewProjection();
        GL20C.glUniformMatrix4fv(FLAKES.u(COMMON), false, GlScratch.mat4(m));
        mapAt(FLAKES, camera);
        cullX = SandstormPass.rowLength(m.m00(), m.m10(), m.m20());
        cullY = SandstormPass.rowLength(m.m01(), m.m11(), m.m21());
        cullPixel = 2f / scene.height();
    }

    private static float cullX;
    private static float cullY;
    private static float cullPixel;

    private static void flakes(int style, float size, float sway, float bursts, float lean, float streak, float opacity,
                               int second, int third, float clearer, boolean lamps, boolean eddies) {
        GL20C.glUniform4f(FLAKES.u(COMMON + 1), (float) driftX, (float) fallen, (float) driftZ, streak);
        GL20C.glUniform4f(FLAKES.u(COMMON + 2), cullX, cullY, Math.min(1f, opacity), cullPixel);
        GL20C.glUniform4f(FLAKES.u(7), size, sway, bursts, lean);
        GL20C.glUniform4f(FLAKES.u(8), second, third, StratosClient.snowClear.get() - 0.5f + clearer, lamps ? 1f : 0f);
        GL20C.glUniform4f(FLAKES.u(9), style, eddies ? 1f : 0f, lift, 0f);
    }

    private static void veils(PostPasses.Context ctx, RenderTargets.Scene scene, Vec3 camera, boolean half, float depthA, float depthB,
                              float opacity, int count) {
        GlCalls.useProgram(VEIL.id());
        if (veilSet != VEIL.id()) {
            veilSet = VEIL.id();
            GL20C.glUniform1i(VEIL.u(9), PostUnits.unit(SoftLayer.UNIT_COLUMN));
            GL20C.glUniform1i(VEIL.u(10), PostUnits.unit(SoftLayer.UNIT_MAP));
            GL20C.glUniform1i(VEIL.u(11), PostUnits.unit(SoftLayer.UNIT_DEPTH));
        }
        SoftLayer.common(VEIL, STORM, half);
        Matrix4f m = ctx.viewProjection();
        GL20C.glUniformMatrix4fv(VEIL.u(COMMON), false, GlScratch.mat4(m));
        GL20C.glUniform4f(VEIL.u(COMMON + 1), (float) driftX, (float) fallen, (float) driftZ, 0f);
        GL20C.glUniform4f(VEIL.u(COMMON + 2), SandstormPass.rowLength(m.m00(), m.m10(), m.m20()),
                SandstormPass.rowLength(m.m01(), m.m11(), m.m21()), opacity, 0f);
        mapAt(VEIL, camera);
        GL20C.glUniform4f(VEIL.u(7), 1f, (float) veilFall, 1f, lean(true));
        GL20C.glUniform4f(VEIL.u(8), depthA, depthB, (half ? 0.25f : 0.5f) * scene.width(), (half ? 0.25f : 0.5f) * scene.height());
        GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, count);
    }

    private static void mapAt(PostProgram program, Vec3 camera) {
        GL20C.glUniform4f(program.u(COMMON + 3), PrecipitationMap.atX(camera), PrecipitationMap.atZ(camera),
                PrecipitationMap.texture() != 0 ? 1f : 0f, PrecipitationMap.floorY());
    }

    /** Frees the programs and the sprites (the lib's shader reload, or Stratos switched off). */
    static void release() {
        FLAKES.release();
        VEIL.release();
        SnowSprites.release();
        SoftLayer.release();
        flakesSet = veilSet = 0;
        if (vao != 0) {
            GpuResources.deleteVertexArray(vao);
            vao = 0;
        }
    }
}
