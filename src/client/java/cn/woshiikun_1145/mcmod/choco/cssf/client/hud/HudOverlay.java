package cn.woshiikun_1145.mcmod.choco.cssf.client.hud;

import cn.woshiikun_1145.mcmod.choco.cssf.client.ClientHandshakeState;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.BadgeCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicIndex;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.UrlImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 【作用】对局 HUD 覆盖层（CS2 风格顶部队伍栏）：屏幕顶部横贯三段式——
 *         蓝队（CT）卡片列（左）+ 中央计分板 + 红队（T）卡片列（右），左右固定不随视角互换。
 *         玩家卡片 = 名字条（[战队缩写][队伍]玩家名）+ 队色边框头像（右下角战队徽标，无则不显示），
 *         卡片下挂"个人击杀 + 当局 K/D（1 位小数）"统计行（存活白色/阵亡置灰，两阶段均显示）；
 *         准备阶段另有头像左下角血量数字与"上一条命击杀徽章（骷髅+N杀）"，对局期间为红色血条（存活）或白色小骷髅（阵亡）；头像变暗表示阵亡。
 *         中央计分板 = 地图显示名（maps.json displayName，回退地图 ID）+ 倒计时（>60s 白 → ≤60s 金 → ≤30s 红）+ 红蓝比分（领先亮队色/落后暗队色）+ 双方存活人数。
 *         血量/存活/阵亡由客户端本地读取（同服玩家实体），不占网络包。
 *         支持进出对局的淡入淡出动画；未握手成功时不渲染。
 * 【被谁使用】CssfClient#onInitializeClient 调用 init() 注册到 HudRenderCallback；
 *             ClientNetworkHandler 的 HudDataPayload 接收器调用 updateData、DISCONNECT 回调调用 reset。
 */
@Environment(EnvType.CLIENT)
public class HudOverlay implements HudRenderCallback {

    // 饿汉式单例（HudRenderCallback 事件监听器）
    private static final HudOverlay INSTANCE = new HudOverlay();

    // ==================== 服务端推送数据 ====================
    // 地图显示名；空串表示未在对局
    static volatile String mapName = "";
    // 红队击杀数
    static volatile int redKills = 0;
    // 蓝队击杀数
    static volatile int blueKills = 0;
    // 倒计时秒数（准备阶段=准备倒计时，战斗阶段=对局剩余秒数；0 表示无计时）
    static volatile int remainingSeconds = 0;
    // 当前是否处于对局中
    static volatile boolean inGame = false;
    // 对局阶段（MatchSession.GamePhase.ordinal()：1=准备 2=战斗）
    static volatile int phase = 0;
    // 本局花名册（解析自 hud_data.rosterJson，按服务端顺序：红队在前蓝队在后）
    static volatile List<RosterEntry> roster = List.of();

    // ==================== 爆破回合状态（解析自 hud_data.extraJson，死亡竞赛对局全为默认） ====================
    // 是否爆破对局
    static volatile boolean bombMode = false;
    // 队伍回合胜场（1=红队 2=蓝队，跟随队伍不随攻防转换）
    static volatile int wins1 = 0;
    static volatile int wins2 = 0;
    // 当前充当 T（进攻方）的队伍编号（1/2），另一队为 CT
    static volatile int tTeam = 1;
    // C4 已安放 / 爆炸倒计时秒数（安放位置不下发，CT 需自行寻找）
    static volatile boolean bombPlanted = false;
    static volatile int bombTimerSeconds = 0;
    // 购买窗口开启（冻结时间 + 开局后 N 秒，服务端 EconomyManager 判定）
    private static volatile boolean buyWindowOpen = false;
    // 整队离线等待重连（挂起对局推进中的提示）
    private static volatile boolean waitingReconnect = false;
    // 拆弹进行中（CT 正在拆除炸弹的警告）
    private static volatile boolean defuseInProgress = false;
    // 本局是否对全体玩家隐藏名牌（对局开始全员投票结果，解析自 hud_data.extraJson 的 nameTagsHidden）
    private static volatile boolean nameTagsHidden = false;
    // 对局暂停中（解析自 extraJson 的 paused；时间位显示暂停剩余时间，移动冻结判定依据之一）
    private static volatile boolean matchPaused = false;
    // 暂停剩余秒数（解析自 extraJson 的 pauseRemaining；-1=不限时，时间位显示 --:--）
    private static volatile int pauseRemaining = 0;
    // 观察者视图标记（解析自 hud_data.extraJson 的 ob；true=本客户端是观察者，切换 OB 三块布局渲染）
    private static volatile boolean observing = false;
    // 爆破对局当前回合数（解析自 extraJson 的 round；观察者 HUD 顶部面板显示用）
    static volatile int roundNumber = 0;

    // 【作用】本局生效天气覆盖（HUD extraJson weather 键；"DEFAULT"=跟随真实天气。
    //        服务端统一决策=开局天气投票的会话覆盖回退地图配置，MatchEnvironmentOverride 读取）
    static volatile String hudWeather = "DEFAULT";
    // 【作用】本局生效时间刻数（HUD extraJson time 键；-1=跟随真实时间）
    static volatile long hudTimeTicks = -1L;

    // ==================== 胜利横幅 / MVP 音乐横幅（顶部 HUD 下方，CS2 风格） ====================
    // 胜利横幅：归属队伍(1/2, 0=无)/标题/副标题/截止时间戳（解析自 hud_data.extraJson）
    private static volatile int bannerTeam = 0;
    private static volatile String bannerText = "";
    private static volatile String bannerSub = "";
    private static volatile long bannerUntil = 0;
    // MVP 音乐横幅：MVP 名字 / 音乐行（作者 - 曲名）/ 所选曲目（头像角标绘制其封面图标）/ 截止时间戳
    private static volatile String mvpName = "";
    private static volatile String mvpMusicLine = "";
    private static volatile MvpMusicIndex.Track mvpTrack = null;
    private static volatile long mvpHintUntil = 0;

    // ==================== HUD 调试（/cssf debug hud_test） ====================
    // 非对局时显示横幅演示数据的调试开关（true=显示；经 PopupPayload 的 HUDTEST: 通道由服务端命令切换）
    private static volatile boolean debugMvpBanner = false;
    private static volatile boolean debugVictoryBanner = false;

    /** 【作用】切换非对局横幅调试显示（/cssf debug hud_test <mvp_banner|victory_banner|spectate_ui> <t|f>）。仅客户端。 */
    public static void setDebugBanner(String target, boolean enable) {
        switch (target) {
            case "mvp_banner" -> debugMvpBanner = enable;
            case "victory_banner" -> debugVictoryBanner = enable;
            // OB 三块布局调试预览（本地模拟数据，含死亡过渡与战队面板头演示）
            case "spectate_ui" -> cn.woshiikun_1145.mcmod.choco.cssf.client.hud.ObserverHudOverlay.setDebug(enable);
        }
    }

    /**
     * 花名册单个玩家条目（解析自服务端 rosterJson）：
     * uuid/名字/队伍(1红2蓝)/本局击杀/本局死亡/上一条命击杀/战队缩写/战队全名/徽标引用/头像绑定/
     * 拆弹装备持有（爆破图 CT 专属，true=卡片显示拆弹器标记）/
     * hp（服务端实时下发的血量，观察者 HUD 用；-1=离线，0=阵亡）/
     * maxHp（最大生命值，HP 卡片背景条按 hp/maxHp 比例填充；缺省 20）/ money（匹配内货币，仅爆破图；-1=无经济列）/ weapon（最近上报的主手物品 id，空串=空手/未上报）。
     */
    record RosterEntry(UUID uuid, String name, int team, int kills, int deaths,
                       int lastLifeKills, String clanAbbr, String clanName, String badge,
                       String avatarType, String avatarId, boolean defuseKit,
                       int hp, int maxHp, int money, String weapon) {}

    // ==================== 布局常量（GUI 缩放坐标） ====================
    // 名字条高度
    private static final int NAME_H = 8;
    // 头像边长（原 40 的 2/3）
    private static final int AV = 26;
    // 卡片宽（头像两侧各留 2px）
    private static final int CARD_W = AV + 4;
    // 卡片高（名字条 + 头像）
    private static final int CARD_H = NAME_H + AV;
    // 中央计分板高度（与卡片高度解耦：卡片缩小为 2/3 后计分板保持原尺寸，
    // 内部行坐标（比分 +33 / 存活 +44）按本高度布框，防止内容溢出背景）
    private static final int SCOREBOARD_H = 52;
    // 卡片间距
    private static final int GAP = 3;
    // 中央计分板宽度（观察者 HUD 顶部面板布局也引用）
    static final int CENTER_W = 76;
    // 卡片顶部起点（贴屏幕顶）
    private static final int TOP_Y = 2;
    // 卡片列与计分板的最小间距
    private static final int SIDE_PAD = 10;

    // 队色：红队边框 / 蓝队边框 / 自己卡片描边
    private static final int RED_FRAME = 0xFFFF5555;
    private static final int BLUE_FRAME = 0xFF5566FF;
    private static final int SELF_FRAME = 0xFFFFD700;

    // 动画相关
    // HUD 整体透明度系数（0~1），进出对局时逐帧增减实现淡入淡出（观察者 HUD 共用）
    static float fadeAlpha = 1.0f;

    // 单例，禁止外部实例化
    private HudOverlay() {}

    /**
     * 【作用】客户端移动冻结判定（服务端状态推导）：处于对局 HUD 快照、非观察者视图，
     *         且处于准备阶段（phase=1，爆破冻结/死斗开局准备）或对局暂停中。
     *         旁观模式的排除与输入清除在 ClientInputFreezer 执行。
     * 【被谁使用】ClientInputFreezer（每客户端 tick 判定）。仅客户端。
     * 参数：无
     * 返回值：true=应冻结移动输入
     */
    public static boolean shouldFreezeMovement() {
        return inGame && !observing && (phase == 1 || matchPaused);
    }

    /**
     * 【作用】将本类注册为 HUD 渲染回调，使 onHudRender 每帧被调用。
     * 【被谁使用】仅被 CssfClient#onInitializeClient 调用一次。
     */
    public static void init() {
        HudRenderCallback.EVENT.register((context, tickCounter) ->
                cn.woshiikun_1145.mcmod.choco.cssf.client.core.ClientModGuardian.run(LangUtil.trs("cssf.hud.where_render"), () -> INSTANCE.onHudRender(context, tickCounter)));
    }

    /**
     * 【作用】每帧渲染 CS2 风格顶部队伍栏：左右两队卡片 + 中央计分板，按淡入淡出系数整体透明。
     * 【被谁使用】Fabric HudRenderCallback 事件（init 注册后由渲染循环每帧回调）。
     */
    @Override
    public void onHudRender(DrawContext context, RenderTickCounter tickCounter) {
        // 未与服务端握手成功时不渲染 HUD
        if (!ClientHandshakeState.isHandshaked()) return;

        MinecraftClient client = MinecraftClient.getInstance();

        // 【作用】OB 调试预览（/cssf debug hud_test spectate_ui t）：本地模拟数据渲染观察者三块布局，
        //        不读真实对局快照、不影响常规 HUD；无对局也可预览死亡过渡与战队面板头
        if (ObserverHudOverlay.isDebug()) {
            if (client.player == null) return;
            fadeAlpha = 1.0f;
            ObserverHudOverlay.draw(context, client.textRenderer,
                    client.getWindow().getScaledWidth() / 2, client.getWindow().getScaledHeight());
            return;
        }
        // 【作用】按是否在对局中逐帧调整透明度，实现 HUD 淡入/淡出
        if (client.player == null || !inGame) {
            // 【作用】非对局横幅调试（/cssf debug hud_test t）：不淡出，仅绘制测试横幅（不画计分板/卡片）
            if (client.player != null && (debugMvpBanner || debugVictoryBanner)) {
                fadeAlpha = 1.0f;
                TextRenderer debugTr = client.textRenderer;
                int debugCenterX = client.getWindow().getScaledWidth() / 2;
                int debugY = TOP_Y + SCOREBOARD_H + 2;
                debugY = drawVictoryBanner(context, debugTr, debugCenterX, debugY);
                drawMvpBanner(context, debugTr, debugCenterX, debugY);
                return;
            }
            // 不在游戏中，淡出
            if (fadeAlpha > 0) {
                fadeAlpha = Math.max(0, fadeAlpha - 0.02f);
            }
            if (fadeAlpha <= 0) return;
        } else {
            // 在游戏中，淡入
            fadeAlpha = Math.min(1.0f, fadeAlpha + 0.02f);
        }

        if (client.world == null) return;
        TextRenderer tr = client.textRenderer;
        int centerX = client.getWindow().getScaledWidth() / 2;

        // 【作用】观察者视图：切 OB 布局（顶部对局面板 + 左下/右下玩家卡片堆叠），不渲染常规队伍栏
        if (observing) {
            ObserverHudOverlay.draw(context, tr, centerX, client.getWindow().getScaledHeight());
            return;
        }

        // 左列固定蓝队（队伍2）、右列固定红队（队伍1），不随自己所在队伍互换
        List<RosterEntry> leftBlue = new ArrayList<>();
        List<RosterEntry> rightRed = new ArrayList<>();
        splitTeams(client, leftBlue, rightRed);

        boolean preparing = phase == 1;

        // ==================== 中央计分板 ====================
        drawScoreboard(context, tr, centerX, preparing);

        // ==================== 左右队伍卡片列 ====================
        // 【作用】按人数自适应卡片宽（超宽队伍收窄防溢出屏幕），蓝队贴计分板左侧、红队右侧
        int availHalf = centerX - CENTER_W / 2 - SIDE_PAD;
        drawTeamRow(context, tr, client, leftBlue, fitCardWidth(leftBlue.size(), availHalf),
                centerX - CENTER_W / 2, preparing, true);
        drawTeamRow(context, tr, client, rightRed, fitCardWidth(rightRed.size(), availHalf),
                centerX + CENTER_W / 2, preparing, false);
    }

    // ==================== 中央计分板 ====================

    /**
     * 【作用】绘制中央计分板：地图名（金色小字）→ 红色大数字倒计时 → 红蓝比分 → 双方存活人数。
     * 【被谁使用】onHudRender（每帧）。
     */
    private static void drawScoreboard(DrawContext context, TextRenderer tr, int centerX, boolean preparing) {
        // 背景板（半透明黑，与卡片同高，贴顶）
        int bgTop = TOP_Y - 1;
        int bgBottom = TOP_Y + SCOREBOARD_H;
        context.fill(centerX - CENTER_W / 2, bgTop, centerX + CENTER_W / 2, bgBottom, applyFade(0xA6000000));
        context.drawBorder(centerX - CENTER_W / 2, bgTop, CENTER_W, bgBottom - bgTop, applyFade(0x55FFFFFF));

        // 第一行：地图名（显示配置的 displayName；按 mapName 字段存的地图 ID 查配置缓存，
        //         查不到或 displayName 为空时回退显示 ID，与服务端各处兜底口径一致）
        String mapDisplay = "";
        if (!mapName.isEmpty()) {
            MapConfig hudMapCfg = ConfigDataCache.getInstance().getMap(mapName);
            String display = hudMapCfg != null ? hudMapCfg.getDisplayName() : "";
            mapDisplay = display == null || display.isEmpty() ? mapName : display;
        }
        if (!mapDisplay.isEmpty()) {
            drawScaledText(context, tr, mapDisplay, centerX, TOP_Y + 1, 0.75f, 0xFFAA00, true);
        }

        // 第二行：倒计时（大数字；死亡竞赛对局 >60s 白 → ≤60s 金 → ≤30s 红；
        //         爆破对局 C4 安放后切换为红色 C4 爆炸倒计时；
        //         暂停中改为显示暂停剩余时间（-1=管理员不限时，显示 --:--），覆盖一切计时显示）
        if (matchPaused) {
            String pauseText = pauseRemaining < 0 ? "--:--" : formatTime(Math.max(0, pauseRemaining));
            drawScaledText(context, tr, pauseText,
                    centerX, TOP_Y + 10, 1.5f, 0xFF66AAFF, true);
        } else if (remainingSeconds > 0 || preparing || (bombMode && bombPlanted)) {
            int t;
            int timeColor;
            if (bombMode && bombPlanted) {
                t = Math.max(0, bombTimerSeconds);
                timeColor = 0xFFFF5555;
            } else {
                t = Math.max(0, remainingSeconds);
                timeColor = preparing || t <= 30 ? 0xFFFF5555 : t <= 60 ? 0xFFFFAA00 : 0xFFEEEEEE;
            }
            drawScaledText(context, tr, formatTime(t),
                    centerX, TOP_Y + 10, 1.5f, timeColor, true);
        }

        // 第三行：比分——左右固定口径（蓝队恒在左 / 红队恒在右，与两侧卡片列、存活人数同口径）：
        //         爆破对局显示回合比分，T/CT 标签跟随各自队伍当前攻防（蓝队当 T 时左侧标 T）；
        //         死亡竞赛对局显示击杀比分（领先亮色/落后暗色）
        String scoreText;
        if (bombMode) {
            scoreText = tTeam == 2
                    ? "§eT " + wins2 + " §8: §9" + wins1 + " CT"
                    : "§9CT " + wins2 + " §8: §e" + wins1 + " T";
        } else {
            String redColor = redKills >= blueKills ? "§c" : "§4";
            String blueColor = blueKills >= redKills ? "§9" : "§1";
            scoreText = blueColor + blueKills + "§f | " + redColor + redKills;
        }
        drawScaledText(context, tr, scoreText, centerX, TOP_Y + 33, 1.0f, 0xFFFFFF, true);

        // 第四行：双方存活人数（人形图标 + 数字，蓝队左/红队右）
        drawAliveCount(context, tr, centerX, true);
        drawAliveCount(context, tr, centerX, false);

        // 第五行（计分板下方）：爆破状态提示（C4 已安放/拆弹警告/重连等待/购买窗口）
        drawBombStatusLine(context, tr, centerX);

        // 第六行：胜利横幅（回合/整场结束限时显示）+ MVP 音乐横幅（CS2 风格，顶部 HUD 下方）
        int bannerY = TOP_Y + SCOREBOARD_H + 2;
        bannerY = drawVictoryBanner(context, tr, centerX, bannerY);
        drawMvpBanner(context, tr, centerX, bannerY);
    }

    /**
     * 【作用】胜利横幅（回合/整场结束，CS2 风格）：深色底条 + "» 标题 «" + 副标题；
     *         T 方金色调 / CT 方蓝色调（bannerTeam=0 时中性灰金）。
     * @return 横幅底边 Y（供 MVP 横幅下移堆叠；未绘制时原样返回）
     */
    private static int drawVictoryBanner(DrawContext context, TextRenderer tr, int centerX, int y) {
        // 调试模式（/cssf debug hud_test victory_banner t）：真实横幅缺失/过期时显示演示数据
        int team = bannerTeam;
        String text = bannerText;
        String sub = bannerSub;
        if (team == 0 || text.isEmpty() || System.currentTimeMillis() > bannerUntil) {
            if (!debugVictoryBanner) return y;
            team = 1;
            text = LangUtil.trs("cssf.hud.debug_t_win");
            sub = LangUtil.trs("cssf.hud.debug_round_end_demo");
        }
        boolean tSide = team == tTeam;
        int accent = applyFade(team == 0 ? 0xFFCCCCCC : tSide ? 0xFFFFD700 : 0xFF66AAFF);
        int bg = applyFade(team == 0 ? 0x99222222 : tSide ? 0x99211506 : 0x990B1A2E);
        int w = 170, h = 24;
        int x = centerX - w / 2;
        context.fill(x, y, x + w, y + h, bg);
        context.drawBorder(x, y, w, h, applyFade(0x44FFFFFF));
        drawScaledText(context, tr, "» §l" + text + "«", centerX, y + 2, 1.0f, accent, true);
        drawScaledText(context, tr, "§8" + sub, centerX, y + 14, 0.75f, 0xFFFFFF, true);
        return y + h + 2;
    }

    /**
     * 【作用】MVP 音乐横幅（CS2 风格）：左侧 22px 头像（队色边框）+ 金色 MVP 徽章 +
     *         MVP 名字 + 音乐行（♪ 作者 - 曲名）；MVP 不在花名册（离线/观战）时按 T 方金色调绘制。
     * 【被谁使用】drawScoreboard（每帧）；内容由 showMvpHint 设置。
     */
    private static void drawMvpBanner(DrawContext context, TextRenderer tr, int centerX, int y) {
        // 调试模式（/cssf debug hud_test mvp_banner t）：真实横幅缺失/过期时显示演示数据；
        // 演示无真实曲目时从曲目清单取第一首带封面的曲目，让角标展示真实封面效果
        String name = mvpName;
        String musicLine = mvpMusicLine;
        MvpMusicIndex.Track track = mvpTrack;
        if (name.isEmpty() || System.currentTimeMillis() > mvpHintUntil) {
            if (!debugMvpBanner) return;
            name = "Steve";
            musicLine = "Demo Artist - Demo Track";
            if (track == null) {
                for (MvpMusicIndex.Track t : MvpMusicIndex.getTracks()) {
                    if (t.iconUrl() != null && !t.iconUrl().isBlank()) {
                        track = t;
                        break;
                    }
                }
            }
        }
        RosterEntry e = findRosterByName(name);
        boolean tSide = e == null || e.team() == tTeam;
        int accent = applyFade(tSide ? 0xFFFFD700 : 0xFF66AAFF);
        int bg = applyFade(tSide ? 0xB3211506 : 0xB30B1A2E);
        int w = 150, h = 26;
        int x = centerX - w / 2;
        context.fill(x, y, x + w, y + h, bg);
        context.drawBorder(x, y, w, h, applyFade(0x44FFFFFF));
        // 左侧头像 22x22（未就绪/未绑定显示名字首字占位）
        int ax = x + 2, ay = y + 2;
        context.fill(ax, ay, ax + 22, ay + 22, applyFade(0xFF161616));
        Base64ImageDecoder.CardTexture face = e == null ? null : FaceImageCache.getTexture(e.avatarType(), e.avatarId());
        if (face != null) {
            context.drawTexture(face.id(), ax, ay, 22, 22, 0f, 0f, face.width(), face.height(), face.width(), face.height());
        } else {
            drawScaledText(context, tr, "§8" + name.substring(0, 1), ax + 11, ay + 7, 1.0f, 0xFFFFFF, true);
        }
        context.drawBorder(ax, ay, 22, 22, accent);
        // 头像右下角音乐盒图标（头像 1/5 大小）：优先绘制所选曲目封面（MvpMusicCache 异步加载），
        // 未加载/无图标/调试演示时回退白色音符占位
        int noteSize = Math.max(4, 22 / 5);
        Base64ImageDecoder.CardTexture cover = track == null ? null : MvpMusicCache.iconTexture(track);
        if (cover != null) {
            context.fill(ax + 22 - noteSize - 1, ay + 22 - noteSize - 1, ax + 22, ay + 22, applyFade(0xE6000000));
            context.drawTexture(cover.id(), ax + 22 - noteSize, ay + 22 - noteSize, noteSize, noteSize,
                    0f, 0f, cover.width(), cover.height(), cover.width(), cover.height());
        } else {
            context.fill(ax + 22 - noteSize - 1, ay + 22 - noteSize - 1, ax + 22, ay + 22, applyFade(0xE6000000));
            drawMusicIcon(context, ax + 22 - noteSize, ay + 22 - noteSize, applyFade(0xFFFFFFFF));
        }
        // 右侧：MVP 徽章 + 名字 + 音乐行
        drawScaledText(context, tr, "§6MVP", ax + 26, y + 3, 0.75f, 0xFFFFFF, false);
        drawScaledText(context, tr, "§f" + name, ax + 26, y + 9, 0.9f, 0xFFFFFF, false);
        drawScaledText(context, tr, "§7♪ " + musicLine, ax + 26, y + 17, 0.75f, 0xFFFFFF, false);
    }

    /**
     * 【作用】爆破对局状态行（计分板下方居中，死亡竞赛对局不显示）：
     *         优先级 C4 已安放（红色，不显示包点位置，CT 需自行寻找）→ 拆弹警告（蓝色）
     *         → 整队离线等待重连（黄色）→ 购买窗口开启（绿色，附商店按键提示）。最多显示一行。
     * 【被谁使用】drawScoreboard（每帧）。
     */
    private static void drawBombStatusLine(DrawContext context, TextRenderer tr, int centerX) {
        if (!bombMode) return;
        String line = null;
        int color = applyFade(0xFFFFFFFF);
        if (bombPlanted) {
            line = LangUtil.trs("cssf.hud.bomb_planted");
            color = applyFade(0xFFFF5555);
        } else if (defuseInProgress) {
            line = LangUtil.trs("cssf.hud.bomb_defusing");
            color = applyFade(0xFF5599FF);
        } else if (waitingReconnect) {
            line = LangUtil.trs("cssf.hud.waiting_reconnect");
            color = applyFade(0xFFFFAA00);
        } else if (buyWindowOpen) {
            line = LangUtil.trs("cssf.hud.buy_time");
            color = applyFade(0xFF55FF55);
        }
        if (line == null) return;
        int y = TOP_Y + SCOREBOARD_H + 4;
        int w = tr.getWidth(Text.literal(line));
        // 文字底衬（半透明黑横条），保证浅色地图背景下可读
        context.fill(centerX - w / 2 - 3, y - 2, centerX + w / 2 + 3, y + 9, applyFade(0x88000000));
        context.drawText(tr, Text.literal(line), centerX - w / 2, y, color, true);
    }

    /**
     * 【作用】绘制半边存活人数：人形小图标（头+身像素块）+ 数字，左侧固定蓝队、右侧固定红队。
     * 【被谁使用】drawScoreboard（每帧）。
     */
    private static void drawAliveCount(DrawContext context, TextRenderer tr, int centerX, boolean blueSide) {
        List<RosterEntry> list = teamListOf(blueSide ? 2 : 1);
        MinecraftClient client = MinecraftClient.getInstance();
        int alive = 0;
        for (RosterEntry e : list) {
            if (isAlive(client, e.uuid())) alive++;
        }
        int color = applyFade(0xFFEEEEEE);
        int numberW = tr.getWidth(Text.literal(String.valueOf(alive)));
        // 蓝队靠左半、红队靠右半，图标 + 数字组合居中于各自半区
        int groupW = 7 + numberW;
        int x = blueSide ? centerX - CENTER_W / 4 - groupW / 2 : centerX + CENTER_W / 4 - groupW / 2;
        int y = TOP_Y + 44;
        drawPersonIcon(context, x, y + 1, color);
        context.drawText(tr, Text.literal(String.valueOf(alive)), x + 7, y, color, true);
    }

    // ==================== 队伍卡片列 ====================

    /**
     * 【作用】绘制一列（一排）玩家卡片；growLeft=true 的左列（蓝队）从锚点向左生长（贴计分板左侧），
     *         右列（红队）从锚点向右生长；队列内自己的卡片排最前（见 splitTeams）。
     * 【被谁使用】onHudRender（每帧，左右各一次）。
     */
    private static void drawTeamRow(DrawContext context, TextRenderer tr, MinecraftClient client,
                                    List<RosterEntry> list, int cardW, int startAnchorX,
                                    boolean preparing, boolean growLeft) {
        if (list.isEmpty()) return;
        int totalW = list.size() * cardW + (list.size() - 1) * GAP;
        int x = growLeft ? startAnchorX - totalW : startAnchorX;
        int y = TOP_Y;
        for (RosterEntry e : list) {
            boolean self = client.player != null && e.uuid().equals(client.player.getUuid());
            drawCard(context, tr, client, e, x, y, cardW, self, preparing);
            x += cardW + GAP;
        }
    }

    /**
     * 【作用】按可用宽度与卡片数计算自适应卡片宽（下限 30，上限标准宽），超宽队伍收窄防溢出。
     * 【被谁使用】onHudRender（每帧）。
     */
    private static int fitCardWidth(int count, int availHalf) {
        if (count <= 0) return CARD_W;
        int w = (availHalf - (count - 1) * GAP) / count;
        return Math.max(24, Math.min(CARD_W, w));
    }

    /**
     * 【作用】绘制单张玩家卡片：名字条（[战队缩写][队伍]玩家名）→ 队色边框头像
     *         （右下角战队徽标小图，无徽标不显示）→ 阶段下挂内容（两阶段均有"当局击杀 + K/D"统计行）：
     *         准备阶段 = 头像左下角血量数字 + 统计行（白色）+ "上一条命击杀徽章"；
     *         对局期间 = 存活画红色血条、阵亡头像压暗并画白色小骷髅 + 统计行（存活白色/阵亡置灰）。
     * 【被谁使用】drawTeamRow（每帧每卡片）。
     */
    private static void drawCard(DrawContext context, TextRenderer tr, MinecraftClient client,
                                 RosterEntry e, int x, int y, int cardW, boolean self, boolean preparing) {
        boolean alive = isAlive(client, e.uuid());
        int avX = x + 2;
        int avY = y + NAME_H;

        // 卡片外框（统一暗描边；自己的卡片用金色描边高亮）
        context.fill(x, y, x + cardW, y + CARD_H, applyFade(0x88000000));
        context.drawBorder(x, y, cardW, CARD_H, applyFade(self ? SELF_FRAME : 0x44000000));

        // ---- 名字条：[战队缩写]玩家名（缩写缺失才回退全名；无战队直接玩家名），阵亡置灰 ----
        // 卡片宽仅 120px，用全名会挤压玩家名，统一优先展示缩写
        String clanTag = e.clanAbbr() == null || e.clanAbbr().isEmpty() ? e.clanName() : e.clanAbbr();
        String cCode = alive ? "§7" : "§8";
        String nCode = alive ? "§f" : "§8";
        drawNameStrip(context, tr, clanTag == null ? "" : clanTag, cCode, nCode, e.name(), x + 2, y + 1, cardW - 4);

        // ---- 头像：深色底 + 绑定头像（QQ/B站，未设置显示深色占位） ----
        context.fill(avX, avY, avX + AV, avY + AV, applyFade(0xFF161616));
        Base64ImageDecoder.CardTexture face = FaceImageCache.getTexture(e.avatarType(), e.avatarId());
        if (face != null) {
            context.drawTexture(face.id(), avX, avY, AV, AV, 0f, 0f, face.width(), face.height(), face.width(), face.height());
        } else {
            // 头像未就绪/未绑定：显示名字首字占位
            String initial = e.name().isEmpty() ? "?" : e.name().substring(0, 1);
            drawScaledText(context, tr, "§8" + initial, avX + AV / 2f, avY + AV / 2f - 4, 1.0f, 0xFFFFFF, true);
        }
        // 阵亡：头像压暗（半透明黑罩）
        if (!alive) {
            context.fill(avX, avY, avX + AV, avY + AV, applyFade(0x96000000));
        }
        // 队色头像边框（自己的卡片用金色）
        context.drawBorder(avX, avY, AV, AV, applyFade(self ? SELF_FRAME : (e.team() == 1 ? RED_FRAME : BLUE_FRAME)));

        // ---- 头像右下角战队徽标（没有设置徽标则不显示；徽标尺寸随卡片缩小为 9） ----
        drawClanBadge(context, e.badge(), avX + AV - 9, avY + AV - 9, 9);

        // ---- 拆弹装备标记（爆破图 CT 且持有时，卡片右上角绿色小钳图标） ----
        if (e.defuseKit()) {
            int markX = x + cardW - 9;
            int markY = y + 2;
            context.fill(markX, markY, markX + 7, markY + 7, applyFade(0xB3006600));
            context.drawText(tr, Text.literal("✂"), markX + 1, markY, applyFade(0xFF55FF55), true);
        }

        // ---- 阶段下挂内容 ----
        if (preparing) {
            // 准备阶段：头像左下角血量数字（白字阴影）
            var ent = getPlayerEntity(client, e.uuid());
            if (ent != null && alive) {
                String hp = String.format("%.0f", Math.max(0, ent.getHealth()));
                context.drawText(tr, Text.literal(hp), avX + 2, avY + AV - 9, applyFade(0xFFFFFFFF), true);
            }
            // 下方第一行：个人击杀 + 本局 K/D（1 位小数）
            double kd = e.deaths() == 0 ? e.kills() : (double) e.kills() / e.deaths();
            String statLine = LangUtil.trs("cssf.hud.stat_line", e.kills(), String.format("%.1f", kd));
            drawScaledText(context, tr, statLine, x + cardW / 2f, y + CARD_H + 2, 0.75f, 0xFFFFFF, true);
            // 下方第二行：上一条命击杀徽章（白色小骷髅 + 绿色 N杀），无则不显示
            if (e.lastLifeKills() > 0) {
                String badgeText = LangUtil.trs("cssf.hud.last_life_kills_badge", e.lastLifeKills());
                int badgeW = 8 + tr.getWidth(Text.literal(badgeText)) * 3 / 4;
                int bx = x + cardW / 2 - badgeW / 2;
                drawSkullIcon(context, bx, y + CARD_H + 11, applyFade(0xFFEEEEEE));
                drawScaledText(context, tr, badgeText, bx + 8, y + CARD_H + 10, 0.75f, 0x55FF55, false);
            }
        } else {
            // 对局期间：存活 = 头像下方红色血条；阵亡 = 白色小骷髅
            if (alive) {
                var ent = getPlayerEntity(client, e.uuid());
                float max = ent != null ? Math.max(1f, ent.getMaxHealth()) : 20f;
                float hp = ent != null ? Math.max(0f, ent.getHealth()) : 0f;
                int barW = cardW - 8;
                int bx = x + (cardW - barW) / 2;
                int by = y + CARD_H + 3;
                context.fill(bx, by, bx + barW, by + 3, applyFade(0x66000000));
                int fillW = (int) (barW * (hp / max));
                if (fillW > 0) {
                    context.fill(bx, by, bx + fillW, by + 3, applyFade(0xFFDD3333));
                }
            } else {
                drawSkullIcon(context, x + cardW / 2 - 3, y + CARD_H + 3, applyFade(0xFFEEEEEE));
            }
            // 下方：当局击杀 + K/D 统计行（存活白色 / 阵亡置灰），与准备阶段同格式
            double kd = e.deaths() == 0 ? e.kills() : (double) e.kills() / e.deaths();
            String statLine = alive
                    ? LangUtil.trs("cssf.hud.stat_line", e.kills(), String.format("%.1f", kd))
                    : LangUtil.trs("cssf.hud.stat_line_dead", e.kills(), String.format("%.1f", kd));
            drawScaledText(context, tr, statLine, x + cardW / 2f, y + CARD_H + 10, 0.75f, 0xFFFFFF, true);
        }
    }

    /**
     * 【作用】绘制头像右下角战队徽标小图（URL 徽标客户端自行下载，base64 徽标走分片缓存）；
     * 徽标缺失/未设置时不绘制（徽标分片未就绪时同样不画，到货后下一帧自动出现）。
     * 【被谁使用】drawCard（每帧）。
     */
    private static void drawClanBadge(DrawContext context, String badgeValue, int x, int y, int size) {
        if (badgeValue == null || badgeValue.isEmpty()) return;
        // 【作用】base64 徽标 id 缺失时请求补发（幂等，已请求过直接返回）；URL 徽标由 UrlImageCache 自行下载
        if (!ClanManager.isBadgeUrl(badgeValue)) {
            BadgeCache.requestIfMissing(badgeValue);
        }
        Base64ImageDecoder.CardTexture tex = UrlImageCache.resolveBadgeTexture(badgeValue);
        if (tex == null) return;
        context.drawTexture(tex.id(), x, y, size, size, 0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
        context.drawBorder(x, y, size, size, applyFade(0xFF222222));
    }

    // ==================== 小部件与工具 ====================

    /**
     * 【作用】绘制名字条文字（0.75 缩放居中）：[战队缩写][队伍]{玩家名}；
     * 超宽时只截断玩家名尾部为 …（保证格式码与队/战队标记完整，不会截断 § 转义对）。
     * 【修复】旧实现用 while 逐字符截断（长度不变——删 1 字符补 1 个 …，最小只能缩到 "X…"），
     *         当 头部[缩写][队] + "X…" 仍超宽时条件永不满足且字符串不再变化 → 渲染线程死循环
     *         （表现：匹配传送进场后 HUD 首帧卡死、无报错只能杀进程）。改为有界 for 循环，
     *         最多循环 名字长度-1 次，即使缩到 1 字符仍超宽也按原注释语义整体接受。
     * 【被谁使用】drawCard（每帧）。
     */
    private static void drawNameStrip(DrawContext context, TextRenderer tr, String clanName, String cCode,
                                      String nCode, String name, int x, int y, int maxW) {
        double scale = 0.75;
        String clanSeg = clanName.isEmpty() ? "" : cCode + "[" + clanName + "]";
        String head = clanSeg + nCode;
        String shownName = name;
        String text = head + shownName;
        // 【作用】名字超宽时逐字符截断为 …；有界循环（最多 name.length()-1 次），缩到 1 字符仍超宽则整体接受
        if (tr.getWidth(Text.literal(text)) * scale > maxW) {
            for (int keep = name.length() - 1; keep >= 1; keep--) {
                shownName = name.substring(0, keep) + "…";
                text = head + shownName;
                if (tr.getWidth(Text.literal(text)) * scale <= maxW) break;
            }
        }
        drawScaledText(context, tr, text, (float) (x + maxW / 2.0), y, (float) scale, 0xFFFFFF, true);
    }

    /** 【作用】按缩放绘制带 § 格式码的文本；centerX=true 时按渲染后宽度水平居中。HUD 内部与观察者 HUD 使用。 */
    static void drawScaledText(DrawContext context, TextRenderer tr, String text,
                               float x, float y, float scale, int color, boolean centerX) {
        var matrices = context.getMatrices();
        matrices.push();
        if (centerX) {
            float w = tr.getWidth(Text.literal(text)) * scale;
            x -= w / 2f;
        }
        matrices.translate(x, y, 0);
        matrices.scale(scale, scale, 1f);
        context.drawText(tr, Text.literal(text), 0, 0, applyFade(color), true);
        matrices.pop();
    }

    /** 【作用】绘制白色人形小图标（头 3x2 + 身 5x3 像素块），存活人数用。仅 HUD 内部使用。 */
    private static void drawPersonIcon(DrawContext context, int x, int y, int color) {
        context.fill(x + 1, y, x + 4, y + 2, color);
        context.fill(x, y + 3, x + 5, y + 6, color);
    }

    /** 【作用】绘制白色小骷髅图标（头骨 + 下颚 + 深色眼窝），阵亡标记与击杀徽章用。仅 HUD 内部使用。 */
    private static void drawSkullIcon(DrawContext context, int x, int y, int color) {
        context.fill(x + 1, y, x + 6, y + 4, color);
        context.fill(x + 2, y + 4, x + 5, y + 5, color);
        context.fill(x + 2, y + 2, x + 3, y + 3, 0xFF1A1A1A);
        context.fill(x + 4, y + 2, x + 5, y + 3, 0xFF1A1A1A);
    }

    /** 【作用】绘制金色音符小图标（符干 + 符头，4x4 像素），MVP 横幅头像角标用。仅 HUD 内部使用。 */
    private static void drawMusicIcon(DrawContext context, int x, int y, int color) {
        context.fill(x + 3, y, x + 4, y + 3, color);      // 符干（右侧竖线）
        context.fill(x + 1, y + 2, x + 3, y + 4, color);  // 符头（左下 2x2）
    }

    /** 【作用】将颜色的 alpha 通道按 fadeAlpha 缩放，使背景/边框/文字同步淡入淡出。 */
    static int applyFade(int argb) {
        int a = (int) (((argb >>> 24) & 0xFF) * fadeAlpha);
        return (argb & 0xFFFFFF) | (a << 24);
    }

    // 将秒数格式化为 "分:秒"（两位补零）
    static String formatTime(int seconds) {
        int minutes = seconds / 60;
        int secs = seconds % 60;
        return String.format("%02d:%02d", minutes, secs);
    }

    // ==================== 花名册辅助 ====================

    /**
     * 【作用】把花名册按固定左右拆分：左列固定蓝队（队伍2）、右列固定红队（队伍1），
     *         不随自己所在队伍互换；自己的卡片在本队列内排最前（保留 CS2 快速找到自己的习惯）。
     * 【被谁使用】onHudRender（每帧）。
     */
    private static void splitTeams(MinecraftClient client, List<RosterEntry> leftBlue, List<RosterEntry> rightRed) {
        UUID self = client.player != null ? client.player.getUuid() : null;
        RosterEntry selfEntry = null;
        for (RosterEntry e : roster) {
            if (self != null && e.uuid().equals(self)) {
                selfEntry = e;
            } else if (e.team() == 2) {
                leftBlue.add(e);
            } else {
                rightRed.add(e);
            }
        }
        if (selfEntry != null) {
            (selfEntry.team() == 2 ? leftBlue : rightRed).add(0, selfEntry);
        }
    }

    /** 【作用】取指定队伍编号（1 红 / 2 蓝）的花名册列表（存活人数统计用）。仅 HUD 内部使用。 */
    private static List<RosterEntry> teamListOf(int team) {
        List<RosterEntry> list = new ArrayList<>();
        for (RosterEntry e : roster) {
            if (e.team() == team) list.add(e);
        }
        return list;
    }

    /**
     * 【作用】按 UUID 查找客户端世界中的玩家实体（血量/存活读取用）；不在世界（未追踪/已下线）返回 null。
     * 【被谁使用】drawCard/isAlive（每帧）。
     */
    private static net.minecraft.client.network.AbstractClientPlayerEntity getPlayerEntity(MinecraftClient client, UUID uuid) {
        if (client.world == null) return null;
        for (var p : client.world.getPlayers()) {
            if (p.getUuid().equals(uuid)) return p;
        }
        return null;
    }

    /**
     * 【作用】判断玩家当前是否存活（客户端本地读取，不走网络）：
     * 实体不存在（未追踪/已下线/死亡动画结束移除）或生命值 ≤ 0 视为阵亡。
     * 【被谁使用】drawCard/drawAliveCount（每帧）。
     */
    private static boolean isAlive(MinecraftClient client, UUID uuid) {
        var entity = getPlayerEntity(client, uuid);
        return entity != null && entity.isAlive() && entity.getHealth() > 0;
    }

    // ==================== 数据更新方法 ====================

    /**
     * 【作用】整体覆盖写入服务端推送的 HUD 数据（地图名/比分/倒计时/阶段/花名册 JSON/扩展信息 JSON），
     *         花名册在此解析为条目列表（单包 ≤64KiB，解析失败保留上一次花名册并告警）；
     *         extraJson 为爆破回合状态（死亡竞赛对局为 "{}"），解析进 bomb* 静态字段。
     * 【被谁使用】仅被 ClientNetworkHandler 的 HudDataPayload 接收器调用。
     */
    public static void updateData(String name, int red, int blue, int time, boolean game, int phaseOrdinal, String rosterJson, String extraJson) {
        mapName = name;
        redKills = red;
        blueKills = blue;
        remainingSeconds = time;
        inGame = game;
        phase = phaseOrdinal;
        roster = parseRoster(rosterJson);
        parseExtra(extraJson);
    }

    /**
     * 【作用】解析 HUD 扩展信息 JSON（爆破回合状态：bombMode/round/wins1/wins2/tTeam/ot/
     *         otRound/planted/bombTimer/buyTime/waiting/defusing；两模式通用的名牌隐藏状态
     *         nameTagsHidden）；损坏 JSON 静默保留旧值。
     * 【被谁使用】updateData（每次收到 hud_data 包）。
     */
    private static void parseExtra(String extraJson) {
        if (extraJson == null || extraJson.isEmpty()) return;
        try {
            JsonObject o = JsonParser.parseString(extraJson).getAsJsonObject();
            bombMode = o.has("bombMode") && o.get("bombMode").isJsonPrimitive() && o.get("bombMode").getAsBoolean();
            // 本局名牌隐藏状态（对局开始全员投票结果，死亡竞赛/爆破对局均可下发；须在
            // !bombMode 提前返回之前解析，否则死亡竞赛对局永远收不到）
            nameTagsHidden = o.has("nameTagsHidden") && o.get("nameTagsHidden").isJsonPrimitive()
                    && o.get("nameTagsHidden").getAsBoolean();
            // 胜利横幅（回合/整场结束）：字段缺失（未设置/已过期）时自动清除
            bannerTeam = optInt(o, "bannerTeam");
            bannerText = optString(o, "bannerText");
            bannerSub = optString(o, "bannerSub");
            bannerUntil = optLong(o, "bannerUntil");
            // 【作用】观察者视图标记（服务端仅为观察者的 HUD 副本携带 ob=true；常规快照缺省复位 false）。
            //        须在 !bombMode 提前返回之前解析，否则死亡竞赛对局的观察者永远收不到标记
            observing = o.has("ob") && o.get("ob").isJsonPrimitive() && o.get("ob").getAsBoolean();
            // 【作用】暂停状态（两模式通用；字段缺省=未暂停。须在 !bombMode 提前返回之前解析）
            matchPaused = o.has("paused") && o.get("paused").isJsonPrimitive() && o.get("paused").getAsBoolean();
            pauseRemaining = matchPaused ? optInt(o, "pauseRemaining") : 0;
            // 【作用】本局生效天气/时间（两模式通用；服务端统一决策=会话投票覆盖回退地图配置，
            //        仅非真实值时下发，缺键复位走原版。须在 !bombMode 提前返回之前解析，
            //        否则死亡竞赛对局收不到覆盖值。MatchEnvironmentOverride 据此做环境覆盖）
            hudWeather = o.has("weather") && o.get("weather").isJsonPrimitive()
                    ? o.get("weather").getAsString() : "DEFAULT";
            hudTimeTicks = o.has("time") && o.get("time").isJsonPrimitive() ? o.get("time").getAsLong() : -1L;
            if (!bombMode) {
                buyWindowOpen = false;
                waitingReconnect = false;
                defuseInProgress = false;
                return;
            }
            wins1 = optInt(o, "wins1");
            wins2 = optInt(o, "wins2");
            roundNumber = optInt(o, "round");
            tTeam = optInt(o, "tTeam") == 2 ? 2 : 1;
            bombPlanted = o.has("planted") && o.get("planted").isJsonPrimitive() && o.get("planted").getAsBoolean();
            bombTimerSeconds = optInt(o, "bombTimer");
            buyWindowOpen = o.has("buyTime") && o.get("buyTime").isJsonPrimitive() && o.get("buyTime").getAsBoolean();
            waitingReconnect = o.has("waiting") && o.get("waiting").isJsonPrimitive() && o.get("waiting").getAsBoolean();
            defuseInProgress = o.has("defusing") && o.get("defusing").isJsonPrimitive() && o.get("defusing").getAsBoolean();
        } catch (Exception e) {
            cn.woshiikun_1145.mcmod.choco.cssf.Cssf.LOGGER.warn(
                    "[CSSF - HudOverlay] Failed to parse HUD extra JSON, keeping previous bomb state", e);
        }
    }

    /**
     * 【作用】解析花名册 JSON（紧凑数组，字段见 MatchManager#buildRosterJson）为条目列表；
     * 空/非法 JSON 返回空列表（HUD 退化为仅显示中央计分板）。
     * 【被谁使用】updateData（每次收到 hud_data 包）。
     */
    private static List<RosterEntry> parseRoster(String rosterJson) {
        List<RosterEntry> list = new ArrayList<>();
        if (rosterJson == null || rosterJson.isEmpty()) return list;
        try {
            JsonArray arr = JsonParser.parseString(rosterJson).getAsJsonArray();
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                String u = optString(o, "u");
                UUID uuid;
                try {
                    uuid = UUID.fromString(u);
                } catch (IllegalArgumentException bad) {
                    continue;
                }
                list.add(new RosterEntry(
                    uuid,
                    optString(o, "n"),
                    optInt(o, "t"),
                    optInt(o, "k"),
                    optInt(o, "d"),
                    optInt(o, "lk"),
                    optString(o, "c"),
                    optString(o, "cn"),
                    optString(o, "b"),
                    optString(o, "at"),
                    optString(o, "ai"),
                    o.has("kit") && o.get("kit").isJsonPrimitive() && o.get("kit").getAsBoolean(),
                    // 观察者 HUD 扩展字段：h=血量（-1 离线）/hm=最大生命值（缺省 20）/m=金额（缺省 -1 无经济列）/w=主手物品 id
                    o.has("h") ? optInt(o, "h") : -1,
                    o.has("hm") ? Math.max(1, optInt(o, "hm")) : 20,
                    o.has("m") ? optInt(o, "m") : -1,
                    optString(o, "w")
            ));
            }
        } catch (Exception e) {
            cn.woshiikun_1145.mcmod.choco.cssf.Cssf.LOGGER.warn(
                    "[CSSF - HudOverlay] Failed to parse roster JSON, keeping previous roster", e);
            return list;
        }
        return list;
    }

    /** 【作用】读取 JSON 对象字符串字段（缺失/null 返回空串）。仅 parseRoster 使用。 */
    private static String optString(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    /** 【作用】读取 JSON 对象整数字段（缺失/null 返回 0）。仅 parseRoster/parseExtra 使用。 */
    private static int optInt(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : 0;
    }

    /** 【作用】读取 JSON 对象长整数字段（缺失/null 返回 0）。仅 parseExtra 使用。 */
    private static long optLong(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : 0;
    }

    /** 【作用】按名字查找花名册条目（胜利/MVP 横幅取头像与队伍用），无则返回 null。 */
    private static RosterEntry findRosterByName(String name) {
        for (RosterEntry e : roster) {
            if (e.name().equals(name)) return e;
        }
        return null;
    }

    /**
     * 【作用】断线时清空 HUD 数据并重置淡出动画状态。
     * 【被谁使用】仅被 ClientNetworkHandler 的 DISCONNECT 回调调用。
     */
    public static void reset() {
        mapName = "";
        redKills = 0;
        blueKills = 0;
        remainingSeconds = 0;
        inGame = false;
        phase = 0;
        roster = List.of();
        bombMode = false;
        wins1 = 0;
        wins2 = 0;
        tTeam = 1;
        bombPlanted = false;
        bombTimerSeconds = 0;
        buyWindowOpen = false;
        waitingReconnect = false;
        defuseInProgress = false;
        nameTagsHidden = false;
        hudWeather = "DEFAULT";
        hudTimeTicks = -1L;
        bannerTeam = 0;
        bannerText = "";
        bannerSub = "";
        bannerUntil = 0;
        clearMvpHint();
        observing = false;
        roundNumber = 0;
        fadeAlpha = 0;
    }

    /** 【作用】显示 MVP 音乐横幅（限时；track 供头像角标绘制所选曲目封面，可为 null）。仅客户端。 */
    public static void showMvpHint(String name, String musicLine, MvpMusicIndex.Track track, long durationMs) {
        mvpName = name == null ? "" : name;
        mvpMusicLine = musicLine == null ? "" : musicLine;
        mvpTrack = track;
        mvpHintUntil = System.currentTimeMillis() + Math.max(0, durationMs);
    }

    /** 【作用】清除 MVP 音乐横幅（断线/新对局时调用）。仅客户端。 */
    public static void clearMvpHint() {
        mvpName = "";
        mvpMusicLine = "";
        mvpTrack = null;
        mvpHintUntil = 0;
    }

    // 是否处于对局中（当前无调用方，预留查询接口）
    public static boolean isInGame() {
        return inGame;
    }

    /**
     * 【作用】当前客户端是否为观察者视图（服务端 HUD extraJson 的 ob 标记）。
     * 【被谁使用】ObserverHudOverlay 渲染分支、CssfClient 主手物品上报（观察者不上报）。仅客户端。
     */
    public static boolean isObserving() {
        return observing;
    }

    /**
     * 【作用】当前是否处于爆破对局中（对局进行中且服务端下发的回合状态为爆破模式）。
     * 【被谁使用】名牌隐藏 Mixin（PlayerEntityRendererMixin）与包点标记渲染
     *             （BombsiteMarkerRenderer）作为显示条件。仅客户端。
     */
    public static boolean isBombMatchInGame() {
        return inGame && bombMode;
    }

    /**
     * 【作用】本局是否对全体玩家隐藏名牌（对局开始前全员投票通过后由服务端经 HUD 数据下发，
     *         对局结束空快照/断线时复位 false）。
     * 【被谁使用】名牌隐藏 Mixin（PlayerEntityRendererMixin）作为显示条件。仅客户端。
     */
    public static boolean isNameTagsHidden() {
        return nameTagsHidden;
    }

    /**
     * 【作用】读取当前对局的地图 ID（HUD 数据包携带的 mapName，与服务端 maps.json 的地图 id
     *         同一键空间；未在对局时为空串）。
     * 【被谁使用】BombsiteMarkerRenderer 从 ConfigDataCache 匹配当前对局的地图配置、
     *           MatchEnvironmentOverride 查地图边界（雪覆盖范围）。仅客户端。
     */
    public static String getMapName() {
        return mapName;
    }

    /**
     * 【作用】读取本局生效天气覆盖（HUD extraJson weather；"DEFAULT"=跟随真实天气）。
     * 【被谁使用】MatchEnvironmentOverride（ClientWorld 天气覆盖判定）。仅客户端。
     */
    public static String getHudWeather() {
        return hudWeather;
    }

    /**
     * 【作用】读取本局生效时间刻数（HUD extraJson time；-1=跟随真实时间，0~24000=覆盖）。
     * 【被谁使用】MatchEnvironmentOverride（ClientWorld 时间覆盖判定）。仅客户端。
     */
    public static long getHudTimeTicks() {
        return hudTimeTicks;
    }
}
