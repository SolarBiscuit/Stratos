package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import net.minecraft.server.level.ServerLevel;

/**
 * The server field's inputs: a seed from the world seed and the dimension, the real terrain ({@link TerrainCache}),
 * and the rain cells of Stratos's own weather ({@code Weather.intensityAt}) while its regional contrast is on, so the
 * field's rain falls where the rain renderer's does.
 */
final class ServerInputs extends LevelInputs {
    private final ServerLevel server;
    private final int seed;
    final TerrainCache terrain;
    /** The field clock's lead over game time (ticks): {@code simTicks = gameTime + skipOffset}. */
    long skipOffset;

    ServerInputs(ServerLevel level) {
        super(level);
        this.server = level;
        this.seed = (int) AtmosMath.mix(level.getSeed() ^ level.dimension().location().hashCode() * 0x9E3779B97F4A7C15L);
        this.terrain = new TerrainCache(level, seed);
    }

    @Override
    public int seed() {
        return seed;
    }

    /** Gale's wind is closed-form in the game-time clock; the field's clock runs ahead of it by the skip offset. */
    @Override
    public double windSeconds(double fieldSeconds) {
        return fieldSeconds - skipOffset / 20.0;
    }

    @Override
    public void terrain(double xw, double zw, double[] out) {
        terrain.sample(xw, zw, out);
    }

    @Override
    public void terrainGrid(double x0, double z0, double step, int w, double[] hb, double[] land, double[] dry) {
        if (step == FieldCore.CS) {
            terrain.grid(x0, z0, w, hb, land, dry);
        } else {
            super.terrainGrid(x0, z0, step, w, hb, land, dry);
        }
    }

    @Override
    public double rainMask(double xw, double zw, double t, double steerX, double steerZ) {
        Weather.State state = Weather.published(server.dimension());
        if (state == null || state.contrast() <= 0f) {
            return super.rainMask(xw, zw, t, steerX, steerZ);
        }
        return Math.min(Math.max(Weather.intensityAt(server, xw, zw, 1f, 0.75f), 0.25f), 1f);
    }

    /** 0.5.5: the same values as {@link #rainMask} per point, with the weather state read once for the grid. */
    @Override
    public void rainMaskGrid(double x0, double z0, double offX, double offZ, double step, int w, double t,
                             double steerX, double steerZ, double[] out) {
        Weather.State state = Weather.published(server.dimension());
        boolean cells = state != null && state.contrast() > 0f;
        for (int j = 0; j < w; j++) {
            for (int i = 0; i < w; i++) {
                double xw = x0 + i * step + offX, zw = z0 + j * step + offZ;
                out[j * w + i] = cells ? Math.min(Math.max(Weather.intensityAt(server, xw, zw, 1f, 0.75f), 0.25f), 1f)
                        : Climatology.rainMaskNoise(seed, xw, zw, t, steerX, steerZ);
            }
        }
    }
}
