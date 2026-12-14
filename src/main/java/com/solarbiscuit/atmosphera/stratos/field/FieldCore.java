package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.CloudField;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.function.LongFunction;

import static com.solarbiscuit.atmosphera.stratos.field.Climatology.clamp01;
import static com.solarbiscuit.atmosphera.stratos.field.Climatology.smoothf;
import static com.solarbiscuit.atmosphera.stratos.field.FieldTuning.*;

/**
 * The synoptic field's solver over a sparse set of tiles (the P0 step of {@code FieldStepBench}, ported unchanged).
 * Side-agnostic: the server's {@code SynopticField} and the client's local dev field both drive one.
 * <p>
 * The field lives in the drift frame: tile (tx, tz) holds cells {@code tx*16 .. tx*16+15}, cell c centred at
 * {@code (c + 0.5) * 128} blocks in the frame, which sits at {@code drift} in the world. A step is a cycle: {@link
 * #beginCycle} integrates the drift and fixes the step's scalars, {@link #stepSome} steps tiles (double-buffered, so
 * the cycle may be spread over ticks), and the last call swaps the buffers and advances the time. Not thread-safe:
 * one thread drives it.
 */
final class FieldCore {
    static final int TILE = 16, PAD = 4, W = TILE + 2 * PAD, CELLS = TILE * TILE;
    static final double CS = 128;
    /** The synced window per player (cells) and the margin of active tiles round it. */
    static final int WINDOW = 48, MARGIN = TILE;
    static final int Q = 0, C = 1, H = 2, S = 3, A = 4, NPROG = 5;
    static final int FU = 0, FV = 1, FD = 2, FLAND = 3, FDRY = 4, FTH = 5, FM = 6, FP = 7, FGX = 8, FGZ = 9,
            FRMASK = 10, NFORCE = 11;
    /** Snapshot encoding of the residual wind (blocks a second per step, round 128) and divergence (per second). */
    static final float UV_STEP = 0.25f, D_SCALE = 25600f;

    private final int seed;
    private final Long2ObjectOpenHashMap<FieldTile> tiles = new Long2ObjectOpenHashMap<>();
    private final ArrayList<FieldTile> order = new ArrayList<>();
    private final ArrayDeque<FieldTile> pool = new ArrayDeque<>();
    private final float[][] g = new float[NPROG][W * W];
    private final double[] hb = new double[W * W], landA = new double[W * W], dryA = new double[W * W],
            maskA = new double[W * W];
    private final double[] tmp = new double[4];
    /** 0.5.5: a tile's 3×3 neighbourhood for {@link #gather} (one map lookup each, was 280 a tile). */
    private final FieldTile[] around = new FieldTile[9];
    /** 0.5.5: the tiles to keep in {@link #setActive}, reused (was a new set each cycle). */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet keep = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    /** 0.5.5: the mesoscale potential shared between neighbouring cells in {@link #refreshForcing}. */
    private final double[] phNorth = new double[W];
    private final float[] clim = new float[NPROG];
    private final float[] leadOut = new float[2];
    private final PressureSystems sys = new PressureSystems();
    private final WindVector wind = new WindVector();
    private final Scalars full = new Scalars(), coarse = new Scalars();

    /** Field time (s); the drift integrals of the low deck (the frame), the high deck and the shape noise. */
    double t;
    double driftX, driftZ, highX, highZ, evoX, evoZ;
    /** Time spent stepping tiles (gather and step) and on their forcing (refreshes and seeding), for the stats. */
    long stepNanos, forceNanos;
    /** Parts of the forcing: the terrain lookups and the rain cells. */
    long terrainNanos, maskNanos;
    private FieldInputs in;
    private boolean inCycle;
    /** 0.5.5: any cell of any tile has a Cb weight this cycle (else nothing feeds an anvil, and the lookups are skipped). */
    private boolean anyCb;
    private int cursor;
    private long cycles;
    private double cycleDt;
    // the last steering, for the rain mask
    private double steerX = 1, steerZ;
    // anvil lookup cache (two offsets alternate)
    private long cacheKey0 = Long.MIN_VALUE, cacheKey1 = Long.MIN_VALUE;
    private FieldTile cache0, cache1;

    FieldCore(int seed) {
        this.seed = seed;
    }

    static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }

    int size() {
        return order.size();
    }

    int coarseCount() {
        int n = 0;
        for (FieldTile tile : order) {
            if (tile.coarse) {
                n++;
            }
        }
        return n;
    }

    boolean inCycle() {
        return inCycle;
    }

    Iterable<FieldTile> tiles() {
        return order;
    }

    FieldTile tile(long key) {
        return tiles.get(key);
    }

    // ------------------------------------------------------------------------------------------------ active set
    /**
     * Sets the active tiles between cycles: {@code wanted} keys nearest first ({@code count} of them); the first
     * {@code budget} step every cycle, the rest every second cycle. New tiles take {@code loaded}'s saved state when it
     * has one, else Climatology. Dropped tiles go back to the pool.
     */
    void setActive(long[] wanted, boolean[] inner, int count, int budget, int maxNew, long tick, FieldInputs inputs,
                   LongFunction<byte[]> loaded) {
        if (inCycle) {
            throw new IllegalStateException("setActive during a cycle");
        }
        this.in = inputs;
        keep.clear();
        for (int k = 0; k < count; k++) {
            keep.add(wanted[k]);
        }
        for (int k = order.size() - 1; k >= 0; k--) {
            FieldTile tile = order.get(k);
            if (!keep.contains(tile.key)) {
                tiles.remove(tile.key);
                order.set(k, order.get(order.size() - 1));
                order.remove(order.size() - 1);
                pool.push(tile);
            }
        }
        int added = 0;
        long n0 = System.nanoTime();
        for (int k = 0; k < count; k++) {
            long key = wanted[k];
            FieldTile tile = tiles.get(key);
            if (tile == null) {
                if (added >= maxNew) {
                    // seeding costs about 0.3 ms a tile: the rest come in the next cycles, nearest first
                    continue;
                }
                added++;
                tile = pool.isEmpty() ? new FieldTile() : pool.pop();
                tile.key = key;
                tile.tx = (int) (key >> 32);
                tile.tz = (int) key;
                tiles.put(key, tile);
                order.add(tile);
                byte[] saved = loaded != null ? loaded.apply(key) : null;
                refreshForcing(tile, saved == null);
                if (saved != null) {
                    FieldSave.dequantise(saved, tile.cur);
                }
                for (int c = 0; c < NPROG; c++) {
                    System.arraycopy(tile.cur[c], 0, tile.nxt[c], 0, CELLS);
                }
                // stagger the forcing refreshes over the 10 s
                tile.forcingAt = t + (Math.floorMod(tile.tx * 7 + tile.tz * 3, 10));
            }
            // margin-only tiles (outside every window: inflow, never sent) step coarse too (0.5.0 bench)
            tile.coarse = k >= budget || (inner != null && !inner[k]);
            tile.lastSeen = tick;
        }
        forceNanos += System.nanoTime() - n0;
    }

    /** Drops every tile (a re-seed or a reset). */
    void clear() {
        for (FieldTile tile : order) {
            pool.push(tile);
        }
        order.clear();
        tiles.clear();
        inCycle = false;
    }

    /** Re-seeds every active tile from Climatology at the current time (after a skip of day time). */
    void reseed(FieldInputs inputs) {
        this.in = inputs;
        inCycle = false;
        for (FieldTile tile : order) {
            refreshForcing(tile, true);
            for (int c = 0; c < NPROG; c++) {
                System.arraycopy(tile.cur[c], 0, tile.nxt[c], 0, CELLS);
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ the cycle
    /** Starts a step of dt seconds: integrates the drift (sub-steps of at most 1 s) and fixes the step's scalars. */
    void beginCycle(FieldInputs inputs, double dt) {
        this.in = inputs;
        cycleDt = dt;
        int nSub = Math.max(1, (int) Math.round(dt));
        double h = dt / nSub;
        double ws = inputs.windSeconds(t + dt);
        double speed = 0;
        for (int k = 0; k < nSub; k++) {
            inputs.wind(ws + (k + 0.5 - nSub) * h, wind);
            speed = 1.5 + 6.0 * wind.strength + 3.0 * wind.gust;
            double ang = Math.toRadians(35.0 * SHEAR), cos = Math.cos(ang), sin = Math.sin(ang);
            double hs = speed * (1.0 + 1.5 * SHEAR);
            double evo = 0.6 + 0.25 * speed;
            driftX += wind.dirX * speed * h;
            driftZ += wind.dirZ * speed * h;
            highX += (wind.dirX * cos - wind.dirZ * sin) * hs * h;
            highZ += (wind.dirX * sin + wind.dirZ * cos) * hs * h;
            evoX += (wind.dirX * 0.5 - wind.dirZ * 0.866) * evo * h;
            evoZ += (wind.dirX * 0.866 + wind.dirZ * 0.5) * evo * h;
        }
        steerX = wind.dirX;
        steerZ = wind.dirZ;
        double ang = Math.toRadians(35.0 * SHEAR);
        double hs = speed * (1.0 + 1.5 * SHEAR);
        float shx = (float) ((wind.dirX * Math.cos(ang) - wind.dirZ * Math.sin(ang)) * hs - wind.dirX * speed);
        float shz = (float) ((wind.dirX * Math.sin(ang) + wind.dirZ * Math.cos(ang)) * hs - wind.dirZ * speed);
        inputs.lead(leadOut);
        full.set((float) dt, (float) Climatology.sunElevation(inputs.dayTime()), leadOut[0], leadOut[1] > 0.5f,
                inputs.rain(), inputs.thunder(), wind.dirX, wind.dirZ, (float) speed, shx, shz);
        coarse.copy(full);
        coarse.dt = (float) (2 * dt);
        anyCb = false;
        for (FieldTile tile : order) {
            float[] q = tile.cur[Q], hh = tile.cur[H];
            boolean has = false;
            for (int k = 0; k < CELLS; k++) {
                float cb = smoothf(0.85f, 0.95f, hh[k]) * q[k];
                tile.cb[k] = cb;
                has |= cb > 0f;
            }
            tile.hasCb = has;
            anyCb |= has;
            tile.stepped = false;
        }
        cacheKey0 = cacheKey1 = Long.MIN_VALUE;
        cursor = 0;
        inCycle = true;
    }

    /**
     * Steps up to {@code max} tiles of the cycle, stopping early past {@code deadline} (System.nanoTime). True when the
     * cycle completed (buffers swapped, time advanced).
     */
    boolean stepSome(int max, long deadline) {
        if (!inCycle) {
            return false;
        }
        boolean due = (cycles & 1) == 0;
        int done = 0;
        while (cursor < order.size() && done < max) {
            FieldTile tile = order.get(cursor++);
            if (!tile.coarse || due) {
                long n0 = System.nanoTime();
                if (t >= tile.forcingAt) {
                    refreshForcing(tile, false);
                    tile.forcingAt = t + (tile.coarse ? 2 * FORCING_EVERY : FORCING_EVERY);
                }
                long n1 = System.nanoTime();
                gather(tile);
                step(tile, tile.coarse ? coarse : full);
                stepNanos += System.nanoTime() - n1;
                forceNanos += n1 - n0;
                tile.stepped = true;
                done++;
            }
            if (System.nanoTime() > deadline) {
                break;
            }
        }
        if (cursor < order.size()) {
            return false;
        }
        for (FieldTile tile : order) {
            if (tile.stepped) {
                tile.swap();
            }
        }
        t += cycleDt;
        cycles++;
        inCycle = false;
        return true;
    }

    // ------------------------------------------------------------------------------------------------ gather and step
    /** Copies the tile and its halo into the scratch grid: neighbours' current state, Climatology where none. */
    private void gather(FieldTile t0) {
        for (int ty = -1; ty <= 1; ty++) {
            for (int tx = -1; tx <= 1; tx++) {
                around[(ty + 1) * 3 + tx + 1] = (tx == 0 && ty == 0) ? t0 : tiles.get(key(t0.tx + tx, t0.tz + ty));
            }
        }
        for (int c = 0; c < NPROG; c++) {
            float[] dst = g[c];
            for (int jj = -PAD; jj < TILE + PAD; jj++) {
                int ty = jj < 0 ? -1 : (jj >= TILE ? 1 : 0);
                int lr = jj - ty * TILE;
                int row = (jj + PAD) * W;
                for (int tx = -1; tx <= 1; tx++) {
                    int i0 = tx < 0 ? -PAD : (tx == 0 ? 0 : TILE);
                    int len = tx == 0 ? TILE : PAD;
                    FieldTile src = around[(ty + 1) * 3 + tx + 1];
                    if (src != null) {
                        System.arraycopy(src.cur[c], lr * TILE + i0 - tx * TILE, dst, row + i0 + PAD, len);
                    } else {
                        System.arraycopy(t0.clim[c], row + i0 + PAD, dst, row + i0 + PAD, len);
                    }
                }
            }
        }
        java.util.Arrays.fill(around, null);
    }

    /**
     * One field step of one tile: reads the scratch grid and the tile's forcing, writes the tile's next buffer. 0.5.5:
     * the exponentials of a zero rate and the anvil lookups while no cell anywhere has a Cb weight are skipped (the
     * same values, but for float rounding of {@code 1 - (1 - x)}).
     */
    private void step(FieldTile tile, Scalars sc) {
        final float dt = sc.dt, invCs = (float) (1.0 / CS);
        final float[] q0 = g[Q], c0 = g[C], h0 = g[H], s0 = g[S], a0 = g[A];
        final float[][] force = tile.force;
        final float[] fu = force[FU], fv = force[FV], fd = force[FD], fland = force[FLAND], fdry = force[FDRY],
                fth = force[FTH], fm = force[FM], fp = force[FP], fgx = force[FGX], fgz = force[FGZ],
                frm = force[FRMASK];
        final float sun = Math.max(sc.sunRaw, 0f);
        final float eUp = (float) Math.exp(-dt / C_TAU_UP), eDown = (float) Math.exp(-dt / C_TAU_DOWN);
        final float nightFlat = 1f - smoothf(-0.05f, 0.25f, sc.sunRaw);
        final float stormC = ((sc.storm ? 0.5f * sc.lead : 0f) + 0.7f * sc.thunder);
        final float leadK = (sc.lead > 0f && !sc.storm) ? (1f - (float) Math.exp(-dt * sc.lead / (2f * RAIN_TAU))) : 0f;
        final float rainH = RAIN_H + (STORM_H - RAIN_H) * sc.thunder;
        final float rainS = RAIN_S * (1f - 0.6f * sc.thunder);
        final float anX1 = sc.shx * ANVIL_TAU * 0.5f * invCs, anZ1 = sc.shz * ANVIL_TAU * 0.5f * invCs;
        final float anX2 = sc.shx * ANVIL_TAU * invCs, anZ2 = sc.shz * ANVIL_TAU * invCs;
        final float sx = sc.steerX * sc.speed, sz = sc.steerZ * sc.speed;
        final float maxP = W - 2.0001f;
        final float[] q1 = tile.nxt[Q], c1 = tile.nxt[C], h1 = tile.nxt[H], s1 = tile.nxt[S], a1 = tile.nxt[A];
        final int gx0 = tile.tx * TILE, gz0 = tile.tz * TILE;

        for (int j = 0; j < TILE; j++) {
            for (int i = 0; i < TILE; i++) {
                final int f = j * TILE + i;
                final float u = fu[f], v = fv[f], d = fd[f];
                // ---- semi-Lagrangian departure point, monotone Catmull-Rom (16 taps, shared weights)
                float px = (i + PAD) - u * dt * invCs, pz = (j + PAD) - v * dt * invCs;
                px = px < 1f ? 1f : (px > maxP ? maxP : px);
                pz = pz < 1f ? 1f : (pz > maxP ? maxP : pz);
                int ix = (int) px, iz = (int) pz;
                float tx = px - ix, tz = pz - iz;
                float tx2 = tx * tx, tx3 = tx2 * tx, tz2 = tz * tz, tz3 = tz2 * tz;
                float wx0 = 0.5f * (-tx3 + 2 * tx2 - tx), wx1 = 0.5f * (3 * tx3 - 5 * tx2 + 2),
                        wx2 = 0.5f * (-3 * tx3 + 4 * tx2 + tx), wx3 = 0.5f * (tx3 - tx2);
                float wz0 = 0.5f * (-tz3 + 2 * tz2 - tz), wz1 = 0.5f * (3 * tz3 - 5 * tz2 + 2),
                        wz2 = 0.5f * (-3 * tz3 + 4 * tz2 + tz), wz3 = 0.5f * (tz3 - tz2);
                int r0 = (iz - 1) * W + ix - 1, r1 = r0 + W, r2 = r1 + W, r3 = r2 + W;
                float q = cubic(q0, r0, r1, r2, r3, wx0, wx1, wx2, wx3, wz0, wz1, wz2, wz3);
                float c = cubic(c0, r0, r1, r2, r3, wx0, wx1, wx2, wx3, wz0, wz1, wz2, wz3);
                float hh = cubic(h0, r0, r1, r2, r3, wx0, wx1, wx2, wx3, wz0, wz1, wz2, wz3);
                float s = cubic(s0, r0, r1, r2, r3, wx0, wx1, wx2, wx3, wz0, wz1, wz2, wz3);
                float a = cubic(a0, r0, r1, r2, r3, wx0, wx1, wx2, wx3, wz0, wz1, wz2, wz3);

                final float land = fland[f], dry = fdry[f], th = fth[f], m0 = fm[f], p = fp[f];
                final float lift = (u + sx) * fgx[f] + (v + sz) * fgz[f];
                final float cb = smoothf(0.85f, 0.95f, hh) * q;
                // ---- instability
                float heat = sun * (land * (1f - 0.6f * dry) + (1f - land) * C_WATER);
                float rm = frm[f];
                float cEq = clamp01(heat * (0.6f + 0.4f * th) + C_CONV * Math.max(-d, 0f) + stormC * rm * rm);
                c = cEq > c ? c + (cEq - c) * (1f - eUp) : c + (cEq - c) * (1f - eDown);
                if (cb > 0f) {
                    c *= (float) Math.exp(-C_SPEND * cb * dt);
                }
                // ---- cloud water
                float moist = clamp01(m0 + 0.35f * Math.max(-p, 0f) - 0.25f * Math.max(p, 0f) - 0.4f * dry);
                float gq = K_CU * smoothf(0.25f, 0.6f, c) * th * smoothf(0.3f, 0.55f, moist)
                        + K_SELF * smoothf(0.3f, 0.6f, c) * smoothf(0.2f, 0.5f, q) * (1f - smoothf(0.5f, 0.9f, a))
                        * smoothf(0.2f, 0.45f, moist)
                        + K_LS * Math.max(moist - M0, 0f) / (1f - M0)
                        + K_ORO * Math.max(lift, 0f);
                float qOld = q;
                if (gq != 0f) {
                    q = 1f - (1f - q) * (float) Math.exp(-gq * dt);
                }
                a = a * qOld / Math.max(q, 1e-6f);
                q = Math.min(q * (float) Math.exp(-d * dt), 1f);
                float a2 = a * a;
                float lq = K_Q0 * (1f - 0.5f * s) + K_AGE * a2 * a2 + K_DRY * dry + K_SUB * Math.max(p, 0f)
                        + K_MOIST * Math.max(0.35f - moist, 0f) / 0.35f + K_LEE * Math.max(-lift, 0f);
                float r = sc.rain * rm;
                q *= (float) Math.exp(-lq * (1f - RAIN_LOSS * r) * dt);
                // ---- vertical development
                float gh = K_H * c * smoothf(0.2f, 0.6f, q);
                float collapse = smoothf(0.75f, 1f, a) * smoothf(0.6f, 0.85f, hh);
                float lh = K_HD * (1f - c) * (1f - c) + K_COLLAPSE * collapse + K_HD * (1f - smoothf(0.1f, 0.3f, q));
                if (gh != 0f) {
                    hh = 1f - (1f - hh) * (float) Math.exp(-gh * dt);
                }
                hh *= (float) Math.exp(-lh * dt);
                // ---- age
                float wq = smoothf(0.1f, 0.3f, q);
                a = clamp01(a + dt * wq * (1f + CB_AGE * cb) / LIFE);
                if (wq < 1f) {
                    a *= (float) Math.exp(-K_AGE_RESET * (1f - wq) * dt);
                }
                // ---- anvil: Cb upwind along the shear, read across tiles from the previous step
                if (anyCb) {
                    float gx = gx0 + i, gz = gz0 + j;
                    float an = 0.5f * cbAt(gx - anX1, gz - anZ1, 0) + 0.5f * cbAt(gx - anX2, gz - anZ2, 1);
                    if (an > 0f) {
                        s = 1f - (1f - s) * (float) Math.exp(-K_ANVIL * an * dt);
                        q = Math.max(q, 1f - (1f - q) * (float) Math.exp(-K_ANVIL * ANVIL_Q * an * dt));
                    }
                }
                // ---- evening flattening; sun and subsidence break the sheet
                float flat = smoothf(0.35f, 0.1f, c) * smoothf(0.2f, 0.5f, q) * nightFlat;
                if (flat > 0f) {
                    float eFlat = (float) Math.exp(-K_FLAT * flat * dt);
                    s = 1f - (1f - s) * eFlat;
                    hh *= eFlat;
                }
                s *= (float) Math.exp(-(K_S0 + K_S_SUN * sun * smoothf(0.3f, 0.7f, c) + K_S_SUB * Math.max(p, 0f)) * dt);
                // ---- rain nudge (vanilla rain stays the authority) and forecast lead
                if (sc.rain > 0f) {
                    float k = 1f - (float) Math.exp(-dt * r / RAIN_TAU);
                    q += (RAIN_Q - q) * k;
                    s += (rainS - s) * k;
                    hh = Math.max(hh, hh + (rainH - hh) * k * 0.5f);
                }
                if (leadK > 0f) {
                    s += (0.6f - s) * leadK;
                    q += (0.6f - q) * leadK * 0.5f;
                }
                q1[f] = clamp01(q);
                c1[f] = clamp01(c);
                h1[f] = clamp01(hh);
                s1[f] = clamp01(s);
                a1[f] = clamp01(a);
            }
        }
    }

    /** Catmull-Rom on 4 rows, clamped to the range of the 4 nearest samples. */
    private static float cubic(float[] g, int r0, int r1, int r2, int r3, float wx0, float wx1, float wx2, float wx3,
                               float wz0, float wz1, float wz2, float wz3) {
        float b11 = g[r1 + 1], b12 = g[r1 + 2], b21 = g[r2 + 1], b22 = g[r2 + 2];
        float v = wz0 * (wx0 * g[r0] + wx1 * g[r0 + 1] + wx2 * g[r0 + 2] + wx3 * g[r0 + 3])
                + wz1 * (wx0 * g[r1] + wx1 * b11 + wx2 * b12 + wx3 * g[r1 + 3])
                + wz2 * (wx0 * g[r2] + wx1 * b21 + wx2 * b22 + wx3 * g[r2 + 3])
                + wz3 * (wx0 * g[r3] + wx1 * g[r3 + 1] + wx2 * g[r3 + 2] + wx3 * g[r3 + 3]);
        float lo = Math.min(Math.min(b11, b12), Math.min(b21, b22));
        float hi = Math.max(Math.max(b11, b12), Math.max(b21, b22));
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** Bilinear Cb weight at a global cell position (cell centres on integers); 0 outside the active set. */
    private float cbAt(float x, float z, int slot) {
        int ix = (int) Math.floor(x), iz = (int) Math.floor(z);
        float fx = x - ix, fz = z - iz;
        float v00 = cbCell(ix, iz, slot), v10 = cbCell(ix + 1, iz, slot);
        float v01 = cbCell(ix, iz + 1, slot), v11 = cbCell(ix + 1, iz + 1, slot);
        return (1 - fz) * ((1 - fx) * v00 + fx * v10) + fz * ((1 - fx) * v01 + fx * v11);
    }

    private float cbCell(int cx, int cz, int slot) {
        long k = key(cx >> 4, cz >> 4);
        FieldTile tile;
        if (slot == 0) {
            if (k != cacheKey0) {
                cacheKey0 = k;
                cache0 = tiles.get(k);
            }
            tile = cache0;
        } else {
            if (k != cacheKey1) {
                cacheKey1 = k;
                cache1 = tiles.get(k);
            }
            tile = cache1;
        }
        return tile == null || !tile.hasCb ? 0f : tile.cb[(cz & 15) * TILE + (cx & 15)];
    }

    // ------------------------------------------------------------------------------------------------ forcing
    /**
     * The tile's forcing (every 10 s): pressure systems, residual wind and divergence, terrain lift, heating inputs,
     * rain mask, and the Climatology halo; with {@code seed}, Climatology in the interior too (a new tile).
     */
    private void refreshForcing(FieldTile tile, boolean seedInterior) {
        final int n = TILE, w = W, pad = PAD;
        final double cs = CS;
        final double x0 = (tile.tx * n - pad + 0.5) * cs, z0 = (tile.tz * n - pad + 0.5) * cs, span = w * cs;
        sys.build(seed, t, x0, z0, x0 + span, z0 + span);
        long n0 = System.nanoTime();
        in.terrainGrid(x0 + driftX, z0 + driftZ, cs, w, hb, landA, dryA);
        long n1 = System.nanoTime();
        terrainNanos += n1 - n0;
        // the rain cells for the whole grid, timed apart (a weather mod's function; 0.5.5: one call a grid)
        in.rainMaskGrid(x0, z0, driftX, driftZ, cs, w, t, steerX, steerZ, maskA);
        maskNanos += System.nanoTime() - n1;
        long dayTime = in.dayTime();
        double sunRaw = Climatology.sunElevation(dayTime);
        double sun = Math.max(sunRaw, 0.0);
        double evening = 1.0 - Climatology.smooth(0.0, 0.3, sunRaw);
        double rain = in.rain(), thunder = in.thunder();
        // e is half a cell, so a cell's east (south) sample is its neighbour's west (north) one: the same arguments,
        // exactly (multiples of 64), so 0.5.5 passes them on (800 mesoPhi calls a tile, was 1280)
        final double e = 64.0;
        double phWest = 0.0;
        for (int j = 0; j < w; j++) {
            boolean inJ = j >= pad && j < pad + n;
            for (int i = 0; i < w; i++) {
                boolean inside = inJ && i >= pad && i < pad + n;
                double xf = x0 + i * cs, zf = z0 + j * cs, xw = xf + driftX, zw = zf + driftZ;
                sys.eval(xf, zf, tmp);
                double p = tmp[0];
                int o = j * w + i;
                double land = landA[o], dry = dryA[o];
                double th = Climatology.thermals(seed, xw, zw, t);
                double m = Climatology.moisture(seed, xf, zf, t);
                double rmask = maskA[o];
                if (inside) {
                    int f = (j - pad) * n + (i - pad);
                    double px = tmp[1], pz = tmp[2], lap = tmp[3];
                    double u = GEO_GAIN * (pz - AGEO * px);
                    double v = GEO_GAIN * (-px - AGEO * pz);
                    double d = -AGEO * GEO_GAIN * lap;
                    double phc = Climatology.mesoPhi(seed, xf, zf, t);
                    double phw = i == pad ? Climatology.mesoPhi(seed, xf - e, zf, t) : phWest;
                    double phe = Climatology.mesoPhi(seed, xf + e, zf, t);
                    double phn = j == pad ? Climatology.mesoPhi(seed, xf, zf - e, t) : phNorth[i];
                    double phs = Climatology.mesoPhi(seed, xf, zf + e, t);
                    phWest = phe;
                    phNorth[i] = phs;
                    u += MESO_GAIN * (phe - phw) / (2 * e);
                    v += MESO_GAIN * (phs - phn) / (2 * e);
                    d += MESO_GAIN * (phe + phw + phs + phn - 4 * phc) / (e * e);
                    double sp = Math.sqrt(u * u + v * v);
                    double k = Math.min(1.0, MAX_RESIDUAL / Math.max(sp, 1e-9));
                    float[][] fo = tile.force;
                    fo[FU][f] = (float) (u * k);
                    fo[FV][f] = (float) (v * k);
                    fo[FD][f] = (float) d;
                    fo[FLAND][f] = (float) land;
                    fo[FDRY][f] = (float) dry;
                    fo[FTH][f] = (float) th;
                    fo[FM][f] = (float) m;
                    fo[FP][f] = (float) p;
                    fo[FGX][f] = (float) ((hb[o + 1] - hb[o - 1]) / (2 * cs));
                    fo[FGZ][f] = (float) ((hb[o + w] - hb[o - w]) / (2 * cs));
                    fo[FRMASK][f] = (float) rmask;
                }
                if (!inside || seedInterior) {
                    Climatology.state(seed, xf, zf, t, sun, evening, p, land, dry, th, m, rain, thunder, rmask, clim);
                    if (inside) {
                        int f = (j - pad) * n + (i - pad);
                        for (int c = 0; c < NPROG; c++) {
                            tile.cur[c][f] = clim[c];
                        }
                    } else {
                        for (int c = 0; c < NPROG; c++) {
                            tile.clim[c][o] = clim[c];
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ snapshots
    /** The window cell (drift frame) a world position centres on. */
    int centreCellX(double x) {
        return (int) Math.floor((x - driftX) / CS);
    }

    int centreCellZ(double z) {
        return (int) Math.floor((z - driftZ) / CS);
    }

    /**
     * The 48² window round a centre cell as a lib snapshot (group A q h s a, group B u v d c). Cells outside the
     * active set read as empty.
     */
    CloudField.Snapshot snapshot(ResourceKey<Level> dimension, long simTick, int centreX, int centreZ, boolean jump) {
        int n = WINDOW * WINDOW;
        byte[] data = new byte[n * CloudField.CHANNELS];
        int ox = centreX - WINDOW / 2, oz = centreZ - WINDOW / 2;
        for (int j = 0; j < WINDOW; j++) {
            int cz = oz + j;
            FieldTile tile = null;
            int lastTx = Integer.MIN_VALUE;
            for (int i = 0; i < WINDOW; i++) {
                int cx = ox + i;
                int ttx = cx >> 4;
                if (ttx != lastTx) {
                    lastTx = ttx;
                    tile = tiles.get(key(ttx, cz >> 4));
                }
                if (tile == null) {
                    continue;
                }
                int f = (cz & 15) * TILE + (cx & 15);
                int cell = j * WINDOW + i;
                float[][] cur = tile.cur;
                int a = cell * 4, b = 4 * n + cell * 4;
                data[a] = unit(cur[Q][f]);
                data[a + 1] = unit(cur[H][f]);
                data[a + 2] = unit(cur[S][f]);
                data[a + 3] = unit(cur[A][f]);
                data[b] = signed(tile.force[FU][f] / UV_STEP);
                data[b + 1] = signed(tile.force[FV][f] / UV_STEP);
                data[b + 2] = signed(tile.force[FD][f] * D_SCALE);
                data[b + 3] = unit(cur[C][f]);
            }
        }
        return new CloudField.Snapshot(dimension, simTick, ox, oz, (int) CS, WINDOW, data, driftX, driftZ, highX,
                highZ, evoX, evoZ, jump);
    }

    private static byte unit(float v) {
        return (byte) (int) (clamp01(v) * 255f + 0.5f);
    }

    private static byte signed(float v) {
        int b = Math.round(128f + v);
        return (byte) (b < 0 ? 0 : (b > 255 ? 255 : b));
    }

    /** Per-step scalars (the global clock, weather and steering). */
    static final class Scalars {
        float dt, sunRaw, lead, rain, thunder, steerX, steerZ, speed, shx, shz;
        boolean storm;

        void set(float dt, float sunRaw, float lead, boolean storm, float rain, float thunder, float steerX,
                 float steerZ, float speed, float shx, float shz) {
            this.dt = dt;
            this.sunRaw = sunRaw;
            this.lead = lead;
            this.storm = storm;
            this.rain = rain;
            this.thunder = thunder;
            this.steerX = steerX;
            this.steerZ = steerZ;
            this.speed = speed;
            this.shx = shx;
            this.shz = shz;
        }

        void copy(Scalars o) {
            set(o.dt, o.sunRaw, o.lead, o.storm, o.rain, o.thunder, o.steerX, o.steerZ, o.speed, o.shx, o.shz);
        }
    }
}
