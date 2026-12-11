package cn.woshiikun_1145.mcmod.choco.cssf.util;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.text.Text;
import net.minecraft.util.Language;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 此类用于全模组玩家可见文本的统一 lang 加载：文本一律来自 assets/cssf/lang/zh_cn.json 的翻译键，
// 禁止在代码中硬编码玩家可见中文文本（ConfigScreen 与代码注释、日志除外）
public final class LangUtil {

    /*
    此类为纯工具类，禁止实例化
    调用方：全模组服务端消息/命令反馈与客户端界面/HUD 的所有玩家可见文本处
    参数：无
    返回值：无
    */
    private LangUtil() {}

    // 顺序/按位占位符匹配：%s（按参数顺序）与 %1$s（按参数序号，与原版翻译格式一致）
    private static final Pattern PLACEHOLDER = Pattern.compile("%([0-9]+\\$)?s");

    // 运行环境标记（resolveTemplate 分流用）：客户端原版 Language 按玩家语言加载（原版优先）；
    // 专用服务端只加载 en_us（zh 兜底表优先，防止中文玩家在 en_us 补全后看到英文）
    private static final boolean IS_CLIENT =
            net.fabricmc.loader.api.FabricLoader.getInstance().getEnvironmentType()
                    == net.fabricmc.api.EnvType.CLIENT;

    // 自加载的 zh_cn.json 翻译表兜底（懒加载，类加载锁保证线程安全）：
    // 专用服务端没有原版语言表（Language 返回 UnnamedLanguage，get 恒为 null），
    // 此时从模组 jar 内自带资源解析翻译，保证服务端 String 管道消息仍能取到文本
    private static final class Bundled {
        private static final Map<String, String> MAP = loadBundledZhCn();
    }

    /*
    此方法用于按翻译键构造 Text 对象（原版 Text.translatable，占位符 %s/%1$s 由原版翻译机制填充）
    调用方：所有需要 net.minecraft.text.Text 的场景，如服务端 player.sendMessage、ModCommands 命令反馈、
            客户端接收 Text 参数的绘制方法
    参数：key 翻译键；args 占位符实参（可变参，可为空）
    返回值：翻译文本 Text 对象
    */
    public static Text tr(String key, Object... args) {
        return Text.translatable(key, args);
    }

    /*
    此方法用于按翻译键取最终字符串（占位符已由 args 填充完毕），供 String 管道使用
    调用方：服务端 String 消息管道（deliverMessage/sendPopup/sendToast、ClanManager 错误返回串、
            JSON 载荷内嵌显示文本）；客户端 String 参数绘制方法（TextRenderer.drawString 等）
    参数：key 翻译键；args 占位符实参（可变参，可为空）
    返回值：翻译并填参后的最终文本字符串
    */
    public static String trs(String key, Object... args) {
        String template = resolveTemplate(key);
        if (args == null || args.length == 0) {
            return template;
        }
        return formatPlaceholders(template, args);
    }

    /*
    此方法用于判断翻译键是否存在于翻译表中（原版语言表或兜底表任一命中即视为存在）。
    必须用 hasTranslation 而非 get(key)!=null 判断：原版 get(key) 在键缺失时返回键本身
    （等价 get(key, key)），专用服务端上恒非 null，按 null 判断会误判"键存在"
    调用方：需要按键是否存在做分支判断的调用点（如按翻译键路由替代按译文内容匹配）
    参数：key 翻译键
    返回值：存在返回 true，否则 false
    */
    public static boolean hasKey(String key) {
        return Language.getInstance().hasTranslation(key) || Bundled.MAP.containsKey(key);
    }

    /*
    此方法用于解析翻译模板（分运行环境定优先级）：
    专用服务端：Language 默认实例只加载 en_us——en_us.json 补全后所有 cssf 键都会被"原版优先"
    分支命中为英文，中文玩家将看到英文（本轮"回退至 en_us"的根因）；服务端 String 管道的语义
    是服务器语言，故服务端以自加载 zh_cn 兜底表优先，未命中才回退原版表。
    客户端：Language 按玩家所选语言加载（zh_cn/en_us 全量），原版优先以支持语言切换；
    未命中回退 zh 兜底表，仍未命中返回键本身（与原版缺失键行为一致）。
    调用方：本类 trs 方法
    参数：key 翻译键
    返回值：翻译模板字符串
    */
    private static String resolveTemplate(String key) {
        if (!IS_CLIENT) {
            String serverBundled = Bundled.MAP.get(key);
            if (serverBundled != null) {
                return serverBundled;
            }
        }
        Language lang = Language.getInstance();
        if (lang.hasTranslation(key)) {
            return lang.get(key);
        }
        String fromBundled = Bundled.MAP.get(key);
        return fromBundled != null ? fromBundled : key;
    }

    /*
    此方法用于把模板中的 %s（顺序占位）与 %N$s（按位占位）替换为实际参数。
    不使用 String.format：模板中出现孤立的 %（如"50%折扣"）时 String.format 会抛异常，
    此实现只识别完整的占位符，其余 % 原样保留，与原版翻译填充行为对齐
    调用方：本类 trs 方法
    参数：template 翻译模板；args 占位符实参
    返回值：填参后的最终文本
    */
    private static String formatPlaceholders(String template, Object[] args) {
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder(template.length() + 32);
        int sequential = 0;
        int lastEnd = 0;
        while (matcher.find()) {
            sb.append(template, lastEnd, matcher.start());
            String indexGroup = matcher.group(1);
            int index;
            if (indexGroup != null) {
                // 按位占位 %N$s：N 从 1 起，越界时原样保留占位符
                int oneBased = Integer.parseInt(indexGroup.substring(0, indexGroup.length() - 1));
                index = oneBased - 1;
            } else {
                // 顺序占位 %s：按出现次序取参数
                index = sequential;
                sequential++;
            }
            if (index >= 0 && index < args.length) {
                sb.append(String.valueOf(args[index]));
            } else {
                sb.append(matcher.group());
            }
            lastEnd = matcher.end();
        }
        sb.append(template.substring(lastEnd));
        return sb.toString();
    }

    /*
    此方法用于从模组资源 /assets/cssf/lang/zh_cn.json 加载兜底翻译表（解析失败返回空表，不阻断启动）
    调用方：本类 Bundled 持有类懒加载
    参数：无
    返回值：翻译键 → 中文文本 的映射表
    */
    private static Map<String, String> loadBundledZhCn() {
        Map<String, String> map = new HashMap<>();
        try (InputStream in = LangUtil.class.getResourceAsStream("/assets/cssf/lang/zh_cn.json")) {
            if (in != null) {
                JsonObject root = new Gson().fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), JsonObject.class);
                for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                    if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
                        map.put(entry.getKey(), entry.getValue().getAsString());
                    }
                }
            }
        } catch (Exception e) {
            // 兜底表加载失败仅影响专用服务端的文本解析（客户端走原版语言表不受影响），记录后返回空表
            org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(LangUtil.class);
            LOGGER.warn("[CSSF - LangUtil] Failed to load bundled zh_cn.json fallback", e);
        }
        return map;
    }
}
