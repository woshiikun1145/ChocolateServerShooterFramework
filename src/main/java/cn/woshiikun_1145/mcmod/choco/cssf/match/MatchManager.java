package cn.woshiikun_1145.mcmod.choco.cssf.match;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.api.MatchApi;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombInteractionManager;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombRoundManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.data.Clan;
import cn.woshiikun_1145.mcmod.choco.cssf.data.PlayerProfile;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.HudDataPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchStatusPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload.VoteHudEvent;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.EconomyManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.MachineCodeManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.MvpMusicManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.PlayerDataManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.World;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【作用】服务端对局核心管理器：创建/推进/结束对局会话（MatchSession），维护"玩家-会话"映射与对局内玩家状态（原点、游戏模式、竞技背包），负责胜负判定、结算恢复与 HUD/状态广播。
 * 【被谁使用】MatchScheduler#onSecondTick（每秒 tick）、QueueManager#startMatchFromQueue 与 QuickMatchEngine#reinforceInto（开局/补位）、EventListener（重生/断线/击杀判定）、VoteManager（加时/踢人/无人结算）、NetworkHandler（购买/HUD/队列状态）、ModCommands（管理命令）；同时作为 MatchApi 的实现供外部 API 调用。均为服务端。
 */
public class MatchManager implements MatchApi {
    private static MatchManager instance;

    /** 已警告过非法/缺失的维度 ID，避免重复刷 warn 日志 */
    private static final Set<String> warnedDimensions = ConcurrentHashMap.newKeySet();

    // 本局名牌隐藏投票时长（毫秒）：对局开始发起，到期由 tick 结算（同意票 > 反对票 → 本局隐藏名牌）
    private static final long NAME_TAGS_VOTE_DURATION_MILLIS = 30_000L;

    // ==================== 调试：比赛信息栏强制显示 ====================
    /** 调试开关（/cssf debug match_info_hud <t|f>）：开启后仅目标玩家（执行命令的管理员）
     *  收到首个活跃对局的 HUD，不影响其他玩家的客户端显示 */
    private volatile boolean matchHudForced = false;
    /** 强制显示的目标玩家 UUID：开启时为执行命令的玩家，关闭时置 null */
    private volatile UUID matchHudForcedPlayer = null;
    /** 清空 HUD 包（inGame=false，mapName 空、花名册空）：强制显示关闭时复位客户端 HUD */
    private static final HudDataPayload IDLE_HUD_PAYLOAD = new HudDataPayload("", 0, 0, 0, false, 0, "[]", "{}");
    /** 无活跃对局时的调试预览 HUD（inGame=true 仅中央计分板：地图名"HUD 调试预览"+ 0:0 + 90 秒倒计时，
     *  保证强制显示在任何时刻都有可见反馈；花名册为空 → 不渲染两侧队伍卡片） */
    private static final HudDataPayload DEMO_HUD_PAYLOAD = new HudDataPayload("HUD DEBUG", 0, 0, 90, true, 2, "[]", "{}");

    // 会话 ID -> 对局会话（含已结束、等待清理的会话）
    private final Map<String, MatchSession> activeSessions;
    // 玩家 UUID -> 所在对局会话 ID（判断玩家是否在对局的核心索引）
    private final Map<UUID, String> playerSessionMap;
    // 玩家 UUID -> 进入对局前的游戏模式（结算/被踢时恢复）
    private final Map<UUID, GameMode> playerOriginalGameMode;
    // 观察者 UUID -> 所观战的会话 ID（观察者不入 playerSessionMap，保证购买/投票/安拆包等
    // 按 getPlayerSession 的服务端校验对观察者天然拒绝）
    private final Map<UUID, String> observerSessionMap;
    // 观察者断线时未完成恢复的原游戏模式（uuid → 模式；原点由 OriginManager 持久保留，
    // 重连进服时 restorePendingSpectator 补恢复，防止滞留旁观模式）
    private final Map<UUID, GameMode> pendingObserverRestores;
    // 地图 ID -> 上次对局结束时间戳（用于地图冷却判定）
    private final Map<String, Long> mapEndTime;

    private MatchManager() {
        this.activeSessions = new ConcurrentHashMap<>();
        this.playerSessionMap = new ConcurrentHashMap<>();
        this.playerOriginalGameMode = new ConcurrentHashMap<>();
        this.observerSessionMap = new ConcurrentHashMap<>();
        this.pendingObserverRestores = new ConcurrentHashMap<>();
        this.mapEndTime = new ConcurrentHashMap<>();
    }

    // 单例获取（服务端调度器/队列/引擎/监听器/网络层/命令共用）
    public static MatchManager getInstance() {
        if (instance == null) {
            instance = new MatchManager();
        }
        return instance;
    }

    // ==================== API 实现 ====================

    /**
     * 【作用】查询玩家当前对局状态快照（地图名、剩余秒数、双方击杀数、所处阶段），不在对局时返回全零默认值。
     * 【被谁使用】MatchApi 接口实现（外部 API 入口，项目内暂无直接调用方）；服务端。
     */
    @Override
    public MatchStatus getCurrentMatchStatus(UUID playerUuid) {
        MatchSession session = getPlayerSession(playerUuid);
        if (session == null) {
            return new MatchStatus("", 0, 0, 0, false, false);
        }
        return new MatchStatus(
                session.getMapName(),
                session.getRemainingSeconds(),
                session.getRedKills(),
                session.getBlueKills(),
                session.getPhase() == MatchSession.GamePhase.PREPARING,
                session.getPhase() == MatchSession.GamePhase.FIGHTING
        );
    }

    /**
     * 【作用】判断玩家是否正处于某场对局中。
     * 【被谁使用】QueueManager#joinQueue/#joinQuickQueue（入队拦截）、ModCommands queue 命令（状态提示）；MatchApi 接口实现（外部 API 入口）；服务端。
     */
    @Override
    public boolean isInGame(UUID playerUuid) {
        return playerSessionMap.containsKey(playerUuid);
    }

    /**
     * 【作用】查询玩家所在对局的击杀数据（双方队伍总击杀，并按玩家阵营换算己方/敌方击杀）。
     * 【被谁使用】MatchApi 接口实现（外部 API 入口，项目内暂无直接调用方）；服务端。
     */
    @Override
    public KillsData getKillsData(UUID playerUuid) {
        MatchSession session = getPlayerSession(playerUuid);
        if (session == null) {
            return new KillsData(0, 0, 0, 0);
        }
        int playerKills = session.getPlayerTeam(playerUuid) == 1 ?
                session.getRedKills() : session.getBlueKills();
        int playerDeaths = session.getPlayerTeam(playerUuid) == 1 ?
                session.getBlueKills() : session.getRedKills();
        return new KillsData(
                session.getRedKills(),
                session.getBlueKills(),
                playerKills,
                playerDeaths
        );
    }

    // ==================== 玩家映射操作 ====================

    /**
     * 【作用】将对局中被移出的玩家移出会话映射，并同步清理其头顶名字前缀计分板队伍。
     *         被移出的玩家已不在 session 的红/蓝队伍集合中，endMatch 的 clearNameTagTeams
     *         （按 getAllPlayers 遍历）覆盖不到此人，必须在移除时同步清理，
     *         否则其 c+12hex 队伍残留 scoreboard.dat，玩家重进服仍带 [T]/[红][蓝] 前缀直到重启。
     * 【被谁使用】VoteManager（投票踢出目标）、BombRoundManager（重连超时移出对局）；仅服务端。
     */
    public void removePlayerFromSession(UUID playerUuid) {
        playerSessionMap.remove(playerUuid);
        // 【作用】对局中被移出会话的玩家不参与整场结束的逐会话前缀清理，此处同步移除其专属队伍
        clearNameTagTeam(playerUuid);
    }

    // 返回玩家-会话映射的只读视图（项目内暂无调用方）
    public Map<UUID, String> getPlayerSessionMapView() {
        return Collections.unmodifiableMap(playerSessionMap);
    }

    // ==================== 对局生命周期 ====================

    /** @return 开局是否成功（失败时调用方应保留玩家在队列中）
     * 【被谁使用】兼容旧签名的重载，项目内当前无调用方（实际开局均走下方 4 参版本）；服务端。
     */
    public boolean startMatch(String mapId, List<ServerPlayerEntity> redPlayers, List<ServerPlayerEntity> bluePlayers) {
        // 兼容旧签名（命令/API 调用方）：固定按竞技模式开局
        return startMatch(mapId, true, redPlayers, bluePlayers);
    }

    public boolean startMatch(String mapId, boolean competitive, List<ServerPlayerEntity> redPlayers, List<ServerPlayerEntity> bluePlayers) {
        // 兼容旧签名：无队伍偏好与名牌预决定（命令/API 调用方），名牌按开局后投票流程；
        // 天气走地图配置（无会话覆盖）
        return startMatch(mapId, competitive, redPlayers, bluePlayers, null, null, null);
    }

    /**
     * 【作用】创建对局（QueueManager#startMatchFromQueue 开局路径专用）：
     *         校验地图/出生点/包点/冷却/占用后建立会话，写入名牌投票结果与天气投票结果。
     * @param competitive true=竞技模式（存/清背包、发默认装备、可用商店、允许友伤），false=休闲
     * @param teamPrefs   玩家偏爱队伍（uuid → "T"/"CT"/"NONE"）；爆破图且非空时预指定红队=T 方
     *                    （分队算法已按偏好预放置），回合状态机跳过随机攻防；null/死亡竞赛图忽略
     * @param nameTagsShow 名牌投票预决定结果（true=显示 / false=隐藏 / null=未预决定，
     *                    保持开局后 30 秒名牌投票流程）
     * @param weatherOverride 天气投票结果（"DEFAULT"=本局强制跟随真实天气；"CLEAR"/"RAIN"/
     *                       "THUNDER"/"SNOW"=会话覆盖天气；null=本局走地图配置）
     * @return 开局是否成功（失败时调用方应保留玩家在队列中）
     */
    public boolean startMatch(String mapId, boolean competitive, List<ServerPlayerEntity> redPlayers, List<ServerPlayerEntity> bluePlayers,
                              java.util.Map<UUID, String> teamPrefs, Boolean nameTagsShow, String weatherOverride) {
        // 【作用】校验地图配置存在且已启用，否则拒绝开局
        MapConfig config = ConfigManager.getInstance().getMap(mapId);
        if (config == null || !config.isEnabled()) {
            Cssf.LOGGER.warn("[CSSF - MatchManager] Map {} is not enabled or not found", mapId);
            return false;
        }

        // 【作用】校验双方出生点非空：手改 maps.json 可绕过保存校验产生空/缺失出生点的地图，
        // 否则 setupPlayer 会把玩家传送到世界原点（getRandomSpawn 对空列表返回 BlockPos.ORIGIN）
        if (config.getRedSpawns() == null || config.getRedSpawns().isEmpty()
                || config.getBlueSpawns() == null || config.getBlueSpawns().isEmpty()) {
            Cssf.LOGGER.warn("[CSSF - MatchManager] Map {} has empty red/blue spawns, refusing to start match", mapId);
            return false;
        }

        // 【作用】爆破图必须配置至少一个包点（C4 无处可安放则回合无法进行）
        if (config.isBombMap() && config.getBombsites().isEmpty()) {
            Cssf.LOGGER.warn("[CSSF - MatchManager] Bomb map {} has no bombsites, refusing to start match", mapId);
            return false;
        }

        // 【作用】检查地图冷却期：上一局结束未满配置冷却秒数时拒绝开局
        Long endTime = mapEndTime.get(mapId);
        if (endTime != null) {
            long cooldown = config.getCooldownSeconds() * 1000L;
            if (System.currentTimeMillis() - endTime < cooldown) {
                Cssf.LOGGER.debug("[CSSF - MatchManager] Map {} is in cooldown", mapId);
                return false;
            }
        }

        // 【作用】同一地图已有未结束的对局时拒绝开局（先到先得）
        for (MatchSession session : activeSessions.values()) {
            if (session.getMapName().equals(mapId) && session.getPhase() != MatchSession.GamePhase.ENDED) {
                Cssf.LOGGER.warn("[CSSF - MatchManager] Map {} already has an active session", mapId);
                return false;
            }
        }

        // 【作用】双方名单中任一玩家已在其他对局时拒绝，防止重复入局
        for (ServerPlayerEntity p : redPlayers) {
            if (playerSessionMap.containsKey(p.getUuid())) {
                Cssf.LOGGER.warn("[CSSF - MatchManager] Player {} is already in a match", p.getName());
                return false;
            }
        }
        for (ServerPlayerEntity p : bluePlayers) {
            if (playerSessionMap.containsKey(p.getUuid())) {
                Cssf.LOGGER.warn("[CSSF - MatchManager] Player {} is already in a match", p.getName());
                return false;
            }
        }

        // 【作用】创建会话并登记双方玩家：入会话名单、建立玩家映射、保存原点/游戏模式（竞技模式另存背包）
        MatchSession session = new MatchSession(mapId);
        // 模式来自匹配队列选择
        session.setCompetitive(competitive);

        for (ServerPlayerEntity player : redPlayers) {
            session.getRedPlayers().add(player.getUuid());
            playerSessionMap.put(player.getUuid(), session.getSessionId());
            OriginManager.saveOrigin(player);
            playerOriginalGameMode.putIfAbsent(player.getUuid(), player.interactionManager.getGameMode());
            // 竞技模式保存背包；休闲爆破同样存快照（2026-11-12：死亡玩家回合开始被清包换
            // 默认装备，整场结束恢复进对局时的真实背包——休闲死亡竞赛不动背包，死亡掉落原版处理）
            if (competitive) {
                InventoryManager.getInstance().setCompetitive(player.getUuid(), true);
            }
            if (competitive || config.isBombMap()) {
                InventoryManager.getInstance().saveInventory(player);
            }
        }
        for (ServerPlayerEntity player : bluePlayers) {
            session.getBluePlayers().add(player.getUuid());
            playerSessionMap.put(player.getUuid(), session.getSessionId());
            OriginManager.saveOrigin(player);
            playerOriginalGameMode.putIfAbsent(player.getUuid(), player.interactionManager.getGameMode());
            if (competitive) {
                InventoryManager.getInstance().setCompetitive(player.getUuid(), true);
            }
            if (competitive || config.isBombMap()) {
                InventoryManager.getInstance().saveInventory(player);
            }
        }

        // 【作用】计时制地图：按配置初始化剩余秒数
        if (config.getWinCondition() == MapConfig.WinCondition.TIMER) {
            session.setRemainingSeconds(config.getMaxDuration());
        }

        // 【作用】爆破图阵营偏好：有玩家明确偏爱 T/CT 时预指定红队 = T 方（分队算法已把
        //        T 偏好玩家放入红队、CT 偏好放入蓝队），回合状态机跳过随机攻防（半场照常轮换）
        boolean prefsGiven = teamPrefs != null && !teamPrefs.isEmpty();
        if (config.isBombMap() && prefsGiven) {
            session.setTTeam(1);
            session.markTTeamPreAssigned();
        }

        // 【作用】写入本局天气投票结果（开局天气投票不通过时为 "DEFAULT"=覆盖地图配置跟随真实；
        //        通过时为配置快照值；null=地图未配置天气，本局走地图配置——随 HUD extraJson 下发）
        session.setWeatherOverride(weatherOverride);

        // 【作用】进入准备阶段并注册会话，此后由 tick 按秒推进
        session.setPhase(MatchSession.GamePhase.PREPARING);

        int prepareTime = config.getPrepareTime();
        // 钳制非法配置：prepareTime <= 0 会让 tickPreparing 永远无法进入 FIGHTING，对局卡死
        if (prepareTime < 1) prepareTime = 1;
        session.setPrepCounter(prepareTime);

        activeSessions.put(session.getSessionId(), session);

        // 【作用】广播开局预告并立即执行全体玩家的对局初始化
        broadcastMatchStatus(session, MatchStatusPayload.StatusType.MATCH_STARTING,
                LangUtil.trs("cssf.msg.match.starting_countdown", config.getDisplayName(), prepareTime));

        // 【作用】无机器码进局警告（用户规格：机器码获取失败的玩家仍可正常游戏，
        //        但进入对局时向对局全员公屏警告）
        warnNoMachineCode(session);

        // 【作用】本局名牌显示：匹配成功流程已预决定结果时直接生效（跳过开局后投票）；
        //        未预决定（null，如快速匹配开局路径）保持原开局后 30 秒 F7/F8 投票流程
        if (nameTagsShow != null) {
            session.setHideNameTags(!nameTagsShow);
            broadcastMatchStatus(session, MatchStatusPayload.StatusType.VOTE_RESULT,
                    nameTagsShow ? LangUtil.trs("cssf.msg.match.nametags_show") : LangUtil.trs("cssf.msg.match.nametags_hide"));
        } else {
            session.setNameTagsVoteActive(true);
            session.setNameTagsVoteDeadlineMillis(System.currentTimeMillis() + NAME_TAGS_VOTE_DURATION_MILLIS);
            broadcastMatchStatus(session, MatchStatusPayload.StatusType.VOTE_STARTED,
                    LangUtil.trs("cssf.msg.match.nametags_vote_msg"));
            // 【作用】名牌投票 HUD 发起（CS2 风格左侧滑入面板，与聊天播报叠加）
            broadcastNameTagsVoteHud(session, VoteHudEvent.START, -1);
        }

        if (config.isBombMap()) {
            // 爆破图：回合状态机负责每回合初始化（阵营出生点/每回合装备/冻结/C4 指派），
            // 不走死亡竞赛对局的整场一次 setupPlayer
            session.setBombMode(true);
            BombRoundManager.getInstance().startFirstRound(session, config);
        } else {
            prepareMatch(session);
        }

        // 【作用】对局开始推送队列快照：队列页对应地图即时切换为"对局进行中"并出现观战入口
        NetworkHandler.pushQueueStatusToSubscribers();

        Cssf.LOGGER.info("[CSSF - MatchManager] Started match on {} with {} players", mapId, session.getTotalPlayers());
        return true;
    }

    /** 地图是否处于对局结束后的冷却期（冷却未过期的地图不可用于快速匹配）
     * 【被谁使用】QuickMatchEngine#getAvailableMaps（筛选候选地图）、QueueManager#buildQueueStatusJson（队列页状态）；服务端。
     */
    public boolean isMapInCooldown(String mapId) {
        Long endTime = mapEndTime.get(mapId);
        if (endTime == null) return false;
        MapConfig config = ConfigManager.getInstance().getMap(mapId);
        long cooldown = config != null ? config.getCooldownSeconds() * 1000L : 0L;
        return System.currentTimeMillis() - endTime < cooldown;
    }

    /** 按地图配置解析对局维度；解析失败或世界不存在时回退主世界（每个非法维度仅 warn 一次）
     * 【被谁使用】setupPlayer（服务端内部，确定玩家传送的目标维度）。
     */
    private ServerWorld resolveMatchWorld(MinecraftServer server, MapConfig config) {
        String dimensionId = config.getDimension();
        try {
            ServerWorld world = server.getWorld(RegistryKey.of(RegistryKeys.WORLD, Identifier.of(dimensionId)));
            if (world != null) {
                return world;
            }
        } catch (Exception e) {
            // 无效 ID，走回退并警告
        }
        if (warnedDimensions.add(dimensionId)) {
            Cssf.LOGGER.warn("[CSSF - MatchManager] Dimension '{}' of map {} is invalid or missing, falling back to overworld",
                    dimensionId, config.getId());
        }
        return server.getWorld(ServerWorld.OVERWORLD);
    }

    /**
     * 公共方法：为单个玩家设置对局初始化（传送、清包、装备、游戏模式）
     * 供正常开局和快速补位复用
     * 【被谁使用】prepareMatch（开局初始化）、registerAndSetupPlayer（补位登记后初始化）、handleRespawn（重生复位）；均服务端内部调用。
     */
    public void setupPlayer(MatchSession session, ServerPlayerEntity player) {
        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        if (config == null) return;

        // 【作用】缓存玩家名（HUD 花名册在玩家离线后仍能显示其卡片名）
        session.recordPlayerName(player.getUuid(), player.getName().getString());

        int team = session.getPlayerTeam(player.getUuid());
        BlockPos spawnPos;
        if (team == 1) {
            spawnPos = config.getRandomRedSpawn();
        } else if (team == 2) {
            spawnPos = config.getRandomBlueSpawn();
        } else {
            // 未分配队伍，忽略
            return;
        }

        MinecraftServer server = Cssf.getServer();
        ServerWorld world = server != null ? resolveMatchWorld(server, config) : player.getServerWorld();
        // 传送
        player.teleport(world, spawnPos.getX() + 0.5, spawnPos.getY() + 1, spawnPos.getZ() + 0.5,
                player.getYaw(), player.getPitch());

        // 设置游戏模式（冒险模式，防止破坏）
        player.changeGameMode(GameMode.ADVENTURE);

        // 清空背包并发放装备：爆破图（仅补位路径会走到此处——开局回合初始化负责首发玩家）
        // 按回合初始化同口径初始化（本图默认装备+满血+拆弹装备 tag，修复补位玩家保留原背包
        // 参战）；竞技死亡竞赛按全局默认装备；休闲死亡竞赛不干预背包（与开局一致）
        if (session.isBombMode()) {
            BombRoundManager.applyRoundInit(session, player, config, true);
        } else if (session.isCompetitive()) {
            InventoryManager.getInstance().setupCompetitiveGear(player);
        }

        Cssf.LOGGER.debug("[CSSF - MatchManager] Setup player {} for match {}", player.getName(), session.getSessionId());
    }

    /**
     * 公共方法：登记补位玩家并完成对局初始化。
     * 与 startMatch 中对首发玩家的处理一致：登记会话、保存原位置/游戏模式（竞技模式另保存背包），再执行 setupPlayer。
     * 供快速匹配补位路径复用。
     * 【被谁使用】QuickMatchEngine#reinforceInto（快速匹配补位入口）；服务端。
     */
    public void registerAndSetupPlayer(MatchSession session, ServerPlayerEntity player) {
        UUID uuid = player.getUuid();
        playerSessionMap.put(uuid, session.getSessionId());
        OriginManager.saveOrigin(player);
        playerOriginalGameMode.putIfAbsent(uuid, player.interactionManager.getGameMode());
        // 竞技模式与休闲爆破保存背包（2026-11-12：休闲爆破死亡玩家回合开始被清包换默认装备，
        // 整场结束恢复真实背包）；休闲死亡竞赛不动背包（死亡掉落原版处理）
        if (session.isCompetitive() || session.isBombMode()) {
            InventoryManager.getInstance().saveInventory(player);
            if (session.isCompetitive()) {
                InventoryManager.getInstance().setCompetitive(uuid, true);
            }
        }
        setupPlayer(session, player);
        // 【作用】补位玩家进局时的无机器码公屏警告（与开局警告同口径）
        warnNoMachineCode(session);
    }

    /**
     * 玩家在对局中死亡重生后调用：对局未结束时传送回其队伍的配置出生点（含维度），
     * 并重置冒险模式与竞技装备，直到对局结束为止。
     * 对局已结束/已不在对局时：补做结算瞬间因死亡被跳过的恢复（原点/背包/原游戏模式，
     * 见 restoreAllPlayers）；无任何待恢复状态（无快照且无原模式映射）时为无操作，不影响普通重生。
     * 【被谁使用】EventListener 玩家重生事件（服务端）。
     */
    public void handleRespawn(ServerPlayerEntity player) {
        UUID uuid = player.getUuid();
        MatchSession session = getPlayerSession(uuid);
        if (session != null && session.getPhase() != MatchSession.GamePhase.ENDED) {
            if (session.isBombMode()) {
                // 爆破对局：战斗中重生 = 旁观者；冻结阶段重生 = 恢复冒险模式（回合初始化负责其余）
                BombRoundManager.getInstance().handleRespawn(player, session);
                return;
            }
            setupPlayer(session, player);
            return;
        }

        // 结算时因死亡跳过恢复的玩家在此补做（休闲对局无快照，仅恢复原点与原游戏模式）
        if (InventoryManager.getInstance().hasSavedInventory(uuid)
                || playerOriginalGameMode.containsKey(uuid)) {
            OriginManager.restoreOrigin(player);
            InventoryManager.getInstance().restoreInventory(player); // 无快照时内部直接返回 false
            GameMode originalMode = playerOriginalGameMode.remove(uuid);
            if (originalMode != null) {
                player.changeGameMode(originalMode);
            }
        }
    }

    /**
     * 【作用】开局准备：对会话全体在线玩家执行初始化（传送/游戏模式/装备），离线玩家跳过。
     * 【被谁使用】startMatch（服务端内部，会话创建后调用）。
     */
    private void prepareMatch(MatchSession session) {
        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = getPlayer(uuid);
            if (player != null) {
                setupPlayer(session, player);
            } else {
                Cssf.LOGGER.debug("[CSSF - MatchManager] Player {} is offline during prepare, skipping", uuid);
            }
        }
        Cssf.LOGGER.debug("[CSSF - MatchManager] Prepared match {}", session.getSessionId());
    }

    /**
     * 【作用】无机器码进局警告（用户规格）：会话内存在未上报机器码的玩家（未装本模组、
     *         客户端采集失败或上报时未就绪）时，向公屏（全体在线玩家聊天栏）广播一次警告，
     *         多人合并为一条消息避免刷屏。开局与补位进局共用。
     * 【被谁使用】startMatch（开局预告广播后）、registerAndSetupPlayer（补位进局）。仅服务端。
     */
    public void warnNoMachineCode(MatchSession session) {
        MachineCodeManager codes = MachineCodeManager.getInstance();
        List<String> names = new ArrayList<>();
        for (UUID uuid : session.getAllPlayers()) {
            if (!codes.getCode(uuid).isEmpty()) continue;
            names.add(session.getPlayerNameOrDefault(uuid));
        }
        if (names.isEmpty()) return;
        // 公屏广播（全体在线玩家）：被警告玩家可能未装模组，仅对局内广播无法触达其本人以外
        String message = LangUtil.trs("cssf.msg.ban.no_machine_code_warn", String.join("§7、§f", names));
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            p.sendMessage(Text.literal(message), false);
        }
    }

    // 按 UUID 查找在线玩家实体（服务端内部工具方法）
    private ServerPlayerEntity getPlayer(UUID uuid) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return null;
        return server.getPlayerManager().getPlayer(uuid);
    }

    // ==================== Tick 逻辑 ====================

    /**
     * 【作用】对局主循环：按秒推进所有活跃会话（准备倒计时/战斗阶段判定），清理超时的已结束会话并广播 HUD。
     * 【被谁使用】MatchScheduler#onSecondTick（服务端每秒调用一次）。
     */
    public void tick() {
        // 【作用】遍历会话快照，避免遍历期间移除会话引发并发修改
        for (Map.Entry<String, MatchSession> entry : new HashMap<>(activeSessions).entrySet()) {
            MatchSession session = entry.getValue();
            // 【作用】已结束会话保留 30 秒供查询，超时后从活跃表移除
            if (session.getPhase() == MatchSession.GamePhase.ENDED) {
                if (session.getElapsedMillis() > 30000) {
                    activeSessions.remove(entry.getKey());
                }
                continue;
            }

            // 【作用】暂停中：冻结对局推进（回合/倒计时/名牌投票等全部停走），仅推进暂停
            //        倒计时与断线超时清算；HUD 照常每秒下发（客户端时间位显示暂停剩余时间）
            if (session.isPaused()) {
                PauseManager.getInstance().tickPaused(session);
                broadcastHudData(session);
                continue;
            }

            // 【作用】名牌隐藏投票到期结算：放在 tick 的会话循环内而非 tickPreparing——
            //        爆破对局的准备（冻结）阶段由 BombRoundManager.tick 推进不经 tickPreparing，
            //        且准备时长短于投票时长时对局可能已进入战斗阶段，两处都会错过
            settleNameTagsVote(session);

            // 【作用】按阶段推进对局，并向全体玩家推送最新 HUD 快照
            if (session.isBombMode()) {
                // 爆破对局：回合状态机接管（多回合/攻防转换/重连宽限）
                MapConfig bombConfig = ConfigManager.getInstance().getMap(session.getMapName());
                if (bombConfig != null) {
                    BombRoundManager.getInstance().tick(session, bombConfig);
                    // 订阅制商店推送：购买窗口状态翻转瞬间向全员下发（替代客户端轮询）
                    EconomyManager.getInstance().checkWindowFlip(session, bombConfig);
                }
            } else {
                switch (session.getPhase()) {
                    case PREPARING -> tickPreparing(session);
                    case FIGHTING -> tickFighting(session);
                    default -> {}
                }
            }

            broadcastHudData(session);
        }

        // 【作用】调试强制显示比赛信息栏：向未在对局中的在线玩家广播首个活跃对局的 HUD；
        //        全部对局结束时发一次清空包复位其 HUD
        if (matchHudForced) {
            broadcastForcedHudData();
        }
    }

    /**
     * 【作用】准备阶段每秒倒计时，归零后切入战斗阶段并广播开局消息。
     * 【被谁使用】tick（服务端内部，PREPARING 阶段每秒调用）。
     */
    private void tickPreparing(MatchSession session) {
        int prep = session.getPrepCounter() - 1;
        session.setPrepCounter(prep);

        if (prep > 0) {
            broadcastMatchStatus(session, MatchStatusPayload.StatusType.COUNTDOWN,
                    LangUtil.trs("cssf.msg.match.preparing", prep));
        } else if (prep == 0) {
            session.setPhase(MatchSession.GamePhase.FIGHTING);
            broadcastMatchStatus(session, MatchStatusPayload.StatusType.MATCH_STARTING,
                    LangUtil.trs("cssf.msg.match.game_start"));
            Cssf.LOGGER.info("[CSSF - MatchManager] Match {} entered FIGHTING phase", session.getSessionId());
        }
    }

    /**
     * 【作用】名牌显示投票到期结算：投票进行中且已过截止时间时关闭投票并按票数判定——
     *         【修改】语义反转：同意票 > 反对票 → 本局对全体玩家【显示】名牌；
     *         否则（含超时无人投票）本局隐藏名牌（默认态）。结果经 broadcastMatchStatus 播报，
     *         并随下一次 HUD 快照（extraJson 的 nameTagsHidden 字段）下发客户端。
     *         每场对局仅开始时投一次，结算后投票关闭。
     * 【被谁使用】tick（每秒对每个活跃会话调用）。仅服务端。
     */
    private void settleNameTagsVote(MatchSession session) {
        if (!session.isNameTagsVoteActive()) return;
        if (System.currentTimeMillis() < session.getNameTagsVoteDeadlineMillis()) return;
        // 【修改】30 秒到期结算：同意 > 反对即通过=显示名牌（未投票视为反对）；
        //         若投票期间已提前满足条件（见 handleNameTagsVote）则不会走到这里
        concludeNameTagsVote(session, session.getNameTagsVoteYes() > session.getNameTagsVoteNo());
    }

    /**
     * 【作用】结束名牌显示投票并生效结果（提前过半结算与超时到期结算的共用动作）：
     *         关闭投票、写入 hideNameTags（语义保持 true=隐藏：【修改】通过=显示即置 false，
     *         未通过=隐藏置 true）、经 broadcastMatchStatus 播报结果、发投票 HUD END 并写日志。
     * 【被谁使用】settleNameTagsVote（到期）、handleNameTagsVote（提前过半/全员投完）。仅服务端。
     */
    private void concludeNameTagsVote(MatchSession session, boolean passed) {
        session.setNameTagsVoteActive(false);
        // 【修改】语义反转：投票通过 = 本局显示名牌（hideNameTags=false）；未通过 = 隐藏（默认态）
        session.setHideNameTags(!passed);
        broadcastMatchStatus(session, MatchStatusPayload.StatusType.VOTE_RESULT,
                passed ? LangUtil.trs("cssf.msg.match.nametags_show") : LangUtil.trs("cssf.msg.match.nametags_hide"));
        // 【作用】名牌投票 HUD 结束（附结果，客户端滑出面板）
        broadcastNameTagsVoteHud(session, VoteHudEvent.END, passed ? 1 : 0);
        Cssf.LOGGER.info("[CSSF - MatchManager] Name-tag vote settled for match {}: {} ({} yes / {} no)",
                session.getSessionId(), passed ? "SHOW" : "HIDE",
                session.getNameTagsVoteYes(), session.getNameTagsVoteNo());
    }

    /**
     * 【作用】处理本局名牌显示投票的一票（F7 同意 / F8 反对，复用现有投票按键与 C2S 包）：
     *         首票有效计入票数并向投票者回执当前进度；重复投票提示拒绝。
     *         计票后即时判定提前结算，不干等 30 秒——
     *         ① 同意票超过全体对局玩家半数且同意 ≥ 2 人：反对票已无法翻盘，立即通过（=显示名牌）并生效；
     *         ② 全员投完（同意+反对 ≥ 总人数）：票型已定，立即按多数判定。
     * 【被谁使用】NetworkHandler 的 VOTE_YES/VOTE_NO 会话内路由（无踢人/加时投票进行中、
     *           名牌投票进行中时）。仅服务端。
     */
    public void handleNameTagsVote(MatchSession session, ServerPlayerEntity player, boolean agree) {
        if (!session.markNameTagsVoted(player.getUuid())) {
            player.sendMessage(LangUtil.tr("cssf.msg.match.already_voted"), false);
            return;
        }
        session.addNameTagsVote(player.getUuid(), agree);
        player.sendMessage(LangUtil.tr("cssf.msg.match.nametags_vote_recorded",
                session.getNameTagsVoteYes(), session.getNameTagsVoteNo()), false);
        int total = session.getAllPlayers().size();
        int yes = session.getNameTagsVoteYes();
        // 提前结算①：同意过半（> total/2）且同意 ≥ 2 → 直接通过（=本局显示名牌）
        if (yes >= 2 && yes > total / 2) {
            concludeNameTagsVote(session, true);
            return;
        }
        // 提前结算②：全员已表态 → 按多数判定
        if (session.getNameTagsVoteYes() + session.getNameTagsVoteNo() >= total) {
            concludeNameTagsVote(session, yes > session.getNameTagsVoteNo());
            return;
        }
        // 【作用】名牌投票 HUD 计票更新（票数/本人票态逐玩家定向下发）
        broadcastNameTagsVoteHud(session, VoteHudEvent.UPDATE, -1);
    }

    // 名牌投票 HUD 的 voteId（每场对局唯一，客户端按此区分面板）
    private static String nameTagsVoteHudId(MatchSession session) {
        return session.getSessionId() + ":NAMETAG";
    }

    /**
     * 【作用】向对局全员定向广播名牌投票 HUD 包（START 发起 / UPDATE 计票 / END 结束附结果）。
     *         myVote 按玩家从 nameTagsVoteChoices 定向解析（END 时 resultOverride 传 1/0 作 myVote 占位，
     *         通过=1、未通过=0，客户端仅在 END 事件读取 passed 字段）。
     * 【被谁使用】startMatch（START）、handleNameTagsVote（UPDATE）、concludeNameTagsVote（END）。仅服务端。
     */
    private void broadcastNameTagsVoteHud(MatchSession session, VoteHudEvent event, int resultOverride) {
        VoteHudPayload template = new VoteHudPayload(
                event,
                nameTagsVoteHudId(session),
                LangUtil.trs("cssf.msg.match.nametags_hud_title"),
                LangUtil.trs("cssf.msg.match.hud_source_matchmaking"),
                session.getNameTagsVoteYes(),
                session.getNameTagsVoteNo(),
                // 剩余秒数：投票中按截止时间换算；END 事件为 0
                event == VoteHudEvent.END ? 0
                        : (int) Math.max(0, (session.getNameTagsVoteDeadlineMillis() - System.currentTimeMillis()) / 1000L),
                resultOverride,
                event == VoteHudEvent.END && resultOverride == 1);
        NetworkHandler.sendVoteHudTo(session.getAllPlayers(),
                uuid -> {
                    Boolean choice = session.getNameTagsVoteChoice(uuid);
                    return choice == null ? -1 : (choice ? 1 : 0);
                },
                template);
    }

    /**
     * 【作用】战斗阶段每秒判定：胜利条件检查、计时制倒计时与平局/加时处理、对局边界检查。
     * 【被谁使用】tick（服务端内部，FIGHTING 阶段每秒调用）。
     */
    private void tickFighting(MatchSession session) {
        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        if (config == null) return;

        checkWinCondition(session, config);

        // KILLS 制结算在本 tick 已结束对局时，不再对已恢复原点的玩家执行边界判定，
        // 避免出生点处决与惩罚击杀
        if (session.getPhase() == MatchSession.GamePhase.ENDED) return;

        if (config.getWinCondition() == MapConfig.WinCondition.TIMER) {
            int remaining = session.getRemainingSeconds() - 1;
            session.setRemainingSeconds(Math.max(0, remaining));

            if (remaining <= 0) {
                // 加时投票进行中时等待投票结果，避免每秒重复触发 handleTimerEnd
                if (VoteManager.getInstance().hasActiveVote(session.getSessionId())) {
                    return;
                }
                handleTimerEnd(session, config);
                return;
            }
        }

        BoundaryChecker.checkBoundaries(session, config);
    }

    // ==================== 胜利检测 ====================

    /**
     * 【作用】KILLS 制胜利检测：任一队击杀数达到目标即结束对局并判胜。
     * 【被谁使用】tickFighting（服务端内部，每秒调用）。
     */
    private void checkWinCondition(MatchSession session, MapConfig config) {
        if (config.getWinCondition() == MapConfig.WinCondition.KILLS) {
            int target = config.getTargetKills();
            if (session.getRedKills() >= target) {
                endMatch(session, LangUtil.trs("cssf.msg.match.red_kills_win"), 1);
                return;
            }
            if (session.getBlueKills() >= target) {
                endMatch(session, LangUtil.trs("cssf.msg.match.blue_kills_win"), 2);
            }
        }
    }

    /**
     * 【作用】计时制时间截止结算：按击杀数判胜，平局时按地图规则（直接判平或加时投票）处理。
     * 【被谁使用】tickFighting（服务端内部，TIMER 图剩余秒数归零时调用）。
     */
    private void handleTimerEnd(MatchSession session, MapConfig config) {
        int redKills = session.getRedKills();
        int blueKills = session.getBlueKills();

        if (redKills > blueKills) {
            endMatch(session, LangUtil.trs("cssf.msg.match.time_red_win"), 1);
        } else if (blueKills > redKills) {
            endMatch(session, LangUtil.trs("cssf.msg.match.time_blue_win"), 2);
        } else {
            // 按地图配置的平局规则处理：DRAW 直接判平局，OVERTIME 走加时投票
            if (config.getTieRule() == MapConfig.TieRule.DRAW) {
                endMatch(session, LangUtil.trs("cssf.msg.match.time_draw"), 0);
            } else if (session.getOvertimeCount() < 5) {
                session.setOvertimeCount(session.getOvertimeCount() + 1);
                VoteManager.getInstance().startOvertimeVote(session);
            } else {
                endMatch(session, LangUtil.trs("cssf.msg.match.overtime_draw"), 0);
            }
        }
    }

    // ==================== 结束对局 ====================

    /**
     * 【作用】结束对局：先置 ENDED（防结算异常导致 tick 每秒重试）→ 记录地图冷却起点、广播结算消息、
     *         按胜负更新玩家战绩、恢复全员原点/背包/游戏模式（逐玩家隔离，异常不中断收尾）、
     *         清理头顶前缀计分板队伍（必达）并清理会话映射，最后下发 HUD 清除包。
     * 【被谁使用】checkWinCondition/#handleTimerEnd/#onPlayerDisconnect（服务端内部）；VoteManager（加时投票未通过、踢人后单侧无人等结算）、ModCommands（管理员强制结束）；服务端。
     */
    public void endMatch(MatchSession session, String message, int winnerTeam) {
        if (session.getPhase() == MatchSession.GamePhase.ENDED) return;

        Cssf.LOGGER.info("[CSSF - MatchManager] Ending match {}: {}", session.getSessionId(), message);

        mapEndTime.put(session.getMapName(), System.currentTimeMillis());

        broadcastMatchStatus(session, MatchStatusPayload.StatusType.MATCH_ENDED, message);

        // 【作用】HUD 胜利横幅：整场结束显示 6 秒（爆破按 T/CT 称呼，死亡竞赛按红/蓝）
        String bannerText = session.isBombMode()
                ? (winnerTeam == session.getTTeam() ? LangUtil.trs("cssf.msg.match.banner_t_win")
                        : LangUtil.trs("cssf.msg.match.banner_ct_win"))
                : (winnerTeam == 1 ? LangUtil.trs("cssf.msg.match.banner_red_win")
                        : winnerTeam == 2 ? LangUtil.trs("cssf.msg.match.banner_blue_win")
                        : LangUtil.trs("cssf.msg.match.banner_match_end"));
        session.setBanner(winnerTeam, bannerText, LangUtil.trs("cssf.msg.match.banner_match_end"),
                System.currentTimeMillis() + 6000);

        // 【MVP 音乐】对局结算播报：死亡竞赛按全场击杀判定；爆破的最终回合 MVP 已改为
        // 回合结束后立即播报（2026-11-20 修改，不再在整场结算时二次播报）
        if (!session.isBombMode()) {
            MvpMusicManager.onNormalMatchEnd(session);
        }

        // 【作用】先置 ENDED 再结算：结算/恢复若抛异常，tick 不再每秒重试 endMatch——
        //        否则结算消息已广播但 phase 永远到不了 ENDED，前缀队伍永不清理（2026-11-12
        //        "死亡竞赛结束后不清理队伍"的根因）；失败不重试，异常经日志暴露
        session.setPhase(MatchSession.GamePhase.ENDED);
        // 历史战绩的对局时长：在重置 startTime 前采集（setStartTime 后 elapsed 归零）
        long matchDurationSeconds = Math.max(0, session.getElapsedMillis() / 1000);
        session.setStartTime(System.currentTimeMillis());

        // 结算时因死亡被跳过恢复的玩家：快照/原点/原游戏模式保留，待 AFTER_RESPAWN 补恢复
        Set<UUID> pendingRespawnRestore = new HashSet<>();
        boolean settlementFailed = false;
        try {
            updatePlayerProfiles(session, winnerTeam, matchDurationSeconds);
            pendingRespawnRestore = restoreAllPlayers(session);
        } catch (Throwable t) {
            // 【作用】结算/恢复失败不得中断收尾：保留全部原始游戏模式映射（死亡玩家
            //        重生补恢复仍能取到），不误清；前缀清理与对局收尾继续执行
            settlementFailed = true;
            Cssf.LOGGER.error("[CSSF - MatchManager] Settlement failed for match {}, forcing cleanup",
                    session.getSessionId(), t);
        }
        // 【作用】记录结算结果：失败标记供保护模式重启（/cssf debug restart_cssf）补结算
        //        ——对局已 ENDED 后 tick 不再重试，重启前的常规路径永远不会再恢复这些玩家
        session.setSettlementFailed(settlementFailed);

        // 头顶名字前缀清理（per-player 计分板队伍移除）：结算异常时也必达
        clearNameTagTeams(session);
        if (session.isBombMode()) {
            // 爆破对局：清理回合状态机的挂起结算标记等
            BombRoundManager.getInstance().onMatchEnd(session);
        }

        // 【作用】名牌隐藏投票状态复位（投票进行标志/票数/已投名单/结果随对局结束自然复位，
        //        防下一场残留）
        session.resetNameTagsVoteState();

        for (UUID uuid : session.getAllPlayers()) {
            playerSessionMap.remove(uuid);
            // 死亡未重生的玩家保留原游戏模式映射（重生补恢复时才移除），
            // 防止其在重生前重新排队进新对局时被当前（冒险）模式覆盖真实原模式；
            // 结算异常时全部保留（分不清哪些玩家已完整恢复，宁可多留不误清）
            if (!settlementFailed && !pendingRespawnRestore.contains(uuid)) {
                playerOriginalGameMode.remove(uuid);
            }
            InventoryManager.getInstance().setCompetitive(uuid, false);
        }

        // 【作用】观察者收尾：先快照（leaveSpectator 会从会话移除观察者，clear 循环必须用快照，
        //        否则清理包永远发不出去——对局结束后观察者 HUD 残留的根因），再逐个恢复
        Set<UUID> observersSnapshot = session.getObservers();
        for (UUID uuid : observersSnapshot) {
            leaveSpectator(session, uuid);
        }

        // 发送 HUD 清除数据包（空快照与对局内快照必然不同，经 sendHudData 去重后必然实际发出）
        MinecraftServer server = Cssf.getServer();
        if (server != null) {
            HudDataPayload clearPayload = new HudDataPayload("", 0, 0, 0, false, 0, "[]", "{}");
            for (UUID uuid : session.getAllPlayers()) {
                ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
                if (player != null) {
                    NetworkHandler.sendHudData(player, clearPayload);
                }
            }
            // 观察者同步清除 HUD（ob 标记随空 extraJson 复位，客户端 OB 布局淡出）
            for (UUID uuid : observersSnapshot) {
                ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
                if (player != null) {
                    NetworkHandler.sendHudData(player, clearPayload);
                }
            }
        }

        // 【作用】对局状态变化（进行中 → 结束）推送队列快照：队列页对局卡片即时切换为可匹配状态
        NetworkHandler.pushQueueStatusToSubscribers();

        Cssf.LOGGER.info("[CSSF - MatchManager] Match {} ended", session.getSessionId());
    }

    /**
     * 【作用】补结算"整场结算失败"的已结束对局（保护模式重启模组服务时调用）：
     *         endMatch 结算异常时对局仍会置 ENDED（防 tick 重试死循环），常规路径此后
     *         不会再恢复这批玩家——他们滞留对局地图/冒险模式/对局装备直到本方法补做。
     *         只重跑 {@link #restoreAllPlayers}（逐玩家隔离、快照消费后重跑无副作用），
     *         不重跑 updatePlayerProfiles（战绩场次会双计）。补结算成功后清除失败标记并
     *         按 endMatch 同口径清理已恢复玩家的原游戏模式映射（死亡未重生者保留）。
     * 【被谁使用】ModGuardian#restartServices。仅服务端。
     */
    public void retryFailedSettlements() {
        for (MatchSession session : getAllActiveSessions()) {
            if (session.getPhase() != MatchSession.GamePhase.ENDED || !session.isSettlementFailed()) {
                continue;
            }
            Cssf.LOGGER.info("[CSSF - MatchManager] Retrying failed settlement for match {}", session.getSessionId());
            try {
                Set<UUID> stillPendingRespawn = restoreAllPlayers(session);
                session.setSettlementFailed(false);
                for (UUID uuid : session.getAllPlayers()) {
                    if (!stillPendingRespawn.contains(uuid)) {
                        playerOriginalGameMode.remove(uuid);
                    }
                }
            } catch (Throwable t) {
                // 补结算失败：保留失败标记（下次重启可再试），日志暴露
                Cssf.LOGGER.error("[CSSF - MatchManager] Retry settlement failed for match {}",
                        session.getSessionId(), t);
            }
        }
    }

    /**
     * 【作用】对局结束时恢复全体在线玩家：回原点、还原背包（竞技与休闲爆破有快照，无快照时
     *         restoreInventory 内部 no-op）、恢复原游戏模式并清空计分板队伍。
     *         处于死亡状态（死亡界面未重生）的玩家跳过恢复：向重生后即被丢弃的旧实体恢复快照
     *         会导致快照被消费而新实体为空背包（原物品永久丢失），故保留全部待恢复状态，
     *         由 handleRespawn 在其重生时补做。
     * @return 因死亡跳过、待重生补恢复的玩家 UUID 集合
     * 【被谁使用】endMatch（服务端内部）。
     */
    private Set<UUID> restoreAllPlayers(MatchSession session) {
        Set<UUID> pendingRespawn = new HashSet<>();
        MinecraftServer server = Cssf.getServer();
        if (server == null) return pendingRespawn;

        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player == null) {
                continue;
            }
            // 【作用】逐玩家隔离恢复：单个玩家恢复异常只跳过该玩家并保留其待恢复状态，
            //        不中断其余玩家恢复（否则后半场玩家会滞留冒险模式+对局装备直到手动恢复）
            try {
                // 死亡界面未重生的玩家：跳过原点/背包/游戏模式恢复（旧实体重生后即被丢弃），
                // 仅清除计分板队伍（队伍按玩家名记录、跨重生保留，必须清）；其余由重生补恢复；
                // 先登记待重生集合再清理，清理抛异常时不丢失补恢复标记
                if (player.isDead()) {
                    pendingRespawn.add(uuid);
                    Objects.requireNonNull(player.getServer()).getScoreboard().clearTeam(player.getName().getString());
                    continue;
                }

                OriginManager.restoreOrigin(player);

                // 恢复背包：竞技与休闲爆破有快照（2026-11-12 休闲爆破死亡玩家回合开始被清包
                // 换默认装备，整场结束还原进对局时的真实背包）；无快照时内部直接返回（休闲死亡竞赛 no-op）
                InventoryManager.getInstance().restoreInventory(player);

                GameMode originalMode = playerOriginalGameMode.getOrDefault(uuid, GameMode.SURVIVAL);
                player.changeGameMode(originalMode);

                Objects.requireNonNull(player.getServer()).getScoreboard().clearTeam(player.getName().getString());
            } catch (Throwable t) {
                // 恢复失败：该玩家保留对局内状态（原点/快照/模式映射均不动），可由 /cssf data restore bags 手动恢复
                Cssf.LOGGER.error("[CSSF - MatchManager] Failed to restore player {} at match end, retained pending state",
                        player.getName().getString(), t);
            }
        }
        return pendingRespawn;
    }

    /**
     * 【作用】结算玩家战绩：按所属队伍与胜方记录场次与胜负（击杀/死亡已由事件监听实时计入，不在此重复累计），
     *         并为全体成员各写入一条近 10 场历史战绩（队友/对手名单、本场击杀、比分等）。
     * 【被谁使用】endMatch（服务端内部）。
     */
    private void updatePlayerProfiles(MatchSession session, int winnerTeam, long matchDurationSeconds) {
        PlayerDataManager dataManager = PlayerDataManager.getInstance();

        // 击杀/死亡已在 EventListener 的死亡监听中实时计入个人战绩，
        // 结算时只记录场次与胜负，避免把队伍总分再次叠加导致战绩翻倍
        for (UUID uuid : session.getAllPlayers()) {
            boolean won = session.getPlayerTeam(uuid) == winnerTeam && winnerTeam != 0;
            dataManager.recordMatchEnd(uuid, won);
        }
        // 历史战绩逐玩家写入（同一次结算内完成，时长由 endMatch 在重置 startTime 前采集）
        dataManager.recordMatchHistory(session, winnerTeam, (int) matchDurationSeconds);
    }

    // ==================== 离线处理 ====================

    /**
     * 被投票踢出的玩家：在断开连接前恢复原点/背包/游戏模式。
     * 否则玩家以冒险模式+竞技装备状态被踢出，重连后永久滞留冒险模式且错位。
     * 目标处于死亡界面（重生会丢弃当前实体）时：不能向其恢复背包/原点——快照会被
     * 消费进即将丢弃的实体导致原物品永久丢失。仅恢复游戏模式（随实体存档持久化，
     * 重生后即生效）；快照与原点保留，重连重生时由 {@link #handleRespawn} 补恢复。
     * 【被谁使用】VoteManager 踢人投票通过后（服务端）。
     */
    public void restoreKickedPlayer(UUID targetUuid) {
        MinecraftServer server = Cssf.getServer();
        ServerPlayerEntity player = server != null ? server.getPlayerManager().getPlayer(targetUuid) : null;
        if (player == null) {
            playerOriginalGameMode.remove(targetUuid);
            return;
        }
        if (player.isDead()) {
            GameMode mode = playerOriginalGameMode.remove(targetUuid);
            if (mode != null) {
                player.changeGameMode(mode);
            }
            return;
        }
        OriginManager.restoreOrigin(player);
        InventoryManager.getInstance().restoreInventory(player);
        GameMode mode = playerOriginalGameMode.remove(targetUuid);
        player.changeGameMode(mode != null ? mode : GameMode.SURVIVAL);
    }

    /**
     * 【作用】玩家断线处理：不在对局（或对局已结束）时仅清理映射并恢复状态；在对局中则统计双方在线人数，单侧无人判负结束，双侧无人终止对局。
     * 【被谁使用】EventListener 玩家断开连接事件（服务端）。
     */
    public void onPlayerDisconnect(UUID playerUuid) {
        String sessionId = playerSessionMap.get(playerUuid);
        if (sessionId == null) return;

        // 【作用】玩家不在对局或对局已结束：仅清理映射并恢复背包/原点
        MatchSession session = activeSessions.get(sessionId);
        if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED) {
            playerSessionMap.remove(playerUuid);
            MinecraftServer server = Cssf.getServer();
            if (server != null) {
                ServerPlayerEntity player = server.getPlayerManager().getPlayer(playerUuid);
                if (player != null) {
                    InventoryManager.getInstance().restoreInventory(player);
                    OriginManager.restoreOrigin(player);
                }
            }
            return;
        }

        // 【作用】爆破对局断线：不立即结算，进入 3 分钟重连宽限（整队离线挂起等待），
        //        与死亡竞赛对局"单侧无人即判负"的规则不同
        if (session.isBombMode()) {
            BombRoundManager.getInstance().onDisconnect(session, playerUuid);
            return;
        }

        // 【作用】死斗开局准备期断线：不立即结算——本队无人在线 → 断线暂停等待重连
        //        （3 分钟宽限超时判负，由 PauseManager 暂停清算）；有队友在线 → 对局继续
        if (session.getStage() == 1) {
            session.getReconnectDeadlines().put(playerUuid, System.currentTimeMillis() + BombRoundManager.RECONNECT_GRACE_MILLIS);
            MinecraftServer dmServer = Cssf.getServer();
            boolean teamStillOnline = false;
            int team = session.getPlayerTeam(playerUuid);
            for (UUID member : team == 1 ? session.getRedPlayers() : session.getBluePlayers()) {
                if (member.equals(playerUuid)) continue;
                if (dmServer != null && dmServer.getPlayerManager().getPlayer(member) != null) {
                    teamStillOnline = true;
                    break;
                }
            }
            if (!teamStillOnline) {
                PauseManager.getInstance().applyPause(session, MatchSession.PauseReason.DISCONNECT, -1, team);
                broadcastMatchStatus(session, MatchStatusPayload.StatusType.VOTE_RESULT,
                        LangUtil.trs("cssf.msg.round.team_offline_wait",
                                session.getPlayerNameOrDefault(playerUuid), session.teamDisplayName(team)));
                Cssf.LOGGER.info("[CSSF - MatchManager] Team {} fully offline in deathmatch {}, waiting for reconnect",
                        team, session.getSessionId());
            } else {
                broadcastMatchStatus(session, MatchStatusPayload.StatusType.VOTE_RESULT,
                        LangUtil.trs("cssf.msg.round.player_offline", session.getPlayerNameOrDefault(playerUuid)));
            }
            return;
        }

        // 【作用】统计除断线玩家外双方仍在线的玩家
        boolean redOnline = false;
        boolean blueOnline = false;

        MinecraftServer server = Cssf.getServer();
        if (server != null) {
            for (UUID uuid : session.getRedPlayers()) {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
                if (p != null && !uuid.equals(playerUuid)) {
                    redOnline = true;
                    break;
                }
            }
            for (UUID uuid : session.getBluePlayers()) {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
                if (p != null && !uuid.equals(playerUuid)) {
                    blueOnline = true;
                    break;
                }
            }
        }

        // 【作用】按在线情况结算：单侧无人判负，双侧无人终止
        if (!redOnline && blueOnline) {
            endMatch(session, LangUtil.trs("cssf.msg.match.red_empty_blue_win"), 2);
        } else if (redOnline && !blueOnline) {
            endMatch(session, LangUtil.trs("cssf.msg.match.blue_empty_red_win"), 1);
        } else if (!redOnline && !blueOnline) {
            endMatch(session, LangUtil.trs("cssf.msg.match.all_empty_end"), 0);
        }
    }

    // ==================== 观察者（观战对局） ====================

    /**
     * 【作用】判断玩家当前是否正以观察者身份观战某场对局。
     * 【被谁使用】QueueManager（入队拦截——观战中不可排队）、EventListener（断线分流）；服务端。
     */
    public boolean isObserving(UUID playerUuid) {
        return observerSessionMap.containsKey(playerUuid);
    }

    /**
     * 【作用】查询玩家正观战的会话（未观战返回 null）。
     * 【被谁使用】本类观察者生命周期方法、QueueManager（队列状态快照对局卡片）；服务端。
     */
    public MatchSession getObserverSession(UUID playerUuid) {
        String sessionId = observerSessionMap.get(playerUuid);
        return sessionId == null ? null : activeSessions.get(sessionId);
    }

    /**
     * 【作用】观战对局（队列页"观战对局"确认后入口，C2S JOIN_SPECTATE）：
     *         校验（对局存在未结束、不在对局中、不在队列、未死亡）→ 跨局观战自动退出旧局 →
     *         保存原点与原游戏模式 → 传送至地图红方出生点 → 切旁观模式 → 登记会话观察者 →
     *         立即推送一次观察者 HUD（不等下一秒）。
     * 【被谁使用】NetworkHandler 的 JOIN_SPECTATE 动作分发。仅服务端。
     */
    public void joinAsSpectator(ServerPlayerEntity player, String sessionId) {
        UUID uuid = player.getUuid();
        MatchSession session = sessionId.isEmpty() ? null : activeSessions.get(sessionId);
        if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED) {
            NetworkHandler.sendPopup(player, LangUtil.trs("cssf.msg.match.spectate_not_found"));
            return;
        }
        if (playerSessionMap.containsKey(uuid)) {
            NetworkHandler.sendPopup(player, LangUtil.trs("cssf.msg.match.spectate_reject_in_match"));
            return;
        }
        if (QueueManager.getInstance().isInQueue(uuid)) {
            NetworkHandler.sendPopup(player, LangUtil.trs("cssf.msg.match.spectate_reject_in_queue"));
            return;
        }
        if (player.isDead()) {
            NetworkHandler.sendPopup(player, LangUtil.trs("cssf.msg.match.spectate_dead"));
            return;
        }
        // 已在观战同一局：重复请求直接忽略（防确认弹窗连点产生重复传送）
        if (sessionId.equals(observerSessionMap.get(uuid))) return;
        // 跨局观战：自动退出旧局观战（恢复原点与游戏模式）再加入新局
        String previous = observerSessionMap.get(uuid);
        if (previous != null) {
            MatchSession previousSession = activeSessions.get(previous);
            if (previousSession != null) {
                leaveSpectator(previousSession, uuid);
            } else {
                observerSessionMap.remove(uuid);
            }
        }

        // 保存进入前状态（原点与原游戏模式，与对局玩家同一套恢复机制），进入旁观模式并传送至地图
        session.addObserver(uuid);
        observerSessionMap.put(uuid, session.getSessionId());
        OriginManager.saveOrigin(player);
        playerOriginalGameMode.putIfAbsent(uuid, player.interactionManager.getGameMode());
        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        MinecraftServer server = Cssf.getServer();
        ServerWorld world = server != null && config != null
                ? resolveMatchWorld(server, config) : player.getServerWorld();
        BlockPos spawnPos = config != null ? config.getRandomRedSpawn() : player.getBlockPos();
        player.teleport(world, spawnPos.getX() + 0.5, spawnPos.getY() + 1, spawnPos.getZ() + 0.5,
                player.getYaw(), player.getPitch());
        player.changeGameMode(GameMode.SPECTATOR);

        NetworkHandler.sendPopup(player, LangUtil.trs("cssf.msg.match.spectate_joined"));
        // 立即推送一次观察者 HUD（sendHudData 按玩家去重，首包必然实际发出）
        broadcastHudData(session);
        // 【作用】观战人数变化推送队列快照：队列页对局卡片的"观战 N 人"即时刷新
        NetworkHandler.pushQueueStatusToSubscribers();
        Cssf.LOGGER.info("[CSSF - MatchManager] Player {} joined match {} as observer",
                player.getName().getString(), session.getSessionId());
    }

    /**
     * 【作用】退出观战并恢复进入前状态：移出会话观察者集合与索引；在线时回原点/原游戏模式，
     *         已离线时原游戏模式转入 pendingObserverRestores（原点仍由 OriginManager 保留，
     *         重连进服时补恢复）。对局结束/跨局观战切换共用。
     * 【被谁使用】joinAsSpectator（跨局切换）、endMatch（对局结束恢复全体观察者）；服务端。
     */
    private void leaveSpectator(MatchSession session, UUID uuid) {
        session.removeObserver(uuid);
        observerSessionMap.remove(uuid, session.getSessionId());
        GameMode mode = playerOriginalGameMode.remove(uuid);
        if (mode == null) mode = GameMode.SURVIVAL;
        MinecraftServer server = Cssf.getServer();
        ServerPlayerEntity player = server == null ? null : server.getPlayerManager().getPlayer(uuid);
        if (player != null) {
            try {
                OriginManager.restoreOrigin(player);
            } catch (Throwable t) {
                Cssf.LOGGER.error("[CSSF - MatchManager] Failed to restore observer {} origin",
                        uuid, t);
            }
            player.changeGameMode(mode);
        } else {
            // 已离线：旁观模式随玩家数据持久化，登记待重连补恢复，防止重连后滞留旁观模式
            pendingObserverRestores.put(uuid, mode);
        }
    }

    /**
     * 【作用】观察者断线处理：移出会话观察者集合，原游戏模式转入待恢复登记（断线实体不可恢复，
     *         重连进服时由 restorePendingSpectator 补恢复）。观察者断线不影响对局人数结算。
     * 【被谁使用】EventListener 玩家断开连接事件。仅服务端。
     */
    public void onObserverDisconnect(UUID uuid) {
        String sessionId = observerSessionMap.remove(uuid);
        MatchSession session = sessionId == null ? null : activeSessions.get(sessionId);
        if (session != null) {
            session.removeObserver(uuid);
        }
        GameMode mode = playerOriginalGameMode.remove(uuid);
        pendingObserverRestores.put(uuid, mode != null ? mode : GameMode.SURVIVAL);
    }

    /**
     * 【作用】补恢复断线时的观察者状态：回原点并还原原游戏模式（玩家进服 JOIN 时调用；
     *         无待恢复登记时为无操作）。恢复异常时重新登记，下次进服再试。
     * 【被谁使用】EventListener 玩家加入事件。仅服务端。
     */
    public void restorePendingSpectator(ServerPlayerEntity player) {
        UUID uuid = player.getUuid();
        GameMode mode = pendingObserverRestores.remove(uuid);
        if (mode == null) return;
        try {
            OriginManager.restoreOrigin(player);
            player.changeGameMode(mode);
            Cssf.LOGGER.info("[CSSF - MatchManager] Restored pending observer state for {}",
                    player.getName().getString());
        } catch (Throwable t) {
            pendingObserverRestores.put(uuid, mode);
            Cssf.LOGGER.error("[CSSF - MatchManager] Failed to restore pending observer state for {}",
                    player.getName().getString(), t);
        }
    }

    // ==================== 查询方法 ====================

    /**
     * 【作用】按会话 ID 查找对局会话（含已结束、等待清理的会话）。
     * 【被谁使用】ModCommands（管理命令）、VoteManager（投票会话解析）；服务端。
     */
    public MatchSession getSession(String sessionId) {
        return activeSessions.get(sessionId);
    }

    /**
     * 【作用】按玩家 UUID 解析其所在对局会话，不在对局时返回 null。
     * 【被谁使用】EventListener（死亡/友伤/断线/击杀）、VoteManager（投票/踢人）、NetworkHandler（购买/商店）、EquipmentManager、ModCommands 及本类状态查询；服务端。
     */
    public MatchSession getPlayerSession(UUID playerUuid) {
        String sessionId = playerSessionMap.get(playerUuid);
        if (sessionId == null) return null;
        return activeSessions.get(sessionId);
    }

    /**
     * 【作用】返回全部活跃会话的快照列表（含已结束、等待清理的会话）。
     * 【被谁使用】QueueManager（开局前地图占用检查）、QuickMatchEngine（候选地图/补位筛选）、NetworkHandler、ModCommands；服务端。
     */
    public List<MatchSession> getAllActiveSessions() {
        return new ArrayList<>(activeSessions.values());
    }

    // ==================== 广播方法 ====================

    /**
     * 每秒对对局内全体玩家广播 HUD 快照（订阅式推送：NetworkHandler.sendHudData 按玩家
     * 去重，内容与上次一致时跳过发包）。TIMER 图每秒 remainingSeconds 变化必然发包，
     * KILLS 图仅在击杀/死亡/花名册变化后发包——对局内多数秒为 0 流量。
     * 快照含 CS2 风格花名册 JSON（玩家名/队伍/个人击杀/死亡/上一条命击杀/战队缩写/徽标/头像绑定），
     * 引用的战队徽标经 ensureHudBadge 保证分片先行下发。
     */
    private void broadcastHudData(MatchSession session) {
        // 【作用】会话在本 tick 推进过程中已结束（KILLS 结算/时间截止/爆破系列结算触发 endMatch）时
        //         不再广播：endMatch 已清空头顶名字前缀队伍，此处 applyNameTagTeams 会把队伍原样
        //         重建，而 ENDED 会话随后被 tick 跳过，重建的队伍永远无人清理（表现为对局结束后
        //         玩家头顶 [T]/[CT]/[红]/[蓝] 前缀与 TAB 队伍残留）
        if (session.getPhase() == MatchSession.GamePhase.ENDED) return;
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;

        // 【作用】构建本局花名册 JSON（全快照统一一份，内容不变时经 sendHudData 去重零流量）
        String rosterJson = buildRosterJson(session);
        Set<String> rosterBadgeIds = collectRosterBadgeIds(rosterJson);
        // 【作用】头顶名字前缀刷新（幂等：前缀/成员未变化时零发包）
        applyNameTagTeams(session);

        HudDataPayload payload = new HudDataPayload(
                session.getMapName(),
                session.getRedKills(),
                session.getBlueKills(),
                // 准备阶段下发准备倒计时（remainingSeconds 此时是对局总时长/0，不是准备秒数）
                session.getPhase() == MatchSession.GamePhase.PREPARING
                        ? session.getPrepCounter() : session.getRemainingSeconds(),
                session.getPhase() != MatchSession.GamePhase.ENDED,
                session.getPhase().ordinal(),
                rosterJson,
                buildHudExtraJson(session, false)
        );
        // 【作用】观察者载荷：计分/花名册与对局玩家完全一致，仅 extraJson 携带 ob=true，
        //         客户端据此切换 OB 三块布局（顶部对局面板 + 左右花名册）渲染
        HudDataPayload observerPayload = new HudDataPayload(
                session.getMapName(),
                session.getRedKills(),
                session.getBlueKills(),
                session.getPhase() == MatchSession.GamePhase.PREPARING
                        ? session.getPrepCounter() : session.getRemainingSeconds(),
                session.getPhase() != MatchSession.GamePhase.ENDED,
                session.getPhase().ordinal(),
                rosterJson,
                buildHudExtraJson(session, true)
        );

        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                // 【作用】花名册引用的战队徽标分片先行下发（内容寻址去重，仅首次实际发包）
                for (String badgeId : rosterBadgeIds) {
                    NetworkHandler.ensureHudBadge(player, badgeId);
                }
                NetworkHandler.sendHudData(player, payload);
            }
        }
        // 【作用】观察者推送（同徽标补发；sendHudData 按玩家去重）
        for (UUID uuid : session.getObservers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                for (String badgeId : rosterBadgeIds) {
                    NetworkHandler.ensureHudBadge(player, badgeId);
                }
                NetworkHandler.sendHudData(player, observerPayload);
            }
        }
    }

    /**
     * 【作用】设置比赛信息栏强制显示开关（/cssf debug match_info_hud <t|f> 调试用）：
     *         开启后仅执行命令的玩家（目标玩家）每秒收到首个活跃对局的 HUD
     *         （无活跃对局时收到调试预览计分板），并立即推送一次（不等下一秒 tick）；
     *         关闭或更换目标时向原目标发清空包复位其客户端 HUD。
     * 【被谁使用】ModCommands（debug match_info_hud 子命令）。仅服务端。
     */
    public void setMatchHudForced(boolean forced, UUID playerUuid) {
        UUID previousTarget = this.matchHudForced ? this.matchHudForcedPlayer : null;
        if (forced == this.matchHudForced && Objects.equals(previousTarget, playerUuid)) return;
        this.matchHudForced = forced;
        this.matchHudForcedPlayer = forced ? playerUuid : null;
        Cssf.LOGGER.info("[CSSF - MatchManager] Match HUD force display {} (target {})",
                forced ? "ENABLED" : "DISABLED", forced ? playerUuid : "-");
        // 原目标失去强制显示（被更换或关闭）：立即发清空包复位，避免其客户端 HUD 滞留旧数据
        if (previousTarget != null && (!forced || !previousTarget.equals(playerUuid))) {
            sendIdleHudTo(previousTarget);
        }
        if (forced) {
            // 立即向执行者推送一次，给管理员即时反馈（不必等下一秒 tick）
            broadcastForcedHudData();
        }
    }

    /** 【作用】查询比赛信息栏是否处于强制显示（调试开关状态）。 */
    public boolean isMatchHudForced() {
        return matchHudForced;
    }

    /**
     * 【作用】调试强制显示的每秒推送：仅发给目标玩家（执行命令的管理员）。
     *         取首个活跃（非 ENDED）对局作为展示源；无活跃对局时发调试预览计分板
     *         （DEMO_HUD_PAYLOAD，保证可见反馈）；目标离线时跳过，回线后下一秒恢复。
     * 【被谁使用】tick（matchHudForced 开启时每秒调用）、setMatchHudForced（开启时立即推送一次）。仅服务端。
     */
    private void broadcastForcedHudData() {
        if (!matchHudForced) return;
        UUID target = matchHudForcedPlayer;
        if (target == null) return;
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        ServerPlayerEntity player = server.getPlayerManager().getPlayer(target);
        if (player == null) return;
        // 目标已进入活跃对局：其 HUD 由常规每秒广播负责，跳过镜像推送
        // （否则自己对局数据与镜像数据每秒交替发包，客户端信息栏会闪烁）
        if (isInActiveSession(target)) return;

        // 【作用】取首个活跃对局作为强制展示源（ENDED 会话不计入，其玩家 HUD 已复位）
        MatchSession forced = null;
        for (MatchSession s : activeSessions.values()) {
            if (s.getPhase() != MatchSession.GamePhase.ENDED) {
                forced = s;
                break;
            }
        }
        if (forced == null) {
            // 无活跃对局：发调试预览计分板（inGame=true，验证强制显示链路是否生效）
            NetworkHandler.sendHudData(player, DEMO_HUD_PAYLOAD);
            return;
        }

        // 【作用】构建展示源的 HUD 数据包与徽标分片（与常规 broadcastHudData 同源同构）
        String rosterJson = buildRosterJson(forced);
        Set<String> rosterBadgeIds = collectRosterBadgeIds(rosterJson);
        HudDataPayload payload = new HudDataPayload(
                forced.getMapName(),
                forced.getRedKills(),
                forced.getBlueKills(),
                // 准备阶段下发准备倒计时（与常规广播一致）
                forced.getPhase() == MatchSession.GamePhase.PREPARING
                        ? forced.getPrepCounter() : forced.getRemainingSeconds(),
                forced.getPhase() != MatchSession.GamePhase.ENDED,
                forced.getPhase().ordinal(),
                rosterJson,
                buildHudExtraJson(forced, false)
        );

        // 【作用】花名册引用的战队徽标分片先行下发（内容寻址去重，仅首次实际发包）
        for (String badgeId : rosterBadgeIds) {
            NetworkHandler.ensureHudBadge(player, badgeId);
        }
        NetworkHandler.sendHudData(player, payload);
    }

    /** 【作用】向指定玩家发清空 HUD 包（inGame=false，客户端淡出复位）；
     *  目标在活跃对局中时跳过——其 HUD 由常规广播负责，发清空包会误抹掉对局内信息栏一秒。 */
    private void sendIdleHudTo(UUID playerUuid) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        if (isInActiveSession(playerUuid)) return;
        ServerPlayerEntity player = server.getPlayerManager().getPlayer(playerUuid);
        if (player != null) {
            NetworkHandler.sendHudData(player, IDLE_HUD_PAYLOAD);
        }
    }

    /** 【作用】判断玩家是否处于任一活跃（非 ENDED）对局中。 */
    private boolean isInActiveSession(UUID uuid) {
        for (MatchSession s : activeSessions.values()) {
            if (s.getPhase() != MatchSession.GamePhase.ENDED && s.isPlayerInGame(uuid)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 【作用】构建本局花名册紧凑 JSON 数组（CS2 风格 HUD 数据源）。
     * 每个元素字段：u=uuid、n=名字、t=队伍(1红/2蓝)、k=本局个人击杀、d=本局死亡数、
     * lk=上一条命击杀、c=战队缩写（无战队省略）、b=徽标引用（base64 徽标为内容寻址 id，
     * URL 徽标为完整 URL，客户端自行下载；无徽标省略）、at/ai=头像绑定平台/账号（未设置省略）。
     * 离线玩家用名字缓存兜底；血量/存活状态由客户端本地读取，不入包。
     * 【被谁使用】broadcastHudData（每秒构建）。仅服务端。
     */
    private String buildRosterJson(MatchSession session) {
        JsonArray array = new JsonArray();
        ClanManager clanManager = ClanManager.getInstance();
        // 红队在前蓝队在后，队内按开局名单顺序（集合迭代序稳定，内容不变时 JSON 逐字节一致，供去重）
        appendTeamToRoster(session, session.getRedPlayers(), 1, clanManager, array);
        appendTeamToRoster(session, session.getBluePlayers(), 2, clanManager, array);
        return array.toString();
    }

    /** 【作用】把一支队伍的玩家追加进花名册 JSON（buildRosterJson 辅助）。仅服务端。 */
    private void appendTeamToRoster(MatchSession session, Set<UUID> players, int team,
                                    ClanManager clanManager, JsonArray array) {
        for (UUID uuid : players) {
            ServerPlayerEntity online = null;
            MinecraftServer server = Cssf.getServer();
            if (server != null) {
                online = server.getPlayerManager().getPlayer(uuid);
            }
            // 在线优先用实时名，离线回退名字缓存，再兜底占位（回退统一收口在 getPlayerNameOrDefault）
            String name = online != null ? online.getName().getString() : session.getPlayerNameOrDefault(uuid);
            if (online != null) {
                // 【作用】在线时刻持续刷新名字缓存（改名/首帧补位均覆盖）
                session.recordPlayerName(uuid, name);
            }

            JsonObject o = new JsonObject();
            o.addProperty("u", uuid.toString());
            o.addProperty("n", name);
            o.addProperty("t", team);
            o.addProperty("k", session.getPlayerKills(uuid));
            o.addProperty("d", session.getPlayerDeaths(uuid));
            o.addProperty("lk", session.getLastLifeKills(uuid));

            // 【作用】观察者 HUD 花名册字段（常规 HUD 忽略，观察者三块布局渲染用）：
            // h = 当前血量（服务端实时读，向上取整；离线为 -1 客户端灰显整行，死亡为 0）。
            // 爆破图本回合已死亡者（含重生为旁观者的玩家——重生后实体血量为满，
            // 不按死亡下发会被观察者 HUD 渲染成满血）固定下发 0，直到回合开始复活
            int hp;
            if (online == null) {
                hp = -1;
            } else if (session.isBombMode() && session.isDeadThisRound(uuid)) {
                hp = 0;
            } else {
                hp = (int) Math.ceil(Math.max(0, online.getHealth()));
            }
            o.addProperty("h", hp);
            // hm = 最大生命值（HP 卡片背景条按 (h/hm) 比例填充；离线省略，客户端兜底 20）
            if (online != null) {
                o.addProperty("hm", (int) Math.ceil(online.getMaxHealth()));
            }
            // w = 主手物品注册 id（客户端每秒上报 HeldItemPayload；未上报/空手省略字段，去重友好）
            String held = session.getHeldItem(uuid);
            if (held != null && !held.isEmpty()) {
                o.addProperty("w", held);
            }
            // m = 匹配内货币（仅爆破图且有金钱记录时下发，死亡竞赛图无经济列）
            if (session.isBombMode() && session.hasMoneyRecord(uuid)) {
                o.addProperty("m", session.getPlayerMoney(uuid));
            }

            // 【作用】拆弹装备持有（爆破图 CT 专属，HUD 卡片拆弹器标记）：
            // 持有状态 = 玩家 tag（cssf_defuse_kit，非物品），实时读取；无 tag 省略字段（JSON 去重友好）
            if (session.isBombMode() && !session.isTTeam(team) && online != null
                    && online.getCommandTags().contains(BombInteractionManager.DEFUSE_KIT_TAG)) {
                o.addProperty("kit", true);
            }

            // 【作用】战队信息：全名 + 缩写 + 徽标引用（URL 徽标下发完整 URL，base64 徽标下发内容寻址 id）
            Clan clan = clanManager.getClanByPlayer(uuid);
            if (clan != null) {
                o.addProperty("c", clan.getAbbreviation());
                if (clan.name != null && !clan.name.isEmpty()) {
                    o.addProperty("cn", clan.name);
                }
                String badge = clan.getBadgeBase64();
                if (badge != null && !badge.isEmpty()) {
                    o.addProperty("b", ClanManager.isBadgeUrl(badge) ? badge : clan.getBadgeId());
                }
            }

            // 【作用】头像绑定（档案字段，未设置省略；图片由各客户端按绑定自行获取）
            PlayerProfile profile = PlayerDataManager.getInstance().getProfile(uuid);
            if (profile != null) {
                String avatarType = profile.getAvatarType();
                String avatarId = profile.getAvatarId();
                if (!avatarType.isEmpty() && !avatarId.isEmpty()) {
                    o.addProperty("at", avatarType);
                    o.addProperty("ai", avatarId);
                }
            }
            array.add(o);
        }
    }

    /**
     * 【作用】从花名册 JSON 中收集全部徽标引用（去重），供逐玩家补发徽标分片。
     * 简易解析：按 "b":" 值定位（JSON 由本类构建，字段值不含转义引号）。
     * 【被谁使用】broadcastHudData（每秒调用）。仅服务端。
     */
    private Set<String> collectRosterBadgeIds(String rosterJson) {
        Set<String> ids = new LinkedHashSet<>();
        if (rosterJson == null) return ids;
        String marker = "\"b\":\"";
        int idx = 0;
        while ((idx = rosterJson.indexOf(marker, idx)) >= 0) {
            int start = idx + marker.length();
            int end = rosterJson.indexOf('"', start);
            if (end < 0) break;
            ids.add(rosterJson.substring(start, end));
            idx = end;
        }
        return ids;
    }

    /**
     * 【作用】构建 HUD 扩展信息 JSON（HudDataPayload.extraJson）：死亡竞赛对局为 {"bombMode","nameTagsHidden"}，
     *         爆破对局携带回合状态 {"bombMode","round","wins1","wins2","tTeam","ot","otRound",
     *         "planted","bombTimer","buyTime","waiting","defusing"}——
     *         客户端据此渲染回合比分、T/CT 阵营标签、C4 倒计时与状态行（C4 已安放/拆弹警告/
     *         重连等待/购买窗口）；安放位置（包点名）不下发，CT 需自行寻找
     *         （拆弹器所有权在花名册 per-player 的 "kit" 字段）。
     *         两模式均携带 nameTagsHidden（本局名牌隐藏投票结果，客户端名牌 Mixin 读取）。
     * 【被谁使用】broadcastHudData / broadcastForcedHudData（每秒构建）。仅服务端。
     */
    private String buildHudExtraJson(MatchSession session, boolean observerView) {
        JsonObject o = new JsonObject();
        // 【作用】观察者视图标记：true 时客户端切 OB 三块布局渲染（仅观察者收到的副本携带）
        if (observerView) {
            o.addProperty("ob", true);
        }
        // 【作用】本局生效天气/时间（客户端环境覆盖的唯一数据源，服务端统一决策）：
        //        天气=开局天气投票的会话覆盖优先，回退地图配置；时间=地图配置刻数（无会话级）。
        //        跟随真实（DEFAULT / -1）时不下发，客户端默认走原版真实值；天气投票结果变化
        //        经每秒 HUD 快照对比自动重发（extraJson 已纳入快照）
        MapConfig envMap = ConfigManager.getInstance().getMap(session.getMapName());
        String envWeather = session.getWeatherOverride() != null ? session.getWeatherOverride()
                : envMap != null ? envMap.getWeatherOverride() : "DEFAULT";
        if (!"DEFAULT".equals(envWeather)) {
            o.addProperty("weather", envWeather);
        }
        long envTimeTicks = envMap != null ? envMap.getEffectiveTimeTicks() : -1L;
        if (envTimeTicks >= 0) {
            o.addProperty("time", envTimeTicks);
        }
        if (session.isBombMode()) {
            o.addProperty("bombMode", true);
            o.addProperty("round", session.getRoundNumber());
            o.addProperty("wins1", session.getTeam1RoundWins());
            o.addProperty("wins2", session.getTeam2RoundWins());
            o.addProperty("tTeam", session.getTTeam());
            o.addProperty("ot", session.isInOvertime());
            o.addProperty("otRound", session.getOvertimeRoundInSet());
            // planted 下发口径：仅"倒计时进行中"。引信已点燃（c4_detonation 音播放中）时置 false，
            // 客户端立即停掉红色倒计时与"C4 已安放"状态行——先倒计时，再起爆，后爆炸（2026-11-12 修复）
            o.addProperty("planted", session.isBombPlanted()
                    && !BombRoundManager.getInstance().isDetonationPending(session.getSessionId()));
            o.addProperty("bombTimer", session.getBombTimerSeconds());
            // 购买窗口：冻结时间 + 开局后 N 秒（与 EconomyManager 购买判定同源）
            o.addProperty("buyTime", EconomyManager.getInstance().isBuyWindowOpen(session, envMap));
            // 整队离线等待重连（挂起对局推进中的提示）
            o.addProperty("waiting", session.isWaitingReconnect());
            // 拆弹进行中警告（精确进度由拆弹者 action bar 实时显示；带 kit/裸拆时长不同，
            // 统一快照无法换算单一百分比，故不在此下发进度值）
            o.addProperty("defusing", session.getDefusingPlayer() != null);
        } else {
            o.addProperty("bombMode", false);
        }
        // 【作用】本局名牌隐藏状态（对局开始全员投票通过后为 true，两模式均可下发）：
        //        客户端名牌 Mixin 据此取消渲染玩家头顶名牌；对局结束空快照自然复位客户端状态
        o.addProperty("nameTagsHidden", session.isHideNameTags());
        // 【作用】暂停状态：客户端把比赛信息栏时间位替换为暂停剩余时间（-1=不限时显示 --:--），
        //        同时作为移动冻结的判定依据之一（准备期冻结由 phase 字段推导，暂停冻结由此字段）
        if (session.isPaused()) {
            o.addProperty("paused", true);
            o.addProperty("pauseRemaining", session.getPauseRemainingSeconds());
        }
        // 【作用】HUD 胜利横幅（回合/整场结束限时显示；未设置或已过期省略字段，客户端据此不绘制）
        long now = System.currentTimeMillis();
        if (session.getBannerTeam() != 0 && !session.getBannerText().isEmpty() && now < session.getBannerUntil()) {
            o.addProperty("bannerTeam", session.getBannerTeam());
            o.addProperty("bannerText", session.getBannerText());
            o.addProperty("bannerSub", session.getBannerSub());
            o.addProperty("bannerUntil", session.getBannerUntil());
        }
        return o.toString();
    }

    /**
     * 【作用】为对局内全体在线玩家设置头顶名字前缀：[队伍][战队名] 玩家名
     *         （原版计分板队伍 prefix 机制，等同 /team modify * prefix）：
     *         爆破图 [T]/[CT]（黄/蓝），死亡竞赛 [红]/[蓝]；有战队追加 [战队名]。
     *         每玩家独立计分板队伍（前缀含战队名因人而异），内容不变时零发包，
     *         覆盖攻防转换（T/CT 互换）与改名场景。
     * 【被谁使用】broadcastHudData（每秒幂等刷新）。仅服务端。
     */
    private void applyNameTagTeams(MatchSession session) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        net.minecraft.scoreboard.ServerScoreboard sb = server.getScoreboard();
        ClanManager clanManager = ClanManager.getInstance();
        boolean bomb = session.isBombMode();
        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player == null) continue;
            int teamNo = session.getPlayerTeam(uuid);
            if (teamNo == 0) continue;
            String teamLabel = bomb
                    ? (session.isTTeam(teamNo) ? LangUtil.trs("cssf.msg.match.tag_t") : LangUtil.trs("cssf.msg.match.tag_ct"))
                    : (teamNo == 1 ? LangUtil.trs("cssf.msg.match.tag_red") : LangUtil.trs("cssf.msg.match.tag_blue"));
            Clan clan = clanManager.getClanByPlayer(uuid);
            String prefix = teamLabel
                    + (clan != null && clan.name != null && !clan.name.isEmpty() ? "§7[" + clan.name + "]" : "")
                    + "§f ";
            // 队伍名仅允许字母数字_-且 ≤16 字符：c + uuid 去 - 前 12 位十六进制，对局内唯一
            String teamName = nametagTeamName(uuid);
            net.minecraft.scoreboard.Team team = sb.getTeam(teamName);
            if (team == null) team = sb.addTeam(teamName);
            if (!team.getPrefix().getString().equals(prefix)) {
                team.setPrefix(net.minecraft.text.Text.literal(prefix));
                team.setColor(net.minecraft.util.Formatting.valueOf(
                        bomb ? (session.isTTeam(teamNo) ? "YELLOW" : "BLUE") : (teamNo == 1 ? "RED" : "BLUE")));
            }
            // 名牌可见性：【修改】名牌投票语义反转后默认隐藏——hideNameTags=true（未投票/投票中/
            //         超时未通过）时把玩家专属队伍设为 NEVER，原版名牌渲染入口（EntityRenderer.hasLabel
            //         检查所属队伍的 nametagVisibility）与遵循原版队伍规则的模组自绘名牌（如 YSM）
            //         都会因此不渲染，覆盖全部观者；服务端权威，比客户端 Mixin 取消渲染更可靠
            //         （Mixin 只挡原版路径，挡不住其他模组对名牌的自绘）。投票通过（显示名牌）保持 ALWAYS。
            net.minecraft.scoreboard.AbstractTeam.VisibilityRule wantedVisibility = session.isHideNameTags()
                    ? net.minecraft.scoreboard.AbstractTeam.VisibilityRule.NEVER
                    : net.minecraft.scoreboard.AbstractTeam.VisibilityRule.ALWAYS;
            if (team.getNameTagVisibilityRule() != wantedVisibility) {
                team.setNameTagVisibilityRule(wantedVisibility);
            }
            String playerName = player.getName().getString();
            if (!team.getPlayerList().contains(playerName)) {
                sb.addScoreHolderToTeam(playerName, team);
            }
        }
    }

    /**
     * 【作用】构造玩家专属的头顶名字前缀计分板队伍名（c + UUID 去 - 前 12 位十六进制，
     *         ≤16 字符、全服唯一，不会误伤其他模组的队伍）。
     * 【被谁使用】applyNameTagTeams（创建/刷新）、clearNameTagTeam（单玩家清理）；仅服务端。
     */
    private static String nametagTeamName(UUID playerUuid) {
        return "c" + playerUuid.toString().replace("-", "").substring(0, 12);
    }

    /**
     * 【作用】移除单个玩家的头顶名字前缀计分板队伍（成员与队伍本体一并移除，玩家可离线）。
     *         对局中被移出会话的玩家（投票踢出/爆破重连超时移出）不在整场结束的
     *         clearNameTagPlayers 清理范围内，必须在其移出时同步调用（见 removePlayerFromSession）；
     *         本方法幂等，队伍不存在时静默返回。
     * 【被谁使用】removePlayerFromSession（对局中移除玩家的统一入口）、clearNameTagTeams（逐会话清理复用）；仅服务端。
     */
    public void clearNameTagTeam(UUID playerUuid) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        net.minecraft.scoreboard.ServerScoreboard sb = server.getScoreboard();
        net.minecraft.scoreboard.Team team = sb.getTeam(nametagTeamName(playerUuid));
        if (team == null) return;
        for (String member : new java.util.ArrayList<>(team.getPlayerList())) {
            sb.removeScoreHolderFromTeam(member, team);
        }
        sb.removeTeam(team);
    }

    /** 【作用】整场结束移除头顶名字前缀（遍历会话全体玩家逐个清理 per-player 计分板队伍）。仅服务端。 */
    private void clearNameTagTeams(MatchSession session) {
        for (UUID uuid : session.getAllPlayers()) {
            clearNameTagTeam(uuid);
        }
    }

    /**
     * 【作用】兜底清理全部本模组头顶名字前缀队伍（按队伍名模式识别：c + 12 位十六进制，全服唯一）。
     *         常规路径：对局结束 endMatch → clearNameTagTeams 逐会话清理；
     *         异常路径：对局进行中停服/崩溃——计分板队伍会持久化到 scoreboard.dat，
     *         不清理则重启后玩家头顶仍带 [T][战队] 前缀。
     * 【被谁使用】Cssf#registerServerEvents（SERVER_STARTED 清残留 / SERVER_STOPPING 兜底）。仅服务端。
     */
    public static void clearAllNameTagTeams() {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        net.minecraft.scoreboard.ServerScoreboard sb = server.getScoreboard();
        java.util.List<String> stale = new java.util.ArrayList<>();
        for (String teamName : sb.getTeamNames()) {
            if (teamName != null && teamName.length() == 13 && teamName.charAt(0) == 'c'
                    && teamName.substring(1).matches("[0-9a-f]{12}")) {
                stale.add(teamName);
            }
        }
        for (String teamName : stale) {
            net.minecraft.scoreboard.Team team = sb.getTeam(teamName);
            if (team == null) continue;
            for (String member : new java.util.ArrayList<>(team.getPlayerList())) {
                sb.removeScoreHolderFromTeam(member, team);
            }
            sb.removeTeam(team);
        }
        if (!stale.isEmpty()) {
            Cssf.LOGGER.info("[CSSF - MatchManager] Cleared {} stale name-tag team(s)", stale.size());
        }
    }

    /**
     * 【作用】向会话全体在线玩家与观察者广播对局状态消息（开局预告/倒计时/结算），经网络包统一下发。
     * 【被谁使用】startMatch、tickPreparing、endMatch（服务端内部）。
     */
    public void broadcastMatchStatus(MatchSession session, MatchStatusPayload.StatusType type, String message) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;

        MatchStatusPayload payload = new MatchStatusPayload(type, message, session.getRedKills(), session.getBlueKills());

        for (UUID uuid : session.getAllAudience()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                // 仅通过 payload 发送，客户端收到后统一展示；服务端不再 sendMessage，避免消息显示两遍
                NetworkHandler.sendMatchStatus(player, payload);
            }
        }
    }

    /**
     * 玩家对局前原点管理（自 MatchManager 嵌套类提取，逻辑逐字保留）。
     * 【作用】在对局开始传送前记录玩家所在坐标与维度，对局结束后把玩家传送回原点原维度，
     *         防止玩家被永久滞留在竞技地图。纯内存存储（不落盘）。
     * 【被谁使用】MatchManager（开局传送前 saveOrigin；对局结束/离线/被踢时 restoreOrigin）、
     *           EventListener（玩家在对局中断线时 restoreOrigin）。仅服务端。
     */
    public static final class OriginManager {
        /** 玩家进对局前的坐标，key: 玩家 UUID */
        private static final Map<UUID, Vec3d> origins = new ConcurrentHashMap<>();
        /** 玩家进对局前的维度，key: 玩家 UUID */
        private static final Map<UUID, RegistryKey<World>> originDimensions = new ConcurrentHashMap<>();

        private OriginManager() {
        }

        /**
         * 【作用】记录玩家当前坐标与维度（传送进竞技地图前调用）。
         * 【被谁使用】MatchManager（对局开始把玩家传送入地图之前）。
         */
        public static void saveOrigin(ServerPlayerEntity player) {
            origins.put(player.getUuid(), player.getPos());
            originDimensions.put(player.getUuid(), player.getServerWorld().getRegistryKey());
        }

        /**
         * 【作用】把玩家传送回对局前保存的坐标（取走并清除记录）；无记录时不做任何事。
         * 【被谁使用】MatchManager（对局结束、玩家离线、被投票踢出时）、
         *           EventListener（玩家在对局中断线时兜底恢复）。
         */
        public static void restoreOrigin(ServerPlayerEntity player) {
            Vec3d origin = origins.remove(player.getUuid());
            RegistryKey<World> dim = originDimensions.remove(player.getUuid());
            if (origin != null) {
                // 原点必须恢复到保存时的维度，跨维度玩家不能被传送回当前世界的相同坐标
                MinecraftServer server = player.getServer();
                ServerWorld world = (server != null && dim != null) ? server.getWorld(dim) : null;
                if (world == null) {
                    world = player.getServerWorld();
                }
                player.teleport(world, origin.x, origin.y, origin.z,
                        player.getYaw(), player.getPitch());
            }
        }
    }

    /**
     * 对局边界检测（自 MatchManager 提取，逻辑逐字保留）：
     * 出界施加黑暗效果并倒计时警告，超限处决并给对方队伍罚分。
     * 【作用】每秒检查对局内所有玩家是否在队伍生效的地图边界内（红蓝两队分别判定：
     *         优先用各自的 redBoundary/blueBoundary，未配置则回退公共 boundary）：出界累计警告秒数
     *         并附加黑暗效果、周期性发倒计时警告，达到上限（boundaryWarningTime）处决玩家、
     *         给对方队伍加罚分击杀并记惩罚死亡；回到界内则清零警告计时。
     * 【被谁使用】MatchManager（对局进行中每秒 tick 调用 checkBoundaries）。
     *           包私有工具类，仅服务端使用。
     */
    public static final class BoundaryChecker {

        private BoundaryChecker() {
        }

        /**
         * 【作用】对单场对局执行一次边界检测（每秒一次，与倒计时 tick 同步）。
         * 【被谁使用】MatchManager（对局 tick 中调用）。包私有，仅服务端。
         */
        public static void checkBoundaries(MatchSession session, MapConfig config) {
            MinecraftServer server = Cssf.getServer();
            if (server == null) return;

            // 【作用】每次检测只解析一次两队生效边界（红/蓝队专属边界优先，未配置回退公共边界），
            //         供全体玩家按队复用，避免逐玩家重复执行回退判定与 isConfigured 检查；
            //         两队生效边界都未配置（含公共边界也未配置）时整体跳过，避免空转
            MapConfig.Boundary redBoundary = config.getBoundaryForTeam(1);
            MapConfig.Boundary blueBoundary = config.getBoundaryForTeam(2);
            boolean anyConfigured = (redBoundary != null && redBoundary.isConfigured())
                    || (blueBoundary != null && blueBoundary.isConfigured());
            if (!anyConfigured) return;

            int warningTimeLimit = config.getBoundaryWarningTime();
            int penaltyKills = config.getBoundaryPenaltyKills();

            for (UUID uuid : session.getAllPlayers()) {
                ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
                if (player == null) continue;

                // 【作用】按玩家队伍取上面已解析的生效边界（队伍未知时回退公共边界）；
                //         生效边界仍未配置（如公共边界也没有）的队伍不做判定
                MapConfig.Boundary boundary = switch (session.getPlayerTeam(uuid)) {
                    case 1 -> redBoundary;
                    case 2 -> blueBoundary;
                    default -> config.getBoundary();
                };
                if (boundary == null || !boundary.isConfigured()) continue;

                Vec3d pos = player.getPos();
                boolean inside = boundary.contains(pos.x, pos.y, pos.z);

                // 【作用】出界处理：累计警告秒数 → 施加黑暗效果 → 周期性倒计时警告 → 超限处决并罚分
                if (!inside) {
                    int warningTime = session.getBoundaryWarningTime(uuid) + 1;
                    session.setBoundaryWarningTime(uuid, warningTime);

                    player.addStatusEffect(new net.minecraft.entity.effect.StatusEffectInstance(
                            net.minecraft.entity.effect.StatusEffects.DARKNESS,
                            40, 0, false, true
                    ));

                    // 【作用】首次出界立即警告，此后每 5 秒及临处决前再警告（文案相同，合并为一个分支）
                    if (warningTime == 1 || warningTime % 5 == 0 || warningTime >= warningTimeLimit) {
                        player.sendMessage(
                                LangUtil.tr("cssf.msg.match.boundary_warning", warningTimeLimit - warningTime),
                                false
                        );
                    }

                    // 【作用】超出警告时限：处决玩家、给对方队伍加罚分击杀、记惩罚死亡并清零计时
                    if (warningTime >= warningTimeLimit) {
                        player.kill();
                        // 爆破模式按回合胜负结算，出界处决不计对方加分（避免死亡竞赛配置残留影响比分/HUD）
                        if (!session.isBombMode()) {
                            int team = session.getPlayerTeam(uuid);
                            if (team == 1) {
                                session.addBlueKills(penaltyKills);
                            } else if (team == 2) {
                                session.addRedKills(penaltyKills);
                            }
                        }
                        PlayerDataManager.getInstance().addPenaltyDeath(uuid);
                        session.resetBoundaryWarningTime(uuid);
                    }
                } else {
                    // 【作用】回到界内：清零该玩家的出界警告计时
                    session.resetBoundaryWarningTime(uuid);
                }
            }
        }
    }
}