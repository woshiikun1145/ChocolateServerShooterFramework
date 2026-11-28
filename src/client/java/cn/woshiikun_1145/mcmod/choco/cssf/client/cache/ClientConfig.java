package cn.woshiikun_1145.mcmod.choco.cssf.client.cache;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 【作用】客户端个性化配置（config/cssf/client/config.json）：界面主题色
 *         （6 位 hex RGB，应用到主菜单标题/侧边栏标记/弹窗边框等位置）、
 *         MVP 音乐/模组音效音量与下载线程数。
 *         （原"对局中隐藏玩家名牌"开关已移除：是否隐藏名牌改为对局开始前全员投票决定，
 *         结果由服务端经 HUD 数据下发，不再走客户端配置。）
 *         头像绑定不在此存储——头像需要广播给所有玩家显示，绑定（avatarType/avatarId）
 *         由服务端存于档案文件 config/cssf/data/players/<uuid>.json 并随档案/战队/队列数据下发，
 *         客户端按绑定自行获取图片。
 *         懒加载 + 变更即原子落盘，文件缺失/损坏按默认值兜底。
 * 【被谁使用】PersonalizeTabPanel（主题色切换）、MatchMenuScreen（读取主题色渲染）。
 */
@Environment(EnvType.CLIENT)
public final class ClientConfig {

    /** 默认主题色（模组标志性橙色，6 位 hex RGB） */
    public static final String DEFAULT_THEME_COLOR = "FFAA00";

    // 模糊模式常量（设置页"显示"区三选一；默认毛玻璃）
    public static final String BLUR_FROSTED_GLASS = "frosted_glass";
    public static final String BLUR_GAUSSIAN = "gaussian";
    public static final String BLUR_BOX = "box";
    public static final String BLUR_MASK = "mask";
    public static final String BLUR_NONE = "none";

    // 界面模式常量（设置页"显示"区二选一；默认深色）
    public static final String UI_MODE_DARK = "dark";
    public static final String UI_MODE_LIGHT = "light";

    /** 模组声音命名空间（模组音效音量倍率只缩放该命名空间的 MC 音效） */
    public static final String MOD_SOUND_NAMESPACE = "cssf";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // 单例工具类，禁止实例化
    private ClientConfig() {}

    // 内存态（懒加载后与磁盘一致）
    private static boolean loaded = false;
    private static String themeColor = DEFAULT_THEME_COLOR;
    // MVP 音乐开关与音量（独立于游戏音量；0~4，1=100%）
    private static boolean mvpMusicEnabled = true;
    private static float mvpMusicVolume = 0.7f;
    // 模组音效音量倍率（作用于全部 cssf 命名空间 MC 音效，经 SoundSystemMixin 缩放；0~4，1=100%）
    private static float soundEffectsVolume = 1.0f;
    // MVP 资源下载线程数（1~512，默认 3；可在设置页"控制"区调整）
    private static int downloadThreads = 3;
    // 界面毛玻璃模糊模式：frosted_glass 毛玻璃（默认）/ gaussian 高斯模糊（更强）/ none 不模糊
    private static String blurMode = BLUR_FROSTED_GLASS;
    // 界面配色模式：dark 深色（默认）/ light 浅色（ModernUi 配色字段随模式重写）
    private static String uiMode = UI_MODE_DARK;
    // 匹配页地图预设组合（key: 预设名，value: 地图 ID 列表，按保存顺序）；
    // 由匹配页"保存预设"写入，"应用预设"按地图 ID 列表恢复多选
    private static java.util.LinkedHashMap<String, java.util.List<String>> mapPresets =
            new java.util.LinkedHashMap<>();

    // 磁盘文件：<config>/cssf/client/config.json
    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("cssf/client/config.json");
    }

    // 懒加载：首次访问读盘；缺失/损坏按默认值兜底（损坏文件保留不覆盖，由下次保存时替换）
    private static void loadIfNeed() {
        if (loaded) return;
        loaded = true;
        try {
            Path f = file();
            if (!Files.exists(f)) return;
            Data d = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Data.class);
            if (d == null) return;
            themeColor = validHex(d.themeColor) ? d.themeColor.toUpperCase() : DEFAULT_THEME_COLOR;
            if (d.mvpMusicEnabled != null) mvpMusicEnabled = d.mvpMusicEnabled;
            if (d.mvpMusicVolume != null) mvpMusicVolume = clampVolume(d.mvpMusicVolume);
            if (d.soundEffectsVolume != null) soundEffectsVolume = clampVolume(d.soundEffectsVolume);
            if (d.downloadThreads != null) downloadThreads = clampThreads(d.downloadThreads);
            if (d.blurMode != null && validBlurMode(d.blurMode)) blurMode = d.blurMode;
            if (d.uiMode != null && validUiMode(d.uiMode)) uiMode = d.uiMode;
            // 磁盘保存的界面模式为浅色时，启动首次加载即重写 ModernUi 配色字段（深色为字段初值，无需处理）
            cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.applyTheme();
            if (d.mapPresets != null) {
                mapPresets.clear();
                for (java.util.Map.Entry<String, java.util.List<String>> e : d.mapPresets.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isEmpty()) {
                        mapPresets.put(e.getKey(), e.getValue());
                    }
                }
            }
        } catch (Exception e) {
            Cssf.LOGGER.warn("[CSSF - ClientConfig] Failed to load client config, using defaults: {}", e.toString());
        }
    }

    // 6 位十六进制 RGB 校验
    private static boolean validHex(String s) {
        return s != null && s.matches("[0-9a-fA-F]{6}");
    }

    // 模糊模式取值校验（仅接受五个合法常量）
    private static boolean validBlurMode(String s) {
        return BLUR_FROSTED_GLASS.equals(s) || BLUR_GAUSSIAN.equals(s)
                || BLUR_BOX.equals(s) || BLUR_MASK.equals(s) || BLUR_NONE.equals(s);
    }

    // 界面模式取值校验（仅接受深色/浅色两个合法常量）
    private static boolean validUiMode(String s) {
        return UI_MODE_DARK.equals(s) || UI_MODE_LIGHT.equals(s);
    }

    // 原子落盘（先写 .tmp 再替换）；失败仅告警，主题色丢失可接受
    private static void save() {
        try {
            Path f = file();
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(new Data(), writer);
            }
            try {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Cssf.LOGGER.warn("[CSSF - ClientConfig] Failed to save client config: {}", e.toString());
        }
    }

    // 序列化载体（字段名即 JSON 键）
    private static class Data {
        String themeColor = ClientConfig.themeColor;
        Boolean mvpMusicEnabled = ClientConfig.mvpMusicEnabled;
        Float mvpMusicVolume = ClientConfig.mvpMusicVolume;
        Float soundEffectsVolume = ClientConfig.soundEffectsVolume;
        Integer downloadThreads = ClientConfig.downloadThreads;
        String blurMode = ClientConfig.blurMode;
        String uiMode = ClientConfig.uiMode;
        java.util.LinkedHashMap<String, java.util.List<String>> mapPresets = ClientConfig.mapPresets;
    }

    // 音量钳制在 0~4（100%=1，最高 400%）
    private static float clampVolume(float v) {
        return v < 0 ? 0 : v > 4 ? 4 : v;
    }

    /** MVP 音乐是否启用（关闭后收到 MVP 通知也不播放） */
    public static boolean isMvpMusicEnabled() {
        loadIfNeed();
        return mvpMusicEnabled;
    }

    public static void setMvpMusicEnabled(boolean enabled) {
        loadIfNeed();
        mvpMusicEnabled = enabled;
        save();
    }

    /** MVP 音乐音量倍率（0~4，1=100%，独立于游戏音量） */
    public static float getMvpMusicVolume() {
        loadIfNeed();
        return mvpMusicVolume;
    }

    public static void setMvpMusicVolume(float volume) {
        loadIfNeed();
        mvpMusicVolume = clampVolume(volume);
        save();
    }

    /** 模组音效音量倍率（0~4，1=100%；缩放全部 cssf 命名空间 MC 音效） */
    public static float getSoundEffectsVolume() {
        loadIfNeed();
        return soundEffectsVolume;
    }

    public static void setSoundEffectsVolume(float volume) {
        loadIfNeed();
        soundEffectsVolume = clampVolume(volume);
        save();
    }

    // 下载线程数钳制在 1~512
    private static int clampThreads(int n) {
        return n < 1 ? 1 : n > 512 ? 512 : n;
    }

    /** MVP 资源下载线程数（1~512，默认 3） */
    public static int getDownloadThreads() {
        loadIfNeed();
        return downloadThreads;
    }

    public static void setDownloadThreads(int threads) {
        loadIfNeed();
        downloadThreads = clampThreads(threads);
        save();
    }

    // ==================== 界面模糊模式 ====================

    /** 当前模糊模式（frosted_glass / gaussian / none；非法磁盘值已在加载时兜底默认） */
    public static String getBlurMode() {
        loadIfNeed();
        return validBlurMode(blurMode) ? blurMode : BLUR_FROSTED_GLASS;
    }

    /** 设置模糊模式并即时落盘（非法值忽略；设置页"显示"区调用，下一帧渲染即生效） */
    public static void setBlurMode(String mode) {
        if (!validBlurMode(mode)) return;
        loadIfNeed();
        blurMode = mode;
        save();
    }

    // ==================== 界面模式（深色/浅色） ====================

    /** 当前界面模式（dark / light；非法磁盘值已在加载时兜底默认） */
    public static String getUiMode() {
        loadIfNeed();
        return validUiMode(uiMode) ? uiMode : UI_MODE_DARK;
    }

    /** 设置界面模式并即时落盘（非法值忽略；同时重写 ModernUi 配色字段，下一帧渲染即生效） */
    public static void setUiMode(String mode) {
        if (!validUiMode(mode)) return;
        loadIfNeed();
        uiMode = mode;
        save();
        cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.applyTheme();
    }

    // ==================== 匹配页地图预设 ====================

    /** 已保存的地图预设（key: 预设名，value: 地图 ID 列表；只读视图，按保存顺序）。 */
    public static java.util.Map<String, java.util.List<String>> getMapPresets() {
        loadIfNeed();
        return java.util.Collections.unmodifiableMap(mapPresets);
    }

    /** 保存/覆盖一个地图预设并落盘（预设名前后空白裁剪，非法名/空列表忽略）。 */
    public static void saveMapPreset(String name, java.util.List<String> mapIds) {
        if (name == null || name.isBlank() || mapIds == null || mapIds.isEmpty()) return;
        loadIfNeed();
        mapPresets.put(name.trim(), java.util.List.copyOf(mapIds));
        save();
    }

    /** 删除一个地图预设并落盘（不存在时无效果）。 */
    public static void deleteMapPreset(String name) {
        loadIfNeed();
        if (mapPresets.remove(name) != null) {
            save();
        }
    }

    /**
     * 【作用】读取当前主题色（ARGB，alpha 固定 FF）；非法值兜底默认橙色。
     * 【被谁使用】MatchMenuScreen（标题/侧边栏标记/弹窗边框着色）等各界面。
     */
    public static int getThemeColorArgb() {
        loadIfNeed();
        try {
            return (int) (0xFF000000L | Long.parseLong(themeColor, 16));
        } catch (NumberFormatException e) {
            return 0xFFFFAA00;
        }
    }

    /** 读取当前主题色 hex 字符串（6 位 RGB，个性化页回显用） */
    public static String getThemeColor() {
        loadIfNeed();
        return themeColor;
    }

    /** 设置主题色（6 位 hex RGB）；非法值忽略，成功即落盘并即时生效 */
    public static void setThemeColor(String hex) {
        if (!validHex(hex)) return;
        loadIfNeed();
        themeColor = hex.toUpperCase();
        save();
    }
}
