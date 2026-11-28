package cn.woshiikun_1145.mcmod.choco.cssf.client.cache;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchHistoryEntry;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】玩家近 10 次对局历史战绩缓存（"战绩"标签页数据源）：服务端 MatchHistoryPayload
 *         单包下发 {"matches":[MatchHistoryEntry...]}，本类负责 JSON 解析并保存最新列表；
 *         null 表示尚未收到过数据（页面显示加载中），空列表表示服务器无战绩。
 * 【被谁使用】ClientNetworkHandler 的 MatchHistoryPayload 接收器写入、DISCONNECT 回调清空；
 *           HistoryTabPanel 读取渲染。
 */
public class HistoryCache {

    // 饿汉式单例
    private static final HistoryCache INSTANCE = new HistoryCache();
    // Gson 解析目标类型（List<MatchHistoryEntry>）
    private static final Type ENTRY_LIST_TYPE = new TypeToken<List<MatchHistoryEntry>>() {}.getType();

    // 单例入口
    public static HistoryCache getInstance() { return INSTANCE; }

    /** 最新解析出的历史战绩（最新一场在前）；null = 尚未收到过数据 */
    private volatile List<MatchHistoryEntry> entries = null;

    // 读取当前历史战绩（null = 尚未收到数据）
    public List<MatchHistoryEntry> get() { return entries; }

    /**
     * 【作用】接收战绩 JSON 并整体解析替换缓存（解析失败保留旧数据静默降级）。
     * 【被谁使用】仅被 ClientNetworkHandler 的 MatchHistoryPayload 接收器调用。
     */
    public void update(String json) {
        try {
            List<MatchHistoryEntry> parsed = new ArrayList<>();
            JsonElement root = JsonParser.parseString(json == null || json.isEmpty() ? "{}" : json);
            if (root.isJsonObject() && root.getAsJsonObject().has("matches")
                    && root.getAsJsonObject().get("matches").isJsonArray()) {
                // Gson 逐条反序列化（单条损坏由整体异常兜底，保留旧数据）
                List<MatchHistoryEntry> list = new com.google.gson.Gson().fromJson(
                        root.getAsJsonObject().getAsJsonArray("matches"), ENTRY_LIST_TYPE);
                if (list != null) parsed.addAll(list);
            }
            this.entries = parsed;
        } catch (Exception ex) {
            Cssf.LOGGER.error("[CSSF - HistoryCache] Failed to parse match history", ex);
        }
    }

    // 断线时清空，恢复为"尚未收到数据"状态
    public void clear() {
        entries = null;
    }
}
