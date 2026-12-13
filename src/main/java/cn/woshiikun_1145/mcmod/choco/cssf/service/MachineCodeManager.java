package cn.woshiikun_1145.mcmod.choco.cssf.service;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 【作用】机器码管理（硬件指纹封禁）：缓存玩家上报的本机硬件指纹（OSHI 主板序列号 + CPU ID
 *         + 主机名的 SHA-256 摘要，64 位小写 hex），持久化封禁名单并在登记时校验——
 *         命中封禁名单的机器码直接断开连接（按机器封禁，换账号同机器仍被拒）。
 *         未上报机器码（未装本模组/采集失败/上报时未就绪）的玩家正常游戏，
 *         仅在对局开局/补位时由 MatchManager 公屏警告。
 * 【被谁使用】NetworkHandler（MachineCodeC2S 接收 → registerCode）、ModCommands（/cssf ban machinecode
 *           管理命令）、MatchManager（开局/补位查询无机器码玩家）、EventListener（断线清理缓存）。
 *           仅服务端。
 */
public class MachineCodeManager {

    /** 机器码合法性：SHA-256 摘要 = 64 位十六进制 */
    private static final Pattern CODE_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static MachineCodeManager instance;

    /** key: 玩家 uuid，value: 上报的机器码（空串 = 未装模组/采集失败/上报时未就绪；断线移除） */
    private final Map<UUID, String> playerCodes = new LinkedHashMap<>();
    /** key: 机器码小写（封禁名单），value: 封禁条目（插入序 = 封禁时间序） */
    private final Map<String, BannedMachineCode> bannedCodes = new LinkedHashMap<>();
    private boolean loadFailed = false;

    private MachineCodeManager() {
        load();
    }

    /*
    此方法用于返回机器码管理器单例（首次调用时加载封禁名单）
    调用方：NetworkHandler 机器码上报接收器、ModCommands ban machinecode 命令、MatchManager 警告、EventListener 断线清理
    参数：无
    返回值：MachineCodeManager 单例
    */
    public static synchronized MachineCodeManager getInstance() {
        if (instance == null) {
            instance = new MachineCodeManager();
        }
        return instance;
    }

    /**
     * 【作用】登记玩家上报的机器码并做封禁校验：空串仅登记为无机器码玩家（正常游戏）；
     *         非空且命中封禁名单时直接断开连接（按机器封禁）。
     *         采集完成后的补发会覆盖此前的空串登记（补发路径同样经过封禁校验）。
     * 【被谁使用】NetworkHandler 机器码上报接收器（主线程回调）。仅服务端。
     * 参数：player 上报玩家；code 机器码（64 位 hex 或空串）
     * 返回值：无
     */
    public void registerCode(ServerPlayerEntity player, String code) {
        UUID uuid = player.getUuid();
        String normalized = code == null ? "" : code.trim().toLowerCase();
        String previous = playerCodes.put(uuid, normalized);
        if (normalized.isEmpty()) {
            Cssf.LOGGER.debug("[CSSF - MachineCode] Player {} reported no machine code", player.getName());
            // 【作用】采集失败公屏警告（用户规格：一旦采集失败立即警告，无需等到进局）；
            //        本次连接内不重复警告（此前已登记空串则跳过），进局警告由
            //        MatchManager#warnNoMachineCode 另行触发（两个时机并存）
            if (previous == null || !previous.isEmpty()) {
                warnNoMachineCode(player.getName().getString());
            }
            return;
        }
        Cssf.LOGGER.debug("[CSSF - MachineCode] Player {} reported machine code {}...",
                player.getName(), normalized.substring(0, 8));
        BannedMachineCode banned = bannedCodes.get(normalized);
        if (banned != null) {
            Cssf.LOGGER.info("[CSSF - MachineCode] Banned machine code {}... hit by player {}, disconnecting",
                    normalized.substring(0, 8), player.getName());
            player.networkHandler.disconnect(Text.literal(LangUtil.trs("cssf.msg.ban.machinecode_kicked")));
        }
    }

    /**
     * 【作用】向公屏（全体在线玩家聊天栏）广播单个玩家的机器码采集失败警告。
     * 【被谁使用】registerCode（客户端上报空机器码时）。仅服务端。
     * 参数：playerName 玩家名
     * 返回值：无
     */
    private void warnNoMachineCode(String playerName) {
        String message = LangUtil.trs("cssf.msg.ban.no_machine_code_warn", playerName);
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            p.sendMessage(Text.literal(message), false);
        }
    }

    /**
     * 【作用】玩家断线清理：移除其机器码缓存（重连后由客户端重新上报）。
     * 【被谁使用】EventListener DISCONNECT 回调。仅服务端。
     * 参数：uuid 断线玩家 uuid
     * 返回值：无
     */
    public void onDisconnect(UUID uuid) {
        playerCodes.remove(uuid);
    }

    /**
     * 【作用】查询玩家当前上报的机器码（未上报/无码返回空串，不返回 null）。
     * 【被谁使用】MatchManager#warnNoMachineCode（无机器码进局警告）、
     *           ModCommands ban machinecode add/get（按玩家封禁与查询）。仅服务端。
     * 参数：uuid 玩家 uuid
     * 返回值：64 位 hex 机器码，或空串
     */
    public String getCode(UUID uuid) {
        return playerCodes.getOrDefault(uuid, "");
    }

    /**
     * 【作用】校验机器码格式（64 位十六进制，大小写均接受）。
     * 【被谁使用】ModCommands ban machinecode add id（直接按机器码封禁时校验输入）。仅服务端。
     * 参数：code 待校验字符串
     * 返回值：true = 格式合法
     */
    public boolean isValidCode(String code) {
        return code != null && CODE_PATTERN.matcher(code.toLowerCase()).matches();
    }

    /**
     * 【作用】封禁机器码：加入名单并立即写盘；若该机器码的玩家当前在线，同时断开其连接。
     * 【被谁使用】ModCommands ban machinecode add / add id。仅服务端。
     * 参数：code 64 位小写 hex 机器码；playerName 封禁记录留档的来源玩家名（可为 "?"）
     * 返回值：true = 封禁成功；false = 该机器码已在名单中
     */
    public boolean banCode(String code, String playerName) {
        String key = code.toLowerCase();
        if (bannedCodes.containsKey(key)) return false;
        bannedCodes.put(key, new BannedMachineCode(key, playerName, System.currentTimeMillis()));
        save();
        // 名单中已有此机器码的在线玩家立即踢出（换号不换机器也无法继续游戏）。
        // 【两阶段踢出】disconnect 会同步触发 DISCONNECT 回调（onDisconnect 移除 playerCodes
        // 条目），在 playerCodes 迭代中断开连接会抛 ConcurrentModificationException（崩溃实录）——
        // 必须先收集全部目标、迭代结束后再逐个断开
        List<ServerPlayerEntity> toKick = new ArrayList<>();
        for (Map.Entry<UUID, String> e : playerCodes.entrySet()) {
            if (!e.getValue().equals(key)) continue;
            ServerPlayerEntity online = Cssf.getServer() != null
                    ? Cssf.getServer().getPlayerManager().getPlayer(e.getKey()) : null;
            if (online != null) {
                toKick.add(online);
            }
        }
        for (ServerPlayerEntity online : toKick) {
            online.networkHandler.disconnect(Text.literal(LangUtil.trs("cssf.msg.ban.machinecode_kicked")));
        }
        return true;
    }

    /**
     * 【作用】按输入（完整机器码或唯一前缀）查找封禁名单条目。
     * 【被谁使用】ModCommands ban machinecode remove（先查后删，多条命中时拒绝）。仅服务端。
     * 参数：input 机器码完整值或前缀（大小写不敏感）
     * 返回值：命中的封禁条目列表（0/1/多条）
     */
    public List<BannedMachineCode> findBanned(String input) {
        String prefix = input == null ? "" : input.trim().toLowerCase();
        if (prefix.isEmpty()) return List.of();
        List<BannedMachineCode> hits = new ArrayList<>();
        for (Map.Entry<String, BannedMachineCode> e : bannedCodes.entrySet()) {
            if (e.getKey().startsWith(prefix)) hits.add(e.getValue());
        }
        return hits;
    }

    /**
     * 【作用】解封机器码（按完整机器码精确删除）并写盘。
     * 【被谁使用】ModCommands ban machinecode remove（经 findBanned 确认唯一后调用）。仅服务端。
     * 参数：code 被删机器码（完整 64 位小写 hex）
     * 返回值：true = 删除成功；false = 名单中不存在
     */
    public boolean removeBanned(String code) {
        boolean removed = bannedCodes.remove(code.toLowerCase()) != null;
        if (removed) save();
        return removed;
    }

    /**
     * 【作用】查询全部封禁条目（封禁时间序）。
     * 【被谁使用】ModCommands ban machinecode list（名单展示）。仅服务端。
     * 参数：无
     * 返回值：封禁条目列表
     */
    public List<BannedMachineCode> getBannedCodes() {
        return new ArrayList<>(bannedCodes.values());
    }

    /** 封禁条目（持久化单元）：机器码 + 封禁时留档的玩家名 + 时间戳（毫秒） */
    public static class BannedMachineCode {
        public String code;
        public String player;
        public long time;

        public BannedMachineCode(String code, String player, long time) {
            this.code = code;
            this.player = player;
            this.time = time;
        }
    }

    /** 【作用】封禁名单文件路径（config/cssf/data/banned_machine_codes.json）。仅服务端。 */
    private Path dataFile() {
        return net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()
                .resolve("cssf").resolve("data").resolve("banned_machine_codes.json");
    }

    /**
     * 【作用】启动时从磁盘加载封禁名单（文件不存在视为空名单）；解析失败置 loadFailed
     *         拒绝一切变更且绝不覆盖用户文件（与 ClanManager 同口径）。
     * 【被谁使用】构造器（单例首次创建）。仅服务端。
     * 参数：无
     * 返回值：无
     */
    private void load() {
        Path file = dataFile();
        if (!Files.exists(file)) return;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            BannedMachineCode[] arr = GSON.fromJson(reader, BannedMachineCode[].class);
            if (arr == null) return;
            for (BannedMachineCode entry : arr) {
                // 坏条目（缺机器码/格式非法）跳过，不拖垮整个名单
                if (entry == null || entry.code == null || !isValidCode(entry.code)) continue;
                bannedCodes.putIfAbsent(entry.code.toLowerCase(), entry);
            }
            Cssf.LOGGER.info("[CSSF - MachineCode] Loaded {} banned machine codes", bannedCodes.size());
        } catch (JsonParseException | IOException | DirectoryIteratorException e) {
            loadFailed = true;
            Cssf.LOGGER.error("[CSSF - MachineCode] Failed to load banned_machine_codes.json - ban list frozen until file is fixed", e);
        }
    }

    // 【作用】把封禁名单原子写盘（先写 .tmp 再 ATOMIC_MOVE 替换，崩溃不产生半写文件）
    // 【备注】异常捕获 IOException | RuntimeException：GSON 序列化抛 JsonIOException（RuntimeException），
    //        与 ClanManager.save / InventoryManager.saveBags 同口径兜底
    private void save() {
        if (loadFailed) return; // 加载失败绝不覆盖用户文件
        Path file = dataFile();
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(getBannedCodes(), writer);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            Cssf.LOGGER.error("[CSSF - MachineCode] Failed to save banned_machine_codes.json", e);
        }
    }
}
