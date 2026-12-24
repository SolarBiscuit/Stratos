package com.solarbiscuit.atmosphera.stratos.client;

import java.util.Arrays;

/**
 * The bookkeeping of {@link PrecipitationMap} (0.7.0): 64x64 texels of 4x4 blocks in a window that follows the camera.
 * A texel keeps its slot while it stays inside the window (slot = texel coordinate modulo 64), so a step of the camera only
 * empties and re-reads the row or column that came in. Plain Java, no game classes: the unit tests run it as it is.
 */
public final class PrecipitationGrid {
    /** Texels a side. */
    public static final int N = 64;
    /** Blocks a texel covers in x and z (the biome grid's own step). */
    public static final int TEXEL = 4;

    public static final byte UNKNOWN = 0;
    public static final byte NONE = 1;
    public static final byte RAIN = 2;
    public static final byte SNOW = 3;
    public static final byte SAND = 4;
    public static final byte RED_SAND = 5;
    public static final byte DUST = 6;

    /**
     * 0.8.0: the snow line of a column, where rain turns to snow, in steps of 2 blocks above the world's floor. The two
     * ends stand for columns without one: snow at every height, and rain at every height.
     */
    public static final int LINE_STEP = 2;
    public static final int ALWAYS_SNOW = 0;
    public static final int NEVER_SNOW = 255;

    private static final int MASK = N - 1;
    /** Slot offsets from the center, nearest first: (dz + N/2) * N + (dx + N/2). */
    private static final int[] SPIRAL = spiral();

    private final byte[] kinds = new byte[N * N];
    /** 0.8.0: the snow lines, and the light of lamps near the ground (0 to 15). */
    private final byte[] lines = new byte[N * N];
    private final byte[] lights = new byte[N * N];
    private final int[] queue = new int[N * N];
    private final boolean[] queued = new boolean[N * N];
    private int head;
    private int waiting;
    private int centerX;
    private int centerZ;
    private boolean placed;
    /** One bit per row of {@link #kinds} that changed since {@link #takeDirtyRows}. */
    private long dirtyRows;
    private int storms;
    private int sands;

    /** Floor division of a block coordinate to a texel coordinate. */
    public static int texel(double block) {
        return (int) Math.floor(block / TEXEL);
    }

    public static boolean isStorm(byte kind) {
        return kind >= SAND;
    }

    private static boolean isSand(byte kind) {
        return kind == SAND || kind == RED_SAND;
    }

    /** Empties everything; the next {@link #moveTo} places the window anew. */
    public void clear() {
        Arrays.fill(kinds, UNKNOWN);
        Arrays.fill(lines, (byte) 0);
        Arrays.fill(lights, (byte) 0);
        Arrays.fill(queued, false);
        head = 0;
        waiting = 0;
        storms = 0;
        sands = 0;
        placed = false;
        dirtyRows = -1L;
    }

    /** Centers the window on a texel. Texels that come in are unknown and queued for a reading. */
    public void moveTo(int tx, int tz) {
        if (placed && tx == centerX && tz == centerZ) {
            return;
        }
        long dx = (long) tx - centerX;
        long dz = (long) tz - centerZ;
        if (!placed || Math.abs(dx) >= N || Math.abs(dz) >= N) {
            clear();
            placed = true;
            centerX = tx;
            centerZ = tz;
            enqueueAll();
            return;
        }
        int half = N / 2;
        int oldX = centerX;
        int oldZ = centerZ;
        centerX = tx;
        centerZ = tz;
        for (int x = dx > 0 ? oldX + half : tx - half, n = (int) Math.abs(dx); n > 0; n--, x++) {
            for (int z = tz - half; z < tz + half; z++) {
                forget(slot(x, z));
            }
        }
        for (int z = dz > 0 ? oldZ + half : tz - half, n = (int) Math.abs(dz); n > 0; n--, z++) {
            for (int x = tx - half; x < tx + half; x++) {
                forget(slot(x, z));
            }
        }
    }

    private void forget(int slot) {
        set(slot, UNKNOWN);
        enqueue(slot);
    }

    /** Queues every texel for a new reading, nearest first; what is known stays until then. */
    public void enqueueAll() {
        int half = N / 2;
        for (int packed : SPIRAL) {
            enqueue(slot(centerX + (packed & MASK) - half, centerZ + (packed >> 6) - half));
        }
    }

    /** Queues one texel by its coordinates, if it is inside the window. */
    public void enqueue(int tx, int tz) {
        if (contains(tx, tz)) {
            enqueue(slot(tx, tz));
        }
    }

    private void enqueue(int slot) {
        if (!queued[slot]) {
            queued[slot] = true;
            queue[(head + waiting) & (N * N - 1)] = slot;
            waiting++;
        }
    }

    /** The next queued slot, or -1. */
    public int poll() {
        if (waiting == 0) {
            return -1;
        }
        int slot = queue[head];
        head = (head + 1) & (N * N - 1);
        waiting--;
        queued[slot] = false;
        return slot;
    }

    public int waiting() {
        return waiting;
    }

    public boolean contains(int tx, int tz) {
        int half = N / 2;
        return placed && tx >= centerX - half && tx < centerX + half && tz >= centerZ - half && tz < centerZ + half;
    }

    public static int slot(int tx, int tz) {
        return (tz & MASK) * N + (tx & MASK);
    }

    /** The texel coordinate x a slot holds now. */
    public int texelX(int slot) {
        int low = centerX - N / 2;
        return low + (((slot & MASK) - low) & MASK);
    }

    /** The texel coordinate z a slot holds now. */
    public int texelZ(int slot) {
        int low = centerZ - N / 2;
        return low + (((slot >> 6) - low) & MASK);
    }

    /** A column without a snow line of its own: snow or rain at every height. */
    public void set(int slot, byte kind) {
        set(slot, kind, kind == SNOW ? ALWAYS_SNOW : NEVER_SNOW, 0);
    }

    /** 0.8.0: {@code line} from {@link #lineOf}, {@code light} 0 to 15. */
    public void set(int slot, byte kind, int line, int light) {
        byte before = kinds[slot];
        if (before != kind) {
            kinds[slot] = kind;
            dirtyRows |= 1L << (slot >> 6);
            storms += (isStorm(kind) ? 1 : 0) - (isStorm(before) ? 1 : 0);
            sands += (isSand(kind) ? 1 : 0) - (isSand(before) ? 1 : 0);
        }
        if (lines[slot] != (byte) line || lights[slot] != (byte) light) {
            lines[slot] = (byte) line;
            lights[slot] = (byte) light;
            dirtyRows |= 1L << (slot >> 6);
        }
    }

    /** The step of a height for {@link #set}: never one of the two ends, which mean "at every height". */
    public static int lineOf(double y, int floor) {
        return Math.max(ALWAYS_SNOW + 1, Math.min(NEVER_SNOW - 1, (int) Math.round((y - floor) / LINE_STEP)));
    }

    /**
     * The snow line of a column: the lowest height at which it snows, to a step. {@code snows} answers for one height and
     * must be cold above every height at which it is cold, as vanilla's temperature is. At most 2 + 8 questions.
     */
    public static int findLine(java.util.function.IntPredicate snows, int low, int high, int floor) {
        if (snows.test(low)) {
            return ALWAYS_SNOW;
        }
        if (!snows.test(high)) {
            return NEVER_SNOW;
        }
        while (high - low > LINE_STEP) {
            int middle = Math.floorDiv(low + high, 2);
            if (snows.test(middle)) {
                high = middle;
            } else {
                low = middle;
            }
        }
        return lineOf(high, floor);
    }

    /**
     * 0.8.0: whether snow ({@code snow}) or rain falls within {@code reach} blocks (a square), at a height between
     * {@code low} and {@code high}. Columns not read yet count when {@code orUnknown}.
     */
    public boolean fallsWithin(double x, double z, double reach, boolean snow, double low, double high, int floor,
                               boolean orUnknown) {
        int from = lineOf(low, floor);
        int to = lineOf(high, floor);
        int x1 = texel(x + reach);
        int z1 = texel(z + reach);
        for (int tz = texel(z - reach); tz <= z1; tz++) {
            for (int tx = texel(x - reach); tx <= x1; tx++) {
                byte k = at(tx, tz);
                if (k == UNKNOWN) {
                    if (orUnknown) {
                        return true;
                    }
                } else if (k == RAIN || k == SNOW) {
                    int line = lines[slot(tx, tz)] & 255;
                    if (snow ? line <= to : line > from) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 0.8.0: how much of what falls at a texel is snow at a height, 0 to 1 over the 4-block sleet band. 0 where nothing falls. */
    public float snowShare(int tx, int tz, double y, int floor) {
        byte k = at(tx, tz);
        if (k != RAIN && k != SNOW) {
            return 0f;
        }
        return share(lines[slot(tx, tz)] & 255, y, floor);
    }

    /** The same as {@code stratos_snowShare} in the shaders. */
    public static float share(int line, double y, int floor) {
        if (line == ALWAYS_SNOW) {
            return 1f;
        }
        if (line == NEVER_SNOW) {
            return 0f;
        }
        return (float) Math.max(0.0, Math.min(1.0, (y - (floor + line * LINE_STEP) + 2.0) * 0.25));
    }

    public byte get(int slot) {
        return kinds[slot];
    }

    /** What falls at a texel, {@link #UNKNOWN} outside the window. */
    public byte at(int tx, int tz) {
        return contains(tx, tz) ? kinds[slot(tx, tz)] : UNKNOWN;
    }

    /** Whether any texel within {@code reach} blocks of a position (a square) holds {@code kind}, or {@code orUnknown}. */
    public boolean within(double x, double z, double reach, byte kind, boolean orUnknown) {
        int x1 = texel(x + reach);
        int z1 = texel(z + reach);
        for (int tz = texel(z - reach); tz <= z1; tz++) {
            for (int tx = texel(x - reach); tx <= x1; tx++) {
                byte k = at(tx, tz);
                if (k == kind || orUnknown && k == UNKNOWN) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether sand or dust blows anywhere in the window. */
    public boolean anyStorm() {
        return storms > 0;
    }

    /** Whether sand, not only dust, blows anywhere in the window (0.7.3). */
    public boolean anySand() {
        return sands > 0;
    }

    /** The rows changed since the last call, one bit each. */
    public long takeDirtyRows() {
        long rows = dirtyRows;
        dirtyRows = 0L;
        return rows;
    }

    /** 0.8.0: rows for the texture, 4 bytes a texel: kind, snow line, lamp light, 0. */
    public void write(java.nio.ByteBuffer out, int firstRow, int rows) {
        for (int slot = firstRow * N, end = slot + rows * N; slot < end; slot++) {
            out.put(kinds[slot]).put(lines[slot]).put(lights[slot]).put((byte) 0);
        }
    }

    public int centerX() {
        return centerX;
    }

    public int centerZ() {
        return centerZ;
    }

    private static int[] spiral() {
        Integer[] order = new Integer[N * N];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        int half = N / 2;
        Arrays.sort(order, java.util.Comparator.comparingInt(i -> {
            int dx = (i & MASK) - half;
            int dz = (i >> 6) - half;
            return dx * dx + dz * dz;
        }));
        int[] out = new int[order.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = order[i];
        }
        return out;
    }
}
