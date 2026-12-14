package com.solarbiscuit.atmosphera.stratos.field;

import static com.solarbiscuit.atmosphera.stratos.field.FieldTuning.*;

/**
 * Analytic highs and lows in the drift frame (P0 port): one system per lattice slot and generation, two staggered
 * generations, each a Gaussian that rises and fades over its life while it drifts on its own. A pure function of seed
 * and time; this object only holds the systems near one area, rebuilt at each forcing refresh (no allocation).
 */
final class PressureSystems {
    private static final int MAX = 512;
    /**
     * 0.5.5: a system whose centre is farther than this many radii from the area is left out: there its Gaussian is
     * below exp(-12), about 6e-6 of its amplitude, and its slopes smaller still (it was evaluated at every cell).
     */
    private static final double REACH2 = 12.0;
    private final double[] cx = new double[MAX], cz = new double[MAX], amp = new double[MAX];
    /** 0.5.5: 1 / r², worked out once a build (was once a cell and system). */
    private final double[] invR2 = new double[MAX];
    private int n;

    /** The systems that can reach the area [x0, x1] × [z0, z1] (drift frame) at time t. */
    void build(int seed, double t, double x0, double z0, double x1, double z1) {
        double margin = 2.0 * PS_R_MAX;
        n = 0;
        int gi0 = (int) Math.floor((x0 - margin) / PS_LATTICE), gi1 = (int) Math.floor((x1 + margin) / PS_LATTICE);
        int gj0 = (int) Math.floor((z0 - margin) / PS_LATTICE), gj1 = (int) Math.floor((z1 + margin) / PS_LATTICE);
        for (int gi = gi0; gi <= gi1; gi++) {
            for (int gj = gj0; gj <= gj1; gj++) {
                for (int k = 0; k < 2 && n < MAX; k++) {
                    double ph = 0.5 * k + Climatology.hash3(gi, gj, k, seed + 101);
                    double u = t / PS_LIFE + ph;
                    int gen = (int) Math.floor(u);
                    double frac = u - gen;
                    double h0 = Climatology.hash3(gi * 7, gj, gen * 2 + k, seed + 211);
                    double h1 = Climatology.hash3(gi * 7 + 1, gj, gen * 2 + k, seed + 211);
                    double h4 = Climatology.hash3(gi * 7 + 4, gj, gen * 2 + k, seed + 211);
                    double h5 = Climatology.hash3(gi * 7 + 5, gj, gen * 2 + k, seed + 211);
                    double born = (gen - ph) * PS_LIFE;
                    double ang = h4 * 2.0 * Math.PI;
                    double x = (gi + 0.15 + 0.7 * h0) * PS_LATTICE + Math.cos(ang) * PS_OWN_SPEED * (t - born);
                    double z = (gj + 0.15 + 0.7 * h1) * PS_LATTICE + Math.sin(ang) * PS_OWN_SPEED * (t - born);
                    double r = PS_R_MIN + (PS_R_MAX - PS_R_MIN) * h5;
                    double dx = Math.max(Math.max(x0 - x, x - x1), 0.0), dz = Math.max(Math.max(z0 - z, z - z1), 0.0);
                    if (dx * dx + dz * dz > REACH2 * r * r) {
                        continue;
                    }
                    double h2 = Climatology.hash3(gi * 7 + 2, gj, gen * 2 + k, seed + 211);
                    double h3 = Climatology.hash3(gi * 7 + 3, gj, gen * 2 + k, seed + 211);
                    double s = Math.sin(Math.PI * frac);
                    double env = s * s;
                    cx[n] = x;
                    cz[n] = z;
                    double sign = h2 < 0.5 ? -1.0 : 1.0;
                    amp[n] = sign * env * (PS_A_MIN + (PS_A_MAX - PS_A_MIN) * h3);
                    invR2[n] = 1.0 / (r * r);
                    n++;
                }
            }
        }
    }

    /** out[0..3] = p, dp/dx, dp/dz, laplacian at a drift-frame position. */
    void eval(double x, double z, double[] out) {
        double p = 0, px = 0, pz = 0, lap = 0;
        for (int k = 0; k < n; k++) {
            double dx = x - cx[k], dz = z - cz[k];
            double r2 = invR2[k];
            double rr = dx * dx + dz * dz;
            double g = amp[k] * Math.exp(-rr * r2);
            p += g;
            px += -2.0 * dx * r2 * g;
            pz += -2.0 * dz * r2 * g;
            lap += g * (4.0 * rr * r2 * r2 - 4.0 * r2);
        }
        out[0] = p;
        out[1] = px;
        out[2] = pz;
        out[3] = lap;
    }
}
