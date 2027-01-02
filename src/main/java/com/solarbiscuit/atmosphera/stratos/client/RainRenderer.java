package com.solarbiscuit.atmosphera.stratos.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.client.CameraFluid;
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
import com.solarbiscuit.atmosphera.lib.gpu.PostUnits;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.extensions.IForgeDimensionSpecialEffects;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;

/**
 * The rain (0.2.0 "Fall"): one instanced draw of thin streaks, built and animated in the vertex shader, so the CPU
 * builds no vertices (vanilla rebuilds up to about 1,800 quads a frame on the render thread).
 * <ul>
 *   <li>Each streak's place is a hash of its index in a 48x48-block tile that wraps round the camera, fixed in the
 *   world, so the rain does not slide as you walk; it falls through a 44-block column above and below the eye.</li>
 *   <li>How many streaks: the Weather service's intensity (drizzle a few, a downpour many), times the density option.</li>
 *   <li>Where: 0.7.0: the columns {@link PrecipitationMap} says rain falls in, so rain past a desert's edge shows from
 *   inside the desert, and stops at it.</li>
 *   <li>Slant: the shared wind ({@code Wind.sample}, Gale's when installed), so Gale's tilt of vanilla's rain is not
 *   needed for these streaks. 0.7.0: at most 15 degrees off vertical (SR-10).</li>
 *   <li>Roofs: a streak below the column's rain top (the library's column field) is not drawn; the scene's depth
 *   hides streaks behind terrain. 0.5.4: decided once per streak in the vertex shader where the column field settles
 *   it (a streak under a roof is not drawn at all, one in the open skips the test in its pixels).</li>
 *   <li>The streak's alpha profile comes from the resource pack's {@code rain.png}, so rain packs still change it.</li>
 * </ul>
 * Sandstorms were drawn here until 0.7.0; they have a pass of their own ({@link SandstormPass}).
 * <p>
 * Vanilla still draws its rain where Stratos does not. 0.5.4: while nothing is left for vanilla to draw near by,
 * its whole weather loop is skipped ({@link #ownsAllPrecipitation}); otherwise only its rain columns are
 * ({@link #replacesVanilla}). 0.8.0: snow is Stratos's too ({@link SnowPass}), and each streak ends its fall at the column's
 * snow line, thinning out over 4 blocks of sleet. Splash particles and sounds stay vanilla's ({@code tickRain}), so particle
 * mods see the same particles as without Stratos. Off under a shaderpack (the feature defers).
 */
public final class RainRenderer {
    private static final ResourceLocation RAIN = new ResourceLocation("textures/environment/rain.png");
    /** 0.4.0: heavy rain and storms draw more streaks (12000 before). */
    private static final int MAX_STREAKS = 16000;
    private static AtmosFeature feature;
    /** 0.4.3: the shared post-program holder (lib 0.11.0). 0.5.4: the vertex stage reads the column field too. */
    private static final PostProgram PROGRAM = new PostProgram(Stratos.LOGGER, "Stratos rain", "Stratos rain",
            () -> GlslPrograms.header() + ColumnFieldShader.GLSL + PrecipitationMap.GLSL + RainRenderer.VERTEX,
            () -> GlslPrograms.header() + (RainRenderer.shaderDepth ? "#define STRATOS_SHADER_DEPTH\n" : "") + ColumnFieldShader.GLSL
                    + RainRenderer.FRAGMENT,
            "u_Map", "u_Rain", "atmos_ColumnField", "u_ViewProj", "u_Cam", "u_Wind", "u_Col", "u_Kind", "u_MapAt", "u_Cull",
            "u_Depth")
            // 0.8.6: all programs of the weather on the title screen, not when it first rains (20 to 60 ms each). Only as the default compiles it.
            .early(() -> RainRenderer.feature != null && RainRenderer.feature.isActive() && StratosClient.hardwareDepth.get());
    private static int vao;
    /**
     * Which side of the depth test the program was compiled for (AP-S2): the hardware's, or (file option
     * {@code rain.hardware_depth} off) a read of the depth texture in every pixel, as until 0.6.0.
     */
    private static boolean shaderDepth;
    /** 0.5.4: the program whose samplers are set (they never change, so once per compile; was every frame). */
    private static int samplersSet;
    /** The frame this pass last drew rain. */
    private static long rainFrame = -1;
    private static final Weather.Sample WEATHER = new Weather.Sample();
    private static final WindVector WIND = new WindVector();
    private static final Object COLUMN_OWNER = new Object();

    /** Blocks around the camera in which streaks are drawn (they fade out from 18 to 24), with room for their slant. */
    private static final double REACH = 26.0;
    /** Blocks above and below the eye in which they fall. */
    private static final double HEIGHT = 22.0;
    /** Blocks around the camera asked about before vanilla's loop is skipped: it reaches 10, the rest is margin. */
    private static final double VANILLA_REACH = 20.0;
    private static Class<?> effectsClass;
    private static boolean effectsOwnWeather;
    private static boolean hybridAquatic;

    private RainRenderer() {
    }

    static void register() {
        feature = AtmosFeature.builder(Stratos.MOD_ID, "rain")
                .provides(Capability.PRECIPITATION)
                .uses(AtmosFeature.Uses.WORLD_PASS)
                .switchedBy(StratosClient.rain)
                .register();
        PostPasses.register(feature, PostPasses.Stage.CLOUDS, 20, "stratos_rain", RainRenderer::render);
        com.solarbiscuit.atmosphera.lib.options.AtmosReload.register(Stratos.MOD_ID, RainRenderer::release);
        AtmosClient.onLeaveLevel(RainRenderer::leaveLevel);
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
     * 0.5.4: whether vanilla's whole {@code renderSnowAndRain} can be skipped, because nothing is left for it to draw.
     * 0.7.0 (AP-S4): decided by {@link PrecipitationMap}, so a sandstorm with no rain or snow in reach skips it too. Not
     * while snow falls (or could: columns not read yet) or rain within 20 blocks that Stratos does not draw,
     * while the dimension draws its own weather (Forge's {@code renderSnowAndRain} hook), or below sea level with Hybrid
     * Aquatic (its marine snow hooks the same method). Skipping saves vanilla's 441 biome and height reads and as many
     * random-generator allocations a frame. Render thread.
     */
    public static boolean ownsAllPrecipitation() {
        if (!PrecipitationMap.fresh()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) {
            return false;
        }
        Vec3 camera = mc.gameRenderer.getMainCamera().getPosition();
        if (!SnowPass.replacesVanilla() && PrecipitationMap.vanillaSnowWithin(camera, VANILLA_REACH)
                || !replacesVanilla() && PrecipitationMap.vanillaRainWithin(camera, VANILLA_REACH)) {
            return false;
        }
        if (hybridAquatic && camera.y < level.getSeaLevel()) {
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
            return;
        }
        float partial = ctx.partialTick();
        // 0.5.4: no weather at all where the sky has no light (the Nether, the End).
        float rain = level.dimensionType().hasSkyLight() ? level.getRainLevel(partial) : 0f;
        if (rain < 0.01f) {
            return;
        }
        Vec3 camera = ctx.camera();
        PrecipitationMap.update(level, camera, Math.min(0.25, Math.max(0.0, AtmosClock.deltaSeconds())));
        if (CameraFluid.get(mc.gameRenderer.getMainCamera()) != FogType.NONE) {
            return;
        }
        if (!PrecipitationMap.rainWithin(camera, REACH, HEIGHT)) {
            // Snow, sand or nothing here: not this pass's. 0.8.0: on a mountain vanilla decides for whole columns by their
            // lower end, so it can hold rain here that would fall as snow or stay below the ground: left out as well.
            rainFrame = AtmosClient.frame();
            return;
        }
        Weather.current(level, partial, WEATHER);
        Weather.Type kind = WEATHER.rainType();
        Wind.sample(level, camera.x, camera.y, camera.z, partial, WIND);
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable() || !compile()) {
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
                slantK = kind == Weather.Type.STORM ? 1.15f : 1f;
            }
            default -> {
            }
        }
        float density = StratosClient.density.get().floatValue();
        int count = (int) Math.min(MAX_STREAKS, 9000f * intensity * countK * density);
        if (count <= 0) {
            return;
        }
        FrameUniforms.update(AtmosClient.frame());
        GlStateSnapshot saved = GlStateSnapshot.save();
        boolean timed = false;
        try {
            if (!shaderDepth) {
                SandstormPass.hardwareDepth(scene);
            } else if (RenderTargets.bindColorOnly(scene)) {
                SandstormPass.bind(3, scene.depthTexture());
            } else {
                return;
            }
            timed = true;
            GpuTimers.begin("stratos_rain_draw");
            SandstormPass.bind(0, PrecipitationMap.texture());
            SandstormPass.bind(1, mc.getTextureManager().getTexture(RAIN).getId());
            SandstormPass.bind(2, ColumnField.ready() ? ColumnField.texture() : 0);
            GlCalls.useProgram(PROGRAM.id());
            if (samplersSet != PROGRAM.id()) {
                GL20C.glUniform1i(PROGRAM.u(0), PostUnits.unit(0));
                GL20C.glUniform1i(PROGRAM.u(1), PostUnits.unit(1));
                GL20C.glUniform1i(PROGRAM.u(2), PostUnits.unit(2));
                GL20C.glUniform1i(PROGRAM.u(10), PostUnits.unit(3));
                samplersSet = PROGRAM.id();
            }
            GL20C.glUniformMatrix4fv(PROGRAM.u(3), false, com.solarbiscuit.atmosphera.lib.gpu.GlScratch.mat4(ctx.viewProjection()));
            double t = AtmosClock.worldSeconds(level, partial);
            // The camera's place within the 48-block tile (double precision here, small floats in the shader).
            GL20C.glUniform4f(PROGRAM.u(4), (float) SandMotion.wrap(camera.x, 48.0), (float) camera.y, (float) SandMotion.wrap(camera.z, 48.0),
                    (float) (t % 3600.0));
            float opacity = StratosClient.opacity.get().floatValue();
            float column = ColumnField.ready() ? 1f : 0f;
            float daylight = level.getSkyDarken(partial);
            GL11C.glEnable(GL11C.GL_BLEND);
            GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
            GlCalls.bindVertexArray(vao);
            float slant = SandMotion.rainSlant(WIND.strength, WIND.gust, slantK);
            float[] fog = RenderSystem.getShaderFogColor();
            GL20C.glUniform4f(PROGRAM.u(5), WIND.dirX * slant, WIND.dirZ * slant, column,
                    0.5f * opacity * alphaK * Math.min(1f, rain * 1.5f));
            GL20C.glUniform4f(PROGRAM.u(6), fog[0] * daylight, fog[1] * daylight, fog[2] * daylight, dark);
            GL20C.glUniform4f(PROGRAM.u(7), lenK, widthK, speedK, 0f);
            GL20C.glUniform4f(PROGRAM.u(8), PrecipitationMap.atX(camera), PrecipitationMap.atZ(camera),
                    PrecipitationMap.texture() != 0 ? 1f : 0f, PrecipitationMap.floorY());
            org.joml.Matrix4f m = ctx.viewProjection();
            GL20C.glUniform2f(PROGRAM.u(9), SandstormPass.rowLength(m.m00(), m.m10(), m.m20()),
                    SandstormPass.rowLength(m.m01(), m.m11(), m.m21()));
            // 0.5.4: four corners a streak as a strip (was six vertices).
            GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 4, count);
            rainFrame = AtmosClient.frame();
        } finally {
            if (timed) {
                GpuTimers.end("stratos_rain_draw");
            }
            for (int i = 0; i < 4; i++) {
                SandstormPass.bind(i, 0);
            }
            saved.restore();
        }
    }

    /** 0.5.4: leaving a level: the frame of its last rain stays behind. Main thread. */
    private static void leaveLevel() {
        rainFrame = -1;
        effectsClass = null;
    }

    /** The program and the empty vertex array the streaks are drawn with; false when the program did not compile. */
    private static boolean compile() {
        boolean inShader = !StratosClient.hardwareDepth.get();
        if (inShader != shaderDepth) {
            shaderDepth = inShader;
            PROGRAM.release();
            samplersSet = 0;
        }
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
            uniform vec4 u_Wind;   // xy: slant (horizontal blocks per block of fall), z: 1 = column field bound, w: alpha
            uniform vec4 u_Kind;   // 0.4.0: x length, y width, z fall speed
            uniform vec2 u_Cull;   // 0.7.0: clip units per block across and up the screen
            out vec2 v_Uv;
            out vec3 v_Rel;
            out float v_Fade;
            out float v_Variant;
            flat out float v_Roof; // 0.5.4: 1 = the pixels test the roof, 0 = in the open

            // One cycle an hour, in radians a second. 0.5.4: every motion below repeats a whole number of times an hour,
            // so the hourly wrap of u_Cam.w moves nothing (each streak jumped once an hour).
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
                // 0.7.0 (SR-10): 15 degrees off vertical at most (its tangent, SandMotion.MAX_RAIN_SLANT), whatever the wind.
                slant *= min(1.0, 0.268 / max(length(slant), 1e-4));
                // The tail points upwind (up and back along the fall); the drop moves downwind as it falls (0.2.1 had
                // the sign the other way: streaks drifted upwind and looked as if falling backwards).
                vec3 fall = normalize(vec3(-slant.x, 1.0, -slant.y));
                // 0.7.0 (AP-S3): the tile is wrapped after the slant's shift. It was wrapped before, so the shift carried
                // streaks high above and far below the eye out of the tile and nothing took their place: the rain thinned
                // out overhead and underfoot. The seam is 24 blocks out, where streaks have faded.
                vec2 rel = mod(p - u_Cam.xz - slant * y + 24.0, 48.0) - 24.0;
                vec3 base = vec3(rel.x, y, rel.y);
                // A thin quad along the fall, turned to face the eye.
                // 0.7.3: a streak that points straight at the eye has no side; it gets no width instead of not a number.
                vec3 side = cross(fall, base / max(length(base), 1e-4) + vec3(0.0, 1e-4, 0.0));
                side /= max(length(side), 1e-6);
                float width = (0.022 + 0.0025 * length(base)) * u_Kind.y;
                vec3 pos = base + side * (q.x - 0.5) * width + fall * q.y * len;
                v_Uv = q;
                v_Rel = pos;
                v_Variant = float(h & 3u);
                // Thin out near the camera (vanilla's splashes and the screen edge) and far away.
                float d = length(base.xz);
                v_Fade = smoothstep(0.6, 2.0, length(base)) * (1.0 - smoothstep(18.0, 24.0, d));
                // 0.5.4: not drawn when too faint for any pixel to show (beyond 24 blocks: about a fifth of the tile) or
                // under a roof; streaks in the open skip the roof test in their pixels. 0.7.0 (AP-S1): a streak out of view
                // leaves before any texture is read, then one in a column where no rain falls. That lookup is shifted by up
                // to 1.5 blocks per streak, so the map's 4-block edge is not a line.
                gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                v_Roof = 0.0;
                if (v_Fade * u_Wind.w < 0.003) {
                    return;
                }
                vec4 mid = u_ViewProj * vec4(base + fall * (0.5 * len), 1.0);
                vec2 reach = mid.w + (0.5 * len + width) * (u_Cull + 1.0);
                if (abs(mid.x) > reach.x || abs(mid.y) > reach.y) {
                    return;
                }
                vec2 shift = (vec2(rain_unit(rain_hash(h + 5u)), rain_unit(rain_hash(h + 6u))) - 0.5) * 3.0;
                // 0.8.0: above the column's snow line it falls as snow (SnowPass), with the two mixed around it.
                float snow = stratos_snowShare(base.xz + shift, u_Cam.y + y);
                if (snow < 0.0 || rain_unit(rain_hash(h + 7u)) < snow) {
                    return;
                }
                vec3 hw = side * (0.5 * width), fl = fall * len;
                v_Roof = rain_shelter(base - hw, base + hw, base - hw + fl, base + hw + fl);
                if (v_Roof > -0.5) {
                    gl_Position = u_ViewProj * vec4(pos, 1.0);
                }
            }
            """;

    static final String FRAGMENT = """
            #ifdef STRATOS_SHADER_DEPTH
            uniform sampler2D u_Depth;
            #endif
            uniform sampler2D u_Rain;
            uniform vec4 u_Wind;
            uniform vec4 u_Col;    // rgb: the light of the air (fog color times daylight); w: 0.4.0 darkness
            in vec2 v_Uv;
            in vec3 v_Rel;
            in float v_Fade;
            in float v_Variant;
            flat in float v_Roof;
            out vec4 fragColor;

            void main() {
                // Behind the scene: hidden. 0.7.0 (AP-S2): the hardware's depth test does it, before this runs.
                #ifdef STRATOS_SHADER_DEPTH
                if (gl_FragCoord.z > texelFetch(u_Depth, ivec2(gl_FragCoord.xy), 0).r) {
                    discard;
                }
                #endif
                // Under a roof (below the column's rain top): no rain. 0.5.4: only where the vertex stage left it open.
                if (v_Roof > 0.5) {
                    float top = atmos_rainTop(v_Rel);
                    if (top > ATMOS_NO_COLUMN && v_Rel.y + atmos_CameraPos.y < top) {
                        discard;
                    }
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
