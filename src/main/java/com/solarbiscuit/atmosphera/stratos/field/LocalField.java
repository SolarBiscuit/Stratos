package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.feature.AtmosModules;
import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.world.CloudField;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

/**
 * The client's local dev field (0.5.0; the P1 test path of {@code STRATOS-SYNOPTIC-FIELD.md}): with {@code field.local}
 * on in {@code stratos-client.toml}, the client runs the same solver round the camera on synthetic terrain and hands its
 * window to {@code CloudField.acceptLocal} every 5 s, in place of the server's. For testing the renderer without a
 * server field; client only, never loaded on a dedicated server.
 */
public final class LocalField {
    private static final long KEYFRAME_TICKS = 100;
    private static final int LOCAL_TILE_BUDGET = 64, LOCAL_MAX_TILES = 256;
    private static AtmosOption<Boolean> option;
    private static LocalField current;

    private final ClientLevel level;
    private final FieldCore core;
    private final FieldDriver driver;
    private final double[] centre = new double[2];
    private long lastSent = Long.MIN_VALUE;
    private int sentX, sentZ;
    private boolean first = true;

    private LocalField(ClientLevel level) {
        this.level = level;
        ClientInputs in = new ClientInputs(level);
        this.core = new FieldCore(in.seed());
        this.driver = new FieldDriver(core, in);
        driver.reseed(level.getGameTime());
    }

    public static void register(AtmosOption<Boolean> on) {
        option = on;
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END) {
                update();
            }
        });
        AtmosClient.onLeaveLevel(LocalField::reset);
    }

    private static void update() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        // 0.5.4 (SR-4): off while Stratos is switched off on the Home page.
        boolean on = option != null && option.get() && AtmosModules.enabled("stratos")
                && level != null && level.dimensionType().hasSkyLight()
                && !level.dimensionType().hasCeiling();
        if (!on) {
            if (current != null) {
                reset();
            }
            return;
        }
        if (current == null || current.level != level) {
            current = new LocalField(level);
            CloudField.useLocal(true);
        }
        if (!mc.isPaused()) {
            Entity camera = mc.getCameraEntity() != null ? mc.getCameraEntity() : mc.player;
            if (camera != null) {
                current.tick(camera.getX(), camera.getZ());
            }
        }
    }

    private static void reset() {
        if (current != null) {
            current = null;
            CloudField.useLocal(false);
        }
    }

    private void tick(double x, double z) {
        long game = level.getGameTime();
        centre[0] = x;
        centre[1] = z;
        // 0.5.2 (PF-STR-5): bounded like the server's field (one camera needs about 36 tiles); was unlimited, so a long
        // flight or teleports in this debug path kept every tile it ever grew
        driver.tick(game, centre, 1, LOCAL_TILE_BUDGET, LOCAL_MAX_TILES, game, null);
        if (driver.spinningUp()) {
            return;
        }
        int cx = core.centreCellX(x), cz = core.centreCellZ(z);
        boolean due = first || game - lastSent >= KEYFRAME_TICKS || Math.abs(cx - sentX) > 8 || Math.abs(cz - sentZ) > 8;
        if (!due || core.tile(FieldCore.key(Math.floorDiv(cx, FieldCore.TILE), Math.floorDiv(cz, FieldCore.TILE))) == null) {
            return;
        }
        CloudField.acceptLocal(core.snapshot(level.dimension(), driver.fieldTicks(), cx, cz, first));
        first = false;
        lastSent = game;
        sentX = cx;
        sentZ = cz;
    }

    /** The client's inputs: synthetic terrain, P0's rain cells, a seed from the dimension's name. */
    private static final class ClientInputs extends LevelInputs {
        private final int seed;

        ClientInputs(ClientLevel level) {
            super(level);
            this.seed = (int) AtmosMath.mix(level.dimension().location().hashCode() * 0x9E3779B97F4A7C15L);
        }

        @Override
        public int seed() {
            return seed;
        }

        @Override
        public double windSeconds(double fieldSeconds) {
            return fieldSeconds;
        }

        @Override
        public void terrain(double xw, double zw, double[] out) {
            Climatology.syntheticTerrain(seed, xw, zw, out);
        }
    }
}
