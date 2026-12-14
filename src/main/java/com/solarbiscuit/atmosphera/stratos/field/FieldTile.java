package com.solarbiscuit.atmosphera.stratos.field;

import static com.solarbiscuit.atmosphera.stratos.field.FieldCore.CELLS;
import static com.solarbiscuit.atmosphera.stratos.field.FieldCore.NFORCE;
import static com.solarbiscuit.atmosphera.stratos.field.FieldCore.NPROG;
import static com.solarbiscuit.atmosphera.stratos.field.FieldCore.W;

/**
 * 16×16 cells of the field: the prognostic channels double-buffered, the forcing, the Climatology halo (read where a
 * neighbour tile is missing) and the Cb weight of the current step (read by other tiles' anvil lookups). Pooled and
 * reused, never reallocated per activation.
 */
final class FieldTile {
    float[][] cur = new float[NPROG][CELLS];
    float[][] nxt = new float[NPROG][CELLS];
    final float[][] force = new float[NFORCE][CELLS];
    final float[][] clim = new float[NPROG][W * W];
    final float[] cb = new float[CELLS];
    int tx, tz;
    long key;
    /** Field time (s) of the next forcing refresh. */
    double forcingAt;
    /** Steps only every second cycle with twice the step (beyond the tile budget). */
    boolean coarse;
    boolean stepped;
    /** 0.5.5: some cell has a Cb weight this cycle ({@link #cb} is all 0 otherwise). */
    boolean hasCb;
    /** Game tick a player last needed it. */
    long lastSeen;

    void swap() {
        float[][] t = cur;
        cur = nxt;
        nxt = t;
    }
}
