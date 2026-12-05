package cn.woshiikun_1145.mcmod.choco.cssf.match;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchStatusPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 【作用】对局暂停状态机：统一承载暂停投票（/cssf vote pause 通过后）、管理员强制暂停
 *         （/cssf match pause，不限时）与准备期间断线自动暂停三种来源的暂停状态，
 *         负责进入/恢复/每秒推进（投票暂停 90 秒倒计时；断线暂停持续清算重连超时）。
 *         暂停期间对局推进由 MatchManager.tick 冻结（不推进回合/倒计时/名牌投票等），
 *         仅本类推进暂停自身状态；恢复时把重连宽限截止整体延后暂停时长（宽限期不被暂停吃掉）。
 * 【被谁使用】VoteManager（暂停投票通过后 applyPauseVoteResult）、ModCommands（match pause/resume 命令）、
 *           MatchManager（tick 暂停分支 tickPaused、死斗准备期断线 applyPause）、
 *           BombRoundManager（爆破断线 applyPause、重连 resume、startRound 的 pausePending 生效）、
 *           EventListener（死斗重连 resume）。仅服务端。
 */
public class PauseManager {
    /** 投票暂停时长（秒）：固定 90 秒自动恢复，期间不可提前结束 */
    public static final int PAUSE_DURATION_SECONDS = 90;
    /** 每支队伍每场比赛可发起暂停投票的次数上限（发起即消耗，失败不退还） */
    public static final int MAX_PAUSES_PER_TEAM = 3;

    // 单例实例（getInstance 懒加载）
    private static PauseManager instance;

    private PauseManager() {
    }

    // 单例入口（懒加载）
    public static PauseManager getInstance() {
        if (instance == null) {
            instance = new PauseManager();
        }
        return instance;
    }

    // ==================== 进入暂停 ====================

    /**
     * 【作用】进入暂停：写入原因/剩余秒数/发起时刻/触发队，清挂起标记；已暂停或对局已结束时忽略。
     *         播报仅覆盖投票暂停与管理员强制暂停（断线暂停的"等待重连"播报由断线处理方负责，避免重复）。
     * 【被谁使用】applyPauseVoteResult（投票通过）、ModCommands（管理员 match pause）、
     *           MatchManager/BombRoundManager（准备期断线整队离线）、BombRoundManager.startRound（挂起标记生效）。仅服务端。
     * 参数：session 对局会话；reason 暂停原因；remainingSeconds 剩余秒数（-1=不限时）；team 触发队（断线暂停用，其他为 0）
     * 返回值：无
     */
    public void applyPause(MatchSession session, MatchSession.PauseReason reason, int remainingSeconds, int team) {
        if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED) return;
        if (session.isPaused()) return;
        session.setPauseReason(reason);
        session.setPauseRemainingSeconds(remainingSeconds);
        session.setPauseStartMillis(System.currentTimeMillis());
        session.setPauseTeam(team);
        session.setPausePending(false);
        switch (reason) {
            case VOTE -> broadcastPauseMessage(session, LangUtil.trs("cssf.msg.pause.started_vote", PAUSE_DURATION_SECONDS));
            case FORCE -> broadcastPauseMessage(session, LangUtil.trs("cssf.msg.pause.started_force"));
            default -> {
                // DISCONNECT：等待重连的播报由断线处理方负责（文案含离线玩家与队伍信息）
            }
        }
        Cssf.LOGGER.info("[CSSF - PauseManager] Match {} paused (reason={}, remaining={}s, team={})",
                session.getSessionId(), reason, remainingSeconds, team);
    }

    /**
     * 【作用】暂停投票通过后的生效入口（按阶段路由）：
     *         阶段 1（准备时间）→ 立即暂停；阶段 2/3 → 爆破对局挂起标记（下一回合冻结阶段开始时暂停），
     *         死斗等无回合结构的模式立即暂停。
     * 【被谁使用】VoteManager.executeVoteResult（暂停投票通过分支）。仅服务端。
     * 参数：session 对局会话
     * 返回值：无
     */
    public void applyPauseVoteResult(MatchSession session) {
        if (session == null) return;
        int stage = session.getStage();
        if (stage == 1) {
            applyPause(session, MatchSession.PauseReason.VOTE, PAUSE_DURATION_SECONDS, 0);
            return;
        }
        if (session.isBombMode()) {
            // 爆破阶段 2/3：本回合/间隙正常打完，下一回合冻结阶段开始时自动暂停
            session.setPausePending(true);
            broadcastPauseMessage(session, LangUtil.trs("cssf.msg.pause.pending_next_round"));
        } else {
            // 死斗等无回合结构：立即暂停
            applyPause(session, MatchSession.PauseReason.VOTE, PAUSE_DURATION_SECONDS, 0);
        }
    }

    // ==================== 恢复 ====================

    /**
     * 【作用】恢复对局：把重连宽限截止整体延后暂停时长（宽限期不被暂停吃掉），清空暂停状态并播报。
     *         未暂停时忽略（幂等）。
     * 【被谁使用】tickPaused（倒计时归零）、BombRoundManager.onRejoin（整队重连恢复）、
     *           ModCommands（管理员 match resume）、EventListener（死斗断线暂停中重连）。仅服务端。
     * 参数：session 对局会话
     * 返回值：无
     */
    public void resume(MatchSession session) {
        if (session == null || !session.isPaused()) return;
        long elapsed = System.currentTimeMillis() - session.getPauseStartMillis();
        if (elapsed > 0) {
            for (Map.Entry<UUID, Long> entry : session.getReconnectDeadlines().entrySet()) {
                entry.setValue(entry.getValue() + elapsed);
            }
        }
        session.setPauseReason(MatchSession.PauseReason.NONE);
        session.setPauseRemainingSeconds(0);
        session.setPauseTeam(0);
        broadcastPauseMessage(session, LangUtil.trs("cssf.msg.pause.resumed"));
        Cssf.LOGGER.info("[CSSF - PauseManager] Match {} resumed after {}ms",
                session.getSessionId(), elapsed);
    }

    // ==================== 每秒推进 ====================

    /**
     * 【作用】暂停中每秒推进（MatchManager.tick 对暂停会话的唯一推进入口，对局其余逻辑全部冻结）：
     *         投票暂停推进 90 秒倒计时（归零恢复）；断线暂停持续清算重连超时（触发队超时判负、
     *         其他队成员超时减员）；管理员强制暂停（不限时）无操作。
     * 【被谁使用】MatchManager#tick（暂停会话分支，每秒一次）。仅服务端。
     * 参数：session 对局会话
     * 返回值：无
     */
    public void tickPaused(MatchSession session) {
        if (!session.isPauseUnlimited()) {
            int remaining = session.getPauseRemainingSeconds() - 1;
            session.setPauseRemainingSeconds(remaining);
            if (remaining <= 0) {
                resume(session);
                return;
            }
        }
        if (session.getPauseReason() == MatchSession.PauseReason.DISCONNECT) {
            tickDisconnectTimeout(session);
        }
    }

    /**
     * 【作用】断线暂停的重连超时清算（3 分钟宽限，与既有爆破宽限同源）：
     *         触发暂停的队伍超时未重连 → 结束对局并判负给该队；其他队伍成员超时 → 移出对局减员
     *         （减员后整队为空则判负给对方）。
     * 【被谁使用】tickPaused（暂停原因=DISCONNECT 时每秒调用）。仅服务端。
     * 参数：session 对局会话
     * 返回值：无
     */
    private void tickDisconnectTimeout(MatchSession session) {
        if (session.getReconnectDeadlines().isEmpty()) return;
        long now = System.currentTimeMillis();
        List<UUID> timedOut = new ArrayList<>();
        for (Map.Entry<UUID, Long> entry : session.getReconnectDeadlines().entrySet()) {
            if (now >= entry.getValue()) timedOut.add(entry.getKey());
        }
        if (timedOut.isEmpty()) return;

        for (UUID uuid : timedOut) {
            int team = session.getPlayerTeam(uuid);
            if (team == session.getPauseTeam()) {
                // 触发暂停的队超时未重连：比赛结束判负给该队（沿用爆破等待重连超时的判负文案）
                session.setWaitingReconnect(false);
                MatchManager.getInstance().endMatch(session,
                        LangUtil.trs("cssf.msg.round.team_timeout_lose", session.teamDisplayName(team)),
                        session.getOppositeTeam(team));
                return;
            }
            // 其他队成员在暂停期间断线且超时：移出对局减员继续
            session.getReconnectDeadlines().remove(uuid);
            session.getRedPlayers().remove(uuid);
            session.getBluePlayers().remove(uuid);
            MatchManager.getInstance().removePlayerFromSession(uuid);
            broadcastPauseMessage(session, LangUtil.trs("cssf.msg.round.player_timeout_removed",
                    session.getPlayerNameOrDefault(uuid)));
            if (session.getRedPlayers().isEmpty()) {
                MatchManager.getInstance().endMatch(session,
                        LangUtil.trs("cssf.msg.round.no_online_players_end"), session.getOppositeTeam(1));
                return;
            }
            if (session.getBluePlayers().isEmpty()) {
                MatchManager.getInstance().endMatch(session,
                        LangUtil.trs("cssf.msg.round.no_online_players_end"), session.getOppositeTeam(2));
                return;
            }
        }
    }

    // ==================== 播报 ====================

    /**
     * 【作用】向对局全体在线玩家广播暂停状态消息（走 MatchStatusPayload，复用 MatchManager 广播入口）。
     * 【被谁使用】applyPause / resume / applyPauseVoteResult / tickDisconnectTimeout（内部）。仅服务端。
     * 参数：session 对局会话；message 最终中文文本
     * 返回值：无
     */
    private void broadcastPauseMessage(MatchSession session, String message) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                NetworkHandler.sendMatchStatus(player, new MatchStatusPayload(
                        MatchStatusPayload.StatusType.VOTE_RESULT,
                        message,
                        session.getRedKills(),
                        session.getBlueKills()
                ));
            }
        }
    }
}
