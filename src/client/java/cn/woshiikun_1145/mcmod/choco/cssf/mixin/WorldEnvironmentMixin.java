package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.core.MatchEnvironmentOverride;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 对局天气/时间的客户端视角覆盖（注入点为 World 上的天气渐变与时间读取方法）：
 * 对局中（HudOverlay.isInGame）且本图配置了 weatherOverride/timeOverride 时，把返回值
 * 替换为配置值，天空角度/日月星位置/光照贴图亮度（getSkyBrightness→getSkyAngle 链）/
 * 雨雪粒子量/雨声全部经由这些方法取值，一处覆盖全局生效（光影包同样跟随）。
 * World 为共用类，单机集成服的 ServerWorld 实例也会进入注入体，必须 instanceof
 * ClientWorld 过滤；未在对局或配置为 DEFAULT 时不取消（cancellable 不触发），
 * 走原版真实值，局外玩家与服务端真实天气/时间零影响。
 */
@Mixin(World.class)
public abstract class WorldEnvironmentMixin {

    /*
    此方法用于把对局内客户端的时间读取替换为地图配置的固定刻数（DAY/DUSK/NIGHT/自定义）
    调用方：net.minecraft.world.World.getTimeOfDay（虚分派自 LunarWorldView.getSkyAngle 等）
    参数：cir
    返回值：无（通过 cir.setReturnValue 注入覆盖值）
    */
    @Inject(method = "getTimeOfDay", at = @At("HEAD"), cancellable = true)
    private void cssf$overrideTimeOfDay(CallbackInfoReturnable<Long> cir) {
        // mixin 注入体在 World 子类上执行（单机集成服 ServerWorld 亦然），仅客户端世界实例生效
        if (!((Object) this instanceof ClientWorld)) return;
        long ticks = MatchEnvironmentOverride.getActiveTimeTicks();
        if (ticks >= 0) {
            cir.setReturnValue(ticks);
        }
    }

    /*
    此方法用于把对局内客户端的雨量渐变替换为天气配置值（晴=0，雨/雪/雷暴=1）
    调用方：net.minecraft.world.World.getRainGradient（天空颜色/雨雪渲染/雨声等取值点）
    参数：delta，cir
    返回值：无（通过 cir.setReturnValue 注入覆盖值）
    */
    @Inject(method = "getRainGradient", at = @At("HEAD"), cancellable = true)
    private void cssf$overrideRainGradient(float delta, CallbackInfoReturnable<Float> cir) {
        if (!((Object) this instanceof ClientWorld)) return;
        int weather = MatchEnvironmentOverride.getActiveWeather();
        if (weather == MatchEnvironmentOverride.WEATHER_DEFAULT) return;
        cir.setReturnValue(weather == MatchEnvironmentOverride.WEATHER_CLEAR ? 0.0f : 1.0f);
    }

    /*
    此方法用于把对局内客户端的雷暴渐变替换为天气配置值（雷暴=1×雨量，其余=0；仅氛围不刷真实闪电）
    调用方：net.minecraft.world.World.getThunderGradient（天色变暗等取值点）
    参数：delta，cir
    返回值：无（通过 cir.setReturnValue 注入覆盖值）
    */
    @Inject(method = "getThunderGradient", at = @At("HEAD"), cancellable = true)
    private void cssf$overrideThunderGradient(float delta, CallbackInfoReturnable<Float> cir) {
        if (!((Object) this instanceof ClientWorld)) return;
        int weather = MatchEnvironmentOverride.getActiveWeather();
        if (weather == MatchEnvironmentOverride.WEATHER_DEFAULT) return;
        // 与原实现语义一致：雷暴渐变乘以雨量渐变（此处雨量取覆盖后值）
        float rain = weather == MatchEnvironmentOverride.WEATHER_CLEAR ? 0.0f : 1.0f;
        cir.setReturnValue((weather == MatchEnvironmentOverride.WEATHER_THUNDER ? 1.0f : 0.0f) * rain);
    }
}
