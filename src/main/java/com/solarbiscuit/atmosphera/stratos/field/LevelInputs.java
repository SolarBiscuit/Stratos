package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import net.minecraft.world.level.Level;

/**
 * The inputs both sides read the same way from a level: the steering wind ({@code Wind.globalAt}), vanilla's rain and
 * thunder levels, the day time, and the forecast lead from the library's weather. The seed, terrain and rain cells
 * differ per side.
 */
abstract class LevelInputs implements FieldInputs {
    protected final Level level;
    private final Weather.Sample sample = new Weather.Sample();

    LevelInputs(Level level) {
        this.level = level;
    }

    @Override
    public void wind(double seconds, WindVector out) {
        Wind.globalAt(level, seconds, out);
    }

    @Override
    public float rain() {
        return level.getRainLevel(1f);
    }

    @Override
    public float thunder() {
        return level.getThunderLevel(1f);
    }

    @Override
    public long dayTime() {
        return level.getDayTime();
    }

    /**
     * The lead (P0 {@code lead}): 0 to 1 over the last {@link FieldTuning#LEAD} s before a forecast rain spell
     * ({@link FieldTuning#STORM_LEAD} s before a storm, or before thunder due within the current spell).
     */
    @Override
    public void lead(float[] out) {
        Weather.current(level, 1f, sample);
        out[0] = 0f;
        out[1] = 0f;
        if (sample.type == Weather.Type.CLEAR && sample.next != Weather.Type.CLEAR && sample.ticksToChange >= 0) {
            boolean storm = sample.next == Weather.Type.STORM;
            double span = storm ? FieldTuning.STORM_LEAD : FieldTuning.LEAD;
            out[0] = (float) Math.min(Math.max(1.0 - sample.ticksToChange / 20.0 / span, 0.0), 1.0);
            out[1] = storm ? 1f : 0f;
        } else if (sample.ticksToStorm >= 0) {
            out[0] = (float) Math.min(Math.max(1.0 - sample.ticksToStorm / 20.0 / FieldTuning.STORM_LEAD, 0.0), 1.0);
            out[1] = 1f;
        }
    }

    @Override
    public double rainMask(double xw, double zw, double t, double steerX, double steerZ) {
        return Climatology.rainMaskNoise(seed(), xw, zw, t, steerX, steerZ);
    }
}
