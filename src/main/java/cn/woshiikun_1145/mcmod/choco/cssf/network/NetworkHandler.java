package cn.woshiikun_1145.mcmod.choco.cssf.network;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.data.Clan;
import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.data.PlayerProfile;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombInteractionManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.core.ModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.QueueManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.VoteManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.EconomyManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.MachineCodeManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.PlayerDataManager;
import cn.woshiikun_1145.mcmod.choco.cssf.mixin.ClientConnectionAccessor;
import cn.woshiikun_1145.mcmod.choco.cssf.mixin.ServerCommonNetworkHandlerAccessor;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.HandshakePayloads.*;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.ConfigPayloads.*;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.*;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.ClanPayloads.*;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.GrenadePayloads.*;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.DebugPayloads.*;
import cn.woshiikun_1145.mcmod.choco.cssf.util.BandwidthTracker;
import cn.woshiikun_1145.mcmod.choco.cssf.util.BlockPosAdapter;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【作用】网络收发中枢：注册全部 S2C/C2S 数据包编解码器与服务端 C2S 接收器，并统一封装各类 S2C 发送（分片、限频、去重、按 UTF-8 字节截断）。
 *         配置同步采用哈希握手省带宽：JOIN 先发 ConfigMetaPayload（配置 SHA-256 + inUseMaps），
 *         客户端磁盘缓存哈希一致则只回报哈希、不再重复接收全量配置 JSON；3 秒未回应兜底全量下发。
 * 【被谁使用】Cssf#onInitialize（服务端启动时 register）；MatchManager（sendHudData/sendMatchStatus）、VoteManager（sendMatchStatus）、
 * MatchScheduler（tickHandshake）、QueueManager（pushQueueStatusToSubscribers/deliverMessage）、ClanManager（sendClanMineTo）、
 * PlayerDataManager（sendPlayerProfile）、EventListener（sendPlayerProfile）、HudDataPayload（truncateByUtf8Bytes）。
 */
public class NetworkHandler {

    // 防重复注册标志（register 幂等）
    private static boolean registered = false;
    // JSON 序列化器：BlockPos 需经 BlockPosAdapter 自定义转换
    private static final Gson GSON = new GsonBuilder()
            .registerTypeAdapter(BlockPos.class, new BlockPosAdapter())
            .create();

    /** 配置同步分包大小（UTF-8 字节），须小于 writeString 上限 32767 字节与 C2S 整包 32768 字节限制 */
    private static final int CONFIG_CHUNK_BYTES = 30000;

    /** RequestConfigSync 每秒最大请求数，超过则拒绝并聊天栏提示 */
    private static final int MAX_SYNC_REQUESTS_PER_SECOND = 2;

    /** 配置哈希握手等待时长（毫秒）：JOIN 发出 ConfigMetaPayload 后超过该时长
     *  未收到客户端回应（哈希回报或同步请求），则兜底全量下发配置（防旧版客户端/丢包） */
    private static final long CONFIG_SYNC_ACK_TIMEOUT_MS = 3000L;

    /** 配置哈希握手待回应玩家：key: 玩家 UUID, value: JOIN 发出 meta 包的时间戳 */
    private static final Map<UUID, Long> pendingConfigSyncs = new ConcurrentHashMap<>();

    /** 核心配置 JSON 缓存（{"hash":..,"maps":..,"global":..}，不含 inUseMaps）：
     *  按 ConfigManager 版本号失效，避免每个玩家 JOIN 都重新序列化大 JSON */
    private static long cachedConfigVersion = -1;
    private static String cachedCoreConfigJson = null;
    /** 核心配置哈希（SHA-256 hex，64 字符）：与 cachedCoreConfigJson 同步重建 */
    private static String cachedConfigHash = "";

    /** 握手重试次数（首次发送后最多再重试 2 次） */
    private static final int MAX_HANDSHAKE_RETRIES = 2;
    /** key: 玩家 UUID, value: 已重试次数 */
    private static final Map<UUID, Integer> pendingHandshakes = new ConcurrentHashMap<>();

    /** C2S 配置更新分包重组缓冲：key: 玩家 UUID */
    private static final Map<UUID, StringBuilder> pendingConfigUpdates = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> pendingConfigUpdateTotals = new ConcurrentHashMap<>();
    /** 已收分片位掩码：bit i 置位表示 partIndex i 已收到 */
    private static final Map<UUID, Long> receivedConfigUpdateParts = new ConcurrentHashMap<>();
    /** 已收分片累积 UTF-8 字节数：key: 玩家 UUID */
    private static final Map<UUID, Integer> pendingConfigUpdateBytes = new ConcurrentHashMap<>();

    /** C2S 配置更新重组累积字节上限，超过则清空该玩家 pending 状态，防止 OOM */
    private static final int MAX_CONFIG_UPDATE_BYTES = 2_000_000;

    /** RequestConfigSync 限频状态：value: [窗口起始毫秒, 窗口内计数] */
    private static final Map<UUID, long[]> syncRequestWindows = new ConcurrentHashMap<>();

    /** 队列状态订阅者（"队列"页打开的玩家）：队列变化时服务端主动推送，替代客户端每秒轮询 */
    private static final Set<UUID> queueStatusSubscribers = ConcurrentHashMap.newKeySet();

    /**
     * 【作用】注册全部 S2C/C2S 数据包编解码器与服务端各 C2S 接收器，并挂接玩家加入/断线连接事件（幂等）。
     * 【被谁使用】Cssf#onInitialize（服务端启动）。
     */
    public static void register() {
        if (registered) return;
        registered = true;

        // ===== S2C 数据包注册 =====
        // 【作用】注册服务端→客户端（S2C）各数据包的编解码器，客户端按相同 ID 的 Codec 解码
        PayloadTypeRegistry.playS2C().register(HudDataPayload.ID, HudDataPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MatchStatusPayload.ID, MatchStatusPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ConfigSyncPayload.ID, ConfigSyncPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ConfigMetaPayload.ID, ConfigMetaPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(OpenConfigScreenPayload.ID, OpenConfigScreenPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PlayerProfilePayload.ID, PlayerProfilePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(LeaderboardPayload.ID, LeaderboardPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(LogDownloadPayload.ID, LogDownloadPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(HandshakeS2CPayload.ID, HandshakeS2CPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ShopDataS2CPayload.ID, ShopDataS2CPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ClanDataPayload.ID, ClanDataPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(QueueStatusPayload.ID, QueueStatusPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload.ID,
                cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload.CODEC);
        // 【作用】玩家近 10 次对局历史战绩包（S2C）：战绩页打开时按请求下发
        PayloadTypeRegistry.playS2C().register(MatchHistoryPayload.ID, MatchHistoryPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(PopupPayload.ID, PopupPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(BadgePayload.ID, BadgePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ClanHintsPayload.ID, ClanHintsPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MvpMusicPayload.ID, MvpMusicPayload.CODEC);
        // 【作用】投票 HUD 状态包（S2C，CS2 风格左侧滑入投票面板）：各投票发起/计票/结束广播
        PayloadTypeRegistry.playS2C().register(VoteHudPayload.ID, VoteHudPayload.CODEC);
        // 【作用】手雷系统 S2C（移植 CounterStrikeGrenades，阶段 1）：闪光爆闪广播 + 烟雾扩散方块广播
        PayloadTypeRegistry.playS2C().register(FlashBangExplodedPayload.ID, FlashBangExplodedPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(SmokeSpreadPayload.ID, SmokeSpreadPayload.CODEC);
        // 【作用】手雷系统 S2C（阶段 2）：燃烧类事件广播（落地起火/空中自爆/被烟雾熄灭）
        PayloadTypeRegistry.playS2C().register(FireGrenadePayload.ID, FireGrenadePayload.CODEC);
        // 【作用】手雷系统 S2C（阶段 3）：诱饵弹枪声广播（客户端定位实体后播枪声 + 枪口焰粒子）
        PayloadTypeRegistry.playS2C().register(DecoyShotPayload.ID, DecoyShotPayload.CODEC);

        PayloadTypeRegistry.playC2S().register(MatchActionPayload.ID, MatchActionPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ConfigUpdatePayload.ID, ConfigUpdatePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RequestConfigSyncPayload.ID, RequestConfigSyncPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(HandshakeC2SPayload.ID, HandshakeC2SPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ClanActionPayload.ID, ClanActionPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RequestQueueStatusPayload.ID, RequestQueueStatusPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RequestBadgePayload.ID, RequestBadgePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(BadgeKnownPayload.ID, BadgeKnownPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(SetFacePayload.ID, SetFacePayload.CODEC);
        PayloadTypeRegistry.playC2S().register(SetMvpMusicPayload.ID, SetMvpMusicPayload.CODEC);
        // 【作用】手雷投掷请求 C2S（移植 CounterStrikeGrenades）：客户端 ThrowActionHandler 发起
        PayloadTypeRegistry.playC2S().register(GrenadeThrownPayload.ID, GrenadeThrownPayload.CODEC);
        // 【作用】对局玩家主手物品上报 C2S（观察者 HUD 武器列数据源）：对局内客户端每秒上报
        PayloadTypeRegistry.playC2S().register(HeldItemPayload.ID, HeldItemPayload.CODEC);
        // 【作用】机器码上报 C2S（硬件指纹封禁数据源）：客户端 JOIN 发送、采集完成补发
        PayloadTypeRegistry.playC2S().register(MachineCodeC2SPayload.ID, MachineCodeC2SPayload.CODEC);

        // 【作用】手雷投掷接收器：校验手持物品类型与冷却后生成对应手雷实体并扣减数量（原版反作弊：不扣不减）
        ServerPlayNetworking.registerGlobalReceiver(GrenadeThrownPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> handleGrenadeThrown(payload, player));
        });

        // 【作用】主手物品上报接收器：仅对局红蓝成员可写入（观察者/局外直接忽略），转主线程处理；
        //        完整物品串（含数据组件）原样入会话，解析发生在观察者渲染端（与商店解析同规则）
        ServerPlayNetworking.registerGlobalReceiver(HeldItemPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理主手物品上报(C2S)", () -> {
                MatchSession session = MatchManager.getInstance().getPlayerSession(player.getUuid());
                if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED) return;
                session.recordHeldItem(player.getUuid(),
                        payload.itemString() == null ? "" : payload.itemString().trim());
            }));
        });

        // ===== C2S 接收器（服务端处理客户端请求） =====
        // 【作用】注册客户端→服务端（C2S）各数据包的编解码器与全局接收器，回调统一转服务端主线程执行
        // 【作用】C2S 对局操作（入队/退队/投票/购买/商店请求等）：转主线程执行 handleMatchAction
        //         所有回调体经 ModGuardian.run 包装：异常进入保护模式而非击穿崩溃；保护模式下整体跳过
        ServerPlayNetworking.registerGlobalReceiver(MatchActionPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理对局操作(C2S)", () -> handleMatchAction(payload, player)));
        });

        // 【作用】C2S 配置更新分片：转主线程重组，集齐后应用配置（handleConfigUpdatePart）
        ServerPlayNetworking.registerGlobalReceiver(ConfigUpdatePayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理配置更新(C2S)", () -> handleConfigUpdatePart(payload, player)));
        });

        ServerPlayNetworking.registerGlobalReceiver(RequestConfigSyncPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理配置同步请求(C2S)", () -> {
                // 限频：每玩家每秒最多 2 次，防止恶意客户端打满 CPU/带宽
                if (!tryAcquireSyncRequest(player.getUuid())) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.sync_rate_limited",
                            MAX_SYNC_REQUESTS_PER_SECOND), false);
                    return;
                }
                // 哈希比对：客户端缓存的配置哈希与服务端当前一致 → 仅回元数据包（更新 inUseMaps），
                // 省掉全量配置 JSON 下发；不一致（或客户端无缓存/旧版空载荷）→ 全量下发
                pendingConfigSyncs.remove(player.getUuid());
                String clientHash = payload.clientHash() == null ? "" : payload.clientHash();
                if (!clientHash.isEmpty() && clientHash.equals(getConfigHash())) {
                    sendConfigMeta(player);
                } else {
                    sendConfigSync(player);
                }
            }));
        });

        // 握手：客户端对服务端主动请求的应答，收到即视为已响应（版本校验由客户端本地完成）
        ServerPlayNetworking.registerGlobalReceiver(HandshakeC2SPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理握手应答(C2S)", () -> {
                pendingHandshakes.remove(player.getUuid());
                if (!getModVersion().equals(payload.clientVersion())) {
                    Cssf.LOGGER.warn("[CSSF - Network] Handshake version mismatch: client {}, server {}",
                            payload.clientVersion(), getModVersion());
                }
            }));
        });

        // 【作用】机器码上报接收器：缓存玩家硬件指纹并做封禁校验（命中封禁名单即断开连接），
        //        空串（未装模组/采集失败/未就绪）仅登记为无机器码玩家，不影响正常游戏
        ServerPlayNetworking.registerGlobalReceiver(MachineCodeC2SPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理机器码上报(C2S)", () ->
                    MachineCodeManager.getInstance().registerCode(player, payload.machineCode())));
        });

        // ===== 战队操作 / 队列状态请求 / 徽标缺失请求 =====
        ServerPlayNetworking.registerGlobalReceiver(ClanActionPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理战队操作(C2S)", () -> handleClanActionMaybeChunked(payload, player)));
        });

        ServerPlayNetworking.registerGlobalReceiver(RequestBadgePayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理徽标补发请求(C2S)", () -> {
                Clan clan = ClanManager.getInstance().getClanByBadgeId(payload.badgeId());
                // URL 徽标不走势片下发通道（客户端直接拿 URL 自行下载）
                if (clan != null && !ClanManager.isBadgeUrl(clan.getBadgeBase64())) {
                    sendBadgeParts(player, clan.getBadgeId(), clan.getBadgeBase64());
                }
            }));
        });

        // 【作用】客户端徽标缓存上报：把客户端磁盘已有的徽标 id 加入其"已下发"集合，
        //        后续 MINE/DETAIL 引用这些徽标时跳过分片重发（省带宽）；非法 id 静默忽略
        ServerPlayNetworking.registerGlobalReceiver(BadgeKnownPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理徽标缓存上报(C2S)", () -> {
                Set<String> sent = sentBadges.computeIfAbsent(player.getUuid(), k -> ConcurrentHashMap.newKeySet());
                int accepted = 0;
                for (String id : payload.badgeIds().split(",")) {
                    if (!BadgePayload.isValidBadgeId(id)) continue;
                    if (accepted >= BadgeKnownPayload.MAX_IDS) break;
                    sent.add(id);
                    accepted++;
                }
            }));
        });

        // 【作用】客户端设置/清除自己的头像：校验后落盘，并同步档案、战队成员列表与队列快照
        ServerPlayNetworking.registerGlobalReceiver(SetFacePayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理头像设置(C2S)", () -> handleSetFace(payload, player)));
        });

        // 【作用】客户端选择/清除自己的 MVP 音乐：校验后写入档案并同步自己的档案（个性化页回显）
        ServerPlayNetworking.registerGlobalReceiver(SetMvpMusicPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理MVP音乐设置(C2S)", () -> handleSetMvpMusic(payload, player)));
        });

        ServerPlayNetworking.registerGlobalReceiver(RequestQueueStatusPayload.ID, (payload, context) -> {
            ServerPlayerEntity player = context.player();
            if (player == null) return;
            context.server().execute(() -> ModGuardian.run("处理队列状态订阅(C2S)", () -> {
                UUID uuid = player.getUuid();
                if (payload.subscribe()) {
                    // 加入订阅集并立即回发一次快照；之后队列变化时服务端主动推送
                    queueStatusSubscribers.add(uuid);
                    ServerPlayNetworking.send(player, new QueueStatusPayload(
                            QueueManager.getInstance().buildQueueStatusJson(player)));
                } else {
                    queueStatusSubscribers.remove(uuid);
                }
            }));
        });

        // 注意：OpenConfigScreenPayload 是 S2C，服务端不注册接收器，客户端注册。

        // ===== 玩家加入事件：服务端主动发起握手 =====
        // （履历同步/背包恢复统一由 EventListener 的 JOIN 处理；配置同步在此做哈希握手：
        //   先发小包元数据（哈希 + inUseMaps），客户端磁盘缓存哈希一致则回报哈希、
        //   服务端跳过全量下发，省掉重连玩家的大 JSON 重复传输）
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                ModGuardian.run("玩家加入握手(网络)", () -> {
            ServerPlayerEntity player = handler.getPlayer();
            sendHandshakeRequest(player);
            pendingHandshakes.put(player.getUuid(), 0);
            // 配置哈希握手：登记待回应并发出首包元数据；超时未回应由 tickHandshake 兜底全量下发
            pendingConfigSyncs.put(player.getUuid(), System.currentTimeMillis());
            sendConfigMeta(player);
            // 战队名提示：推送全服战队名+成员名快照（客户端 Tab 补全数据源，见 CommandHintCache）
            sendClanHints(player);
            // 刷新战队成员显示名（支持离线后按名踢出/展示）
            ClanManager.getInstance().updateMemberName(player.getUuid(), player.getName().getString());
            // 带宽统计：向连接管线最外侧注入出/入站字节计数器（统计线路字节，含原版与模组全部流量）
            //（connection/channel 字段在 yarn 映射下为 protected/private，经 Mixin 访问器读取）
            var connection = ((ServerCommonNetworkHandlerAccessor) handler).cssf$getConnection();
            var pipeline = ((ClientConnectionAccessor) connection).cssf$getChannel().pipeline();
            if (pipeline.get("cssf_bw_out") == null) {
                pipeline.addFirst("cssf_bw_out", new BandwidthTracker.OutboundCounter());
            }
            if (pipeline.get("cssf_bw_in") == null) {
                pipeline.addFirst("cssf_bw_in", new BandwidthTracker.InboundCounter());
            }
        }));

        // 断线清理：分包重组缓冲与限频状态、队列状态订阅、徽标上传缓冲/已发集合、配置哈希握手状态
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                ModGuardian.run("玩家断线清理(网络)", () -> {
            UUID uuid = handler.getPlayer().getUuid();
            clearPendingConfigUpdate(uuid);
            syncRequestWindows.remove(uuid);
            queueStatusSubscribers.remove(uuid);
            pendingBadgeUploads.remove(uuid);
            sentBadges.remove(uuid);
            lastHudSent.remove(uuid); // 重连后客户端 HUD 状态已重置，首包必须重发
            pendingConfigSyncs.remove(uuid);
        }));

        Cssf.LOGGER.info("[CSSF - Network] Registered network handlers");
    }

    // ==================== 战队 ====================

    /**
     * 【作用】构建战队名提示 JSON（{"战队名":["成员1",...], ...}）：全服全部战队名与成员名，
     *         供客户端 Tab 补全（/cssf data get|edit|delete clan）。
     * 【被谁使用】sendClanHints / broadcastClanHints。
     */
    private static String buildClanHintsJson() {
        JsonObject root = new JsonObject();
        for (Clan clan : ClanManager.getInstance().getAllClans()) {
            JsonArray members = new JsonArray();
            for (Clan.Member m : clan.getMembers()) members.add(m.getName());
            root.add(clan.getName(), members);
        }
        return GSON.toJson(root);
    }

    /** 【作用】向单个玩家发送战队名提示快照（玩家 JOIN 时调用）。 */
    public static void sendClanHints(ServerPlayerEntity player) {
        ServerPlayNetworking.send(player, new ClanHintsPayload(buildClanHintsJson()));
    }

    /**
     * 【作用】向全服在线玩家广播战队名提示快照（战队任何变更落盘时由 ClanManager.save 触发），
     *         保证客户端 CommandHintCache 与服务端数据一致。
     * 【被谁使用】ClanManager#save（各战队变更点）、NetworkHandler JOIN（对新玩家单独 send）。
     */
    public static void broadcastClanHints() {
        var server = Cssf.getServer();
        if (server == null) return;
        ClanHintsPayload payload = new ClanHintsPayload(buildClanHintsJson());
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(p, payload);
        }
    }

    // 徽标分片上传缓冲（C2S）：玩家 → 未集齐的徽标分片
    private static final Map<UUID, BadgeUploadBuf> pendingBadgeUploads = new ConcurrentHashMap<>();
    // 已完整下发过分片的徽标（S2C）：玩家 → badgeId 集合（内容寻址，同一徽标不重复下发）
    private static final Map<UUID, Set<String>> sentBadges = new ConcurrentHashMap<>();

    /** C2S 徽标分片上传缓冲 */
    private static final class BadgeUploadBuf {
        ClanActionPayload.ClanAction action;
        String text1, text2;
        int number;
        int totalParts;
        int receivedCount;
        final String[] parts;
        int accumulatedChars;

        BadgeUploadBuf(int totalParts) {
            this.totalParts = totalParts;
            this.parts = new String[totalParts];
        }
    }

    /**
     * C2S 大徽标分片上传：totalParts>1 时先缓存分片（只有最后一片触发执行），
     * 集齐后拼接为单片 payload 走正常处理。防护与配置同步分片一致：
     * totalParts ∈ [1,2]、partIndex 越界拒绝、累计大小上限、新序列覆盖旧序列。
     */
    private static void handleClanActionMaybeChunked(ClanActionPayload payload, ServerPlayerEntity player) {
        if (payload.badgeTotalParts() <= 1) {
            handleClanAction(payload, player);
            return;
        }
        UUID uuid = player.getUuid();
        int total = payload.badgeTotalParts();
        int index = payload.badgePartIndex();
        if (total > ClanActionPayload.MAX_TOTAL_PARTS || index < 0 || index >= total) {
            Cssf.LOGGER.warn("[CSSF - Network] Invalid badge upload chunk (index={}, total={}) from {}",
                    index, total, player.getName().getString());
            pendingBadgeUploads.remove(uuid);
            return;
        }
        BadgeUploadBuf buf = pendingBadgeUploads.get(uuid);
        // 新序列（第 0 片）或元数据不匹配时重置缓冲
        if (buf == null || index == 0
                || buf.totalParts != total || buf.action != payload.action()
                || !Objects.equals(buf.text1, payload.text1()) || !Objects.equals(buf.text2, payload.text2())
                || buf.number != payload.number()) {
            buf = new BadgeUploadBuf(total);
            buf.action = payload.action();
            buf.text1 = payload.text1();
            buf.text2 = payload.text2();
            buf.number = payload.number();
            pendingBadgeUploads.put(uuid, buf);
        }
        if (buf.parts[index] == null) {
            buf.parts[index] = payload.badge();
            buf.receivedCount++;
            buf.accumulatedChars += payload.badge().length();
            if (buf.accumulatedChars > ClanManager.MAX_BADGE_LENGTH) {
                pendingBadgeUploads.remove(uuid);
                Cssf.LOGGER.warn("[CSSF - Network] Badge upload exceeds size limit from {}", player.getName().getString());
                return;
            }
        }
        if (buf.receivedCount == total) {
            pendingBadgeUploads.remove(uuid);
            StringBuilder sb = new StringBuilder(buf.accumulatedChars);
            for (String part : buf.parts) sb.append(part);
            handleClanAction(ClanActionPayload.single(buf.action, buf.text1, buf.text2, sb.toString(), buf.number), player);
        }
    }

    /**
     * 【作用】处理战队操作请求（C2S，客户端→服务端）：按 action 分发到 ClanManager（增删改/加入/踢人/转让等），成功则回弹窗与最新 MINE 数据，失败回错误提示。
     * 【被谁使用】NetworkHandler 内部：ClanActionPayload 接收器（经 handleClanActionMaybeChunked 分片重组后调用，服务端主线程）。
     */
    private static void handleClanAction(ClanActionPayload payload, ServerPlayerEntity player) {
        ClanManager clans = ClanManager.getInstance();
        String err;
        switch (payload.action()) {
            case REQUEST_LIST -> sendClanData(player, "LIST", buildClanListJson(payload.text1()));
            case REQUEST_MINE -> sendMine(player);
            case REQUEST_DETAIL -> {
                Clan clan = clans.getClan(payload.text1());
                sendDetail(player, clan);
            }
            case CREATE -> {
                err = clans.create(player, payload.text1(), payload.text2(), payload.badge(), payload.number());
                if (err == null) {
                    sendPopup(player, LangUtil.trs("cssf.msg.network.clan_create_ok", payload.text1().trim()));
                    sendMine(player);
                } else {
                    deliverMessage(player, err);
                }
            }
            case JOIN -> {
                err = clans.join(player, payload.text1());
                if (err == null) {
                    sendPopup(player, LangUtil.trs("cssf.msg.network.clan_join_ok", payload.text1().trim()));
                    sendMine(player);
                } else {
                    deliverMessage(player, err);
                }
            }
            case LEAVE -> {
                err = clans.leave(player);
                if (err == null) {
                    sendPopup(player, LangUtil.trs("cssf.msg.network.clan_left"));
                    sendMine(player);
                } else {
                    deliverMessage(player, err);
                }
            }
            case DISBAND -> {
                err = clans.disband(player);
                if (err == null) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.clan_disbanded"), false);
                    sendMine(player);
                } else {
                    player.sendMessage(Text.literal(err), false);
                }
            }
            case TRANSFER -> {
                err = clans.transfer(player, payload.text1());
                if (err == null) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.clan_transfer_ok", payload.text1().trim()), false);
                    sendMine(player);
                } else {
                    player.sendMessage(Text.literal(err), false);
                }
            }
            case KICK -> {
                err = clans.kick(player, payload.text1());
                if (err == null) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.clan_kick_ok", payload.text1().trim()), false);
                    sendMine(player);
                } else {
                    deliverMessage(player, err);
                }
            }
            case EDIT -> {
                err = clans.edit(player, payload.text1(), payload.text2(), payload.badge(), payload.number());
                if (err == null) {
                    sendPopup(player, LangUtil.trs("cssf.msg.network.clan_edit_ok"));
                    sendMine(player);
                } else {
                    deliverMessage(player, err);
                }
            }
        }
    }

    /** 发送我的战队状态：徽标分片（如未发过）先行，随后 MINE JSON（badge 字段为 badgeId） */
    private static void sendMine(ServerPlayerEntity player) {
        Clan clan = ClanManager.getInstance().getClanByPlayer(player.getUuid());
        sendBadgeIfMissing(player, clan);
        sendClanData(player, "MINE", buildClanMineJson(player));
    }

    /** 发送战队详情：徽标分片（如未发过）先行，随后 DETAIL JSON；clan 为 null 时回未找到 */
    private static void sendDetail(ServerPlayerEntity player, Clan clan) {
        if (clan == null) {
            sendClanData(player, "DETAIL", "{\"found\":false}");
        } else {
            sendBadgeIfMissing(player, clan);
            sendClanData(player, "DETAIL", buildClanJson(clan, true));
        }
    }

    /** 徽标尚未向该玩家下发过时发送全部分片（内容寻址，同一徽标只发一次） */
    private static void sendBadgeIfMissing(ServerPlayerEntity player, Clan clan) {
        if (clan == null || clan.getBadgeBase64().isEmpty()) return;
        // URL 徽标由客户端直接从 clan JSON 中的 URL 自行下载，不走服务器带宽
        if (ClanManager.isBadgeUrl(clan.getBadgeBase64())) return;
        String badgeId = clan.getBadgeId();
        Set<String> sent = sentBadges.computeIfAbsent(player.getUuid(), k -> ConcurrentHashMap.newKeySet());
        if (!sent.add(badgeId)) return;
        // 48KiB 上限生效前存储的遗留超大徽标不再下发（sent 已标记，仅警告一次）；
        // 队长编辑战队更换徽标后自动恢复
        if (clan.getBadgeBase64().length() > ClanManager.MAX_BADGE_LENGTH) {
            Cssf.LOGGER.warn("[CSSF - Network] Skipped oversized legacy badge of clan {} ({} chars > {}), ask the leader to re-upload",
                    clan.getName(), clan.getBadgeBase64().length(), ClanManager.MAX_BADGE_LENGTH);
            return;
        }
        sendBadgeParts(player, badgeId, clan.getBadgeBase64());
    }

    /** 按每片 ≤30000 字符拆分下发徽标（TCP 保序，客户端收齐后再收到引用该 id 的 JSON） */
    private static void sendBadgeParts(ServerPlayerEntity player, String badgeId, String badgeBase64) {
        if (badgeBase64 == null || badgeBase64.isEmpty()) return;
        int total = (badgeBase64.length() + BadgePayload.MAX_PART_CHARS - 1) / BadgePayload.MAX_PART_CHARS;
        for (int i = 0; i < total; i++) {
            int from = i * BadgePayload.MAX_PART_CHARS;
            int to = Math.min(from + BadgePayload.MAX_PART_CHARS, badgeBase64.length());
            ServerPlayNetworking.send(player, new BadgePayload(badgeId, i, total, badgeBase64.substring(from, to)));
        }
    }

    // 发送战队数据包（S2C ClanDataPayload）：kind 为 LIST/MINE/DETAIL，json 为对应负载
    private static void sendClanData(ServerPlayerEntity player, String kind, String json) {
        ServerPlayNetworking.send(player, new ClanDataPayload(kind, json));
    }

    /**
     * 【作用】弹窗通知（Popup）：客户端在当前界面内弹出对话框（无界面回退聊天栏承载），
     *         模态提示——需要玩家确认的操作结果用此通道。
     * 【被谁使用】本类内部（战队/头像/MVP 音乐/配置保存提示）、QueueManager（已在队列提示）、
     *           deliverMessage 的 "POPUP:" 前缀路由。仅服务端。
     */
    public static void sendPopup(ServerPlayerEntity player, String message) {
        ServerPlayNetworking.send(player, new PopupPayload(message));
    }

    /**
     * 【作用】Toast 通知：客户端屏幕右上提示栏（非模态、不打断操作）。
     *         经 PopupPayload 的 "TOAST:" 前缀通道下发，客户端接收器剥离前缀转 ToastManager.show。
     * 【被谁使用】QueueManager（离开队列/已在队列提示）、deliverMessage 的 "TOAST:" 前缀路由。仅服务端。
     */
    public static void sendToast(ServerPlayerEntity player, String message) {
        ServerPlayNetworking.send(player, new PopupPayload("TOAST:" + message));
    }

    /**
     * 队列发生变化时由 QueueManager 调用：向所有订阅者（"队列"页打开的玩家）推送最新快照。
     * 事件驱动——只在变化时发包，替代客户端每秒轮询。
     */
    public static void pushQueueStatusToSubscribers() {
        var server = Cssf.getServer();
        if (server == null || queueStatusSubscribers.isEmpty()) return;
        for (UUID uuid : queueStatusSubscribers) {
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
            if (p != null) {
                ServerPlayNetworking.send(p, new QueueStatusPayload(
                        QueueManager.getInstance().buildQueueStatusJson(p)));
            }
        }
    }

    /**
     * 【作用】向单个玩家推送其战队状态（MINE，S2C ClanDataPayload）；玩家不在线则跳过。
     * 【被谁使用】ClanManager（战队成员变动/编辑后同步在线成员客户端）。
     */
    public static void sendClanMineTo(UUID playerUuid) {
        var server = Cssf.getServer();
        if (server == null) return;
        ServerPlayerEntity p = server.getPlayerManager().getPlayer(playerUuid);
        if (p != null) {
            sendMine(p);
        }
    }

    /**
     * 【作用】按内容路由消息：携带 "POPUP:" 前缀的消息走弹窗（{@link #sendPopup}），
     * 携带 "TOAST:" 前缀的消息走客户端顶部提示栏（Toast，{@link #sendToast}，前缀原样下发由客户端剥离），
     * 其余走聊天栏。专用于"消息内容/前缀由调用链动态产生"的场景（如 ClanManager 校验方法
     * 返回带前缀的结果串、HUDTEST 调试通道）——调用方已知提示类型时应直接用
     * {@link #sendPopup} / {@link #sendToast}，无需构造前缀字符串。
     * 【被谁使用】本类内部 handleClanAction（战队操作失败提示，前缀来自 ClanManager 返回值）、
     *           ModCommands（hud_test 的 HUDTEST 调试通道）。仅服务端。
     */
    public static void deliverMessage(ServerPlayerEntity player, String message) {
        if (message != null && message.startsWith("POPUP:")) {
            sendPopup(player, message.substring(6));
        } else if (message != null && message.startsWith("TOAST:")) {
            sendToast(player, message.substring(6));
        } else if (message != null && message.startsWith("HUDTEST:")) {
            // 调试通道原样下发（含前缀），客户端 PopupPayload 接收器按前缀转 HUD 调试开关
            sendPopup(player, message);
        } else {
            player.sendMessage(Text.literal(message), false);
        }
    }

    /** 我的战队状态：{"inClan":bool, "clan":{...含成员列表}}（注意必须带 inClan 字段，客户端据此切换已加入视图） */
    private static String buildClanMineJson(ServerPlayerEntity player) {
        Clan clan = ClanManager.getInstance().getClanByPlayer(player.getUuid());
        if (clan == null) return "{\"inClan\":false}";
        JsonObject root = new JsonObject();
        root.addProperty("inClan", true);
        root.add("clan", buildClanObject(clan, true));
        return GSON.toJson(root);
    }

    /** 战队列表：query 为空时随机取 10 条，否则按名称/缩写/队长搜索：{"clans":[...]} */
    private static String buildClanListJson(String query) {
        List<Clan> clanList = (query == null || query.isBlank())
                ? ClanManager.getInstance().getRandomClans()
                : ClanManager.getInstance().search(query);
        JsonObject root = new JsonObject();
        JsonArray arr = new JsonArray();
        for (Clan clan : clanList) {
            JsonObject o = new JsonObject();
            o.addProperty("name", clan.getName());
            o.addProperty("abbr", clan.getAbbreviation());
            o.addProperty("leaderName", leaderName(clan));
            o.addProperty("memberCount", clan.getMembers().size());
            o.addProperty("limit", clan.getMemberLimit());
            arr.add(o);
        }
        root.add("clans", arr);
        return GSON.toJson(root);
    }

    /** 战队详情：{"found":true,"clan":{name,abbr,badge,leaderName,memberCount,limit,members:[...]}} */
    private static String buildClanJson(Clan clan, boolean withBadge) {
        JsonObject root = new JsonObject();
        root.addProperty("found", true);
        root.add("clan", buildClanObject(clan, withBadge));
        return GSON.toJson(root);
    }

    /** 战队对象：{name,abbr,badge?,leaderName,memberCount,limit,members:[{name,isLeader,online,matchState}]}；
     *  badge 字段：URL 徽标直接携带 URL（客户端自行下载，不占服务器带宽）；base64 徽标携带
     *  内容寻址 id（8 字符小写 hex，MurmurHash3 32 位），完整 base64 由 BadgePayload 分片单独下发 */
    private static JsonObject buildClanObject(Clan clan, boolean withBadge) {
        JsonObject c = new JsonObject();
        c.addProperty("name", clan.getName());
        c.addProperty("abbr", clan.getAbbreviation());
        if (withBadge && !clan.getBadgeBase64().isEmpty()) {
            c.addProperty("badge", ClanManager.isBadgeUrl(clan.getBadgeBase64())
                    ? clan.getBadgeBase64() : clan.getBadgeId());
        }
        c.addProperty("leaderName", leaderName(clan));
        c.addProperty("memberCount", clan.getMembers().size());
        c.addProperty("limit", clan.getMemberLimit());
        JsonArray members = new JsonArray();
        for (Clan.Member m : clan.getMembers()) {
            JsonObject mo = new JsonObject();
            mo.addProperty("name", m.getName());
            mo.addProperty("isLeader", m.getUuid().equals(clan.getLeader()));
            UUID memberUuid = parseUuidOrNull(m.getUuid());
            mo.addProperty("online", memberUuid != null && isOnline(memberUuid));
            // 匹配状态："" = 空闲，否则 "地图显示名-模式名"（快速匹配为 "快速匹配-模式名"）
            mo.addProperty("matchState", memberUuid == null ? "" : QueueManager.getInstance().matchStateOf(memberUuid));
            // 头像绑定（个性化设置，档案文件 avatarType/avatarId 字段）：只下发绑定，
            // 图片由各客户端自行获取；无档案/未绑定为空串
            PlayerProfile memberProfile = memberUuid == null ? null : PlayerDataManager.getInstance().getProfile(memberUuid);
            mo.addProperty("avatarType", memberProfile == null ? "" : memberProfile.getAvatarType());
            mo.addProperty("avatarId", memberProfile == null ? "" : memberProfile.getAvatarId());
            members.add(mo);
        }
        c.add("members", members);
        return c;
    }

    // 解析 UUID 字符串，非法格式返回 null
    private static UUID parseUuidOrNull(String uuid) {
        try {
            return UUID.fromString(uuid);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // 判断指定 UUID 的玩家当前是否在线
    private static boolean isOnline(UUID uuid) {
        var server = Cssf.getServer();
        return server != null && server.getPlayerManager().getPlayer(uuid) != null;
    }

    // 查找战队队长成员名，找不到返回 "?"
    private static String leaderName(Clan clan) {
        for (Clan.Member m : clan.getMembers()) {
            if (m.getUuid().equals(clan.getLeader())) return m.getName();
        }
        return "?";
    }

    /**
     * 【作用】处理客户端设置/清除头像绑定请求（C2S SetFacePayload）：校验并写入玩家档案
     *         （config/cssf/data/players/<uuid>.json 的 avatarType/avatarId 字段，进服已建档），
     *         随后同步三处展示点——自己的档案（履历页）、所在战队全部成员的 MINE 数据
     *         （成员列表头像广播给战队内所有玩家）、自己的队列快照（队列页徽标右侧头像）。
     *         服务端只存/发绑定，图片由各客户端自行获取。
     * 【被谁使用】NetworkHandler 内部：SetFacePayload 接收器（服务端主线程）。
     */
    private static void handleSetFace(SetFacePayload payload, ServerPlayerEntity player) {
        String type = payload.avatarType() == null ? "" : payload.avatarType().trim().toLowerCase();
        String id = payload.avatarId() == null ? "" : payload.avatarId().trim();
        String err = PlayerDataManager.getInstance().setAvatarBinding(player.getUuid(), type, id);
        if (err != null) {
            deliverMessage(player, err);
            return;
        }
        sendPopup(player, type.isEmpty() ? LangUtil.trs("cssf.msg.network.avatar_cleared")
                : LangUtil.trs("cssf.msg.network.avatar_updated"));
        // 同步三处展示点（档案/战队成员列表/队列页），与管理员命令编辑头像共用同一同步逻辑
        syncAvatarBinding(player.getUuid());
    }

    /**
     * 【作用】处理客户端选择/清除自己的 MVP 音乐（C2S SetMvpMusicPayload）：校验后写入玩家档案
     *         （mvpMusicName 字段），随后重发自己的档案让个性化页回显最新选择。
     * 【被谁使用】NetworkHandler 内部：SetMvpMusicPayload 接收器（服务端主线程）。
     */
    private static void handleSetMvpMusic(SetMvpMusicPayload payload, ServerPlayerEntity player) {
        String musicName = payload.musicName() == null ? "" : payload.musicName().trim();
        String err = PlayerDataManager.getInstance().setMvpMusic(player.getUuid(), musicName);
        if (err != null) {
            deliverMessage(player, err);
            return;
        }
        sendPopup(player, musicName.isEmpty() ? LangUtil.trs("cssf.msg.network.mvpmusic_cleared")
                : LangUtil.trs("cssf.msg.network.mvpmusic_saved"));
        sendPlayerProfile(player);
    }

    /**
     * 【作用】玩家头像绑定变更后，向目标玩家（在线时）同步三处展示点：
     *         自己的档案（履历页头像，绑定随档案序列化下发）、所在战队全部成员的 MINE
     *         （成员列表展示全成员头像）、自己的队列快照（队列页徽标右侧头像）；
     *         目标不在线则跳过（绑定已随档案落盘，进服自动读取最新值）。
     * 【被谁使用】handleSetFace（客户端 SET_FACE 请求成功后）、
     *           ModCommands（/cssf data edit player ... avatar 管理员修改头像后调用）。
     */
    public static void syncAvatarBinding(UUID uuid) {
        var server = Cssf.getServer();
        if (server == null) return;
        ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
        if (player == null) return;
        // 同步自己的档案（履历页头像，绑定随档案序列化下发）
        sendPlayerProfile(player);
        // 战队成员列表展示全成员头像：推 MINE 给本战队所有在线成员（含自己），刷新成员绑定字段
        Clan clan = ClanManager.getInstance().getClanByPlayer(uuid);
        if (clan != null) {
            for (Clan.Member m : clan.getMembers()) {
                UUID memberUuid = parseUuidOrNull(m.getUuid());
                if (memberUuid != null) sendClanMineTo(memberUuid);
            }
        }
        // 队列页"战队徽标右侧"头像：向本人重发一份最新队列快照（头像变化本身不触发队列推送）
        ServerPlayNetworking.send(player, new QueueStatusPayload(
                QueueManager.getInstance().buildQueueStatusJson(player)));
    }

    /**
     * 【作用】处理对局操作请求（C2S，客户端→服务端）：加入/快速匹配/退出队列、踢人投票、档案请求、竞技局内商店查询与购买等动作分发到各 Manager。
     * 【被谁使用】NetworkHandler 内部：MatchActionPayload 接收器（服务端主线程）。
     */
    private static void handleMatchAction(MatchActionPayload payload, ServerPlayerEntity player) {
        switch (payload.action()) {
            case JOIN_QUEUE -> {
                String mapId = payload.mapName();
                int team = payload.team();
                if (mapId == null || mapId.isEmpty()) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.invalid_map"), false);
                    return;
                }
                // 客户端可注入任意整数，非法队伍值按无偏好处理
                if (team != 1 && team != 2) {
                    team = 0;
                }
                // 模式由玩家加入队列时主动选择，放在第 4 个字段（target）传递；
                // 空/非法值由 QueueManager 按竞技模式兜底
                QueueManager.getInstance().joinQueue(player, mapId, team, payload.target());
            }
            case JOIN_QUICK -> {
                // 快速匹配专用动作：不再以 "quick" 伪地图 ID 复用 JOIN_QUEUE，
                // 消除与真实地图 ID "quick" 的冲突；模式仍在 target 字段传递
                QueueManager.getInstance().joinQuickQueue(player, payload.target());
            }
            case LEAVE_QUEUE -> QueueManager.getInstance().leaveQueue(player);
            case VOTE_YES -> {
                // 有对局 → 对局投票；无对局 → 静默忽略（开局投票已由匹配成功确认流程替代）
                MatchSession voteSession = MatchManager.getInstance().getPlayerSession(player.getUuid());
                if (voteSession == null) {
                    return;
                } else if (VoteManager.getInstance().hasActiveVote(voteSession.getSessionId())) {
                    VoteManager.getInstance().handleVote(player, true);
                } else if (voteSession.isNameTagsVoteActive()) {
                    MatchManager.getInstance().handleNameTagsVote(voteSession, player, true);
                } else {
                    VoteManager.getInstance().handleVote(player, true);
                }
            }
            case VOTE_NO -> {
                MatchSession voteSession = MatchManager.getInstance().getPlayerSession(player.getUuid());
                if (voteSession == null) {
                    return;
                } else if (VoteManager.getInstance().hasActiveVote(voteSession.getSessionId())) {
                    VoteManager.getInstance().handleVote(player, false);
                } else if (voteSession.isNameTagsVoteActive()) {
                    MatchManager.getInstance().handleNameTagsVote(voteSession, player, false);
                } else {
                    VoteManager.getInstance().handleVote(player, false);
                }
            }
            case REQUEST_PROFILE -> PlayerDataManager.getInstance().syncProfileToPlayer(player);
            case REQUEST_HISTORY -> sendMatchHistory(player);
            case REQUEST_LEADERBOARD -> sendLeaderboard(player);
            case MATCH_READY_TEAM ->
                    // 匹配成功流程第二步回包：提交偏爱队伍（target="T"/"CT"/"NONE"）
                    cn.woshiikun_1145.mcmod.choco.cssf.match.MatchStartFlow.getInstance()
                            .handleTeam(player, payload.target());
            case MATCH_READY_VOTE ->
                    // 匹配成功流程第三步回包：名牌显示投票（target="SHOW"/"HIDE"，不回包=弃票）
                    cn.woshiikun_1145.mcmod.choco.cssf.match.MatchStartFlow.getInstance()
                            .handleVote(player, payload.target());
            case MATCH_READY_START_VOTE ->
                    // 开局投票回包（人满后弹窗询问是否立刻开局，target="YES"/"NO"，超时按反对）
                    cn.woshiikun_1145.mcmod.choco.cssf.match.MatchStartFlow.getInstance()
                            .handleStartVote(player, payload.target());
            case MATCH_READY_WEATHER ->
                    // 天气投票回包（地图配置了天气时的开局流程插入步，target="USE"/"SKIP"/"ABSTAIN"，超时按弃权）
                    cn.woshiikun_1145.mcmod.choco.cssf.match.MatchStartFlow.getInstance()
                            .handleWeather(player, payload.target());
            case REFUND_ITEM -> {
                // 商店撤回：撤销本人对指定商品的最近一次购买（mapName=商品平铺索引的十进制字符串，
                // -1 = 拆弹装备）。收回物品 + 返款；校验与物品收回全部在服务端。
                MatchSession refundSession = MatchManager.getInstance().getPlayerSession(player.getUuid());
                MapConfig refundMap = refundSession == null
                        ? null : ConfigManager.getInstance().getMap(refundSession.getMapName());
                if (refundSession == null || refundSession.getPhase() == MatchSession.GamePhase.ENDED
                        || refundMap == null || !refundMap.isBombMap()) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.refund_not_allowed"), false);
                    return;
                }
                int refundTarget;
                try {
                    refundTarget = Integer.parseInt(payload.mapName());
                } catch (NumberFormatException e) {
                    refundTarget = -2; // 非法索引：无对应记录，走"无可撤回记录"提示
                }
                // 无论成败都重发商店数据：余额/撤回标记以服务端为准刷新客户端
                EconomyManager.getInstance().refundPurchase(player, refundSession, refundMap, refundTarget);
                sendShopData(player, refundSession);
            }
            case BUY_ITEM -> {
                MatchSession buySession = MatchManager.getInstance().getPlayerSession(player.getUuid());
                if (buySession == null || buySession.getPhase() == MatchSession.GamePhase.ENDED) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.buy_not_in_match"), false);
                    return;
                }
                try {
                    int itemIndex = Integer.parseInt(payload.mapName());
                    MapConfig buyMap = ConfigManager.getInstance().getMap(buySession.getMapName());
                    boolean success;
                    if (buyMap != null && buyMap.isBombMap()) {
                        // 爆破图：走经济系统（购买窗口 + 余额扣费 + 拆弹器所有权）
                        success = EconomyManager.getInstance().tryPurchase(player, buySession, buyMap, itemIndex);
                    } else if (buySession.isCompetitive()) {
                        // 死亡竞赛图：维持免费发放
                        success = InventoryManager.getInstance().givePurchasedItem(player, itemIndex);
                        if (success) {
                            player.sendMessage(LangUtil.tr("cssf.msg.network.buy_ok"), false);
                        } else {
                            player.sendMessage(LangUtil.tr("cssf.msg.network.buy_fail"), false);
                        }
                    } else {
                        player.sendMessage(LangUtil.tr("cssf.msg.network.buy_competitive_only"), false);
                        return;
                    }
                    // 购买成功后重发商店数据（爆破图刷新余额；死亡竞赛图无变化仅作兜底同步）
                    if (success) {
                        sendShopData(player, buySession);
                    }
                } catch (NumberFormatException e) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.invalid_item_index"), false);
                }
            }
            case REQUEST_SHOP -> {
                // 按玩家所在地图下发商店数据：死亡竞赛图仅竞技模式可购；爆破图休闲/竞技均可（走经济系统）
                MatchSession session = MatchManager.getInstance().getPlayerSession(player.getUuid());
                if (session == null || session.getPhase() == MatchSession.GamePhase.ENDED) {
                    ServerPlayNetworking.send(player, ShopDataS2CPayload.create(
                            false, false, false, 0, false, 0, false, List.of()));
                    return;
                }
                sendShopData(player, session);
            }
            case PLANT_BOMB -> BombInteractionManager.getInstance().setPlanting(player, "start".equals(payload.target()));
            case DEFUSE_BOMB -> BombInteractionManager.getInstance().setDefusing(player, "start".equals(payload.target()));
            case JOIN_SPECTATE ->
                    // 观战对局：作为观察者加入进行中对局（target=对局 sessionId；互斥校验在 MatchManager 内）
                    cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager.getInstance()
                            .joinAsSpectator(player, payload.target() == null ? "" : payload.target().trim());
            case SELECT_TEAM -> {
                int team = payload.team();
                if (team == 1 || team == 2) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.team_selected",
                            team == 1 ? LangUtil.trs("cssf.msg.network.team_red")
                                    : LangUtil.trs("cssf.msg.network.team_blue")), false);
                }
            }
            default -> Cssf.LOGGER.debug("[CSSF - Network] Unknown action: {} from {}", payload.action(), player.getName());
        }
    }

    /**
     * 【作用】向单玩家下发匹配成功两步确认流程包（阶段推进/流程结束）。
     * 【被谁使用】MatchStartFlow（TEAM/NAMETAGS/DONE 各阶段广播）。仅服务端。
     */
    public static void sendMatchReady(ServerPlayerEntity player,
                                      cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload payload) {
        ServerPlayNetworking.send(player, payload);
    }

    /**
     * 【作用】向单玩家下发商店数据（REQUEST_SHOP 响应与 BUY_ITEM 成功后订阅制推送共用）：
     *         爆破图组装 1+4 列（第 1 列固定"装备"列：CT 首项为拆弹装备，其后为地图可配置
     *         附加商品；第 2~5 列为分类列）；死亡竞赛图组装 5 列分类网格（免费发放）。
     *         分类列未配置时回退旧版平铺 shopItems 单列。仅服务端。
     * 【被谁使用】handleMatchAction 的 REQUEST_SHOP/BUY_ITEM 分支、sendShopDataToTeam。
     */
    public static void sendShopData(ServerPlayerEntity player, MatchSession session) {
        MapConfig map = ConfigManager.getInstance().getMap(session.getMapName());
        boolean bombMap = map != null && map.isBombMap();
        boolean eligible = bombMap ? session.isBombMode() : (session.isCompetitive() && map != null);
        List<ShopDataS2CPayload.ColumnData> columns = new ArrayList<>();
        boolean hasDefuser = false;
        int defuserPrice = 0;
        // 玩家是否已持有拆弹装备（tag 态）：限购配套，客户端据此把购买项置灰显示"已持有"
        boolean ownedDefuser = false;

        if (bombMap && map != null) {
            // 第 1 列：装备列（拆弹装备仅 CT，固定 index=-1；附加商品从 index=0 起按队伍过滤下发）
            boolean playerIsT = session.isTTeam(session.getPlayerTeam(player.getUuid()));
            hasDefuser = !playerIsT;
            ownedDefuser = player.getCommandTags().contains(BombInteractionManager.DEFUSE_KIT_TAG);
            defuserPrice = EconomyManager.getInstance().economy().getDefuserPrice();
            // 第 1 列：装备列（第 1 项固定拆弹装备由客户端按 hasDefuser 渲染；后续为地图可配置附加商品）
            columns.add(new ShopDataS2CPayload.ColumnData(LangUtil.trs("cssf.msg.network.shop_column_equipment"),
                    List.copyOf(map.getShopColumn1ItemsForTeam(playerIsT))));
            // 分类列按玩家队伍下发（T/红 与 CT/蓝 独立配置）
            appendShopColumns(columns, map, 4, playerIsT);
        } else if (eligible && map != null) {
            // 死亡竞赛图：5 列分类网格（全部生效，无队伍区分）
            appendShopColumns(columns, map, 5, null);
        }

        boolean windowOpen = bombMap && EconomyManager.getInstance().isBuyWindowOpen(session, map);
        int money = bombMap ? session.getPlayerMoney(player.getUuid()) : 0;
        // 购买窗口剩余秒数（商店顶部"剩余购买时间"）与本人全部可退款商品索引列表（逐格 ↺ 撤回按钮）
        int windowRemaining = bombMap ? EconomyManager.getInstance().getBuyWindowRemaining(session, map) : 0;
        java.util.List<Integer> refundIndices = bombMap && windowOpen
                ? EconomyManager.getInstance().refundIndicesOf(player.getUuid()) : java.util.List.of();
        ServerPlayNetworking.send(player, ShopDataS2CPayload.create(
                eligible, bombMap, hasDefuser, money, windowOpen, defuserPrice, ownedDefuser,
                windowRemaining, refundIndices, columns));
    }

    /**
     * 【作用】把地图的商店分类列追加上下发列表（上限 maxCols 列）：
     *         tTeam=null 取死亡竞赛图通用列 shopColumns；true/false 取爆破图 T/CT 队伍列
     *         （未独立配置时 MapConfig 内部回退通用列）。
     *         全部未配置但旧版平铺 shopItems 非空时回退单列"商品"。
     */
    private static void appendShopColumns(List<ShopDataS2CPayload.ColumnData> out, MapConfig map,
                                          int maxCols, Boolean tTeam) {
        List<MapConfig.ShopColumn> cols = tTeam == null
                ? map.getShopColumns() : map.getBombShopColumnsForTeam(tTeam);
        if (cols.isEmpty() && !map.getShopItems().isEmpty()) {
            cols = List.of(new MapConfig.ShopColumn(LangUtil.trs("cssf.msg.network.shop_column_items"), map.getShopItems()));
        }
        for (int i = 0; i < Math.min(maxCols, cols.size()); i++) {
            MapConfig.ShopColumn col = cols.get(i);
            out.add(new ShopDataS2CPayload.ColumnData(col.getName(),
                    List.copyOf(col.getItems())));
        }
    }

    /**
     * 【作用】向对局全体在线成员下发商店数据（订阅制推送）：
     *         购买窗口开启/关闭、回合结算改钱、开局重置等状态变化时调用，
     *         客户端打开商店即可收到最新状态（不再依赖客户端定时轮询）。
     * 【被谁使用】EconomyManager.checkWindowFlip（窗口翻转）、BombRoundManager（回合开始/结算）、
     *           BombInteractionManager（安放/拆除奖励）。
     */
    public static void sendShopDataToTeam(MatchSession session) {
        var pm = cn.woshiikun_1145.mcmod.choco.cssf.Cssf.getServer().getPlayerManager();
        for (UUID uuid : session.getAllPlayers()) {
            ServerPlayerEntity p = pm.getPlayer(uuid);
            if (p != null) {
                sendShopData(p, session);
            }
        }
    }

    // ===== C2S 配置更新分包重组 =====

    /**
     * 【作用】接收配置更新分片（C2S，客户端→服务端）：权限校验（OP≥2）、分片重组（位掩码去重、首包缺失丢弃、累积字节上限防护），集齐后交给 handleConfigUpdate。
     * 【被谁使用】NetworkHandler 内部：ConfigUpdatePayload 接收器（服务端主线程）。
     */
    private static void handleConfigUpdatePart(ConfigUpdatePayload payload, ServerPlayerEntity player) {
        UUID uuid = player.getUuid();

        if (!player.hasPermissionLevel(2)) {
            player.sendMessage(LangUtil.tr("cssf.msg.network.config_no_permission"), false);
            return;
        }

        int partIndex = payload.partIndex();
        int totalParts = payload.totalParts();

        // 重组防护：totalParts 必须在 [1, 64]，partIndex 必须在 [0, totalParts)，越界直接丢弃
        if (totalParts < 1 || totalParts > 64 || partIndex < 0 || partIndex >= totalParts) {
            Cssf.LOGGER.warn("[CSSF - Network] Invalid config update part (index {}, total {}) from {}, dropped",
                    partIndex, totalParts, player.getName());
            return;
        }

        if (partIndex == 0) {
            pendingConfigUpdates.put(uuid, new StringBuilder());
            pendingConfigUpdateTotals.put(uuid, totalParts);
            receivedConfigUpdateParts.put(uuid, 1L); // bit 0
            pendingConfigUpdateBytes.put(uuid, 0);
        } else if (!pendingConfigUpdates.containsKey(uuid)) {
            // 丢失首包，放弃本次更新
            Cssf.LOGGER.warn("[CSSF - Network] Config update missed first part from {}, dropped", player.getName());
            return;
        } else {
            long mask = receivedConfigUpdateParts.getOrDefault(uuid, 0L);
            if ((mask & (1L << partIndex)) != 0) {
                // 同一分片重复到达，直接丢弃，防止重复拼接
                Cssf.LOGGER.warn("[CSSF - Network] Duplicate config update part {} from {}, dropped",
                        partIndex, player.getName());
                return;
            }
            receivedConfigUpdateParts.put(uuid, mask | (1L << partIndex));
        }

        // 累积总量上限：UTF-8 字节数超过上限时清空该玩家 pending 状态，防止恶意刷包导致 OOM
        int partBytes = payload.data().getBytes(StandardCharsets.UTF_8).length;
        if (pendingConfigUpdateBytes.merge(uuid, partBytes, Integer::sum) > MAX_CONFIG_UPDATE_BYTES) {
            clearPendingConfigUpdate(uuid);
            Cssf.LOGGER.warn("[CSSF - Network] Config update from {} exceeded {} UTF-8 bytes, pending state cleared",
                    player.getName(), MAX_CONFIG_UPDATE_BYTES);
            return;
        }

        pendingConfigUpdates.get(uuid).append(payload.data());

        if (Long.bitCount(receivedConfigUpdateParts.getOrDefault(uuid, 0L))
                >= pendingConfigUpdateTotals.getOrDefault(uuid, -1)) {
            String json = pendingConfigUpdates.remove(uuid).toString();
            clearPendingConfigUpdate(uuid);
            handleConfigUpdate(json, player);
        }
    }

    /** 清空指定玩家的配置更新重组缓冲 */
    private static void clearPendingConfigUpdate(UUID uuid) {
        pendingConfigUpdates.remove(uuid);
        pendingConfigUpdateTotals.remove(uuid);
        receivedConfigUpdateParts.remove(uuid);
        pendingConfigUpdateBytes.remove(uuid);
    }

    /**
     * 【作用】应用重组完成的配置 JSON（需 OP≥2）：解析校验、禁止删除正在对局中使用的地图、统一写回 ConfigManager，随后向全服在线玩家广播新配置。
     * 【被谁使用】NetworkHandler 内部：handleConfigUpdatePart（分片集齐后调用）。
     */
    private static void handleConfigUpdate(String json, ServerPlayerEntity player) {
        if (!player.hasPermissionLevel(2)) {
            player.sendMessage(LangUtil.tr("cssf.msg.network.config_no_permission"), false);
            return;
        }
        try {
            var obj = GSON.fromJson(json, com.google.gson.JsonObject.class);
            if (obj == null) {
                player.sendMessage(LangUtil.tr("cssf.msg.network.config_empty"), false);
                return;
            }
            var mapListType = new com.google.gson.reflect.TypeToken<List<MapConfig>>() {}.getType();
            List<MapConfig> maps = GSON.fromJson(obj.get("maps"), mapListType);
            GlobalConfig global = GSON.fromJson(obj.get("global"), GlobalConfig.class);

            if (maps == null || global == null) {
                player.sendMessage(LangUtil.tr("cssf.msg.network.config_incomplete"), false);
                return;
            }
            if (global.getDefaultGear() == null) global.setDefaultGear(new java.util.ArrayList<>());

            ConfigManager configManager = ConfigManager.getInstance();

            // 客户端删除的地图 = 服务端存在但不在本次提交中的地图；
            // 正在对局中使用的地图禁止删除，否则该对局将永久僵死
            Set<String> payloadIds = new HashSet<>();
            for (MapConfig map : maps) {
                payloadIds.add(map.getId());
            }
            List<String> removedIds = new ArrayList<>();
            for (MapConfig existing : configManager.getMaps()) {
                if (!payloadIds.contains(existing.getId())) {
                    removedIds.add(existing.getId());
                }
            }
            for (String removedId : removedIds) {
                boolean inUse = MatchManager.getInstance().getAllActiveSessions().stream()
                        .anyMatch(s -> s.getMapName().equals(removedId)
                                && s.getPhase() != cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession.GamePhase.ENDED);
                if (inUse) {
                    player.sendMessage(LangUtil.tr("cssf.msg.network.config_map_in_use", removedId), false);
                    return;
                }
            }

            // 先解析校验完毕，再统一应用，避免中途异常导致半写状态
            for (MapConfig map : maps) {
                configManager.updateMap(map);
            }
            for (String removedId : removedIds) {
                configManager.removeMap(removedId);
            }
            configManager.updateGlobalConfig(global);

            sendPopup(player, LangUtil.trs("cssf.msg.network.config_saved"));

            // 广播给所有在线玩家：使用服务端权威重建的数据，而非客户端原始 JSON。
            // 配置刚变更、全员哈希必然不匹配，全量下发不可避免；元数据随行更新 inUseMaps
            String syncJson = buildCoreConfigJson();
            if (syncJson != null) {
                for (ServerPlayerEntity p : player.getServer().getPlayerManager().getPlayerList()) {
                    sendConfigSync(p, syncJson);
                    sendConfigMeta(p);
                }
            }
        } catch (Exception e) {
            Cssf.LOGGER.error("[CSSF - Network] Failed to handle config update", e);
            player.sendMessage(LangUtil.tr("cssf.msg.network.config_save_failed", e.getMessage()), false);
        }
    }

    /**
     * 【作用】向全服在线玩家广播最新核心配置（分片全量 + 元数据包）：
     *         命令侧修改地图/全局配置后调用，保证在线客户端立即拿到新配置（无需重连）。
     * 【被谁使用】ModCommands（/cssf data edit map|global、delete map 成功后调用）。
     */
    public static void broadcastConfigUpdate() {
        var server = Cssf.getServer();
        if (server == null) return;
        String syncJson = buildCoreConfigJson();
        if (syncJson == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            sendConfigSync(p, syncJson);
            sendConfigMeta(p);
        }
    }

    /** 每玩家每秒最多 2 次配置同步请求，返回是否放行 */
    private static boolean tryAcquireSyncRequest(UUID uuid) {
        long now = System.currentTimeMillis();
        long[] window = syncRequestWindows.computeIfAbsent(uuid, k -> new long[]{now, 0});
        if (now - window[0] >= 1000L) {
            window[0] = now;
            window[1] = 0;
        }
        if (window[1] >= MAX_SYNC_REQUESTS_PER_SECOND) {
            return false;
        }
        window[1]++;
        return true;
    }

    // ===== UTF-8 字节工具 =====

    /**
     * 【作用】按 UTF-8 字节边界切分字符串：每片最多 maxBytes 字节，且不切断多字节字符。
     * PacketByteBuf.writeString 校验的是 UTF-8 编码后的字节数而非字符数，
     * 含中文等非 ASCII 字符时必须按字节切分，否则编码后会超出上限抛 EncoderException。
     * 【被谁使用】NetworkHandler 内部：sendConfigSync（配置 JSON 分包发送）。
     */
    public static List<String> splitByUtf8Bytes(String s, int maxBytes) {
        List<String> parts = new ArrayList<>();
        if (s == null || s.isEmpty()) return parts;
        int len = s.length();
        int start = 0;
        while (start < len) {
            int byteCount = 0;
            int end = start;
            while (end < len) {
                char c = s.charAt(end);
                int cb;
                if (Character.isHighSurrogate(c) && end + 1 < len && Character.isLowSurrogate(s.charAt(end + 1))) {
                    cb = 4; // 增补字符（代理对，UTF-8 占 4 字节）
                } else if (c < 0x80) {
                    cb = 1;
                } else if (c < 0x800) {
                    cb = 2;
                } else {
                    // BMP 多字节字符占 3 字节（未配对代理实际编码为 1 字节 '?'，按 3 估算只会更保守）
                    cb = 3;
                }
                if (byteCount + cb > maxBytes) break;
                byteCount += cb;
                end += cb == 4 ? 2 : 1;
            }
            if (end == start) end = start + 1; // 单字符超过 maxBytes 的极端兜底，防止死循环
            parts.add(s.substring(start, end));
            start = end;
        }
        return parts;
    }

    /**
     * 【作用】按 UTF-8 字节上限截断字符串：不切断多字节字符，超限时在最后一个完整字符处截断。
     * null 视为空串，保证 writeString 永不因长度/空值抛异常。
     * 【被谁使用】HudDataPayload 编码（mapName 截断）、NetworkHandler 内部 sendMatchStatus（message 截断）。
     */
    public static String truncateByUtf8Bytes(String s, int maxBytes) {
        if (s == null || s.isEmpty()) return "";
        int len = s.length();
        int byteCount = 0;
        for (int i = 0; i < len; ) {
            char c = s.charAt(i);
            int cb;
            if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                cb = 4;
            } else if (c < 0x80) {
                cb = 1;
            } else if (c < 0x800) {
                cb = 2;
            } else {
                cb = 3;
            }
            if (byteCount + cb > maxBytes) {
                return s.substring(0, i);
            }
            byteCount += cb;
            i += cb == 4 ? 2 : 1;
        }
        return s;
    }

    // ===== 发送方法 =====

    /**
     * 【作用】获取服务端本模组版本号（用于握手版本校验）。
     * 【被谁使用】NetworkHandler 内部：sendHandshakeRequest、HandshakeC2SPayload 接收器（版本比对告警）。
     */
    public static String getModVersion() {
        return net.fabricmc.loader.api.FabricLoader.getInstance()
                .getModContainer(Cssf.MOD_ID)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
    }

    /**
     * 【作用】发送 HUD 数据（订阅式推送：内容与该玩家上次收到的快照一致时跳过发包，节省带宽）。
     * 所有 HUD 发送（每秒广播、结算清除）统一经此漏斗去重；对局内多数秒数据无变化，
     * KILLS 制地图尤其明显。快照按玩家记录而非按对局——中途补位/外部 API 加入的玩家
     * 无历史快照，下一次广播必发，避免 KILLS 图上补位玩家长期无 HUD。
     * 断线时清除记录（重连后首包必然重发）。
     * 【修改】快照纳入 extraJson（含 paused/pauseRemaining 暂停字段）——否则暂停状态变化
     * 被去重吞掉，客户端暂停倒计时静止（隔数秒才随比分变化偶尔刷新）且 --:-- 不显示。
     * 【被谁使用】MatchManager（每秒对局广播、结算清除 HUD）。
     */
    public static void sendHudData(ServerPlayerEntity player, HudDataPayload payload) {
        HudSnapshot snapshot = new HudSnapshot(payload.mapName(), payload.redKills(),
                payload.blueKills(), payload.remainingSeconds(), payload.inGame(),
                payload.phase(), payload.rosterJson(), payload.extraJson());
        if (!Objects.equals(lastHudSent.put(player.getUuid(), snapshot), snapshot)) {
            ServerPlayNetworking.send(player, payload);
        }
    }

    /** HUD 已发送快照（订阅式推送去重）：key: 玩家 UUID */
    private static final Map<UUID, HudSnapshot> lastHudSent = new ConcurrentHashMap<>();

    private record HudSnapshot(String mapName, int redKills, int blueKills, int remainingSeconds,
                               boolean inGame, int phase, String rosterJson, String extraJson) {}

    /**
     * 【作用】确保 HUD 花名册引用的战队徽标已向该玩家下发过分片（内容寻址，同一徽标只发一次）。
     * URL 徽标不处理（客户端按 URL 自行下载）；按 badgeId 反查战队后复用 sendBadgeIfMissing。
     * 【被谁使用】MatchManager#broadcastHudData（构建花名册时对引用的徽标逐个调用）。仅服务端。
     */
    public static void ensureHudBadge(ServerPlayerEntity player, String badgeId) {
        if (badgeId == null || badgeId.isEmpty() || ClanManager.isBadgeUrl(badgeId)) return;
        sendBadgeIfMissing(player, ClanManager.getInstance().getClanByBadgeId(badgeId));
    }

    /**
     * 【作用】发送对局状态消息包（S2C MatchStatusPayload），发送前统一将 message 截断到 128 UTF-8 字节以内，保证 writeString 永不抛异常。
     * 【被谁使用】MatchManager（对局状态推送）、VoteManager（踢人投票状态推送）。
     */
    public static void sendMatchStatus(ServerPlayerEntity player, MatchStatusPayload payload) {
        // message 上限 128 UTF-8 字节：writeString 校验编码后字节数，超长时在发送链路统一截断
        // （不切断多字节字符），确保 writeString 永不抛异常；所有发送点均经由本方法
        String message = truncateByUtf8Bytes(payload.message(), 128);
        if (message != payload.message()) {
            payload = new MatchStatusPayload(payload.type(), message, payload.redKills(), payload.blueKills());
        }
        ServerPlayNetworking.send(player, payload);
    }

    /**
     * 【作用】向对局全员广播一条状态消息（MATCH_STARTING 通道，与 BombRoundManager 的
     *         broadcastBomb 一致）：供 EconomyManager 等无会话广播通道的模块复用。
     * 【被谁使用】EconomyManager#broadcastMoney（经济重置播报）。仅服务端。
     */
    public static void broadcastToMatch(MatchSession session, String message) {
        MinecraftServer server = Cssf.getServer();
        if (server == null || session == null) return;
        MatchStatusPayload payload = new MatchStatusPayload(
                MatchStatusPayload.StatusType.MATCH_STARTING, message,
                session.getRedKills(), session.getBlueKills());
        for (UUID uuid : session.getAllAudience()) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                sendMatchStatus(player, payload);
            }
        }
    }

    // ==================== 投票 HUD 广播（S2C VoteHudPayload，CS2 风格左侧滑入面板） ====================

    /**
     * 【作用】向一批玩家逐一定向发送投票 HUD 包（UUID → 本人票态映射）：每个接收者的
     *         payload 携带其自身 myVote（-1 未投 / 0 反对 / 1 同意；END 事件沿用其最后票态）。
     *         离线玩家跳过；audience 为会话成员或投票资格玩家的 UUID 集合。
     * 【被谁使用】QueueManager（开局投票）、VoteManager（踢人/加时/爆破加时投票）、
     *           MatchManager（名牌投票）的 START/UPDATE/END 广播。仅服务端。
     */
    public static void sendVoteHudTo(Collection<UUID> audience, java.util.function.Function<UUID, Integer> myVoteOf,
                                     VoteHudPayload template) {
        MinecraftServer server = Cssf.getServer();
        if (server == null || audience == null || template == null) return;
        for (UUID uuid : audience) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player == null) continue;
            Integer vote = myVoteOf != null ? myVoteOf.apply(uuid) : null;
            int myVote = vote == null ? -1 : vote;
            ServerPlayNetworking.send(player, new VoteHudPayload(
                    template.event(), template.voteId(), template.title(), template.initiator(),
                    template.yesVotes(), template.noVotes(), template.remainingSeconds(),
                    myVote, template.passed()));
        }
    }

    /**
     * 【作用】向客户端发送握手请求（S2C HandshakeS2CPayload，携带服务端模组版本号），客户端本地校验版本后回 C2S 应答。
     * 【被谁使用】NetworkHandler 内部：ServerPlayConnectionEvents.JOIN 回调与 tickHandshake（未应答重试）。
     */
    public static void sendHandshakeRequest(ServerPlayerEntity player) {
        ServerPlayNetworking.send(player, new HandshakeS2CPayload(getModVersion()));
    }

    /** 每秒调用：未收到客户端握手应答则重试（最多重试 2 次）；配置哈希握手超时未回应则兜底全量下发 */
    public static void tickHandshake() {
        if (pendingHandshakes.isEmpty() && pendingConfigSyncs.isEmpty()) return;
        var server = Cssf.getServer();
        if (server == null) return;

        for (Map.Entry<UUID, Integer> entry : new HashMap<>(pendingHandshakes).entrySet()) {
            int retries = entry.getValue();
            if (retries >= MAX_HANDSHAKE_RETRIES) {
                pendingHandshakes.remove(entry.getKey());
                continue;
            }
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(entry.getKey());
            if (player == null) {
                pendingHandshakes.remove(entry.getKey());
                continue;
            }
            pendingHandshakes.put(entry.getKey(), retries + 1);
            sendHandshakeRequest(player);
        }

        // 配置哈希握手兜底：JOIN 发出元数据后超时未收到客户端回应
        // （旧版客户端不认识 ConfigMetaPayload、新版客户端卡顿或丢包），直接全量下发配置
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Long> entry : new HashMap<>(pendingConfigSyncs).entrySet()) {
            if (now - entry.getValue() < CONFIG_SYNC_ACK_TIMEOUT_MS) continue;
            pendingConfigSyncs.remove(entry.getKey());
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(entry.getKey());
            if (player != null) {
                sendConfigSync(player);
            }
        }
    }

    /**
     * 【作用】向单个玩家全量同步配置：分片下发核心配置 JSON（含哈希）+ 元数据包（inUseMaps）。
     * 【被谁使用】NetworkHandler 内部：RequestConfigSyncPayload 接收器（客户端哈希不匹配/无缓存）、
     *           tickHandshake（哈希握手超时兜底）。
     */
    public static void sendConfigSync(ServerPlayerEntity player) {
        String json = buildCoreConfigJson();
        if (json == null) return;
        sendConfigSync(player, json);
        sendConfigMeta(player);
    }

    /**
     * 分包发送配置 JSON：按 UTF-8 字节边界切分（writeString 校验的是编码后字节数，
     * 按字符切分在含中文时会超限），规避单包 32767 字节上限（背景图 base64 可能很大）。
     * 【被谁使用】NetworkHandler 内部：sendConfigSync（全量同步）、handleConfigUpdate（保存后广播）。
     */
    public static void sendConfigSync(ServerPlayerEntity player, String json) {
        List<String> chunks = splitByUtf8Bytes(json, CONFIG_CHUNK_BYTES);
        int totalParts = chunks.size();
        for (int i = 0; i < totalParts; i++) {
            ServerPlayNetworking.send(player, new ConfigSyncPayload(i, totalParts, chunks.get(i)));
        }
    }

    /**
     * 【作用】向单个玩家发送配置元数据小包（核心配置 SHA-256 哈希 + inUseMaps JSON，约百字节）。
     * 【被谁使用】NetworkHandler 内部：JOIN 哈希握手首包、RequestConfigSync 哈希匹配回应、sendConfigSync（全量随行）。
     */
    private static void sendConfigMeta(ServerPlayerEntity player) {
        ServerPlayNetworking.send(player, new ConfigMetaPayload(getConfigHash(), buildInUseMapsJson()));
    }

    /**
     * 【作用】读取核心配置（maps+global）的 SHA-256 哈希（hex，64 字符），必要时先重建缓存。
     * 【被谁使用】NetworkHandler 内部：RequestConfigSync 哈希比对、sendConfigMeta。
     */
    private static String getConfigHash() {
        ensureConfigCache();
        return cachedConfigHash;
    }

    /**
     * 【作用】按 ConfigManager 版本号惰性重建"核心配置 JSON + 哈希"缓存（同一版本只序列化一次，
     *         避免每个玩家 JOIN 都重复序列化含背景图 base64 的大 JSON）。
     *         核心配置不含 inUseMaps——对局开始/结束不改变哈希，客户端磁盘缓存可长期复用。
     * 【被谁使用】NetworkHandler 内部：getConfigHash、buildCoreConfigJson。
     */
    private static void ensureConfigCache() {
        long version = ConfigManager.getInstance().getConfigVersion();
        if (version == cachedConfigVersion && cachedCoreConfigJson != null) return;
        try {
            ConfigManager cm = ConfigManager.getInstance();
            com.google.gson.JsonObject core = new com.google.gson.JsonObject();
            core.add("maps", GSON.toJsonTree(cm.getMaps()));
            core.add("global", GSON.toJsonTree(cm.getGlobalConfig()));
            String json = GSON.toJson(core);
            cachedConfigHash = sha256Hex(json);
            // 哈希字段写入 JSON：客户端解析后与磁盘缓存关联，哈希匹配时免收全量
            com.google.gson.JsonObject withHash = new com.google.gson.JsonObject();
            withHash.addProperty("hash", cachedConfigHash);
            withHash.add("maps", core.get("maps"));
            withHash.add("global", core.get("global"));
            cachedCoreConfigJson = GSON.toJson(withHash);
            cachedConfigVersion = version;
        } catch (Exception e) {
            Cssf.LOGGER.error("[CSSF - Network] Failed to build config json", e);
            cachedCoreConfigJson = null;
            cachedConfigHash = "";
        }
    }

    /**
     * 【作用】获取缓存的核心配置 JSON（{"hash":..,"maps":[..],"global":{..}}，不含 inUseMaps）；构建失败返回 null。
     * 【被谁使用】NetworkHandler 内部：sendConfigSync（全量下发）。
     */
    private static String buildCoreConfigJson() {
        ensureConfigCache();
        return cachedCoreConfigJson;
    }

    /**
     * 【作用】构建 inUseMaps（正在对局中使用的地图 ID 列表）JSON 数组字符串，供客户端配置界面阻止删除。
     * 【被谁使用】NetworkHandler 内部：sendConfigMeta。
     */
    private static String buildInUseMapsJson() {
        List<String> inUseMaps = new ArrayList<>();
        for (MatchSession session : MatchManager.getInstance().getAllActiveSessions()) {
            if (session.getPhase() != cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession.GamePhase.ENDED) {
                inUseMaps.add(session.getMapName());
            }
        }
        return GSON.toJson(inUseMaps);
    }

    /** 计算字符串 SHA-256 并返回 64 字符小写 hex；哈希仅用于两端缓存比对，安全强度要求低 */
    private static String sha256Hex(String s) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            // JVM 均支持 SHA-256，此分支理论不可达；回退 hashCode 保证功能可用（两端一致即可）
            return "h" + Integer.toHexString(s.hashCode());
        }
    }

    /**
     * 【作用】发送玩家档案 JSON（S2C PlayerProfilePayload），供客户端履历展示/背包恢复；超过 65536 UTF-8 字节时跳过并告警。
     * 【被谁使用】EventListener（JOIN 时）、PlayerDataManager（档案变更后同步在线客户端）。
     */
    public static void sendPlayerProfile(ServerPlayerEntity player) {
        PlayerProfile profile = PlayerDataManager.getInstance().getProfile(player.getUuid());
        if (profile == null) return;
        // 头像绑定随档案一起序列化下发（PlayerProfile 的 avatarType/avatarId 字段，履历页/个性化页展示）
        String json = GSON.toJson(profile);
        // PlayerProfilePayload 的 writeString 上限为 65536，且校验的是 UTF-8 编码后的字节数
        // （调用点位于 JOIN 回调），超长会抛异常导致背包恢复逻辑被跳过，这里显式防护
        int jsonBytes = json.getBytes(StandardCharsets.UTF_8).length;
        if (jsonBytes >= 65536) {
            Cssf.LOGGER.warn("[CSSF - Network] Player profile json too large ({} UTF-8 bytes) for {}, skip sync",
                    jsonBytes, player.getName());
            return;
        }
        ServerPlayNetworking.send(player, new PlayerProfilePayload(json));
    }

    /**
     * 【作用】下发玩家近 10 次对局历史战绩（S2C MatchHistoryPayload）：把档案 recentMatches
     *         序列化为 {"matches":[...]} 紧凑 JSON（MatchHistoryEntry 含地图/模式/胜负/个人
     *         击杀/时长/比分/全场成员名单）。无档案时下发空列表，保证客户端总能清空旧缓存。
     * 【被谁使用】NetworkHandler 内部 handleMatchAction 的 REQUEST_HISTORY 动作（战绩页打开时请求）。服务端。
     */
    private static void sendMatchHistory(ServerPlayerEntity player) {
        PlayerProfile profile = PlayerDataManager.getInstance().getProfile(player.getUuid());
        JsonObject root = new JsonObject();
        JsonArray matches = profile != null
                ? GSON.toJsonTree(profile.getRecentMatches()).getAsJsonArray() : new JsonArray();
        // 成员头像绑定统一改为"当前状态"：档案仍存在的成员按 UUID 直查当前档案绑定覆盖快照
        // （快照仅对档案已删除的成员兜底）；未绑定/档案缺失下发空串，客户端不显示头像
        for (JsonElement el : matches) {
            if (!el.isJsonObject()) continue;
            JsonObject member = el.getAsJsonObject();
            if (!member.has("uuid") || member.get("uuid").isJsonNull()) continue;
            try {
                PlayerProfile current = PlayerDataManager.getInstance()
                        .getProfile(UUID.fromString(member.get("uuid").getAsString()));
                if (current == null) continue;
                member.addProperty("avatarType", current.getAvatarType());
                member.addProperty("avatarId", current.getAvatarId());
            } catch (IllegalArgumentException ignored) {
                // 成员 UUID 格式异常（旧数据）：保持条目内的绑定快照
            }
        }
        root.add("matches", matches);
        ServerPlayNetworking.send(player, new MatchHistoryPayload(GSON.toJson(root)));
    }

    /**
     * 【作用】下发全服履历排行（S2C LeaderboardPayload 分片）：把全部内存档案序列化为紧凑 JSON
     * （{"players":[{"name":..,"kills":..,"deaths":..,"matches":..,"wins":..},...]}，只含排行页所需字段，
     * 不下发 UUID/头像绑定等大字段），按 UTF-8 字节分片发送；排序由客户端本地完成。
     * 【被谁使用】NetworkHandler 内部 handleMatchAction 的 REQUEST_LEADERBOARD 动作（履历页打开时请求）。服务端。
     */
    private static void sendLeaderboard(ServerPlayerEntity player) {
        JsonObject root = new JsonObject();
        JsonArray players = new JsonArray();
        for (PlayerProfile p : PlayerDataManager.getInstance().getAllProfiles().values()) {
            String name = p.getPlayerName();
            if (name == null || name.isBlank()) {
                // 极端情况：磁盘档案缺少名字字段——回退 UUID 前 8 位保证行可展示
                name = p.getPlayerUuid() != null ? p.getPlayerUuid().toString().substring(0, 8) : "?";
            }
            JsonObject o = new JsonObject();
            o.addProperty("name", name);
            o.addProperty("kills", p.getTotalKills());
            o.addProperty("deaths", p.getTotalDeaths());
            o.addProperty("matches", p.getTotalMatches());
            o.addProperty("wins", p.getTotalWins());
            players.add(o);
        }
        root.add("players", players);
        String json = GSON.toJson(root);
        List<String> chunks = splitByUtf8Bytes(json, CONFIG_CHUNK_BYTES);
        int totalParts = chunks.size();
        for (int i = 0; i < totalParts; i++) {
            ServerPlayNetworking.send(player, new LeaderboardPayload(i, totalParts, chunks.get(i)));
        }
    }

    /** 单个日志文件的下载内容上限（字节，超出仅保留末尾——日志价值集中在最新部分） */
    private static final int LOG_DOWNLOAD_TAIL_BYTES = 2 * 1024 * 1024;

    /**
     * 【作用】向执行玩家下发单个日志文件内容（/cssf debug get_logs，S2C LogDownloadPayload 分片）：
     *         按块（CONFIG_CHUNK_BYTES）分包发送，客户端集齐后写盘到
     *         config/cssf/download/<服务器地址>/<时间戳>/<文件名>（客户端落盘）。
     *         文件过大时仅保留末尾 LOG_DOWNLOAD_TAIL_BYTES（2MB）。
     * 【被谁使用】ModCommands#debugGetLogs（玩家执行，控制台执行仍走服务端落盘）。仅服务端。
     */
    public static void sendLogDownload(ServerPlayerEntity player, java.nio.file.Path source, String timestamp)
            throws java.io.IOException {
        byte[] bytes = java.nio.file.Files.readAllBytes(source);
        String content = new String(bytes, StandardCharsets.UTF_8);
        if (bytes.length > LOG_DOWNLOAD_TAIL_BYTES) {
            content = new String(bytes, bytes.length - LOG_DOWNLOAD_TAIL_BYTES,
                    LOG_DOWNLOAD_TAIL_BYTES, StandardCharsets.UTF_8)
                    + LangUtil.trs("cssf.msg.network.log_tail_note", LOG_DOWNLOAD_TAIL_BYTES / 1024);
        }
        List<String> chunks = splitByUtf8Bytes(content, CONFIG_CHUNK_BYTES);
        int totalParts = chunks.size();
        String fileName = source.getFileName().toString();
        for (int i = 0; i < totalParts; i++) {
            ServerPlayNetworking.send(player,
                    new LogDownloadPayload(timestamp, fileName, i, totalParts, chunks.get(i)));
        }
    }

    /**
     * 【作用】通知客户端打开配置界面（S2C OpenConfigScreenPayload）。
     * 【被谁使用】当前无调用方（ModCommands 的 /cssf config 直接经 ServerPlayNetworking 发送 OpenConfigScreenPayload，未走本方法）。
     */
    public static void sendOpenConfigScreen(ServerPlayerEntity player) {
        ServerPlayNetworking.send(player, new OpenConfigScreenPayload());
    }

    // ===== 手雷投掷（移植 CounterStrikeGrenades，阶段 1） =====

    /** 玩家上次投掷手雷的服务端时间戳（毫秒）：key: 玩家 UUID，服务端侧冷却镜像（防止客户端绕过冷却刷包） */
    private static final Map<UUID, Long> grenadeLastThrow = new ConcurrentHashMap<>();

    /**
     * 【作用】处理手雷投掷请求（C2S GrenadeThrownPayload，主线程执行）：
     *         校验手持物品类型匹配 → 服务端冷却镜像校验 → 按类型生成手雷实体
     *         （设置所有者/位置/投掷速度）→ 非创造模式扣减主手数量。
     *         阶段 1 支持 HE/闪光/烟雾；燃烧弹、莫洛托夫、诱饵弹在阶段 2/3 接入。
     * 【被谁使用】NetworkHandler.register 注册的 C2S 接收器。
     */
    private static void handleGrenadeThrown(GrenadeThrownPayload payload, ServerPlayerEntity player) {
        // 【作用】反作弊前置：手持物品必须是手雷且类型与包内一致（不扣不减，直接忽略）
        if (!(player.getMainHandStack().getItem()
                instanceof cn.woshiikun_1145.mcmod.choco.cssf.grenade.item.CounterStrikeGrenadeItem grenadeItem)) {
            return;
        }
        if (grenadeItem.grenadeType != payload.type()) {
            return;
        }

        // 【作用】服务端冷却镜像：与客户端 GRENADE_THROW_COOLDOWN_MS 相同口径，越线直接忽略
        long now = System.currentTimeMillis();
        Long last = grenadeLastThrow.get(player.getUuid());
        if (last != null && now - last
                < cn.woshiikun_1145.mcmod.choco.cssf.grenade.util.GrenadeSettings.GRENADE_THROW_COOLDOWN_MS) {
            return;
        }
        grenadeLastThrow.put(player.getUuid(), now);

        ServerWorld world = player.getServerWorld();
        cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.CounterStrikeGrenadeEntity entity =
                createGrenadeEntity(payload.type(), world);
        if (entity == null) {
            return;
        }

        entity.setOwner(player);
        // 【作用】诱饵弹（阶段 3）：投掷时从投掷者背包查找第一把 TACZ 枪械设置射击数据
        //         （原版 GrenadeThrownMessage 服务端处理），并透传自定义音效
        if (entity instanceof cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.DecoyGrenadeEntity decoy) {
            decoy.findAndSetTaczGunIdOnThrow();
            if (payload.customSound() != null && !payload.customSound().isBlank()) {
                decoy.setCustomSound(payload.customSound());
            }
        }
        entity.setPosition(payload.position());
        // 【作用】按客户端发来的俯仰/偏航角与速度赋初速度（roll=0、散布=0，与原 mod 一致）
        entity.setVelocity(player, payload.pitch(), payload.yaw(), 0.0f, (float) payload.speed(), 0.0f);
        world.spawnEntity(entity);
        // 【作用】投掷破风声（原 mod 在实体 onAddedToWorld 播放；yarn 无对应钩子，改为生成后广播）
        world.playSound(null, entity.getX(), entity.getY(), entity.getZ(),
                entity.throwSound, net.minecraft.sound.SoundCategory.AMBIENT, 0.2f, 1.0f);

        // 【作用】非创造模式扣减主手一个手雷（原 mod 仅扣主手，移植保持一致）
        if (!player.isCreative()) {
            player.getMainHandStack().decrement(1);
        }
    }

    /**
     * 【作用】按手雷类型生成对应投掷物实体实例。
     * 【被谁使用】handleGrenadeThrown；阶段 2/3 扩展 INCENDIARY/MOLOTOV/DECOY 分支。
     */
    private static cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.CounterStrikeGrenadeEntity createGrenadeEntity(
            cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.GrenadeType type, ServerWorld world) {
        return switch (type) {
            case FLASH_BANG -> new cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.FlashBangEntity(
                    cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities.FLASHBANG, world);
            case SMOKE_GRENADE -> new cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.SmokeGrenadeEntity(
                    cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities.SMOKEGRENADE, world);
            case HEGRENADE -> new cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.HEGrenadeEntity(
                    cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities.HEGRENADE, world);
            case INCENDIARY -> new cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.IncendiaryEntity(
                    cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities.INCENDIARY, world);
            case MOLOTOV -> new cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.MolotovEntity(
                    cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities.MOLOTOV, world);
            // 【作用】诱饵弹（阶段 3）：落地后按持枪者射速模式模拟枪声，结束小爆炸
            case DECOY_GRENADE -> new cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.DecoyGrenadeEntity(
                    cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities.DECOY, world);
        };
    }
}
