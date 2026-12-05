package cn.woshiikun_1145.mcmod.choco.cssf.match;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.api.VoteApi;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchStatusPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload.VoteHudEvent;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombRoundManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 【作用】对局内投票管理器：加时赛投票与踢人投票的发起、计票、超时判定与结果执行。
 *         每场对局同一时间最多一个投票（activeVotes 按 sessionId 存放），投票时长 30 秒，
 *         同意票过在线人数半数即通过；也支持"剩余票不可能过半"时提前判负。
 * 【被谁使用】MatchManager（加时赛触发 startOvertimeVote、对局结束前检查 hasActiveVote）、
 *           NetworkHandler（玩家按 F7/F8 投票 handleVote）、ModCommands（/cssf vote、/cssf votekick 命令）、
 *           MatchScheduler（每秒 tick 推进倒计时）；其中 startOvertimeVote(UUID)/startKickVote(UUID,UUID)/
 *           handleVote(UUID,boolean)/getVoteStatus 为 VoteApi 外部 API 入口。仅服务端。
 */
public class VoteManager implements VoteApi {
    // 单例实例（getInstance 懒加载）
    private static VoteManager instance;
    /** 进行中的投票，key: 对局 sessionId（每场对局同时最多一个投票） */
    private final Map<String, VoteSession> activeVotes;
    // key: 发起者 UUID, value: 上次发起投票的时间戳（毫秒）
    private final Map<UUID, Long> kickCooldowns;

    private VoteManager() {
        this.activeVotes = new ConcurrentHashMap<>();
        this.kickCooldowns = new ConcurrentHashMap<>();
    }

    // 单例入口（懒加载）
    public static VoteManager getInstance() {
        if (instance == null) {
            instance = new VoteManager();
        }
        return instance;
    }

    // ==================== API 实现 ====================

    /**
     * 【作用】发起暂停投票（/cssf vote pause，对局内玩家）：发起即消耗本队暂停次数（每队每场 3 次，
     *         失败不退还）；本队在线仅发起者 1 人 → 跳过投票立即暂停；多人 → 向本队在线成员发起
     *         队伍内部投票（30 秒，同意 ≥ 2 人通过，反对/不投不阻塞通过），通过后按阶段路由生效
     *         （阶段 1 立即暂停；阶段 2/3 爆破挂起下回合、死斗立即暂停，见 PauseManager）。
     *         已暂停中/已有其他投票进行中/次数用尽/非对局成员均拒绝。
     * 【被谁使用】ModCommands（/cssf vote pause）。仅服务端。
     * 参数：initiator 发起玩家（必须在对局内）
     * 返回值：无
     */
    public void startPauseVote(ServerPlayerEntity initiator) {
        UUID initiatorUuid = initiator.getUuid();
        MatchSession session = MatchManager.getInstance().getPlayerSession(initiatorUuid);
        if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED
                || !session.isPlayerInGame(initiatorUuid)) {
            initiator.sendMessage(LangUtil.tr("cssf.msg.vote.voter_not_in_match"), false);
            return;
        }
        if (session.isPaused()) {
            initiator.sendMessage(LangUtil.tr("cssf.msg.pause.already_paused"), false);
            return;
        }
        String sessionId = session.getSessionId();
        if (activeVotes.containsKey(sessionId)) {
            initiator.sendMessage(LangUtil.tr("cssf.msg.vote.vote_in_progress"), false);
            return;
        }
        int team = session.getPlayerTeam(initiatorUuid);
        int used = session.getPauseUsedCount(team);
        if (used >= PauseManager.MAX_PAUSES_PER_TEAM) {
            initiator.sendMessage(LangUtil.tr("cssf.msg.pause.no_times_left", used), false);
            return;
        }
        // 发起即消耗暂停次数（投票失败不退还，防刷屏重发起）
        session.addPauseUsedCount(team);

        // 本队在线成员（投票与播报范围均限本队）
        Set<UUID> teamMembers = team == 1 ? session.getRedPlayers() : session.getBluePlayers();
        int onlineTeam = countOnlinePlayers(teamMembers);

        if (onlineTeam <= 1) {
            // 本队仅发起者一人：无需投票，立即暂停（按阶段路由生效）
            initiator.sendMessage(LangUtil.tr("cssf.msg.pause.single_member"), false);
            PauseManager.getInstance().applyPauseVoteResult(session);
            return;
        }

        VoteSession vote = new VoteSession(VoteType.PAUSE, sessionId, initiatorUuid, 2, 30);
        activeVotes.put(sessionId, vote);

        String initiatorName = initiator.getName().getString();
        broadcastVoteMessageToTeam(session, teamMembers, LangUtil.trs("cssf.msg.pause.vote_start",
                initiatorName, session.teamDisplayName(team), onlineTeam));
        broadcastVoteHud(session, vote, VoteHudEvent.START,
                LangUtil.trs("cssf.msg.pause.hud_title"), initiatorName, false, teamMembers);
        Cssf.LOGGER.info("[CSSF - VoteManager] Started pause vote for match {} team {} (used {}/{})",
                sessionId, team, used + 1, PauseManager.MAX_PAUSES_PER_TEAM);
    }


    /**
     * 【作用】发起加时赛投票：向对局全员广播投票提示（30 秒，同意过半则加时 30 秒）；
     *         在线人数不足 2 人直接判平局结束对局。
     * 【被谁使用】VoteApi 外部 API 入口；内部重载 startOvertimeVote(MatchSession) 委托到此。
     */
    @Override
    public void startOvertimeVote(UUID matchId) {
        MatchSession session = resolveSession(matchId);
        if (session == null) return;

        String sessionId = session.getSessionId();

        if (activeVotes.containsKey(sessionId)) return;

        Set<UUID> allPlayers = session.getAllPlayers();
        int onlineCount = countOnlinePlayers(allPlayers);

        if (onlineCount < 2) {
            MatchManager.getInstance().endMatch(session, LangUtil.trs("cssf.msg.vote.end_not_enough"), 0);
            return;
        }

        int requiredYes = (onlineCount / 2) + 1;

        VoteSession vote = new VoteSession(
                VoteType.OVERTIME,
                sessionId,
                null,
                requiredYes,
                30
        );

        activeVotes.put(sessionId, vote);

        String message = LangUtil.trs("cssf.msg.vote.overtime_msg", requiredYes);

        broadcastVoteMessage(session, message);
        // 【作用】加时投票 HUD 发起（CS2 风格左侧滑入面板）
        broadcastVoteHud(session, vote, VoteHudEvent.START, LangUtil.trs("cssf.msg.vote.overtime_hud_title"),
                LangUtil.trs("cssf.msg.vote.hud_source_matchmaking"));
        Cssf.LOGGER.info("[CSSF - VoteManager] Started overtime vote for match {}", sessionId);
    }

    /**
     * 【作用】以 MatchSession 为参数的加时赛投票发起入口（把 session 转 UUID 后委托）。
     * 【被谁使用】MatchManager（对局计时器走完且配置了加时赛规则时触发）。
     */
    public void startOvertimeVote(MatchSession session) {
        if (session == null) return;
        startOvertimeVote(UUID.fromString(session.getSessionId()));
    }

    /**
     * 【作用】发起爆破模式加时继续投票（加时 3:3 平时触发）：过半同意 → 开始下一场加时；
     *         拒绝 → 比赛以平局结束。结果回调至 BombRoundManager.onOvertimeVoteResult。
     * 【被谁使用】BombRoundManager（加时 3:3 时）。仅服务端。
     */
    public void startBombContinueVote(MatchSession session) {
        if (session == null) return;
        String sessionId = session.getSessionId();
        if (activeVotes.containsKey(sessionId)) return;

        Set<UUID> allPlayers = session.getAllPlayers();
        int onlineCount = countOnlinePlayers(allPlayers);
        if (onlineCount < 2) {
            // 无人可投：直接按平局结束（与加时投票的最低人数规则一致）
            BombRoundManager.getInstance().onOvertimeVoteResult(session, false);
            return;
        }

        int requiredYes = (onlineCount / 2) + 1;
        VoteSession vote = new VoteSession(VoteType.BOMB_OT, sessionId, null, requiredYes, 30);
        activeVotes.put(sessionId, vote);

        broadcastVoteMessage(session, LangUtil.trs("cssf.msg.vote.overtime2_msg", requiredYes));
        // 【作用】爆破加时继续投票 HUD 发起（CS2 风格左侧滑入面板）
        broadcastVoteHud(session, vote, VoteHudEvent.START, LangUtil.trs("cssf.msg.vote.overtime2_hud_title"),
                LangUtil.trs("cssf.msg.vote.hud_source_matchmaking"));
        Cssf.LOGGER.info("[CSSF - VoteManager] Started bomb OT continue vote for match {}", sessionId);
    }

    /**
     * 【作用】以 UUID 指定发起者与目标发起踢人投票（把 UUID 解析为在线玩家后委托）。
     * 【被谁使用】VoteApi 外部 API 入口（集成方持有 UUID 时调用）。
     */
    @Override
    public void startKickVote(UUID playerUuid, UUID targetUuid) {
        ServerWorld world = getWorld();
        if (world == null) return;

        ServerPlayerEntity initiator = world.getServer().getPlayerManager().getPlayer(playerUuid);
        ServerPlayerEntity target = world.getServer().getPlayerManager().getPlayer(targetUuid);

        if (initiator == null || target == null) {
            Cssf.LOGGER.warn("[CSSF - VoteManager] Initiator or target not found for kick vote");
            return;
        }

        startKickVote(initiator, target);
    }

    /**
     * 【作用】发起踢人投票：校验发起者冷却（按目标所在地图配置）、目标在对局中、
     *         无进行中投票、在线人数 ≥2，通过后记录冷却并广播投票提示。
     * 【被谁使用】ModCommands（/cssf votekick 命令，支持控制台发起）、内部 UUID 重载委托。
     */
    public void startKickVote(ServerPlayerEntity initiator, ServerPlayerEntity target) {
        UUID targetUuid = target.getUuid();
        MatchSession session = MatchManager.getInstance().getPlayerSession(targetUuid);

        // ===== 冷却检查：针对发起者（控制台发起时 initiator 为 null，跳过冷却） =====
        // 冷却时长按目标所在地图的配置（kickCooldownSeconds）
        if (initiator != null && session != null) {
            UUID initiatorUuid = initiator.getUuid();
            MapConfig mapConfig = ConfigManager.getInstance().getMap(session.getMapName());
            long cooldownMillis = (mapConfig != null ? mapConfig.getKickCooldownSeconds() : 60) * 1000L;
            long lastVoteTime = kickCooldowns.getOrDefault(initiatorUuid, 0L);
            if (lastVoteTime != 0 && System.currentTimeMillis() - lastVoteTime < cooldownMillis) {
                long remaining = (cooldownMillis - (System.currentTimeMillis() - lastVoteTime)) / 1000;
                initiator.sendMessage(LangUtil.tr("cssf.msg.vote.kick_cooldown", remaining), false);
                return;
            }
        }

        // 检查目标是否可踢
        if (session == null) {
            if (initiator != null) {
                initiator.sendMessage(LangUtil.tr("cssf.msg.vote.target_not_in_match"), false);
            }
            return;
        }

        String sessionId = session.getSessionId();

        if (activeVotes.containsKey(sessionId)) {
            if (initiator != null) {
                initiator.sendMessage(LangUtil.tr("cssf.msg.vote.vote_in_progress"), false);
            }
            return;
        }

        if (initiator != null && !session.isPlayerInGame(initiator.getUuid())) {
            initiator.sendMessage(LangUtil.tr("cssf.msg.vote.not_in_target_match"), false);
            return;
        }

        Set<UUID> allPlayers = session.getAllPlayers();
        int onlineCount = countOnlinePlayers(allPlayers);

        if (onlineCount < 2) {
            if (initiator != null) {
                initiator.sendMessage(LangUtil.tr("cssf.msg.vote.not_enough_players"), false);
            }
            return;
        }

        int requiredYes = (onlineCount / 2) + 1;

        // ===== 记录发起者的冷却（控制台不记录） =====
        if (initiator != null) {
            kickCooldowns.put(initiator.getUuid(), System.currentTimeMillis());
        }

        VoteSession vote = new VoteSession(
                VoteType.KICK,
                sessionId,
                targetUuid,
                requiredYes,
                30
        );

        activeVotes.put(sessionId, vote);

        String initiatorName = (initiator != null) ? initiator.getName().getString() : LangUtil.trs("cssf.msg.vote.console_name");
        String message = LangUtil.trs("cssf.msg.vote.kick_msg",
                initiatorName, target.getName().getString(), requiredYes);

        broadcastVoteMessage(session, message);
        // 【作用】踢人投票 HUD 发起（CS2 风格左侧滑入面板）
        broadcastVoteHud(session, vote, VoteHudEvent.START,
                LangUtil.trs("cssf.msg.vote.kick_hud_title", target.getName().getString()), initiatorName);
        Cssf.LOGGER.info("[CSSF - VoteManager] Started kick vote for {} by {}", target.getName().getString(), initiatorName);
    }

    /**
     * 【作用】暂停投票专用投票入口（/cssf vote pauseyes/pauseno）：校验当前进行中的投票类型
     *         必须为暂停投票后才进入通用计票（语义隔离，防止误投到同时进行中的踢人/加时投票）。
     * 【被谁使用】ModCommands（pauseyes/pauseno 命令）。仅服务端。
     * 参数：voter 投票玩家；agree true=同意 / false=反对
     * 返回值：无
     */
    public void handlePauseVoteInput(ServerPlayerEntity voter, boolean agree) {
        MatchSession session = MatchManager.getInstance().getPlayerSession(voter.getUuid());
        if (session == null) {
            voter.sendMessage(LangUtil.tr("cssf.msg.vote.voter_not_in_match"), false);
            return;
        }
        VoteSession vote = activeVotes.get(session.getSessionId());
        if (vote == null || vote.type != VoteType.PAUSE) {
            voter.sendMessage(LangUtil.tr("cssf.msg.pause.no_active_pause_vote"), false);
            return;
        }
        handleVote(voter, agree);
    }

    /**
     * 【作用】以 UUID 指定投票人进行投票（解析为在线玩家后委托）。
     * 【被谁使用】VoteApi 外部 API 入口（集成方持有 UUID 时调用）。
     */
    @Override
    public void handleVote(UUID playerUuid, boolean agree) {
        ServerWorld world = getWorld();
        if (world == null) return;

        ServerPlayerEntity voter = world.getServer().getPlayerManager().getPlayer(playerUuid);
        if (voter == null) return;

        handleVote(voter, agree);
    }

    /**
     * 【作用】处理一次投票：去重校验 → 记票并广播进度 → 【修改】统一提前结算（所有投票同规则）——
     *         ① 同意票 > 参与者总数/2 且同意 ≥ 2：反对票已无法翻盘，立即通过并执行结果（踢人立即踢出/加时立即加时）；
     *         ② 全员（在线参与者）投完：票型已定，立即按多数判定；
     *         ③ 剩余票已不可能过半则立即判负。原有超时结算保留为兜底。
     * 【被谁使用】NetworkHandler（客户端 F7/F8 按键的 VOTE_YES/VOTE_NO payload）、
     *           ModCommands（/cssf vote yes/no 命令）、内部 UUID 重载委托。
     */
    public void handleVote(ServerPlayerEntity voter, boolean agree) {
        UUID voterUuid = voter.getUuid();

        MatchSession session = MatchManager.getInstance().getPlayerSession(voterUuid);
        if (session == null) {
            voter.sendMessage(LangUtil.tr("cssf.msg.vote.voter_not_in_match"), false);
            return;
        }

        String sessionId = session.getSessionId();
        VoteSession vote = activeVotes.get(sessionId);

        if (vote == null) {
            voter.sendMessage(LangUtil.tr("cssf.msg.vote.no_active_vote"), false);
            return;
        }

        if (vote.voters.contains(voterUuid)) {
            voter.sendMessage(LangUtil.tr("cssf.msg.vote.already_voted"), false);
            return;
        }

        // 【暂停投票】队伍内部投票：仅发起队成员可投，计票/播报/HUD 更新均限本队范围；
        //            通过条件=同意 ≥ 2（requiredYes=2），反对/不投不阻塞通过
        if (vote.type == VoteType.PAUSE) {
            handlePauseVote(vote, session, voter, agree);
            return;
        }

        vote.voters.add(voterUuid);
        vote.choices.put(voterUuid, agree);
        if (agree) {
            vote.yesVotes++;
        } else {
            vote.noVotes++;
        }

        String progress = LangUtil.trs("cssf.msg.vote.progress", vote.yesVotes, vote.noVotes, vote.requiredYes);
        broadcastVoteMessage(session, progress);
        // 【作用】投票 HUD 计票更新（票数/本人票态逐玩家定向下发）
        broadcastVoteHud(session, vote, VoteHudEvent.UPDATE, null, null);

        // 【修改】统一提前结算①：同意过半（> 参与者总数/2）且同意 ≥ 2 → 立即通过并执行
        //        （发起时已强制在线人数 ≥ 2，requiredYes ≥ 2，故达标票数天然满足 ≥ 2）
        if (vote.yesVotes >= vote.requiredYes && vote.yesVotes >= 2) {
            executeVoteResult(vote, session, true);
            activeVotes.remove(sessionId);
            return;
        }

        // 【修改】统一提前结算②：全员投完（所有在线参与者均已表态）→ 立即按多数判定
        //         （用"在线且未投票人数=0"判定，防止已投票后离线的成员误判成"还有票未投"，
        //          也避免已离线未投票者阻断全员投完的判定）
        if (vote.choices.size() > 0
                && countOnlinePlayersNotVoted(session.getAllPlayers(), vote.voters) <= 0) {
            executeVoteResult(vote, session, vote.yesVotes > vote.noVotes);
            activeVotes.remove(sessionId);
            return;
        }

        // 提前结算③（原保留）：剩余票源 = 在线且尚未投票的玩家——已投票后离线的玩家不再占名额，
        // 否则 remaining 被低估，会在仍有在线玩家可投票时被提前判负
        int remainingVoters = countOnlinePlayersNotVoted(session.getAllPlayers(), vote.voters);
        if (vote.yesVotes + remainingVoters < vote.requiredYes) {
            executeVoteResult(vote, session, false);
            activeVotes.remove(sessionId);
        }
    }

    /**
     * 【作用】暂停投票计票（队伍内部投票，handleVote 的 PAUSE 分流入口）：
     *         仅发起队成员可投（非本队拒绝并提示）；计票后即时判定——
     *         ① 同意 ≥ requiredYes（=2）立即通过并按阶段路由生效；
     *         ② 本队在线成员全员表态且未达标 → 立即失败；超时由 tick 兜底结算。
     *         计票进度与 HUD 更新均仅向本队在线成员广播。
     * 【被谁使用】handleVote（PAUSE 分流）。仅服务端。
     * 参数：vote 暂停投票会话；session 对局会话；voter 投票玩家；agree true=同意 / false=反对
     * 返回值：无
     */
    private void handlePauseVote(VoteSession vote, MatchSession session, ServerPlayerEntity voter, boolean agree) {
        UUID voterUuid = voter.getUuid();
        Set<UUID> teamMembers = session.getPlayerTeam(vote.target) == 1
                ? session.getRedPlayers() : session.getBluePlayers();
        if (!teamMembers.contains(voterUuid)) {
            voter.sendMessage(LangUtil.tr("cssf.msg.pause.voter_not_in_team"), false);
            return;
        }

        vote.voters.add(voterUuid);
        vote.choices.put(voterUuid, agree);
        if (agree) {
            vote.yesVotes++;
        } else {
            vote.noVotes++;
        }

        broadcastVoteMessageToTeam(session, teamMembers,
                LangUtil.trs("cssf.msg.vote.progress", vote.yesVotes, vote.noVotes, vote.requiredYes));
        broadcastVoteHud(session, vote, VoteHudEvent.UPDATE, null, null, false, teamMembers);

        if (vote.yesVotes >= vote.requiredYes) {
            executeVoteResult(vote, session, true);
            activeVotes.remove(session.getSessionId());
            return;
        }
        if (vote.choices.size() > 0 && countOnlinePlayersNotVoted(teamMembers, vote.voters) <= 0) {
            executeVoteResult(vote, session, false);
            activeVotes.remove(session.getSessionId());
        }
    }

    // 【作用】执行投票结果：加时票通过则重置倒计时 30 秒回 FIGHTING，未过则判平局结束对局；
    //        踢人票通过则恢复被踢者原点/背包后断开其连接，若踢空一队则直接判负。
    //        【新增】入口处先广播投票 HUD END（附结果，客户端滑出面板）——三个投票类型共用，
    //        含 BOMB_OT 提前 return 的分支，保证所有结算点（提前结算/超时兜底）都会发 END
    private void executeVoteResult(VoteSession vote, MatchSession session, boolean passed) {
        // 【作用】投票 HUD 结束广播（在结果执行前发送，保证被踢目标断连前也能收到面板滑出）
        broadcastVoteHud(session, vote, VoteHudEvent.END, null, null, passed);
        String resultMessage;

        if (vote.type == VoteType.BOMB_OT) {
            // 爆破加时继续投票：通过/拒绝均由 BombRoundManager 回调处理（含消息广播与回合推进）
            BombRoundManager.getInstance().onOvertimeVoteResult(session, passed);
            return;
        }

        if (vote.type == VoteType.PAUSE) {
            // 暂停投票：通过 → 按阶段路由生效（PauseManager.applyPauseVoteResult 内播报）；
            //           失败 → 仅向发起队播报（次数已在发起时消耗，不退还）
            if (passed) {
                PauseManager.getInstance().applyPauseVoteResult(session);
            } else {
                Set<UUID> teamMembers = session.getPlayerTeam(vote.target) == 1
                        ? session.getRedPlayers() : session.getBluePlayers();
                broadcastVoteMessageToTeam(session, teamMembers, LangUtil.trs("cssf.msg.pause.vote_failed"));
            }
            Cssf.LOGGER.info("[CSSF - VoteManager] Pause vote {} for match {}",
                    passed ? "passed" : "failed", session.getSessionId());
            return;
        }

        if (vote.type == VoteType.OVERTIME) {
            if (passed) {
                session.setRemainingSeconds(30);
                session.setPhase(MatchSession.GamePhase.FIGHTING);
                resultMessage = LangUtil.trs("cssf.msg.vote.overtime_pass");
                Cssf.LOGGER.info("[CSSF - VoteManager] Overtime passed for match {}", session.getSessionId());
            } else {
                resultMessage = LangUtil.trs("cssf.msg.vote.overtime_fail_msg");
                MatchManager.getInstance().endMatch(session, LangUtil.trs("cssf.msg.vote.overtime_fail_end"), 0);
                Cssf.LOGGER.info("[CSSF - VoteManager] Overtime failed for match {}", session.getSessionId());
            }
            broadcastVoteMessage(session, resultMessage);

        } else if (vote.type == VoteType.KICK) {
            if (passed) {
                UUID targetUuid = vote.target;
                ServerWorld world = getWorld();
                if (world != null) {
                    ServerPlayerEntity target = world.getServer().getPlayerManager().getPlayer(targetUuid);
                    if (target != null) {
                        // 注意：不再设置冷却（冷却已在发起时设置）
                        // 先恢复原点/背包/游戏模式再断开，防止重连后滞留冒险模式或错位
                        MatchManager.getInstance().restoreKickedPlayer(targetUuid);
                        target.networkHandler.disconnect(LangUtil.tr("cssf.msg.vote.kicked_disconnect"));
                        session.getRedPlayers().remove(targetUuid);
                        session.getBluePlayers().remove(targetUuid);
                        MatchManager.getInstance().removePlayerFromSession(targetUuid);
                        resultMessage = LangUtil.trs("cssf.msg.vote.kicked_broadcast", target.getName().getString());

                        // 检查队伍是否为空，若空则判负（爆破图按攻防身份 T/CT 称呼，死亡竞赛图用红/蓝队）
                        if (session.getRedPlayers().isEmpty()) {
                            MatchManager.getInstance().endMatch(session,
                                    LangUtil.trs("cssf.msg.vote.team_wiped_red",
                                            session.teamDisplayName(1), session.teamDisplayName(2)), 2);
                        } else if (session.getBluePlayers().isEmpty()) {
                            MatchManager.getInstance().endMatch(session,
                                    LangUtil.trs("cssf.msg.vote.team_wiped_blue",
                                            session.teamDisplayName(2), session.teamDisplayName(1)), 1);
                        }
                    } else {
                        resultMessage = LangUtil.trs("cssf.msg.vote.target_offline");
                    }
                } else {
                    resultMessage = LangUtil.trs("cssf.msg.vote.world_unavailable");
                }
            } else {
                // 投票未通过，不执行踢出
                resultMessage = LangUtil.trs("cssf.msg.vote.kick_failed",
                        vote.target != null ? vote.target.toString() : "");
                Cssf.LOGGER.info("[CSSF - VoteManager] Kick vote failed");
            }
            broadcastVoteMessage(session, resultMessage);
        }
    }

    /**
     * 【作用】每秒推进所有投票倒计时：到时仍未通过的按"未通过"执行并移除；
     *         对局已结束的投票直接清理（不执行结果、不发消息）。
     * 【被谁使用】MatchScheduler（服务器每秒 tick 中调用）。仅服务端。
     */
    public void tick(MinecraftServer server) {
        for (Map.Entry<String, VoteSession> entry : new HashMap<>(activeVotes).entrySet()) {
            VoteSession vote = entry.getValue();
            vote.remainingSeconds--;

            if (vote.remainingSeconds <= 0) {
                MatchSession session = MatchManager.getInstance().getSession(vote.sessionId);
                // 对局已结束时直接清理投票，不执行结果、不发消息
                if (session != null && session.getPhase() != MatchSession.GamePhase.ENDED) {
                    executeVoteResult(vote, session, false);
                }
                activeVotes.remove(entry.getKey());
                Cssf.LOGGER.debug("[CSSF - VoteManager] Vote timed out for session {}", entry.getKey());
            }
        }
    }

    // ==================== 辅助方法 ====================

    // 【作用】向对局全员广播投票消息（走 MatchStatusPayload，客户端统一展示避免重复）
    private void broadcastVoteMessage(MatchSession session, String message) {
        broadcastVoteMessageToTeam(session, session.getAllPlayers(), message);
    }

    // 【作用】向指定玩家集合的在线成员广播投票消息（暂停投票等队伍内部投票用，范围限 receivers）
    private void broadcastVoteMessageToTeam(MatchSession session, Set<UUID> receivers, String message) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        for (UUID uuid : receivers) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                // 仅通过 payload 发送，客户端收到后统一展示，避免消息显示两遍
                NetworkHandler.sendMatchStatus(player, new MatchStatusPayload(
                        MatchStatusPayload.StatusType.VOTE_STARTED,
                        message,
                        session.getRedKills(),
                        session.getBlueKills()
                ));
            }
        }
    }

    // ==================== 投票 HUD 广播（S2C VoteHudPayload，CS2 风格左侧滑入面板） ====================

    /** 【作用】向对局全员定向广播本对局投票 HUD 包；START 时记录标题与发起者供 UPDATE/END 复用。 */
    private void broadcastVoteHud(MatchSession session, VoteSession vote, VoteHudEvent event,
                                  String title, String initiator) {
        broadcastVoteHud(session, vote, event, title, initiator, false);
    }

    /**
     * 【作用】向对局全员定向广播本对局投票 HUD 包（带结果，END 事件用）。
     *         myVote 按玩家从 choices 映射定向解析（-1 未投 / 0 反对 / 1 同意）。
     * 【被谁使用】startOvertimeVote/startBombContinueVote/startKickVote（START）、
     *           handleVote（UPDATE）、executeVoteResult（END）。仅服务端。
     */
    private void broadcastVoteHud(MatchSession session, VoteSession vote, VoteHudEvent event,
                                  String title, String initiator, boolean passed) {
        broadcastVoteHud(session, vote, event, title, initiator, passed, session.getAllPlayers());
    }

    /**
     * 【作用】向指定玩家集合定向广播本对局投票 HUD 包（队伍内部投票用，范围限 receivers）。
     * 【被谁使用】startPauseVote（START）、handlePauseVote（UPDATE）、executeVoteResult（暂停 END）。
     *           仅服务端。
     */
    private void broadcastVoteHud(MatchSession session, VoteSession vote, VoteHudEvent event,
                                  String title, String initiator, boolean passed, Set<UUID> receivers) {
        if (title != null) vote.hudTitle = title;
        if (initiator != null) vote.hudInitiator = initiator;
        VoteHudPayload template = new VoteHudPayload(
                event,
                vote.voteId,
                vote.hudTitle == null ? LangUtil.trs("cssf.msg.vote.hud_default_title") : vote.hudTitle,
                vote.hudInitiator == null ? "" : vote.hudInitiator,
                vote.yesVotes,
                vote.noVotes,
                event == VoteHudEvent.END ? 0 : Math.max(0, vote.remainingSeconds),
                -1,
                passed);
        NetworkHandler.sendVoteHudTo(receivers,
                uuid -> {
                    Boolean choice = vote.choices.get(uuid);
                    return choice == null ? -1 : (choice ? 1 : 0);
                },
                template);
    }

    // 【作用】统计玩家集合中当前在线的人数（投票门槛按在线人数计算）
    private int countOnlinePlayers(Set<UUID> uuids) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return 0;
        int count = 0;
        for (UUID uuid : uuids) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                count++;
            }
        }
        return count;
    }

    // 【作用】统计集合中在线且尚未投票的玩家数（投票提前判负的剩余票源计算）：
    //        已投票后离线的玩家不再占用剩余名额
    private int countOnlinePlayersNotVoted(Set<UUID> uuids, Set<UUID> voters) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return 0;
        int count = 0;
        for (UUID uuid : uuids) {
            if (voters.contains(uuid)) continue;
            if (server.getPlayerManager().getPlayer(uuid) != null) {
                count++;
            }
        }
        return count;
    }

    // 【作用】获取主世界引用（仅用于按 UUID 查找在线玩家，与对局所在维度无关）
    private ServerWorld getWorld() {
        MinecraftServer server = Cssf.getServer();
        if (server != null) {
            return server.getWorld(ServerWorld.OVERWORLD);
        }
        return null;
    }

    // 查询某对局是否有进行中的投票（MatchManager 结束对局前检查用）
    public boolean hasActiveVote(String sessionId) {
        return activeVotes.containsKey(sessionId);
    }

    /**
     * 【作用】查询指定对局当前投票的状态快照（类型/目标/票数/剩余秒数）；无对局或无投票返回空状态。
     * 【被谁使用】VoteApi 外部 API 入口（供外部集成方只读查询）。
     */
    @Override
    public VoteStatus getVoteStatus(UUID matchId) {
        MatchSession session = resolveSession(matchId);
        if (session == null) {
            return new VoteStatus(null, null, 0, 0, 0, 0);
        }
        VoteSession vote = activeVotes.get(session.getSessionId());
        if (vote == null) {
            return new VoteStatus(null, null, 0, 0, 0, 0);
        }
        return new VoteStatus(
                switch (vote.type) {
                    case OVERTIME -> VoteApi.VoteType.OVERTIME;
                    case KICK -> VoteApi.VoteType.KICK;
                    case PAUSE -> VoteApi.VoteType.PAUSE;
                    default -> null; // BOMB_OT 为内部投票，不对外映射
                },
                vote.target,
                vote.yesVotes,
                vote.noVotes,
                vote.requiredYes,
                vote.remainingSeconds
        );
    }

    /**
     * 解析对局：matchId 既可以是完整的对局 session UUID（session UUID 本身即 UUID），
     * 也可以是对局内任意玩家的 UUID，便于外部集成方调用（玩家 UUID 总是可得的）。
     */
    private MatchSession resolveSession(UUID matchId) {
        if (matchId == null) return null;
        MatchSession session = MatchManager.getInstance().getSession(matchId.toString());
        if (session != null) return session;
        return MatchManager.getInstance().getPlayerSession(matchId);
    }

    // ==================== 内部类 ====================

    /** 投票类型：加时赛 / 踢人 / 爆破加时继续 / 暂停（暂停投票为队伍内部投票，仅发起队成员可投） */
    public enum VoteType {
        OVERTIME,
        KICK,
        BOMB_OT,
        PAUSE
    }

    /**
     * 【作用】单次投票的会话数据：类型、所属对局、踢人目标、票数门槛、当前票数、剩余秒数与已投玩家集合。
     *         另含投票 HUD 数据：voteId（全局唯一，客户端区分面板）、HUD 标题/发起者（START 时记录）、
     *         choices（各玩家已投票态，HUD myVote 定向下发用）。
     * 【被谁使用】VoteManager 内部（发起/计票/超时逻辑的数据载体）。仅服务端。
     */
    public static class VoteSession {
        // 投票 HUD 面板唯一 id（服务端自增序号，客户端按此区分/更新/移除面板）
        private static final AtomicInteger HUD_ID_SEQ = new AtomicInteger(0);
        public final VoteType type;
        public final String sessionId;
        /** 投票 HUD 面板 id（全局唯一） */
        public final String voteId;
        public final UUID target;
        public final int requiredYes;
        public int yesVotes;
        public int noVotes;
        public int remainingSeconds;
        public final Set<UUID> voters;
        /** 各玩家已投票态（uuid → true=同意 / false=反对），HUD myVote 定向下发用 */
        public final Map<UUID, Boolean> choices = new HashMap<>();
        /** 投票 HUD 面板标题（START 时记录，UPDATE/END 复用） */
        public String hudTitle;
        /** 投票 HUD 面板发起者名（START 时记录，UPDATE/END 复用） */
        public String hudInitiator;

        public VoteSession(VoteType type, String sessionId, UUID target, int requiredYes, int duration) {
            this.type = type;
            this.sessionId = sessionId;
            this.voteId = sessionId + ":" + HUD_ID_SEQ.incrementAndGet();
            this.target = target;
            this.requiredYes = requiredYes;
            this.yesVotes = 0;
            this.noVotes = 0;
            this.remainingSeconds = duration;
            this.voters = new HashSet<>();
        }
    }
}
