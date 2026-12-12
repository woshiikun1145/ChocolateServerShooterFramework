package cn.woshiikun_1145.mcmod.choco.cssf.client.hud;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 【作用】观察者 HUD（OB 布局，CS 赛事直播风格）：观察者观战期间替代常规 CS2 顶部队伍栏——
 *         顶部中央对局面板（地图显示名 + 红蓝比分 + 回合数/倒计时）与左下/右下的独立玩家卡片堆叠
 *         （每个玩家一张独立格子，按队伍上下堆叠）。
 *         卡片设计（参考 CS 直播）：底色为队伍对应颜色（死亡竞赛红队红/蓝队蓝，爆破 T 方黄/CT 方蓝），
 *         内容自左向右 = 玩家序号大字 + 信息区（战队缩写小字[仅该玩家已加入战队时显示] / 玩家名 /
 *         "K n | D n | K/D x.x" / 金额[仅爆破图]）+ 玩家头像 + 手持物品图标 + HP 大数字。
 *         死亡表现（参考 CS 直播）：死亡后 HP 数字与手持物品先淡出（0.3 秒）→ 格子宽度缩短至
 *         原来的 2/3（0.6 秒），缩短同时骷髅头文字"☠"渐显、底色灰化（最终效果=灰底 + 头像保留 +
 *         右缘骷髅）；名字/击杀/金额保持显示。
 *         数据完全复用 HudOverlay 解析的 HUD 快照（花名册扩展 h/m/w 字段由服务端每秒下发）；
 *         支持 /cssf debug hud_test spectate_ui t|f 本地模拟数据调试（不影响真实对局 HUD）。
 * 【被谁使用】HudOverlay#onHudRender（ob 标记为 true 时分流调用；调试开关直接进入）。仅客户端。
 */
@Environment(EnvType.CLIENT)
final class ObserverHudOverlay {

    // ==================== 调试模式（/cssf debug hud_test spectate_ui） ====================
    // true = 使用本地模拟数据渲染（不读真实 HUD 快照，不影响真实对局）
    private static volatile boolean debugMode = false;

    /** 【作用】切换 OB HUD 调试模式（HUDTEST 通道调用）。仅客户端。 */
    static void setDebug(boolean enable) {
        debugMode = enable;
    }

    /** 【作用】查询 OB HUD 是否处于调试模式。仅客户端。 */
    static boolean isDebug() {
        return debugMode;
    }

    // ==================== 死亡过渡跟踪（真实数据路径） ====================
    // 各玩家上一次下发的 HP（检测 >0 → 0 的死亡瞬间）
    private static final Map<UUID, Integer> lastHp = new HashMap<>();
    // 各玩家死亡时刻戳（毫秒；死亡过渡序列起点，重生时移除）
    private static final Map<UUID, Long> deathAt = new HashMap<>();
    // 死亡过渡时序（总时长 0.25s）：0~0.1s HP/武器淡出 → 0.1~0.25s 宽度缩短至 2/3 + 骷髅渐显 + 底色灰化
    private static final long DEATH_FADE_MS = 100;
    private static final long DEATH_SHRINK_MS = 150;
    // 死亡骷髅头文字（按需求以文字形式显示）
    private static final String SKULL_TEXT = "☠";

    // ==================== HP 背景条（卡片背景=生命值条，图 2/3/4 语义） ====================
    // 受伤红段动画时序：受伤后 0.5s 内无变化保持 → 0.3s 滑出（宽度收缩至 0）
    private static final long HP_HOLD_MS = 500;
    private static final long HP_SLIDE_MS = 300;
    // 各玩家最近一次 HP 下降的变化前 HP 快照（红段右缘位置）与变化时刻
    private static final Map<UUID, Integer> hpBeforeChange = new HashMap<>();
    private static final Map<UUID, Long> hpChangeAt = new HashMap<>();
    // 卡片空血区底色（灰）：血量不满时填充段右侧露出，死亡/离线整卡灰
    private static final int BG_EMPTY = 0xC6AAAAAA;
    // 受伤红段颜色（本次损失的血量区，滑出后露出灰底）
    private static final int HP_DAMAGE = 0xC0FF4040;

    // ==================== 卡片布局常量（GUI 缩放坐标） ====================
    // 存活卡片尺寸与间距（死亡最终宽 = CARD_W × 2/3）
    private static final int CARD_W = 146;
    private static final int CARD_H = 26;
    private static final int CARD_GAP = 2;
    /** 单侧最多渲染卡片数（超出在堆叠顶部提示"还有 N 人"，防极端人数撑出屏幕） */
    private static final int MAX_ROWS = 10;
    // 卡片内分区（存活态坐标，相对卡片左缘）：序号 | 信息区 | 头像 | 手持物品 | HP 数字
    private static final int INFO_X = 12;
    private static final int AV_X = 82;
    /** 死亡终态头像位置（宽度缩短后左移，与骷髅共处 2/3 卡片内；过渡期间平滑移动） */
    private static final int AV_DEAD_X = 79;
    private static final int AV_SIZE = 16;
    private static final int ITEM_X = 100;
    private static final int ITEM_SIZE = 16;
    /** 死亡终态在 2/3 宽度基础上额外加宽的像素（给骷髅头完整显示留位，边框随之右移） */
    private static final int DEAD_EXTRA_W = 8;
    // 卡片字号（整体偏小，K/D 行最小以容纳完整三段数据）
    private static final float IDX_SCALE = 0.8f;
    private static final float CLAN_SCALE = 0.5f;
    private static final float NAME_SCALE = 0.85f;
    private static final float KD_SCALE = 0.55f;
    private static final float MONEY_SCALE = 0.7f;
    private static final float HP_SCALE = 0.8f;
    private static final float SKULL_SCALE = 0.6f;

    // 顶部对局面板尺寸
    private static final int TOP_W = 150;
    private static final int TOP_H = 32;
    // 与常规 HUD 相同的顶部起点
    private static final int TOP_Y = 2;

    // 卡片底色（半透明队伍色）：死亡竞赛红/蓝；爆破 T 黄/CT 蓝
    private static final int BG_RED = 0xC6B03030;
    private static final int BG_BLUE = 0xC62E62B4;
    private static final int BG_T = 0xC6B8860B;

    // 【作用】主手物品渲染缓存（物品串 → 解析后的 ItemStack；解析失败缓存 null 避免每帧重复解析）
    private static final Map<String, ItemStack> ITEM_CACHE = new HashMap<>();

    // 工具容器，禁止实例化
    private ObserverHudOverlay() {
    }

    /**
     * 【作用】单帧视图数据快照：调试模式取本地模拟数据，真实模式取 HudOverlay 解析的服务端推送。
     *         统一数据入口，渲染逻辑不再区分数据来源。
     */
    private record ViewData(String mapDisplay, int redKills, int blueKills, boolean bombMode,
                            int wins1, int wins2, int tTeam, int roundNumber,
                            int remainingSeconds, boolean bombPlanted, int bombTimerSeconds,
                            List<HudOverlay.RosterEntry> roster) {}

    /**
     * 【作用】观察者 HUD 每帧渲染入口：调试模式用本地模拟数据，真实模式从 HudOverlay 静态快照取数，
     *         随后统一走内部渲染（顶部对局面板 + 左下/右下玩家卡片堆叠）。
     * 【被谁使用】HudOverlay#onHudRender（ob 标记为 true 或调试开关开启时）。仅客户端。
     */
    static void draw(DrawContext context, TextRenderer tr, int centerX, int screenH) {
        ViewData view = debugMode ? mockView() : realView();
        drawInternal(context, tr, centerX, screenH, view);
    }

    /** 【作用】从 HudOverlay 解析的服务端推送快照构建视图数据（地图显示名按配置缓存解析）。 */
    private static ViewData realView() {
        String mapDisplay = "";
        if (!HudOverlay.mapName.isEmpty()) {
            MapConfig cfg = ConfigDataCache.getInstance().getMap(HudOverlay.mapName);
            String display = cfg != null ? cfg.getDisplayName() : "";
            mapDisplay = display == null || display.isEmpty() ? HudOverlay.mapName : display;
        }
        // 真实数据路径：逐帧比对 HP 检测死亡瞬间（>0 → 0），记录过渡起点
        updateDeathTracking(HudOverlay.roster);
        return new ViewData(mapDisplay, HudOverlay.redKills, HudOverlay.blueKills,
                HudOverlay.bombMode, HudOverlay.wins1, HudOverlay.wins2, HudOverlay.tTeam,
                HudOverlay.roundNumber, HudOverlay.remainingSeconds,
                HudOverlay.bombPlanted, HudOverlay.bombTimerSeconds, HudOverlay.roster);
    }

    /**
     * 【作用】死亡过渡跟踪：HP 从 >0 变 0 时记录死亡时刻（过渡序列起点）；
     *         HP 恢复 >0（重生）时清除。按帧比对，条目数很小开销可忽略。
     * 【被谁使用】realView（每帧）。仅客户端。
     */
    private static void updateDeathTracking(List<HudOverlay.RosterEntry> roster) {
        long now = System.currentTimeMillis();
        for (HudOverlay.RosterEntry e : roster) {
            Integer prev = lastHp.put(e.uuid(), e.hp());
            if (e.hp() <= 0) {
                // 首次观测到非正 HP（上一帧 >0 或无记录——覆盖中途进入观战看到的已死玩家）时
                // 记为死亡瞬间，否则该玩家永远以存活态卡片显示血量 0
                if (prev == null || prev > 0) {
                    deathAt.put(e.uuid(), now);
                }
            } else {
                deathAt.remove(e.uuid());
            }
            // 【作用】HP 背景条受伤红段跟踪：HP 下降（受伤/死亡）时记录变化前 HP 与时刻，
            //        上升（治疗/重生）时清除红段
            if (prev != null && prev != e.hp()) {
                if (e.hp() < prev) {
                    hpBeforeChange.put(e.uuid(), prev);
                    hpChangeAt.put(e.uuid(), now);
                } else {
                    hpBeforeChange.remove(e.uuid());
                    hpChangeAt.remove(e.uuid());
                }
            }
        }
    }

    /**
     * 【作用】死亡过渡进度（毫秒，自死亡时刻起）：用于分段计算淡出/缩短/骷髅各阶段；
     *         非死亡/无记录返回 -1（表示存活）。
     * 【被谁使用】drawTeamCards（每帧）。仅客户端。
     */
    private static long deathElapsed(UUID uuid) {
        Long died = deathAt.get(uuid);
        return died == null ? -1 : System.currentTimeMillis() - died;
    }

    // ==================== 调试模拟数据 ====================

    // 模拟对局红队（全员同战队 FAL）
    private static List<HudOverlay.RosterEntry> mockRed = null;
    // 模拟对局蓝队（战队混杂 + 有人未加入战队，演示"无战队不显示缩写行"）
    private static List<HudOverlay.RosterEntry> mockBlue = null;
    // 模拟死亡演示玩家（红队 5 号）：每 4 秒循环，后 1.5 秒死亡（完整演示淡出→缩短→骷髅）
    private static final UUID MOCK_DEAD_UUID = UUID.fromString("00000000-0000-0000-0000-0000000000d5");

    /**
     * 【作用】构建调试模拟视图：两队各 5 人（红队全员同战队、蓝队战队混杂含无战队者），
     *         红队 5 号每 4 秒循环死亡 1.5 秒（完整演示 HP 淡出 → 缩短 → 骷髅渐显序列）。
     *         模拟数据不写 HudOverlay 静态字段，真实对局 HUD 不受影响。
     * 【被谁使用】draw（调试模式每帧）。仅客户端。
     */
    private static ViewData mockView() {
        if (mockRed == null) {
            mockRed = new ArrayList<>();
            mockRed.add(entry("00000000-0000-0000-0000-0000000000d1", "TESSES", 1, 7, 2, 100, "minecraft:diamond_sword", 4750, "FAL"));
            mockRed.add(entry("00000000-0000-0000-0000-0000000000d2", "KYOUSUKE", 1, 4, 1, 87, "minecraft:bow", 3100, "FAL"));
            mockRed.add(entry("00000000-0000-0000-0000-0000000000d3", "KARRIGAN", 1, 2, 3, 64, "minecraft:iron_sword", 2700, "FAL"));
            mockRed.add(entry("00000000-0000-0000-0000-0000000000d4", "MONESY", 1, 9, 0, 100, "minecraft:crossbow", 5500, "FAL"));
            mockRed.add(entry(MOCK_DEAD_UUID.toString(), "NIKO", 1, 5, 2, 100, "minecraft:diamond_axe", 1200, "FAL"));
            mockBlue = new ArrayList<>();
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e1", "YUURIH", 2, 3, 1, 100, "minecraft:diamond_sword", 4300, "FUR"));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e2", "FALLEN", 2, 1, 2, 55, "minecraft:bow", 800, "FUR"));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e3", "WOLODAY", 2, 0, 0, 100, "", 4300, ""));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e4", "YEKNIDAS", 2, 2, 2, 33, "minecraft:iron_sword", 2100, "FUR"));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e5", "SKULLZ", 2, 4, 1, 100, "minecraft:crossbow", 4300, "FUR"));
        }
        // 死亡演示循环：每 4 秒一个周期，最后 1.5 秒为死亡状态（deathAt 随周期推进，可重入过渡）
        long cycle = System.currentTimeMillis() % 4000;
        int deadHp = cycle >= 2500 ? 0 : 100;
        List<HudOverlay.RosterEntry> red = new ArrayList<>();
        for (HudOverlay.RosterEntry e : mockRed) {
            red.add(e.uuid().equals(MOCK_DEAD_UUID)
                    ? new HudOverlay.RosterEntry(e.uuid(), e.name(), e.team(), e.kills(), e.deaths(),
                            e.lastLifeKills(), e.clanAbbr(), e.clanName(), e.badge(),
                            e.avatarType(), e.avatarId(), e.defuseKit(), deadHp, e.maxHp(), e.money(), e.weapon())
                    : e);
        }
        if (deadHp == 0) {
            // 覆盖死亡时刻为本周期死亡起点（保证每周期都能完整演示过渡序列）
            deathAt.put(MOCK_DEAD_UUID, System.currentTimeMillis() - (cycle - 2500));
        } else {
            deathAt.remove(MOCK_DEAD_UUID);
        }
        List<HudOverlay.RosterEntry> roster = new ArrayList<>(red);
        roster.addAll(mockBlue);
        return new ViewData("OB 调试预览", 8, 6, true, 2, 0, 1, 3, 100, false, 0, roster);
    }

    /** 【作用】构建模拟花名册条目（空头像绑定/徽标；hp/money/w 供观察者卡片渲染，maxHp 固定 100=调试演示用 100 制血量）。 */
    private static HudOverlay.RosterEntry entry(String uuid, String name, int team, int kills, int deaths,
                                                int hp, String weapon, int money, String clanAbbr) {
        return new HudOverlay.RosterEntry(UUID.fromString(uuid), name, team, kills, deaths, 0,
                clanAbbr, clanAbbr.isEmpty() ? "" : "TEAM " + clanAbbr, "",
                "", "", false, hp, 100, money, weapon);
    }

    // ==================== 渲染 ====================

    /**
     * 【作用】观察者 HUD 内部渲染：顶部对局面板 + 左下/右下玩家卡片堆叠，
     *         透明度复用 HudOverlay 淡入淡出系数。
     * 【被谁使用】draw（每帧）。仅客户端。
     */
    private static void drawInternal(DrawContext context, TextRenderer tr, int centerX, int screenH, ViewData view) {
        drawTopPanel(context, tr, centerX, view);
        // 左下：红队（死亡竞赛）或 T 方（爆破）；右下：蓝队或 CT 方。队伍在开局时确定，不随攻防互换
        drawTeamCards(context, tr, 1, true, screenH, view);
        drawTeamCards(context, tr, 2, false, screenH, view);
    }

    // ==================== 顶部对局面板 ====================

    /**
     * 【作用】顶部中央对局面板：第一行地图显示名（金色），第二行红蓝比分大字
     *         （爆破图显示回合胜场并带 T/CT 标签，死亡竞赛图显示击杀比分），
     *         第三行"回合 N · 倒计时"（C4 已安放时切换为红色 C4 倒计时）。
     * 【被谁使用】drawInternal（每帧）。
     */
    private static void drawTopPanel(DrawContext context, TextRenderer tr, int centerX, ViewData view) {
        int x = centerX - TOP_W / 2;
        int y = TOP_Y;
        context.fill(x, y, x + TOP_W, y + TOP_H, HudOverlay.applyFade(0xA6000000));
        context.drawBorder(x, y, TOP_W, TOP_H, HudOverlay.applyFade(0x55FFFFFF));

        // 第一行：地图显示名
        if (!view.mapDisplay().isEmpty()) {
            HudOverlay.drawScaledText(context, tr, "§6" + view.mapDisplay(), centerX, y + 2, 0.75f, 0xFFAA00, true);
        }

        // 第二行：比分（爆破=回合胜场带 T/CT 标签；死亡竞赛=击杀比分，领先亮色）
        String scoreText;
        if (view.bombMode()) {
            scoreText = view.tTeam() == 1
                    ? "§eT " + view.wins1() + " §8: §9" + view.wins2() + " CT"
                    : "§9CT " + view.wins2() + " §8: §e" + view.wins1() + " T";
        } else {
            String redColor = view.redKills() >= view.blueKills() ? "§c" : "§4";
            String blueColor = view.blueKills() >= view.redKills() ? "§9" : "§1";
            scoreText = redColor + view.redKills() + " §8: " + blueColor + view.blueKills();
        }
        HudOverlay.drawScaledText(context, tr, scoreText, centerX, y + 9, 1.1f, 0xFFFFFF, true);

        // 第三行：回合数（爆破图）+ 倒计时（C4 已安放切红色 C4 倒计时，与常规 HUD 同口径）
        String timeText;
        int timeColor;
        if (view.bombMode() && view.bombPlanted()) {
            timeText = "§cC4 " + HudOverlay.formatTime(Math.max(0, view.bombTimerSeconds()));
            timeColor = 0xFFFF5555;
        } else {
            int t = Math.max(0, view.remainingSeconds());
            timeText = HudOverlay.formatTime(t);
            timeColor = t <= 30 ? 0xFFFF5555 : t <= 60 ? 0xFFFFAA00 : 0xFFEEEEEE;
        }
        if (view.bombMode()) {
            timeText = LangUtil.trs("cssf.hud.ob.round", view.roundNumber()) + " §8· " + timeText;
        }
        HudOverlay.drawScaledText(context, tr, timeText, centerX, y + TOP_H - 10, 0.75f, timeColor, true);
    }

    // ==================== 左下/右下玩家卡片堆叠 ====================

    /**
     * 【作用】一侧队伍的玩家卡片堆叠（每个玩家一张独立格子，自屏幕底部向上堆叠）：
     *         左侧贴屏幕左缘（红队/T 方），右侧贴屏幕右缘（蓝队/CT 方）；
     *         死亡卡片宽度动画变化时右队保持右缘对齐、左队保持左缘对齐。
     *         底色为队伍对应颜色（死亡竞赛红/蓝；爆破 T 黄/CT 蓝）。
     * 【被谁使用】drawInternal（每帧左右各一次）。
     */
    private static void drawTeamCards(DrawContext context, TextRenderer tr, int team,
                                      boolean leftSide, int screenH, ViewData view) {
        List<HudOverlay.RosterEntry> entries = new ArrayList<>();
        for (HudOverlay.RosterEntry e : view.roster()) {
            if (e.team() == team) entries.add(e);
        }
        int rows = Math.min(entries.size(), MAX_ROWS);
        // 自底部向上堆叠：第 i 张卡片底缘 = 屏幕底 - 2 - i×(卡高+间距)
        int y = screenH - 2 - CARD_H;
        for (int i = 0; i < rows; i++) {
            int index = i + 1; // 卡片左侧大数字 = 玩家序号（队伍内 1 起编）
            drawPlayerCard(context, tr, entries.get(i), index, team, leftSide, y, view);
            y -= CARD_H + CARD_GAP;
        }
        // 超出上限的提示（堆叠顶部上方一行）
        if (entries.size() > rows) {
            String more = LangUtil.trs("cssf.hud.ob.more_players", entries.size() - rows);
            int hintX = leftSide ? 2 : context.getScaledWindowWidth() - tr.getWidth(Text.literal(more)) - 2;
            context.drawText(tr, more, hintX, y, HudOverlay.applyFade(0xFFCCCCCC), true);
        }
    }

    /**
     * 【作用】单张玩家卡片（图 2 设计）：底色为队伍对应颜色，内容自左向右 =
     *         序号大字 + 信息区（战队缩写小字[仅该玩家已加入战队时显示] / 玩家名 /
     *         "K n | D n | K/D x.x" / 金额[仅爆破图]）+ 玩家头像 + 手持物品图标 + HP 大数字。
     *         死亡过渡序列（自死亡时刻起）：0~0.3s HP 数字与手持物品淡出 → 0.3~0.9s
     *         宽度缩短至 2/3（右队右缘对齐/左队左缘对齐）同时骷髅头文字"☠"渐显、底色灰化（图三）。
     * 【被谁使用】drawTeamCards（每帧每卡片）。仅客户端。
     */
    private static void drawPlayerCard(DrawContext context, TextRenderer tr, HudOverlay.RosterEntry e,
                                       int index, int team, boolean leftSide, int y, ViewData view) {
        boolean offline = e.hp() < 0;
        long elapsed = offline ? -1 : deathElapsed(e.uuid());

        // 死亡过渡进度：fadeT=HP/武器淡出；shrinkT=宽度缩短与骷髅渐显
        float fadeT = 0f;
        float shrinkT = 0f;
        if (elapsed >= 0) {
            fadeT = clamp01(elapsed / (float) DEATH_FADE_MS);
            shrinkT = clamp01((elapsed - DEATH_FADE_MS) / (float) DEATH_SHRINK_MS);
        }

        // 卡片宽度：存活 = CARD_W，死亡随 shrinkT 线性缩短至 2/3 并加宽 DEAD_EXTRA_W（骷髅完整入框，
        // 边框随之右移）；左队左缘对齐，右队右缘对齐
        int width = Math.round(CARD_W * (1 - shrinkT / 3f)) + Math.round(DEAD_EXTRA_W * shrinkT);
        int scaledW = context.getScaledWindowWidth();
        int x = leftSide ? 2 : scaledW - 2 - width;

        // 底色：空血灰底（血量比例的队色填充由 HP 背景条绘制；死亡/离线填充归零自然灰化，
        // 图 2/3 语义：队色填充段=当前血量、灰=空血区、红=受伤损失段）；文字随 shrinkT 变淡
        context.fill(x, y, x + width, y + CARD_H, HudOverlay.applyFade(BG_EMPTY));
        // 【作用】HP 背景条（图 2/3/4 语义）：队色填充段从卡片左缘铺 (hp/maxHp) 比例宽度，
        //        受伤红段紧随其后（0.5s 内无变化后 0.3s 滑出露出灰底）；内缩 1px 避开边框
        drawHpBarBackground(context, e, team, view, x, y, width);
        context.drawBorder(x, y, width, CARD_H, HudOverlay.applyFade(0x66FFFFFF));
        int textBase = mixColor(0xFFFFFFFF, 0xFFBBBBBB, shrinkT);

        // 内容裁剪：宽度缩短动画期间裁掉右侧溢出内容
        context.enableScissor(x, y, x + width, y + CARD_H);
        try {
            // 序号大字（左缘，垂直居中）
            HudOverlay.drawScaledText(context, tr, String.valueOf(index), x + 2, y + CARD_H / 2f - 4,
                    IDX_SCALE, textBase, false);

            // 信息区：战队缩写小字（仅该玩家已加入战队时显示；完整显示不打省略号）
            int infoX = x + INFO_X;
            boolean hasClan = e.clanAbbr() != null && !e.clanAbbr().isEmpty();
            if (hasClan) {
                HudOverlay.drawScaledText(context, tr, e.clanAbbr(), infoX, y + 1,
                        CLAN_SCALE, withAlphaMul(textBase, 0.8f), false);
            }
            // 玩家名（完整显示，不打省略号）
            HudOverlay.drawScaledText(context, tr, e.name() == null ? "?" : e.name(), infoX, y + 5,
                    NAME_SCALE, textBase, false);
            // K/D 行（完整显示，不打省略号；死亡 0 杀也如实显示，参考图三保留）
            double kd = e.deaths() == 0 ? e.kills() : (double) e.kills() / e.deaths();
            String kdLine = LangUtil.trs("cssf.hud.ob.card_kd", e.kills(), e.deaths(),
                    String.format("%.1f", kd));
            HudOverlay.drawScaledText(context, tr, kdLine, infoX, y + 13,
                    KD_SCALE, withAlphaMul(textBase, 0.85f), false);
            // 金额（仅爆破图，金色；死亡保持显示，参考图三）
            if (view.bombMode() && e.money() >= 0) {
                HudOverlay.drawScaledText(context, tr, "$" + e.money(), infoX, y + 19,
                        MONEY_SCALE, offline ? 0xFF555533 : 0xFFFFD700, false);
            }

            // 玩家头像（死亡终态随宽度缩短平滑左移，与骷髅共处 2/3 卡片内；参考图三保留头像）
            int avY = y + (CARD_H - AV_SIZE) / 2;
            int avX = Math.round(AV_X + (AV_DEAD_X - AV_X) * shrinkT);
            context.fill(x + avX, avY, x + avX + AV_SIZE, avY + AV_SIZE,
                    HudOverlay.applyFade(0x66000000));
            Base64ImageDecoder.CardTexture face = FaceImageCache.getTexture(e.avatarType(), e.avatarId());
            if (face != null) {
                context.drawTexture(face.id(), x + avX, avY, AV_SIZE, AV_SIZE,
                        0f, 0f, face.width(), face.height(), face.width(), face.height());
            } else {
                String initial = e.name() == null || e.name().isEmpty() ? "?" : e.name().substring(0, 1);
                HudOverlay.drawScaledText(context, tr, initial, x + avX + AV_SIZE / 2f,
                        avY + AV_SIZE / 2f - 4, 0.8f, textBase, true);
            }
            context.drawBorder(x + avX, avY, AV_SIZE, AV_SIZE,
                    HudOverlay.applyFade(teamBorderColor(team, view)));

            // 手持物品图标（死亡时随 HP 一起淡出——物品绘制不支持逐像素 alpha，
            // 实现为淡出窗口内继续绘制、淡出完成后停止绘制并由卡片缩短收窄空间）
            if (!offline && fadeT < 1f && !e.weapon().isEmpty()) {
                ItemStack icon = weaponIconStack(e.weapon());
                if (icon != null) {
                    var matrices = context.getMatrices();
                    matrices.push();
                    matrices.translate(x + ITEM_X, y + (CARD_H - ITEM_SIZE) / 2, 0);
                    matrices.scale(ITEM_SIZE / 16f, ITEM_SIZE / 16f, 1f);
                    context.drawItem(icon, 0, 0);
                    matrices.pop();
                }
            }

            // HP 大数字（右侧，往左移留出边框空间；死亡淡出）
            if (!offline && fadeT < 1f) {
                String hp = String.valueOf(Math.max(0, e.hp()));
                HudOverlay.drawScaledText(context, tr, hp, x + width - 8, y + CARD_H / 2f - 4,
                        HP_SCALE, withAlphaMul(textBase, 1 - fadeT), true);
            }

            // 骷髅头文字（随缩短渐显，位于卡片右缘内侧完整显示；参考图三）
            if (skullAlpha(shrinkT) > 0) {
                int skullW = Math.round(tr.getWidth(Text.literal(SKULL_TEXT)) * SKULL_SCALE);
                HudOverlay.drawScaledText(context, tr, SKULL_TEXT, x + width - 2 - skullW, y + CARD_H / 2f - 4,
                        SKULL_SCALE, withAlpha(0xFFEEEEEE, (int) (0xFF * skullAlpha(shrinkT))), false);
            }
        } finally {
            context.disableScissor();
        }
    }

    // ==================== 工具 ====================

    /**
     * 【作用】HP 背景条绘制（卡片背景=生命值条，图 2/3/4 语义）：
     *         卡片底为空血灰色，队色填充段从左缘铺 (hp/maxHp)×内宽（图 4 公式 y=(hN÷hM)×100%×x）；
     *         受伤红段紧跟填充段右缘（宽度=本次损失血量比例，受伤 0.5s 内保持全宽，
     *         无进一步变化后 0.3s 内收缩至 0 滑出、露出灰底）。离线（HP=-1）只留灰底；
     *         死亡（hp=0）填充归零、红段表现最后一次伤害后滑出 → 整卡灰。
     * 【被谁使用】drawPlayerCard（每帧，空血灰底绘制后、边框前）。仅客户端。
     * 参数：context 绘制上下文；e 玩家条目；team 队伍号；view 视图数据（取攻防身份定队色）；
     *       x/y 卡片左上角；width 当前卡片宽度（死亡缩短中随之变化）
     * 返回值：无
     */
    private static void drawHpBarBackground(DrawContext context, HudOverlay.RosterEntry e, int team,
                                            ViewData view, int x, int y, int width) {
        int hp = e.hp();
        if (hp < 0 || width <= 2) return;
        int innerW = width - 2;
        int barX = x + 1;
        int barTop = y + 1;
        int barBottom = y + CARD_H - 1;
        int maxHp = Math.max(1, e.maxHp());

        // 队色填充段：当前血量比例（队色与卡片原本底色同源，血量不满时右侧露出灰底）
        int fillW = Math.round(innerW * Math.min(1f, hp / (float) maxHp));
        if (fillW > 0) {
            context.fill(barX, barTop, barX + fillW, barBottom,
                    HudOverlay.applyFade(teamBackgroundColor(team, view)));
        }

        // 受伤红段：变化前 HP 与当前 HP 的差值比例宽度（0.5s 稳定 + 0.3s 滑出）
        Integer before = hpBeforeChange.get(e.uuid());
        Long changedAt = hpChangeAt.get(e.uuid());
        if (before == null || changedAt == null || before <= hp) return;
        long since = System.currentTimeMillis() - changedAt;
        float redRatio;
        if (since <= HP_HOLD_MS) {
            redRatio = 1f;
        } else {
            redRatio = 1f - clamp01((since - HP_HOLD_MS) / (float) HP_SLIDE_MS);
            if (redRatio <= 0f) {
                hpBeforeChange.remove(e.uuid());
                hpChangeAt.remove(e.uuid());
                return;
            }
        }
        int lostW = Math.round(innerW * Math.min(1f, (before - hp) / (float) maxHp) * redRatio);
        int redStart = barX + fillW;
        if (lostW > 0 && redStart + lostW <= x + width - 1) {
            context.fill(redStart, barTop, redStart + lostW, barBottom, HudOverlay.applyFade(HP_DAMAGE));
        }
    }

    /** 【作用】按模式与队伍返回卡片底色：爆破图 T 黄/CT 蓝（随攻防身份），死亡竞赛红队红/蓝队蓝。 */
    private static int teamBackgroundColor(int team, ViewData view) {
        if (view.bombMode()) {
            return team == view.tTeam() ? BG_T : BG_BLUE;
        }
        return team == 1 ? BG_RED : BG_BLUE;
    }

    /** 【作用】头像边框颜色（与底色同源队色，稍亮）。 */
    private static int teamBorderColor(int team, ViewData view) {
        if (view.bombMode()) {
            return team == view.tTeam() ? 0xFFFFD700 : 0xFF5588FF;
        }
        return team == 1 ? 0xFFFF5555 : 0xFF5566FF;
    }

    /** 【作用】骷髅渐显系数（= 缩短进度）。 */
    private static float skullAlpha(float shrinkT) {
        return shrinkT;
    }

    /** 【作用】按 RGB 通道线性混色（底色灰化/文字变淡用）。 */
    private static int mixColor(int a, int b, float t) {
        t = clamp01(t);
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int r = Math.round(ar + (br - ar) * t);
        int g = Math.round(ag + (bg - ag) * t);
        int bl = Math.round(ab + (bb - ab) * t);
        return (a & 0xFF000000) | (r << 16) | (g << 8) | bl;
    }

    /** 【作用】按系数整体调低颜色 alpha（0~1）。 */
    private static int withAlphaMul(int argb, float mul) {
        int a = (int) (((argb >>> 24) & 0xFF) * clamp01(mul));
        return (argb & 0xFFFFFF) | (a << 24);
    }

    /** 【作用】覆盖颜色的 alpha 通道（骷髅渐显用）。 */
    private static int withAlpha(int argb, int alpha) {
        return (argb & 0xFFFFFF) | (Math.max(0, Math.min(0xFF, alpha)) << 24);
    }

    /** 【作用】钳制到 [0,1]。 */
    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    /**
     * 【作用】按上报的完整物品串重建渲染用 ItemStack：经 ItemStrings.toStack（与商店解析同规则，
     *         含数据组件），避免仅按注册 id 构建默认组件栈导致模组枪械渲染紫黑块。
     *         解析结果缓存；解析失败/空串返回 null 不渲染。
     * 【被谁使用】drawPlayerCard（每帧）。仅客户端。
     */
    private static ItemStack weaponIconStack(String itemString) {
        ItemStack cached = ITEM_CACHE.get(itemString);
        if (cached == null) {
            ItemStack parsed = ItemStack.EMPTY;
            try {
                var client = net.minecraft.client.MinecraftClient.getInstance();
                if (client.world != null) {
                    parsed = cn.woshiikun_1145.mcmod.choco.cssf.util.ItemStrings.toStack(
                            itemString, client.world.getRegistryManager());
                }
            } catch (Exception bad) {
                parsed = ItemStack.EMPTY;
            }
            cached = parsed.isEmpty() ? null : parsed;
            ITEM_CACHE.put(itemString, cached);
        }
        return cached;
    }
}
