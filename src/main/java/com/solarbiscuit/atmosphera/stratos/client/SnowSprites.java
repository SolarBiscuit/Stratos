package com.solarbiscuit.atmosphera.stratos.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.NativeMemory;
import com.solarbiscuit.atmosphera.lib.gpu.Textures;
import com.solarbiscuit.atmosphera.lib.gpu.Uploads;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL30C;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * The flakes of the Pixel style (0.8.0): eight shapes of 16x16 pixels, cut from the resource pack's {@code snow.png} so that a
 * snow pack changes this snow as well. A flake is a group of touching pixels. A pack whose snow has too few of them (or none
 * small enough) gets the built-in shapes. Made when the style is first drawn; render thread only.
 */
final class SnowSprites {
    static final int COUNT = 8;
    static final int SIZE = 16;
    private static final ResourceLocation SNOW = new ResourceLocation("textures/environment/snow.png");
    /** Fewer different flakes than this look like a pattern. */
    private static final int ENOUGH = 3;
    private static final String[][] BUILT_IN = {
            {"##", "##"}, {".#.", "###", ".#."}, {"#.#", ".#.", "#.#"}, {".##", "###", "##."},
            {"..#..", ".###.", "#####", ".###.", "..#.."}, {"#.#.#", ".###.", "#####", ".###.", "#.#.#"},
            {"#..#", ".##.", ".##.", "#..#"}, {".##.", "####", "####", ".##."}};
    private static int texture;

    private SnowSprites() {
    }

    static int texture() {
        if (texture == 0) {
            byte[] cells = fromPack();
            ByteBuffer pixels = NativeMemory.calloc(cells.length);
            try {
                pixels.put(cells).flip();
                texture = Textures.create2D("Stratos snow sprites", COUNT * SIZE, SIZE, GL30C.GL_R8, GL11C.GL_RED,
                        GL11C.GL_UNSIGNED_BYTE, GL11C.GL_NEAREST, GL12C.GL_CLAMP_TO_EDGE);
                Uploads.begin(1);
                try {
                    Textures.with2D(15, texture, () -> GlCalls.texSubImage2D(GL11C.GL_TEXTURE_2D, 0, 0, 0,
                            COUNT * SIZE, SIZE, GL11C.GL_RED, GL11C.GL_UNSIGNED_BYTE, pixels));
                } finally {
                    Uploads.end();
                }
            } finally {
                NativeMemory.free(pixels);
            }
        }
        return texture;
    }

    static void release() {
        if (texture != 0) {
            GpuResources.deleteTexture(texture);
            texture = 0;
        }
    }

    private static byte[] fromPack() {
        try (InputStream in = Minecraft.getInstance().getResourceManager().open(SNOW); NativeImage image = NativeImage.read(in)) {
            boolean[] solid = new boolean[image.getWidth() * image.getHeight()];
            for (int i = 0; i < solid.length; i++) {
                solid[i] = (image.getPixelRGBA(i % image.getWidth(), i / image.getWidth()) >>> 24) > 100;
            }
            return cut(solid, image.getWidth(), image.getHeight());
        } catch (java.io.IOException | RuntimeException e) {
            Stratos.LOGGER.warn("Stratos snow: the pack's snow.png could not be read ({}); built-in flakes are used", e.toString());
            return cut(new boolean[0], 0, 0);
        }
    }

    /** Eight cells side by side, 255 where a flake is. Pure, so that the unit tests can run it. */
    static byte[] cut(boolean[] solid, int width, int height) {
        List<int[]> flakes = flakes(solid.clone(), width, height);
        byte[] out = new byte[COUNT * SIZE * SIZE];
        boolean builtIn = flakes.size() < ENOUGH;
        for (int cell = 0; cell < COUNT; cell++) {
            if (builtIn) {
                String[] rows = BUILT_IN[cell];
                int[] shape = new int[2 * rows.length * rows[0].length()];
                int n = 0;
                for (int y = 0; y < rows.length; y++) {
                    for (int x = 0; x < rows[y].length(); x++) {
                        if (rows[y].charAt(x) == '#') {
                            shape[n++] = x;
                            shape[n++] = y;
                        }
                    }
                }
                place(java.util.Arrays.copyOf(shape, n), cell, out);
            } else {
                // Spread over what was found, so that not all come from the top of the picture.
                place(flakes.get(cell * flakes.size() / COUNT), cell, out);
            }
        }
        return out;
    }

    /** Groups of at least two touching pixels that fit a cell, as x, y pairs from their own corner. */
    private static List<int[]> flakes(boolean[] left, int width, int height) {
        List<int[]> out = new ArrayList<>();
        int[] stack = new int[left.length];
        for (int start = 0; start < left.length; start++) {
            if (!left[start]) {
                continue;
            }
            int n = 0;
            int done = 0;
            left[start] = false;
            stack[n++] = start;
            int minX = width, minY = height, maxX = 0, maxY = 0;
            while (done < n) {
                int at = stack[done++];
                int x = at % width;
                int y = at / width;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                for (int i = 0; i < 9; i++) {
                    int nx = x + i % 3 - 1;
                    int ny = y + i / 3 - 1;
                    if (nx >= 0 && ny >= 0 && nx < width && ny < height && left[ny * width + nx]) {
                        left[ny * width + nx] = false;
                        stack[n++] = ny * width + nx;
                    }
                }
            }
            if (n >= 2 && maxX - minX < SIZE && maxY - minY < SIZE) {
                int[] shape = new int[2 * n];
                for (int i = 0; i < n; i++) {
                    shape[2 * i] = stack[i] % width - minX;
                    shape[2 * i + 1] = stack[i] / width - minY;
                }
                out.add(shape);
            }
        }
        return out;
    }

    /** Draws a shape into its cell, as many whole times larger as fit, in the middle. */
    private static void place(int[] shape, int cell, byte[] out) {
        int w = 1;
        int h = 1;
        for (int i = 0; i < shape.length; i += 2) {
            w = Math.max(w, shape[i] + 1);
            h = Math.max(h, shape[i + 1] + 1);
        }
        int scale = SIZE / Math.max(w, h);
        int left = (SIZE - w * scale) / 2;
        int top = (SIZE - h * scale) / 2;
        for (int i = 0; i < shape.length; i += 2) {
            for (int p = 0; p < scale * scale; p++) {
                int x = left + shape[i] * scale + p % scale;
                int y = top + shape[i + 1] * scale + p / scale;
                out[y * COUNT * SIZE + cell * SIZE + x] = (byte) 255;
            }
        }
    }
}
