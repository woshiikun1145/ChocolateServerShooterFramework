package cn.woshiikun_1145.mcmod.choco.cssf.network.payload;

import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】对局/匹配域 payload 容器：集中存放对局 HUD、对局状态、匹配动作、队列状态、弹窗、
 *         玩家档案、履历排行、商店数据、MVP 音乐与个性化设置相关包。
 *         由原 HudDataPayload.java、MatchStatusPayload.java、MatchActionPayload.java、
 *         QueueStatusPayload.java、RequestQueueStatusPayload.java、PopupPayload.java、
 *         PlayerProfilePayload.java、LeaderboardPayload.java、ShopDataS2CPayload.java、
 *         MvpMusicPayload.java、SetMvpMusicPayload.java、SetFacePayload.java 合并而来，
 *         各嵌套类型行为与网络字节格式与拆分前完全一致（ID/CODEC 未改动）。
 */
public final class MatchPayloads {

    // 【作用】工具容器，禁止实例化
    private MatchPayloads() {
    }

    /**
     * 【作用】对局 HUD 快照（地图名/红蓝击杀数/剩余秒数/阶段/花名册 JSON），驱动客户端顶部
     *         CS2 风格队伍栏显示；mapName 为空且 inGame=false 表示清空 HUD（对局结束或玩家退出）。
     *         rosterJson 为本局玩家花名册（紧凑 JSON 数组，元素字段见 MatchManager#buildRosterJson）：
     *         uuid/名字/队伍/个人击杀/死亡/上一条命击杀/战队缩写/徽标引用/头像绑定，
     *         供客户端渲染左右两队玩家卡片（血量与存活状态由客户端本地读取，不在包内）。
     * 【被谁使用】S2C（服务端→客户端）。服务端 MatchManager#broadcastHudData 每秒为对局内玩家构造，
     * 经 NetworkHandler#sendHudData（快照去重后）发送；客户端 ClientNetworkHandler 注册接收器
     * → HudOverlay#updateData 更新显示。
     */
    public record HudDataPayload(
            String mapName,
            int redKills,
            int blueKills,
            int remainingSeconds,
            boolean inGame,
            int phase,
            String rosterJson,
            String extraJson
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:hud_data），由 NetworkHandler 注册并由网络层路由
        public static final Id<HudDataPayload> ID = new Id<>(
                Identifier.of("cssf", "hud_data")
        );

        // 花名册 JSON 字节上限（与 clan_data 一致；服务端构建时已按此截断，此处仅为协议兜底）
        private static final int MAX_ROSTER_BYTES = 65536;
        // 扩展信息 JSON 字节上限（爆破回合状态/经济字段，体量小）
        private static final int MAX_EXTRA_BYTES = 4096;

        public static final PacketCodec<PacketByteBuf, HudDataPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    // mapName 上限 64 UTF-8 字节：writeString 校验的是编码后字节数，
                    // encode 时按字节截断（不切断多字节字符）确保永不抛异常
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.mapName(), 64), 64);
                    buf.writeInt(payload.redKills());
                    buf.writeInt(payload.blueKills());
                    buf.writeInt(payload.remainingSeconds());
                    buf.writeBoolean(payload.inGame());
                    buf.writeVarInt(payload.phase());
                    // 花名册 JSON：发送前按字节截断兜底（正常构建时已远小于上限）
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.rosterJson() == null ? "[]" : payload.rosterJson(), MAX_ROSTER_BYTES), MAX_ROSTER_BYTES);
                    // 扩展信息 JSON（爆破回合状态等；死亡竞赛对局为 "{}"）
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.extraJson() == null ? "{}" : payload.extraJson(), MAX_EXTRA_BYTES), MAX_EXTRA_BYTES);
                },
                buf -> new HudDataPayload(
                        buf.readString(64),
                        buf.readInt(),
                        buf.readInt(),
                        buf.readInt(),
                        buf.readBoolean(),
                        buf.readVarInt(),
                        buf.readString(MAX_ROSTER_BYTES),
                        buf.readString(MAX_EXTRA_BYTES)
                )
        );

        @Override
        public Id<HudDataPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】对局状态广播包（状态类型/提示消息/红蓝比分），驱动客户端的对局提示与比分展示；
     * message 由 NetworkHandler#sendMatchStatus 按 128 UTF-8 字节统一截断，确保 writeString 不越界。
     * 【被谁使用】S2C（服务端→客户端）。服务端 MatchManager#broadcastMatchStatus（开局/倒计时/结束）
     * 与 VoteManager（投票开始/结果）经 NetworkHandler#sendMatchStatus 发送；
     * 客户端 ClientNetworkHandler 注册接收器，将 message 显示到聊天栏。
     */
    public record MatchStatusPayload(
            StatusType type,
            String message,
            int redKills,
            int blueKills
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:match_status），由 NetworkHandler 注册并由网络层路由
        public static final Id<MatchStatusPayload> ID = new Id<>(
                Identifier.of("cssf", "match_status")
        );

        // 【作用】编解码器：枚举 + 消息（上限 128）+ 双方比分与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, MatchStatusPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeEnumConstant(payload.type());
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.message(), 128), 128);
                    buf.writeInt(payload.redKills());
                    buf.writeInt(payload.blueKills());
                },
                buf -> new MatchStatusPayload(
                        buf.readEnumConstant(StatusType.class),
                        buf.readString(128),
                        buf.readInt(),
                        buf.readInt()
                )
        );

        @Override
        public Id<MatchStatusPayload> getId() {
            return ID;
        }

        /**
         * 【作用】对局状态类型，决定消息语义（开局/结束/投票开始/投票结果/倒计时）。
         * 【被谁使用】由 MatchStatusPayload 携带；服务端 MatchManager/VoteManager 构造，客户端仅展示消息文本。
         */
        public enum StatusType {
            MATCH_STARTING,
            MATCH_ENDED,
            VOTE_STARTED,
            VOTE_RESULT,
            COUNTDOWN
        }
    }

    /**
     * 【作用】匹配/商店/档案等客户端动作包，ActionType 决定服务端 handleMatchAction 的分发分支。
     * 字段按动作复用：mapName=地图 ID（加入队列）或商品索引字符串（购买）；
     * team=队伍偏好（1 红/2 蓝/0 无）；target=匹配模式（加入队列）或空（投票/档案/商店）。
     * 【被谁使用】C2S（客户端→服务端）。客户端 MatchMenuScreen（加入/退出队列、投票、请求档案）、
     * CssfClient（投票快捷键）、ShopScreen（请求商店/购买物品）发送（ClientPlayNetworking.send）；
     * 服务端 NetworkHandler 注册接收器 → handleMatchAction 分发到 QueueManager/VoteManager 等。
     */
    public record MatchActionPayload(
            ActionType action,
            String mapName,
            int team,
            String target
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:match_action），由 NetworkHandler 注册并由网络层路由
        public static final Id<MatchActionPayload> ID = new Id<>(
                Identifier.of("cssf", "match_action")
        );

        // 【作用】编解码器：动作枚举 + 按动作复用的字段与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, MatchActionPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeEnumConstant(payload.action());
                    buf.writeString(payload.mapName(), 64);
                    buf.writeInt(payload.team());
                    buf.writeString(payload.target(), 64);
                },
                buf -> new MatchActionPayload(
                        buf.readEnumConstant(ActionType.class),
                        buf.readString(64),
                        buf.readInt(),
                        buf.readString(64)
                )
        );

        @Override
        public Id<MatchActionPayload> getId() {
            return ID;
        }

        /**
         * 【作用】动作类型，决定服务端 handleMatchAction 的分发分支。
         * 【被谁使用】由 MatchActionPayload 携带；客户端 MatchMenuScreen/ShopScreen/CssfClient 构造，
         * 服务端 NetworkHandler switch 分发。新增值只能末尾追加保持 ordinal 兼容（writeEnumConstant 按序号编码）。
         */
        public enum ActionType {
            JOIN_QUEUE,
            LEAVE_QUEUE,
            VOTE_YES,
            VOTE_NO,
            VOTE_OVERTIME,
            SELECT_TEAM,
            BUY_ITEM,
            REQUEST_PROFILE,      // 新增
            REQUEST_SHOP,         // 请求商店数据（按地图下发，末尾追加保持 ordinal 兼容）
            JOIN_QUICK,           // 快速匹配：不再复用 JOIN_QUEUE + "quick" 伪地图 ID，避免与真实地图名冲突（末尾追加保持 ordinal 兼容）
            REQUEST_LEADERBOARD,  // 请求全服履历排行（履历页下方列表，服务端分片下发 LeaderboardPayload）
            PLANT_BOMB,           // 爆破交互：手持 C4 长按右键安放（target="start"/"stop" 按住状态翻转时发送）
            DEFUSE_BOMB,          // 爆破交互：CT 靠近已安放 C4 长按使用键拆除（target="start"/"stop"）
            REFUND_ITEM,          // 商店退款：撤销本人最近一次购买（收回物品并返款，服务端精确组件校验）
            MATCH_READY_TEAM,     // 匹配成功流程第一步：提交偏爱队伍（target="T"/"CT"/"NONE"，10 秒超时按无偏好）
            MATCH_READY_VOTE,     // 匹配成功流程第二步：名牌显示投票（target="SHOW"/"HIDE"，10 秒超时按弃票）
            MATCH_READY_START_VOTE, // 开局投票（人满后发起）：是否立刻开局（target="YES"/"NO"，10 秒超时按反对）
            MATCH_READY_WEATHER,  // 匹配成功流程天气步：是否使用配置的对局天气（target="USE"/"SKIP"/"ABSTAIN"，10 秒超时按弃权；不通过本局跟随真实天气）
            REQUEST_HISTORY,      // 请求自己的近 10 次对局历史战绩（服务端下发 MatchHistoryPayload，末尾追加保持 ordinal 兼容）
            JOIN_SPECTATE         // 观战对局：作为观察者加入进行中的对局（target=对局 sessionId，服务端校验互斥后旁观模式进场）
        }
    }

    /**
     * 队列状态快照（S2C）：own（自己队列状态）+ clan（自己战队匹配状态）+ maps（每张地图队列状态）。
     * 由客户端"队列"标签页每秒请求一次（request_queue_status，服务端限频 2 次/秒/玩家）。
     *
     * 【被谁使用】S2C（服务端→客户端）。服务端 NetworkHandler 处理 RequestQueueStatusPayload 订阅时
     * 立即回发，并由 pushQueueStatusToSubscribers 在队列变化时推送给订阅者（QueueManager 触发）；
     * 客户端 ClientNetworkHandler 注册接收器 → QueueStatusCache#update 供"队列"页渲染。
     */
    public record QueueStatusPayload(
            String json
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:queue_status），由 NetworkHandler 注册并由网络层路由
        public static final Id<QueueStatusPayload> ID = new Id<>(
                Identifier.of("cssf", "queue_status")
        );

        // 【作用】编解码器：队列状态 JSON（上限 65536 字节）与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, QueueStatusPayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.json(), 65536), 65536),
                buf -> new QueueStatusPayload(buf.readString(65536))
        );

        @Override
        public Id<QueueStatusPayload> getId() {
            return ID;
        }
    }

    /**
     * 队列状态订阅（C2S，空数据载荷）。
     * subscribe=true：加入订阅集并立即回发一次快照；false：退出订阅集。
     * 之后队列发生变化时服务端主动向订阅者推送 queue_status——不再需要客户端每秒轮询。
     *
     * 【被谁使用】C2S（客户端→服务端）。客户端 MatchMenuScreen 打开"队列"页时发 subscribe=true、
     * 关闭界面/取消匹配时发 subscribe=false（ClientPlayNetworking.send）；服务端 NetworkHandler
     * 注册接收器维护订阅集，订阅成功时立即回发一次 QueueStatusPayload 快照。
     */
    public record RequestQueueStatusPayload(
            boolean subscribe
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:request_queue_status），由 NetworkHandler 注册并由网络层路由
        public static final Id<RequestQueueStatusPayload> ID = new Id<>(
                Identifier.of("cssf", "request_queue_status")
        );

        // 【作用】编解码器：订阅开关布尔值与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, RequestQueueStatusPayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeBoolean(payload.subscribe()),
                buf -> new RequestQueueStatusPayload(buf.readBoolean())
        );

        @Override
        public Id<RequestQueueStatusPayload> getId() {
            return ID;
        }
    }

    /**
     * 服务端弹窗通知（S2C）：替代部分聊天栏提示（如"配置已保存！"/战队加入结果），
     * 客户端在当前界面内弹出对话框；无界面时回退聊天栏。
     *
     * 【被谁使用】S2C（服务端→客户端）。服务端 NetworkHandler#sendPopup 在战队创建/加入/退出成功、
     * 配置保存成功等时机发送；客户端 ClientNetworkHandler 注册接收器——匹配菜单/配置界面内嵌弹窗，
     * 其他场景用 PopupScreen 全局弹窗界面承载。
     */
    public record PopupPayload(
            String message
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:popup），由 NetworkHandler 注册并由网络层路由
        public static final Id<PopupPayload> ID = new Id<>(
                Identifier.of("cssf", "popup")
        );

        // 【作用】编解码器：弹窗消息（上限 256 字符）与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, PopupPayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.message(), 256), 256),
                buf -> new PopupPayload(buf.readString(256))
        );

        @Override
        public Id<PopupPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】玩家档案同步包，jsonData 为 PlayerProfile 的 JSON 序列化（战绩/库存/货币等）。
     * 【被谁使用】S2C（服务端→客户端）。服务端 NetworkHandler#sendPlayerProfile 由 EventListener
     * （玩家加入回调）与 PlayerDataManager#syncProfileToPlayer（档案变更、MATCH_ACTION 的
     * REQUEST_PROFILE 请求）触发；客户端 ClientNetworkHandler 注册接收器解析进 PlayerProfileCache。
     */
    public record PlayerProfilePayload(
            String jsonData
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:player_profile），由 NetworkHandler 注册并由网络层路由
        public static final Id<PlayerProfilePayload> ID = new Id<>(
                Identifier.of("cssf", "player_profile")
        );

        // 【作用】编解码器：JSON 字符串（上限 65536 字节）与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, PlayerProfilePayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.jsonData(), 65536), 65536),
                buf -> new PlayerProfilePayload(buf.readString(65536))
        );

        @Override
        public Id<PlayerProfilePayload> getId() {
            return ID;
        }
    }

    /**
     * 全服履历排行（S2C）：紧凑 JSON（{"players":[{"name":..,"kills":..,"deaths":..,"matches":..,"wins":..},...]}）
     * 过大时分包发送，分包结构与 ConfigSyncPayload 相同（partIndex 从 0 开始，totalParts 为总数）。
     * 排序方式（K/D、胜率、总击杀）由客户端本地选择，服务端不做排序。
     *
     * 【被谁使用】S2C（服务端→客户端）。服务端 NetworkHandler#sendLeaderboard 在收到
     * MatchActionPayload 的 REQUEST_LEADERBOARD 动作（履历页打开）时分包发送；
     * 客户端 ClientNetworkHandler 注册接收器按 partIndex 重组 → LeaderboardCache 供履历页排行渲染。
     */
    public record LeaderboardPayload(
            int partIndex,
            int totalParts,
            String data
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:leaderboard），由 NetworkHandler 注册并由网络层路由
        public static final Id<LeaderboardPayload> ID = new Id<>(
                Identifier.of("cssf", "leaderboard")
        );

        // 【作用】编解码器：分包序号/总数（VarInt）+ 分片数据（上限 32767 字节）与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, LeaderboardPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeVarInt(payload.partIndex());
                    buf.writeVarInt(payload.totalParts());
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.data(), 32767), 32767);
                },
                buf -> new LeaderboardPayload(
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readString(32767)
                )
        );

        @Override
        public Id<LeaderboardPayload> getId() {
            return ID;
        }
    }

    /**
     * 匹配成功流程推送（S2C）：地图队列人满后，服务端向队列玩家推送三阶段流程——
     * step=START_VOTE 开局投票（弹窗询问是否立刻开局，携带实时票数）；
     * step=TEAM 队伍偏好（T/CT/无偏好）；step=NAMETAGS 名牌显示投票（显示/隐藏）；
     * 每步 10 秒超时由服务端按默认值推进；step=DONE 流程结束关闭客户端界面。
     *
     * 【被谁使用】S2C：服务端 MatchStartFlow（流程推进）经 NetworkHandler 发送；
     * 客户端 ClientNetworkHandler 注册接收器 → 打开/更新/关闭 MatchReadyScreen。
     */
    public record MatchReadyPayload(
            String step,          // START_VOTE / WEATHER / TEAM / NAMETAGS / DONE
            String mapName,       // 地图显示名（DONE 时为空）
            String modeName,      // 模式显示名（DONE 时为空）
            int remainingSeconds, // 本步剩余秒数（DONE 时为 0）
            int yesVotes,         // 开局投票实时同意票数（仅 START_VOTE 携带，其余步骤为 0）
            int noVotes,          // 开局投票实时反对票数（仅 START_VOTE 携带，其余步骤为 0）
            int totalVoters,      // 开局投票资格人数（仅 START_VOTE 携带，其余步骤为 0）
            String playersJson,   // 已匹配玩家名单 JSON（名字数组 ["p1","p2"]；DONE 时为空）
            String votesJson      // 投票状况 JSON {"yes":["p1"],"no":["p2"],"abstain":["p3"]}
                                  // （开局投票=是/否/弃权名单，名牌投票=显示/隐藏/弃权名单，
                                  //   天气投票=使用/不使用/弃权名单；其余步骤空）
    ) implements CustomPayload {

        public static final String STEP_START_VOTE = "START_VOTE";
        public static final String STEP_WEATHER = "WEATHER";
        public static final String STEP_TEAM = "TEAM";
        public static final String STEP_NAMETAGS = "NAMETAGS";
        public static final String STEP_DONE = "DONE";

        // 【作用】包类型标识（cssf:match_ready），由 NetworkHandler 注册并由网络层路由
        public static final Id<MatchReadyPayload> ID = new Id<>(
                Identifier.of("cssf", "match_ready")
        );

        // 名单/投票状况 JSON 字节上限（数十人名级别，4096 兜底足够）
        private static final int MAX_READY_JSON_BYTES = 4096;

        // 【作用】编解码器：step + 地图/模式显示名 + 剩余秒数 + 实时票数 + 名单/投票状况 JSON
        public static final PacketCodec<PacketByteBuf, MatchReadyPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.step() == null ? "" : payload.step(), 16), 16);
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.mapName() == null ? "" : payload.mapName(), 128), 128);
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.modeName() == null ? "" : payload.modeName(), 32), 32);
                    buf.writeVarInt(Math.max(0, payload.remainingSeconds()));
                    buf.writeVarInt(Math.max(0, payload.yesVotes()));
                    buf.writeVarInt(Math.max(0, payload.noVotes()));
                    buf.writeVarInt(Math.max(0, payload.totalVoters()));
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.playersJson() == null ? "" : payload.playersJson(), MAX_READY_JSON_BYTES), MAX_READY_JSON_BYTES);
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.votesJson() == null ? "" : payload.votesJson(), MAX_READY_JSON_BYTES), MAX_READY_JSON_BYTES);
                },
                buf -> new MatchReadyPayload(
                        buf.readString(16),
                        buf.readString(128),
                        buf.readString(32),
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readString(MAX_READY_JSON_BYTES),
                        buf.readString(MAX_READY_JSON_BYTES)
                )
        );

        @Override
        public Id<MatchReadyPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】玩家近 10 次对局历史战绩包（S2C）：json 为 {"matches":[MatchHistoryEntry...]}
     *         的紧凑 JSON（地图/模式/胜负/个人击杀/时长/比分/全场成员名单），供客户端
     *         "战绩"标签页列表与详情展示。10 条约数 KB，单包 65536 上限内。
     * 【被谁使用】S2C（服务端→客户端）。服务端 NetworkHandler 在收到 MatchActionPayload 的
     * REQUEST_HISTORY 动作时经 sendMatchHistory 下发；客户端 ClientNetworkHandler 注册接收器
     * 解析进 HistoryCache 供 HistoryTabPanel 渲染。
     */
    public record MatchHistoryPayload(
            String json
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:match_history），由 NetworkHandler 注册并由网络层路由
        public static final Id<MatchHistoryPayload> ID = new Id<>(
                Identifier.of("cssf", "match_history")
        );

        // 战绩 JSON 字节上限（与 queue_status 一致；10 条战绩远小于该值，此处仅为协议兜底）
        private static final int MAX_JSON_BYTES = 65536;

        // 【作用】编解码器：战绩 JSON（上限 65536 字节）与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, MatchHistoryPayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                        payload.json() == null ? "{\"matches\":[]}" : payload.json(), MAX_JSON_BYTES), MAX_JSON_BYTES),
                buf -> new MatchHistoryPayload(buf.readString(MAX_JSON_BYTES))
        );

        @Override
        public Id<MatchHistoryPayload> getId() {
            return ID;
        }
    }

    /**
     * 商店数据同步包（S2C）：
     * 玩家请求商店（REQUEST_SHOP）时，服务端返回购买资格与购买页的完整网格布局：
     * 爆破图 = 1+4 列（第 1 列固定"装备"列，仅 CT 携带拆弹装备购买项，T 方空列），
     * 死亡竞赛图 = 5 列分类网格；每列携带列头名称与列内商品列表（商品含价格/显示名/图标）。
     * 爆破图额外携带经济信息（余额、购买窗口、拆弹装备价格）；死亡竞赛图免费发放。
     *
     * 【被谁使用】S2C（服务端→客户端）。服务端 NetworkHandler#sendShopData（REQUEST_SHOP/BUY_ITEM
     * 成功后与订阅制推送共用）经 create 构造发送；客户端 ClientNetworkHandler 注册接收器
     * → ShopDataCache#update 缓存并刷新已打开的 ShopScreen。
     */
    public record ShopDataS2CPayload(
            boolean eligible,
            boolean bombMode,
            // 爆破图第 1 列是否显示拆弹装备购买项（服务端按阵营判定：CT=true，T=false 空列）
            boolean hasDefuser,
            int money,
            boolean buyWindowOpen,
            int defuserPrice,
            // 玩家是否已持有拆弹装备（tag 态，2026-11-12 限购配套）：true 时客户端把购买项置灰显示"已持有"
            boolean ownedDefuser,
            // 购买窗口剩余秒数（爆破图：冻结剩余 + 窗口秒 / 战斗阶段窗口倒计时；窗口关闭 = 0）
            int buyWindowRemaining,
            // 本人全部可退款商品的平铺索引列表（含拆弹装备 -1；无可退款 = 空列表；
            // 客户端据此在对应商品格显示 ↺ 撤回按钮——每种商品各可退款一次，多个商品可同时退款）
            List<Integer> refundIndices,
            List<ColumnData> columns
    ) implements CustomPayload {

        /**
         * 【作用】购买页单列数据：列头名称 + 列内商品列表（爆破图第 1 列固定为"装备"列，
         *         items 恒为空列表，拆弹装备购买项由客户端按 hasDefuser 单独渲染）。
         */
        public record ColumnData(String name, List<GlobalConfig.ShopItem> items) {}

        // 【作用】包类型标识（cssf:shop_data），由 NetworkHandler 注册并由网络层路由
        public static final Id<ShopDataS2CPayload> ID = new Id<>(
                Identifier.of("cssf", "shop_data")
        );

        // 【作用】编解码器：资格/模式/装备列位 + 爆破经济三字段 + 逐列（列名/列内商品逐项）
        public static final PacketCodec<PacketByteBuf, ShopDataS2CPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeBoolean(payload.eligible());
                    buf.writeBoolean(payload.bombMode());
                    buf.writeBoolean(payload.hasDefuser());
                    buf.writeVarInt(Math.max(0, payload.money()));
                    buf.writeBoolean(payload.buyWindowOpen());
                    buf.writeVarInt(Math.max(0, payload.defuserPrice()));
                    buf.writeBoolean(payload.ownedDefuser());
                    buf.writeVarInt(Math.max(0, payload.buyWindowRemaining()));
                    List<Integer> refunds = payload.refundIndices() == null ? List.of() : payload.refundIndices();
                    buf.writeVarInt(refunds.size());
                    for (int idx : refunds) {
                        buf.writeVarInt(Math.max(-1, idx));
                    }
                    List<ColumnData> cols = payload.columns() == null ? List.of() : payload.columns();
                    buf.writeVarInt(cols.size());
                    for (ColumnData col : cols) {
                        buf.writeString(truncUtf8(col.name(), 64), 64);
                        List<GlobalConfig.ShopItem> items = col.items() == null ? List.of() : col.items();
                        // 先数非空条目再写（null 元素跳过，计数与实际写入一致防客户端读包错位）
                        int count = 0;
                        for (GlobalConfig.ShopItem item : items) {
                            if (item != null) count++;
                        }
                        buf.writeVarInt(count);
                        for (GlobalConfig.ShopItem item : items) {
                            if (item == null) continue;
                            writeItem(buf, item);
                        }
                    }
                },
                buf -> {
                    boolean eligible = buf.readBoolean();
                    boolean bombMode = buf.readBoolean();
                    boolean hasDefuser = buf.readBoolean();
                    int money = Math.max(0, buf.readVarInt());
                    boolean buyWindowOpen = buf.readBoolean();
                    int defuserPrice = Math.max(0, buf.readVarInt());
                    boolean ownedDefuser = buf.readBoolean();
                    int buyWindowRemaining = Math.max(0, buf.readVarInt());
                    int refundCount = Math.max(0, buf.readVarInt());
                    List<Integer> refundIndices = new ArrayList<>(refundCount);
                    for (int i = 0; i < refundCount; i++) {
                        refundIndices.add(Math.max(-1, buf.readVarInt()));
                    }
                    int colCount = Math.max(0, buf.readVarInt());
                    List<ColumnData> columns = new ArrayList<>(colCount);
                    for (int c = 0; c < colCount; c++) {
                        String name = buf.readString(64);
                        int itemCount = Math.max(0, buf.readVarInt());
                        List<GlobalConfig.ShopItem> items = new ArrayList<>(itemCount);
                        for (int i = 0; i < itemCount; i++) {
                            items.add(readItem(buf));
                        }
                        columns.add(new ColumnData(name, List.copyOf(items)));
                    }
                    return new ShopDataS2CPayload(eligible, bombMode, hasDefuser, money, buyWindowOpen,
                            defuserPrice, ownedDefuser, buyWindowRemaining, List.copyOf(refundIndices), List.copyOf(columns));
                }
        );

        // 【作用】物品串线路上限（UTF-16 字符数，两端 codec 共用此常量）：
        //        /give 格式带组件的物品串（custom_name/lore/block_entity_data 等）可远超 256 字符，
        //        1.21.1 writeString 第一道校验是"字符数 > 上限即抛 EncoderException"，
        //        未截断会直接炸掉服务端编码器导致玩家断连（2026-11-12 shop_data EncoderException 根因）。
        //        线路副本仅供客户端预览图标/名称，服务端发放仍用配置原件，截断只影响预览不影响购买。
        public static final int ITEM_ID_MAX_CHARS = 2048;

        // 【作用】写单个商品条目（物品串/价格/限购 + 队伍/显示名/图标，全部经 UTF-8 安全截断防断连）
        private static void writeItem(PacketByteBuf buf, GlobalConfig.ShopItem item) {
            buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                    item.getItemId() == null ? "" : item.getItemId(), ITEM_ID_MAX_CHARS), ITEM_ID_MAX_CHARS);
            buf.writeVarInt(Math.max(0, item.getPrice()));
            buf.writeVarInt(Math.max(0, item.getMaxPurchase()));
            buf.writeString(NetworkHandler.truncateByUtf8Bytes(item.getTeam(), 8), 8);
            buf.writeString(NetworkHandler.truncateByUtf8Bytes(item.getDisplayName(), 256), 256);
            buf.writeString(NetworkHandler.truncateByUtf8Bytes(item.getIcon(), 32000), 32000);
        }

        // 【作用】读单个商品条目（与 writeItem 一一对应）
        private static GlobalConfig.ShopItem readItem(PacketByteBuf buf) {
            String itemId = buf.readString(ITEM_ID_MAX_CHARS);
            int price = buf.readVarInt();
            int maxPurchase = buf.readVarInt();
            String team = buf.readString(8);
            String displayName = buf.readString(256);
            String icon = buf.readString(32000);
            return new GlobalConfig.ShopItem(itemId, price, maxPurchase, team, displayName, icon);
        }

        /** 按 UTF-8 字节数截断（防 writeString 超上限抛异常断连；null 一律按空串写，切断多字节产生的残字符仅影响显示） */
        private static String truncUtf8(String s, int maxBytes) {
            // 【作用】统一委托 NetworkHandler.truncateByUtf8Bytes（不切断多字节字符的实现，
            //        本类原字节硬切实现会在多字节边界回涨出替换字符，已被替换）
            return NetworkHandler.truncateByUtf8Bytes(s, maxBytes);
        }

        /**
         * 【作用】完整构造（columns 为 null 时按空列表处理）。
         * 【被谁使用】NetworkHandler#sendShopData（服务端下发）与 REQUEST_SHOP 无对局分支（不可购空数据）。
         */
        public static ShopDataS2CPayload create(boolean eligible, boolean bombMode, boolean hasDefuser,
                                                int money, boolean buyWindowOpen, int defuserPrice,
                                                boolean ownedDefuser, List<ColumnData> columns) {
            return create(eligible, bombMode, hasDefuser, money, buyWindowOpen, defuserPrice,
                    ownedDefuser, 0, List.of(), columns);
        }

        /**
         * 【作用】完整构造（columns 为 null 时按空列表处理；buyWindowRemaining/refundIndices 为
         *         爆破图购买窗口剩余秒数与本人全部可退款商品的平铺索引列表）。
         * 【被谁使用】NetworkHandler#sendShopData（服务端下发）与 REQUEST_SHOP 无对局分支（不可购空数据）。
         */
        public static ShopDataS2CPayload create(boolean eligible, boolean bombMode, boolean hasDefuser,
                                                int money, boolean buyWindowOpen, int defuserPrice,
                                                boolean ownedDefuser, int buyWindowRemaining, List<Integer> refundIndices,
                                                List<ColumnData> columns) {
            List<ColumnData> safeCols = columns == null ? List.of() : columns;
            List<Integer> safeRefunds = refundIndices == null ? List.of() : refundIndices;
            return new ShopDataS2CPayload(eligible, bombMode, hasDefuser, money, buyWindowOpen,
                    defuserPrice, ownedDefuser, buyWindowRemaining, safeRefunds, safeCols);
        }

        @Override
        public Id<ShopDataS2CPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】投票 HUD 状态包（S2C，CS2 风格左侧滑入投票面板数据源）：
     *         event=START 发起新投票（客户端从屏幕左侧滑入）、UPDATE 刷新票数/剩余秒数/自己的投票、
     *         END 结束投票（附结果，客户端滑出并移除面板）。多个投票以 voteId 区分、纵向堆叠。
     *         myVote 为接收者本人票态（-1 未投 / 0 反对 / 1 同意），服务端按玩家逐一定向下发；
     *         passed 仅 END 事件有意义（true=投票通过）。
     * 【被谁使用】服务端 QueueManager（开局投票）、VoteManager（踢人/加时/爆破加时投票）、
     *           MatchManager（名牌投票）经 NetworkHandler#sendVoteHud* 发送；
     *           客户端 ClientNetworkHandler 注册接收器 → VoteHudOverlay 更新显示。
     */
    public record VoteHudPayload(
            VoteHudEvent event,
            String voteId,
            String title,
            String initiator,
            int yesVotes,
            int noVotes,
            int remainingSeconds,
            int myVote,
            boolean passed
    ) implements CustomPayload {

        // 【作用】投票 HUD 事件类型：发起 / 计票更新 / 结束
        public enum VoteHudEvent { START, UPDATE, END }

        // 【作用】包类型标识（cssf:vote_hud），由 NetworkHandler 注册并由网络层路由
        public static final Id<VoteHudPayload> ID = new Id<>(
                Identifier.of("cssf", "vote_hud")
        );

        // 文本字段字节上限：标题 128 / 发起者 64 / voteId 128
        private static final int MAX_TITLE_BYTES = 128;
        private static final int MAX_INITIATOR_BYTES = 64;
        private static final int MAX_VOTE_ID_BYTES = 128;

        // 【作用】编解码器：事件枚举 + voteId/标题/发起者 + 票数/剩余秒/本人票态/结果与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, VoteHudPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeEnumConstant(payload.event());
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.voteId() == null ? "" : payload.voteId(), MAX_VOTE_ID_BYTES), MAX_VOTE_ID_BYTES);
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.title() == null ? "" : payload.title(), MAX_TITLE_BYTES), MAX_TITLE_BYTES);
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(
                            payload.initiator() == null ? "" : payload.initiator(), MAX_INITIATOR_BYTES), MAX_INITIATOR_BYTES);
                    buf.writeInt(payload.yesVotes());
                    buf.writeInt(payload.noVotes());
                    buf.writeVarInt(Math.max(0, payload.remainingSeconds()));
                    buf.writeVarInt(payload.myVote());
                    buf.writeBoolean(payload.passed());
                },
                buf -> new VoteHudPayload(
                        buf.readEnumConstant(VoteHudEvent.class),
                        buf.readString(MAX_VOTE_ID_BYTES),
                        buf.readString(MAX_TITLE_BYTES),
                        buf.readString(MAX_INITIATOR_BYTES),
                        buf.readInt(),
                        buf.readInt(),
                        buf.readVarInt(),
                        buf.readVarInt(),
                        buf.readBoolean()
                )
        );

        @Override
        public Id<VoteHudPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】MVP 音乐通知包（S2C）：告诉对局内全体玩家本场/本回合的 MVP 是谁、其选择的音乐名，
     *         以及客户端应延迟多久开始播放（爆破模式需避开胜利音效/语音播报）。
     *         音乐文件的 URL 与哈希由客户端按全局配置的 mvpMusicUrl 自行访问 index_file.json 获取，
     *         本包不携带任何资源直链，避免服务端额外流量与 URL 变更时的同步问题。
     * 【被谁使用】服务端 MvpMusicManager 在回合结束/对局结算时广播；
     *             客户端 ClientNetworkHandler 接收后交给 MvpMusicClientHandler 播放与提示。
     */
    public record MvpMusicPayload(
            String mvpName,
            String musicName,
            int delayMs,
            // MVP 提示栏（HUD 横幅）显示时长毫秒：服务端按所配对的胜利横幅时长下发，
            // 保证 MVP 栏与获胜信息栏一起出现、一起消失（2026-11-12）；<=0 时客户端回退默认时长
            int durationMs,
            boolean bombMode
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:mvp_music），由 NetworkHandler/ClientNetworkHandler 注册
        public static final Id<MvpMusicPayload> ID = new Id<>(
                Identifier.of("cssf", "mvp_music")
        );

        // 【作用】编解码器：MVP 名（≤64 字符）+ 音乐名（≤256 字符）+ 延迟毫秒 + 提示栏时长毫秒 + 是否爆破模式
        public static final PacketCodec<PacketByteBuf, MvpMusicPayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.mvpName(), 64), 64);
                    buf.writeString(NetworkHandler.truncateByUtf8Bytes(payload.musicName(), 256), 256);
                    buf.writeVarInt(Math.max(0, payload.delayMs()));
                    buf.writeVarInt(Math.max(0, payload.durationMs()));
                    buf.writeBoolean(payload.bombMode());
                },
                buf -> new MvpMusicPayload(buf.readString(64), buf.readString(256),
                        buf.readVarInt(), buf.readVarInt(), buf.readBoolean())
        );

        @Override
        public Id<MvpMusicPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】对局玩家主手物品上报包（C2S）：处于对局的客户端每 1 秒上报一次主手物品串
     *         （完整 /give 格式含数据组件，经 ItemStrings.fromStack 导出；空串 = 空手），
     *         服务端记录进会话（仅红蓝成员可写入）并随花名册 JSON 的 "w" 字段下发，
     *         观察者 HUD 据此按 ItemStrings.toStack（与商店解析同规则）完整重建物品渲染——
     *         仅按注册 id 构建默认组件栈会令 TACZ 等模组枪械渲染为紫黑块。
     * 【被谁使用】C2S（客户端→服务端）。客户端 CssfClient 每秒 tick 上报；
     *             服务端 NetworkHandler 注册接收器 → MatchSession.recordHeldItem。
     */
    public record HeldItemPayload(
            String itemString
    ) implements CustomPayload {

        // 物品串线路上限（与商店 ShopDataS2CPayload.ITEM_ID_MAX_CHARS 同口径 2048 字符；
        // 含组件的模组物品串可能很长，超限截断后解析失败即视为未上报）
        public static final int MAX_ITEM_STRING_CHARS = 2048;

        // 【作用】包类型标识（cssf:held_item）
        public static final Id<HeldItemPayload> ID = new Id<>(
                Identifier.of("cssf", "held_item")
        );

        // 【作用】编解码器：完整物品串（≤2048 字符，空串 = 空手）与 PacketByteBuf 互转
        public static final PacketCodec<PacketByteBuf, HeldItemPayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeString(payload.itemString(), MAX_ITEM_STRING_CHARS),
                buf -> new HeldItemPayload(buf.readString(MAX_ITEM_STRING_CHARS))
        );

        @Override
        public Id<HeldItemPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】客户端设置/清除自己 MVP 音乐选择的 C2S 包：musicName 为 index_file.json 中的
     *         music_name（空串 = 清除选择）。服务端校验后写入玩家档案（mvpMusicName 字段）并同步档案。
     * 【被谁使用】客户端 PersonalizeTabPanel（选择/清除按钮）发送；
     *             服务端 NetworkHandler 注册接收器 → PlayerDataManager.setMvpMusic。
     */
    public record SetMvpMusicPayload(
            String musicName
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:set_mvp_music）
        public static final Id<SetMvpMusicPayload> ID = new Id<>(
                Identifier.of("cssf", "set_mvp_music")
        );

        // 【作用】编解码器：音乐名（≤256 字符，空串 = 清除）
        public static final PacketCodec<PacketByteBuf, SetMvpMusicPayload> CODEC = PacketCodec.of(
                (payload, buf) -> buf.writeString(payload.musicName(), 256),
                buf -> new SetMvpMusicPayload(buf.readString(256))
        );

        @Override
        public Id<SetMvpMusicPayload> getId() {
            return ID;
        }
    }

    /**
     * 【作用】客户端设置/清除自己头像绑定的 C2S 包：avatarType 为平台（"qq"/"bili"），
     *         avatarId 为账号数字 ID（QQ号 / B站 UID），空 avatarType 表示清除头像。
     *         服务端只存绑定不存图片直链——头像图片由各客户端按绑定自行获取
     *         （QQ 拼接 qlogo 直链 / B站经 uapis 解析 face 字段）。
     * 【被谁使用】C2S（客户端→服务端）。客户端 PersonalizeTabPanel（保存/清除头像按钮）发送；
     *             服务端 NetworkHandler 注册接收器 → PlayerDataManager.setAvatarBinding（写入档案文件
     *             config/cssf/data/players/<uuid>.json 的 avatarType/avatarId 字段，进服即建档）。
     */
    public record SetFacePayload(
            String avatarType,
            String avatarId
    ) implements CustomPayload {

        // 【作用】包类型标识（cssf:set_face），由 NetworkHandler 注册并由网络层路由
        public static final Id<SetFacePayload> ID = new Id<>(
                Identifier.of("cssf", "set_face")
        );

        // 【作用】编解码器：平台（最长 16 字符，空串 = 清除）+ 账号 ID（最长 32 字符）
        public static final PacketCodec<PacketByteBuf, SetFacePayload> CODEC = PacketCodec.of(
                (payload, buf) -> {
                    buf.writeString(payload.avatarType(), 16);
                    buf.writeString(payload.avatarId(), 32);
                },
                buf -> new SetFacePayload(buf.readString(16), buf.readString(32))
        );

        @Override
        public Id<SetFacePayload> getId() {
            return ID;
        }
    }
}
