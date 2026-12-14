package com.solarbiscuit.atmosphera.stratos.mixin;

import com.solarbiscuit.atmosphera.stratos.client.RainRenderer;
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
 * While Stratos draws the rain, vanilla's {@code renderSnowAndRain} draws none:
 * <ul>
 *   <li>0.5.4: the whole method is skipped while Stratos owns every kind of precipitation vanilla would draw here
 *   ({@link RainRenderer#ownsAllPrecipitation}: no snow column near, no weather of the dimension's own, not below sea
 *   level with Hybrid Aquatic). Priority 1100: hooks at the head of the method from mods of the default priority
 *   (Gale's rain tilt, Hybrid Aquatic's marine snow) run first.</li>
 *   <li>Otherwise (snow near) only its rain columns are left out: the precipitation it reads for each column comes back
 *   as none where it would be rain, and snow columns are drawn as before.</li>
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
        return precipitation == Biome.Precipitation.RAIN && RainRenderer.replacesVanilla()
                ? Biome.Precipitation.NONE : precipitation;
    }
}
