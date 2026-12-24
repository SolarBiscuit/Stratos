package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.world.CanopyBlocks;
import com.solarbiscuit.atmosphera.lib.world.ColumnField;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * How open the place of the camera is to the weather (SR-9), 0 in a closed house or a cave to 1 under the sky, under trees and
 * in ruins: the share of a storm's haze that comes in. Worked out 4 times a second and eased over a second. 0.8.0: out of
 * {@link SandstormPass}, for the snow's haze as well; each pass keeps one of its own. Render thread only.
 */
final class Shelter {
    private static final float SECONDS = 1f;
    private static final int OPEN_REACH = 6;
    private static final int[] DIR_X = {1, 1, 0, -1, -1, -1, 0, 1};
    private static final int[] DIR_Z = {0, 1, 1, 1, 0, -1, -1, -1};

    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private float open = 1f;
    private float target = 1f;
    private float age = Float.MAX_VALUE;

    void reset() {
        open = 1f;
        target = 1f;
        age = Float.MAX_VALUE;
    }

    /** Brings the value up to date for a frame and returns it. */
    float step(ClientLevel level, Vec3 camera, float dt) {
        age += dt;
        if (age >= 0.25f) {
            boolean first = age > 1e6f;
            age = 0f;
            target = openness(level, camera);
            if (first) {
                open = target;
            }
        }
        open = AtmosMath.approach(open, target, dt, SECONDS);
        return open;
    }

    private float openness(ClientLevel level, Vec3 camera) {
        int x = Mth.floor(camera.x);
        int y = Mth.floor(camera.y);
        int z = Mth.floor(camera.z);
        if (!ColumnField.ready() || skyAbove(x, z, camera.y, true)) {
            return 1f;
        }
        int directions = 0;
        for (int d = 0; d < 8; d++) {
            for (int i = 1; i <= OPEN_REACH; i++) {
                int bx = x + DIR_X[d] * i;
                int bz = z + DIR_Z[d] * i;
                BlockState state = level.getBlockState(pos.set(bx, y, bz));
                if (state.blocksMotion() && !state.is(BlockTags.LEAVES) && CanopyBlocks.of(state) != CanopyBlocks.FENCE) {
                    break;
                }
                if (skyAbove(bx, bz, camera.y, false)) {
                    directions++;
                    break;
                }
            }
        }
        return SandMotion.openness(directions, level.getBrightness(LightLayer.SKY, pos.set(x, y, z)));
    }

    /** Whether nothing but leaves and fences is above a height in a column; {@code unknown} for a column not scanned yet. */
    private static boolean skyAbove(int x, int z, double y, boolean unknown) {
        return ColumnField.rainRaw(x, z) == 0 ? unknown : ColumnField.windTop(x, z) <= y;
    }
}
