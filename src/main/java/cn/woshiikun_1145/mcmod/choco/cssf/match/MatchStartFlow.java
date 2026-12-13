package cn.woshiikun_1145.mcmod.choco.cssf.match;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 【作用】匹配开局流程（四阶段，地图队列与快速匹配共用同一流程）：队列人满（达到开局最低人数）
 *         或快速匹配玩家达成某地图开局条件后——
 *         阶段①开局投票：弹窗询问是否立刻开局（10 秒，超时按反对），玩家投票后向全体
 *         广播实时票数（同意/反对/资格人数）；
 *         同意过半（> 资格人数/2）且同意 ≥ 2 → 立即通过；全员投完按多数判定；
 *         通过 → 聊天播报"<player_name>，您已匹配成功。"并进入阶段②；
 *         超时/未通过 → 聊天提示投票未通过并结束流程（人数仍达标时冷却 10 秒后重新发起）。
 *         阶段②天气投票（仅地图配置了非 DEFAULT 天气时插入，否则跳过）：投票是否使用配置的
 *         对局天气（使用/不使用/弃权，10 秒超时按弃权）；使用票 > 不使用票 → 本局使用配置天气
 *         （会话覆盖），否则本局跟随真实天气（会话覆盖=DEFAULT）；结果聊天播报。
 *         阶段③队伍偏好：弹出界面询问偏爱队伍（T/CT/无偏好，10 秒超时按无偏好）。
 *         阶段④名牌投票：弹出界面投票是否显示玩家名牌（显示/隐藏，10 秒超时按弃票）。
 *         全部完成后开局：统一经 startMatchFromQueue（分队考虑偏好，流程玩家含快速匹配并入者，
 *         天气投票结果写入会话随 HUD 下发）。
 *         快速匹配不再有独立流程：engine 达成开局条件时调 {@link #joinOrStartForMap} 发起或
 *         并入目标地图的流程（key = queueKey(mapId, mode)）。
 * 【被谁使用】QueueManager（地图队列人满时 start、每秒 tick、开局时 startMatchFromQueue、
 *           dissolveQueuesForMap 时 cancelByMap）；QuickMatchEngine（hasFlowForAny 判定、
 *           joinOrStartForMap 发起/并入）；NetworkHandler（MATCH_READY_START_VOTE/TEAM/VOTE/
 *           WEATHER 回包）；仅服务端。
 */
public class MatchStartFlow {

    private static MatchStartFlow instance;

    /** 流程阶段 */
    private static final int PHASE_VOTE = 0;
    private static final int PHASE_WEATHER = 1;
    private static final int PHASE_TEAM = 2;
    private static final int PHASE_NAMETAGS = 3;
    /** 每步时长（秒） */
    private static final int STEP_SECONDS = 10;
    /** 投票未通过后的冷却（毫秒）：防止每秒重复发起投票刷屏 */
    private static final long VOTE_FAIL_COOLDOWN_MILLIS = 10000L;
    /** 队伍偏好取值 */
    public static final String PREF_T = "T";
    public static final String PREF_CT = "CT";
    public static final String PREF_NONE = "NONE";

    /** 进行中的流程（key: 队列 key，即 queueKey(mapId, mode)） */
    private final Map<String, Flow> flows = new HashMap<>();
    /** 各匹配模式上次开局投票未通过时间（毫秒），用于 10 秒冷却（防每秒重复发起投票） */
    private final Map<String, Long> modeVoteFailTime = new HashMap<>();

    /** 单个队列的开局流程状态 */
    private static class Flow {
        final String key;
        final String mapId;
        final String mode;
        /** 地图显示名（快速匹配无具体地图配置时由外部传入展示名） */
        final String mapDisplay;
        final List<UUID> players;
        final Set<UUID> onlineAtStart;
        int phase = PHASE_VOTE;
        long deadlineMillis;
        /** 阶段①开局投票（true=同意 / false=反对；缺省=反对） */
        final Map<UUID, Boolean> startVotes = new HashMap<>();
        /** 天气投票（true=使用配置天气 / false=不使用（跟随真实） / null=弃权）；needsWeatherVote=false 时不进入该阶段 */
        final Map<UUID, Boolean> weatherVotes = new HashMap<>();
        /** 阶段②队伍偏好（缺省=无偏好） */
        final Map<UUID, String> teamPrefs = new HashMap<>();
        /** 阶段③名牌投票（true=显示 / false=隐藏；缺省=弃票不计数） */
        final Map<UUID, Boolean> nameVotes = new HashMap<>();
        /** 是否需要天气投票：地图配置了非 DEFAULT 天气时为 true（开局流程插入天气确认步） */
        final boolean needsWeatherVote;
        /** 发起时的天气配置快照（防流程期间配置被改）；needsWeatherVote=false 时为 "DEFAULT" */
        final String weatherOverride;
        /** 天气投票结算结果（"DEFAULT"=跟随真实；其余=会话覆盖值），开局时写入会话 */
        String weatherResult;

        Flow(String key, String mapId, String mode, String mapDisplay, List<UUID> players, MapConfig config) {
            this.key = key;
            this.mapId = mapId;
            this.mode = mode;
            this.mapDisplay = mapDisplay;
            this.players = players;
            this.onlineAtStart = new HashSet<>(players);
            // 天气配置快照：发起时读取（流程期间管理员改配置不影响本流程的投票与结果）
            String weather = config == null ? "DEFAULT" : config.getWeatherOverride();
            this.weatherOverride = weather;
            this.needsWeatherVote = !"DEFAULT".equals(weather);
            this.weatherResult = null;
        }
    }

    private MatchStartFlow() {}

    public static MatchStartFlow getInstance() {
        if (instance == null) {
            instance = new MatchStartFlow();
        }
        return instance;
    }

    // ==================== 发起与推进 ====================

    /**
     * 【作用】发起流程（人满后调用）：向队列在线玩家推送阶段①开局投票弹窗（10 秒）。
     *         同一模式投票未通过的 10 秒冷却期内不发起（防每秒重复发起刷屏）。
     * @param config 地图配置
     * 【被谁使用】QueueManager#tryMatch（地图队列人满且空闲）、joinOrStartForMap
     *           （快速匹配达成开局条件）。仅服务端。
     */
    public synchronized void start(String key, String mapId, String mode, MapConfig config, List<UUID> queued) {
        if (flows.containsKey(key)) return;
        Long lastFail = modeVoteFailTime.get(mode);
        if (lastFail != null && System.currentTimeMillis() - lastFail < VOTE_FAIL_COOLDOWN_MILLIS) return;
        List<UUID> online = new ArrayList<>();
        for (UUID uuid : queued) {
            ServerPlayerEntity player = getPlayer(uuid);
            if (player != null) online.add(uuid);
        }
        if (online.isEmpty()) return;

        String display = config != null ? config.getDisplayName() : LangUtil.trs("cssf.msg.flow.quick_match_name");
        Flow flow = new Flow(key, mapId, mode, display, online, config);
        flow.deadlineMillis = System.currentTimeMillis() + STEP_SECONDS * 1000L;
        flows.put(key, flow);
        broadcast(flow, phasePayload(flow, STEP_SECONDS));
        Cssf.LOGGER.info("[CSSF - MatchStartFlow] Flow started for queue {} ({} players)", key, online.size());
    }

    /**
     * 【作用】流程每秒推进：开局投票（全员响应/超时）→ 天气投票（有配置时）→ 两步确认
     *         （全员响应/超时）→ 结算开局。
     * 【被谁使用】QueueManager#tryMatch（服务端每秒）。仅服务端。
     */
    public void tick() {
        for (String key : new ArrayList<>(flows.keySet())) {
            Flow flow = flows.get(key);
            if (flow == null) continue;
            Map<UUID, Boolean> currentVotes = switch (flow.phase) {
                case PHASE_VOTE -> flow.startVotes;
                case PHASE_WEATHER -> flow.weatherVotes;
                case PHASE_TEAM -> null;
                default -> flow.nameVotes;
            };
            boolean allResponded = flow.phase == PHASE_TEAM
                    ? flow.teamPrefs.size() >= flow.onlineAtStart.size()
                    : currentVotes.size() >= flow.onlineAtStart.size();
            boolean timeout = System.currentTimeMillis() >= flow.deadlineMillis;
            if (!allResponded && !timeout) continue;

            switch (flow.phase) {
                case PHASE_VOTE -> concludeVote(flow, allResponded);
                case PHASE_WEATHER -> concludeWeather(flow);
                case PHASE_TEAM -> advanceToNameTags(flow);
                case PHASE_NAMETAGS -> conclude(flow);
            }
        }
    }

    /**
     * 阶段①结算：全员投完按多数判定（同意 > 反对）；超时按未通过。
     * 单人流程特例：≥2 票的门槛在数学上不可能满足，按"本人投同意即通过"处理（地图队列单人路径）。
     * 通过 → 逐玩家聊天"<name>，您已匹配成功。"并进入阶段②；未通过 → 广播 DONE 关闭客户端
     * 确认界面（否则界面卡死无法退出）+ 记录冷却 + 播报并结束流程（人数仍达标时冷却 10 秒后
     * 由 tryMatch / joinOrStartForMap 重新发起）。
     */
    private void concludeVote(Flow flow, boolean allVoted) {
        int yes = countYes(flow.startVotes);
        int no = countNo(flow.startVotes);
        boolean passed;
        if (flow.onlineAtStart.size() == 1) {
            passed = allVoted && yes >= 1;
        } else {
            passed = allVoted
                    ? yes > no && yes >= 2
                    : yes > flow.onlineAtStart.size() / 2 && yes >= 2;
        }
        if (!passed) {
            flows.remove(flow.key);
            // 流程终止必须广播 STEP_DONE：客户端确认界面仅在收到 DONE 时关闭，
            // 否则投票失败后界面永久停留（卡死无法退出）
            broadcast(flow, new MatchReadyPayload(MatchReadyPayload.STEP_DONE, "", "", 0, 0, 0, 0, "", ""));
            // 记录本模式投票未通过时间：10 秒冷却期内不重新发起（防每秒重复投票刷屏）
            modeVoteFailTime.put(flow.mode, System.currentTimeMillis());
            chatAll(flow, LangUtil.trs("cssf.msg.flow.start_vote_failed"));
            Cssf.LOGGER.info("[CSSF - MatchStartFlow] Start vote for queue {} FAILED ({} yes / {} no)",
                    flow.key, yes, no);
            return;
        }
        // 匹配成功播报（聊天栏，逐玩家自己的名字）
        for (UUID uuid : flow.players) {
            ServerPlayerEntity player = getPlayer(uuid);
            if (player != null) {
                player.sendMessage(LangUtil.tr("cssf.msg.flow.match_success", player.getName().getString()), false);
            }
        }
        // 天气投票（地图配置了非 DEFAULT 天气时插入）：确认本局是否使用配置天气
        if (flow.needsWeatherVote) {
            flow.phase = PHASE_WEATHER;
            flow.deadlineMillis = System.currentTimeMillis() + STEP_SECONDS * 1000L;
            broadcast(flow, phasePayload(flow, STEP_SECONDS));
            Cssf.LOGGER.info("[CSSF - MatchStartFlow] Start vote for queue {} PASSED ({} yes / {} no), entering weather phase",
                    flow.key, yes, no);
            return;
        }
        // 【修改】死斗等非爆破图没有 T/CT 阵营（队伍偏好无意义，且客户端此前会错误显示 CT/T 选项）：
        //         跳过阶段②直接进入名牌投票；爆破图进入阶段②
        MapConfig flowMap = ConfigManager.getInstance().getMap(flow.mapId);
        boolean bombFlow = flowMap != null && flowMap.isBombMap();
        flow.phase = bombFlow ? PHASE_TEAM : PHASE_NAMETAGS;
        flow.deadlineMillis = System.currentTimeMillis() + STEP_SECONDS * 1000L;
        broadcast(flow, phasePayload(flow, STEP_SECONDS));
        Cssf.LOGGER.info("[CSSF - MatchStartFlow] Start vote for queue {} PASSED ({} yes / {} no), entering {} phase",
                flow.key, yes, no, bombFlow ? "team-preference" : "name-tag (skipped team for non-bomb)");
    }

    /**
     * 天气投票结算：使用票 > 不使用票 → 本局使用配置天气（会话覆盖=配置快照值）；
     * 不使用票 ≥ 使用票（含平票）或全员弃权 → 本局跟随真实天气（会话覆盖=DEFAULT）。
     * 未响应者按弃权不计数。结果随播报后进入队伍偏好（爆破图）或名牌投票（死亡竞赛图）。
     */
    private void concludeWeather(Flow flow) {
        int use = countYes(flow.weatherVotes);
        int skip = countNo(flow.weatherVotes);
        flow.weatherResult = use > skip ? flow.weatherOverride : "DEFAULT";
        // 结果播报（聊天栏，全体流程成员）
        chatAll(flow, LangUtil.trs("cssf.msg.flow.weather_result",
                "DEFAULT".equals(flow.weatherResult)
                        ? LangUtil.trs("cssf.msg.flow.weather_result_default")
                        : LangUtil.trs("cssf.msg.flow.weather_result_use")));
        MapConfig flowMap = ConfigManager.getInstance().getMap(flow.mapId);
        boolean bombFlow = flowMap != null && flowMap.isBombMap();
        flow.phase = bombFlow ? PHASE_TEAM : PHASE_NAMETAGS;
        flow.deadlineMillis = System.currentTimeMillis() + STEP_SECONDS * 1000L;
        broadcast(flow, phasePayload(flow, STEP_SECONDS));
        Cssf.LOGGER.info("[CSSF - MatchStartFlow] Weather vote for queue {} concluded: {} ({} use / {} skip)",
                flow.key, flow.weatherResult, use, skip);
    }

    /** 阶段②结算：未响应者按无偏好；进入阶段③（名牌投票，10 秒）。 */
    private void advanceToNameTags(Flow flow) {
        flow.phase = PHASE_NAMETAGS;
        flow.deadlineMillis = System.currentTimeMillis() + STEP_SECONDS * 1000L;
        broadcast(flow, phasePayload(flow, STEP_SECONDS));
        Cssf.LOGGER.debug("[CSSF - MatchStartFlow] Queue {} advanced to name-tag vote ({} prefs collected)",
                flow.key, flow.teamPrefs.size());
    }

    /** 阶段③结算：未投票者按弃票；显示票 > 隐藏票 → 显示（平票默认隐藏）→ 开局。 */
    private void conclude(Flow flow) {
        flows.remove(flow.key);
        int show = 0;
        int hide = 0;
        for (Boolean v : flow.nameVotes.values()) {
            if (v != null && v) show++;
            else if (v != null) hide++;
        }
        Boolean nameTagsShow = show > hide;
        Map<UUID, String> prefs = new HashMap<>(flow.teamPrefs);
        broadcast(flow, new MatchReadyPayload(MatchReadyPayload.STEP_DONE, "", "", 0, 0, 0, 0, "", ""));

        QueueManager.getInstance().startMatchFromQueue(flow.mapId, flow.mode, flow.players, prefs, nameTagsShow, flow.weatherResult);
        Cssf.LOGGER.info("[CSSF - MatchStartFlow] Flow concluded for queue {}: prefs={}, weather={}",
                flow.key, prefs.size(), flow.weatherResult);
    }

    // ==================== 快速匹配并入（与目标地图共用投票流程） ====================

    /**
     * 【作用】快速匹配达成某地图开局条件时发起或并入该地图的开局流程（与地图队列同用
     *         一个投票流程）：该地图已有进行中流程 → 快速玩家并入（可参与当期投票，向其
     *         下发当前阶段界面）；无流程 → 以"地图队列成员 + 快速玩家"合并发起投票。
     *         投票未通过的 10 秒冷却期内 start() 不发起（返回 false，引擎本秒自然跳过）。
     * @return true=这些快速玩家已被某流程覆盖（流程新建、并入或已存在）
     * 【被谁使用】QuickMatchEngine#tryQuickMatch。仅服务端。
     */
    public synchronized boolean joinOrStartForMap(String mapId, String mode,
                                                  List<UUID> mapQueuePlayers, List<UUID> quickPlayers) {
        String key = QueueManager.queueKey(mapId, mode);
        Flow flow = flows.get(key);
        if (flow != null) {
            // 并入：快速玩家加入当前流程（计入资格人数，可参与当期投票），并下发当前阶段界面
            List<UUID> added = new ArrayList<>();
            for (UUID uuid : quickPlayers) {
                if (!flow.players.contains(uuid)) {
                    flow.players.add(uuid);
                    flow.onlineAtStart.add(uuid);
                    added.add(uuid);
                }
            }
            if (!added.isEmpty()) {
                MatchReadyPayload payload = phasePayload(flow, remainingSecondsOf(flow));
                MinecraftServer server = Cssf.getServer();
                if (server != null) {
                    for (UUID uuid : added) {
                        ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
                        if (player != null) NetworkHandler.sendMatchReady(player, payload);
                    }
                }
                Cssf.LOGGER.info("[CSSF - MatchStartFlow] {} quick player(s) joined flow {} at phase {}",
                        added.size(), key, flow.phase);
            }
            return true;
        }
        // 无流程：合并地图队列成员与快速玩家发起投票
        MapConfig config = ConfigManager.getInstance().getMap(mapId);
        if (config == null) return false;
        List<UUID> combined = new ArrayList<>(mapQueuePlayers);
        for (UUID uuid : quickPlayers) {
            if (!combined.contains(uuid)) combined.add(uuid);
        }
        start(key, mapId, mode, config, combined);
        return flows.containsKey(key);
    }

    /**
     * 【作用】判断指定玩家中是否有任一者已处于进行中的开局流程（含全部阶段与全部模式）。
     * 【被谁使用】QuickMatchEngine#tryQuickMatch（流程进行中时引擎本秒跳过）。仅服务端。
     */
    public synchronized boolean hasFlowForAny(List<UUID> players) {
        for (Flow flow : flows.values()) {
            for (UUID uuid : players) {
                if (flow.players.contains(uuid)) return true;
            }
        }
        return false;
    }

    /**
     * 按流程当前阶段构造推送载荷：阶段①携带实时票数与投票状况名单 JSON，其余阶段票数为 0；
     * 全部阶段携带已匹配玩家名单（弹窗玩家行展示，本人高亮由客户端按名字比对）。
     * 【被谁使用】start/joinOrStartForMap/concludeVote/advanceToNameTags/handleStartVote。仅服务端。
     */
    private MatchReadyPayload phasePayload(Flow flow, int remainingSeconds) {
        String playersJson = buildPlayersJson(flow);
        if (flow.phase == PHASE_VOTE) {
            int yes = countYes(flow.startVotes);
            int no = countNo(flow.startVotes);
            return new MatchReadyPayload(MatchReadyPayload.STEP_START_VOTE,
                    flow.mapDisplay, QueueManager.modeDisplayName(flow.mode), remainingSeconds,
                    yes, no, flow.onlineAtStart.size(), playersJson, buildVotesJson(flow.startVotes));
        }
        if (flow.phase == PHASE_WEATHER) {
            // 天气投票同样下发投票状况名单（使用/不使用/弃权 三组），客户端行标签随步骤切换
            return new MatchReadyPayload(MatchReadyPayload.STEP_WEATHER,
                    flow.mapDisplay, QueueManager.modeDisplayName(flow.mode), remainingSeconds, 0, 0, 0,
                    playersJson, buildVotesJson(flow.weatherVotes));
        }
        if (flow.phase == PHASE_TEAM) {
            // 阶段②同样下发投票状况名单（T/CT/无偏好 三组），客户端把行标签换成队伍选项后实时展示
            return new MatchReadyPayload(MatchReadyPayload.STEP_TEAM,
                    flow.mapDisplay, QueueManager.modeDisplayName(flow.mode), remainingSeconds, 0, 0, 0,
                    playersJson, buildVotesJson(teamPrefsAsVotes(flow.teamPrefs)));
        }
        return new MatchReadyPayload(MatchReadyPayload.STEP_NAMETAGS,
                flow.mapDisplay, QueueManager.modeDisplayName(flow.mode), remainingSeconds, 0, 0, 0,
                playersJson, buildVotesJson(flow.nameVotes));
    }

    /**
     * 【作用】构建已匹配玩家名单 JSON（名字数组）：流程全体成员（在线取实时名，离线跳过）。
     * 【被谁使用】phasePayload。仅服务端。
     * 参数：flow 开局流程
     * 返回值：紧凑 JSON 数组字符串
     */
    private String buildPlayersJson(Flow flow) {
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (UUID uuid : flow.players) {
            ServerPlayerEntity player = getPlayer(uuid);
            if (player != null) arr.add(player.getName().getString());
        }
        return arr.toString();
    }

    /**
     * 【作用】构建投票状况名单 JSON：{"yes":["p1"],"no":["p2"],"abstain":["p3"]}——
     *         开局投票 yes/no=同意/反对、abstain=弃权；名牌投票 yes=显示、no=隐藏；
     *         队伍偏好经 teamPrefsAsVotes 映射后复用本方法（T/CT/无偏好）。
     * 【被谁使用】phasePayload（阶段①②③）。仅服务端。
     * 参数：votes 投票记录（值 true/false/null=弃权）
     * 返回值：紧凑 JSON 对象字符串
     */
    private String buildVotesJson(Map<UUID, Boolean> votes) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        com.google.gson.JsonArray yes = new com.google.gson.JsonArray();
        com.google.gson.JsonArray no = new com.google.gson.JsonArray();
        com.google.gson.JsonArray abstain = new com.google.gson.JsonArray();
        for (Map.Entry<UUID, Boolean> e : votes.entrySet()) {
            ServerPlayerEntity player = getPlayer(e.getKey());
            String name = player != null ? player.getName().getString() : e.getKey().toString().substring(0, 8);
            Boolean v = e.getValue();
            if (v == null) abstain.add(name);
            else if (v) yes.add(name);
            else no.add(name);
        }
        o.add("yes", yes);
        o.add("no", no);
        o.add("abstain", abstain);
        return o.toString();
    }

    /**
     * 【作用】把队伍偏好映射为投票分组语义，复用 buildVotesJson：
     *         PREF_T → yes 组（客户端行标签显示为 T）、PREF_CT → no 组（CT）、
     *         其余（PREF_NONE/空值）→ abstain 组（客户端行标签显示为无偏好）。
     * 【被谁使用】phasePayload（阶段②队伍偏好名单）。仅服务端。
     * 参数：prefs 玩家队伍偏好
     * 返回值：与 buildVotesJson 同构的投票记录（null 值表示弃权组）
     */
    private static Map<UUID, Boolean> teamPrefsAsVotes(Map<UUID, String> prefs) {
        Map<UUID, Boolean> votes = new HashMap<>();
        for (Map.Entry<UUID, String> e : prefs.entrySet()) {
            String pref = e.getValue();
            votes.put(e.getKey(), PREF_T.equals(pref) ? Boolean.TRUE
                    : PREF_CT.equals(pref) ? Boolean.FALSE : null);
        }
        return votes;
    }

    /** 计算流程当前步骤剩余秒数（向上保底 0）。 */
    private static int remainingSecondsOf(Flow flow) {
        return (int) Math.max(0, (flow.deadlineMillis - System.currentTimeMillis()) / 1000L);
    }

    // ==================== 玩家回包 ====================

    /**
     * 【作用】阶段①回包：开局投票（target="YES"/"NO"/"ABSTAIN"——ABSTAIN=弃权，
     *         记录为 null 不计入同意/反对但占用响应名额）。记录成功后向流程全体广播
     *         携带实时票数与投票状况名单的更新（投票后弹窗实时展示）。
     * 【被谁使用】NetworkHandler MATCH_READY_START_VOTE 分支。仅服务端。
     */
    public void handleStartVote(ServerPlayerEntity player, String target) {
        Flow flow = flowOf(player);
        if (flow == null || flow.phase != PHASE_VOTE) return;
        String t = target == null ? "" : target;
        Boolean agree = "YES".equalsIgnoreCase(t) ? Boolean.TRUE
                : "NO".equalsIgnoreCase(t) ? Boolean.FALSE
                : "ABSTAIN".equalsIgnoreCase(t) ? null : Boolean.FALSE;
        if (flow.startVotes.containsKey(player.getUuid())) {
            player.sendMessage(LangUtil.tr("cssf.msg.flow.already_voted"), false);
            return;
        }
        flow.startVotes.put(player.getUuid(), agree);
        player.sendMessage(LangUtil.tr("cssf.msg.flow.start_vote_recorded",
                agree == null ? LangUtil.trs("cssf.msg.flow.vote_abstain")
                        : agree ? LangUtil.trs("cssf.msg.flow.vote_now") : LangUtil.trs("cssf.msg.flow.vote_later")), false);
        // 投票实时状况：向流程全体推送更新后的票数与名单（投票后弹窗实时展示）
        broadcast(flow, phasePayload(flow, remainingSecondsOf(flow)));
    }

    /**
     * 【作用】阶段②回包：记录玩家偏爱队伍（target="T"/"CT"/"NONE"，非法值按无偏好）。
     *         记录成功后向流程全体广播携带最新队伍偏好名单的更新（投票状况卡片实时展示）。
     * 【被谁使用】NetworkHandler MATCH_READY_TEAM 分支。仅服务端。
     */
    public void handleTeam(ServerPlayerEntity player, String target) {
        Flow flow = flowOf(player);
        if (flow == null || flow.phase != PHASE_TEAM) return;
        String pref = switch (target == null ? "" : target.toUpperCase()) {
            case "T" -> PREF_T;
            case "CT" -> PREF_CT;
            default -> PREF_NONE;
        };
        if (flow.teamPrefs.putIfAbsent(player.getUuid(), pref) != null) {
            player.sendMessage(LangUtil.tr("cssf.msg.flow.already_chose_team"), false);
            return;
        }
        player.sendMessage(LangUtil.tr("cssf.msg.flow.team_pref_recorded", switch (pref) {
            case PREF_T -> LangUtil.trs("cssf.msg.flow.pref_t");
            case PREF_CT -> LangUtil.trs("cssf.msg.flow.pref_ct");
            default -> LangUtil.trs("cssf.msg.flow.pref_none");
        }), false);
        // 队伍偏好实时状况：向流程全体推送更新后的名单（与阶段①/③一致）
        broadcast(flow, phasePayload(flow, remainingSecondsOf(flow)));
    }

    /**
     * 【作用】阶段③回包：名牌投票（target="SHOW"/"HIDE"/"ABSTAIN"；不回包 = 弃票）。
     *         ABSTAIN=显式弃权，计入已响应名额但不计入显示/隐藏票数。
     *         记录成功后向流程全体广播携带最新投票状况名单的更新（卡片实时展示）。
     * 【被谁使用】NetworkHandler MATCH_READY_VOTE 分支。仅服务端。
     */
    public void handleVote(ServerPlayerEntity player, String target) {
        Flow flow = flowOf(player);
        if (flow == null || flow.phase != PHASE_NAMETAGS) return;
        String t = target == null ? "" : target;
        Boolean show = "SHOW".equalsIgnoreCase(t) ? Boolean.TRUE
                : "HIDE".equalsIgnoreCase(t) ? Boolean.FALSE
                : "ABSTAIN".equalsIgnoreCase(t) ? null : Boolean.FALSE;
        if (flow.nameVotes.containsKey(player.getUuid())) {
            player.sendMessage(LangUtil.tr("cssf.msg.flow.already_voted"), false);
            return;
        }
        flow.nameVotes.put(player.getUuid(), show);
        player.sendMessage(LangUtil.tr("cssf.msg.flow.nametags_recorded",
                show == null ? LangUtil.trs("cssf.msg.flow.vote_abstain")
                        : show ? LangUtil.trs("cssf.msg.flow.nametags_show_opt") : LangUtil.trs("cssf.msg.flow.nametags_hide_opt")), false);
        // 投票实时状况：向流程全体推送更新后的名单（与阶段①一致）
        broadcast(flow, phasePayload(flow, remainingSecondsOf(flow)));
    }

    /**
     * 【作用】天气投票回包（target="USE"/"SKIP"/"ABSTAIN"；不回包 = 弃权）：
     *         USE=使用配置的对局天气、SKIP=不使用（本局跟随真实）、ABSTAIN=显式弃权
     *         （计入已响应名额但不计入使用/不使用票数）。
     *         记录成功后向流程全体广播携带最新投票状况名单的更新（卡片实时展示）。
     * 【被谁使用】NetworkHandler MATCH_READY_WEATHER 分支。仅服务端。
     */
    public void handleWeather(ServerPlayerEntity player, String target) {
        Flow flow = flowOf(player);
        if (flow == null || flow.phase != PHASE_WEATHER) return;
        String t = target == null ? "" : target;
        Boolean use = "USE".equalsIgnoreCase(t) ? Boolean.TRUE
                : "SKIP".equalsIgnoreCase(t) ? Boolean.FALSE
                : "ABSTAIN".equalsIgnoreCase(t) ? null : Boolean.FALSE;
        if (flow.weatherVotes.containsKey(player.getUuid())) {
            player.sendMessage(LangUtil.tr("cssf.msg.flow.already_voted"), false);
            return;
        }
        flow.weatherVotes.put(player.getUuid(), use);
        player.sendMessage(LangUtil.tr("cssf.msg.flow.weather_recorded",
                use == null ? LangUtil.trs("cssf.msg.flow.vote_abstain")
                        : use ? LangUtil.trs("cssf.msg.flow.weather_use_opt") : LangUtil.trs("cssf.msg.flow.weather_skip_opt")), false);
        // 投票实时状况：向流程全体推送更新后的名单（与阶段①一致）
        broadcast(flow, phasePayload(flow, remainingSecondsOf(flow)));
    }

    /** 玩家所在的进行中流程（不在任何流程返回 null）。 */
    private Flow flowOf(ServerPlayerEntity player) {
        for (Flow flow : flows.values()) {
            if (flow.onlineAtStart.contains(player.getUuid())) return flow;
        }
        return null;
    }

    // ==================== 清理与工具 ====================

    /**
     * 【作用】取消指定地图的进行中流程（队列被外部解散/地图被其他路径开局时调用，防僵死流程）：
     *         取消前向流程全体广播 DONE，关闭客户端确认界面并复位"用户已关闭弹窗"标记。
     * 【被谁使用】QueueManager#dissolveQueuesForMap。仅服务端。
     */
    public synchronized void cancelByMap(String mapId) {
        flows.keySet().removeIf(key -> {
            Flow flow = flows.get(key);
            if (flow == null || !flow.mapId.equals(mapId)) return false;
            broadcast(flow, new MatchReadyPayload(MatchReadyPayload.STEP_DONE, "", "", 0, 0, 0, 0, "", ""));
            return true;
        });
    }

    /** 统计同意票数（null 值不计）。 */
    private static int countYes(Map<UUID, Boolean> votes) {
        int yes = 0;
        for (Boolean v : votes.values()) {
            if (v != null && v) yes++;
        }
        return yes;
    }

    /** 统计反对票数（null=弃权不计；与 countYes 对称，弃权不参与多数判定）。 */
    private static int countNo(Map<UUID, Boolean> votes) {
        int no = 0;
        for (Boolean v : votes.values()) {
            if (v != null && !v) no++;
        }
        return no;
    }

    /** 向流程全体在线玩家推送匹配成功流程包。 */
    private void broadcast(Flow flow, MatchReadyPayload payload) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        for (UUID uuid : flow.players) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                NetworkHandler.sendMatchReady(player, payload);
            }
        }
    }

    /** 向流程全体在线玩家发送聊天消息。 */
    private void chatAll(Flow flow, String message) {
        for (UUID uuid : flow.players) {
            ServerPlayerEntity player = getPlayer(uuid);
            if (player != null) {
                player.sendMessage(Text.literal(message), false);
            }
        }
    }

    /** 按 UUID 查找在线玩家（离线返回 null）。 */
    private ServerPlayerEntity getPlayer(UUID uuid) {
        MinecraftServer server = Cssf.getServer();
        return server != null ? server.getPlayerManager().getPlayer(uuid) : null;
    }
}
