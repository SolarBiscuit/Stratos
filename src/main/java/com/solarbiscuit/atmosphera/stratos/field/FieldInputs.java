package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.wind.WindVector;

/**
 * What the field reads from its world, per step (server level, or the client's own level for the local dev path).
 * Called on the thread that steps the field.
 */
interface FieldInputs {
    /** The field's seed (world seed and dimension on a server). */
    int seed();

    /**
     * The wind clock ({@code AtmosClock.worldSeconds} units) at a field time (s), so catch-up and spin-up steps read
     * the wind of their own time, not the wind now.
     */
    double windSeconds(double fieldSeconds);

    /** The global steering wind at a wind-clock time ({@code Wind.globalAt}). */
    void wind(double seconds, WindVector out);

    /** Vanilla's rain and thunder levels, 0..1. */
    float rain();

    float thunder();

    /** Day time in ticks (sun elevation). */
    long dayTime();

    /** The forecast lead 0..1 for the next spell, and whether that is a storm ({@code out[1] > 0.5}). */
    void lead(float[] out);

    /** Surface height (blocks), land 0..1 and dryness 0..1 at a world position ({@link Climatology#syntheticTerrain}). */
    void terrain(double xw, double zw, double[] out);

    /**
     * The terrain of a w×w grid of points {@code step} blocks apart from (x0, z0), row-major into the three arrays.
     * The default asks {@link #terrain} per point; the server's cache answers a whole grid at once.
     */
    default void terrainGrid(double x0, double z0, double step, int w, double[] hb, double[] land, double[] dry) {
        double[] t = new double[3];
        for (int j = 0; j < w; j++) {
            for (int i = 0; i < w; i++) {
                terrain(x0 + i * step, z0 + j * step, t);
                int o = j * w + i;
                hb[o] = t[0];
                land[o] = t[1];
                dry[o] = t[2];
            }
        }
    }

    /** How much of the rain falls here, 0.25..1 (the rain cells). */
    double rainMask(double xw, double zw, double t, double steerX, double steerZ);

    /**
     * 0.5.5: {@link #rainMask} over a w×w grid of points {@code step} blocks apart from (x0, z0) in the drift frame,
     * moved by (offX, offZ) into the world, row-major into {@code out}. The default asks per point; the server reads
     * its weather once a grid.
     */
    default void rainMaskGrid(double x0, double z0, double offX, double offZ, double step, int w, double t,
                              double steerX, double steerZ, double[] out) {
        for (int j = 0; j < w; j++) {
            for (int i = 0; i < w; i++) {
                out[j * w + i] = rainMask(x0 + i * step + offX, z0 + j * step + offZ, t, steerX, steerZ);
            }
        }
    }
}
