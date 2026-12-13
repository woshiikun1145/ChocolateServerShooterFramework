package cn.woshiikun_1145.mcmod.choco.cssf.bomb;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.item.ModItems;
import cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager.BoundaryChecker;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchStatusPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.MatchSoundTimings;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchScheduler;
import cn.woshiikun_1145.mcmod.choco.cssf.match.PauseManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.QueueManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.VoteManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.EconomyManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.MvpMusicManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.ClientStatusC2SPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 【作用】爆破模式回合状态机（仅 gameType=BOMB 的地图对局）：多回合赛制（休闲先到 8 分；
 *         竞技 MR12——先到 13 胜、12:12 进加时 BO6 先到 4 胜、3:3 投票决定继续或平局）、
 *         攻防转换（竞技第 13 回合、加时第 4 回合）、回合重置（复活/传送/装备/冻结）、
 *         回合胜负判定（全歼/C4 爆炸/拆除/超时，含"安放后全歼 T 不结束回合"的 CS 规则）、
 *         旁观者死亡处理与 3 分钟重连宽限（整队离线挂起等待、回合结束清算超时者）。
 *         C4 实体/安放拆除交互（阶段③）与爆炸伤害计算（阶段④）挂接在本类的炸弹状态字段上。
 * 【被谁使用】MatchManager（startMatch 爆破分支、tick 爆破分支、handleRespawn/onPlayerDisconnect
 *           委托、endMatch 清理）、EventListener（死亡/断线/重连事件）、VoteManager（加时继续投票）。
 *           仅服务端。
 */
public class BombRoundManager {

    private static BombRoundManager instance;

    // 回合结束后的间歇秒数（展示回合结果与经济结算后开下一回合或结算整场）
    // （回合间歇时长已改为每图可配：MapConfig.BombSettings.roundIntermissionSeconds，默认 5 秒）
    /** 重连宽限时长（毫秒）：3 分钟 */
    public static final long RECONNECT_GRACE_MILLIS = 3 * 60 * 1000L;

    private BombRoundManager() {}

    public static BombRoundManager getInstance() {
        if (instance == null) {
            instance = new BombRoundManager();
        }
        return instance;
    }

    /** 已定整场胜负、待间歇结束结算的对局：sessionId → 胜方队伍（0=平局） */
    private final Map<String, Integer> pendingSeriesWinner = new ConcurrentHashMap<>();

    /**
     * C4 引信已点燃（倒计时归零，c4_detonation 引信音播放中，MatchSoundTimings.DETONATION_LEAD_MILLIS
     * 毫秒后真正爆炸）的对局：
     * 引信音期间不可拆除（拆除进度直接取消），任意 endRound（全歼等）即取消起爆，
     * 延迟任务执行时以本表判定是否仍需爆炸。
     */
    private final Set<String> pendingDetonation = ConcurrentHashMap.newKeySet();

    // ==================== 对局入口 ====================

    /**
     * 【作用】爆破对局入口：初始化回合状态并开启第 1 回合（由 MatchManager.startMatch 爆破分支调用，
     *         替代死亡竞赛图的 prepareMatch 全员初始化）。
     * 【被谁使用】MatchManager#startMatch（地图 gameType=BOMB 时）。仅服务端。
     */
    public void startFirstRound(MatchSession session, MapConfig config) {
        session.setBombMode(true);
        // 攻防初始：【修改】随机决定哪支队伍先当 T——此前固定红队（队伍 1）先 T，而分队时
        //         "人数最多的战队"按人数降序总先进队伍 1，导致最大战队每场都固定先手 T；
        //         竞技在常规赛第 13 回合、加时第 4 回合转换。
        //         玩家通过匹配成功流程表达了 T/CT 偏好时（分队已按偏好预放置 + 红队预指定为 T 方），
        //         跳过随机攻防，尊重玩家选择（半场攻防转换照常轮换）
        if (!session.isTTeamPreAssigned()) {
            session.setTTeam(java.util.concurrent.ThreadLocalRandom.current().nextBoolean() ? 1 : 2);
        }
        session.setRoundNumber(0);
        session.setInOvertime(false);
        session.resetOvertimeWins();
        pendingSeriesWinner.remove(session.getSessionId());
        pendingDetonation.remove(session.getSessionId());
        // 经济初始化：全员发起始金额（CS 标准 $800，全局可配）
        EconomyManager.getInstance().initSession(session);
        startRound(session, config);
    }

    // ==================== 回合开始 ====================

    /**
     * 【作用】开始一个新回合：回合号/加时推进与攻防转换（换边回合全员清空背包回默认装备）
     *         → 全员复活/治疗/回默认装备（存活者保留装备）
     *         → 按当前阵营传送出生点 → 随机指派 C4 携带者（阶段③发物品）→ 进入冻结阶段。
     * 【被谁使用】startFirstRound / proceedAfterIntermission（服务端内部）。
     */
    private void startRound(MatchSession session, MapConfig config) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;

        // ---- 回合计数与攻防转换（先推进计数，再按转换节点翻转阵营）----
        boolean sideSwapped = false;
        session.incrementRoundNumber();
        if (session.isInOvertime()) {
            session.setOvertimeRoundInSet(session.getOvertimeRoundInSet() + 1);
            // 加时赛第 4 回合攻防转换
            if (session.getOvertimeRoundInSet() == 4) {
                session.setTTeam(session.getOppositeTeam(session.getTTeam()));
                sideSwapped = true;
                broadcastBomb(session, LangUtil.trs("cssf.msg.round.side_switch"));
            }
        } else if (session.isCompetitive() && session.getRoundNumber() == 13) {
            // 常规赛第 13 回合（上半场 12 回合打完）攻防转换：阵营翻转 + 经济重置（CS 规则）
            session.setTTeam(session.getOppositeTeam(session.getTTeam()));
            EconomyManager.getInstance().resetForPhaseChange(session);
            sideSwapped = true;
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.side_switch_r13"));
        }

        // ---- 回合状态重置（清空死亡名单/死亡位置/C4/拆弹状态）----
        // 上一回合的死亡名单先取出来，用于"阵亡玩家回默认装备、存活者保留装备"的判定；
        // 第 1 回合全员按阵亡处理：不论休闲/竞技都清空进服背包并发放本图默认装备
        // （进服真实背包已在 MatchManager.startMatch 存快照，整场结束恢复）；
        // 换边回合（常规赛第 13 回合/加时第 4 回合）同样全员按阵亡处理：清空背包 + 回默认装备
        boolean firstRound = session.getRoundNumber() == 1;
        Set<UUID> previousDead = new HashSet<>(session.getDeadThisRound());
        session.resetRoundState();
        session.setRedKills(0);
        session.setBlueKills(0);

        // 清理上一回合遗留的 C4 实体（按 matchId 过滤，不影响其他对局）
        BombInteractionManager.getInstance().discardBombs(server, session);

        // ---- 全员回合初始化：复活阵亡者 → 治疗 → 装备 → 传送 ----
        ServerWorld world = QueueManager.getWorld();
        if (world == null) return;

        // 清理上一回合遗留的 C4 物品掉落物（携带者死亡掉落未被拾取的，防跨回合残留捡到旧炸弹）
        // 与 C4 掉落实体（cssf:item_c4，C4 每回合重新指派，掉落实体随回合重置清理）
        for (Entity entity : world.iterateEntities()) {
            if (entity instanceof ItemEntity item && item.getStack().isOf(ModItems.C4)) {
                entity.discard();
            }
        }
        discardDroppedC4(server, session);

        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player == null) continue;

            // 换边回合全员视为"阵亡"：清空背包并回本图默认装备（CS 半场规则：攻防转换后装备不保留）
            boolean wasDead = firstRound || sideSwapped || previousDead.contains(uuid);
            if (wasDead && player.isDead()) {
                // 服务端主动复活：走原版 onClientStatus(PERFORM_RESPAWN) 路径（同步触发
                // AFTER_RESPAWN → handleBombRespawn）
                player.networkHandler.onClientStatus(new ClientStatusC2SPacket(ClientStatusC2SPacket.Mode.PERFORM_RESPAWN));
                // 【作用】原版重生会用新实体替换旧实体（PlayerManager.playerMap 同步更新），
                //         必须重新取一次：doImmediateRespawn=false 时玩家会停留在死亡界面直到本回合
                //         开始才被动复活，此时旧实体已被丢弃，继续对旧实体治疗/传送/切冒险模式全部无效，
                //         新实体会保留 AFTER_RESPAWN 在当前阶段（间歇仍属 FIGHTING）里设置的旁观者模式
                player = server.getPlayerManager().getPlayer(uuid);
            }
            if (player == null || player.isDead()) continue; // 复活失败（异常兜底）：跳过本回合

            // 治疗 + 装备 + 拆弹装备 tag（统一入口 applyRoundInit，与补位玩家同口径）：
            // 上一回合死亡（或新加入/换边）的玩家清空背包发本图默认装备，存活者保留当前装备；
            // 休闲 CT 每回合自动获得拆弹装备，竞技阵亡 CT 清除（存活保留）
            applyRoundInit(session, player, config, wasDead);

            // 按当前阵营传送出生点（爆破图约定：redSpawns=T 出生点，blueSpawns=CT 出生点）
            BlockPos spawn = session.isTTeam(session.getPlayerTeam(uuid))
                    ? config.getRandomRedSpawn() : config.getRandomBlueSpawn();
            player.teleport(world, spawn.getX() + 0.5, spawn.getY() + 1, spawn.getZ() + 0.5,
                    player.getYaw(), player.getPitch());
            player.changeGameMode(GameMode.ADVENTURE);
        }

        // ---- C4 携带者：随机一名在线 T，发放 cssf:c4 物品（手持长按右键安放）----
        List<UUID> onlineT = new ArrayList<>();
        for (UUID uuid : teamMembers(session, session.getTTeam())) {
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
            if (p != null && !p.isDead()) onlineT.add(uuid);
        }
        if (!onlineT.isEmpty()) {
            UUID carrier = onlineT.get(ThreadLocalRandom.current().nextInt(onlineT.size()));
            session.setBombCarrier(carrier);
            // 存活 T 背包可能残留上一回合未安放的 C4：先全员清空再发新（CS 规则：每回合重新指派）
            for (UUID uuid : onlineT) {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
                if (p != null) removeC4Items(p);
            }
            ServerPlayerEntity carrierPlayer = server.getPlayerManager().getPlayer(carrier);
            if (carrierPlayer != null) {
                carrierPlayer.getInventory().offerOrDrop(new ItemStack(ModItems.C4));
                carrierPlayer.sendMessage(LangUtil.tr("cssf.msg.round.picked_bomb"), false);
            }
        }

        // ---- 进入冻结阶段 ----
        session.setRemainingSeconds(config.getBombSettings().getRoundTimeSeconds());
        session.setPhase(MatchSession.GamePhase.PREPARING);
        session.setPrepCounter(Math.max(1, config.getPrepareTime()));

        // 【作用】挂起的暂停标记生效：暂停投票在阶段 2/3 通过时挂起，本回合打完后在
        //        新回合冻结阶段开始时进入 90 秒暂停（阶段 1 通过的投票已在通过瞬间暂停）
        if (session.isPausePending()) {
            PauseManager.getInstance().applyPause(session, MatchSession.PauseReason.VOTE,
                    PauseManager.PAUSE_DURATION_SECONDS, 0);
        }

        // 【作用】回合开始播报：爆破模式统一使用攻防身份 T/CT，不与红/蓝队名混用
        String tName = teamDisplayName(session, session.getTTeam());
        String ctName = teamDisplayName(session, session.getOppositeTeam(session.getTTeam()));
        broadcastBomb(session, LangUtil.trs("cssf.msg.round.round_start",
                session.getRoundNumber(), tName, ctName));
    }

    /**
     * 【作用】爆破图玩家回合级初始化统一入口（回合初始化与补位共用，保证两处装备口径一致）：
     *         满血 + 熄灭 + 清状态效果；treatAsDead=true 时清空背包并按本图默认装备重发
     *         （首回合/阵亡/换边/补位新加入玩家），false 时保留当前装备（存活者）；
     *         拆弹装备 tag（cssf_defuse_kit，非物品）按阵营与模式维护——休闲 CT 每次调用
     *         自动获得（用户规格），竞技 CT 仅 treatAsDead 时清除（存活 CT 保留，需商店购买）。
     * 【被谁使用】BombRoundManager#startRound（每回合全员）、
     *           MatchManager#setupPlayer（爆破图补位玩家进局初始化）。仅服务端。
     * 参数：session 所属对局；player 目标在线玩家（已复活/存活）；config 地图配置；
     *      treatAsDead 是否按阵亡待遇重发装备
     * 返回值：无
     */
    public static void applyRoundInit(MatchSession session, ServerPlayerEntity player,
                                      MapConfig config, boolean treatAsDead) {
        // 治疗：所有玩家满血开局（存活者装备保留，阵亡/新加入者装备在下方重发）
        player.setHealth(player.getMaxHealth());
        player.extinguish();
        player.clearStatusEffects();

        // 装备：阵亡/新加入/换边的玩家清空背包发本图默认装备；存活者保留当前装备
        if (treatAsDead) {
            player.getInventory().clear();
            player.getInventory().armor.clear();
            player.getInventory().offHand.clear();
            InventoryManager.getInstance().giveDefaultGear(player, config);
        }

        // 拆弹装备持有（CT 专属，tag = cssf_defuse_kit，非物品）：
        // 休闲每回合自动打给所有 CT；竞技阵亡清除、存活保留（tag 一直在身上）
        boolean isCT = !session.isTTeam(session.getPlayerTeam(player.getUuid()));
        if (isCT) {
            if (!session.isCompetitive()) {
                // 休闲爆破：每个 CT 不管要不要都自动获得拆弹装备（用户规格）
                player.removeCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
                player.addCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
            } else if (treatAsDead) {
                // 竞技爆破：阵亡/新加入 CT 拆弹装备丢失（需商店重新购买）
                player.removeCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
            }
            // 竞技存活 CT：tag 保留
        } else {
            // T 方（含换边后的原 CT）：持有必然失效
            player.removeCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
        }
    }

    /** 清空玩家背包主背包与副手中的 C4 物品（回合开始重新指派前清理，防存活 T 残留多枚）。 */
    private void removeC4Items(ServerPlayerEntity player) {
        for (int i = 0; i < player.getInventory().main.size(); i++) {
            if (player.getInventory().main.get(i).isOf(ModItems.C4)) {
                player.getInventory().main.set(i, ItemStack.EMPTY);
            }
        }
        for (int i = 0; i < player.getInventory().offHand.size(); i++) {
            if (player.getInventory().offHand.get(i).isOf(ModItems.C4)) {
                player.getInventory().offHand.set(i, ItemStack.EMPTY);
            }
        }
    }

    /**
     * 【作用】C4 携带者死亡掉落：在死亡位置生成 C4 掉落实体（cssf:item_c4，替代原版死亡掉落物——
     *         自定义实体不会被服务器清理规则命中原版 ItemEntity 时误删），随后清空死亡玩家
     *         背包内的全部 C4 物品（原版死亡掉落发生在 AFTER_DEATH 事件之后，清包即不再掉出 C4）
     *         并抑制附近刚掉落的原版 C4 掉落物（兜底事件时序差异，防自定义实体与原版掉落重复）。
     * 【被谁使用】onPlayerDeath（携带者死亡分支）。仅服务端。
     * 参数：session 对局会话；killed 死亡的 C4 携带者
     * 返回值：无
     */
    private void dropC4Entity(MatchSession session, ServerPlayerEntity killed) {
        // 1) 抑制附近刚掉落的原版 C4 掉落物（若原版掉落先于 AFTER_DEATH 事件发生）
        ServerWorld world = QueueManager.getWorld();
        if (world != null) {
            for (Entity entity : world.iterateEntities()) {
                if (entity instanceof ItemEntity item
                        && item.getStack().isOf(ModItems.C4)
                        && item.squaredDistanceTo(killed) < 4.0) {
                    entity.discard();
                }
            }
        }
        // 2) 清空死亡玩家背包内的全部 C4 物品（阻止原版死亡掉落重复掉出）
        removeC4Items(killed);
        // 3) 在死亡位置生成 C4 掉落实体（静态落地，T 方靠近拾取）
        if (world == null) return;
        C4DropEntity drop = new C4DropEntity(ModEntities.C4_DROP, world);
        drop.setPosition(killed.getX(), killed.getY() + 0.5, killed.getZ());
        drop.setMatchId(session.getSessionId());
        world.spawnEntity(drop);
    }

    /**
     * 【作用】清理本局全部 C4 掉落实体（cssf:item_c4）：回合开始（C4 每回合重新随机指派，
     *         上一回合掉落不再有效）与对局结束时调用，按 matchId 过滤防误删其他对局的掉落物。
     * 【被谁使用】startRound / onMatchEnd。仅服务端。
     * 参数：server 服务器实例；session 对局会话
     * 返回值：无
     */
    private void discardDroppedC4(MinecraftServer server, MatchSession session) {
        ServerWorld world = QueueManager.getWorld();
        if (world == null) return;
        String matchId = session.getSessionId();
        for (Entity entity : world.iterateEntities()) {
            if (entity instanceof C4DropEntity drop && matchId.equals(drop.getMatchId())) {
                entity.discard();
            }
        }
    }

    // ==================== 每秒推进 ====================

    /**
     * 【作用】爆破对局每秒推进（MatchManager.tick 爆破分支委托）：
     *         整队离线挂起时不推进；回合间歇倒计时结束后开下一回合或结算整场；
     *         冻结阶段倒计时（施加缓慢/防跳冻结效果）；战斗阶段做回合胜负与计时判定。
     * 【被谁使用】MatchManager#tick（session.isBombMode() 时）。仅服务端。
     */
    public void tick(MatchSession session, MapConfig config) {
        // 回合间歇：本回合已分胜负，倒计时结束后开下一回合或结算整场
        if (session.getRoundEndCounter() > 0) {
            session.setRoundEndCounter(session.getRoundEndCounter() - 1);
            // 【修改】间歇挂起条件收紧为"引信已点燃、爆炸任务尚未执行"：唯一需要等待的场景是
            //        1.5 秒引信窗口内爆炸伤害还没结算——此时推进会让 startRound 先清掉 C4 实体，
            //        随后到达的爆炸任务仍按旧位置对已进入新回合冻结期的玩家结算伤害。
            //        CT 全灭判 T 胜的未爆炸弹不再等待爆炸（用户规格：无人可拆即 T 胜）——
            //        间歇结束直接进下一回合，遗留炸弹由 startRound 清理。
            if (session.getRoundEndCounter() <= 0 && pendingDetonation.contains(session.getSessionId())) {
                session.setRoundEndCounter(1);
                return;
            }
            if (session.getRoundEndCounter() <= 0) {
                proceedAfterIntermission(session, config);
            }
            return;
        }

        switch (session.getPhase()) {
            case PREPARING -> tickPreparing(session, config);
            case FIGHTING -> tickFighting(session, config);
            default -> {}
        }
    }

    /** 冻结阶段每秒：倒计时广播；归零切入战斗。移动冻结由客户端输入限制实现（暂停/准备期统一，见 ClientInputFreezer）。 */
    private void tickPreparing(MatchSession session, MapConfig config) {
        int prep = session.getPrepCounter() - 1;
        session.setPrepCounter(prep);

        if (prep > 0 && prep <= 5) {
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.prep_countdown", session.getRoundNumber(), prep));
        } else if (prep <= 0) {
            session.setPhase(MatchSession.GamePhase.FIGHTING);
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.round_begin"));
        }
    }

    /**
     * 战斗阶段每秒：全歼判定（CS 规则）→ 回合/C4 计时 → 边界检查。
     */
    private void tickFighting(MatchSession session, MapConfig config) {
        // ---- 全歼判定（CS 规则，2026-11-12 修复安放后误判）----
        // 未安放：任一队全灭即对方胜。
        // 已安放：T 方全灭【不】结束回合（C4 已下包，CT 必须拆除或承受爆炸——CS 规则）；
        //         仅 CT 全灭（无人可拆）判 T 胜。此前 checkElimination 在安放后仍生效，
        //         导致 CT 全歼 T 即直接赢下回合，绕过了拆弹环节。
        if (session.getRoundEndCounter() <= 0) {
            if (session.isBombPlanted()) {
                int ctTeam = session.getOppositeTeam(session.getTTeam());
                if (isTeamWiped(session, ctTeam)) {
                    endRound(session, config, session.getTTeam(), LangUtil.trs("cssf.msg.round.reason_bomb_ct_wiped"));
                    return;
                }
            } else {
                int elimWinner = checkElimination(session);
                if (elimWinner != 0) {
                    endRound(session, config, elimWinner, elimWinner == session.getTTeam()
                            ? LangUtil.trs("cssf.msg.round.reason_ct_wiped") : LangUtil.trs("cssf.msg.round.reason_t_wiped"));
                    return;
                }
            }
        }

        // ---- 计时 ----
        if (session.isBombPlanted()) {
            // C4 计时：归零点燃引信（先播 1.5 秒 c4_detonation 引信音，播完才真正爆炸）
            tickBombCountdown(session, config);
            return;
        }
        int remaining = session.getRemainingSeconds() - 1;
        session.setRemainingSeconds(Math.max(0, remaining));
        if (remaining <= 0) {
            // 回合限时内未安放 → CT 胜本回合
            endRound(session, config, session.getOppositeTeam(session.getTTeam()), LangUtil.trs("cssf.msg.round.reason_timeout"));
            return;
        }

        BoundaryChecker.checkBoundaries(session, config);
    }

    /**
     * 【作用】C4 倒计时逐秒推进（战斗阶段与间歇挂起共用，修复"C4 在回合间歇期间正常工作"）：
     *         倒计时归零点燃引信——先向对局全员播 1.5 秒 c4_detonation 引信音，播完才真正爆炸。
     *         引信播放中（pendingDetonation 已登记）本方法空转，防重复点燃。
     * 【被谁使用】tickFighting / tick 间歇挂起分支（服务端内部）。仅服务端。
     */
    private void tickBombCountdown(MatchSession session, MapConfig config) {
        if (pendingDetonation.contains(session.getSessionId())) return;
        int bombTimer = session.getBombTimerSeconds() - 1;
        session.setBombTimerSeconds(Math.max(0, bombTimer));
        if (bombTimer <= 0 && pendingDetonation.add(session.getSessionId())) {
            beginDetonationSequence(session, config);
        }
    }

    /** 全歼判定（仅限未安放阶段调用）：任一队全灭即对方胜；返回 0=未分胜负。 */
    private int checkElimination(MatchSession session) {
        int tTeam = session.getTTeam();
        int ctTeam = session.getOppositeTeam(tTeam);
        if (isTeamWiped(session, ctTeam)) return tTeam;
        if (isTeamWiped(session, tTeam)) return ctTeam;
        return 0;
    }

    /** 队伍是否全灭（所有成员都已标记死亡——含离线宽限期玩家）。
     *  【修复】会话成员但已不在线（server.getPlayerManager().getPlayer(uuid)==null，重连宽限期内
     *  未归）的玩家视为死亡：此前新回合开始后离线成员不再出现在死亡名单（resetRoundState 清空），
     *  全歼判定永远凑不齐，对方全歼全部在线玩家也无法获胜。覆盖所有判定路径
     *  （tick 判定 checkElimination / onPlayerDeath / onDisconnect 均经本方法）。 */
    private boolean isTeamWiped(MatchSession session, int team) {
        MinecraftServer server = Cssf.getServer();
        for (UUID uuid : teamMembers(session, team)) {
            if (session.isDeadThisRound(uuid)) continue;
            // 【修复】会话成员已不在线（宽限期内未重连）：排除出存活计数（视为死亡）
            if (server == null || server.getPlayerManager().getPlayer(uuid) == null) continue;
            return false;
        }
        // 空队伍（极端情况）视为被歼灭，避免回合卡死
        return true;
    }

    // ==================== 回合结束 ====================

    /**
     * 【作用】结束当前回合：判胜计分 → 广播回合结果 → 进入间歇（5 秒后开下一回合或结算整场）。
     * 【被谁使用】tickFighting（全歼/爆炸/超时）、阶段③（拆除成功）。仅服务端。
     */
    public void endRound(MatchSession session, MapConfig config, int winnerTeam, String reason) {
        if (session.getPhase() == MatchSession.GamePhase.ENDED || session.getRoundEndCounter() > 0) return;

        // 【修改】回合被他途结束（唯一路径：CT 全灭判 T 胜）时，已安放的 C4 不再等待爆炸
        //         （用户规格：无人可拆即 T 胜）——间歇结束直接进下一回合，遗留炸弹由 startRound
        //         清理；仅引信已点燃（pendingDetonation）时间歇才挂起，等 1.5 秒窗口内爆炸任务
        //         结算完伤害再推进（防爆炸伤害误伤新回合冻结期玩家），期间爆炸只结算伤害/视觉
        //        （回合胜负已由 CT 全灭判出，见起爆延迟任务内的 roundEndCounter 守卫），不重复 endRound

        // 回合胜负播报音效（占位，仅对局内单播）：
        // T 胜——全歼类立刻播放；C4 爆炸在爆炸音效响起 EXPLOSION_WIN_DELAY_MILLIS 后播放
        // CT 胜——全歼/超时类立刻播放；拆除时待拆除语音播报响起 DEFUSED_WIN_DELAY_MILLIS 后播放（播报本体在 defuseBomb）
        if (winnerTeam == session.getTTeam()) {
            if (reason.contains(LangUtil.trs("cssf.msg.round.reason_c4_exploded"))) {
                cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.scheduleToMatch(
                        session, cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds.T_WIN.value(),
                        1.0f, 1.0f, MatchSoundTimings.EXPLOSION_WIN_DELAY_MILLIS);
            } else {
                cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.playToMatch(
                        session, cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds.T_WIN.value(), 1.0f, 1.0f);
            }
        } else if (winnerTeam != 0) {
            if (reason.contains(LangUtil.trs("cssf.msg.round.reason_defused"))) {
                cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.scheduleToMatch(
                        session, cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds.CT_WIN.value(),
                        1.0f, 1.0f, MatchSoundTimings.DEFUSED_WIN_DELAY_MILLIS);
            } else {
                cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.playToMatch(
                        session, cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds.CT_WIN.value(), 1.0f, 1.0f);
            }
        }

        // 立即进入回合间歇（防重复结算），间歇结束后由 proceedAfterIntermission 开下一回合/结算整场
        // 回合间歇（每图可配 roundIntermissionSeconds，默认 5 秒）
        int intermission = config.getBombSettings().getRoundIntermissionSeconds();
        session.setRoundEndCounter(intermission);

        session.addRoundWin(winnerTeam);
        if (session.isInOvertime()) {
            session.addOtWin(winnerTeam);
        }

        // 【作用】整场胜负判定先行：本回合若决出整场胜者，MVP 播报不在此发（最终回合的 MVP
        //        延迟到整场结算 endMatch 时与获胜横幅同现同消，2026-11-12）；未决出则照常随回合横幅播报
        decideSeriesState(session, config);
        boolean seriesDecided = pendingSeriesWinner.containsKey(session.getSessionId());

        if (winnerTeam != 0) {
            session.setBanner(winnerTeam, LangUtil.trs("cssf.msg.round.banner_win",
                    teamDisplayName(session, winnerTeam)), LangUtil.trs("cssf.msg.round.banner_round_end"),
                    System.currentTimeMillis() + intermission * 1000L);
        }

        // 【作用】回合结果播报：胜方按攻防身份 T/CT 称呼，比分同时标注 T/CT（不混用红/蓝队名）
        String winnerName = teamDisplayName(session, winnerTeam);
        broadcastBomb(session, LangUtil.trs("cssf.msg.round.round_result",
                winnerName, session.getRoundNumber(), reason,
                teamRoundWinsOf(session, session.getTTeam()),
                teamRoundWinsOf(session, session.getOppositeTeam(session.getTTeam())),
                intermission));

        // 回合经济结算：胜方胜利金（爆炸/拆除 3500 档，全歼/超时 3250 档）、败方连败金、
        // T 方存活未下包 0 败金（CS 规则）；休闲模式奖励按倍率缩放
        EconomyManager.WinKind winKind = reason.contains(LangUtil.trs("cssf.msg.round.reason_c4_exploded")) || reason.contains(LangUtil.trs("cssf.msg.round.reason_defused"))
                ? EconomyManager.WinKind.OBJECTIVE : EconomyManager.WinKind.ELIMINATION;
        EconomyManager.getInstance().settleRound(session, winnerTeam, winKind);
        // 订阅制商店推送：回合结算改钱（胜败金/连败金），全员余额刷新
        cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler.sendShopDataToTeam(session);

        // 【MVP 音乐】按本回合胜负方式判定 MVP 并向对局内全员下发（未选择音乐则静默跳过）；
        // 【修改】整场已决出胜负的最终回合也改为回合结束后立即播报（不再延迟到 endMatch）——
        //        显示时长跨过间歇并覆盖整场获胜横幅时段，与获胜信息同现同消
        MvpMusicManager.onBombRoundEnd(session, winnerTeam, reason,
                seriesDecided ? intermission * 1000L + MvpMusicManager.matchBannerMillis()
                              : intermission * 1000L);
    }

    /**
     * 【作用】整场胜负判定（回合结束后调用）：达标记分即记入 pendingSeriesWinner（间歇结束结算）；
     *         竞技 12:12 进加时；加时先到 4 胜；加时 3:3 发起继续投票。
     * 【被谁使用】endRound（服务端内部）。
     */
    private void decideSeriesState(MatchSession session, MapConfig config) {
        int t1 = session.getTeam1RoundWins();
        int t2 = session.getTeam2RoundWins();

        if (!session.isInOvertime()) {
            if (!session.isCompetitive()) {
                // 休闲爆破：先到 8 分获胜
                if (t1 >= 8) { markSeriesWinner(session, 1); return; }
                if (t2 >= 8) { markSeriesWinner(session, 2); return; }
            } else {
                // 竞技 MR12：先到 13 胜；24 回合打完 12:12 进加时
                if (t1 >= 13) { markSeriesWinner(session, 1); return; }
                if (t2 >= 13) { markSeriesWinner(session, 2); return; }
                if (session.getRoundNumber() >= 24) {
                    if (t1 > t2) { markSeriesWinner(session, 1); return; }
                    if (t2 > t1) { markSeriesWinner(session, 2); return; }
                    // 12:12 → 加时赛（BO6：6 回合先到 4 胜，3:3 投票决定继续或平局）
                    session.setInOvertime(true);
                    session.resetOvertimeWins();
                    // 进入加时：经济重置回起始金额（CS 规则）
                    EconomyManager.getInstance().resetForPhaseChange(session);
                    broadcastBomb(session, LangUtil.trs("cssf.msg.round.entering_overtime"));
                }
            }
            session.setRoundPending(true);
        } else {
            // 加时赛：先到 4 胜
            int ot1 = session.getOtTeam1Wins();
            int ot2 = session.getOtTeam2Wins();
            if (ot1 >= 4) { markSeriesWinner(session, 1); return; }
            if (ot2 >= 4) { markSeriesWinner(session, 2); return; }
            if (session.getOvertimeRoundInSet() >= 6) {
                // 3:3 → 全队投票：继续下一场加时或平局结束
                VoteManager.getInstance().startBombContinueVote(session);
                session.setRoundPending(false);
                return;
            }
            session.setRoundPending(true);
        }
    }

    /** 记录"整场已分胜负"（间歇结束结算整场）。 */
    private void markSeriesWinner(MatchSession session, int winnerTeam) {
        pendingSeriesWinner.put(session.getSessionId(), winnerTeam);
        session.setRoundPending(false);
    }

    /** 回合间歇结束：结算整场或开下一回合（加时继续投票进行中时等待投票结果）。 */
    private void proceedAfterIntermission(MatchSession session, MapConfig config) {
        // 先清算断线超时玩家（规格：回合结束后判定 3 分钟超时；减员可能清空队伍）
        tickReconnectDeadlines(session, config);
        if (session.getPhase() == MatchSession.GamePhase.ENDED) return;

        Integer winner = pendingSeriesWinner.remove(session.getSessionId());
        if (winner != null) {
            MapConfig cfg = ConfigManager.getInstance().getMap(session.getMapName());
            String mapName = cfg != null ? cfg.getDisplayName() : session.getMapName();
            if (winner == 0) {
                MatchManager.getInstance().endMatch(session, LangUtil.trs("cssf.msg.round.series_draw", mapName), 0);
            } else {
                MatchManager.getInstance().endMatch(session,
                        LangUtil.trs("cssf.msg.round.series_end", mapName, teamDisplayName(session, winner)), winner);
            }
            return;
        }

        // 加时继续投票进行中：等待投票结果（1 秒后重试）
        if (session.isInOvertime() && !session.isRoundPending()
                && VoteManager.getInstance().hasActiveVote(session.getSessionId())) {
            session.setRoundEndCounter(1);
            return;
        }
        // 等待重连挂起：不推进（下一 tick 直接 return）
        if (session.isWaitingReconnect()) return;

        if (session.isRoundPending()) {
            startRound(session, config);
        }
    }

    /** 加时继续投票结果回调（VoteManager BOMB_OT 分支委托）：通过 → 新一场加时；拒绝 → 平局结束。 */
    public void onOvertimeVoteResult(MatchSession session, boolean passed) {
        if (session.getPhase() == MatchSession.GamePhase.ENDED) return;
        if (passed) {
            session.resetOvertimeWins();
            session.setRoundPending(true);
            // 下一场加时：经济再次重置回起始金额（CS 规则）
            EconomyManager.getInstance().resetForPhaseChange(session);
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.ot_vote_passed"));
            Cssf.LOGGER.info("[CSSF - BombRoundManager] OT continue vote passed for {}", session.getSessionId());
        } else {
            // 投票决定平局：先播平局音效，比赛以平局结束
            markSeriesWinner(session, 0);
            cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.playToMatch(
                    session, cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds.ROUND_DRAW.value(), 1.0f, 1.0f);
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.ot_vote_rejected"));
            Cssf.LOGGER.info("[CSSF - BombRoundManager] OT continue vote rejected for {}", session.getSessionId());
        }
        if (session.getRoundEndCounter() <= 0) {
            session.setRoundEndCounter(1);
        }
    }

    /**
     * 【作用】查询对局 C4 引信是否已点燃（引信音播放中）：引信期间拆除请求一律拒绝，
     *         进行中的拆除已被取消。
     * 【被谁使用】BombInteractionManager#defuseRejectReason（拆除 start/逐 tick 校验）。仅服务端。
     */
    public boolean isDetonationPending(String sessionId) {
        return pendingDetonation.contains(sessionId);
    }

    /**
     * 【作用】C4 引信点燃（倒计时归零）：向对局全员单播 1.5 秒 c4_detonation 引信音
     *         （在安放位置，可闻半径同爆炸声），引信音播完后才真正爆炸结算；
     *         引信期间不可拆除——正在进行的拆除立即取消，新拆除请求一律拒绝。
     * 【被谁使用】tickFighting（bombTimer 归零，首次触发）。仅服务端。
     */
    private void beginDetonationSequence(MatchSession session, MapConfig config) {
        // 引信点燃即取消正在进行的拆除（引信期间不可抢拆）
        UUID defusing = session.getDefusingPlayer();
        if (defusing != null) {
            session.setDefusingPlayer(null);
            session.setDefuseProgress(0);
            MinecraftServer server = Cssf.getServer();
            ServerPlayerEntity defuser = server != null ? server.getPlayerManager().getPlayer(defusing) : null;
            if (defuser != null) {
                defuser.sendMessage(LangUtil.tr("cssf.msg.round.defuse_too_late"), true);
            }
        }

        ServerWorld world = QueueManager.getWorld();
        int[] pos = session.getPlantedPos();
        if (world != null && pos != null) {
            // 引信音单播包（对局隔离，与爆炸声同口径：安放位置 + 爆炸可闻半径）
            net.minecraft.network.packet.s2c.play.PlaySoundS2CPacket fusePacket =
                    new net.minecraft.network.packet.s2c.play.PlaySoundS2CPacket(
                            net.minecraft.registry.entry.RegistryEntry.of(
                                    cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds.C4_DETONATION.value()),
                            net.minecraft.sound.SoundCategory.BLOCKS,
                            pos[0] + 0.5, pos[1] + 0.5, pos[2] + 0.5,
                            config.getBombSettings().getExplosionSoundRange() / 16.0f, 1.0f,
                            world.getRandom().nextLong());
            MinecraftServer server = Cssf.getServer();
            for (UUID uuid : session.getAllAudience()) {
                ServerPlayerEntity player = server != null ? server.getPlayerManager().getPlayer(uuid) : null;
                if (player != null) {
                    player.networkHandler.sendPacket(fusePacket);
                }
            }
        }
        MatchScheduler.scheduleDelayed(MatchSoundTimings.DETONATION_LEAD_MILLIS, () -> {
            // 引信音播完：仅当本次起爆未被取消（对局已结束）时才真正爆炸
            if (!pendingDetonation.remove(session.getSessionId())) return;
            MatchSession current = MatchManager.getInstance().getSession(session.getSessionId());
            if (current == null || current.getPhase() == MatchSession.GamePhase.ENDED) return;
            MapConfig cfg = ConfigManager.getInstance().getMap(current.getMapName());
            if (cfg == null) return;
            detonateBomb(current, cfg);
            // 【修改】间歇挂起期间爆炸（回合胜负已另行判出）→ 仅结算伤害/视觉，不重复 endRound
            if (current.getRoundEndCounter() <= 0) {
                endRound(current, cfg, current.getTTeam(), LangUtil.trs("cssf.msg.round.reason_c4_exploded"));
            }
        });
        Cssf.LOGGER.info("[CSSF - BombRoundManager] C4 fuse lit at match {} site {} ({}ms to detonation)",
                session.getSessionId(), session.getPlantedSite(), MatchSoundTimings.DETONATION_LEAD_MILLIS);
    }

    /** C4 到时爆炸：C4DamageCalculator 按文档模型结算伤害（多采样点/开口穿透/背对减伤）+ 无破坏爆炸视觉。 */
    private void detonateBomb(MatchSession session, MapConfig config) {
        // 爆炸即解除安放状态（间歇期间停止 HUD 红色倒计时与哔声）
        session.setBombPlanted(false);
        // 伤害结算与爆炸视觉/音效（阶段④）；内部广播爆炸提示
        ServerWorld world = QueueManager.getWorld();
        if (world != null) {
            cn.woshiikun_1145.mcmod.choco.cssf.bomb.C4DamageCalculator
                    .detonate(world, session, config);
        }
        // 清理已安放的 C4 实体
        MinecraftServer server = Cssf.getServer();
        if (server != null) {
            BombInteractionManager.getInstance().discardBombs(server, session);
        }
        Cssf.LOGGER.info("[CSSF - BombRoundManager] C4 detonated at match {} site {}",
                session.getSessionId(), session.getPlantedSite());
    }

    // ==================== 死亡 / 旁观者 ====================

    /**
     * 【作用】爆破模式玩家死亡处理（EventListener AFTER_DEATH 委托）：标记本回合死亡并记录死亡位置，
     *         随后立即做全歼判定（防止下一秒才结算的空窗）。
     * 【被谁使用】EventListener 的 AFTER_DEATH（对局内玩家死亡）。仅服务端。
     */
    public void onPlayerDeath(MatchSession session, ServerPlayerEntity killed) {
        if (session.getPhase() == MatchSession.GamePhase.ENDED || session.getRoundEndCounter() > 0) return;
        Vec3d pos = killed.getPos();
        session.markDeadThisRound(killed.getUuid(), pos.x, pos.y, pos.z);
        // 拆弹装备随死亡丢失（tag 清除；HUD 拆弹器标记随 roster kit 字段消失）
        killed.removeCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
        // 拆弹中的玩家死亡 → 拆弹中断
        if (killed.getUuid().equals(session.getDefusingPlayer())) {
            session.setDefusingPlayer(null);
            session.setDefuseProgress(0);
        }
        // 安放中的玩家死亡 → 安放中断
        if (killed.getUuid().equals(session.getPlantingPlayer())) {
            session.setPlantingPlayer(null);
            session.setPlantProgress(0);
        }
        // C4 携带者死亡：先在死亡位置生成 C4 掉落实体（cssf:item_c4，替代原版死亡掉落物，
        // 防服务器清理规则命中原版 ItemEntity 时误删），再清空背包内全部 C4 物品
        // （阻止原版死亡掉落重复掉出）并抑制附近刚掉落的原版 C4 掉落物；
        // 其他 T 方靠近实体即拾取（安放只认手持，不依赖携带者标记）
        if (killed.getUuid().equals(session.getBombCarrier())) {
            session.setBombCarrier(null);
            dropC4Entity(session, killed);
        }

        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        if (config == null) return;
        // 全歼判定（仅未安放时生效，与 tickFighting 同守卫）：
        // 【修复】已下包后 T 方全灭不再直接判 CT 胜——CT 获胜须"全歼 T 并拆除炸弹"，
        //         炸弹未拆除前回合继续（CT 拆弹获胜 / C4 爆炸判 T 胜），此前死亡事件路径
        //         缺少安放守卫，下包后歼灭最后一名 T 即跳过拆弹环节直接判 CT 胜
        if (!session.isBombPlanted()) {
            int elimWinner = checkElimination(session);
            if (elimWinner != 0) {
                endRound(session, config, elimWinner, elimWinner == session.getTTeam()
                        ? LangUtil.trs("cssf.msg.round.reason_ct_wiped") : LangUtil.trs("cssf.msg.round.reason_t_wiped"));
                return;
            }
        }
        if (session.isBombPlanted() && isTeamWiped(session, session.getOppositeTeam(session.getTTeam()))) {
            endRound(session, config, session.getTTeam(), LangUtil.trs("cssf.msg.round.reason_bomb_ct_wiped"));
        }
    }

    /**
     * 【作用】爆破模式重生事件分支（MatchManager.handleRespawn 委托）：
     *         回合战斗中/间歇时重生 = 变旁观者（SPECTATOR，传送回死亡位置附近）；
     *         冻结阶段重生（回合重置由 startRound 主动复活触发）= 仅恢复冒险模式（传送/装备由 startRound 处理）。
     * 【被谁使用】MatchManager#handleRespawn（session.isBombMode() 时）。仅服务端。
     */
    public void handleRespawn(ServerPlayerEntity player, MatchSession session) {
        if (session.getPhase() == MatchSession.GamePhase.PREPARING) {
            // 回合重置流程中的主动复活：只恢复冒险模式，出生点传送与装备由 startRound 统一处理
            player.changeGameMode(GameMode.ADVENTURE);
            return;
        }
        // 战斗阶段/回合间歇：死亡玩家变旁观者（自由视角），锚定死亡位置
        player.changeGameMode(GameMode.SPECTATOR);
        int[] deathPos = session.getDeathPosition(player.getUuid());
        ServerWorld world = QueueManager.getWorld();
        if (world != null) {
            if (deathPos != null) {
                player.teleport(world, deathPos[0] + 0.5, deathPos[1] + 1.0, deathPos[2] + 0.5,
                        player.getYaw(), player.getPitch());
            } else {
                // 无死亡位置记录（回合开始前即死亡等）：传送到本队出生点
                MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
                BlockPos spawn = config != null && session.isTTeam(session.getPlayerTeam(player.getUuid()))
                        ? config.getRandomRedSpawn() : (config != null ? config.getRandomBlueSpawn() : null);
                if (spawn != null) {
                    player.teleport(world, spawn.getX() + 0.5, spawn.getY() + 1, spawn.getZ() + 0.5,
                            player.getYaw(), player.getPitch());
                }
            }
        }
    }

    // ==================== 断线宽限与重连 ====================

    /**
     * 【作用】爆破模式玩家断线（MatchManager.onPlayerDisconnect 爆破分支委托）：
     *         记录 3 分钟重连宽限截止；准备期间断线不按死亡处理（重连后保留存活身份），
     *         战斗/回合间隙断线仍按死亡处理（防回合卡死）；
     *         整队无人在线时进入断线暂停（对局推进冻结等待重连；有人重连即恢复；
     *         3 分钟无人重连 → 由 PauseManager 判负结束）。
     * 【被谁使用】MatchManager#onPlayerDisconnect（session.isBombMode() 时）。仅服务端。
     */
    public void onDisconnect(MatchSession session, UUID playerUuid) {
        session.getReconnectDeadlines().put(playerUuid, System.currentTimeMillis() + RECONNECT_GRACE_MILLIS);
        boolean preparingStage = session.getStage() == 1;
        // 准备期间断线不按死亡处理（用户规格：准备期重连不认为死亡）；
        // 战斗/间隙断线仍按死亡处理（宽限期内参与全歼判定，防回合被无限卡住）
        if (!preparingStage) {
            session.markDeadThisRound(playerUuid, 0, -64, 0);
        }

        boolean teamStillOnline = false;
        int team = session.getPlayerTeam(playerUuid);
        MinecraftServer server = Cssf.getServer();
        if (server != null) {
            for (UUID member : teamMembers(session, team)) {
                if (member.equals(playerUuid)) continue;
                if (server.getPlayerManager().getPlayer(member) != null) {
                    teamStillOnline = true;
                    break;
                }
            }
        }

        if (!teamStillOnline) {
            // 整队无人在线：进入断线暂停（MatchManager.tick 冻结对局推进；重连或 3 分钟超时后恢复/判负）
            session.setWaitingReconnect(true);
            PauseManager.getInstance().applyPause(session, MatchSession.PauseReason.DISCONNECT, -1, team);
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.team_offline_wait",
                    playerName(session, playerUuid), teamDisplayName(session, team)));
            Cssf.LOGGER.info("[CSSF - BombRoundManager] Team {} fully offline in match {}, waiting for reconnect",
                    team, session.getSessionId());
        } else {
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.player_offline", playerName(session, playerUuid)));
        }

        // 死亡即时全歼判定（准备期不判死故不判定；暂停挂起状态除外——暂停时回合本就静止）
        if (!preparingStage && !session.isPaused() && session.getPhase() == MatchSession.GamePhase.FIGHTING
                && session.getRoundEndCounter() <= 0) {
            MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
            if (config != null) {
                int elimWinner = checkElimination(session);
                if (elimWinner != 0) {
                    endRound(session, config, elimWinner, elimWinner == session.getTTeam()
                            ? LangUtil.trs("cssf.msg.round.reason_ct_wiped") : LangUtil.trs("cssf.msg.round.reason_t_wiped"));
                }
            }
        }
    }

    /**
     * 【作用】玩家重连回到爆破对局（EventListener JOIN 爆破分支委托）：
     *         清除宽限记录并解除整队挂起；回合已开打 → 本回合按死亡处理（旁观者）；
     *         冻结阶段/回合间歇 → 立即回阵营出生点继续（存活者身份保留）。
     * 【被谁使用】EventListener 的 JOIN（对局内重连）。仅服务端。
     */
    public void onRejoin(ServerPlayerEntity player, MatchSession session) {
        UUID uuid = player.getUuid();
        session.getReconnectDeadlines().remove(uuid);
        boolean wasWaiting = session.isWaitingReconnect();
        session.setWaitingReconnect(false);

        MapConfig config = ConfigManager.getInstance().getMap(session.getMapName());
        ServerWorld world = QueueManager.getWorld();
        if (world == null) return;

        if (session.getPhase() == MatchSession.GamePhase.FIGHTING && session.getRoundEndCounter() <= 0) {
            // 当前回合已开始（冻结结束）：本回合按死亡处理，变旁观者
            session.markDeadThisRound(uuid, 0, -64, 0);
            player.changeGameMode(GameMode.SPECTATOR);
            int[] deathPos = session.getDeathPosition(uuid);
            if (deathPos != null) {
                player.teleport(world, deathPos[0] + 0.5, deathPos[1] + 1.0, deathPos[2] + 0.5,
                        player.getYaw(), player.getPitch());
            }
            player.sendMessage(LangUtil.tr("cssf.msg.round.rejoin_spectator"), false);
        } else {
            // 冻结阶段或回合间歇：立即以存活身份回归（装备沿用断线前的持久化背包）
            session.getDeadThisRound().remove(uuid);
            player.changeGameMode(GameMode.ADVENTURE);
            if (config != null) {
                BlockPos spawn = session.isTTeam(session.getPlayerTeam(uuid))
                        ? config.getRandomRedSpawn() : config.getRandomBlueSpawn();
                player.teleport(world, spawn.getX() + 0.5, spawn.getY() + 1, spawn.getZ() + 0.5,
                        player.getYaw(), player.getPitch());
            }
            player.setHealth(player.getMaxHealth());
            player.sendMessage(LangUtil.tr("cssf.msg.round.rejoined"), false);
        }

        if (wasWaiting) {
            // 整队重连恢复：解除挂起标记并恢复对局推进（断线暂停结束）
            session.setWaitingReconnect(false);
            PauseManager.getInstance().resume(session);
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.reconnected", playerName(session, uuid)));
        }
    }

    /**
     * 【作用】回合结束（间歇）时清算断线超时玩家：超过 3 分钟未重连 → 移出对局（队伍减员继续）。
     *         断线暂停（整队挂起）期间的超时判负清算已移交 PauseManager.tickDisconnectTimeout，
     *         此处仅处理"队伍仍有他人在线"场景的超时减员。
     * 【被谁使用】proceedAfterIntermission 前（回合间歇清算）。仅服务端。
     */
    public void tickReconnectDeadlines(MatchSession session, MapConfig config) {
        if (session.getReconnectDeadlines().isEmpty()) return;
        long now = System.currentTimeMillis();
        List<UUID> timedOut = new ArrayList<>();
        for (Map.Entry<UUID, Long> e : session.getReconnectDeadlines().entrySet()) {
            if (now >= e.getValue()) timedOut.add(e.getKey());
        }
        if (timedOut.isEmpty()) return;

        for (UUID uuid : timedOut) {
            session.getReconnectDeadlines().remove(uuid);
        }

        // 队伍还有其他人在线：超时玩家移出对局（减员继续）
        for (UUID uuid : timedOut) {
            session.getRedPlayers().remove(uuid);
            session.getBluePlayers().remove(uuid);
            MatchManager.getInstance().removePlayerFromSession(uuid);
            broadcastBomb(session, LangUtil.trs("cssf.msg.round.player_timeout_removed", playerName(session, uuid)));
            Cssf.LOGGER.info("[CSSF - BombRoundManager] Player {} timed out and removed from match {}",
                    uuid, session.getSessionId());
            if (session.getRedPlayers().isEmpty() || session.getBluePlayers().isEmpty()) {
                int winner = session.getRedPlayers().isEmpty()
                        ? session.getOppositeTeam(1) : session.getOppositeTeam(2);
                MatchManager.getInstance().endMatch(session, LangUtil.trs("cssf.msg.round.no_online_players_end"), winner);
                return;
            }
            // 队伍被减员清空时立即做全歼判定（当前回合该队已无人可打）
            if (session.getPhase() == MatchSession.GamePhase.FIGHTING && session.getRoundEndCounter() <= 0) {
                int elimWinner = checkElimination(session);
                if (elimWinner != 0) {
                    endRound(session, config, elimWinner, elimWinner == session.getTTeam()
                            ? LangUtil.trs("cssf.msg.round.reason_ct_wiped") : LangUtil.trs("cssf.msg.round.reason_t_wiped"));
                    return;
                }
            }
        }
    }

    // ==================== 工具方法 ====================

    /** 取某队伍的全部成员（1=红队 2=蓝队）。 */
    public Set<UUID> teamMembers(MatchSession session, int team) {
        return team == 1 ? session.getRedPlayers() : session.getBluePlayers();
    }

    /** 队伍回合胜场（按队伍编号）。 */
    public int teamRoundWinsOf(MatchSession session, int team) {
        return team == 1 ? session.getTeam1RoundWins() : session.getTeam2RoundWins();
    }

    /**
     * 队伍显示名（消息用）：爆破对局按当前攻防身份返回 T 方/CT 方；
     * 委托 MatchSession.teamDisplayName，保证全项目口径一致。
     */
    public String teamDisplayName(MatchSession session, int team) {
        return session.teamDisplayName(team);
    }

    /** 玩家显示名（离线回退名字缓存，再兜底 UUID 前 8 位）。 */
    public String playerName(MatchSession session, UUID uuid) {
        ServerPlayerEntity p = null;
        MinecraftServer server = Cssf.getServer();
        if (server != null) p = server.getPlayerManager().getPlayer(uuid);
        if (p != null) return p.getName().getString();
        String cached = session.getPlayerName(uuid);
        return cached != null ? cached : uuid.toString().substring(0, 8);
    }

    /** 向对局全员与观察者广播消息（走 MatchStatusPayload，与现有消息通道一致）。 */
    private void broadcastBomb(MatchSession session, String message) {
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        MatchStatusPayload payload = new MatchStatusPayload(
                MatchStatusPayload.StatusType.MATCH_STARTING, message,
                session.getRedKills(), session.getBlueKills());
        for (UUID uuid : session.getAllAudience()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                NetworkHandler.sendMatchStatus(player, payload);
            }
        }
    }

    /**
     * 【作用】对局结束清理（MatchManager.endMatch 委托）：清除挂起的整场结算标记，
     *         并清掉全体对局玩家身上的拆弹装备 tag（防跨局残留——竞技存活 CT 的 tag
     *         只有回合重置/死亡才清，对局结束时必须统一回收）。
     */
    public void onMatchEnd(MatchSession session) {
        pendingSeriesWinner.remove(session.getSessionId());
        pendingDetonation.remove(session.getSessionId());
        MinecraftServer server = Cssf.getServer();
        if (server == null) return;
        // 清理本局 C4 掉落实体（cssf:item_c4，防跨局残留）
        discardDroppedC4(server, session);
        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                player.removeCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
            }
        }
    }
}
