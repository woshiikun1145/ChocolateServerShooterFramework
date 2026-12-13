package cn.woshiikun_1145.mcmod.choco.cssf.client.core;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.hud.HudOverlay;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;

/**
 * 对局环境覆盖判定（天气/时间的客户端视角覆盖）：
 * 生效值由服务端统一决策并随 HUD extraJson（weather/time 键）每秒下发——天气=开局天气投票的
 * 会话覆盖（MatchSession.weatherOverride）回退地图配置；时间=地图配置刻数。本类按
 * "本客户端玩家在对局中"（HudOverlay.isInGame）实时读取 HUD 缓存并转换为覆盖语义，
 * 供 ClientWorldEnvironmentMixin（时间/天气渐变覆盖）与 WorldRendererWeatherMixin（雪的
 * 生物群系替换）调用。未在对局或值为 DEFAULT 时不覆盖（走原版真实值），保证局外玩家与
 * 服务端真实天气/时间零影响；雪覆盖范围仍按地图配置的边界判定（ConfigDataCache）。
 */
public final class MatchEnvironmentOverride {
    // 天气覆盖语义常量（MapConfig 天气字符串的归一化结果）
    /** 跟随真实天气（不覆盖） */
    public static final int WEATHER_DEFAULT = 0;
    /** 晴（真实下雨时对局内强制天晴） */
    public static final int WEATHER_CLEAR = 1;
    /** 雨 */
    public static final int WEATHER_RAIN = 2;
    /** 雷暴（仅天色变暗+雨声，不刷真实闪电实体，防点燃地图建筑） */
    public static final int WEATHER_THUNDER = 3;
    /** 雪（地图边界内把雨渲染采样的生物群系替换为雪原，沙漠/平原也可下雪） */
    public static final int WEATHER_SNOW = 4;

    // 雪覆盖使用的生物群系 ID（低温且 HAS Precipitation，getPrecipitation 返回 SNOW）
    private static final Identifier SNOW_BIOME_ID = Identifier.ofVanilla("snowy_plains");

    // 地图配置查询缓存：HUD 地图名变化才重查（getRainGradient 每帧多次调用，避免 stream 线性查找）
    private static volatile String cachedMapId = null;
    private static volatile MapConfig cachedMap = null;
    // 雪原生物群系 RegistryEntry 缓存（注册表运行时冻结，取到后复用；world 未加载/注册表缺失时保持 null）
    private static volatile RegistryEntry<Biome> cachedSnowBiome = null;

    // 工具类禁止实例化
    private MatchEnvironmentOverride() {}

    /*
    此方法用于返回当前对局生效的天气覆盖语义（供 ClientWorldEnvironmentMixin 覆盖 getRainGradient/getThunderGradient）
    调用方：cn.woshiikun_1145.mcmod.choco.cssf.mixin.ClientWorldEnvironmentMixin 的 overrideRain/overrideThunder 方法
    参数：无
    返回值：WEATHER_DEFAULT/CLEAR/RAIN/THUNDER/SNOW 之一；不在对局或 HUD 未下发覆盖时恒为 WEATHER_DEFAULT
    */
    public static int getActiveWeather() {
        if (!HudOverlay.isInGame()) return WEATHER_DEFAULT;
        return weatherCode(HudOverlay.getHudWeather());
    }

    /*
    此方法用于返回当前对局生效的时间覆盖刻数（供 ClientWorldEnvironmentMixin 覆盖 getTimeOfDay）
    调用方：cn.woshiikun_1145.mcmod.choco.cssf.mixin.ClientWorldEnvironmentMixin 的 overrideTimeOfDay 方法
    参数：无
    返回值：0~24000 的覆盖刻数；不在对局或 HUD 未下发覆盖（DEFAULT）时返回 -1（走原版真实时间）
    */
    public static long getActiveTimeTicks() {
        if (!HudOverlay.isInGame()) return -1L;
        return HudOverlay.getHudTimeTicks();
    }

    /*
    此方法用于在雨/雪粒子渲染采样时判定该位置是否应替换为雪原生物群系（供 WorldRendererWeatherMixin 重定向 getBiome）
    调用方：cn.woshiikun_1145.mcmod.choco.cssf.mixin.WorldRendererWeatherMixin 的 redirectWeatherBiome 方法
    参数：world，pos
    返回值：应替换的雪原生物群系 RegistryEntry；不满足覆盖条件（非对局/非雪/位置在地图边界外/边界未配置/注册表缺失）时返回 null（走原版生物群系）
    */
    public static RegistryEntry<Biome> getSnowBiomeAt(World world, BlockPos pos) {
        if (getActiveWeather() != WEATHER_SNOW) return null;
        // 雪覆盖范围按地图边界判定（边界与天气投票无关，恒取地图配置）
        MapConfig map = currentMap();
        if (map == null) return null;
        MapConfig.Boundary boundary = map.getBoundary();
        // 边界未配置时保守不覆盖雪，避免对局外的世界区域也下雪
        if (boundary == null || !boundary.isConfigured()) return null;
        if (!boundary.contains(pos.getX(), pos.getY(), pos.getZ())) return null;
        return snowBiomeEntry(world);
    }

    // 取当前对局的地图配置（HUD 在对局时下发的地图名 → 配置缓存，雪覆盖边界查询用），带 mapId 级缓存；不在对局返回 null
    private static MapConfig currentMap() {
        if (!HudOverlay.isInGame()) {
            cachedMapId = null;
            cachedMap = null;
            return null;
        }
        String mapId = HudOverlay.getMapName();
        MapConfig cached = cachedMap;
        if (cached != null && mapId.equals(cachedMapId)) return cached;
        MapConfig map = ConfigDataCache.getInstance().getMap(mapId);
        cachedMapId = mapId;
        cachedMap = map;
        return map;
    }

    // 把天气配置字符串归一为语义常量（MapConfig.getWeatherOverride 已保证值域）
    private static int weatherCode(String weather) {
        return switch (weather) {
            case "CLEAR" -> WEATHER_CLEAR;
            case "RAIN" -> WEATHER_RAIN;
            case "THUNDER" -> WEATHER_THUNDER;
            case "SNOW" -> WEATHER_SNOW;
            default -> WEATHER_DEFAULT;
        };
    }

    // 取雪原生物群系 RegistryEntry（运行时注册表缓存取用，缺失时返回 null 并保留缓存待下次重试）
    private static RegistryEntry<Biome> snowBiomeEntry(World world) {
        RegistryEntry<Biome> cached = cachedSnowBiome;
        if (cached != null) return cached;
        Registry<Biome> biomes = world.getRegistryManager().get(RegistryKeys.BIOME);
        RegistryEntry<Biome> entry = biomes.entryOf(RegistryKey.of(RegistryKeys.BIOME, SNOW_BIOME_ID));
        cachedSnowBiome = entry;
        return entry;
    }
}
