package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The field's world-fixed forcing from the real world (server): surface height, land and dryness on a 128-block world
 * grid, from the chunk generator's noise ({@code getBaseHeight}, which works for chunks never generated) and the noise
 * biome's downfall. Kept in blocks of 16×16 grid points (2 km squares, about 3 KB each), filled on one low-priority
 * worker thread as they are first asked for; until a block is known, and for generators without noise (flat, void,
 * unknown), the P0 synthetic world stands in. Lookups are lock-free and allocate nothing once a block is known.
 */
final class TerrainCache {
    private static final double CELL = 128;
    private static final int B = 16, BB = B * B;
    /** At most this many blocks (about 6 MB); past it the cache starts again (the field's frame drifts slowly). */
    private static final int MAX_BLOCKS = 2048;
    private static final int MAX_QUEUED = 256;
    private static final float[] PENDING = new float[0];

    private final ServerLevel level;
    private final int seed;
    private final boolean real;
    /** Block key to {height, land, dry} × 256, row-major; {@link #PENDING} while computed. */
    private final ConcurrentHashMap<Long, float[]> blocks = new ConcurrentHashMap<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final double[] synth = new double[3];
    private double[] gridScratch = new double[0];
    /** 0.5.5: the blocks under one grid (3×3 at most), looked up once a grid (were looked up per point, boxing keys). */
    private float[][] gridBlocks = new float[9][];
    private final ExecutorService worker;
    private volatile boolean closed;
    // the last block looked up (the server thread asks for the same block many times in a row)
    private long lastKey = Long.MIN_VALUE;
    private float[] lastBlock;

    TerrainCache(ServerLevel level, int seed) {
        this.level = level;
        this.seed = seed;
        this.real = level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator;
        this.worker = real ? Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Stratos field terrain");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        }) : null;
    }

    void close() {
        closed = true;
        if (worker != null) {
            worker.shutdownNow();
        }
        blocks.clear();
        lastBlock = null;
    }

    boolean real() {
        return real;
    }

    int knownBlocks() {
        return blocks.size();
    }

    /** out = surface height (blocks), land 0..1, dryness 0..1 at a world position: bilinear over the grid. */
    void sample(double xw, double zw, double[] out) {
        if (!real) {
            Climatology.syntheticTerrain(seed, xw, zw, out);
            return;
        }
        double gx = xw / CELL - 0.5, gz = zw / CELL - 0.5;
        int ix = (int) Math.floor(gx), iz = (int) Math.floor(gz);
        double fx = gx - ix, fz = gz - iz;
        double h = 0, land = 0, dry = 0;
        for (int k = 0; k < 4; k++) {
            int cx = ix + (k & 1), cz = iz + (k >> 1);
            double w = ((k & 1) == 0 ? 1 - fx : fx) * ((k >> 1) == 0 ? 1 - fz : fz);
            float[] b = block(cx >> 4, cz >> 4);
            if (b == null) {
                Climatology.syntheticTerrain(seed, (cx + 0.5) * CELL, (cz + 0.5) * CELL, synth);
                h += w * synth[0];
                land += w * synth[1];
                dry += w * synth[2];
            } else {
                int o = 3 * ((cz & 15) * B + (cx & 15));
                h += w * b[o];
                land += w * b[o + 1];
                dry += w * b[o + 2];
            }
        }
        out[0] = h;
        out[1] = land;
        out[2] = dry;
    }

    /**
     * {@link #sample} for a w×w grid of points one grid step (128 blocks) apart from (x0, z0): the (w+1)² grid points
     * are fetched once (a few block lookups a row) and every point shares the same bilinear weights. Server thread.
     */
    void grid(double x0, double z0, int w, double[] hb, double[] land, double[] dry) {
        if (!real) {
            for (int j = 0; j < w; j++) {
                for (int i = 0; i < w; i++) {
                    Climatology.syntheticTerrain(seed, x0 + i * CELL, z0 + j * CELL, synth);
                    int o = j * w + i;
                    hb[o] = synth[0];
                    land[o] = synth[1];
                    dry[o] = synth[2];
                }
            }
            return;
        }
        double gx = x0 / CELL - 0.5, gz = z0 / CELL - 0.5;
        int ix0 = (int) Math.floor(gx), iz0 = (int) Math.floor(gz);
        double fx = gx - ix0, fz = gz - iz0;
        int g = w + 1;
        if (gridScratch.length < 3 * g * g) {
            gridScratch = new double[3 * g * g];
        }
        double[] s = gridScratch;
        int bx0 = ix0 >> 4, bz0 = iz0 >> 4;
        int nbx = ((ix0 + g - 1) >> 4) - bx0 + 1, nbz = ((iz0 + g - 1) >> 4) - bz0 + 1;
        if (gridBlocks.length < nbx * nbz) {
            gridBlocks = new float[nbx * nbz][];
        }
        float[][] near = gridBlocks;
        for (int bj = 0; bj < nbz; bj++) {
            for (int bi = 0; bi < nbx; bi++) {
                near[bj * nbx + bi] = block(bx0 + bi, bz0 + bj);
            }
        }
        for (int jj = 0; jj < g; jj++) {
            for (int ii = 0; ii < g; ii++) {
                int cx = ix0 + ii, cz = iz0 + jj, a = 3 * (jj * g + ii);
                float[] b = near[((cz >> 4) - bz0) * nbx + ((cx >> 4) - bx0)];
                if (b == null) {
                    Climatology.syntheticTerrain(seed, (cx + 0.5) * CELL, (cz + 0.5) * CELL, synth);
                    s[a] = synth[0];
                    s[a + 1] = synth[1];
                    s[a + 2] = synth[2];
                } else {
                    int o = 3 * ((cz & 15) * B + (cx & 15));
                    s[a] = b[o];
                    s[a + 1] = b[o + 1];
                    s[a + 2] = b[o + 2];
                }
            }
        }
        java.util.Arrays.fill(near, 0, nbx * nbz, null);
        double w00 = (1 - fx) * (1 - fz), w10 = fx * (1 - fz), w01 = (1 - fx) * fz, w11 = fx * fz;
        for (int j = 0; j < w; j++) {
            for (int i = 0; i < w; i++) {
                int a = 3 * (j * g + i), b = a + 3, c = a + 3 * g, d = c + 3;
                int o = j * w + i;
                hb[o] = w00 * s[a] + w10 * s[b] + w01 * s[c] + w11 * s[d];
                land[o] = w00 * s[a + 1] + w10 * s[b + 1] + w01 * s[c + 1] + w11 * s[d + 1];
                dry[o] = w00 * s[a + 2] + w10 * s[b + 2] + w01 * s[c + 2] + w11 * s[d + 2];
            }
        }
    }

    /** The block's values, or null while unknown (queues it). Server thread. */
    private float[] block(int bx, int bz) {
        long key = ((long) bx << 32) ^ (bz & 0xFFFFFFFFL);
        if (key == lastKey && lastBlock != null) {
            return lastBlock;
        }
        float[] b = blocks.get(key);
        if (b != null && b != PENDING) {
            lastKey = key;
            lastBlock = b;
            return b;
        }
        if (b == null && !closed && queued.get() < MAX_QUEUED) {
            if (blocks.size() >= MAX_BLOCKS) {
                blocks.clear();
                lastBlock = null;
            }
            if (blocks.putIfAbsent(key, PENDING) == null) {
                queued.incrementAndGet();
                worker.execute(() -> {
                    try {
                        if (!closed) {
                            blocks.put(key, compute(bx, bz));
                        }
                    } catch (RuntimeException e) {
                        blocks.remove(key);
                        Stratos.LOGGER.debug("Field terrain at block {}, {}: {}", bx, bz, e.toString());
                    } finally {
                        queued.decrementAndGet();
                    }
                });
            }
        }
        return null;
    }

    private float[] compute(int bx, int bz) {
        ChunkGenerator gen = level.getChunkSource().getGenerator();
        RandomState rs = level.getChunkSource().randomState();
        int sea = gen.getSeaLevel();
        float[] out = new float[3 * BB];
        for (int j = 0; j < B; j++) {
            for (int i = 0; i < B; i++) {
                int x = (int) Math.floor(((bx * B + i) + 0.5) * CELL), z = (int) Math.floor(((bz * B + j) + 0.5) * CELL);
                int floor = gen.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, rs);
                float downfall = gen.getBiomeSource().getNoiseBiome(QuartPos.fromBlock(x),
                        QuartPos.fromBlock(Math.max(floor, sea)), QuartPos.fromBlock(z), rs.sampler())
                        .value().getModifiedClimateSettings().downfall();
                int o = 3 * (j * B + i);
                out[o] = Math.max(floor, sea);
                out[o + 1] = (float) Climatology.smooth(sea - 2.0, sea + 2.0, floor);
                out[o + 2] = (float) Climatology.smooth(0.45, 0.05, downfall);
            }
        }
        return out;
    }
}
