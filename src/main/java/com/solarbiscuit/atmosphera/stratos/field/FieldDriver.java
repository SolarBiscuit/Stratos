package com.solarbiscuit.atmosphera.stratos.field;

import java.util.function.LongFunction;

/**
 * Paces a {@link FieldCore} on its thread's ticks (P0 design, "Stepping, sync and the client"): one step of 1 s per
 * 20 ticks, its tiles split round-robin over those ticks; catch-up (up to 4 steps' worth a tick) when the field lags
 * its clock; after a re-seed, spin-up steps of 30 s within a time budget per tick. Shared by the server field and the
 * client's local dev field.
 */
final class FieldDriver {
    /** Spin-up after a re-seed: steps of 30 s, ending at the re-seed time. */
    static final int SPIN_STEPS = 20;
    static final double SPIN_DT = 30;
    /** At most a minute of lag is caught up; beyond, the field skips ahead. */
    private static final long MAX_LAG_TICKS = 20 * 60;
    /** New tiles seeded per cycle (about 0.3 ms each); a new window fills in over a few seconds, nearest first. */
    static final int NEW_PER_CYCLE = 8;

    final FieldCore core;
    private final FieldInputs in;
    private int spinLeft;
    private long[] wanted = new long[256];
    private double[] dist = new double[256];
    /** Whether each wanted tile overlaps a window (else it is margin only: inflow, never sent, stepped coarse). */
    private boolean[] inner = new boolean[256];
    private int wantedCount;
    /** Exponential means of the work per tick (ms) and per completed step. */
    double tickMs;
    long steps;

    FieldDriver(FieldCore core, FieldInputs in) {
        this.core = core;
        this.in = in;
    }

    boolean spinningUp() {
        return spinLeft > 0;
    }

    /** Tiles the windows want that are not active yet (seeding in progress). */
    int missing() {
        return Math.max(0, wantedCount - core.size());
    }

    /**
     * 0.5.5: whether the next {@link #tick} starts a cycle, the only time it reads the windows' centres (mid-cycle and
     * while the field is ahead of its clock it ignores them, so callers need not gather them every tick).
     */
    boolean needsCentres(long simTicks) {
        return !core.inCycle() && (spinLeft > 0 || simTicks - fieldTicks() >= 20);
    }

    /** Field time in ticks. */
    long fieldTicks() {
        return Math.round(core.t * 20.0);
    }

    /** Sets the field's clock (on load, or a fresh start). */
    void setTime(long simTicks) {
        core.t = simTicks / 20.0;
    }

    /** Re-seeds at {@code simTicks} and spins up into it (a long skip of day time, or a fresh start). */
    void reseed(long simTicks) {
        core.t = simTicks / 20.0 - SPIN_STEPS * SPIN_DT;
        core.reseed(in);
        spinLeft = SPIN_STEPS;
    }

    /**
     * One tick. {@code centres}: world x, z pairs of the windows to keep ({@code count} of them). Returns true when a
     * step completed this tick.
     */
    boolean tick(long simTicks, double[] centres, int count, int tileBudget, int maxTiles, long gameTick,
                 LongFunction<byte[]> loaded) {
        long t0 = System.nanoTime();
        boolean completed = false;
        try {
            if (count == 0 && !core.inCycle()) {
                return false;
            }
            long lag = simTicks - fieldTicks();
            if (spinLeft == 0 && lag > MAX_LAG_TICKS) {
                core.t = (simTicks - MAX_LAG_TICKS) / 20.0;
                lag = MAX_LAG_TICKS;
            }
            if (!core.inCycle()) {
                if (spinLeft == 0 && lag < 20) {
                    return false;
                }
                if (spinLeft == SPIN_STEPS) {
                    // the spin-up ends now, however long nobody needed the field since the re-seed
                    core.t = simTicks / 20.0 - SPIN_STEPS * SPIN_DT;
                }
                computeWanted(centres, count, maxTiles);
                core.setActive(wanted, inner, wantedCount, tileBudget, NEW_PER_CYCLE, gameTick, in, loaded);
                core.beginCycle(in, spinLeft > 0 ? SPIN_DT : 1.0);
            }
            int n = Math.max(1, core.size());
            if (spinLeft > 0) {
                completed = core.stepSome(Integer.MAX_VALUE, t0 + 2_000_000L);
                if (completed) {
                    spinLeft--;
                }
            } else {
                int speed = (int) Math.max(1, Math.min(4, lag / 20));
                int perTick = ((n + 19) / 20) * speed;
                completed = core.stepSome(perTick, t0 + 10_000_000L);
            }
            if (completed) {
                steps++;
            }
            return completed;
        } finally {
            double ms = (System.nanoTime() - t0) / 1e6;
            tickMs += (ms - tickMs) * 0.01;
        }
    }

    /**
     * The tiles every window needs (window plus one tile of margin), nearest first, at most {@code maxTiles}.
     * Overlapping windows share tiles.
     */
    // 0.5.2 (PF-STR-2): the scratch below is kept between cycles (was a new map, set, Integer[] and long[] a cycle)
    private final it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap best = new it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap();
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet inWindow = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private int[] order = new int[256];
    private long[] sortedScratch = new long[256];

    private void computeWanted(double[] centres, int count, int maxTiles) {
        best.clear();
        inWindow.clear();
        int half = FieldCore.WINDOW / 2 + FieldCore.MARGIN, win = FieldCore.WINDOW / 2;
        for (int p = 0; p < count; p++) {
            int cx = core.centreCellX(centres[2 * p]);
            int cz = core.centreCellZ(centres[2 * p + 1]);
            int tx0 = Math.floorDiv(cx - half, FieldCore.TILE), tx1 = Math.floorDiv(cx + half - 1, FieldCore.TILE);
            int tz0 = Math.floorDiv(cz - half, FieldCore.TILE), tz1 = Math.floorDiv(cz + half - 1, FieldCore.TILE);
            int wx0 = Math.floorDiv(cx - win, FieldCore.TILE), wx1 = Math.floorDiv(cx + win - 1, FieldCore.TILE);
            int wz0 = Math.floorDiv(cz - win, FieldCore.TILE), wz1 = Math.floorDiv(cz + win - 1, FieldCore.TILE);
            for (int tz = tz0; tz <= tz1; tz++) {
                for (int tx = tx0; tx <= tx1; tx++) {
                    double dx = (tx + 0.5) * FieldCore.TILE - cx, dz = (tz + 0.5) * FieldCore.TILE - cz;
                    double d = dx * dx + dz * dz;
                    long key = FieldCore.key(tx, tz);
                    double old = best.getOrDefault(key, Double.MAX_VALUE);
                    if (d < old) {
                        best.put(key, d);
                    }
                    if (tx >= wx0 && tx <= wx1 && tz >= wz0 && tz <= wz1) {
                        inWindow.add(key);
                    }
                }
            }
        }
        int n = best.size();
        if (wanted.length < n) {
            wanted = new long[n];
            dist = new double[n];
            inner = new boolean[n];
        }
        int k = 0;
        for (var e : best.long2DoubleEntrySet()) {
            wanted[k] = e.getLongKey();
            dist[k] = e.getDoubleValue();
            k++;
        }
        // nearest first (a few hundred tiles once a second)
        if (order.length < n) {
            order = new int[n];
            sortedScratch = new long[n];
        }
        int[] idx = order;
        for (int i = 0; i < n; i++) {
            idx[i] = i;
        }
        final double[] dd = dist;
        it.unimi.dsi.fastutil.ints.IntArrays.quickSort(idx, 0, n, (a, b) -> Double.compare(dd[a], dd[b]));
        long[] sorted = sortedScratch;
        for (int i = 0; i < n; i++) {
            sorted[i] = wanted[idx[i]];
        }
        System.arraycopy(sorted, 0, wanted, 0, n);
        for (int i = 0; i < n; i++) {
            inner[i] = inWindow.contains(wanted[i]);
        }
        wantedCount = Math.min(n, maxTiles);
    }
}
