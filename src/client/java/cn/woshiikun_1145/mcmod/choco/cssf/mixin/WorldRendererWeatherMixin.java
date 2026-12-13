package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.core.MatchEnvironmentOverride;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 对局内"雪"覆盖的生物群系替换：MC 雨雪粒子按所在位置生物群系判定有无降水与雪/雨
 * （WorldRenderer.renderWeather 内唯一一次 getBiome 采样），配置为 SNOW 时把地图边界内的
 * 采样替换为雪原生物群系（强制降水且低温判雪），使任意地图（沙漠/平原）都能下雪；
 * 对局外、配置非 SNOW 或采样点在地图边界外时走原版生物群系（局外玩家零影响）。
 * 边界内判定由 MatchEnvironmentOverride.getSnowBiomeAt 承担。
 */
@Mixin(WorldRenderer.class)
public abstract class WorldRendererWeatherMixin {

    /*
    此方法用于在雨/雪粒子渲染采样处按对局配置替换为雪原生物群系
    调用方：net.minecraft.client.render.WorldRenderer.renderWeather 内部 getBiome 调用点（该方法内唯一一次）
    参数：world，pos
    返回值：替换后的生物群系 RegistryEntry（不满足覆盖条件时返回原版查询结果）
    */
    @Redirect(
            method = "renderWeather",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/World;getBiome(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/registry/entry/RegistryEntry;"
            )
    )
    private RegistryEntry<Biome> cssf$redirectWeatherBiome(World world, BlockPos pos) {
        RegistryEntry<Biome> snow = MatchEnvironmentOverride.getSnowBiomeAt(world, pos);
        return snow != null ? snow : world.getBiome(pos);
    }
}
