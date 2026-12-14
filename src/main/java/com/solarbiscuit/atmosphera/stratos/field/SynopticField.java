package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.net.Deflate;
import com.solarbiscuit.atmosphera.lib.world.CloudField;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import com.solarbiscuit.atmosphera.stratos.server.StratosServerConfig;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongFunction;

/**
 * The synoptic cloud field of one server level (Stratos 0.5.0; {@code STRATOS-SYNOPTIC-FIELD.md}). Server thread only.
 * <ul>
 *   <li><b>Active set:</b> the windows (48² cells, 6 km) of the players whose client takes the field, plus a tile of
 *   margin; overlapping windows share tiles. Stepped one second per 20 ticks, a 1/20 slice a tick
 *   ({@link FieldDriver}).</li>
 *   <li><b>Clock:</b> {@code simTicks = gameTime + skipOffset}. A skip of day time (sleeping, {@code /time}) adds to
 *   the offset: up to a minute is caught up at up to 4 steps a tick; a longer one re-seeds from Climatology at the new
 *   time, spins up and sends a {@code jump} keyframe.</li>
 *   <li><b>Sync:</b> a keyframe of the player's window every 5 s, when the player is 8 cells off its centre, on join and
 *   on a re-seed; at most {@value #KEYFRAMES_PER_TICK} a tick.</li>
 *   <li><b>Save:</b> at each save point the tiles are quantised here and written by {@link FieldSave}'s thread.</li>
 * </ul>
 */
public final class SynopticField {
    private static final String FILE = "stratos_field.dat";
    private static final long KEYFRAME_TICKS = 100;
    private static final int RECENTRE_CELLS = 8;
    private static final int KEYFRAMES_PER_TICK = 4;
    /** A skip of day time longer than this re-seeds (shorter ones are caught up). */
    private static final long SKIP_RESEED_TICKS = 20 * 60;
    private static final long BENCH_TICKS = 20 * 60, BENCH_SETTLE = 20 * 10, BENCH_WAIT = 20 * 180;
    private static final Map<ResourceKey<Level>, SynopticField> FIELDS = new HashMap<>();
    /**
     * 0.5.5: keyframes are deflated and sent on this thread (the lib's {@code CloudField.send} may be called from one):
     * 0.3-0.7 ms each on the server thread before, up to 4 a tick after a re-seed. The snapshot is still taken on the
     * server thread; its bytes are never changed afterwards.
     */
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Stratos field sync");
        t.setDaemon(true);
        return t;
    });
    /** A player's keyframe waiting for the sender; a newer one replaces it and keeps its jump. */
    private static final ConcurrentHashMap<UUID, Outgoing> OUTGOING = new ConcurrentHashMap<>();

    private record Outgoing(SynopticField field, ServerPlayer player, CloudField.Snapshot snapshot, boolean measure) {
        /** This keyframe in place of a waiting one: a jump, or a size sample, is not lost by the replacement. */
        Outgoing after(Outgoing waiting) {
            CloudField.Snapshot s = snapshot;
            if (waiting.snapshot.jump() && !s.jump()) {
                s = new CloudField.Snapshot(s.dimension(), s.simTick(), s.originCellX(), s.originCellZ(), s.cellSize(),
                        s.size(), s.data(), s.lowX(), s.lowZ(), s.highX(), s.highZ(), s.evoX(), s.evoZ(), true);
            }
            return new Outgoing(field, player, s, measure || waiting.measure);
        }
    }

    private final ServerLevel level;
    private final ServerInputs in;
    private final FieldCore core;
    private final FieldDriver driver;
    private final Path file;
    /** Saved tiles not active yet: taken when they become active, kept in later saves until then. */
    private final Long2ObjectOpenHashMap<byte[]> pending;
    private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap pendingSeen;
    private final LongFunction<byte[]> take = this::takePending;
    private final Map<UUID, Sync> sync = new HashMap<>();
    private double[] centres = new double[64];
    /** 0.5.5: the windows gathered at the last cycle start (the driver reads them only then), and how many are players. */
    private int centreCount, syncedCount;
    /** 0.5.5: the settings this tick reads, once a second (a raw config read walks the config tree in some packs). */
    private boolean enabled;
    private int budget, max;
    private long settingsAt = Long.MIN_VALUE;
    private long lastGame = Long.MIN_VALUE, lastDay;
    /** 0.5.1 (SR-1): whether a small backward step of day time was logged (once per level). */
    private boolean backStepLogged;
    /** Bumped by every re-seed: a player whose last keyframe is older gets a jump keyframe. */
    private long epoch;
    // stats
    private double tickMs;
    /** Measured by the sender thread (0.5.5), read here. */
    private volatile double bytesPerKeyframe = -1;
    private long keyframes, statKeyframes, statPlayerTicks, statSince;
    private double kbPerPlayer;
    private double quantiseMs;
    private int savedTiles;
    // bench
    private int benchPlayers;
    private long benchBegin, benchEnd, benchStep0, benchForce0, benchSteps0, benchTerrain0, benchMask0;
    private CommandSourceStack benchSource;
    private double benchSum, benchMax;
    private int benchTicks;

    private static final class Sync {
        long lastTick = Long.MIN_VALUE;
        long epoch;
        int cx, cz;
    }

    private SynopticField(ServerLevel level) {
        this.level = level;
        this.in = new ServerInputs(level);
        this.core = new FieldCore(in.seed());
        this.driver = new FieldDriver(core, in);
        this.file = DimensionType.getStorageFolder(level.dimension(), level.getServer().getWorldPath(LevelResource.ROOT))
                .resolve("data").resolve(FILE);
        FieldSave.Loaded loaded = FieldSave.read(file);
        if (loaded != null && !loaded.tiles().isEmpty()) {
            in.skipOffset = loaded.skipOffset();
            double[] d = loaded.drift();
            core.driftX = d[0];
            core.driftZ = d[1];
            core.highX = d[2];
            core.highZ = d[3];
            core.evoX = d[4];
            core.evoZ = d[5];
            driver.setTime(loaded.fieldTicks());
            pending = loaded.tiles();
            pendingSeen = loaded.seen();
            Stratos.LOGGER.info("Cloud field of {}: {} tiles restored ({} behind the clock).", level.dimension().location(),
                    pending.size(), String.format(Locale.ROOT, "%.0f s", (simTicks() - loaded.fieldTicks()) / 20.0));
        } else {
            pending = new Long2ObjectOpenHashMap<>();
            pendingSeen = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
            if (loaded != null) {
                in.skipOffset = loaded.skipOffset();
            }
            driver.reseed(simTicks());
            Stratos.LOGGER.info("Cloud field of {}: starts fresh{}.", level.dimension().location(),
                    in.terrain.real() ? "" : " (no noise generator: synthetic terrain)");
        }
        statSince = level.getGameTime();
    }

    // ------------------------------------------------------------------------------------------------ events
    public static void register() {
        MinecraftForge.EVENT_BUS.addListener((LevelEvent.Load e) -> {
            if (e.getLevel() instanceof ServerLevel level) {
                load(level);
            }
        });
        MinecraftForge.EVENT_BUS.addListener((LevelEvent.Unload e) -> {
            if (e.getLevel() instanceof ServerLevel level) {
                SynopticField field = FIELDS.remove(level.dimension());
                if (field != null) {
                    field.in.terrain.close();
                }
            }
        });
        MinecraftForge.EVENT_BUS.addListener((LevelEvent.Save e) -> {
            if (e.getLevel() instanceof ServerLevel level) {
                SynopticField field = FIELDS.get(level.dimension());
                if (field != null && field.level == level) {
                    field.save();
                }
            }
        });
        MinecraftForge.EVENT_BUS.addListener((TickEvent.LevelTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END && e.side.isServer() && e.level instanceof ServerLevel level) {
                SynopticField field = FIELDS.get(level.dimension());
                if (field != null && field.level == level) {
                    field.tick();
                }
            }
        });
        MinecraftForge.EVENT_BUS.addListener((ServerStoppedEvent e) -> {
            FieldSave.flush();
            FIELDS.clear();
            // 0.5.5: keyframes still waiting go nowhere (their players are gone); the sender stays for the next world
            OUTGOING.clear();
        });
    }

    private static void load(ServerLevel level) {
        if (!StratosServerConfig.loaded() || !StratosServerConfig.fieldEnabled.get()
                || !level.dimensionType().hasSkyLight() || level.dimensionType().hasCeiling()
                || !StratosServerConfig.fieldDimensions.get().contains(level.dimension().location().toString())) {
            return;
        }
        try {
            FIELDS.put(level.dimension(), new SynopticField(level));
        } catch (RuntimeException e) {
            Stratos.LOGGER.error("Could not start the cloud field of {}; its clients draw their own clouds.",
                    level.dimension().location(), e);
        }
    }

    /** The field of a level, or null. Server thread. */
    public static SynopticField of(ServerLevel level) {
        SynopticField field = FIELDS.get(level.dimension());
        return field != null && field.level == level ? field : null;
    }

    // ------------------------------------------------------------------------------------------------ tick
    private long simTicks() {
        return level.getGameTime() + in.skipOffset;
    }

    private void tick() {
        long now = level.getGameTime();
        if (now - settingsAt >= 20 || now < settingsAt) {
            settingsAt = now;
            enabled = StratosServerConfig.fieldEnabled.get();
            budget = StratosServerConfig.tileBudget.get();
            max = StratosServerConfig.maxTiles.get();
        }
        if (!enabled) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            clock();
            long game = level.getGameTime();
            List<ServerPlayer> players = level.players();
            if (driver.needsCentres(simTicks())) {
                // 0.5.5: only when a cycle starts (was every tick, with a channel lookup per player)
                int need = 2 * (players.size() + benchPlayers);
                if (centres.length < need) {
                    centres = new double[need * 2];
                }
                int n = 0;
                for (ServerPlayer p : players) {
                    if (CloudField.reaches(p)) {
                        centres[2 * n] = p.getX();
                        centres[2 * n + 1] = p.getZ();
                        n++;
                    }
                }
                syncedCount = n;
                for (int i = 0; i < benchPlayers; i++) {
                    // far apart, so no tiles are shared: the worst case
                    centres[2 * n] = 2_000_000.0 + (i % 4) * 40_000.0;
                    centres[2 * n + 1] = 2_000_000.0 + (i / 4) * 40_000.0;
                    n++;
                }
                centreCount = n;
            }
            driver.tick(simTicks(), centres, centreCount, budget, max, game, take);
            if (!driver.spinningUp()) {
                sync(players, game);
            }
            statPlayerTicks += syncedCount;
            if (game - statSince >= 1200) {
                double seconds = statPlayerTicks / 20.0;
                kbPerPlayer = seconds > 0 && bytesPerKeyframe > 0 ? bytesPerKeyframe * statKeyframes / seconds / 1024.0 : 0;
                statKeyframes = 0;
                statPlayerTicks = 0;
                statSince = game;
            }
            if (game % KEYFRAME_TICKS == 0 && !sync.isEmpty()) {
                sync.keySet().removeIf(id -> level.getPlayerByUUID(id) == null);
            }
        } finally {
            double ms = (System.nanoTime() - t0) / 1e6;
            tickMs += (ms - tickMs) * 0.01;
            if (benchPlayers > 0) {
                benchTick(ms);
            }
        }
    }

    /** Skips of day time move the field's clock with them (sleeping, {@code /time add}, {@code /time set}). */
    private void clock() {
        long game = level.getGameTime(), day = level.getDayTime();
        if (lastGame != Long.MIN_VALUE) {
            long dGame = game - lastGame, dDay = day - lastDay;
            long expected = level.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT) ? dGame : 0;
            long diff = dDay - expected;
            if (diff < 0 && diff > -SKIP_RESEED_TICKS) {
                // 0.5.1 (SR-1): day time advanced less than the game time (a mod that slows or holds time, or a small
                // step back). floorMod made it a skip of nearly a whole day (23999 ticks for -1), which re-seeded the
                // field: clouds vanished and came back. Absorbed: the field's clock goes on with the game.
                if (!backStepLogged) {
                    backStepLogged = true;
                    Stratos.LOGGER.debug("Cloud field of {}: day time stepped back {} ticks; ignored (logged once).",
                            level.dimension().location(), -diff);
                }
            } else if (diff != 0) {
                long skip = Math.floorMod(diff, 24000L);
                if (skip > 0) {
                    in.skipOffset += skip;
                    if (skip > SKIP_RESEED_TICKS) {
                        pending.clear();
                        pendingSeen.clear();
                        driver.reseed(simTicks());
                        epoch++;
                        Stratos.LOGGER.info("Cloud field of {}: day time skipped {} s; re-seeded.",
                                level.dimension().location(), skip / 20);
                    }
                }
            }
        }
        lastGame = game;
        lastDay = day;
    }

    private byte[] takePending(long key) {
        byte[] raw = pending.remove(key);
        if (raw != null) {
            pendingSeen.remove(key);
        }
        return raw;
    }

    // ------------------------------------------------------------------------------------------------ sync
    private void sync(List<ServerPlayer> players, long game) {
        int sent = 0;
        for (ServerPlayer p : players) {
            if (sent >= KEYFRAMES_PER_TICK) {
                return;
            }
            // 0.5.2 (PF-STR-3): due-ness first; the channel check (a map lookup by channel name, 0.5 % of server-thread
            // samples in the audit) and the map insert only for a player that gets a keyframe this tick
            Sync s = sync.get(p.getUUID());
            int cx = core.centreCellX(p.getX()), cz = core.centreCellZ(p.getZ());
            boolean first = s == null || s.lastTick == Long.MIN_VALUE;
            boolean jump = first || s.epoch != epoch;
            boolean due = jump || game - s.lastTick >= KEYFRAME_TICKS
                    || Math.abs(cx - s.cx) > RECENTRE_CELLS || Math.abs(cz - s.cz) > RECENTRE_CELLS;
            if (!due || core.tile(FieldCore.key(Math.floorDiv(cx, FieldCore.TILE), Math.floorDiv(cz, FieldCore.TILE))) == null
                    || !CloudField.reaches(p)) {
                continue;
            }
            if (s == null) {
                s = new Sync();
                sync.put(p.getUUID(), s);
            }
            CloudField.Snapshot snapshot = core.snapshot(level.dimension(), driver.fieldTicks(), cx, cz, jump);
            // 0.5.5: deflated and sent on the sender thread
            queue(p, snapshot, keyframes % 16 == 0);
            keyframes++;
            statKeyframes++;
            s.lastTick = game;
            s.epoch = epoch;
            s.cx = cx;
            s.cz = cz;
            sent++;
        }
    }

    /** 0.5.5: hands a keyframe to the sender thread, replacing the player's waiting one. Server thread. */
    private void queue(ServerPlayer player, CloudField.Snapshot snapshot, boolean measure) {
        UUID id = player.getUUID();
        OUTGOING.merge(id, new Outgoing(this, player, snapshot, measure), (waiting, next) -> next.after(waiting));
        SENDER.execute(() -> {
            Outgoing o = OUTGOING.remove(id);
            if (o == null) {
                return;
            }
            try {
                CloudField.send(o.player, o.snapshot);
                if (o.measure) {
                    // the size on the wire, measured on one keyframe in 16 (the lib deflates with the same filter)
                    byte[] data = o.snapshot.data();
                    int bytes = Deflate.deflate(data, 0, data.length, 1, 4).length + 96;
                    double was = o.field.bytesPerKeyframe;
                    o.field.bytesPerKeyframe = was < 0 ? bytes : was + (bytes - was) * 0.25;
                }
            } catch (RuntimeException e) {
                Stratos.LOGGER.debug("Cloud field keyframe to {}: {}", o.player.getScoreboardName(), e.toString());
            }
        });
    }

    // ------------------------------------------------------------------------------------------------ save
    private void save() {
        long t0 = System.nanoTime();
        FieldSave.Snapshot snapshot = FieldSave.collect(file, core, driver.fieldTicks(), in.skipOffset, pending,
                pendingSeen, StratosServerConfig.maxTiles.get());
        quantiseMs = (System.nanoTime() - t0) / 1e6;
        savedTiles = snapshot.keys().length;
        FieldSave.submit(snapshot);
    }

    // ------------------------------------------------------------------------------------------------ commands
    /** {@code /stratos field info}. */
    public List<String> info() {
        List<String> lines = new ArrayList<>();
        lines.add(String.format(Locale.ROOT, "Cloud field of %s: %d tiles (%d coarse), %d saved tiles waiting, %s",
                level.dimension().location(), core.size(), core.coarseCount(), pending.size(),
                driver.spinningUp() ? "spinning up" : String.format(Locale.ROOT, "%.0f s behind the clock",
                        (simTicks() - driver.fieldTicks()) / 20.0)));
        lines.add(String.format(Locale.ROOT, "  %.3f ms a tick (stepping %.3f), %d steps, %d synced players, %s KB/s each",
                tickMs, driver.tickMs, driver.steps, sync.size(),
                kbPerPlayer > 0 ? String.format(Locale.ROOT, "%.2f", kbPerPlayer) : "-"));
        lines.add(String.format(Locale.ROOT, "  last save: %d tiles copied in %.2f ms; written in %.1f ms, %.0f KB; "
                        + "terrain: %s, %d blocks known; skip offset %d s", savedTiles, quantiseMs, FieldSave.lastWriteMs,
                FieldSave.lastWriteBytes / 1024.0, in.terrain.real() ? "real" : "synthetic", in.terrain.knownBlocks(),
                in.skipOffset / 20));
        return lines;
    }

    /**
     * {@code /stratos field bench <players>}: that many far-apart fake windows. It waits until their tiles are seeded,
     * any spin-up is done and the field has caught up with its clock (at most 3 minutes), then measures 60 s.
     */
    public void bench(CommandSourceStack source, int players) {
        benchPlayers = players;
        benchBegin = level.getGameTime();
        benchEnd = -1;
        benchSource = source;
        benchSum = 0;
        benchMax = 0;
        benchTicks = 0;
    }

    private void benchTick(double ms) {
        long game = level.getGameTime();
        if (benchEnd < 0) {
            boolean ready = !driver.spinningUp() && driver.missing() == 0 && simTicks() - driver.fieldTicks() < 40;
            if ((ready && game - benchBegin >= BENCH_SETTLE) || game - benchBegin >= BENCH_WAIT) {
                benchEnd = game + BENCH_TICKS;
                benchStep0 = core.stepNanos;
                benchForce0 = core.forceNanos;
                benchTerrain0 = core.terrainNanos;
                benchMask0 = core.maskNanos;
                benchSteps0 = driver.steps;
            }
            return;
        }
        benchSum += ms;
        benchMax = Math.max(benchMax, ms);
        benchTicks++;
        if (game < benchEnd) {
            return;
        }
        long t0 = System.nanoTime();
        FieldSave.Snapshot s = FieldSave.collect(file, core, driver.fieldTicks(), in.skipOffset, pending, pendingSeen,
                StratosServerConfig.maxTiles.get());
        double q = (System.nanoTime() - t0) / 1e6;
        double perTick = Math.max(1, benchTicks) * 1e6;
        String text = String.format(Locale.ROOT, "Stratos field bench, %d fake players (measured from %.0f s after the "
                        + "start): %.3f ms a tick (max %.2f) over %d ticks: stepping %.3f, forcing %.3f (terrain %.3f, "
                        + "rain cells %.3f); %d steps; %d tiles "
                        + "(%d coarse, %d missing, %.0f s behind); a save copies %d tiles in %.2f ms on this thread",
                benchPlayers, (benchEnd - BENCH_TICKS - benchBegin) / 20.0, benchSum / Math.max(1, benchTicks), benchMax,
                benchTicks, (core.stepNanos - benchStep0) / perTick, (core.forceNanos - benchForce0) / perTick,
                (core.terrainNanos - benchTerrain0) / perTick, (core.maskNanos - benchMask0) / perTick,
                driver.steps - benchSteps0, core.size(), core.coarseCount(), driver.missing(),
                (simTicks() - driver.fieldTicks()) / 20.0, s.keys().length, q);
        Stratos.LOGGER.info(text);
        if (benchSource != null) {
            benchSource.sendSuccess(() -> Component.literal(text), false);
        }
        benchPlayers = 0;
        benchSource = null;
    }
}
