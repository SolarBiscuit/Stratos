package com.solarbiscuit.atmosphera.stratos.field;

import static com.solarbiscuit.atmosphera.stratos.field.FieldTuning.*;

/**
 * The field's pure functions (P0 port): hash value noise, the synthetic world (terrain, dryness, thermals), the slow
 * moisture and mesoscale fields, the sun, and the Climatology state that seeds tiles and fills the halo outside the
 * active set. Pure functions of seed, position and time; no allocation; any thread.
 * <p>
 * {@code xf, zf}: positions in the drift frame (the frame moving with the steering integral); {@code xw, zw}: world.
 */
final class Climatology {
    private Climatology() {
    }

    // ------------------------------------------------------------------------------------------------ hash noise
    static int hashInt(int ix, int iy, int iz, int seed) {
        int h = seed ^ (ix * 0x8DA6B343) ^ (iy * 0xD8163841) ^ (iz * 0xCB1AB31F);
        h ^= h >>> 16;
        h *= 0x85EBCA6B;
        h ^= h >>> 13;
        h *= 0xC2B2AE35;
        h ^= h >>> 16;
        return h;
    }

    static double hash3(int ix, int iy, int iz, int seed) {
        return (hashInt(ix, iy, iz, seed) >>> 8) * (1.0 / 16777216.0);
    }

    private static double fade(double t) {
        return t * t * (3.0 - 2.0 * t);
    }

    static double vnoise3(double x, double y, double z, int seed) {
        double fx0 = Math.floor(x), fy0 = Math.floor(y), fz0 = Math.floor(z);
        int ix = (int) fx0, iy = (int) fy0, iz = (int) fz0;
        double fx = fade(x - fx0), fy = fade(y - fy0), fz = fade(z - fz0);
        double c00 = lerp(hash3(ix, iy, iz, seed), hash3(ix + 1, iy, iz, seed), fx);
        double c10 = lerp(hash3(ix, iy + 1, iz, seed), hash3(ix + 1, iy + 1, iz, seed), fx);
        if (fz == 0.0) {
            // 0.5.5: z on the lattice (the synthetic terrain's 2D noise): the upper slice has no weight, the same value
            return lerp(c00, c10, fy);
        }
        double c01 = lerp(hash3(ix, iy, iz + 1, seed), hash3(ix + 1, iy, iz + 1, seed), fx);
        double c11 = lerp(hash3(ix, iy + 1, iz + 1, seed), hash3(ix + 1, iy + 1, iz + 1, seed), fx);
        return lerp(lerp(c00, c10, fy), lerp(c01, c11, fy), fz);
    }

    static double vnoise3r(double x, double y, double z, int seed) {
        final double cr = 0.7986, sr = 0.6018;
        return 0.5 * (vnoise3(x, y, z, seed) + vnoise3(cr * x - sr * y + 5.3, sr * x + cr * y + 9.1, z + 3.7, seed + 7));
    }

    static double fbm(double x, double y, double z, int seed, int octaves, boolean rotated) {
        double total = 0, amp = 1, norm = 0, f = 1;
        for (int o = 0; o < octaves; o++) {
            double n = rotated ? vnoise3r(x * f, y * f, z * f + 17.0 * o, seed + 1013 * o)
                    : vnoise3(x * f, y * f, z * f + 17.0 * o, seed + 1013 * o);
            total += amp * n;
            norm += amp;
            amp *= 0.5;
            f *= 2.03;
        }
        return total / norm;
    }

    static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    static double smooth(double e0, double e1, double x) {
        double t = (x - e0) / (e1 - e0);
        t = t < 0 ? 0 : (t > 1 ? 1 : t);
        return t * t * (3 - 2 * t);
    }

    static float smoothf(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        t = t < 0 ? 0 : (t > 1 ? 1 : t);
        return t * t * (3 - 2 * t);
    }

    static float clamp01(float x) {
        return x < 0 ? 0 : (x > 1 ? 1 : x);
    }

    // ------------------------------------------------------------------------------------------------ world
    /**
     * The synthetic world of P0, for levels whose generator gives no heights (flat, void, unknown) and until the
     * {@link TerrainCache} has a cell: out[0] = surface height in blocks (water surface over sea), out[1] = land 0..1,
     * out[2] = dryness 0..1.
     */
    static void syntheticTerrain(int seed, double xw, double zw, double[] out) {
        double h = fbm(xw / TERRAIN_SCALE, zw / TERRAIN_SCALE, 0.0, seed + 11, 4, false);
        out[0] = 62.0 + Math.max(h - SEA, 0.0) * RELIEF;
        out[1] = smooth(SEA - 0.02, SEA + 0.02, h);
        out[2] = smooth(DRY_LO, DRY_HI, vnoise3(xw / DRY_SCALE, zw / DRY_SCALE, 0.0, seed + 23));
    }

    static double thermals(int seed, double xw, double zw, double t) {
        return smooth(TRIG_LO, TRIG_HI, vnoise3r(xw / THERMAL_SCALE, zw / THERMAL_SCALE, t / THERMAL_PERIOD, seed + 31));
    }

    static double moisture(int seed, double xf, double zf, double t) {
        return fbm(xf / MOIST_SCALE, zf / MOIST_SCALE, t / MOIST_PERIOD, seed + 41, 2, true);
    }

    static double mesoPhi(int seed, double xf, double zf, double t) {
        return fbm(xf / MESO_SCALE, zf / MESO_SCALE, t / MESO_PERIOD, seed + 53, 2, true);
    }

    /** P0's rain-cell stand-in (about 900 blocks, moving with the wind), 0.25..1; used when no weather mod shapes rain. */
    static double rainMaskNoise(int seed, double xw, double zw, double t, double steerX, double steerZ) {
        double rx = xw - RAIN_CELL_SPEED * t * steerX, rz = zw - RAIN_CELL_SPEED * t * steerZ;
        return Math.min(Math.max(0.35 + 1.3 * (vnoise3(rx / RAIN_CELL, rz / RAIN_CELL, t / 600.0, seed + 71) - 0.5)
                + 0.4, 0.25), 1.0);
    }

    /** Sun elevation -1..1 from the day time in ticks (0 = sunrise, 6000 = noon). */
    static double sunElevation(long dayTime) {
        double ticks = Math.floorMod(dayTime, 24000L);
        return Math.sin(2.0 * Math.PI * ticks / 24000.0);
    }

    /**
     * The Climatology state (q c h s a) at a cell: an equilibrium-like field for the forcing there, used to seed a tile
     * and for departure points outside the active set. p: pressure; land, dry, th, m: the cell's forcing.
     */
    static void state(int seed, double xf, double zf, double t, double sun, double evening, double p, double land,
                      double dry, double th, double m, double rain, double thunder, double rmask, float[] out) {
        double heat = sun * (land * (1.0 - 0.6 * dry) + (1.0 - land) * C_WATER);
        double mm = m + 0.35 * Math.max(-p, 0) - 0.25 * Math.max(p, 0) - 0.4 * dry;
        double c = Math.min(Math.max(heat * (0.6 + 0.4 * th), 0), 1);
        double cu = smooth(0.25, 0.6, c) * th * smooth(0.3, 0.55, mm);
        double q = Math.min(Math.max(0.9 * smooth(0.6, 0.85, mm) + 0.7 * cu - 0.5 * Math.max(p, 0), 0), 1);
        double hh = Math.min(Math.max(0.55 * c * q, 0), 1);
        double s = Math.min(Math.max(0.5 * Math.max(-p, 0) + 0.5 * evening * q, 0), 1);
        double a = vnoise3(xf / 1500.0, zf / 1500.0, t / 600.0, seed + 61) * smooth(0.1, 0.3, q);
        if (rain > 0) {
            double r = rain * rmask;
            q += (RAIN_Q - q) * r;
            s += (RAIN_S * (1 - 0.6 * thunder) - s) * r;
            hh += (RAIN_H + (STORM_H - RAIN_H) * thunder - hh) * r;
        }
        out[0] = (float) q;
        out[1] = (float) c;
        out[2] = (float) hh;
        out[3] = (float) s;
        out[4] = (float) a;
    }
}
