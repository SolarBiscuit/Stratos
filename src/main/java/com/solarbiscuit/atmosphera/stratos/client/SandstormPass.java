package com.solarbiscuit.atmosphera.stratos.client;

import com.mojang.blaze3d.systems.RenderSystem;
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
import com.solarbiscuit.atmosphera.lib.world.CanopyBlocks;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader;
import com.solarbiscuit.atmosphera.lib.world.SandRule;
import com.solarbiscuit.atmosphera.lib.world.SandSignal;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import com.solarbiscuit.atmosphera.stratos.Sandstorm;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/**
 * Sandstorms and dust storms (0.7.0 "Dust"), a pass of their own after the rain and before Gale's streaks: soft dust walls in
 * the distance, a haze over the view, and grains that drift, streak past close by and hop over the ground. Everything is
 * worked out in the shaders ({@link SandGlsl}) from a few numbers kept here; no particles, no vertex buffers, nothing
 * allocated per frame.
 * <ul>
 *   <li><b>Where:</b> {@link PrecipitationMap}, column by column, so a storm ends at the desert's edge while it still
 *   shows from outside.</li>
 *   <li><b>Two levels:</b> the storm near by (grains and walls) and the storm at the camera (haze, and what the other mods
 *   read through {@link SandSignal}). Both rise over about 5 s and settle over about 2 s.</li>
 *   <li><b>Pace (SR-8):</b> 2 blocks a second, 3 in a thunderstorm, whatever the wind; the wind gives the direction.</li>
 *   <li><b>Gust fronts:</b> bands across the wind, about three a minute, with a haze up to 1.4 times as thick. One phase is
 *   kept at the camera, so neither a turn of the wind nor a wrap makes them jump.</li>
 *   <li><b>Shelter (SR-9):</b> under trees and in ruins the haze stays; in a closed house or a cave it fades over a second.</li>
 *   <li><b>One haze:</b> while Atmosphera's fog carries the storm in the distance, this haze keeps to the first 32 blocks.</li>
 * </ul>
 * Off under a shaderpack and with Fabulous graphics, as the rain. Render thread only.
 */
public final class SandstormPass {
    /** Grains at a full storm and 100% density. */
    private static final int GRAINS = 2000;
    private static final int WALLS = 48;
    /** Chosen over real screenshots with tools/Stratos/preview/dust_wall_preview.py (0.7.0: 0.2). */
    private static final float WALL_OPACITY = 0.5f;
    /** The haze at a full storm: the most it covers, and 1 / its reach in blocks from the weakest storm to the full one. */
    private static final float HAZE = 0.3f;
    private static final float DUST_HAZE = 0.24f;
    /** Seconds a storm takes to rise and to settle, and the haze to follow the shelter. */
    private static final float RISE = 5f;
    private static final float SETTLE = 2f;
    private static final float SHELTER = 1f;
    /** AP-S6: after this many frames without the pass, what was eased belongs to the past. */
    private static final int GAP = 2;
    private static final int OPEN_REACH = 6;
    private static final int[] DIR_X = {1, 1, 0, -1, -1, -1, 0, 1};
    private static final int[] DIR_Z = {0, 1, 1, 1, 0, -1, -1, -1};

    private static final int UNIT_DEPTH = 0;
    private static final int UNIT_COLUMN = 1;
    private static final int UNIT_MAP = 2;
    private static final int UNIT_LOW = 3;

    /** The first uniforms of all three programs, in the order {@link #common} sets them. */
    private static final int COMMON = 3;

    private static final PostProgram GRAIN = new PostProgram(Stratos.LOGGER, "Stratos sand grains", "Stratos sandstorms",
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + PrecipitationMap.GLSL + SandGlsl.COMMON + SandGlsl.PLACES
                    + SandGlsl.GRAIN_VERTEX,
            () -> SandGlsl.GRAIN_FRAGMENT,
            "u_Cam", "u_Wind", "u_Band", "u_ViewProj", "u_Drift", "u_Cull", "u_MapAt", "atmos_ColumnField", "u_Map");
    private static final PostProgram WALL = new PostProgram(Stratos.LOGGER, "Stratos dust walls", "Stratos dust walls",
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + PrecipitationMap.GLSL + SandGlsl.COMMON + SandGlsl.PLACES
                    + SandGlsl.WALL_VERTEX,
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + SandGlsl.COMMON + SandGlsl.WALL_FRAGMENT,
            "u_Cam", "u_Wind", "u_Band", "u_ViewProj", "u_Drift", "u_Cull", "u_MapAt", "atmos_ColumnField", "u_Map",
            "u_Depth", "u_Lens");
    private static final PostProgram VEIL = new PostProgram(Stratos.LOGGER, "Stratos sand haze", "Stratos sand haze",
            () -> GlslPrograms.header() + SandGlsl.COMMON + SandGlsl.HAZE_VERTEX,
            () -> GlslPrograms.header() + SandGlsl.COMMON + SandGlsl.HAZE_FRAGMENT,
            "u_Cam", "u_Wind", "u_Band", "u_InvViewProj", "u_Depth", "u_Lens", "u_Haze", "u_Reach");
    /** Puts walls and haze over the scene when they were drawn in half size (0.7.3). */
    private static final PostProgram SPREAD = new PostProgram(Stratos.LOGGER, "Stratos sand spread", "Stratos sand in half size",
            () -> SandGlsl.SPREAD_VERTEX,
            () -> GlslPrograms.header() + SandGlsl.SPREAD_FRAGMENT,
            "u_Low", "u_Depth", "u_Lens");
    /** Walls and haze in half size: color times cover, and cover. Held only while a storm with walls blows. */
    private static final RenderTargets.Target LOW = RenderTargets.create("Stratos sand, half size", 2, GL30C.GL_RGBA16F, true);
    /** Whether the parts of this frame's storm are timed one by one ({@code sand.part_timers}). */
    private static boolean partTimers;
    /** The programs whose samplers are set: they never change, so once per compile. */
    private static int grainSet;
    private static int wallSet;
    private static int veilSet;
    private static int spreadSet;
    private static int vao;

    private static AtmosFeature feature;
    private static final Weather.Sample WEATHER = new Weather.Sample();
    private static final WindVector WIND = new WindVector();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static final Object COLUMN_OWNER = new Object();

    private static long lastFrame = -1;
    /** The pass runs again after a gap: a storm that is under way is taken over at its strength, not raised from nothing. */
    private static boolean resumed;
    /** The storm near by and the storm at the camera, eased, 0..1. */
    private static float near;
    private static float here;
    private static SandRule.Kind kind = SandRule.Kind.NONE;
    private static final float[] COLOR = new float[3];
    private static final float[] TARGET = new float[3];
    private static double driftX;
    private static double driftZ;
    private static double phase;
    private static double lastX = Double.NaN;
    private static double lastZ = Double.NaN;
    private static float windX = 1f;
    private static float windZ;
    private static float gust;
    private static float open = 1f;
    private static float openTarget = 1f;
    private static float openAge = Float.MAX_VALUE;

    private SandstormPass() {
    }

    static void register() {
        feature = AtmosFeature.builder(Stratos.MOD_ID, "sand")
                .provides(Capability.PRECIPITATION)
                .uses(AtmosFeature.Uses.WORLD_PASS)
                .switchedBy(StratosClient.sand)
                .register();
        PostPasses.register(feature, PostPasses.Stage.CLOUDS, 22, "stratos_sand", SandstormPass::render);
        AtmosReload.register(Stratos.MOD_ID, SandstormPass::release);
        AtmosClient.onLeaveLevel(() -> {
            reset();
            LOW.release();
        });
    }

    /** Nothing of a storm is carried into the next level, or over a time the pass did not run. */
    private static void reset() {
        near = 0f;
        here = 0f;
        kind = SandRule.Kind.NONE;
        gust = 0f;
        open = 1f;
        openTarget = 1f;
        openAge = Float.MAX_VALUE;
        lastFrame = -1;
        // 0.7.3: the first step after a gap counts as no movement (the distance check fails on NaN).
        lastX = lastZ = Double.NaN;
    }

    private static void render(PostPasses.Context ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || GRAIN.failed() || Minecraft.useShaderTransparency()) {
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
        float rain = level.dimensionType().hasSkyLight() ? level.getRainLevel(partial) : 0f;
        Vec3 camera = ctx.camera();
        if (rain <= 0.01f && near <= 0.01f && here <= 0.01f) {
            // Fair weather: no map, no weather and no wind to read.
            near = here = 0f;
            resumed = false;
            LOW.release();
            SandSignal.set(frame, 0f, SandRule.Kind.NONE);
            return;
        }
        PrecipitationMap.update(level, camera, dt);
        boolean storm = step(level, camera, partial, rain, dt);
        SandSignal.set(frame, here, kind);
        if (near <= 0.01f && here <= 0.01f || CameraFluid.get(mc.gameRenderer.getMainCamera()) != FogType.NONE) {
            return;
        }
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable() || !GRAIN.ready()) {
            return;
        }
        ColumnField.use(COLUMN_OWNER, level, 256);
        shelter(level, camera, dt);
        draw(ctx, scene, level, camera, storm);
    }

    /** Eases the storm's levels and moves its grains and fronts on. Returns whether it is a thunderstorm. */
    private static boolean step(ClientLevel level, Vec3 camera, float partial, float rain, float dt) {
        Weather.current(level, partial, WEATHER);
        Weather.Type type = WEATHER.rainType();
        float strength = rain > 0.01f ? Sandstorm.strength(type) * Math.min(1f, rain * 1.5f) : 0f;
        SandRule.Kind now = PrecipitationMap.stormAt(camera);
        boolean blows = PrecipitationMap.anyStorm();
        float nearTarget = blows ? strength : 0f;
        float hereTarget = now != SandRule.Kind.NONE ? strength : 0f;
        near = resumed ? nearTarget : AtmosMath.approach(near, nearTarget, dt, blows ? RISE : SETTLE);
        here = resumed ? hereTarget : AtmosMath.approach(here, hereTarget, dt, now != SandRule.Kind.NONE ? RISE : SETTLE);
        resumed = false;
        if (now != SandRule.Kind.NONE) {
            Sandstorm.color(now, TARGET);
            boolean first = kind == SandRule.Kind.NONE || here < 0.02f;
            for (int i = 0; i < 3; i++) {
                COLOR[i] = first ? TARGET[i] : AtmosMath.approach(COLOR[i], TARGET[i], dt, SETTLE);
            }
            kind = now;
        }
        Wind.sample(level, camera.x, camera.y, camera.z, partial, WIND);
        float length = Mth.sqrt(WIND.dirX * WIND.dirX + WIND.dirZ * WIND.dirZ);
        if (length > 1e-4f) {
            windX = WIND.dirX / length;
            windZ = WIND.dirZ / length;
        }
        gust = AtmosMath.approach(gust, Mth.clamp(WIND.gust, 0f, 1f), dt, 2f);
        double movedX = camera.x - lastX;
        double movedZ = camera.z - lastZ;
        lastX = camera.x;
        lastZ = camera.z;
        double pace = StratosClient.sandSpeed.get();
        double along = movedX * movedX + movedZ * movedZ < 32.0 * 32.0 ? movedX * windX + movedZ * windZ : 0.0;
        phase = SandMotion.bandPhase(phase, along, dt, pace);
        double way = speed(type, pace) * dt;
        driftX = SandMotion.wrap(driftX + windX * way, SandMotion.DRIFT_WRAP);
        driftZ = SandMotion.wrap(driftZ + windZ * way, SandMotion.DRIFT_WRAP);
        return type == Weather.Type.STORM;
    }

    /** The grains' pace now, blocks a second: a front passing the camera hurries them by up to 10%. */
    private static double speed(Weather.Type type, double pace) {
        return (type == Weather.Type.STORM ? 3.0 : 2.0) * pace * (1.0 + 0.1 * bandStrength() * SandMotion.band(phase));
    }

    private static float bandStrength() {
        return 0.6f + 0.4f * gust;
    }

    /** SR-9: how much of the haze comes in where the camera is, worked out 4 times a second and eased over a second. */
    private static void shelter(ClientLevel level, Vec3 camera, float dt) {
        openAge += dt;
        if (openAge >= 0.25f) {
            boolean first = openAge > 1e6f;
            openAge = 0f;
            openTarget = openness(level, camera);
            if (first) {
                open = openTarget;
            }
        }
        open = AtmosMath.approach(open, openTarget, dt, SHELTER);
    }

    private static float openness(ClientLevel level, Vec3 camera) {
        int x = Mth.floor(camera.x);
        int y = Mth.floor(camera.y);
        int z = Mth.floor(camera.z);
        if (!ColumnField.ready() || skyAbove(x, z, camera.y, true)) {
            return 1f;
        }
        int directions = 0;
        for (int d = 0; d < 8; d++) {
            for (int i = 1; i <= OPEN_REACH; i++) {
                int bx = x + DIR_X[d] * i;
                int bz = z + DIR_Z[d] * i;
                BlockState state = level.getBlockState(POS.set(bx, y, bz));
                if (state.blocksMotion() && !state.is(BlockTags.LEAVES) && CanopyBlocks.of(state) != CanopyBlocks.FENCE) {
                    break;
                }
                if (skyAbove(bx, bz, camera.y, false)) {
                    directions++;
                    break;
                }
            }
        }
        return SandMotion.openness(directions, level.getBrightness(LightLayer.SKY, POS.set(x, y, z)));
    }

    /** Whether nothing but leaves and fences is above a height in a column; {@code unknown} for a column not scanned yet. */
    private static boolean skyAbove(int x, int z, double y, boolean unknown) {
        return ColumnField.rainRaw(x, z) == 0 ? unknown : ColumnField.windTop(x, z) <= y;
    }

    private static void draw(PostPasses.Context ctx, RenderTargets.Scene scene, ClientLevel level, Vec3 camera, boolean storm) {
        StratosClient.SandLayers layers = StratosClient.sandLayers.get();
        float density = StratosClient.sandDensity.get().floatValue();
        int grains = near > 0.01f ? (int) (GRAINS * near * density) : 0;
        // 0.7.3: none where only dust blows: dust storms have no walls, and all 48 were worked out to be thrown away.
        int walls = near > 0.05f && layers == StratosClient.SandLayers.WALLS && PrecipitationMap.anySand() && WALL.ready()
                ? (int) (WALLS * Math.min(1f, 0.5f + 0.5f * density)) : 0;
        float cover = (kind == SandRule.Kind.DUST ? DUST_HAZE : HAZE) * here * open * StratosClient.sandHaze.get().floatValue();
        boolean veil = cover > 0.003f && VEIL.ready();
        if (grains == 0 && walls == 0 && !veil) {
            return;
        }
        if (vao == 0) {
            vao = GpuResources.vertexArray("Stratos sand");
        }
        // 0.7.3: walls and the haze over them in half size. They were two thirds and one third of the storm's cost, nearly all of
        // it pixels. The haze alone stays in full size: putting it back costs as much as drawing it.
        boolean half = walls > 0 && StratosClient.sandHalfSize.get() && SPREAD.ready() && LOW.ensure(scene);
        FrameUniforms.update(AtmosClient.frame());
        Matrix4f projection = ctx.projection();
        float depthA = FrameUniforms.depthM22(projection);
        float depthB = FrameUniforms.depthM32(projection);
        float seconds = (float) (AtmosClock.worldSeconds(level, ctx.partialTick()) % 3600.0);
        GlStateSnapshot saved = GlStateSnapshot.save();
        partTimers = StratosClient.sandPartTimers.get();
        GpuTimers.begin("stratos_sand_draw");
        try {
            bind(UNIT_COLUMN, ColumnField.ready() ? ColumnField.texture() : 0);
            bind(UNIT_MAP, PrecipitationMap.texture());
            GL11C.glEnable(GL11C.GL_BLEND);
            GlCalls.bindVertexArray(vao);
            boolean soft = walls > 0 || veil;
            if (soft && half) {
                LOW.bindWrite();
                // 0.7.4: the plain clear costs the render thread less than glClearBufferfv (AMD). It leaves the clear color at
                // nothing, vanilla's own start value; vanilla sets its color before it clears the world's picture.
                RenderSystem.clearColor(0f, 0f, 0f, 0f);
                GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
                // Gathers color times cover, so that the result can be laid over the scene in one go.
                GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
            } else {
                blendOver();
                soft = soft && RenderTargets.bindColorOnly(scene);
            }
            if (soft) {
                bind(UNIT_DEPTH, scene.depthTexture());
                if (walls > 0) {
                    beginPart("stratos_sand_walls");
                    GlCalls.useProgram(WALL.id());
                    if (wallSet != WALL.id()) {
                        wallSet = WALL.id();
                        GL20C.glUniform1i(WALL.u(7), PostUnits.unit(UNIT_COLUMN));
                        GL20C.glUniform1i(WALL.u(8), PostUnits.unit(UNIT_MAP));
                        GL20C.glUniform1i(WALL.u(9), PostUnits.unit(UNIT_DEPTH));
                    }
                    common(WALL, camera, seconds, half);
                    places(WALL, ctx, camera, storm, layers, WALL_OPACITY * near);
                    GL20C.glUniform4f(WALL.u(10), depthA, depthB, half ? 0.25f * scene.width() : 0.5f * scene.width(),
                            half ? 0.25f * scene.height() : 0.5f * scene.height());
                    GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, walls);
                    endPart("stratos_sand_walls");
                }
                if (veil) {
                    beginPart("stratos_sand_haze");
                    GlCalls.useProgram(VEIL.id());
                    if (veilSet != VEIL.id()) {
                        veilSet = VEIL.id();
                        GL20C.glUniform1i(VEIL.u(COMMON + 1), PostUnits.unit(UNIT_DEPTH));
                    }
                    common(VEIL, camera, seconds, half);
                    GL20C.glUniformMatrix4fv(VEIL.u(COMMON), false, GlScratch.mat4(ctx.invViewProjection()));
                    GL20C.glUniform4f(VEIL.u(COMMON + 2), depthA, depthB, 0f, 0f);
                    GL20C.glUniform4f(VEIL.u(COMMON + 3), COLOR[0], COLOR[1], COLOR[2], cover);
                    GL20C.glUniform4f(VEIL.u(COMMON + 4), 0.012f + 0.02f * here, 0f, 0f, 0f);
                    GlCalls.drawArrays(GL11C.GL_TRIANGLES, 0, 3);
                    endPart("stratos_sand_haze");
                }
                if (half && RenderTargets.bindColorOnly(scene)) {
                    spread(depthA, depthB);
                }
                if (half) {
                    blendOver();
                }
                // Not bound while the grains draw into the framebuffer it belongs to.
                bind(UNIT_DEPTH, 0);
            }
            if (grains > 0) {
                // Into the scene's own framebuffer: the hardware tests the depth (AP-S2), nothing writes it.
                hardwareDepth(scene);
                beginPart("stratos_sand_grains");
                GlCalls.useProgram(GRAIN.id());
                if (grainSet != GRAIN.id()) {
                    grainSet = GRAIN.id();
                    GL20C.glUniform1i(GRAIN.u(7), PostUnits.unit(UNIT_COLUMN));
                    GL20C.glUniform1i(GRAIN.u(8), PostUnits.unit(UNIT_MAP));
                }
                common(GRAIN, camera, seconds, false);
                places(GRAIN, ctx, camera, storm, layers, 0.7f * Math.min(1f, 0.4f + near));
                GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, grains);
                endPart("stratos_sand_grains");
            }
        } finally {
            GpuTimers.end("stratos_sand_draw");
            bind(UNIT_DEPTH, 0);
            bind(UNIT_COLUMN, 0);
            bind(UNIT_MAP, 0);
            saved.restore();
        }
    }

    /**
     * A timer for one part inside the whole (0.7.3; since 0.7.4 only on request: together they cost the render thread
     * about half as much as the pass itself). The card may work on two parts at once, so the parts are a guide; switching a part off is the proof.
     */
    private static void beginPart(String section) {
        if (partTimers) {
            GpuTimers.begin(section);
        }
    }

    private static void endPart(String section) {
        if (partTimers) {
            GpuTimers.end(section);
        }
    }

    private static void blendOver() {
        GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
    }

    /** Lays {@link #LOW} over the scene, whose color-only framebuffer is bound. */
    private static void spread(float depthA, float depthB) {
        beginPart("stratos_sand_spread");
        GL14C.glBlendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
        bind(UNIT_LOW, LOW.texture());
        GlCalls.useProgram(SPREAD.id());
        if (spreadSet != SPREAD.id()) {
            spreadSet = SPREAD.id();
            GL20C.glUniform1i(SPREAD.u(0), PostUnits.unit(UNIT_LOW));
            GL20C.glUniform1i(SPREAD.u(1), PostUnits.unit(UNIT_DEPTH));
        }
        GL20C.glUniform2f(SPREAD.u(2), depthA, depthB);
        GlCalls.drawArrays(GL11C.GL_TRIANGLES, 0, 3);
        bind(UNIT_LOW, 0);
        endPart("stratos_sand_spread");
    }

    /**
     * Binds the scene's framebuffer with its depth buffer for testing only. The depth function goes through
     * {@code RenderSystem}: {@link GlStateSnapshot} does not save it, and vanilla's cache has to stay true. LEQUAL is what
     * vanilla keeps set.
     */
    static void hardwareDepth(RenderTargets.Scene scene) {
        GlCalls.bindFramebuffer(GL30C.GL_FRAMEBUFFER, scene.framebuffer());
        GL11C.glViewport(0, 0, scene.width(), scene.height());
        RenderSystem.depthFunc(GL11C.GL_LEQUAL);
        GL11C.glEnable(GL11C.GL_DEPTH_TEST);
    }

    static void bind(int index, int texture) {
        GL13C.glActiveTexture(PostUnits.texture(index));
        GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, texture);
    }

    private static void common(PostProgram program, Vec3 camera, float seconds, boolean half) {
        GL20C.glUniform4f(program.u(0), (float) SandMotion.wrap(camera.x, SandMotion.WALL_TILE), (float) camera.y,
                (float) SandMotion.wrap(camera.z, SandMotion.WALL_TILE), seconds);
        GL20C.glUniform4f(program.u(1), windX, windZ, ColumnField.ready() ? 1f : 0f, half ? 2f : 1f);
        GL20C.glUniform4f(program.u(2), (float) phase, (float) (1.0 / SandMotion.BAND_SPACING), bandStrength(),
                SandSignal.fogShare(AtmosClient.frame()));
    }

    /** The uniforms of the grains and the walls after {@link #common}. */
    private static void places(PostProgram program, PostPasses.Context ctx, Vec3 camera, boolean storm,
                               StratosClient.SandLayers layers, float opacity) {
        Matrix4f m = ctx.viewProjection();
        GL20C.glUniformMatrix4fv(program.u(COMMON), false, GlScratch.mat4(m));
        double speed = speed(storm ? Weather.Type.STORM : Weather.Type.RAIN, StratosClient.sandSpeed.get());
        GL20C.glUniform4f(program.u(COMMON + 1), (float) driftX, (float) driftZ, (float) speed, layers.ordinal());
        GL20C.glUniform4f(program.u(COMMON + 2), rowLength(m.m00(), m.m10(), m.m20()), rowLength(m.m01(), m.m11(), m.m21()),
                opacity, 0f);
        GL20C.glUniform4f(program.u(COMMON + 3), PrecipitationMap.atX(camera), PrecipitationMap.atZ(camera),
                PrecipitationMap.texture() != 0 ? 1f : 0f, 0f);
    }

    /** How far one block can move a point in clip space along a row of the view-projection. */
    static float rowLength(float x, float y, float z) {
        return Mth.sqrt(x * x + y * y + z * z);
    }

    /** Frees the programs (the lib's shader reload, or Stratos switched off). */
    static void release() {
        GRAIN.release();
        WALL.release();
        VEIL.release();
        SPREAD.release();
        LOW.release();
        grainSet = wallSet = veilSet = spreadSet = 0;
        if (vao != 0) {
            GpuResources.deleteVertexArray(vao);
            vao = 0;
        }
    }
}
