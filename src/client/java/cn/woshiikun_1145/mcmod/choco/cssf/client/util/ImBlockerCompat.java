package cn.woshiikun_1145.mcmod.choco.cssf.client.util;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.loader.api.FabricLoader;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 【作用】IMBlocker 兼容配置写入器：IMBlocker mod（输入法管理）用 ASM 只收集原版文本框类，
 *         CSSF 自绘输入框（ModernTextField）不在其收集名单中——主菜单打开时被判定"无文本框
 *         输入"而主动屏蔽 IME，表现为输入框内无法切换/使用中文输入法（原版聊天不受影响）。
 *         解法：把 MatchMenuScreen 写入 IMBlocker 的 screenWhitelist（白名单 Screen 打开时
 *         强制 IME 可用，见 IMBlocker MinecraftScreenMonitor）。本类在客户端初始化时幂等写入
 *         config/imblocker.json（仅在该文件存在时修改，保留用户其余配置项），并经反射触发
 *         IMBlocker 的 reloadScreenWhitelist 使本次会话即时生效（反射失败则下次启动生效）。
 *         IMBlocker 未安装（配置文件不存在）时全程静默跳过。
 * 【被谁使用】CssfClient#onInitializeClient。仅客户端。
 */
@Environment(EnvType.CLIENT)
public final class ImBlockerCompat {

    /** CSSF 主菜单类全名（唯一带自绘输入框的 Screen，白名单目标） */
    private static final String MENU_SCREEN_CLASS = "cn.woshiikun_1145.mcmod.choco.cssf.client.screen.MatchMenuScreen";
    private static final String CONFIG_FILE = "imblocker.json";
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    // 工具容器，禁止实例化
    private ImBlockerCompat() {
    }

    /**
     * 【作用】幂等写入 IMBlocker 白名单：配置文件存在且 screenWhitelist 未含主菜单类时追加
     *         并写回，随后反射触发 reload；文件不存在（未装 IMBlocker）或解析失败时静默跳过。
     * 【被谁使用】CssfClient#onInitializeClient。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void ensureWhitelisted() {
        try {
            Path config = FabricLoader.getInstance().getConfigDir().resolve(CONFIG_FILE);
            if (!Files.exists(config)) return;
            String raw = Files.readString(config, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            JsonObject basic = root.has("basicSettings") && root.get("basicSettings").isJsonObject()
                    ? root.getAsJsonObject("basicSettings") : null;
            if (basic == null) return;
            JsonArray whitelist = basic.has("screenWhitelist") && basic.get("screenWhitelist").isJsonArray()
                    ? basic.getAsJsonArray("screenWhitelist") : new JsonArray();
            for (int i = 0; i < whitelist.size(); i++) {
                if (MENU_SCREEN_CLASS.equals(whitelist.get(i).getAsString())) return; // 已存在：幂等跳过
            }
            whitelist.add(MENU_SCREEN_CLASS);
            basic.add("screenWhitelist", whitelist);
            Files.writeString(config, PRETTY_GSON.toJson(root), StandardCharsets.UTF_8);
            Cssf.LOGGER.info("[CSSF - ImBlockerCompat] Added {} to IMBlocker screenWhitelist", MENU_SCREEN_CLASS);
            reloadImBlocker(whitelist);
        } catch (Exception e) {
            // IMBlocker 未安装/配置结构变化：静默跳过（兼容性增强，失败不影响本体功能）
            Cssf.LOGGER.debug("[CSSF - ImBlockerCompat] Skipped: {}", e.toString());
        }
    }

    /**
     * 【作用】经反射触发 IMBlocker 的白名单重载（reloadScreenWhitelist 为 package-private）：
     *         使本次游戏会话即时生效，无需等待下次启动。反射失败（未装 IMBlocker/版本变化）
     *         静默降级——写入的配置文件在下次启动时由 IMBlocker 常规加载。
     * 【被谁使用】ensureWhitelisted。仅客户端。
     * 参数：whitelist 新白名单
     * 返回值：无
     */
    private static void reloadImBlocker(JsonArray whitelist) {
        try {
            Class<?> configCls = Class.forName("io.github.reserveword.imblocker.common.IMBlockerConfig");
            Object instance = configCls.getField("INSTANCE").get(null);
            Method reload = configCls.getDeclaredMethod("reloadScreenWhitelist", java.util.List.class);
            reload.setAccessible(true);
            java.util.List<String> list = new java.util.ArrayList<>();
            for (int i = 0; i < whitelist.size(); i++) {
                list.add(whitelist.get(i).getAsString());
            }
            reload.invoke(instance, list);
            Cssf.LOGGER.info("[CSSF - ImBlockerCompat] IMBlocker whitelist reloaded for this session");
        } catch (Throwable t) {
            Cssf.LOGGER.debug("[CSSF - ImBlockerCompat] Runtime reload unavailable (takes effect next launch): {}", t.toString());
        }
    }
}
