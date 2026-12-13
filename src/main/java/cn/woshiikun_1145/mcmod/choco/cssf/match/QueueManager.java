package cn.woshiikun_1145.mcmod.choco.cssf.match;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.api.QueueApi;
import cn.woshiikun_1145.mcmod.choco.cssf.data.Clan;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.data.PlayerProfile;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.PlayerDataManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【作用】服务端匹配队列管理器：维护按"地图+模式"划分的地图队列与按模式划分的快速匹配队列，处理入队/退队、每秒匹配检测、开局分队与队列解散，并向客户端推送队列状态快照 JSON。
 * 【被谁使用】MatchScheduler#onSecondTick（每秒 tryMatch）、NetworkHandler（JOIN_QUEUE/JOIN_QUICK/LEAVE_QUEUE/队列状态请求/战队页）、ModCommands（queue 命令）、EventListener（断线退队）、QuickMatchEngine（回引用访问队列与玩家映射）；同时作为 QueueApi 的实现供外部 API 调用。均为服务端。
 */
public class QueueManager implements QueueApi {
    private static QueueManager instance;

    /** 匹配模式常量：由玩家加入队列时主动选择（空/非法值按 COMPETITIVE 兜底） */
    public static final String MODE_COMPETITIVE = "COMPETITIVE";
    public static final String MODE_CASUAL = "CASUAL";
    static final String[] MODES = {MODE_COMPETITIVE, MODE_CASUAL};
    static final String QUICK_MAP_ID = "quick";

    /** key: queueKey(mapId, mode)，即同一张地图按竞技/休闲各一条队列；
     *  队列内为单一无队伍名单——队伍只在人数达到开局条件、准备开局时才分配（与快速匹配同规则） */
    final Map<String, List<UUID>> queues;
    final Map<UUID, QueueEntry> playerQueueMap;
    // key: queueKey(mapId, mode), value: 上次开局失败提示时间（毫秒），10 秒内不重复发送
    private final Map<String, Long> queueFailNotifyTime;
    /** 开局检查计数器：人满检测每 10 秒执行一次（匹配成功两步确认流程则每秒推进） */
    private int startCheckCounter = 0;
    /** 快速匹配引擎：持有快速队列状态与匹配/合并/补位管线（自本类提取） */
    private final QuickMatchEngine engine;

    private QueueManager() {
        this.queues = new ConcurrentHashMap<>();
        this.playerQueueMap = new ConcurrentHashMap<>();
        this.queueFailNotifyTime = new ConcurrentHashMap<>();
        this.engine = new QuickMatchEngine(this);
    }

    // 单例获取（服务端调度器/网络层/命令/监听器与 QuickMatchEngine 共用）
    public static QueueManager getInstance() {
        if (instance == null) {
            instance = new QueueManager();
        }
        return instance;
    }

    // ==================== 模式与复合键辅助 ====================

    /** 队列复合键：地图 ID + "@" + 模式 */
    static String queueKey(String mapId, String mode) {
        return mapId + "@" + mode;
    }

    static String mapIdOf(String key) {
        int idx = key.lastIndexOf('@');
        return idx < 0 ? key : key.substring(0, idx);
    }

    static String modeOf(String key) {
        int idx = key.lastIndexOf('@');
        return idx < 0 ? MODE_COMPETITIVE : key.substring(idx + 1);
    }

    /** 规范化模式：CASUAL（忽略大小写）按休闲处理，空/非法值一律按竞技兜底 */
    static String normalizeMode(String mode) {
        return MODE_CASUAL.equalsIgnoreCase(mode) ? MODE_CASUAL : MODE_COMPETITIVE;
    }

    static boolean isCompetitiveMode(String mode) {
        return !MODE_CASUAL.equals(mode);
    }

    static String modeDisplayName(String mode) {
        return isCompetitiveMode(mode) ? LangUtil.trs("cssf.msg.queue.mode_competitive") : LangUtil.trs("cssf.msg.queue.mode_casual");
    }

    // 按 UUID 查找在线玩家实体（服务端内部工具方法）
    private ServerPlayerEntity getPlayer(UUID uuid) {
        MinecraftServer server = Cssf.getServer();
        return server != null ? server.getPlayerManager().getPlayer(uuid) : null;
    }

    // ==================== API 实现 ====================

    /**
     * 【作用】查询单张地图的队列状态（两种模式排队总人数、地图是否启用）。
     * 【被谁使用】QueueApi 接口实现（外部 API 入口）；内部由 getAllQueueStatus 聚合调用；服务端。
     */
    @Override
    public QueueStatus getQueueStatus(String mapName) {
        // 队伍在开局时才分配：按 mapName 聚合两种模式的排队总人数
        int count = 0;
        for (String mode : MODES) {
            List<UUID> list = queues.get(queueKey(mapName, mode));
            if (list != null) count += list.size();
        }
        MapConfig config = ConfigManager.getInstance().getMap(mapName);
        return new QueueStatus(mapName, count, config != null && config.isEnabled());
    }

    /**
     * 【作用】汇总全部地图与快速匹配的队列状态列表。
     * 【被谁使用】QueueApi 接口实现（外部 API 入口，项目内暂无其他调用方）；服务端。
     */
    @Override
    public List<QueueStatus> getAllQueueStatus() {
        List<QueueStatus> result = new ArrayList<>();
        for (MapConfig config : ConfigManager.getInstance().getMaps()) {
            result.add(getQueueStatus(config.getId()));
        }
        result.add(new QueueStatus(QUICK_MAP_ID, getQuickQueueSize(), true));
        return result;
    }

    /**
     * 【作用】按 UUID 加入指定地图队列（QueueApi 入口，固定按竞技模式处理）。
     * 【被谁使用】QueueApi 接口实现（外部 API 入口，项目内暂无直接调用方，实际入队走 ServerPlayerEntity 重载）；服务端。
     */
    @Override
    public void joinQueue(UUID playerUuid, String mapName, int team) {
        // API/命令入口：固定按竞技模式加入
        joinQueue(playerUuid, mapName, team, MODE_COMPETITIVE);
    }

    // 重载：按 UUID 解析玩家实体后走实体入队（服务端内部）
    private void joinQueue(UUID playerUuid, String mapName, int team, String mode) {
        ServerWorld world = getWorld();
        if (world == null) return;
        ServerPlayerEntity player = world.getServer().getPlayerManager().getPlayer(playerUuid);
        if (player == null) return;
        joinQueue(player, mapName, team, mode);
    }

    /**
     * 【作用】按 UUID 将玩家移出所在队列（QueueApi 入口）。
     * 【被谁使用】QueueApi 接口实现（外部 API 入口，项目内暂无直接调用方，实际退队走 ServerPlayerEntity 重载）；服务端。
     */
    @Override
    public void leaveQueue(UUID playerUuid) {
        ServerWorld world = getWorld();
        if (world == null) return;
        ServerPlayerEntity player = world.getServer().getPlayerManager().getPlayer(playerUuid);
        if (player == null) return;
        leaveQueue(player);
    }

    /**
     * 【作用】判断玩家是否在任一队列中（地图队列或快速匹配队列）。
     * 【被谁使用】ModCommands queue 命令（状态提示）；QueueApi 接口实现（外部 API 入口）；服务端。
     */
    @Override
    public boolean isInQueue(UUID playerUuid) {
        return playerQueueMap.containsKey(playerUuid) || engine.containsInQuickQueues(playerUuid);
    }

    // ==================== 队列操作 ====================

    // 兼容旧签名：固定按竞技模式入队（项目内当前无调用方，实际入口为下方 4 参版本）
    public void joinQueue(ServerPlayerEntity player, String mapId, int preferredTeam) {
        joinQueue(player, mapId, preferredTeam, MODE_COMPETITIVE);
    }

    /**
     * 【作用】按实体加入地图队列；mapId 支持逗号分隔的多地图（匹配页多选/预设组合入口）：
     *         玩家同时注册到每张候选地图的同模式队列，任一候选地图满足开局条件即按该图开局，
     *         开局成功后从其全部队列中移除。
     * mode 为客户端 JOIN_QUEUE 传入的选择模式，空/非法值按竞技兜底；preferredTeam 已废弃（队伍在开局时自动分配）
     * 【被谁使用】NetworkHandler JOIN_QUEUE 动作、ModCommands /cssf queue join 命令；服务端。
     */
    public void joinQueue(ServerPlayerEntity player, String mapId, int preferredTeam, String mode) {
        UUID uuid = player.getUuid();
        // 观战互斥：观战中不可排队（先退出观战再加入）
        if (MatchManager.getInstance().isObserving(uuid)) {
            NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.observing_blocked"));
            return;
        }
        String queueMode = normalizeMode(mode);

        if (playerQueueMap.containsKey(uuid)) {
            // Toast 提示（不打断操作；配合客户端"已在队列时再次加入不关闭界面"）
            NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.already_in_queue"));
            return;
        }
        if (MatchManager.getInstance().isInGame(uuid)) {
            player.sendMessage(LangUtil.tr("cssf.msg.queue.in_game_cannot_join"), false);
            return;
        }

        // 解析多地图候选（逗号分隔；去重保序；空段忽略）
        List<String> mapIds = new ArrayList<>();
        for (String part : mapId.split(",")) {
            String id = part.trim();
            if (!id.isEmpty() && !mapIds.contains(id)) mapIds.add(id);
        }
        if (mapIds.isEmpty()) {
            player.sendMessage(LangUtil.tr("cssf.msg.queue.invalid_map"), false);
            return;
        }

        // 逐张校验地图存在/启用/容量，全部通过后才实际入队（防多图中途失败造成半入队状态）
        List<MapConfig> configs = new ArrayList<>();
        for (String id : mapIds) {
            MapConfig config = ConfigManager.getInstance().getMap(id);
            if (config == null || !config.isEnabled()) {
                player.sendMessage(LangUtil.tr("cssf.msg.queue.map_not_available", id), false);
                return;
            }
            configs.add(config);
        }
        for (int i = 0; i < mapIds.size(); i++) {
            MapConfig config = configs.get(i);
            List<UUID> existing = queues.get(queueKey(mapIds.get(i), queueMode));
            int current = existing != null ? existing.size() : 0;
            long redMax = config.getMaxRedPlayers() > 0 ? config.getMaxRedPlayers() : Long.MAX_VALUE / 4;
            long blueMax = config.getMaxBluePlayers() > 0 ? config.getMaxBluePlayers() : Long.MAX_VALUE / 4;
            if (current >= redMax + blueMax) {
                player.sendMessage(LangUtil.tr("cssf.msg.queue.map_full", config.getDisplayName()), false);
                return;
            }
        }

        // 全部校验通过：注册到每张候选地图的同模式队列
        for (int i = 0; i < mapIds.size(); i++) {
            queues.computeIfAbsent(queueKey(mapIds.get(i), queueMode), k -> new ArrayList<>()).add(uuid);
        }
        // team=0：地图队列入队时不分配队伍，开局分队后直接进入对局
        playerQueueMap.put(uuid, new QueueEntry(mapIds, queueMode, 0));

        // 队伍在人数满足开局条件时由系统自动平衡分配（战队尽量同队），入队时不定队
        String label = mapIds.size() == 1
                ? configs.get(0).getDisplayName()
                : mapIds.size() == 2
                ? LangUtil.trs("cssf.msg.queue.multi_map_two", mapIds.size(),
                        configs.get(0).getDisplayName(), configs.get(1).getDisplayName())
                : LangUtil.trs("cssf.msg.queue.multi_map_more", mapIds.size(), configs.get(0).getDisplayName());
        player.sendMessage(LangUtil.tr("cssf.msg.queue.joined", label, modeDisplayName(queueMode)), false);
        Cssf.LOGGER.debug("[CSSF - QueueManager] {} joined {} map queue ({})", player.getName(), mapIds.size(), queueMode);
        onQueueChanged();
    }

    /**
     * 【作用】将玩家退出所在队列：地图队列移除名单、快速队列清理条目，同步清理玩家-队列映射后推送队列变化。
     * 【被谁使用】NetworkHandler LEAVE_QUEUE 动作、ModCommands /cssf queue leave 命令、EventListener 玩家断开连接；服务端。
     */
    public void leaveQueue(ServerPlayerEntity player) {
        UUID uuid = player.getUuid();
        QueueEntry entry = playerQueueMap.remove(uuid);

        if (entry == null) {
            if (engine.removeFromQuickQueues(uuid)) {
                NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.left_quick"));
                return;
            }
            player.sendMessage(LangUtil.tr("cssf.msg.queue.not_in_queue"), false);
            return;
        }

        // 快速匹配条目（team == -1 标记）同时存在于快速队列和 playerQueueMap，必须一并清理，
        // 否则快速队列中会残留幽灵条目，断线/退出后仍被匹配拉走。
        // 用 team 标记而非 mapId 字符串判断，真实地图 ID 恰为 "quick" 时不会被误判
        if (entry.team == -1) {
            engine.removeFromQuickQueues(uuid);
            NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.left_quick"));
            onQueueChanged();
            return;
        }

        // 多地图队列：从全部候选地图的同模式队列中移除（多选/预设组合注册在多张队列）
        for (String id : entry.mapIds) {
            List<UUID> candidates = queues.get(queueKey(id, entry.mode));
            if (candidates != null) {
                candidates.remove(uuid);
            }
        }

        NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.left_queue"));
        Cssf.LOGGER.debug("[CSSF - QueueManager] {} left queue", player.getName());
        onQueueChanged();
    }

    /** 加入快速匹配队列（网络入口 JOIN_QUICK；mode 空/非法按竞技兜底）
     * 【被谁使用】NetworkHandler JOIN_QUICK 动作、ModCommands /cssf queue quick 命令；服务端。
     */
    public void joinQuickQueue(ServerPlayerEntity player, String mode) {
        UUID uuid = player.getUuid();
        // 观战互斥：观战中不可排队（先退出观战再加入）
        if (MatchManager.getInstance().isObserving(uuid)) {
            NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.observing_blocked"));
            return;
        }
        // 规范化后入队与存条目，保证 QueueEntry.mode 与实际所在快速队列一致
        // （否则状态快照/战队页按原始字符串展示的模式可能与实际队列不符）
        String queueMode = normalizeMode(mode);

        // 玩家同时只能加入一个匹配队列：已在任意队列（地图队列或快速队列）时拒绝。
        // 缺少此拦截会导致：playerQueueMap 条目被覆盖为快速匹配，而地图队列名单仍残留该玩家，
        // 同一个人被两路队列各计一次（双倍计数），甚至可能被两边先后拉进对局
        if (playerQueueMap.containsKey(uuid)) {
            // Toast 提示（不打断操作；配合客户端"已在队列时再次加入不关闭界面"）
            NetworkHandler.sendToast(player, LangUtil.trs("cssf.msg.queue.already_in_queue"));
            return;
        }
        if (MatchManager.getInstance().isInGame(uuid)) {
            player.sendMessage(LangUtil.tr("cssf.msg.queue.in_game_cannot_join"), false);
            return;
        }

        // 快速队列条目必然同步写入 playerQueueMap（下方 put），其 containsKey 检查已用 Toast
        // 拦截了全部"已在队列"情形（含快速匹配），此处无需重复检查——删除不可达的重复提示分支
        engine.addQuickQueueMember(queueMode, uuid);
        // 修复：快速匹配不需要存储team，用特殊标识即可
        playerQueueMap.put(uuid, new QueueEntry(List.of(QUICK_MAP_ID), queueMode, -1));  // -1 表示快速匹配

        player.sendMessage(LangUtil.tr("cssf.msg.queue.joined_quick"), false);
        Cssf.LOGGER.debug("[CSSF - QueueManager] {} joined quick queue ({})", player.getName(), queueMode);
        onQueueChanged();
    }

    // ==================== 匹配检测 ====================

    /**
     * 【作用】每秒匹配检测：先推进快速匹配管线与匹配成功两步确认流程（每秒），
     *         再每 10 秒检查一次地图队列——人数达到开局条件且地图空闲时发起
     *         "匹配成功确认流程"（队伍偏好询问 + 名牌投票，替代原"是否立刻开局"投票）。
     * 【被谁使用】MatchScheduler#onSecondTick（服务端每秒调用一次）。
     */
    public void tryMatch() {
        engine.tryQuickMatch();
        MatchStartFlow.getInstance().tick();

        // 人满检测每 10 秒一次：人满后发起匹配成功两步确认流程
        if (++startCheckCounter < 10) return;
        startCheckCounter = 0;

        for (String key : new ArrayList<>(queues.keySet())) {
            List<UUID> queued = queues.get(key);
            if (queued == null || queued.isEmpty()) continue;

            String mapId = mapIdOf(key);
            String mode = modeOf(key);

            MapConfig config = ConfigManager.getInstance().getMap(mapId);
            if (config == null) continue;

            // 开局条件：按队列中"在线"人数判定人满（离线成员无法参与流程也无法被带入对局）。
            // 在线人数达到两队最低人数之和（队伍在流程结束后分配）即发起流程
            int onlineCount = 0;
            for (UUID uuid : queued) {
                if (getPlayer(uuid) != null) onlineCount++;
            }
            if (onlineCount >= config.getTotalMinPlayers()) {
                boolean mapInUse = MatchManager.getInstance().getAllActiveSessions().stream()
                        .anyMatch(s -> s.getMapName().equals(mapId) && s.getPhase() != MatchSession.GamePhase.ENDED);
                // 地图冷却中不发起流程：startMatchFromQueue → startMatch 在冷却期必失败
                // （冷却期反复发起只会"流程结束→开局失败"刷屏空转），冷却结束后自然恢复
                boolean mapInCooldown = MatchManager.getInstance().isMapInCooldown(mapId);

                if (!mapInUse && !mapInCooldown) {
                    MatchStartFlow.getInstance().start(key, mapId, mode, config, queued);
                }
            }
        }
    }

    /** 地图队列开局：确认流程结束后触发——此时才分配队伍（考虑玩家偏爱）；与快速匹配同规则
     * 【被谁使用】MatchStartFlow#conclude（流程结算）；服务端。
     * @param teamPrefs    玩家偏爱队伍（uuid → "T"/"CT"/"NONE"；缺省/无偏好按平衡分配；死亡竞赛图忽略）
     * @param nameTagsShow 名牌投票预决定结果（true=显示 / false=隐藏 / null=未收集，开局后按原投票流程）
     * @param weatherOverride 天气投票结果（"DEFAULT"=本局跟随真实天气；其余=会话覆盖天气值；
     *                       null=本局走地图配置。仅地图配置了非 DEFAULT 天气时才可能非 null）
     */
    void startMatchFromQueue(String mapId, String mode, List<UUID> queued,
                             Map<UUID, String> teamPrefs, Boolean nameTagsShow, String weatherOverride) {
        ServerWorld world = getWorld();
        if (world == null) return;

        MapConfig config = ConfigManager.getInstance().getMap(mapId);
        if (config == null) return;
        int minRed = config.getMinRedPlayers();
        int minBlue = config.getMinBluePlayers();

        // 取走全部在线的待开局玩家：流程名单（含快速匹配并入者）∪ 流程发起后新入队的玩家，
        // 仍持有队列条目（playerQueueMap）者才带入——中途退队者不再被拖入对局。
        // 分队按两队上限分配，超出容量的玩家留在队列中，开局成功后由 dissolveQueuesForMap 解散并提示
        Set<UUID> pool = new LinkedHashSet<>(queued);
        List<UUID> liveQueue = queues.get(queueKey(mapId, mode));
        if (liveQueue != null) pool.addAll(liveQueue);
        List<UUID> taken = new ArrayList<>();
        for (UUID uuid : pool) {
            if (playerQueueMap.containsKey(uuid)
                    && world.getServer().getPlayerManager().getPlayer(uuid) != null) {
                taken.add(uuid);
            }
        }

        // 开局时才分配队伍：偏好预放置 + 随机打乱 + 战队聚组 + 平衡分队 + 最低人数修正（离线玩家在分队时被丢弃）
        List<ServerPlayerEntity> redPlayers = new ArrayList<>();
        List<ServerPlayerEntity> bluePlayers = new ArrayList<>();
        engine.splitIntoTeams(config, taken, world, redPlayers, bluePlayers, teamPrefs);

        if (redPlayers.size() < minRed || bluePlayers.size() < minBlue) {
            Cssf.LOGGER.warn("[CSSF - QueueManager] Failed to start match: insufficient players");
            // 【修复】开局失败不再静默：此前投票通过后若分队人数不足（如资格玩家中途离线），
            //        玩家只看到"投票通过"却没有任何后续反馈，表现为"人满却不开局"。
            //        向参与玩家播报失败原因（沿用 10 秒节流防刷屏），玩家保留在队列中等待重新投票
            String failKey = queueKey(mapId, mode);
            long now = System.currentTimeMillis();
            Long lastNotify = queueFailNotifyTime.get(failKey);
            if (lastNotify == null || now - lastNotify >= 10000) {
                queueFailNotifyTime.put(failKey, now);
                String notice = LangUtil.trs("cssf.msg.queue.start_failed_wait");
                for (UUID uuid : taken) {
                    ServerPlayerEntity p = world.getServer().getPlayerManager().getPlayer(uuid);
                    if (p != null) p.sendMessage(Text.literal(notice), false);
                }
            }
            return;
        }

        // 【作用】调用对局管理器开局；失败（地图冷却/占用等）时节流提示，玩家保留在队列中。
        //        teamPrefs 供爆破图阵营分配（T 偏好→红队并预指定红=T），nameTagsShow 预决定名牌显示，
        //        weatherOverride 写入会话（本局天气投票结果）
        if (!MatchManager.getInstance().startMatch(mapId, isCompetitiveMode(mode), redPlayers, bluePlayers,
                teamPrefs, nameTagsShow, weatherOverride)) {
            // 节流：同一（地图, 模式）队列 10 秒内不重复发送失败提示，避免刷屏
            String failKey = queueKey(mapId, mode);
            long now = System.currentTimeMillis();
            Long lastNotify = queueFailNotifyTime.get(failKey);
            if (lastNotify == null || now - lastNotify >= 10000) {
                queueFailNotifyTime.put(failKey, now);
                for (ServerPlayerEntity p : redPlayers) {
                    p.sendMessage(LangUtil.tr("cssf.msg.queue.match_failed_wait"), false);
                }
                for (ServerPlayerEntity p : bluePlayers) {
                    p.sendMessage(LangUtil.tr("cssf.msg.queue.match_failed_wait"), false);
                }
            }
            return;
        }

        // 开局成功：带走玩家从其所在的所有队列中移除（多地图队列玩家可能同时注册在
        // 多张候选地图的队列里，只清理本队列会残留幽灵条目被其他候选地图拉走）
        for (ServerPlayerEntity p : redPlayers) {
            removeFromAllQueues(p.getUuid());
        }
        for (ServerPlayerEntity p : bluePlayers) {
            removeFromAllQueues(p.getUuid());
        }

        // 先到先得：本图已被占用，解散该图所有队列（含另一模式），剩余玩家移出并提示
        dissolveQueuesForMap(mapId, mode);

        Cssf.LOGGER.info("[CSSF - QueueManager] Started {} match from queue: {}", mode, mapId);
    }

    /**
     * 将玩家从其注册的全部地图队列、玩家映射与快速队列中移除（开局成功后清理多地图队列的
     * 幽灵条目；流程玩家含快速匹配并入者，一并移出快速队列）。
     * 【被谁使用】startMatchFromQueue（开局成功清理带走玩家）；服务端。
     */
    private void removeFromAllQueues(UUID uuid) {
        for (List<UUID> list : queues.values()) {
            list.remove(uuid);
        }
        playerQueueMap.remove(uuid);
        engine.removeFromQuickQueues(uuid);
    }

    /**
     * 地图成功开局后（先到先得）解散该图所有队列（两种模式，含同模式残余队列）：
     * 剩余玩家移出 queues/playerQueueMap 并收到模式开局提示。
     * 【被谁使用】startMatchFromQueue（内部）；服务端。
     */
    void dissolveQueuesForMap(String mapId, String startedMode) {
        MapConfig config = ConfigManager.getInstance().getMap(mapId);
        String displayName = config != null ? config.getDisplayName() : mapId;
        String message = LangUtil.trs("cssf.msg.queue.map_started_left",
                displayName, modeDisplayName(startedMode));

        // 队列解散时同步取消该地图的匹配成功确认流程（防僵死流程向已离队玩家空转）
        MatchStartFlow.getInstance().cancelByMap(mapId);

        for (String mode : MODES) {
            List<UUID> list = queues.remove(queueKey(mapId, mode));
            if (list == null) continue;

            int dissolved = 0;
            for (UUID uuid : list) {
                // 已被本局带走的玩家（尚未从列表清理）不重复提示
                if (playerQueueMap.remove(uuid) == null) continue;
                dissolved++;
                ServerPlayerEntity player = getPlayer(uuid);
                if (player != null) {
                    player.sendMessage(Text.literal(message), false);
                }
            }
            Cssf.LOGGER.info("[CSSF - QueueManager] Dissolved {} queue for map {} ({} players, match started as {})",
                    mode, mapId, dissolved, startedMode);
        }
        onQueueChanged();
    }

    /** 两条快速队列人数合计
     * 【被谁使用】getAllQueueStatus（队列页汇总）、ModCommands queue 命令；服务端。
     */
    public int getQuickQueueSize() {
        return engine.getQuickQueueSize();
    }

    // ==================== 队列变化推送 ====================

    /** 队列发生变化（加入/退出/开局/解散/补位）：向订阅了队列状态的玩家推送最新快照
     * 【被谁使用】joinQueue/#leaveQueue/#joinQuickQueue/#startMatchFromQueue/#dissolveQueuesForMap（内部）、QuickMatchEngine#reinforceInto；服务端。
     */
    void onQueueChanged() {
        NetworkHandler.pushQueueStatusToSubscribers();
    }

    // ==================== 队列变化推送结束 ====================

    // ==================== 队列状态快照（队列标签页） ====================

    // 队列状态 JSON 序列化器（服务端内部使用）
    private static final Gson QUEUE_STATUS_GSON = new Gson();
    /** 每张地图在状态包中的玩家名上限（防止大队列撑爆 65536B 单包） */
    private static final int MAX_PLAYERS_PER_MAP = 40;

    /**
     * 构建队列状态快照 JSON（"队列"标签页数据源，每秒由客户端请求）：
     * own = 自己的队列状态；clan = 自己战队的匹配状态；maps = 每张地图的队列状态。
     * 地图显示名/类型/图片由客户端从 ConfigDataCache 按 id 解析，此处不重复下发。
     * 【被谁使用】NetworkHandler 队列状态请求与订阅推送（服务端，客户端"队列"标签页每秒拉取）。
     */
    public String buildQueueStatusJson(ServerPlayerEntity viewer) {
        JsonObject root = new JsonObject();

        // ===== own：自己的匹配状态 =====
        JsonObject own = new JsonObject();
        QueueEntry entry = playerQueueMap.get(viewer.getUuid());
        own.addProperty("inQueue", entry != null);
        // 自己的头像绑定（队列页"战队徽标右侧"展示；读档案 avatarType/avatarId 字段，
        // 只下发绑定，图片由客户端自行获取；未绑定为空串）
        PlayerProfile ownProfile = PlayerDataManager.getInstance().getProfile(viewer.getUuid());
        own.addProperty("avatarType", ownProfile == null ? "" : ownProfile.getAvatarType());
        own.addProperty("avatarId", ownProfile == null ? "" : ownProfile.getAvatarId());
        if (entry != null) {
            own.addProperty("mode", modeDisplayName(entry.mode));
            if (entry.team == -1) {
                // 快速匹配：已匹配 = 本模式快速队列人数；needed = -1（无固定门槛，等待开局/补位）
                own.addProperty("map", LangUtil.trs("cssf.msg.queue.quick_match_label"));
                own.addProperty("mapId", "quick");
                own.addProperty("matched", engine.quickQueueSizeOf(entry.mode));
                own.addProperty("needed", -1);
            } else {
                // 多地图队列：map 显示名以"、"连接；matched 取候选队列中最多人数；
                // needed 取"距离最近可开局地图"的缺口（各候选地图缺口的最小值）
                List<String> names = new ArrayList<>();
                int maxMatched = 0;
                int minNeeded = Integer.MAX_VALUE;
                for (String id : entry.mapIds) {
                    MapConfig cfg = ConfigManager.getInstance().getMap(id);
                    names.add(cfg != null ? cfg.getDisplayName() : id);
                    List<UUID> list = queues.get(queueKey(id, entry.mode));
                    int matched = list == null ? 0 : list.size();
                    maxMatched = Math.max(maxMatched, matched);
                    int needed = cfg != null ? Math.max(0, cfg.getTotalMinPlayers() - matched) : 0;
                    minNeeded = Math.min(minNeeded, needed);
                }
                own.addProperty("map", String.join("、", names));
                own.addProperty("mapId", String.join(",", entry.mapIds));
                own.addProperty("matched", maxMatched);
                own.addProperty("needed", minNeeded == Integer.MAX_VALUE ? 0 : minNeeded);
            }
        }
        root.add("own", own);

        // ===== clan：自己战队的匹配状态 =====
        Clan clan = ClanManager.getInstance().getClanByPlayer(viewer.getUuid());
        JsonObject clanJson = new JsonObject();
        clanJson.addProperty("inClan", clan != null);
        if (clan != null) {
            clanJson.addProperty("name", clan.getName());
            clanJson.addProperty("abbr", clan.getAbbreviation());
            int count = 0;
            JsonArray members = new JsonArray();
            for (Map.Entry<UUID, QueueEntry> e : playerQueueMap.entrySet()) {
                if (ClanManager.getInstance().getClanByPlayer(e.getKey()) != clan) continue;
                count++;
                JsonObject m = new JsonObject();
                m.addProperty("player", resolveName(e.getKey()));
                QueueEntry qe = e.getValue();
                if (qe.team == -1) {
                    m.addProperty("map", LangUtil.trs("cssf.msg.queue.quick_match_label"));
                } else {
                    MapConfig c = ConfigManager.getInstance().getMap(qe.mapIds.get(0));
                    m.addProperty("map", c != null ? c.getDisplayName() : qe.mapIds.get(0));
                }
                members.add(m);
            }
            clanJson.addProperty("count", count);
            clanJson.add("members", members);
        }
        root.add("clan", clanJson);

        // ===== quick：快速匹配队列状态（两种模式独立下发，队列页LangUtil.trs("cssf.msg.queue.quick_match_label")卡片） =====
        JsonArray quickModes = new JsonArray();
        for (String mode : MODES) {
            JsonObject modeJson = new JsonObject();
            modeJson.addProperty("mode", modeDisplayName(mode));
            List<UUID> quickList = engine.quickQueueListOf(mode);
            modeJson.addProperty("count", quickList.size());
            JsonArray players = new JsonArray();
            for (UUID u : quickList) {
                addPlayerName(players, u);
            }
            modeJson.add("players", players);
            quickModes.add(modeJson);
        }
        root.add("quick", quickModes);

        // ===== maps：每张地图的队列状态（蓝红人数/玩家列表按竞技、休闲两模式分别下发） =====
        JsonArray maps = new JsonArray();
        for (MapConfig cfg : ConfigManager.getInstance().getMaps()) {
            JsonObject mo = new JsonObject();
            mo.addProperty("id", cfg.getId());
            String status;
            if (!cfg.isEnabled()) {
                status = "DISABLED";
            } else if (isMapInActiveMatch(cfg.getId())) {
                status = "IN_MATCH";
            } else if (MatchManager.getInstance().isMapInCooldown(cfg.getId())) {
                status = "COOLDOWN";
            } else {
                status = "AVAILABLE";
            }
            mo.addProperty("status", status);
            // 【作用】IN_MATCH 地图附带对局信息卡片（观察者入口）：会话 id/模式/比分/人数/观战人数，
            //         客户端"观战对局"按钮与确认弹窗数据源；比分按模式取源（爆破=回合胜场，死亡竞赛=击杀）
            if ("IN_MATCH".equals(status)) {
                MatchSession active = MatchManager.getInstance().getAllActiveSessions().stream()
                        .filter(s -> s.getMapName().equals(cfg.getId())
                                && s.getPhase() != MatchSession.GamePhase.ENDED)
                        .findFirst().orElse(null);
                if (active != null) {
                    JsonObject match = new JsonObject();
                    match.addProperty("id", active.getSessionId());
                    match.addProperty("mapId", active.getMapName());
                    match.addProperty("mode", active.isCompetitive()
                            ? modeDisplayName(MODE_COMPETITIVE) : modeDisplayName(MODE_CASUAL));
                    match.addProperty("score1", active.isBombMode() ? active.getTeam1RoundWins() : active.getRedKills());
                    match.addProperty("score2", active.isBombMode() ? active.getTeam2RoundWins() : active.getBlueKills());
                    match.addProperty("bombMode", active.isBombMode());
                    match.addProperty("players", active.getTotalPlayers());
                    match.addProperty("observers", active.getObservers().size());
                    mo.add("match", match);
                }
            }
            JsonArray modes = new JsonArray();
            for (String mode : MODES) {
                JsonObject modeJson = new JsonObject();
                modeJson.addProperty("mode", modeDisplayName(mode));
                // 队伍开局时才分配：队列无蓝红之分，只下发排队总人数与玩家列表
                List<UUID> list = queues.get(queueKey(cfg.getId(), mode));
                modeJson.addProperty("count", list == null ? 0 : list.size());
                JsonArray players = new JsonArray();
                if (list != null) {
                    for (UUID u : list) addPlayerName(players, u);
                }
                modeJson.add("players", players);
                modes.add(modeJson);
            }
            mo.add("modes", modes);
            maps.add(mo);
        }
        root.add("maps", maps);
        return QUEUE_STATUS_GSON.toJson(root);
    }

    // 判断地图当前是否有未结束的对局（队列页状态用）
    private boolean isMapInActiveMatch(String mapId) {
        return MatchManager.getInstance().getAllActiveSessions().stream()
                .anyMatch(s -> s.getMapName().equals(mapId) && s.getPhase() != MatchSession.GamePhase.ENDED);
    }

    // 追加玩家名到状态数组（超过单图上限后忽略，防止包体超限）
    private void addPlayerName(JsonArray players, UUID uuid) {
        if (players.size() >= MAX_PLAYERS_PER_MAP) return;
        players.add(resolveName(uuid));
    }

    // 解析玩家显示名（离线玩家回退为 UUID 前 8 位）
    private String resolveName(UUID uuid) {
        MinecraftServer server = Cssf.getServer();
        ServerPlayerEntity p = server == null ? null : server.getPlayerManager().getPlayer(uuid);
        return p != null ? p.getName().getString() : uuid.toString().substring(0, 8);
    }

    /**
     * 玩家当前匹配状态描述（战队页成员列表用）：空闲返回 ""，
     * 正在匹配返回 "地图显示名-模式名"（快速匹配为 "快速匹配-模式名"）。
     * 【被谁使用】NetworkHandler 战队页成员列表构建（服务端）。
     */
    public String matchStateOf(UUID uuid) {
        QueueEntry e = playerQueueMap.get(uuid);
        if (e == null) return "";
        if (e.team == -1) return LangUtil.trs("cssf.msg.queue.quick_state_prefix", modeDisplayName(e.mode));
        // 多地图队列：显示第一张地图 + "等N张"（战队页成员列表空间有限）
        MapConfig cfg = ConfigManager.getInstance().getMap(e.mapIds.get(0));
        String base = (cfg != null ? cfg.getDisplayName() : e.mapIds.get(0)) + "-" + modeDisplayName(e.mode);
        return e.mapIds.size() > 1 ? base + LangUtil.trs("cssf.msg.queue.multi_state_suffix", e.mapIds.size()) : base;
    }

    /**
     * 【作用】获取主世界引用（仅用于借 world.getServer() 访问服务器/玩家管理器，与对局维度无关）。
     * 【被谁使用】joinQueue/#leaveQueue/#startMatchFromQueue（内部）、QuickMatchEngine 各入口；服务端。
     */
    public static ServerWorld getWorld() {
        MinecraftServer server = Cssf.getServer();
        if (server != null) {
            return server.getWorld(ServerWorld.OVERWORLD);
        }
        return null;
    }

    // ==================== 内部类 ====================

    /**
     * 【作用】玩家排队条目：记录所排队列的候选地图 ID 列表（多地图队列）、匹配模式与
     *         队伍标记（-1 快速匹配 / 0 地图队列未分队）。
     * 【被谁使用】QueueManager 队列映射与 QuickMatchEngine（服务端）。
     */
    private static class QueueEntry {
        /** 候选地图 ID 列表（多选/预设组合时包含多张；任一候选满足条件即开局） */
        List<String> mapIds;
        String mode;  // 匹配模式（快速匹配为所在快速队列的模式）
        int team;     // -1 表示快速匹配；0 = 地图队列（未分配队伍，开局时才分队）

        QueueEntry(List<String> mapIds, String mode, int team) {
            this.mapIds = mapIds;
            this.mode = mode;
            this.team = team;
        }
    }
}
