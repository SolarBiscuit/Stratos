package com.solarbiscuit.atmosphera.stratos.mixin;

import com.solarbiscuit.atmosphera.stratos.client.RainRenderer;
import com.solarbiscuit.atmosphera.stratos.client.SnowPass;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * While Stratos draws the rain and (0.8.0) the snow, vanilla's {@code renderSnowAndRain} draws none:
 * <ul>
 *   <li>0.5.4: the whole method is skipped while Stratos owns every kind of precipitation vanilla would draw here
 *   ({@link RainRenderer#ownsAllPrecipitation}: no column near that Stratos leaves to vanilla, no weather of the dimension's
 *   own, not below sea level with Hybrid Aquatic). Priority 1100: hooks at the head of the method from mods of the default
 *   priority (Gale's rain tilt, Hybrid Aquatic's marine snow) run first.</li>
 *   <li>Otherwise only the columns Stratos draws are left out: the precipitation vanilla reads for each column comes back
 *   as none where it would be rain or snow that Stratos draws; the other columns are drawn as before.</li>
 * </ul>
 * Everything outside this method stays vanilla's (splash particles and the rain sound come from {@code tickRain}).
 * Optional ({@code require = 0}): if another mod replaces the method, vanilla's rain stays and Stratos's draws over it.
 */
@Mixin(value = LevelRenderer.class, priority = 1100)
public abstract class LevelRendererPrecipitationMixin {
    @Inject(method = "renderSnowAndRain", at = @At("HEAD"), cancellable = true, require = 0)
    private void stratos$skipWeather(LightTexture lightTexture, float partialTick, double camX, double camY, double camZ,
                                     CallbackInfo ci) {
        if (RainRenderer.ownsAllPrecipitation()) {
            ci.cancel();
        }
    }

    @Redirect(method = "renderSnowAndRain", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/biome/Biome;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"),
            require = 0)
    private Biome.Precipitation stratos$skipRain(Biome biome, BlockPos pos) {
        Biome.Precipitation precipitation = biome.getPrecipitationAt(pos);
        // No switch: its helper class would land in the mixin package, where no class may be loaded.
        boolean drawn = precipitation == Biome.Precipitation.RAIN && RainRenderer.replacesVanilla()
                || precipitation == Biome.Precipitation.SNOW && SnowPass.replacesVanilla();
        return drawn ? Biome.Precipitation.NONE : precipitation;
    }
}
