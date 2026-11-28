package cn.woshiikun_1145.mcmod.choco.cssf.match;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.data.Clan;
import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 快速匹配引擎（自 QueueManager 簇 F 提取，逻辑逐字保留）。
 * 持有按模式独立的快速队列状态，通过回引用访问 QueueManager 的地图队列与玩家映射。
 * 匹配管线保持：直接开局 → 跨队列合并 → 超时补位，绝不混合两种模式。
 * 【被谁使用】仅由 QueueManager 创建并持有（字段 engine），入口 tryQuickMatch 由 QueueManager#tryMatch 每秒驱动；服务端。
 */
final class QuickMatchEngine {
    // 回引用：访问 QueueManager 的地图队列、玩家映射与队列变化推送
    private final QueueManager qm;
    /** 快速匹配队列，按模式独立：key: 匹配模式 */
    private final Map<String, List<UUID>> quickQueues;
    /** 快速匹配等待计数（按模式独立，tryQuickMatch 每秒对该模式 +1；与 quickTimeout 秒口径一致） */
    private final Map<String, Integer> quickWaitSeconds;

    // 构造：仅由 QueueManager 创建，初始化两条按模式独立的快速队列
    QuickMatchEngine(QueueManager qm) {
        this.qm = qm;
        this.quickQueues = new HashMap<>();
        this.quickQueues.put(QueueManager.MODE_COMPETITIVE, new ArrayList<>());
        this.quickQueues.put(QueueManager.MODE_CASUAL, new ArrayList<>());
        this.quickWaitSeconds = new HashMap<>();
    }

    // 取指定模式的快速队列（不存在时创建，模式规范化兜底）
    private List<UUID> quickQueueOf(String mode) {
        return quickQueues.computeIfAbsent(QueueManager.normalizeMode(mode), k -> new ArrayList<>());
    }

    /**
     * 【作用】从所有模式的快速队列中移除指定玩家。
     * 【被谁使用】QueueManager#leaveQueue（退队清理，服务端）及本类开局/补位成功后的清理。
     */
    boolean removeFromQuickQueues(UUID uuid) {
        for (List<UUID> queue : quickQueues.values()) {
            if (queue.remove(uuid)) return true;
        }
        return false;
    }

    /**
     * 【作用】判断玩家是否在任一模式的快速队列中。
     * 【被谁使用】QueueManager#isInQueue（服务端队列状态判断）。
     */
    boolean containsInQuickQueues(UUID uuid) {
        for (List<UUID> queue : quickQueues.values()) {
            if (queue.contains(uuid)) return true;
        }
        return false;
    }

    /**
     * 【作用】统计全部模式快速队列的人数合计。
     * 【被谁使用】QueueManager#getQuickQueueSize（队列页/命令展示）及 tryQuickMatch 判空；服务端。
     */
    int getQuickQueueSize() {
        return quickQueues.values().stream().mapToInt(List::size).sum();
    }

    /** 指定模式的快速队列人数
     * 【被谁使用】QueueManager#buildQueueStatusJson（own.matched，服务端）。
     */
    int quickQueueSizeOf(String mode) {
        return quickQueueOf(mode).size();
    }

    /**
     * 指定模式快速队列成员快照（队列页"快速匹配"卡片展示用，玩家名由服务端解析）。
     * 【被谁使用】QueueManager#buildQueueStatusJson；服务端。
     */
    List<UUID> quickQueueListOf(String mode) {
        return List.copyOf(quickQueueOf(mode));
    }

    // ==================== 快速匹配（按模式独立） ====================

    /**
     * 【作用】快速匹配主流程（每秒一次）：按模式独立执行"直接开局 → 跨队列合并 → 超时强制开局/补位"三级管线。
     *         等待计时按模式独立累计，两种模式互不干扰超时节奏。
     * 【被谁使用】QueueManager#tryMatch（服务端每秒驱动）。
     */
    void tryQuickMatch() {
        if (getQuickQueueSize() == 0) {
            quickWaitSeconds.clear();
            return;
        }

        GlobalConfig globalConfig = ConfigManager.getInstance().getGlobalConfig();
        int quickTimeout = globalConfig != null ? globalConfig.getQuickTimeout() : 30;

        // 流程（每秒一次，与文档一致）：
        // 1) 优先搜索未占用且不在冷却的地图直接开局（逐张尝试，人数达到该图两队最低之和即可）；
        // 2) 人数不足时与同模式的地图队列合并开局；
        // 3) 超过 quickTimeout 秒仍无法开局才进入补位流程。
        // 两种模式的快速队列各自独立处理（等待计时也按模式独立），绝不混合
        List<String> availableMaps = getAvailableMaps();

        for (String mode : QueueManager.MODES) {
            List<UUID> queue = quickQueueOf(mode);
            if (queue.isEmpty()) {
                quickWaitSeconds.remove(mode);
                continue;
            }
            // 【新匹配流程门控】人数达到开局要求（直接开局或合并地图队列）时，须经开局投票 +
            // 两步确认（队伍偏好/名牌投票）才允许开局；门控期间重置超时计时（投票与确认
            // 合计约 30 秒，若计超时会立即触发强制开局绕过投票）
            int waited = quickWaitSeconds.merge(mode, 1, Integer::sum);
            boolean timeout = waited >= quickTimeout;
            List<UUID> players = new ArrayList<>(queue);
            boolean canStart = canQuickStart(mode, players, availableMaps);
            MatchStartFlow.QuickGate gate = MatchStartFlow.getInstance().gateQuick(mode, players, canStart);
            if (gate.block) {
                quickWaitSeconds.remove(mode);
                continue;
            }
            Map<UUID, String> prefs = gate.prefs;
            Boolean nameTagsShow = gate.nameTagsShow;

            // 1) 直接开局：随机顺序逐张候选地图尝试，避开单张地图人数要求过高导致的漏配
            boolean leftQueue = false;
            if (!timeout) {
                List<String> candidates = new ArrayList<>(availableMaps);
                Collections.shuffle(candidates);
                for (String mapId : candidates) {
                    if (startQuickMatch(mapId, mode, players, false, prefs, nameTagsShow)) {
                        leftQueue = true;
                        break;
                    }
                }
            }

            // 2) 跨队列合并开局（仅与同模式地图队列合并）
            if (!leftQueue && tryStartWithOtherQueue(players, mode, prefs, nameTagsShow)) {
                leftQueue = true;
            }

            // 3) 超时：强制开局（直接开局 → 补位；开局部分同样携带两步确认结果）
            if (!leftQueue && timeout) {
                forceStartQuickMatch(players, mode, prefs, nameTagsShow);
            }

            // 该模式队列已清空（全部开局/补位成功）或超时轮已执行：重置该模式等待计时
            if (leftQueue || timeout || quickQueueOf(mode).isEmpty()) {
                quickWaitSeconds.remove(mode);
            }
        }
    }

    /**
     * 【作用】收集当前可用（已启用、未冷却、无进行中对局）的地图 ID 列表。
     * 【被谁使用】tryQuickMatch 直接开局、forceStartQuickMatch 超时强制开局（服务端内部）。
     */
    private List<String> getAvailableMaps() {
        List<String> available = new ArrayList<>();
        List<MapConfig> maps = ConfigManager.getInstance().getMaps();

        for (MapConfig config : maps) {
            if (!config.isEnabled()) continue;
            // 爆破图同样参与快速匹配直接开局（2026-11-12 移除排除：全部地图为爆破图时
            // 快速匹配将无图可开；多回合赛制由 startMatch/BombRoundManager 正常接管）
            if (MatchManager.getInstance().isMapInCooldown(config.getId())) continue;

            boolean inUse = MatchManager.getInstance().getAllActiveSessions().stream()
                    .anyMatch(s -> s.getMapName().equals(config.getId()) &&
                            s.getPhase() != MatchSession.GamePhase.ENDED);

            if (!inUse) {
                available.add(config.getId());
            }
        }
        return available;
    }

    /**
     * 【作用】判定快速队列当前是否"可开局"：直接开局（任一可用地图最低人数之和 ≤ 队列人数）
     *         或合并开局（与任一同模式地图队列合计达到该图最低人数）——供开局投票门控使用，
     *         门控通过前管线不会真正尝试开局。
     * 【被谁使用】tryQuickMatch（每秒门控判定）；服务端。
     */
    private boolean canQuickStart(String mode, List<UUID> players, List<String> availableMaps) {
        for (String mapId : availableMaps) {
            MapConfig config = ConfigManager.getInstance().getMap(mapId);
            if (config != null && players.size() >= config.getTotalMinPlayers()) return true;
        }
        for (String key : new ArrayList<>(qm.queues.keySet())) {
            if (!mode.equals(QueueManager.modeOf(key))) continue;
            List<UUID> mapQueue = qm.queues.get(key);
            if (mapQueue == null || mapQueue.isEmpty()) continue;
            MapConfig config = ConfigManager.getInstance().getMap(QueueManager.mapIdOf(key));
            if (config == null || !config.isEnabled()) continue;
            if (players.size() + mapQueue.size() >= config.getTotalMinPlayers()) return true;
        }
        return false;
    }

    /**
     * 跨队列合并开局（限同模式）：搜索该模式的其他地图队列，
     * 若快速队列 + 某地图队列的人数达到该图两队最低人数之和（minRedPlayers + minBluePlayers），
     * 则合并开该队列的地图。开局成功后被带走的玩家会同时移出快速队列与该地图队列，
     * 该图其余队列（含另一模式）被解散。
     * 【被谁使用】tryQuickMatch（服务端内部，直接开局失败后尝试合并）。
     * @return 是否成功开局
     */
    private boolean tryStartWithOtherQueue(List<UUID> quickPlayers, String mode,
                                           Map<UUID, String> prefs, Boolean nameTagsShow) {
        ServerWorld world = QueueManager.getWorld();
        if (world == null || quickPlayers.isEmpty()) return false;

        for (String key : new ArrayList<>(qm.queues.keySet())) {
            List<UUID> mapQueue = qm.queues.get(key);
            if (mapQueue == null) continue;
            // 快速队列(mode M) 只与同模式 M 的地图队列合并
            if (!mode.equals(QueueManager.modeOf(key))) continue;

            String mapId = QueueManager.mapIdOf(key);
            MapConfig config = ConfigManager.getInstance().getMap(mapId);
            if (config == null || !config.isEnabled()) continue;
            if (MatchManager.getInstance().isMapInCooldown(mapId)) continue;

            boolean inUse = MatchManager.getInstance().getAllActiveSessions().stream()
                    .anyMatch(s -> s.getMapName().equals(mapId) &&
                            s.getPhase() != MatchSession.GamePhase.ENDED);
            if (inUse) continue;

            List<UUID> queued = new ArrayList<>(mapQueue);
            if (quickPlayers.size() + queued.size() < config.getTotalMinPlayers()) continue;

            // 合并两路人马开该队列的地图（内部会移出快速队列与 playerQueueMap，
            // 并通过 dissolveQueuesForMap 解散该图全部队列，无需再清理本地 teamMap 引用）
            List<UUID> combined = new ArrayList<>(quickPlayers);
            combined.addAll(queued);
            if (startQuickMatch(mapId, mode, combined, false, prefs, nameTagsShow)) {
                Cssf.LOGGER.info("[CSSF - QueueManager] Quick match ({}) merged with {} queued players on map {}", mode, queued.size(), mapId);
                return true;
            }
        }
        return false;
    }

    /**
     * 超时后的补位流程（限同模式对局）：
     * 【修复】候选筛选重写——旧实现以"两队最低人数均 >1 且上限不低于下限"硬编码分桶，
     *         1v1 图、上限低于下限的图会被完全排除出候选（两种补位模式都可能实际失效），
     *         且未按当前队伍人数判断是否存在补位名额。
     *         新逻辑：逐个会话按其地图的补位模式（reinforcementMode）与当前人数计算
     *         实际补位名额，无名额跳过；有名额的会话按 CONDITIONAL（补到下限）优先、
     *         ALWAYS（补到上限/无上限）殿后排序，逐个尝试直至补位成功。
     * 【被谁使用】forceStartQuickMatch（服务端内部，超时且无法直接开局时补位）。
     * @return 是否有玩家成功补位
     */
    private boolean tryReinforcement(List<UUID> players, String mode) {
        ServerWorld world = QueueManager.getWorld();
        if (world == null) return false;

        boolean competitive = QueueManager.isCompetitiveMode(mode);

        // 候选分桶：CONDITIONAL（补到下限）优先，ALWAYS（补到上限/无上限）殿后
        List<MatchSession> conditional = new ArrayList<>();
        List<MatchSession> alwaysReinforce = new ArrayList<>();

        for (MatchSession session : MatchManager.getInstance().getAllActiveSessions()) {
            if (session.getPhase() == MatchSession.GamePhase.ENDED) continue;
            // 模式过滤：快速队列只补位到同模式对局
            if (session.isCompetitive() != competitive) continue;

            MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
            if (config == null || !config.isEnabled() || !config.isReinforceable()) continue;

            // 【修复】按当前队伍人数实算补位名额（CONDITIONAL 补到下限 / ALWAYS 补到上限），
            //         无名额的对局不再进入候选
            int redNeed = reinforcementNeed(session.getRedPlayers().size(), config.getMinRedPlayers(),
                    config.getMaxRedPlayers(), config.isAlwaysReinforce(), players.size());
            int blueNeed = reinforcementNeed(session.getBluePlayers().size(), config.getMinBluePlayers(),
                    config.getMaxBluePlayers(), config.isAlwaysReinforce(), players.size());
            if (redNeed <= 0 && blueNeed <= 0) continue;

            if (config.isAlwaysReinforce()) {
                alwaysReinforce.add(session);
            } else {
                conditional.add(session);
            }
        }

        for (MatchSession session : conditional) {
            if (reinforceSession(session, players, world)) {
                return true;
            }
        }
        for (MatchSession session : alwaysReinforce) {
            if (reinforceSession(session, players, world)) {
                return true;
            }
        }
        return false;
    }

    /** 按目标对局地图自身的补位模式与最低人数执行补位
     * 【被谁使用】tryReinforcement（服务端内部，遍历候选会话时调用）。
     */
    private boolean reinforceSession(MatchSession session, List<UUID> players, ServerWorld world) {
        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        if (config == null) return false;
        return reinforceInto(session, players, world,
                config.isAlwaysReinforce(), config.getMinRedPlayers(), config.getMinBluePlayers());
    }

    /**
     * 计算某队可补位名额：CONDITIONAL 模式补到人数下限（阈值），ALWAYS 模式补到该队满员（cap=0 无上限时有多少补多少）。
     * 【被谁使用】reinforceInto（服务端内部，计算两队可补名额）。
     * @param candidateCount 当前等待补位的候选人数，用于无上限时的 target 上限
     */
    private int reinforcementNeed(int currentSize, int threshold, int cap, boolean alwaysReinforce, int candidateCount) {
        int target;
        if (alwaysReinforce) {
            target = cap > 0 ? cap : currentSize + candidateCount;
        } else {
            target = threshold;
            if (cap > 0) {
                target = Math.min(target, cap);
            }
        }
        return Math.max(0, target - currentSize);
    }

    /**
     * 将快速队列玩家补位到指定对局。
     * 补位时遵守队伍平衡原则（两队均可补时优先补人少的一队），
     * 补位玩家统一走 registerAndSetupPlayer 完成登记与初始化（传送/装备/状态保存）。
     * 【被谁使用】reinforceSession（服务端内部，快速匹配补位的最终执行点）。
     */
    private boolean reinforceInto(MatchSession session, List<UUID> players, ServerWorld world,
                                  boolean alwaysReinforce, int redThreshold, int blueThreshold) {
        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        if (config == null) return false;

        int redNeed = reinforcementNeed(session.getRedPlayers().size(), redThreshold,
                config.getMaxRedPlayers(), alwaysReinforce, players.size());
        int blueNeed = reinforcementNeed(session.getBluePlayers().size(), blueThreshold,
                config.getMaxBluePlayers(), alwaysReinforce, players.size());
        if (redNeed <= 0 && blueNeed <= 0) return false;

        int assigned = 0;
        for (UUID uuid : players) {
            if (redNeed <= 0 && blueNeed <= 0) break;

            ServerPlayerEntity player = world.getServer().getPlayerManager().getPlayer(uuid);
            if (player == null) continue;

            // 队伍平衡原则：两队均可补时优先补人少的一队；
            // 战队偏好（尽量）：补进已有同战队成员的一队
            boolean toRed;
            if (redNeed > 0 && blueNeed > 0) {
                Clan clan = ClanManager.getInstance().getClanByPlayer(player.getUuid());
                if (clan != null) {
                    boolean redHas = hasClanUuids(session.getRedPlayers(), clan);
                    boolean blueHas = hasClanUuids(session.getBluePlayers(), clan);
                    if (redHas != blueHas) {
                        toRed = redHas;
                    } else {
                        toRed = session.getRedPlayers().size() <= session.getBluePlayers().size();
                    }
                } else {
                    toRed = session.getRedPlayers().size() <= session.getBluePlayers().size();
                }
            } else {
                toRed = redNeed > 0;
            }

            if (toRed) {
                session.getRedPlayers().add(uuid);
            } else {
                session.getBluePlayers().add(uuid);
            }
            // 统一初始化：登记会话、保存原点/模式/背包、传送、发装备
            MatchManager.getInstance().registerAndSetupPlayer(session, player);

            removeFromQuickQueues(uuid);
            qm.playerQueueMap.remove(uuid);
            // 【作用】补位提示按对局类型称呼：爆破图用当前攻防身份 T/CT，死亡竞赛图用红/蓝队
            player.sendMessage(LangUtil.tr("cssf.msg.quick.reinforced",
                    config.getDisplayName(), session.teamDisplayName(toRed ? 1 : 2)), false);

            if (toRed) redNeed--; else blueNeed--;
            assigned++;
        }

        if (assigned > 0) {
            Cssf.LOGGER.info("[CSSF - QueueManager] Reinforced {} players into {} ({})",
                    assigned, config.getId(), session.getSessionId());
            qm.onQueueChanged();
            return true;
        }
        return false;
    }

    /**
     * @param mode   快速队列所属匹配模式
     * @param notify 开局失败时是否向玩家发送提示（超时前的静默重试传 false，避免刷屏）
     * 【被谁使用】tryQuickMatch 直接开局、tryStartWithOtherQueue 合并开局、forceStartQuickMatch 超时强制开局（均服务端内部）。
     * @return 是否成功开局
     */
    /**
     * 快速匹配开局：携带两步确认结果（队伍偏好/名牌预决定），开局后按偏好分队。
     * @param prefs        玩家偏爱队伍（gateQuick 放行结果；null=未收集，开局走随机攻防）
     * @param nameTagsShow 名牌投票预决定（null=未收集，开局后按原投票流程）
     */
    private boolean startQuickMatch(String mapId, String mode, List<UUID> players, boolean notify,
                                    Map<UUID, String> prefs, Boolean nameTagsShow) {
        ServerWorld world = QueueManager.getWorld();
        if (world == null) return false;

        MapConfig config = ConfigManager.getInstance().getMap(mapId);
        int minRed = config != null ? config.getMinRedPlayers() : 1;
        int minBlue = config != null ? config.getMinBluePlayers() : 1;
        // 人数需达到该图两队最低人数之和才能开局
        if (players.size() < minRed + minBlue) return false;

        // 开局时才分配队伍（与地图队列开局共用分队核心）
        List<ServerPlayerEntity> redPlayers = new ArrayList<>();
        List<ServerPlayerEntity> bluePlayers = new ArrayList<>();
        splitIntoTeams(config, players, world, redPlayers, bluePlayers);

        // 在线人数不足两队最低人数（如部分玩家离线）时无法开局
        if (redPlayers.size() < minRed || bluePlayers.size() < minBlue) return false;

        if (!MatchManager.getInstance().startMatch(mapId, QueueManager.isCompetitiveMode(mode), redPlayers, bluePlayers,
                prefs, nameTagsShow)) {
            if (notify) {
                for (ServerPlayerEntity p : redPlayers) {
                    p.sendMessage(LangUtil.tr("cssf.msg.quick.match_failed_wait"), false);
                }
                for (ServerPlayerEntity p : bluePlayers) {
                    p.sendMessage(LangUtil.tr("cssf.msg.quick.match_failed_wait"), false);
                }
            }
            return false;
        }

        for (ServerPlayerEntity p : redPlayers) {
            removeFromQuickQueues(p.getUuid());
            qm.playerQueueMap.remove(p.getUuid());
        }
        for (ServerPlayerEntity p : bluePlayers) {
            removeFromQuickQueues(p.getUuid());
            qm.playerQueueMap.remove(p.getUuid());
        }

        // 先到先得：本图已被占用，解散该图所有队列（含另一模式）
        qm.dissolveQueuesForMap(mapId, mode);

        Cssf.LOGGER.info("[CSSF - QueueManager] Quick match ({}) started on {} with {} players", mode, mapId, players.size());
        return true;
    }

    // ==================== 开局分队核心（快速匹配与地图队列开局共用） ====================

    /**
     * 开局分队：在人数达到开局条件、准备开局时才调用——
     * 【修改】分队以"战队块"为原子单位（同战队成员必须全部同队，战队块不可拆）：
     *         ① 战队块按人数降序依次整块分配到满足地图双方人数下限（minRed/minBlue）且不超上限的一侧
     *           （更缺人的一侧优先，平衡其次）；② 无战队散人照旧交替补平衡（人少的一侧优先）；
     *         ③ 仅当不存在任何"整块分配能满足双方下限"的组合时才允许拆散（双侧上限都放不下整块的块、
     *           与下限修正时无法整块迁移的情形），拆散时最小化拆分人数。
     *         离线玩家在分队时被丢弃。
     * 【被谁使用】QueueManager#startMatchFromQueue（地图队列开局）与本类 startQuickMatch（快速匹配开局）；服务端。
     */
    void splitIntoTeams(MapConfig config, List<UUID> players, ServerWorld world,
                        List<ServerPlayerEntity> redOut, List<ServerPlayerEntity> blueOut) {
        splitIntoTeams(config, players, world, redOut, blueOut, null);
    }

    /**
     * 开局分队（支持玩家偏爱队伍，分队核心与旧版一致）：
     * ① 偏好预放置（仅爆破图生效）：偏爱 T 的玩家优先放入红队、偏爱 CT 的放入蓝队
     *    （红队将由 startMatch 预指定为 T 方），超出该队上限的回落到无偏好名单；
     * ② 其余玩家（含无偏好/死亡竞赛图全部）走原算法：战队块整块分配 → 散人交替平衡 →
     *    待拆块逐人安置 → 两队最低人数修正；离线玩家在分队时被丢弃。
     * 【被谁使用】QueueManager#startMatchFromQueue（地图队列开局）与本类 startQuickMatch（快速匹配开局）；服务端。
     */
    void splitIntoTeams(MapConfig config, List<UUID> players, ServerWorld world,
                        List<ServerPlayerEntity> redOut, List<ServerPlayerEntity> blueOut,
                        Map<UUID, String> teamPrefs) {
        int minRed = config.getMinRedPlayers();
        int minBlue = config.getMinBluePlayers();
        int redMax = config.getMaxRedPlayers() > 0 ? config.getMaxRedPlayers() : Integer.MAX_VALUE;
        int blueMax = config.getMaxBluePlayers() > 0 ? config.getMaxBluePlayers() : Integer.MAX_VALUE;

        // 解析在线玩家并按偏好分桶（T→红 / CT→蓝 / 无偏好与死亡竞赛图全部进入平衡名单）
        List<ServerPlayerEntity> online = onlinePlayers(players, world);
        List<ServerPlayerEntity> rest = new ArrayList<>();
        for (ServerPlayerEntity p : online) {
            String pref = config.isBombMap() && teamPrefs != null ? teamPrefs.get(p.getUuid()) : null;
            if (MatchStartFlow.PREF_T.equals(pref) && redOut.size() < redMax) {
                redOut.add(p);
            } else if (MatchStartFlow.PREF_CT.equals(pref) && blueOut.size() < blueMax) {
                blueOut.add(p);
            } else {
                rest.add(p);
            }
        }

        // 随机打乱后分队
        Collections.shuffle(rest);

        // 战队块划分：同战队成员为一块（块内保持打乱后的随机序），无战队成员为散人；
        // 块按人数降序（人数相同保持划分顺序），配合"更缺人的一侧优先"的整块分配
        ClanManager cm = ClanManager.getInstance();
        Map<Clan, List<ServerPlayerEntity>> clanGroups = new LinkedHashMap<>();
        List<ServerPlayerEntity> loose = new ArrayList<>();
        for (ServerPlayerEntity p : rest) {
            Clan clan = cm.getClanByPlayer(p.getUuid());
            if (clan == null) loose.add(p);
            else clanGroups.computeIfAbsent(clan, k -> new ArrayList<>()).add(p);
        }
        List<List<ServerPlayerEntity>> blocks = new ArrayList<>(clanGroups.values());
        blocks.sort((a, b) -> b.size() - a.size());

        // ===== 第一轮：整块分配（块不可拆）=====
        // 每块放到"更缺人"的一侧（下限差额大者优先；缺额相同放人少的一侧保持平衡，再平局进红）；
        // 单侧放不下（上限）时放另一侧；双侧都放不下整块 → 记入待拆块（唯一允许拆散的情形之一）
        List<List<ServerPlayerEntity>> deferredBlocks = new ArrayList<>();
        List<ServerPlayerEntity> overflow = new ArrayList<>();
        for (List<ServerPlayerEntity> block : blocks) {
            boolean canRed = redOut.size() + block.size() <= redMax;
            boolean canBlue = blueOut.size() + block.size() <= blueMax;
            if (!canRed && !canBlue) {
                deferredBlocks.add(block);
                continue;
            }
            boolean toRed;
            if (canRed && canBlue) {
                int redNeed = Math.max(0, minRed - redOut.size());
                int blueNeed = Math.max(0, minBlue - blueOut.size());
                if (redNeed != blueNeed) {
                    toRed = redNeed > blueNeed;
                } else {
                    toRed = redOut.size() <= blueOut.size();
                }
            } else {
                toRed = canRed;
            }
            if (toRed) redOut.addAll(block);
            else blueOut.addAll(block);
        }

        // 无战队散人照旧交替补平衡（人少的一侧优先，遵守上限；两侧都满 → 溢出）
        for (ServerPlayerEntity player : loose) {
            if (redOut.size() < redMax && (redOut.size() <= blueOut.size() || blueOut.size() >= blueMax)) {
                redOut.add(player);
            } else if (blueOut.size() < blueMax) {
                blueOut.add(player);
            } else if (redOut.size() < redMax) {
                redOut.add(player);
            } else {
                overflow.add(player);
            }
        }

        // 待拆块（双侧上限都放不下整块，如 3 人战队遇 2 人上限）：逐人安置到
        // 尚有空间且更缺人的一侧——块内尽可能多的人同队（最小化拆散人数）
        for (List<ServerPlayerEntity> block : deferredBlocks) {
            for (ServerPlayerEntity player : block) {
                int redNeed = Math.max(0, minRed - redOut.size());
                int blueNeed = Math.max(0, minBlue - blueOut.size());
                if (redOut.size() < redMax && (redNeed >= blueNeed || blueOut.size() >= blueMax)) {
                    redOut.add(player);
                } else if (blueOut.size() < blueMax) {
                    blueOut.add(player);
                } else if (redOut.size() < redMax) {
                    redOut.add(player);
                } else {
                    overflow.add(player);
                }
            }
        }

        // 两队最低人数修正（块不可拆前提）：散人 → 整块迁移 → 最少拆分（详见 moveTowardsMin）
        moveTowardsMin(redOut, blueOut, minRed, redMax, minBlue);
        moveTowardsMin(blueOut, redOut, minBlue, blueMax, minRed);

        // 溢出玩家尝试塞进未满一队，塞不下则留在队列中等待下一轮（快速匹配场景）
        for (ServerPlayerEntity player : overflow) {
            if (redOut.size() < redMax && redOut.size() <= blueOut.size()) {
                redOut.add(player);
            } else if (blueOut.size() < blueMax) {
                blueOut.add(player);
            } else if (redOut.size() < redMax) {
                redOut.add(player);
            }
        }
    }

    /**
     * 【作用】两队最低人数修正（战队块不可拆前提）：从 {@code from} 队向 {@code to} 队移动成员，
     *         直至 {@code to} 达到其下限。移动优先级（拆散代价从低到高）：
     *         ① 无战队散人（0 拆分）→ ② 整块迁移（0 拆分，迁移后来源队仍不低于其下限且目标队不超上限）
     *         → ③ 从来源队最大块每次拆出 1 人（前两类不可行时的最小化拆散兜底）。
     *         来源队人数始终不低于 {@code fromMin}，目标队不超 {@code toMax}。
     * 【被谁使用】splitIntoTeams（服务端内部，分队后人数修正）。
     */
    private void moveTowardsMin(List<ServerPlayerEntity> to, List<ServerPlayerEntity> from,
                                int minTo, int toMax, int fromMin) {
        ClanManager cm = ClanManager.getInstance();

        // ① 移动来源队中的无战队散人（0 拆分）
        while (to.size() < minTo && from.size() > fromMin && to.size() < toMax) {
            ServerPlayerEntity looseMover = null;
            for (ServerPlayerEntity p : from) {
                if (cm.getClanByPlayer(p.getUuid()) == null) {
                    looseMover = p;
                    break;
                }
            }
            if (looseMover == null) break;
            from.remove(looseMover);
            to.add(looseMover);
        }

        // ② 整块迁移（0 拆分）：取可迁移的最小块（块大小 ≤ 来源队可让额度，且目标队不超上限）
        while (to.size() < minTo && from.size() > fromMin && to.size() < toMax) {
            int movable = from.size() - fromMin;
            List<ServerPlayerEntity> bestBlock = null;
            for (List<ServerPlayerEntity> g : groupByClan(from).values()) {
                if (g.size() <= movable && to.size() + g.size() <= toMax) {
                    if (bestBlock == null || g.size() < bestBlock.size()) bestBlock = g;
                }
            }
            if (bestBlock == null) break;
            from.removeAll(bestBlock);
            to.addAll(bestBlock);
        }

        // ③ 最少拆分：从来源队最大块每次拆出 1 人（1 人 = 1 个拆散代价），直至补足下限
        while (to.size() < minTo && from.size() > fromMin && to.size() < toMax) {
            List<ServerPlayerEntity> largest = null;
            for (List<ServerPlayerEntity> g : groupByClan(from).values()) {
                if (largest == null || g.size() > largest.size()) largest = g;
            }
            if (largest == null) break;
            ServerPlayerEntity mover = largest.get(0);
            from.remove(mover);
            to.add(mover);
        }
    }

    /** 按战队给队伍成员分组（无战队成员不入组；组内保持原队伍顺序）。 */
    private Map<Clan, List<ServerPlayerEntity>> groupByClan(List<ServerPlayerEntity> team) {
        Map<Clan, List<ServerPlayerEntity>> groups = new LinkedHashMap<>();
        for (ServerPlayerEntity p : team) {
            Clan c = ClanManager.getInstance().getClanByPlayer(p.getUuid());
            if (c != null) groups.computeIfAbsent(c, k -> new ArrayList<>()).add(p);
        }
        return groups;
    }

    /**
     * 【作用】超时强制开局：随机逐张尝试可用地图直接开局，全部失败则进入同模式补位流程。
     * 【被谁使用】tryQuickMatch（服务端内部，等待超过 quickTimeout 秒后调用）。
     */
    private void forceStartQuickMatch(List<UUID> players, String mode, Map<UUID, String> prefs, Boolean nameTagsShow) {
        // 优先找可用地图：随机顺序逐张尝试（避开单张地图人数要求过高导致的漏配）
        List<String> available = getAvailableMaps();
        Collections.shuffle(available);
        for (String mapId : available) {
            if (startQuickMatch(mapId, mode, players, false, prefs, nameTagsShow)) {
                return;
            }
        }

        // 所有地图都在使用或开局失败 → 按补位规则补位（限定同模式对局）；
        // 无法补位时玩家留在队列中等待下一轮超时重试（不发送误导性失败消息）
        tryReinforcement(players, mode);
    }

    // ==================== 战队聚组分队辅助 ====================

    /** 解析在线玩家（开局成功后才移出队列，避免开局失败导致玩家凭空脱离队列） */
    private List<ServerPlayerEntity> onlinePlayers(List<UUID> uuids, ServerWorld world) {
        List<ServerPlayerEntity> online = new ArrayList<>();
        for (UUID uuid : uuids) {
            ServerPlayerEntity player = world.getServer().getPlayerManager().getPlayer(uuid);
            if (player != null) online.add(player);
        }
        return online;
    }

    // 判断队伍（UUID 列表）中是否存在指定战队的成员
    private boolean hasClanUuids(Collection<UUID> team, Clan clan) {
        ClanManager cm = ClanManager.getInstance();
        for (UUID uuid : team) {
            if (cm.getClanByPlayer(uuid) == clan) return true;
        }
        return false;
    }

    // ==================== 队列成员操作（供 QueueManager 门面调用） ====================

    /** 该模式的快速队列是否包含指定玩家（仅查本模式队列，非跨队列查询） */
    boolean quickQueueContains(String mode, UUID uuid) {
        return quickQueueOf(mode).contains(uuid);
    }

    /** 将玩家加入该模式的快速队列 */
    void addQuickQueueMember(String mode, UUID uuid) {
        quickQueueOf(mode).add(uuid);
    }
}