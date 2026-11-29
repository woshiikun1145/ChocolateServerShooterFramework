package cn.woshiikun_1145.mcmod.choco.cssf.client.hud;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 【作用】观察者 HUD（OB 三块布局，CS 赛事直播风格）：观察者观战期间替代常规 CS2 顶部队伍栏——
 *         顶部中央对局面板（地图显示名 + 红蓝比分 + 回合数/倒计时）与左右两队花名册面板
 *         （每行 = 击杀数 + 名字 + 主手武器图标 + HP/血条 + 金额[仅爆破图]）。
 *         面板头显示规则：本队全部成员同属一个战队时显示"TEAM 缩写"，否则按模式显示 T/CT 或 红/蓝。
 *         死亡表现（参考 CS 直播）：死亡瞬间 HP 归零 + 空血条，0.5 秒过渡为骷髅头文字"☠"
 *         （HP 与血条淡出、☠ 淡入），名字/击杀/金额保持白色。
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
    // 各玩家死亡时刻戳（毫秒；0.5 秒过渡起点，重生时移除）
    private static final Map<UUID, Long> deathAt = new HashMap<>();
    /** 死亡显示过渡时长（毫秒）：0~500ms 为图一（HP 0 + 空血条）→ 图二（☠ 文字）的线性过渡 */
    private static final long DEATH_TRANSITION_MS = 500;
    // 死亡骷髅头文字（按需求以文字形式显示）
    private static final String SKULL_TEXT = "☠";

    // ==================== 布局常量（GUI 缩放坐标） ====================
    private static final int PANEL_W = 96;
    private static final int HEADER_H = 13;
    private static final int ROW_H = 22;
    /** 单侧花名册最多渲染行数（超出截断，防极端人数撑出屏幕） */
    private static final int MAX_ROWS = 10;
    // 顶部对局面板尺寸
    private static final int TOP_W = 150;
    private static final int TOP_H = 32;
    // 与常规 HUD 相同的顶部起点
    private static final int TOP_Y = 2;

    // 队色（与 HudOverlay 队伍卡片同源）
    private static final int RED_FRAME = 0xFFFF5555;
    private static final int BLUE_FRAME = 0xFF5566FF;

    // 【作用】主手物品图标缓存（itemId → Item；解析失败缓存 null 避免每帧重复解析）
    private static final Map<String, Item> ITEM_CACHE = new HashMap<>();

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
     *         随后统一走内部渲染（顶部对局面板 + 左右花名册）。
     * 【被谁使用】HudOverlay#onHudRender（ob 标记为 true 或调试开关开启时）。仅客户端。
     */
    static void draw(DrawContext context, TextRenderer tr, int centerX) {
        ViewData view = debugMode ? mockView() : realView();
        drawInternal(context, tr, centerX, view);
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
     * 【作用】死亡过渡跟踪：HP 从 >0 变 0 时记录死亡时刻（0.5 秒过渡起点）；
     *         HP 恢复 >0（重生）时清除。按帧比对，条目数很小开销可忽略。
     * 【被谁使用】realView（每帧）。仅客户端。
     */
    private static void updateDeathTracking(List<HudOverlay.RosterEntry> roster) {
        long now = System.currentTimeMillis();
        for (HudOverlay.RosterEntry e : roster) {
            Integer prev = lastHp.put(e.uuid(), e.hp());
            if (e.hp() <= 0) {
                // 首次观测到 0（上一帧 >0 或无记录）时记为死亡瞬间
                if (prev != null && prev > 0) {
                    deathAt.put(e.uuid(), now);
                }
            } else {
                deathAt.remove(e.uuid());
            }
        }
    }

    /** 【作用】死亡过渡进度：0=死亡瞬间（图一）→ 1=完全过渡（图二）；非死亡/无记录恒为 1。 */
    private static float deathTransition(UUID uuid) {
        Long died = deathAt.get(uuid);
        if (died == null) return 1f;
        float elapsed = (System.currentTimeMillis() - died) / (float) DEATH_TRANSITION_MS;
        return Math.max(0f, Math.min(1f, elapsed));
    }

    // ==================== 调试模拟数据 ====================

    // 模拟对局红队（全员同战队 FAL，演示"TEAM FAL"面板头）
    private static List<HudOverlay.RosterEntry> mockRed = null;
    // 模拟对局蓝队（战队混杂 + 有人未加入战队，演示回退"CT 方"面板头）
    private static List<HudOverlay.RosterEntry> mockBlue = null;
    // 模拟死亡演示玩家（红队 5 号）：每 4 秒循环，后 1 秒死亡（含 0.5 秒过渡演示）
    private static final UUID MOCK_DEAD_UUID = UUID.fromString("00000000-0000-0000-0000-0000000000d5");

    /**
     * 【作用】构建调试模拟视图：两队各 5 人（红队全员同战队、蓝队战队混杂含无战队者），
     *         红队 5 号每 4 秒循环死亡 1 秒（前 0.5 秒为图一样式，后 0.5 秒过渡到图二）。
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
            mockRed.add(entry(MOCK_DEAD_UUID.toString(), "NIKO", 1, 5, 2, 100, "", 1200, "FAL"));
            mockBlue = new ArrayList<>();
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e1", "YUURIH", 2, 3, 1, 100, "minecraft:diamond_sword", 4300, "FUR"));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e2", "FALLEN", 2, 1, 2, 55, "minecraft:bow", 800, "FUR"));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e3", "WOLODAY", 2, 0, 0, 100, "", 4300, ""));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e4", "YEKNIDAS", 2, 2, 2, 33, "minecraft:iron_sword", 2100, "FUR"));
            mockBlue.add(entry("00000000-0000-0000-0000-0000000000e5", "SKULLZ", 2, 4, 1, 100, "minecraft:crossbow", 4300, "FUR"));
        }
        // 死亡演示循环：每 4 秒一个周期，最后 1 秒为死亡状态（deathAt 随周期推进，重入过渡）
        long cycle = System.currentTimeMillis() % 4000;
        int deadHp = cycle >= 3000 ? 0 : 100;
        List<HudOverlay.RosterEntry> red = new ArrayList<>();
        for (HudOverlay.RosterEntry e : mockRed) {
            red.add(e.uuid().equals(MOCK_DEAD_UUID)
                    ? new HudOverlay.RosterEntry(e.uuid(), e.name(), e.team(), e.kills(), e.deaths(),
                            e.lastLifeKills(), e.clanAbbr(), e.clanName(), e.badge(),
                            e.avatarType(), e.avatarId(), e.defuseKit(), deadHp, e.money(), e.weapon())
                    : e);
        }
        if (deadHp == 0) {
            // 覆盖死亡时刻为本周期死亡起点（保证每周期都能完整演示 0.5 秒过渡）
            deathAt.put(MOCK_DEAD_UUID, System.currentTimeMillis() - (cycle - 3000));
        } else {
            deathAt.remove(MOCK_DEAD_UUID);
        }
        List<HudOverlay.RosterEntry> roster = new ArrayList<>(red);
        roster.addAll(mockBlue);
        return new ViewData("OB 调试预览", 8, 6, true, 2, 0, 1, 3, 100, false, 0, roster);
    }

    /** 【作用】构建模拟花名册条目（空头像绑定/徽标；hp/money/w 供观察者行渲染）。 */
    private static HudOverlay.RosterEntry entry(String uuid, String name, int team, int kills, int deaths,
                                                int hp, String weapon, int money, String clanAbbr) {
        return new HudOverlay.RosterEntry(UUID.fromString(uuid), name, team, kills, deaths, 0,
                clanAbbr, clanAbbr.isEmpty() ? "" : "TEAM " + clanAbbr, "",
                "", "", false, hp, money, weapon);
    }

    // ==================== 渲染 ====================

    /**
     * 【作用】观察者 HUD 内部渲染：顶部对局面板 + 左（红队）右（蓝队）花名册面板，
     *         透明度复用 HudOverlay 淡入淡出系数。
     * 【被谁使用】draw（每帧）。仅客户端。
     */
    private static void drawInternal(DrawContext context, TextRenderer tr, int centerX, ViewData view) {
        drawTopPanel(context, tr, centerX, view);
        int leftX = centerX - HudOverlay.CENTER_W / 2 - 6 - PANEL_W;
        int rightX = centerX + HudOverlay.CENTER_W / 2 + 6;
        drawTeamPanel(context, tr, 1, leftX, true, view);
        drawTeamPanel(context, tr, 2, rightX, false, view);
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

    // ==================== 左右花名册面板 ====================

    /**
     * 【作用】单侧花名册面板头：本队全部成员同属一个战队（缩写一致且非空）时显示
     *         "TEAM 缩写"（队色强调条），否则按模式回退"T 方/CT 方"或"红队/蓝队"。
     * 【被谁使用】drawTeamPanel（每帧）。仅客户端。
     */
    private static String teamPanelTitle(List<HudOverlay.RosterEntry> entries, int team, ViewData view) {
        String clan = null;
        for (HudOverlay.RosterEntry e : entries) {
            String c = e.clanAbbr();
            if (c == null || c.isEmpty() || (clan != null && !clan.equalsIgnoreCase(c))) {
                clan = null;
                break;
            }
            if (clan == null) clan = c;
        }
        if (clan != null) {
            return LangUtil.trs("cssf.hud.ob.team_clan_header", clan);
        }
        return view.bombMode()
                ? (team == view.tTeam() ? LangUtil.trs("cssf.msg.match.team_t") : LangUtil.trs("cssf.msg.match.team_ct"))
                : (team == 1 ? LangUtil.trs("cssf.msg.match.team_red") : LangUtil.trs("cssf.msg.match.team_blue"));
    }

    /**
     * 【作用】单侧花名册面板：队名头（战队判定见 teamPanelTitle，队色强调条）+ 玩家行列表
     *         （击杀数 + 名字 + 主手武器图标 + 血条/HP/骷髅过渡 + 金额[仅爆破图]）。
     * @param team 队伍编号（1=红 2=蓝）
     * @param leftSide true=红队面板（贴计分板左侧），false=蓝队面板（右侧）
     * 【被谁使用】drawInternal（每帧左右各一次）。
     */
    private static void drawTeamPanel(DrawContext context, TextRenderer tr, int team, int x,
                                      boolean leftSide, ViewData view) {
        List<HudOverlay.RosterEntry> entries = new ArrayList<>();
        for (HudOverlay.RosterEntry e : view.roster()) {
            if (e.team() == team) entries.add(e);
        }
        int rows = Math.min(entries.size(), MAX_ROWS);
        int h = HEADER_H + Math.max(1, rows) * ROW_H + 2;
        int y = TOP_Y;
        int accent = team == 1 ? RED_FRAME : BLUE_FRAME;
        context.fill(x, y, x + PANEL_W, y + h, HudOverlay.applyFade(0xA6000000));
        context.drawBorder(x, y, PANEL_W, h, HudOverlay.applyFade(0x55FFFFFF));
        // 队名头条（队色顶边强调）
        context.fill(x + 1, y + 1, x + PANEL_W - 1, y + HEADER_H - 1, HudOverlay.applyFade(0x66000000));
        context.fill(x + 1, y + 1, x + PANEL_W - 1, y + 2, HudOverlay.applyFade(accent));
        String title = teamPanelTitle(entries, team, view);
        context.drawText(tr, Text.literal(title), x + 4, y + 3, HudOverlay.applyFade(accent), true);

        if (rows == 0) {
            context.drawText(tr, LangUtil.tr("cssf.hud.ob.no_players"), x + 4, y + HEADER_H + 6,
                    HudOverlay.applyFade(0xFF777777), true);
            return;
        }

        int rowY = y + HEADER_H;
        for (int i = 0; i < rows; i++) {
            drawPlayerRow(context, tr, entries.get(i), x + 2, rowY, PANEL_W - 4, team, view);
            rowY += ROW_H;
        }
        // 超出上限的提示
        if (entries.size() > rows) {
            String more = LangUtil.trs("cssf.hud.ob.more_players", entries.size() - rows);
            context.drawText(tr, more, x + 4, rowY + 1, HudOverlay.applyFade(0xFF777777), true);
        }
    }

    /**
     * 【作用】花名册单行：第一行 击杀数 + 名字 + 主手武器图标；第二行 金额（仅爆破图，金色）
     *         + 血条/HP/骷髅过渡。
     *         死亡表现（参考 CS 直播截图）：死亡瞬间 HP 归零显示"0"+ 空血条（图一），
     *         0.5 秒线性过渡为骷髅头文字"☠"（图二，HP 与血条淡出、☠ 淡入）；
     *         名字/击杀/金额保持白色不置灰。离线（hp=-1）整行灰显"离线"。
     * 【被谁使用】drawTeamPanel（每帧每行）。
     */
    private static void drawPlayerRow(DrawContext context, TextRenderer tr, HudOverlay.RosterEntry e,
                                      int x, int y, int rowW, int team, ViewData view) {
        boolean offline = e.hp() < 0;
        boolean alive = !offline && e.hp() > 0;
        int textBase = offline ? 0xFF666666 : 0xFFFFFFFF;
        int accent = team == 1 ? RED_FRAME : BLUE_FRAME;

        // 第一行：击杀数（队色）+ 名字（截断，死亡保持白色）+ 主手武器图标（右侧 8x8）
        String kills = String.valueOf(e.kills());
        context.drawText(tr, Text.literal(kills), x + 1, y + 2,
                HudOverlay.applyFade(offline ? 0xFF555555 : accent), true);
        int nameX = x + 12;
        int iconSize = 8;
        int iconX = x + rowW - iconSize - 1;
        String name = e.name() == null ? "?" : e.name();
        int maxNameW = iconX - 2 - nameX;
        context.drawText(tr, Text.literal(truncate(tr, name, maxNameW)), nameX, y + 2,
                HudOverlay.applyFade(textBase), true);
        // 武器图标：客户端按最近上报的物品 id 渲染（观察者本地无法读取他人物品；死亡后不再显示武器）
        if (alive && !e.weapon().isEmpty()) {
            ItemStack icon = weaponIconStack(e.weapon());
            if (icon != null) {
                var matrices = context.getMatrices();
                matrices.push();
                matrices.translate(iconX, y + 1, 0);
                matrices.scale(iconSize / 16f, iconSize / 16f, 1f);
                context.drawItem(icon, 0, 0);
                matrices.pop();
            }
        }

        // 第二行：金额（爆破图，金色）+ 血条/HP/骷髅过渡
        int secondY = y + ROW_H / 2 + 3;
        if (view.bombMode() && e.money() >= 0) {
            context.drawText(tr, Text.literal("$" + e.money()), x + 1, secondY,
                    HudOverlay.applyFade(offline ? 0xFF555533 : 0xFFFFD700), true);
        }
        if (offline) {
            Text off = LangUtil.tr("cssf.hud.ob.offline");
            context.drawText(tr, off, x + rowW - tr.getWidth(off) - 1, secondY,
                    HudOverlay.applyFade(0xFF555555), true);
            return;
        }

        int hpTextW = tr.getWidth(Text.literal(String.valueOf(Math.max(0, e.hp()))));
        int barRight = x + rowW - 1;
        int barW = Math.max(10, barRight - hpTextW - 4 - (x + 1 + (view.bombMode() && e.money() >= 0 ? 30 : 0)));
        int barX = barRight - hpTextW - 3 - barW;

        if (alive) {
            // 存活：红色血条 + HP 数字
            context.fill(barX, secondY + 3, barX + barW, secondY + 6, HudOverlay.applyFade(0x66000000));
            int fillW = (int) (barW * Math.min(1f, e.hp() / 20f));
            if (fillW > 0) {
                context.fill(barX, secondY + 3, barX + fillW, secondY + 6, HudOverlay.applyFade(0xFFDD3333));
            }
            context.drawText(tr, Text.literal(String.valueOf(e.hp())),
                    barRight - hpTextW, secondY, HudOverlay.applyFade(textBase), true);
            return;
        }

        // 死亡：0~0.5 秒图一（HP"0"+空血条，线性淡出）→ 图二（骷髅头文字"☠"淡入）
        float t = deathTransition(e.uuid());
        int fadeAlpha = (int) (0xFF * (1 - t));
        if (fadeAlpha > 0) {
            int hpZeroW = tr.getWidth(Text.literal("0"));
            context.fill(barX, secondY + 3, barX + barW, secondY + 6,
                    HudOverlay.applyFade(withAlpha(0x66000000, fadeAlpha)));
            context.drawText(tr, Text.literal("0"), barRight - hpZeroW, secondY,
                    withAlpha(0xFFFFFFFF, fadeAlpha), true);
        }
        int skullAlpha = (int) (0xFF * t);
        if (skullAlpha > 0) {
            int skullW = tr.getWidth(Text.literal(SKULL_TEXT));
            context.drawText(tr, Text.literal(SKULL_TEXT), barX + (barW - skullW) / 2, secondY,
                    withAlpha(0xFFCCCCCC, skullAlpha), true);
        }
    }

    // ==================== 工具 ====================

    /** 【作用】覆盖颜色的 alpha 通道（死亡过渡淡入淡出用）。仅本类使用。 */
    private static int withAlpha(int argb, int alpha) {
        return (argb & 0xFFFFFF) | (Math.max(0, Math.min(0xFF, alpha)) << 24);
    }

    /**
     * 【作用】按物品注册 id 解析渲染用物品栈（解析结果缓存；非法 id/空串返回 null 不渲染）。
     * 【被谁使用】drawPlayerRow（每帧）。仅客户端。
     */
    private static ItemStack weaponIconStack(String itemId) {
        Item cached = ITEM_CACHE.get(itemId);
        if (cached == null) {
            try {
                Identifier id = Identifier.of(itemId);
                cached = Registries.ITEM.containsId(id) ? Registries.ITEM.get(id) : null;
            } catch (Exception bad) {
                cached = null;
            }
            ITEM_CACHE.put(itemId, cached);
        }
        return cached == null ? null : new ItemStack(cached);
    }

    /** 【作用】按渲染宽度截断文本并追加省略号（QueueTabPanel.truncate 的 HUD 本地版）。 */
    private static String truncate(TextRenderer tr, String s, int maxWidth) {
        if (maxWidth <= 0) return "";
        if (tr.getWidth(Text.literal(s)) <= maxWidth) return s;
        String t = s;
        while (!t.isEmpty() && tr.getWidth(Text.literal(t + "…")) > maxWidth) {
            t = t.substring(0, t.length() - 1);
        }
        return t + "…";
    }
}
