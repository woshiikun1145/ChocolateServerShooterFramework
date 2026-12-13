package cn.woshiikun_1145.mcmod.choco.cssf.listener;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombRoundManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.EconomyManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.MachineCodeManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager;
import cn.woshiikun_1145.mcmod.choco.cssf.core.ModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager.OriginManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.PlayerDataManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.QueueManager;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.util.UUID;

/**
 * 【作用】服务端事件监听中枢：玩家加入（建档、同步配置/档案、恢复背包）、复活回传出生点、休闲模式友伤拦截、断线退场处理、对局内击杀计分与播报。
 * 【被谁使用】Cssf#onInitialize（服务端启动时调用 register）。
 */
public class EventListener {

    // 防重复注册标志（register 幂等）
    private static boolean registered = false;

    /**
     * 【作用】注册全部服务端事件监听（幂等）：JOIN 同步与恢复、AFTER_RESPAWN 回传、ALLOW_DAMAGE 友伤拦截、DISCONNECT 退场清理、AFTER_DEATH 击杀计分播报。
     * 【被谁使用】Cssf#onInitialize（服务端启动）。
     */
    public static void register() {
        if (registered) return;
        registered = true;

        // 【作用】玩家加入：建档 → 同步配置与档案 → 中断对局重连提示或恢复原点与背包（各步骤独立隔离，异常互不影响）
        //         经 ModGuardian.run 包装：异常进入保护模式而非击穿崩溃；保护模式下本监听器整体跳过
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> ModGuardian.run("玩家加入事件", () -> {
            ServerPlayerEntity player = handler.getPlayer();
            UUID uuid = player.getUuid();

            Cssf.LOGGER.debug("[CSSF - EventListener] Player joined: {}", player.getName());

            // 旧版 CSTMM 玩家数据迁移（背包 cstmm:* 物品 → cssf:*、拆弹装备 tag 改写）：
            // 独立 try/catch 隔离在 migratePlayer 内部，失败仅告警不影响后续步骤
            cn.woshiikun_1145.mcmod.choco.cssf.migration.LegacyPlayerMigrator.migratePlayer(player);

            PlayerDataManager.getInstance().ensureProfile(player);

            // 各步骤独立隔离：某一步抛异常不影响后续步骤（尤其背包恢复）
            // 配置同步已由 NetworkHandler 的 JOIN 回调做哈希握手（先发哈希元数据，
            // 客户端磁盘缓存一致则免收全量），此处不再全量推送

            try {
                NetworkHandler.sendPlayerProfile(player);
            } catch (Exception e) {
                Cssf.LOGGER.error("[CSSF - EventListener] Failed to send player profile to {}", player.getName(), e);
            }

            // 【作用】观战断线重连：上次断线时正在观战，补恢复进入观战前的原点与游戏模式
            //        （旁观模式随玩家数据持久化，不做此恢复会滞留旁观模式）
            try {
                MatchManager.getInstance().restorePendingSpectator(player);
            } catch (Exception e) {
                Cssf.LOGGER.error("[CSSF - EventListener] Failed to restore pending observer for {}", player.getName(), e);
            }

            // 【作用】爆破对局内重连：3 分钟宽限自动归队（回合已开打按死亡旁观、冻结期直接回归），
            //        不走下方通用背包恢复（断线前的背包随玩家数据持久化，无需快照恢复）
            try {
                MatchSession bombSession = MatchManager.getInstance().getPlayerSession(uuid);
                if (bombSession != null && bombSession.isBombMode()
                        && bombSession.getPhase() != MatchSession.GamePhase.ENDED) {
                    BombRoundManager.getInstance().onRejoin(player, bombSession);
                    return;
                }
            } catch (Exception e) {
                Cssf.LOGGER.error("[CSSF - EventListener] Failed to handle bomb reconnect for {}", player.getName(), e);
            }

            try {
                // 有保存背包时区分三种情况：对局中断线重连仅提示；对局外恢复原点与背包；
                // 仍在死亡界面（对局结束于其死亡期间，结算已跳过恢复）则待重生补恢复，
                // 此处不得向即将被重生丢弃的死亡实体恢复快照（否则原物品永久丢失）
                if (InventoryManager.getInstance().hasSavedInventory(uuid)) {
                    MatchSession session = MatchManager.getInstance().getPlayerSession(uuid);
                    if (session != null && session.getPhase() != MatchSession.GamePhase.ENDED) {
                        player.sendMessage(LangUtil.tr("cssf.msg.event.rejoined"), false);
                    } else if (player.isDead()) {
                        player.sendMessage(LangUtil.tr("cssf.msg.event.pending_restore"), false);
                    } else {
                        OriginManager.restoreOrigin(player);
                        InventoryManager.getInstance().restoreInventory(player);
                        player.sendMessage(LangUtil.tr("cssf.msg.event.bag_restored"), false);
                    }
                }
            } catch (Exception e) {
                Cssf.LOGGER.error("[CSSF - EventListener] Failed to restore inventory for {}", player.getName(), e);
            }
        }));

        // 玩家在对局中死亡重生后，只要对局未结束就传送回其队伍的配置出生点
        ServerPlayerEvents.AFTER_RESPAWN.register((oldEntity, newEntity, alive) ->
                ModGuardian.run("玩家重生事件", () -> MatchManager.getInstance().handleRespawn(newEntity)));

        // 休闲模式禁用友伤：同一活跃对局中同队玩家之间的伤害取消；
        // 竞技模式不拦截（含友伤），对局外玩家的正常 PVP 不受影响
        // 模式按对局会话判定（地图配置已无模式）
        // 保护模式启用时不再拦截任何伤害（回退原版行为）；本监听器异常进入保护模式
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (ModGuardian.isDisabled()) return true;
            try {
                if (!(entity instanceof ServerPlayerEntity victim)) return true;
                if (!(source.getAttacker() instanceof ServerPlayerEntity attacker)) return true;

                MatchSession session = MatchManager.getInstance().getPlayerSession(victim.getUuid());
                if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED) return true;
                // 攻击者必须与受害者处于同一对局
                if (MatchManager.getInstance().getPlayerSession(attacker.getUuid()) != session) return true;

                // 【爆破】冻结阶段（购买时间）内取消一切伤害，防止未开局抢先手
                if (session.isBombMode() && session.getPhase() == MatchSession.GamePhase.PREPARING) return false;

                int victimTeam = session.getPlayerTeam(victim.getUuid());
                int attackerTeam = session.getPlayerTeam(attacker.getUuid());
                // 异队且为爆破对局：累计本回合伤害总量（MVP 并列判定数据源）
                if (victimTeam != attackerTeam && session.isBombMode()) {
                    session.addRoundDamage(attacker.getUuid(), amount);
                }
                // 同队时取消伤害
                return victimTeam != attackerTeam;
            } catch (Throwable t) {
                ModGuardian.engage("友伤拦截判定", t);
                return true; // 保护模式下回退原版伤害行为
            }
        });

        // 【作用】玩家断线：对局中断线交 MatchManager 处理（保留会话等待重连/结算），否则退出队列并恢复已保存的背包
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                ModGuardian.run("玩家断线事件", () -> {
                    ServerPlayerEntity player = handler.getPlayer();
                    UUID uuid = player.getUuid();

                    Cssf.LOGGER.debug("[CSSF - EventListener] Player disconnected: {}", player.getName());

                    // 【作用】断线清理机器码缓存（重连后客户端重新上报；观察者与对局玩家均需清理）
                    MachineCodeManager.getInstance().onDisconnect(uuid);

                    // 【作用】观察者断线：移出会话观察者集合并登记待恢复状态（重连补恢复），
                    //        不影响对局人数结算（观察者本就不在对局名单内）
                    if (MatchManager.getInstance().isObserving(uuid)) {
                        MatchManager.getInstance().onObserverDisconnect(uuid);
                        return;
                    }

                    MatchSession session = MatchManager.getInstance().getPlayerSession(uuid);
                    if (session != null && session.getPhase() != MatchSession.GamePhase.ENDED) {
                        MatchManager.getInstance().onPlayerDisconnect(uuid);
                    } else {
                        QueueManager.getInstance().leaveQueue(player);
                        // 死亡状态断线（对局已结束于其死亡期间）：跳过恢复，快照保留待重生补恢复
                        // （向即将丢弃的死亡实体恢复会消费快照导致原物品丢失）
                        if (InventoryManager.getInstance().hasSavedInventory(uuid) && !player.isDead()) {
                            InventoryManager.getInstance().restoreInventory(player);
                        }
                    }
                }));

        // 【作用】玩家死亡播报：击杀者为玩家、双方同处一个活跃对局且异队时，累计队伍比分、更新双方 K/D 档案并向对局全员广播击杀消息
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) ->
                ModGuardian.run("玩家死亡事件", () -> {
            if (!(entity instanceof ServerPlayerEntity killed)) return;

            // 【作用】对局内玩家死亡即记个人死亡并冻结上一条命击杀（无论死因：
            //         玩家击杀/环境死/越界处决），供 HUD 花名册 K/D 与击杀徽章使用
            MatchSession killedSession = MatchManager.getInstance().getPlayerSession(killed.getUuid());
            if (killedSession != null && killedSession.isPlayerInGame(killed.getUuid())
                    && killedSession.getPhase() != MatchSession.GamePhase.ENDED) {
                killedSession.recordDeath(killed.getUuid());
                // 【爆破】标记本回合死亡 + 立即全歼判定（旁观者由 AFTER_RESPAWN 分支处理）
                if (killedSession.isBombMode()) {
                    BombRoundManager.getInstance().onPlayerDeath(killedSession, killed);
                }
            }

            LivingEntity attacker = null;
            DamageSource source = damageSource;
            if (source.getAttacker() instanceof LivingEntity living) {
                attacker = living;
            }

            // 击杀者不是玩家（摔落/怪物/环境伤害等）则不处理
            if (!(attacker instanceof ServerPlayerEntity killer)) {
                return;
            }

            UUID killerUuid = killer.getUuid();
            UUID killedUuid = killed.getUuid();

            MatchSession session = MatchManager.getInstance().getPlayerSession(killerUuid);
            // 击杀者不在任何对局中 → 不计分不播报
            if (session == null) {
                return;
            }

            // 被击杀者不属于击杀者所在对局（如对局外玩家被击杀）→ 忽略
            if (!session.isPlayerInGame(killedUuid)) {
                return;
            }

            // 同队击杀（友伤）不计分不播报
            int killerTeam = session.getPlayerTeam(killerUuid);
            int killedTeam = session.getPlayerTeam(killedUuid);
            if (killerTeam == killedTeam) {
                return;
            }

            // 按击杀者队伍累计红/蓝比分
            if (killerTeam == 1) {
                session.addRedKills(1);
            } else if (killerTeam == 2) {
                session.addBlueKills(1);
            }

            // 【作用】记击杀者个人击杀（本局累计 + 当前生命计数，HUD 花名册/徽章数据源）
            session.recordKill(killerUuid);
            // 【爆破】记本回合击杀（回合结束 MVP 判定数据源）
            if (session.isBombMode()) {
                session.recordRoundKill(killerUuid);
            }

            // 【爆破】击杀奖励：击杀者 +killReward（休闲减半，全局可配）；奖励到账即推送商店数据
            if (session.isBombMode()) {
                EconomyManager.getInstance().awardKill(session, killerUuid);
                if (killer instanceof ServerPlayerEntity kp) {
                    cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler.sendShopData(kp, session);
                }
            }

            // 更新击杀者/被击杀者的档案 K/D 统计（持久化由 PlayerDataManager 负责）
            PlayerDataManager.getInstance().addKill(killerUuid);
            PlayerDataManager.getInstance().addDeath(killedUuid);

            // 向对局内全体在线玩家与观察者广播击杀消息。
            // 死亡竞赛附带最新红/蓝比分；爆破模式按回合计分、红/蓝击杀数无意义，
            // 不再残留死亡竞赛式的"击杀加分信息"（2026-11-12 修复）
            var server = killer.getServer();
            if (server == null) return;
            String message = session.isBombMode()
                    ? LangUtil.trs("cssf.msg.event.kill_simple",
                            killer.getName().getString(),
                            killed.getName().getString())
                    : LangUtil.trs("cssf.msg.event.kill_scored",
                            killer.getName().getString(),
                            killed.getName().getString(),
                            session.getRedKills(),
                            session.getBlueKills()
                    );
            for (UUID uuid : session.getAllAudience()) {
                ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
                if (p != null) {
                    p.sendMessage(Text.literal(message), false);
                }
            }

            Cssf.LOGGER.debug("[CSSF - EventListener] {} killed {} ({} - {})",
                    killer.getName(), killed.getName(),
                    session.getRedKills(), session.getBlueKills());
        }));

        // SERVER_STOPPING 保存逻辑已在 Cssf 中注册，此处不再重复注册

        Cssf.LOGGER.info("[CSSF - EventListener] Registered all event listeners");
    }
}
