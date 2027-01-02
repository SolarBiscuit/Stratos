package com.solarbiscuit.atmosphera.stratos.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlScratch;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.PostPasses;
import com.solarbiscuit.atmosphera.lib.gpu.PostProgram;
import com.solarbiscuit.atmosphera.lib.gpu.PostUnits;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/**
 * What the soft parts of a storm share, sand and snow alike (0.8.0; {@link SandstormPass} held it before): the haze over the
 * view, and the half-size picture that haze and walls are drawn into and laid over the scene from (0.7.3). The passes draw one
 * after the other, so one picture serves both. Render thread only.
 */
final class SoftLayer {
    /** Texture places every storm program uses. */
    static final int UNIT_DEPTH = 0;
    static final int UNIT_COLUMN = 1;
    static final int UNIT_MAP = 2;
    static final int UNIT_LOW = 3;
    /** The first uniforms of every storm program ({@link SandGlsl#COMMON}), in the order {@link #common} sets them. */
    static final int COMMON = 3;
    /** Frames the half-size picture is kept after its last use. */
    private static final int KEPT = 2;

    private static final PostProgram HAZE = new PostProgram(Stratos.LOGGER, "Stratos storm haze", "Stratos storm haze",
            () -> GlslPrograms.header() + SandGlsl.COMMON + SandGlsl.HAZE_VERTEX,
            () -> GlslPrograms.header() + SandGlsl.COMMON + SandGlsl.HAZE_FRAGMENT,
            "u_Cam", "u_Wind", "u_Band", "u_InvViewProj", "u_Depth", "u_Lens", "u_Haze", "u_Reach");
    /** Puts walls and haze over the scene when they were drawn in half size (0.7.3). */
    private static final PostProgram SPREAD = new PostProgram(Stratos.LOGGER, "Stratos storm spread", "Stratos storms in half size",
            () -> SandGlsl.SPREAD_VERTEX,
            () -> GlslPrograms.header() + SandGlsl.SPREAD_FRAGMENT,
            "u_Low", "u_Depth", "u_Lens");
    /** Walls and haze in half size: color times cover, and cover. Held only while a storm with walls blows. */
    private static final RenderTargets.Target LOW = RenderTargets.create("Stratos storms, half size", 2, GL30C.GL_RGBA16F, true);
    /** The programs whose samplers are set: they never change, so once per compile. */
    private static int hazeSet;
    private static int spreadSet;
    private static long lowFrame = Long.MIN_VALUE / 2;

    private SoftLayer() {
    }

    /** 0.8.6: has both programs compiled on the title screen. Called at the start: this class is not loaded before the first storm otherwise. */
    static void register() {
        HAZE.early(() -> SandstormPass.active() && StratosClient.sandHaze.get() > 0.0
                || SnowPass.active() && StratosClient.snowWhiteout.get() > 0.0);
        SPREAD.early(() -> SandstormPass.walled() && StratosClient.sandHalfSize.get()
                || SnowPass.veiled() && StratosClient.snowHalfSize.get());
    }

    static boolean hazeReady() {
        return HAZE.ready();
    }

    /** Whether this frame's soft parts can go through the half-size picture. */
    static boolean halfReady(RenderTargets.Scene scene) {
        if (!SPREAD.ready() || !LOW.ensure(scene)) {
            return false;
        }
        lowFrame = AtmosClient.frame();
        return true;
    }

    /**
     * Binds what the soft parts are drawn to and sets their blending: the half-size picture, emptied, or the scene's color.
     * False when there is nothing to draw to.
     */
    static boolean open(RenderTargets.Scene scene, boolean half) {
        if (!half) {
            blendOver();
            return RenderTargets.bindColorOnly(scene);
        }
        LOW.bindWrite();
        // 0.7.4: the plain clear costs the render thread less than glClearBufferfv (AMD). It leaves the clear color at
        // nothing, vanilla's own start value; vanilla sets its color before it clears the world's picture.
        RenderSystem.clearColor(0f, 0f, 0f, 0f);
        GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT);
        // Gathers color times cover, so that the result can be laid over the scene in one go.
        GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA);
        return true;
    }

    /** The haze over the whole view, in a color; {@code cover}: the most of it, {@code reach}: 1 / its reach in blocks. */
    static void haze(PostPasses.Context ctx, Storm storm, boolean half, float depthA, float depthB, float r, float g, float b,
                     float cover, float reach) {
        GlCalls.useProgram(HAZE.id());
        if (hazeSet != HAZE.id()) {
            hazeSet = HAZE.id();
            GL20C.glUniform1i(HAZE.u(COMMON + 1), PostUnits.unit(UNIT_DEPTH));
        }
        common(HAZE, storm, half);
        GL20C.glUniformMatrix4fv(HAZE.u(COMMON), false, GlScratch.mat4(ctx.invViewProjection()));
        GL20C.glUniform4f(HAZE.u(COMMON + 2), depthA, depthB, 0f, 0f);
        GL20C.glUniform4f(HAZE.u(COMMON + 3), r, g, b, cover);
        GL20C.glUniform4f(HAZE.u(COMMON + 4), reach, 0f, 0f, 0f);
        GlCalls.drawArrays(GL11C.GL_TRIANGLES, 0, 3);
    }

    /** Lays the half-size picture over the scene, whose color-only framebuffer is bound. */
    static void spread(float depthA, float depthB) {
        GL14C.glBlendFuncSeparate(GL11C.GL_ONE, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
        SandstormPass.bind(UNIT_LOW, LOW.texture());
        GlCalls.useProgram(SPREAD.id());
        if (spreadSet != SPREAD.id()) {
            spreadSet = SPREAD.id();
            GL20C.glUniform1i(SPREAD.u(0), PostUnits.unit(UNIT_LOW));
            GL20C.glUniform1i(SPREAD.u(1), PostUnits.unit(UNIT_DEPTH));
        }
        GL20C.glUniform2f(SPREAD.u(2), depthA, depthB);
        GlCalls.drawArrays(GL11C.GL_TRIANGLES, 0, 3);
        SandstormPass.bind(UNIT_LOW, 0);
    }

    static void blendOver() {
        GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
    }

    /** What {@link SandGlsl#COMMON} needs to know of a storm; each pass keeps one and fills it once a frame. */
    static final class Storm {
        Vec3 camera = Vec3.ZERO;
        float seconds;
        float windX = 1f;
        float windZ;
        /** The gust fronts at the camera (SandMotion.bandPhase), how strong they are, and what another mod's fog covers. */
        double phase;
        float bands;
        float fogShare;
    }

    static void common(PostProgram program, Storm storm, boolean half) {
        GL20C.glUniform4f(program.u(0), (float) SandMotion.wrap(storm.camera.x, SandMotion.WALL_TILE), (float) storm.camera.y,
                (float) SandMotion.wrap(storm.camera.z, SandMotion.WALL_TILE), storm.seconds);
        GL20C.glUniform4f(program.u(1), storm.windX, storm.windZ, ColumnField.ready() ? 1f : 0f, half ? 2f : 1f);
        GL20C.glUniform4f(program.u(2), (float) storm.phase, (float) (1.0 / SandMotion.BAND_SPACING), storm.bands, storm.fogShare);
    }

    /** Fair weather for one of the passes: the picture goes when the other has not used it either. */
    static void idle() {
        if (AtmosClient.frame() - lowFrame > KEPT) {
            LOW.release();
        }
    }

    /** Leaving a level. */
    static void releasePicture() {
        LOW.release();
    }

    /** Frees everything (the lib's shader reload, or Stratos switched off). */
    static void release() {
        HAZE.release();
        SPREAD.release();
        LOW.release();
        hazeSet = spreadSet = 0;
    }
}
