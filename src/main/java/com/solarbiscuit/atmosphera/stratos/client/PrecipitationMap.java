package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.gpu.AtmosGl;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.NativeMemory;
import com.solarbiscuit.atmosphera.lib.gpu.PostUnits;
import com.solarbiscuit.atmosphera.lib.gpu.Uploads;
import com.solarbiscuit.atmosphera.lib.world.SandRule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.ChunkEvent;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;

import java.nio.ByteBuffer;

/**
 * What falls in each column around the camera (0.7.0, D0): nothing, rain, snow, sand, red sand or dust, 256 blocks across in
 * texels of 4 blocks, as a 64x64 texture for the rain, snow and sand shaders and as a copy for the CPU. Before, one biome (the
 * camera's) decided for everything in view, so rain and sand stopped at once at a desert's edge.
 * <p>
 * 0.8.0: each texel also holds its <b>snow line</b>, the height where rain turns to snow (vanilla's temperature falls with
 * height), and the light of lamps near its ground, so RGBA8 instead of R8. Rain and snow read the line drop by drop, with 4
 * blocks of sleet between: a mountain is white above it and rainy below, whatever the camera's height.
 * <ul>
 *   <li><b>Reading a texel</b> follows vanilla's rule for its weather columns: the biome, and the precipitation at the lower
 *   end of the drawn column. {@link SandRule} says what blows where nothing falls. Columns of chunks that are not loaded
 *   are unknown, and are read when their chunk arrives.</li>
 *   <li><b>Work:</b> the first frame reads the 512 texels nearest to the camera, the next ones the rest. After that a step over
 *   a texel edge costs 64 readings, and about 600 a second go round what is known (the height of the camera decides
 *   between rain and snow), half of them within 20 blocks. Runs only while it rains or sand still settles.</li>
 *   <li><b>Vanilla's weather loop</b> is skipped by asking this copy ({@link #snowWithin}, {@link #rainWithin}); it replaced
 *   0.5.4's row by row sweep.</li>
 * </ul>
 * Render thread only.
 */
public final class PrecipitationMap {
    /** Readings a frame while most of the map is empty, and once it is filled. */
    private static final int FILL = 512;
    private static final int STEP = 64;
    /** Readings a second that go round texels already known. */
    private static final double REFRESH_PER_SECOND = 600.0;
    /** The refreshed square around the camera: 5 texels each way, 20 blocks. */
    private static final int NEAR = 5;
    private static final int NEAR_SIDE = 2 * NEAR + 1;
    private static final int TEXELS = PrecipitationGrid.N * PrecipitationGrid.N;
    private static final int BYTES = 4 * TEXELS;
    /** Temperature is the same below here (vanilla: up to 80), so this is the lowest height asked. */
    private static final int WARMEST = 64;
    /** Lamps light flakes up to this far above the ground they stand on. */
    private static final int LAMP_REACH = 4;
    /** After this many frames without an update everything is read again (chunks and heights changed meanwhile). */
    private static final int STALE_FRAMES = 40;

    private static final PrecipitationGrid GRID = new PrecipitationGrid();
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static final Cold COLD = new Cold();
    private static int texture;
    private static ByteBuffer staging;
    private static long updated = Long.MIN_VALUE / 2;
    /** The world's lowest height, from which snow lines count. */
    private static int floor;
    private static double refreshDue;
    private static int nearCursor;
    private static int farCursor;

    private PrecipitationMap() {
    }

    static void register() {
        MinecraftForge.EVENT_BUS.addListener((ChunkEvent.Load e) -> {
            // 0.7.3: only the level the player is in. Mods load chunks into client levels of their own (previews, views
            // through portals), and those queued their coordinates here.
            if (texture != 0 && e.getLevel() == Minecraft.getInstance().level) {
                int tx = e.getChunk().getPos().getMinBlockX() / PrecipitationGrid.TEXEL;
                int tz = e.getChunk().getPos().getMinBlockZ() / PrecipitationGrid.TEXEL;
                for (int i = 0; i < 16; i++) {
                    GRID.enqueue(tx + (i & 3), tz + (i >> 2));
                }
            }
        });
        AtmosClient.onLeaveLevel(PrecipitationMap::release);
    }

    /** Brings the map up to date for this frame; the second caller of a frame finds it done. */
    static void update(ClientLevel level, Vec3 camera, double dt) {
        long frame = AtmosClient.frame();
        if (updated == frame || AtmosClient.leaving(level)) {
            return;
        }
        if (texture == 0) {
            create();
        }
        boolean stale = frame - updated > STALE_FRAMES;
        updated = frame;
        floor = level.getMinBuildHeight();
        GRID.moveTo(PrecipitationGrid.texel(camera.x), PrecipitationGrid.texel(camera.z));
        if (stale) {
            GRID.enqueueAll();
        }
        int eye = Mth.floor(camera.y);
        int radius = Minecraft.useFancyGraphics() ? 10 : 5;
        int budget = GRID.waiting() > TEXELS / 4 ? FILL : STEP;
        for (int slot; budget > 0 && (slot = GRID.poll()) >= 0; budget--) {
            read(level, slot, eye, radius);
        }
        refreshDue = Math.min(refreshDue + dt * REFRESH_PER_SECOND, STEP);
        for (; refreshDue >= 2.0; refreshDue -= 2.0) {
            nearCursor = (nearCursor + 1) % (NEAR_SIDE * NEAR_SIDE);
            int slot = PrecipitationGrid.slot(GRID.centerX() - NEAR + nearCursor % NEAR_SIDE,
                    GRID.centerZ() - NEAR + nearCursor / NEAR_SIDE);
            read(level, slot, eye, radius);
            farCursor = (farCursor + 1) % TEXELS;
            read(level, farCursor, eye, radius);
        }
        upload();
    }

    private static void read(ClientLevel level, int slot, int eye, int radius) {
        int x = GRID.texelX(slot) * PrecipitationGrid.TEXEL + PrecipitationGrid.TEXEL / 2;
        int z = GRID.texelZ(slot) * PrecipitationGrid.TEXEL + PrecipitationGrid.TEXEL / 2;
        // Not level.hasChunk: the client's always says yes, and a missing chunk answers as plains.
        if (!level.getChunkSource().hasChunk(x >> 4, z >> 4)) {
            GRID.set(slot, PrecipitationGrid.UNKNOWN);
            return;
        }
        int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
        // From inside a cave the column above counts, not the cave's own biome.
        Holder<Biome> biome = level.getBiome(POS.set(x, Math.max(eye, ground), z));
        Biome.Precipitation falls = biome.value().getPrecipitationAt(POS.set(x, Math.max(eye - radius, ground), z));
        if (falls == Biome.Precipitation.NONE) {
            GRID.set(slot, of(SandRule.kindOf(biome, falls)));
            return;
        }
        COLD.biome = biome.value();
        COLD.x = x;
        COLD.z = z;
        int low = Math.max(WARMEST, floor);
        int line = PrecipitationGrid.findLine(COLD, low, Math.max(level.getMaxBuildHeight(), low + 1), floor);
        int light = level.getBrightness(LightLayer.BLOCK, POS.set(x, Mth.clamp(eye, ground, ground + LAMP_REACH), z));
        GRID.set(slot, falls == Biome.Precipitation.SNOW ? PrecipitationGrid.SNOW : PrecipitationGrid.RAIN, line, light);
    }

    /** Whether it snows at a height of one column, by vanilla's rule. One object for all columns: nothing is allocated. */
    private static final class Cold implements java.util.function.IntPredicate {
        Biome biome;
        int x;
        int z;

        @Override
        public boolean test(int y) {
            return biome.getPrecipitationAt(POS.set(x, y, z)) == Biome.Precipitation.SNOW;
        }
    }

    static byte of(SandRule.Kind kind) {
        return switch (kind) {
            case NONE -> PrecipitationGrid.NONE;
            case SAND -> PrecipitationGrid.SAND;
            case RED_SAND -> PrecipitationGrid.RED_SAND;
            case DUST -> PrecipitationGrid.DUST;
        };
    }

    /** Whether the map was brought up to date this frame or the last. */
    static boolean fresh() {
        return AtmosClient.frame() - updated <= 1;
    }

    /** What blows at the camera. */
    static SandRule.Kind stormAt(Vec3 camera) {
        return switch (GRID.at(PrecipitationGrid.texel(camera.x), PrecipitationGrid.texel(camera.z))) {
            case PrecipitationGrid.SAND -> SandRule.Kind.SAND;
            case PrecipitationGrid.RED_SAND -> SandRule.Kind.RED_SAND;
            case PrecipitationGrid.DUST -> SandRule.Kind.DUST;
            default -> SandRule.Kind.NONE;
        };
    }

    static boolean anyStorm() {
        return GRID.anyStorm();
    }

    static boolean anySand() {
        return GRID.anySand();
    }

    /** Whether vanilla could draw snow within {@code reach} blocks (one kind a column). Columns not read yet count as snow. */
    static boolean vanillaSnowWithin(Vec3 camera, double reach) {
        return GRID.within(camera.x, camera.z, reach, PrecipitationGrid.SNOW, true);
    }

    static boolean vanillaRainWithin(Vec3 camera, double reach) {
        return GRID.within(camera.x, camera.z, reach, PrecipitationGrid.RAIN, false);
    }

    /** 0.8.0: whether snow falls within {@code reach} blocks and {@code height} blocks above or below the camera. */
    static boolean snowWithin(Vec3 camera, double reach, double height) {
        return GRID.fallsWithin(camera.x, camera.z, reach, true, camera.y - height, camera.y + height + 2.0, floor, false);
    }

    static boolean rainWithin(Vec3 camera, double reach, double height) {
        return GRID.fallsWithin(camera.x, camera.z, reach, false, camera.y - height - 2.0, camera.y + height, floor, false);
    }

    /** 0.8.0: how much of what falls at the camera is snow, 0 to 1. */
    static float snowAt(Vec3 camera) {
        return GRID.snowShare(PrecipitationGrid.texel(camera.x), PrecipitationGrid.texel(camera.z), camera.y, floor);
    }

    /** {@code u_MapAt.w}. */
    static float floorY() {
        return floor;
    }

    static int texture() {
        return texture;
    }

    /** {@code u_MapAt}: the window's center relative to the camera (blocks) in xy; z: 1 while there is a map. */
    static float atX(Vec3 camera) {
        return (float) ((double) GRID.centerX() * PrecipitationGrid.TEXEL - camera.x);
    }

    static float atZ(Vec3 camera) {
        return (float) ((double) GRID.centerZ() * PrecipitationGrid.TEXEL - camera.z);
    }

    private static void create() {
        // 0.7.3: both or neither. A texture without its buffer (an allocation that failed) was taken for a finished map.
        ByteBuffer buffer = NativeMemory.calloc(BYTES);
        int made = 0;
        boolean done = false;
        int unit = AtmosGl.getInteger(GL13C.GL_ACTIVE_TEXTURE);
        try {
            made = GpuResources.texture("Stratos precipitation map");
            GL13C.glActiveTexture(PostUnits.texture(0));
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, made);
            Uploads.begin(1);
            try {
                GlCalls.texImage2D(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_RGBA8, PrecipitationGrid.N, PrecipitationGrid.N, 0,
                        GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, buffer);
            } finally {
                Uploads.end();
            }
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL12C.GL_TEXTURE_MAX_LEVEL, 0);
            GpuResources.textureBytes(made, BYTES);
            done = true;
        } finally {
            GL13C.glActiveTexture(PostUnits.texture(0));
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(unit);
            if (!done) {
                if (made != 0) {
                    GpuResources.deleteTexture(made);
                }
                NativeMemory.free(buffer);
            }
        }
        texture = made;
        staging = buffer;
        GRID.clear();
    }

    private static void upload() {
        long rows = GRID.takeDirtyRows();
        if (rows == 0L) {
            return;
        }
        int n = PrecipitationGrid.N;
        // 0.7.3: one upload from the first changed row to the last, at most 16 KB (it was one for each row, up to eight).
        int first = Long.numberOfTrailingZeros(rows);
        int count = 64 - Long.numberOfLeadingZeros(rows) - first;
        int unit = AtmosGl.getInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(PostUnits.texture(0));
        GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, texture);
        Uploads.begin(1);
        try {
            staging.clear();
            GRID.write(staging, first, count);
            staging.flip();
            GlCalls.texSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, first, n, count, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, staging);
        } finally {
            Uploads.end();
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            GL13C.glActiveTexture(unit);
        }
    }

    /** Leaving a level, or Stratos switched off: the map goes; the next storm builds it again. */
    static void release() {
        if (texture != 0) {
            GpuResources.deleteTexture(texture);
            texture = 0;
        }
        if (staging != null) {
            NativeMemory.free(staging);
            staging = null;
        }
        GRID.clear();
        COLD.biome = null;
        updated = Long.MIN_VALUE / 2;
        refreshDue = 0.0;
    }

    /** The lookup, for vertex shaders that include the lib's header. */
    static final String GLSL = """
            uniform sampler2D u_Map;
            uniform vec4 u_MapAt;  // xy: the map's center relative to the camera (blocks), z: 1 = there is a map,
                                   // w: the world's floor, from which snow lines count
            #define FALLS_RAIN 2
            #define FALLS_SNOW 3
            #define FALLS_SAND 4
            #define FALLS_RED_SAND 5
            #define FALLS_DUST 6
            // What falls in the column at a camera-relative place; 0 where it is not known (outside, not read yet).
            int stratos_falls(vec2 rel) {
                vec2 off = abs(rel - u_MapAt.xy);
                if (u_MapAt.z < 0.5 || !(max(off.x, off.y) < 120.0)) {
                    return 0;
                }
                ivec2 t = ivec2(floor((rel + atmos_CameraPos.xz) * 0.25)) & ivec2(63);
                return int(texelFetch(u_Map, t, 0).r * 255.0 + 0.5);
            }
            // 0.8.0: how much of what falls at a camera-relative place, at a world height, is snow: 0 to 1 over the 4 blocks of
            // sleet around the column's snow line; -1 where neither rain nor snow falls (PrecipitationGrid.share).
            float stratos_snowShare(vec2 rel, float y) {
                vec2 off = abs(rel - u_MapAt.xy);
                if (u_MapAt.z < 0.5 || !(max(off.x, off.y) < 120.0)) {
                    return -1.0;
                }
                vec4 t = floor(texelFetch(u_Map, ivec2(floor((rel + atmos_CameraPos.xz) * 0.25)) & ivec2(63), 0) * 255.0 + 0.5);
                if (t.r != 2.0 && t.r != 3.0) {
                    return -1.0;
                }
                return t.g < 0.5 ? 1.0 : t.g > 254.5 ? 0.0 : clamp((y - (u_MapAt.w + t.g * 2.0) + 2.0) * 0.25, 0.0, 1.0);
            }
            // 0.8.0: the light of lamps near the ground at a camera-relative place, 0 to 1, smooth between the texels.
            float stratos_lampLight(vec2 rel) {
                vec2 at = (rel + atmos_CameraPos.xz) * 0.25 - 0.5;
                vec2 i = floor(at);
                vec2 f = at - i;
                ivec2 a = ivec2(i) & ivec2(63);
                ivec2 b = (ivec2(i) + 1) & ivec2(63);
                float l = mix(mix(texelFetch(u_Map, a, 0).b, texelFetch(u_Map, ivec2(b.x, a.y), 0).b, f.x),
                        mix(texelFetch(u_Map, ivec2(a.x, b.y), 0).b, texelFetch(u_Map, b, 0).b, f.x), f.y);
                return l * (255.0 / 15.0);
            }
            """;
}
