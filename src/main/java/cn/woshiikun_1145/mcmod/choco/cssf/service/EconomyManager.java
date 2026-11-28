package cn.woshiikun_1145.mcmod.choco.cssf.service;

import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombInteractionManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.List;
import java.util.UUID;

/**
 * 【作用】爆破图经济系统（仅 gameType=BOMB 的地图对局，价格=匹配内货币非服务器货币）：
 *         CS 标准金额规则（全局可配 GlobalConfig.BombEconomy）——起始金/上限、击杀奖励
 *         （休闲减半）、回合胜负金（全歼/超时 3250，爆炸/拆除 3500）、连败递增败金
 *         （1400 起 +500/回合，封顶 3400，胜方清零）、T 方存活且从未下包战败 0 败金、
 *         安放/拆除个人奖励、购买窗口（冻结时间 + 开局后 N 秒，安放后禁买）与商店扣费购买。
 * 【被谁使用】BombRoundManager（开局/半场/加时重置、回合结算）、NetworkHandler（BUY_ITEM
 *           爆破分支与 REQUEST_SHOP 余额下发）、阶段③（安放/拆除奖励回调）。仅服务端。
 */
public class EconomyManager {

    private static EconomyManager instance;

    /**
     * 【作用】玩家购买记录（退款数据源，key: 玩家 UUID → 商品平铺索引）。
     *         按商品种类各保留一条（同一种商品重复购买只保留最新一条 → 每种商品仅可退款一次），
     *         不同商品互不影响、可同时退款；回合结算/经济重置/开局时清空。
     *         拆弹装备购买以 defuser=true 标记（平铺索引 -1，退款时移除 tag）；
     *         物品购买退款时按配置物品串重新解析快照（与购买同一条解析路径，
     *         避免发放时 NBT 序列化/退款时反序列化的脆弱往返），再按物品+组件精确匹配收回。
     */
    private final java.util.Map<UUID, java.util.Map<Integer, LastPurchase>> purchases = new java.util.HashMap<>();

    /** 单条购买记录：价格 + 是否拆弹装备（按商品种类去重，每种商品各可退款一次）。 */
    private record LastPurchase(int price, boolean defuser) {}

    private EconomyManager() {}

    public static EconomyManager getInstance() {
        if (instance == null) {
            instance = new EconomyManager();
        }
        return instance;
    }

    /** 回合胜负类型（决定胜利金档位）：全歼/超时 → 淘汰金；爆炸/拆除 → 目标金。 */
    public enum WinKind { ELIMINATION, OBJECTIVE }

    /** 取全局经济参数（ConfigManager 缺配置时 BombEconomy 自带 CS 默认值兜底）。 */
    public GlobalConfig.BombEconomy economy() {
        GlobalConfig config = ConfigManager.getInstance().getGlobalConfig();
        return config != null ? config.getBombEconomy() : new GlobalConfig.BombEconomy();
    }

    // ==================== 初始化 / 重置 ====================

    /**
     * 【作用】爆破对局开局初始化：全员发起始金额、双方连败清零。
     * 【被谁使用】BombRoundManager#startFirstRound。仅服务端。
     */
    public void initSession(MatchSession session) {
        GlobalConfig.BombEconomy econ = economy();
        clearPurchases(session);
        session.resetLoseStreaks();
        for (UUID uuid : session.getAllPlayers()) {
            session.setPlayerMoney(uuid, econ.getStartMoney());
        }
    }

    /**
     * 【作用】半场/加时重置：全员金额回起始值、连败清零
     *         （竞技第 13 回合攻防转换、进入加时、加时继续投票通过时调用）。
     * 【被谁使用】BombRoundManager#startRound / decideSeriesState / onOvertimeVoteResult。仅服务端。
     */
    public void resetForPhaseChange(MatchSession session) {
        GlobalConfig.BombEconomy econ = economy();
        clearPurchases(session);
        session.resetLoseStreaks();
        for (UUID uuid : session.getAllPlayers()) {
            session.setPlayerMoney(uuid, econ.getStartMoney());
        }
        broadcastMoney(session, LangUtil.trs("cssf.msg.shop.money_reset", econ.getStartMoney()));
    }

    // ==================== 奖励 ====================

    /**
     * 【作用】击杀奖励：击杀者 +killReward（休闲模式按 casualMoneyMultiplier 缩放）。
     * 【被谁使用】EventListener 有效击杀路径（爆破对局分支，阶段②接入）。仅服务端。
     */
    public void awardKill(MatchSession session, UUID killerUuid) {
        ensureMoney(session, killerUuid);
        GlobalConfig.BombEconomy econ = economy();
        int amount = session.isCompetitive()
                ? econ.getKillReward()
                : (int) Math.round(econ.getKillReward() * econ.getCasualMoneyMultiplier());
        addMoney(session, killerUuid, amount, "cssf.msg.shop.gain_kill");
    }

    /**
     * 【作用】安放 C4 个人奖励：安放者 +plantReward（战败也保留；阶段③安放成功时回调），聊天栏播报到账。
     * 【被谁使用】阶段③安放交互成功路径。仅服务端。
     */
    public void awardPlant(MatchSession session, UUID planterUuid) {
        addMoney(session, planterUuid, economy().getPlantReward(), "cssf.msg.shop.gain_plant");
    }

    /**
     * 【作用】拆除成功个人奖励：拆除者 +defuseReward（与回合胜利金叠加；阶段③拆除成功时回调），聊天栏播报到账。
     * 【被谁使用】阶段③拆除交互成功路径。仅服务端。
     */
    public void awardDefuse(MatchSession session, UUID defuserUuid) {
        addMoney(session, defuserUuid, economy().getDefuseReward(), "cssf.msg.shop.gain_defuse");
    }

    // ==================== 回合结算 ====================

    /**
     * 【作用】回合经济结算（endRound 内广播回合结果后调用）：
     *         胜方全队胜利金（淘汰金/目标金，休闲缩放）；败方连败金（base + streak × step，
     *         封顶 max，休闲缩放；T 方战败时存活且从未下包者 0）；胜方连败清零、败方 +1。
     * 【被谁使用】BombRoundManager#endRound。仅服务端。
     */
    public void settleRound(MatchSession session, int winnerTeam, WinKind winKind) {
        GlobalConfig.BombEconomy econ = economy();
        double mult = session.isCompetitive() ? 1.0 : econ.getCasualMoneyMultiplier();
        // 回合结算后本回合的购买记录作废（退款仅限购买窗口内、当回合有效）
        clearPurchases(session);
        int winBonus = winKind == WinKind.OBJECTIVE
                ? econ.getWinBonusObjective() : econ.getWinBonusElimination();
        int loserTeam = session.getOppositeTeam(winnerTeam);

        // 败金先按当前连败数计算再递增（首败拿 base）
        int streak = loserTeam == 1 ? session.getTeam1LoseStreak() : session.getTeam2LoseStreak();
        int loseBonus = (int) Math.min(
                Math.round((econ.getLoseBonusBase() + (long) streak * econ.getLoseBonusStep()) * mult),
                Math.round(econ.getLoseBonusMax() * mult));

        for (UUID uuid : session.getAllPlayers()) {
            ensureMoney(session, uuid);
            int team = session.getPlayerTeam(uuid);
            boolean isWinner = team == winnerTeam;
            int bonus;
            if (isWinner) {
                bonus = (int) Math.round(winBonus * mult);
            } else {
                // CS 规则：T 方战败且存活、本回合从未安放 C4 → 该玩家拿 0 败金
                boolean tSurvivorNoPlant = session.isTTeam(loserTeam)
                        && !session.isBombEverPlantedThisRound()
                        && !session.isDeadThisRound(uuid);
                bonus = tSurvivorNoPlant ? 0 : loseBonus;
            }
            addMoney(session, uuid, bonus,
                    isWinner ? "cssf.msg.shop.gain_round_win" : "cssf.msg.shop.gain_round_lose");
        }

        session.addLoseStreak(loserTeam);
        // 胜方连败清零（连败金按败方旧 streak 计算后再清零）
        session.resetLoseStreak(winnerTeam);
    }

    // ==================== 购买 ====================

    /**
     * 【作用】购买窗口判定：冻结阶段可买；战斗阶段开局前 N 秒可买（N=buyWindowSeconds）；
     *         炸弹安放后与回合间歇一律禁买。CS 规则同款。
     * 【被谁使用】tryPurchase、ShopDataS2CPayload 窗口状态下发。仅服务端。
     */
    public boolean isBuyWindowOpen(MatchSession session, MapConfig map) {
        if (session == null || map == null || !map.isBombMap()) return false;
        if (session.isBombPlanted() || session.isBombEverPlantedThisRound()) return false;
        if (session.getPhase() == MatchSession.GamePhase.PREPARING) return true;
        if (session.getPhase() == MatchSession.GamePhase.FIGHTING && session.getRoundEndCounter() <= 0) {
            int elapsed = map.getBombSettings().getRoundTimeSeconds() - session.getRemainingSeconds();
            return elapsed <= economy().getBuyWindowSeconds();
        }
        return false;
    }

    /**
     * 【作用】爆破图商店扣费购买：校验购买窗口与余额 → 扣钱 → 发放；
     *         cssf:bomb_defuser（拆弹装备）仅 CT 可购且每人限购一个（持有 tag 时拒绝重复购买），
     *         购买后打玩家 tag（不是物品，不入背包）；
     *         cssf:c4 不可通过商店购买（由回合开始系统指派）。其余商品解析发放（失败退款）。
     *         购买成功后返回 true（NetworkHandler 据此重发商店数据）。
     * 【被谁使用】NetworkHandler BUY_ITEM 爆破分支。仅服务端。
     */
    public boolean tryPurchase(ServerPlayerEntity player, MatchSession session, MapConfig map, int itemIndex) {
        ensureMoney(session, player.getUuid());
        if (!isBuyWindowOpen(session, map)) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.window_closed",
                    economy().getBuyWindowSeconds()), false);
            return false;
        }
        UUID uuid = player.getUuid();
        boolean playerIsT = session.isTTeam(session.getPlayerTeam(uuid));

        // 购买页第 1 列固定项（itemIndex=-1）：拆弹装备（仅 CT，tag 化不入背包；每人限购一个）
        if (itemIndex < 0) {
            int price = economy().getDefuserPrice();
            if (playerIsT) {
                player.sendMessage(LangUtil.tr("cssf.msg.shop.defuse_ct_only"), false);
                return false;
            }
            // 【作用】限购校验：已持有拆弹装备 tag 时拒绝重复购买（再多买无效果且白花钱）
            if (player.getCommandTags().contains(BombInteractionManager.DEFUSE_KIT_TAG)) {
                player.sendMessage(LangUtil.tr("cssf.msg.shop.defuse_owned"), false);
                return false;
            }
            int money = session.getPlayerMoney(uuid);
            if (money < price) {
                player.sendMessage(LangUtil.tr("cssf.msg.shop.insufficient_funds", price, money), false);
                return false;
            }
            session.setPlayerMoney(uuid, money - price);
            player.addCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
            // 记录购买（退款数据源；拆弹装备平铺索引 -1，每种商品各一条 → 各可退款一次）
            recordPurchase(uuid, -1, new LastPurchase(price, true));
            player.sendMessage(LangUtil.tr("cssf.msg.shop.defuse_bought",
                    price, session.getPlayerMoney(uuid)), false);
            return true;
        }

        // 平铺列表（与该队伍购买页下发顺序一致：第 1 列装备列附加商品 → T/CT 分类列顺序拼接；
        // 未配置队伍列时回退通用列/旧版平铺 shopItems）
        List<GlobalConfig.ShopItem> items = map.getBombFlatShopItems(playerIsT);
        if (itemIndex >= items.size()) return false;

        GlobalConfig.ShopItem shopItem = items.get(itemIndex);
        String itemNbt = shopItem.getItemId();
        if (itemNbt == null || itemNbt.isEmpty()) return false;

        // C4 系统指派不可购买
        if (itemNbt.startsWith("cssf:c4")) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.c4_system_only"), false);
            return false;
        }
        if (itemNbt.startsWith("cssf:bomb_defuser")) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.defuse_column_only"), false);
            return false;
        }

        // 适用队伍校验（BOTH/T/CT，配置字段；不限购，钱够就能买）
        String teamRule = shopItem.getTeam();
        if (teamRule.equals("T") && !playerIsT) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.item_t_only"), false);
            return false;
        }
        if (teamRule.equals("CT") && playerIsT) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.item_ct_only"), false);
            return false;
        }

        int price = Math.max(0, shopItem.getPrice());
        int money = session.getPlayerMoney(uuid);
        if (money < price) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.insufficient_funds", price, money), false);
            return false;
        }

        session.setPlayerMoney(uuid, money - price);

        // 解析并发放物品（复用 EquipmentManager 的解析与入包逻辑；失败退款）
        ItemStack stack = InventoryManager.getInstance().parseAndBuild(player, itemNbt);
        if (stack == null || stack.isEmpty()) {
            session.setPlayerMoney(uuid, money);
            player.sendMessage(LangUtil.tr("cssf.msg.shop.item_invalid_refunded"), false);
            return false;
        }
        player.getInventory().offerOrDrop(stack);

        // 记录购买：退款时按配置物品串重新解析快照（与购买同一条解析路径），
        // 再按物品+组件精确匹配收回（防"扔掉物品后白拿退款"）
        recordPurchase(uuid, itemIndex, new LastPurchase(price, false));

        player.sendMessage(LangUtil.tr("cssf.msg.shop.bought",
                price, session.getPlayerMoney(uuid)), false);
        return true;
    }

    // ==================== 退款 ====================

    /**
     * 【作用】撤销本人对指定商品的最近一次购买（商店 ↺ 撤回按钮入口，按平铺商品索引）：
     *         校验购买窗口 → 取该商品的购买记录 → 收回物品（按配置物品串重新解析快照，
     *         在主背包/副手/盔甲中按物品+组件精确匹配并移除一个；找不到则拒绝，防丢弃后刷钱）
     *         或移除拆弹装备 tag → 返还金额（退款精确返还，不受余额上限封顶）→ 清除该商品记录。
     *         不同商品的记录互不影响，可分别退款；同一商品退款一次后记录清除（不可重复退）。
     * @param itemIndex 商品平铺索引（-1 = 拆弹装备）
     * @return true = 退款成功（调用方重发商店数据刷新余额与撤回标记）
     * 【被谁使用】NetworkHandler REFUND_ITEM 分支。仅服务端。
     */
    public boolean refundPurchase(ServerPlayerEntity player, MatchSession session, MapConfig map, int itemIndex) {
        UUID uuid = player.getUuid();
        java.util.Map<Integer, LastPurchase> own = purchases.get(uuid);
        LastPurchase purchase = own == null ? null : own.get(itemIndex);
        if (purchase == null) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.no_refund_record"), false);
            return false;
        }
        if (!isBuyWindowOpen(session, map)) {
            player.sendMessage(LangUtil.tr("cssf.msg.shop.refund_window_closed"), false);
            return false;
        }

        if (purchase.defuser()) {
            // 拆弹装备：tag 态收回（已使用拆弹器后 tag 仍在，同样撤回并返款）
            if (!player.getCommandTags().contains(BombInteractionManager.DEFUSE_KIT_TAG)) {
                player.sendMessage(LangUtil.tr("cssf.msg.shop.defuse_refund_error"), false);
                own.remove(itemIndex);
                return false;
            }
            player.removeCommandTag(BombInteractionManager.DEFUSE_KIT_TAG);
        } else {
            // 物品购买：按配置物品串重新解析快照（与购买时 parseAndBuild 同一条解析路径，
            // 组件确定性一致），再按物品+组件精确匹配收回一个
            boolean playerIsT = session.isTTeam(session.getPlayerTeam(uuid));
            List<GlobalConfig.ShopItem> items = map.getBombFlatShopItems(playerIsT);
            String itemNbt = itemIndex >= 0 && itemIndex < items.size()
                    ? items.get(itemIndex).getItemId() : null;
            ItemStack snapshot = itemNbt == null || itemNbt.isEmpty()
                    ? null : InventoryManager.getInstance().parseAndBuild(player, itemNbt);
            if (snapshot == null || snapshot.isEmpty()) {
                player.sendMessage(LangUtil.tr("cssf.msg.shop.refund_record_invalid"), false);
                own.remove(itemIndex);
                return false;
            }
            if (!removeMatchingStack(player, snapshot)) {
                player.sendMessage(LangUtil.tr("cssf.msg.shop.refund_item_missing"), false);
                return false;
            }
        }

        // 精确返还金额（退款为扣款的回滚，不参与余额上限封顶），清除该商品购买记录
        session.setPlayerMoney(uuid, session.getPlayerMoney(uuid) + purchase.price());
        own.remove(itemIndex);
        player.sendMessage(LangUtil.tr("cssf.msg.shop.refunded",
                purchase.price(), session.getPlayerMoney(uuid)), false);
        return true;
    }

    /**
     * 本人全部可退款商品的平铺索引（含拆弹装备 -1；无可退款 = 空列表），
     * 随商店数据下发供客户端逐格显示 ↺ 撤回按钮。
     */
    public List<Integer> refundIndicesOf(UUID uuid) {
        java.util.Map<Integer, LastPurchase> own = purchases.get(uuid);
        return own == null || own.isEmpty() ? List.of() : List.copyOf(own.keySet());
    }

    /** 记录一次购买（按商品平铺索引去重：同一种商品重复购买覆盖旧记录 → 每种商品仅可退款一次）。 */
    private void recordPurchase(UUID uuid, int itemIndex, LastPurchase purchase) {
        purchases.computeIfAbsent(uuid, k -> new java.util.HashMap<>()).put(itemIndex, purchase);
    }

    /** 清空指定对局全部玩家的购买记录（开局/经济重置/回合结算时调用）。 */
    public void clearPurchases(MatchSession session) {
        for (UUID uuid : session.getAllPlayers()) {
            purchases.remove(uuid);
        }
    }

    /**
     * 从背包（主背包 36 格 + 副手 + 盔甲）中精确移除一个与快照"物品+组件"完全一致的物品：
     * 同类多件时优先移除可堆叠完整一组中的一件；任何格都不匹配返回 false（不改动背包）。
     */
    private boolean removeMatchingStack(ServerPlayerEntity player, ItemStack snapshot) {
        var inventory = player.getInventory();
        // 1) 主背包：找第一格可堆叠且数量 > 1 的匹配物品拆一件
        for (int i = 0; i < inventory.main.size(); i++) {
            ItemStack stack = inventory.main.get(i);
            if (stack.isEmpty() || !ItemStack.areItemsAndComponentsEqual(stack, snapshot)) continue;
            if (stack.getCount() > 1) {
                stack.decrement(1);
                return true;
            }
        }
        // 2) 主背包数量 1 的匹配物品整格移除
        for (int i = 0; i < inventory.main.size(); i++) {
            ItemStack stack = inventory.main.get(i);
            if (!stack.isEmpty() && ItemStack.areItemsAndComponentsEqual(stack, snapshot)) {
                inventory.main.set(i, ItemStack.EMPTY);
                return true;
            }
        }
        // 3) 副手与盔甲
        if (!inventory.offHand.isEmpty() && ItemStack.areItemsAndComponentsEqual(inventory.offHand.getFirst(), snapshot)) {
            inventory.offHand.set(0, ItemStack.EMPTY);
            return true;
        }
        for (int i = 0; i < inventory.armor.size(); i++) {
            ItemStack stack = inventory.armor.get(i);
            if (!stack.isEmpty() && ItemStack.areItemsAndComponentsEqual(stack, snapshot)) {
                inventory.armor.set(i, ItemStack.EMPTY);
                return true;
            }
        }
        return false;
    }

    // ==================== 购买窗口剩余时间 ====================

    /**
     * 【作用】计算购买窗口剩余秒数（商店顶部"剩余购买时间"显示用）：
     *         冻结阶段（PREPARING）= 冻结倒计时 + 窗口秒数；战斗阶段开局前 N 秒内 = 窗口倒计时；
     *         窗口关闭（安放后/超时/其他阶段）= 0。
     * 【被谁使用】NetworkHandler#sendShopData（随商店数据下发）。仅服务端。
     */
    public int getBuyWindowRemaining(MatchSession session, MapConfig map) {
        if (!isBuyWindowOpen(session, map)) return 0;
        GlobalConfig.BombEconomy econ = economy();
        if (session.getPhase() == MatchSession.GamePhase.PREPARING) {
            return session.getRemainingSeconds() + econ.getBuyWindowSeconds();
        }
        int elapsed = map.getBombSettings().getRoundTimeSeconds() - session.getRemainingSeconds();
        return Math.max(0, econ.getBuyWindowSeconds() - elapsed);
    }

    // 各对局购买窗口状态缓存（sessionId → 是否开启），状态翻转瞬间推送（订阅制）
    private final java.util.Map<String, Boolean> windowStateCache = new java.util.HashMap<>();

    /**
     * 【作用】购买窗口状态翻转检测（订阅制推送核心，替代客户端轮询）：
     *         爆破对局每 tick 调用，窗口开启/关闭状态变化的瞬间向全体在线成员
     *         推送一次商店数据（余额/窗口/装备列随包刷新）。
     * 【被谁使用】MatchManager.tick（爆破对局分支，每 tick）。
     */
    public void checkWindowFlip(MatchSession session, MapConfig map) {
        if (session.getPhase() == MatchSession.GamePhase.ENDED) {
            windowStateCache.remove(session.getSessionId());
            return;
        }
        boolean open = isBuyWindowOpen(session, map);
        Boolean prev = windowStateCache.get(session.getSessionId());
        if (prev == null || prev != open) {
            windowStateCache.put(session.getSessionId(), open);
            cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler.sendShopDataToTeam(session);
        }
    }

    // ==================== 工具 ====================

    /**
     * 懒初始化金钱记录：中途补位/新加入玩家无记录时补发起始金额
     * （开局由 initSession 全量发放，此处兜底覆盖遗漏路径）。
     */
    private void ensureMoney(MatchSession session, UUID uuid) {
        if (!session.hasMoneyRecord(uuid)) {
            session.setPlayerMoney(uuid, economy().getStartMoney());
        }
    }

    /**
     * 【作用】余额增加并封顶 maxMoney；实际入账大于 0 且玩家在线时在聊天栏播报到账
     *         （noticeKey 为 zh_cn.json 翻译键，内含一个 %s 占位符填实际入账金额——
     *         余额封顶缩水时显示差值而非配置奖励额）。仅用于正向奖励；
     *         购买扣费/退款走 setPlayerMoney 自带各自提示，不经本方法。
     * 【被谁使用】awardKill/awardPlant/awardDefuse/settleRound。仅服务端。
     * 参数：session 对局会话；uuid 目标玩家；amount 奖励金额（封顶前，≤0 直接忽略）；
     *       noticeKey 到账提示翻译键
     * 返回值：无
     */
    public void addMoney(MatchSession session, UUID uuid, int amount, String noticeKey) {
        if (amount <= 0) return;
        int before = session.getPlayerMoney(uuid);
        int capped = Math.min(before + amount, economy().getMaxMoney());
        if (capped <= before) return;
        session.setPlayerMoney(uuid, capped);
        // 到账提示（玩家离线则静默入账；消费端无法接收）
        MinecraftServer server = Cssf.getServer();
        ServerPlayerEntity player = server == null ? null : server.getPlayerManager().getPlayer(uuid);
        if (player != null) {
            player.sendMessage(LangUtil.tr(noticeKey, capped - before), false);
        }
    }

    /**
     * 【作用】向对局全员广播消息（经济播报：购买窗口开启/关闭、经济重置等），
     *         复用 NetworkHandler 的对局广播通道。
     * 【被谁使用】resetForPhaseChange（经济重置播报）、阶段③（购买窗口提示）。仅服务端。
     */
    public void broadcastMoney(MatchSession session, String message) {
        NetworkHandler.broadcastToMatch(session, message);
    }
}
