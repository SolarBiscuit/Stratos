package com.solarbiscuit.atmosphera.stratos.field;

import com.solarbiscuit.atmosphera.lib.net.Deflate;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * {@code data/stratos_field.dat}, one per dimension (Stratos 0.5.0; {@code STRATOS-SYNOPTIC-FIELD.md}
 * "FieldSaveData"). Not a vanilla {@code SavedData}: in 1.20.1 those are written on the server thread, and deflating
 * 300-400 tiles there takes 14-29 ms (P0), and even quantising them took 5.4-5.7 ms in the 0.5.0 bench. At a save
 * point the server thread only copies the tiles' 5 prognostic channels (q c h s a; u, v, d are recomputed from the pure
 * forcing on load); one writer thread quantises them to 8 bits, deflates them and replaces the file atomically. A newer save waiting for the writer replaces the queued one.
 * <p>
 * Format 1: magic {@code STFD}, format, cell size, field ticks, skip offset, the six drift integrals, the tile count,
 * then per tile its key, last-seen tick and deflated bytes (5 planes of 256, sub filter within each row).
 */
final class FieldSave {
    static final int MAGIC = 0x53544644; // "STFD"
    static final int FORMAT = 1;
    static final int RAW = FieldCore.NPROG * FieldCore.CELLS;

    /**
     * What the server thread hands the writer: header values, the active tiles' floats copied as they are ({@code live},
     * RAW floats per tile, for the tiles whose {@code raw} entry is null) and the saved tiles not active yet
     * ({@code raw}).
     */
    record Snapshot(Path file, long fieldTicks, long skipOffset, double[] drift, long[] keys, long[] seen,
                    byte[][] raw, float[] live) {
    }

    /** What a load returns: header values and the raw tiles by key. */
    record Loaded(long fieldTicks, long skipOffset, double[] drift, Long2ObjectOpenHashMap<byte[]> tiles,
                  Long2LongOpenHashMap seen) {
    }

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Stratos field writer");
        t.setDaemon(true);
        return t;
    });
    private static final Map<Path, Snapshot> QUEUED = new ConcurrentHashMap<>();
    /** Last write time (ms) and bytes, for {@code /stratos field info}. */
    static volatile double lastWriteMs;
    static volatile int lastWriteBytes;
    /** The copy buffer of the last finished write, for the next save. */
    private static final java.util.concurrent.atomic.AtomicReference<float[]> SPARE =
            new java.util.concurrent.atomic.AtomicReference<>();

    private FieldSave() {
    }

    // ------------------------------------------------------------------------------------------------ quantise
    /** RAW floats (5 planes of 256) from {@code src} at {@code off} to 8 bits. Writer thread. */
    static void quantise(float[] src, int off, byte[] out) {
        for (int k = 0; k < RAW; k++) {
            float v = src[off + k];
            out[k] = (byte) (int) ((v < 0 ? 0 : (v > 1 ? 1 : v)) * 255f + 0.5f);
        }
    }

    static void dequantise(byte[] raw, float[][] cur) {
        int k = 0;
        for (int c = 0; c < FieldCore.NPROG; c++) {
            float[] dst = cur[c];
            for (int i = 0; i < FieldCore.CELLS; i++) {
                dst[i] = (raw[k++] & 0xFF) / 255f;
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ write
    /** Queues a save; the writer thread deflates and writes it. Server thread. */
    static void submit(Snapshot snapshot) {
        if (QUEUED.put(snapshot.file(), snapshot) == null) {
            WRITER.execute(() -> {
                Snapshot s = QUEUED.remove(snapshot.file());
                if (s != null) {
                    write(s);
                }
            });
        }
    }

    private static void write(Snapshot s) {
        long t0 = System.nanoTime();
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 * 1024);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(MAGIC);
            out.writeInt(FORMAT);
            out.writeInt((int) FieldCore.CS);
            out.writeLong(s.fieldTicks());
            out.writeLong(s.skipOffset());
            for (int i = 0; i < 6; i++) {
                out.writeDouble(s.drift()[i]);
            }
            out.writeInt(s.keys().length);
            byte[] scratch = new byte[RAW];
            for (int i = 0; i < s.keys().length; i++) {
                byte[] raw = s.raw()[i];
                if (raw == null) {
                    quantise(s.live(), i * RAW, scratch);
                    raw = scratch;
                }
                byte[] packed = Deflate.deflate(raw, 0, RAW, 1, 1);
                out.writeLong(s.keys()[i]);
                out.writeLong(s.seen()[i]);
                out.writeInt(packed.length);
                out.write(packed);
            }
            out.flush();
            Files.createDirectories(s.file().getParent());
            Path tmp = s.file().resolveSibling(s.file().getFileName() + ".tmp");
            Files.write(tmp, bytes.toByteArray());
            try {
                Files.move(tmp, s.file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, s.file(), StandardCopyOption.REPLACE_EXISTING);
            }
            lastWriteBytes = bytes.size();
        } catch (IOException | RuntimeException e) {
            Stratos.LOGGER.warn("Could not save the cloud field to {} (the old file is kept): {}", s.file(), e.toString());
        } finally {
            lastWriteMs = (System.nanoTime() - t0) / 1e6;
            SPARE.set(s.live());
        }
    }

    /** Waits for queued writes (server stop), at most 5 s. */
    static void flush() {
        try {
            WRITER.submit(() -> { }).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            Stratos.LOGGER.warn("The cloud field writer did not finish within 5 s: {}", e.toString());
        }
    }

    // ------------------------------------------------------------------------------------------------ read
    /** Reads a saved field, or null when there is none or it is unreadable (logged; the field is then re-seeded). */
    static Loaded read(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (InputStream raw = Files.newInputStream(file); DataInputStream in = new DataInputStream(raw)) {
            if (in.readInt() != MAGIC) {
                throw new IOException("not a Stratos field file");
            }
            int format = in.readInt();
            if (format != FORMAT) {
                throw new IOException("format " + format + ", this Stratos reads " + FORMAT);
            }
            int cell = in.readInt();
            if (cell != (int) FieldCore.CS) {
                throw new IOException("cell size " + cell);
            }
            long ticks = in.readLong();
            long skip = in.readLong();
            double[] drift = new double[6];
            for (int i = 0; i < 6; i++) {
                drift[i] = in.readDouble();
                if (!Double.isFinite(drift[i])) {
                    throw new IOException("drift not finite");
                }
            }
            int n = in.readInt();
            if (n < 0 || n > 65536) {
                throw new IOException("tile count " + n);
            }
            Long2ObjectOpenHashMap<byte[]> tiles = new Long2ObjectOpenHashMap<>(n);
            Long2LongOpenHashMap seen = new Long2LongOpenHashMap(n);
            for (int i = 0; i < n; i++) {
                long key = in.readLong();
                long last = in.readLong();
                int len = in.readInt();
                if (len < 0 || len > RAW * 2 + 1024) {
                    throw new IOException("tile length " + len);
                }
                byte[] packed = in.readNBytes(len);
                if (packed.length != len) {
                    throw new IOException("truncated");
                }
                tiles.put(key, Deflate.inflate(packed, RAW, 1));
                seen.put(key, last);
            }
            return new Loaded(ticks, skip, drift, tiles, seen);
        } catch (Exception e) {
            Stratos.LOGGER.warn("Could not read the saved cloud field {} ({}); it starts fresh.", file, e.toString());
            return null;
        }
    }

    /** Collects what the writer needs: every active tile, then saved tiles not yet active, newest first, capped. */
    static Snapshot collect(Path file, FieldCore core, long fieldTicks, long skipOffset,
                            Long2ObjectOpenHashMap<byte[]> pending, Long2LongOpenHashMap pendingSeen, int cap) {
        List<FieldTile> active = new ArrayList<>(core.size());
        for (FieldTile tile : core.tiles()) {
            active.add(tile);
        }
        int extra = Math.max(0, Math.min(pending.size(), cap - active.size()));
        int liveCount = Math.min(active.size(), cap);
        int n = liveCount + extra;
        long[] keys = new long[n];
        long[] seen = new long[n];
        byte[][] raw = new byte[n][];
        // the server thread only copies (about 1 ms for 432 tiles); the writer quantises and deflates
        // a buffer the writer has finished with is reused (2 MB for 432 tiles)
        float[] live = SPARE.getAndSet(null);
        if (live == null || live.length < liveCount * RAW) {
            live = new float[liveCount * RAW];
        }
        int k = 0;
        for (FieldTile tile : active) {
            if (k >= liveCount) {
                break;
            }
            for (int c = 0; c < FieldCore.NPROG; c++) {
                System.arraycopy(tile.cur[c], 0, live, k * RAW + c * FieldCore.CELLS, FieldCore.CELLS);
            }
            keys[k] = tile.key;
            seen[k] = tile.lastSeen;
            k++;
        }
        if (extra > 0) {
            long[] pk = pending.keySet().toLongArray();
            // newest first by last-seen tick, then by key (0.5.5: one sort of the keys themselves; was a sort by key,
            // then a stable sort of boxed copies by last-seen tick, which gives the same order)
            it.unimi.dsi.fastutil.longs.LongArrays.quickSort(pk, (long a, long b) -> {
                int c = Long.compare(pendingSeen.get(b), pendingSeen.get(a));
                return c != 0 ? c : Long.compare(a, b);
            });
            for (int i = 0; i < pk.length && k < n; i++) {
                long key = pk[i];
                if (core.tile(key) != null) {
                    continue;
                }
                keys[k] = key;
                seen[k] = pendingSeen.get(key);
                raw[k] = pending.get(key);
                k++;
            }
        }
        if (k < n) {
            keys = java.util.Arrays.copyOf(keys, k);
            seen = java.util.Arrays.copyOf(seen, k);
            raw = java.util.Arrays.copyOf(raw, k);
        }
        double[] drift = {core.driftX, core.driftZ, core.highX, core.highZ, core.evoX, core.evoZ};
        return new Snapshot(file, fieldTicks, skipOffset, drift, keys, seen, raw, live);
    }
}
