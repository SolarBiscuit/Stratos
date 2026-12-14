package com.solarbiscuit.atmosphera.stratos.field;

/**
 * The synoptic field's model constants, copied unchanged from the P0 prototype ({@code tools/Stratos/scripts/synoptic_sim.py} TUNING,
 * mirrored in {@code tools/Stratos/scripts/synoptic_bench/FieldStepBench.java}, whose step matches Python to 3e-5). Rates are per game
 * second; lengths in blocks. See {@code docs/Stratos/STRATOS-SYNOPTIC-FIELD.md} "P0 results".
 */
final class FieldTuning {
    static final double FORCING_EVERY = 10, MAX_RESIDUAL = 8;
    static final double PS_LATTICE = 7000, PS_LIFE = 2400, PS_R_MIN = 1600, PS_R_MAX = 3400, PS_A_MIN = 0.55,
            PS_A_MAX = 1.0, PS_OWN_SPEED = 0.4, GEO_GAIN = 7000, AGEO = 0.35;
    static final double MESO_SCALE = 1200, MESO_PERIOD = 900, MESO_GAIN = 1000;
    static final double MOIST_SCALE = 3200, MOIST_PERIOD = 1800, DRY_SCALE = 9000, DRY_LO = 0.62, DRY_HI = 0.85,
            TERRAIN_SCALE = 3200, SEA = 0.47, RELIEF = 400, THERMAL_SCALE = 450, THERMAL_PERIOD = 420, TRIG_LO = 0.50,
            TRIG_HI = 0.68;
    static final float C_TAU_UP = 240, C_TAU_DOWN = 200, C_WATER = 0.18f, C_CONV = 250, C_SPEND = 1f / 60f;
    static final float K_CU = 1f / 70f, K_SELF = 1f / 150f, K_LS = 1f / 500f, M0 = 0.6f, K_ORO = 0.012f,
            K_LEE = 0.004f;
    static final float K_Q0 = 1f / 700f, K_AGE = 1f / 60f, K_DRY = 1f / 260f, K_SUB = 1f / 260f, K_MOIST = 1f / 500f;
    static final float K_H = 1f / 110f, K_HD = 1f / 240f, K_COLLAPSE = 1f / 45f;
    static final float LIFE = 600, CB_AGE = 3, K_AGE_RESET = 1f / 60f;
    static final float ANVIL_TAU = 150, K_ANVIL = 1f / 50f, ANVIL_Q = 0.6f, K_FLAT = 1f / 140f, K_S0 = 1f / 700f,
            K_S_SUN = 1f / 220f, K_S_SUB = 1f / 300f;
    static final float RAIN_TAU = 120, RAIN_LOSS = 0.85f, RAIN_H = 0.3f, STORM_H = 0.7f, RAIN_Q = 0.88f,
            RAIN_S = 0.85f;
    static final double RAIN_CELL = 900, RAIN_CELL_SPEED = 5;
    /** Forecast lead time before a rain spell and before a storm (seconds). */
    static final double LEAD = 300, STORM_LEAD = 360;
    /** Atmosphera's default cloud shear option: the high deck turns 35° and moves 2.5x faster. */
    static final double SHEAR = 1.0;

    private FieldTuning() {
    }
}
