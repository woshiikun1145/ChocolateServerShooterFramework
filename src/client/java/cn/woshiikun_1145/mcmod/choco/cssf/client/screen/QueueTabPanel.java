package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.QueueStatusCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.QueueStatusCache.Snapshot;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

import java.util.List;

/**
 * 【作用】主菜单"队列"标签页面板（现代化深色卡片风格）。
 * 【被谁使用】仅 MatchMenuScreen 使用（drawContent 委托 draw、mouseScrolled 委托 scroll）。
 * 卡片结构（自上而下，均为 ModernUi 深色圆角卡片 + 主题色卡片标题）：
 * 1. 我的匹配状态：玩家名 + 战队徽标/头像 + 战队名缩写；当前匹配的地图与进度；
 *    右侧地图图片（从左到右不透明度渐变：左 0% → 右 100%）。
 * 2. 战队匹配状态：战队名/缩写/正在匹配人数 + 每个在队列成员的 map | player 列表。
 * 3. 快速匹配队列：竞技/休闲两模式并排展示排队人数与玩家名单（服务端随快照下发）。
 * 4. 各地图状态行：红字（对局中/被禁用/冷却中）或绿字（可用 + 排队人数 + 正在匹配的玩家）。
 * 整页可滚动；地图显示名/类型/图片按 id 从 ConfigDataCache 解析。
 */
@Environment(EnvType.CLIENT)
public class QueueTabPanel {

    private static final int CELL_BORDER = 0x44FFFFFF;
    private static final int IMAGE_CELL_WIDTH = 240;
    private static final int IMAGE_STRIP_COUNT = 24;
    private static final int MAX_PLAYERS_LINES = 6;

    private final MatchMenuScreen menu;
    private int scrollOffset = 0;
    /** 内容总高（含全部行与尾部留白，与 scrollOffset 无关），滚动上限按 contentHeight - viewHeight 计算 */
    private int contentHeight = 0;
    /** 页面可视高度（draw 时回写），供 scroll 计算最大可滚动距离 */
    private int viewHeight = 0;

    /** 本帧页面垂直裁剪范围（draw 设置）：渐变图嵌套裁剪与其求交（嵌套 scissor 不自动相交），防滚动行把图片画到页面外 */
    private int pageTop = 0;
    private int pageBottom = 0;

    /** 地图行分模式展示：每 3 秒在竞技/休闲之间轮换（全局同步切换） */
    private boolean showingCasual = false;
    private long lastFlipMs = 0;

    // 【作用】"观战对局"按钮的本帧屏幕矩形与对应对局信息（drawMapRow 写入，mouseClicked 命中判定用；每帧重置）
    private int[] spectateBtnRect = null;
    private Snapshot.MatchInfo spectateBtnMatch = null;

    // 【作用】构造面板并持有宿主 Screen（借用其 textRenderer / addTextField 等桥接方法）
    public QueueTabPanel(MatchMenuScreen menu) {
        this.menu = menu;
    }

    /** 距上次轮换满 3 秒则切换展示模式 */
    private void tickModeRotation() {
        long now = System.currentTimeMillis();
        if (now - lastFlipMs >= 3000) {
            lastFlipMs = now;
            showingCasual = !showingCasual;
        }
    }

    // 【作用】当前轮换展示的模式名（"休闲模式"/"竞技模式"），与服务端 ModeRow.mode（modeDisplayName）完全一致，
    // 作为 currentModeData 的匹配键（旧版用"休闲"/"竞技"短名匹配导致队列人数/玩家列表永远为空）
    private String currentModeLabel() {
        return showingCasual ? "休闲模式" : "竞技模式";
    }

    /** 模式短标签（"[休闲]"/"[竞技]"，地图行左下角展示用，不带"模式"后缀） */
    private String currentModeTag() {
        return showingCasual ? LangUtil.trs("cssf.gui.queue.mode_tag_casual") : LangUtil.trs("cssf.gui.queue.mode_tag_competitive");
    }

    /** 取地图当前轮换模式的队列数据 */
    private Snapshot.ModeRow currentModeData(Snapshot.MapRow map) {
        String label = currentModeLabel();
        for (Snapshot.ModeRow mr : map.modes) {
            if (label.equals(mr.mode)) return mr;
        }
        return null;
    }

    /** 取指定模式名的快速匹配队列数据（找不到返回 null）。 */
    private Snapshot.ModeRow quickModeData(List<Snapshot.ModeRow> quick, String modeLabel) {
        for (Snapshot.ModeRow mr : quick) {
            if (modeLabel.equals(mr.mode)) return mr;
        }
        return null;
    }

    /**
     * 【作用】滚动队列页内容（滚轮向上看顶部，向下看底部）。
     * 上限 = 内容总高 - 页面可视高（滚到底时内容底缘对齐页面底缘），下限 = 0。
     * 【被谁使用】MatchMenuScreen#mouseScrolled（selectedTab == TAB_QUEUE 时转发）
     */
    public void scroll(double verticalAmount) {
        scrollOffset = Math.max(0, scrollOffset - (int) (verticalAmount * 20));
        scrollOffset = Math.min(scrollOffset, Math.max(0, contentHeight - viewHeight));
    }

    /**
     * 【作用】队列页主渲染：从 QueueStatusCache 快照依次绘制"自己状态行 / 战队状态行 /
     * 快速匹配队列行 / 各地图状态行"，整页用裁剪区 + scrollOffset 实现滚动，
     * 并按各行实际高度推进 rowY、回写 contentHeight。
     * 【被谁使用】MatchMenuScreen#drawContent（selectedTab == TAB_QUEUE 时委托）
     */
    public void draw(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        tickModeRotation();
        Snapshot snap = QueueStatusCache.getInstance().get();

        int rowGap = 12;
        int rowY = y - scrollOffset;
        int inner = x + 10;
        int innerW = width - 20;

        // 本帧"观战对局"按钮命中区重置（drawMapRow 内重新写入）
        spectateBtnRect = null;
        spectateBtnMatch = null;

        // 记录页面裁剪范围（供 drawGradientImage 求交）
        pageTop = y;
        pageBottom = y + height;
        context.enableScissor(x, y, x + width, y + height);

        // ===== 行1：自己的匹配状态 =====
        int ownH = 84;
        drawOwnRow(context, tr, snap.own, inner, rowY, innerW, ownH);
        rowY += ownH + rowGap;

        // ===== 行2：自己战队的匹配状态 =====
        int clanLines = snap.clan.inClan ? snap.clan.members.size() : 0;
        int clanH = Math.max(70, 34 + Math.min(clanLines, MAX_PLAYERS_LINES) * 13 + (clanLines > MAX_PLAYERS_LINES ? 12 : 0));
        drawClanRow(context, tr, snap.clan, inner, rowY, innerW, clanH);
        rowY += clanH + rowGap;

        // ===== 行3：快速匹配队列（竞技/休闲两模式并排） =====
        int quickH = 84;
        drawQuickRow(context, tr, snap.quick, inner, rowY, innerW, quickH);
        rowY += quickH + rowGap;

        // ===== 行4+：地图状态行 =====
        for (Snapshot.MapRow map : snap.maps) {
            Snapshot.ModeRow modeDataForHeight = currentModeData(map);
            int lines = Math.min((modeDataForHeight != null ? modeDataForHeight.players.size() : 0), MAX_PLAYERS_LINES);
            int h = Math.max(84, 40 + lines * 12 + ((modeDataForHeight != null ? modeDataForHeight.players.size() : 0) > MAX_PLAYERS_LINES ? 12 : 0));
            drawMapRow(context, tr, map, inner, rowY, innerW, h, mouseX, mouseY);
            rowY += h + rowGap;
        }
        // 回写内容总高：rowY 起点是 y - scrollOffset，须加回 scrollOffset 才是真实总高；
        // 并按"总高 - 可视高"钳制 scrollOffset（内容变少时防止停在越界位置）
        contentHeight = (rowY - y + scrollOffset) + 20;
        viewHeight = height;
        scrollOffset = Math.min(scrollOffset, Math.max(0, contentHeight - height));
        context.disableScissor();

        if (snap.maps.isEmpty()) {
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.no_maps"),
                    x + 20, y + 4, ModernUi.TEXT_SECONDARY, true);
        }
    }

    // ===== 行1：自己的匹配状态 =====

    /**
     * 【作用】绘制"自己的匹配状态"卡片：左列玩家名 + 战队徽标 + 头像 + 战队名缩写，
     * 中列当前匹配的地图/模式与进度，右列在队列中时绘制渐变地图图。
     */
    private void drawOwnRow(DrawContext context, TextRenderer tr, Snapshot.Own own,
                            int x, int y, int width, int height) {
        drawRowFrame(context, x, y, width, height, LangUtil.trs("cssf.gui.queue.title_own"));
        int cellA = 250;
        int imgW = Math.min(IMAGE_CELL_WIDTH, width - cellA - 20);
        int imgX = x + width - imgW; // 图片右缘贴齐行边框

        // 竖直分隔线：仅右列实际有内容（排队中的地图图片）时绘制，避免空态下突兀的竖线
        if (own.inQueue) {
            context.fill(x + cellA, y + 26, x + cellA + 1, y + height - 4, CELL_BORDER);
            if (width - imgW - 24 > cellA) {
                context.fill(imgX - 6, y + 26, imgX - 5, y + height - 4, CELL_BORDER);
            }
        }

        // 玩家名 + 战队徽标（黄框）+ 头像（徽标右侧）
        String playerName = menu.getPlayerName();
        context.drawText(tr, Text.literal(playerName), x + 12, y + 30, ModernUi.TEXT_PRIMARY, true);
        int badgeX = x + 12 + tr.getWidth(playerName) + 8;
        drawBadge(context, badgeX, y + 26, 18);
        if (!own.avatarType.isEmpty()) {
            drawAvatar(context, badgeX + 18 + 6, y + 26, 18, own.avatarType, own.avatarId);
        }
        // 战队名 缩写
        var mineClan = cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache.getInstance().getMine();
        if (mineClan.inClan && mineClan.clan != null) {
            context.drawText(tr, Text.literal("§6" + mineClan.clan.name + " §7[§e" + mineClan.clan.abbr + "§7]"),
                    x + 12, y + 52, ModernUi.TEXT_PRIMARY, true);
        } else {
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.not_in_clan"), x + 12, y + 52, ModernUi.TEXT_SECONDARY, true);
        }

        // 中列：匹配状态（超宽时截断加省略号，不越过图片分隔线）
        int midX = x + cellA + 12;
        int midW = imgX - 12 - midX;
        if (own.inQueue) {
            context.drawText(tr, truncate(tr, LangUtil.trs("cssf.gui.queue.matching_map_mode", own.map, orDefault(own.mode, "")), midW),
                    midX, y + 28, ModernUi.TEXT_PRIMARY, true);
            String progress;
            if (own.needed < 0) {
                progress = LangUtil.trs("cssf.gui.queue.progress_wait", own.matched);
            } else {
                progress = LangUtil.trs("cssf.gui.queue.progress_need", own.matched, own.needed);
            }
            context.drawText(tr, truncate(tr, progress, midW), midX, y + 54, ModernUi.TEXT_SECONDARY, true);
        } else {
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.not_matching"), midX, y + 28, ModernUi.TEXT_SECONDARY, true);
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.goto_match"), midX, y + 54, ModernUi.TEXT_FADED, true);
        }

        // 右列：地图图片 + 渐变
        if (own.inQueue) {
            drawGradientImage(context, own.mapId, imgX, y + 6, imgW, height - 12);
        }
    }

    // ===== 行2：自己战队的匹配状态 =====

    /**
     * 【作用】绘制"自己战队的匹配状态"卡片：左列战队名/缩写/正在匹配人数，
     * 中列逐行列出在队列成员的"地图 | 玩家"（超上限折叠为"…… 共 N 人"），未入队时提示引导。
     */
    private void drawClanRow(DrawContext context, TextRenderer tr, Snapshot.ClanRow clan,
                             int x, int y, int width, int height) {
        drawRowFrame(context, x, y, width, height, LangUtil.trs("cssf.gui.queue.title_clan"));
        int cellA = 250;
        // 竖直分隔线：仅战队有成员在队列中（右列有明细可看）时绘制，空态下不画突兀竖线
        if (clan.inClan && !clan.members.isEmpty()) {
            context.fill(x + cellA, y + 26, x + cellA + 1, y + height - 4, CELL_BORDER);
        }

        if (clan.inClan) {
            context.drawText(tr, Text.literal("§6" + clan.name), x + 12, y + 28, ModernUi.TEXT_PRIMARY, true);
            context.drawText(tr, Text.literal("[§e" + clan.abbr + "§7]"), x + 12, y + 42, ModernUi.TEXT_SECONDARY, true);
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.clan_matching_count", clan.count), x + 12, y + height - 18, ModernUi.TEXT_PRIMARY, true);

            int lineX = x + cellA + 12;
            int lineY = y + 28;
            if (clan.members.isEmpty()) {
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.clan_no_members"), lineX, lineY, ModernUi.TEXT_SECONDARY, true);
            } else {
                int lineMaxW = x + width - 8 - lineX;
                int shown = 0;
                for (Snapshot.ClanRow.MemberRow m : clan.members) {
                    if (shown >= MAX_PLAYERS_LINES) {
                        context.drawText(tr, LangUtil.tr("cssf.gui.queue.clan_more_members", clan.members.size()),
                                lineX, lineY, ModernUi.TEXT_FADED, true);
                        break;
                    }
                    context.drawText(tr, truncate(tr, "§6" + m.map + " §7| §f" + m.player, lineMaxW),
                            lineX, lineY, ModernUi.TEXT_PRIMARY, true);
                    lineY += 13;
                    shown++;
                }
            }
        } else {
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.you_not_in_clan"), x + 12, y + 30, ModernUi.TEXT_SECONDARY, true);
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.clan_hint"),
                    x + 12, y + 48, ModernUi.TEXT_FADED, true);
        }
    }

    // ===== 行3：快速匹配队列 =====

    /**
     * 【作用】绘制"快速匹配队列"卡片：竞技/休闲两种模式并排展示——
     * 各模式列显示排队人数与玩家名单（超上限折叠）；两种模式同时可见，不再轮换。
     */
    private void drawQuickRow(DrawContext context, TextRenderer tr, List<Snapshot.ModeRow> quick,
                              int x, int y, int width, int height) {
        drawRowFrame(context, x, y, width, height, LangUtil.trs("cssf.gui.queue.title_quick"));
        int mid = x + width / 2;
        context.fill(mid, y + 26, mid + 1, y + height - 4, CELL_BORDER);

        drawQuickModeColumn(context, tr, quickModeData(quick, "竞技模式"), x + 12, mid - 24, y);
        drawQuickModeColumn(context, tr, quickModeData(quick, "休闲模式"), mid + 12, x + width - 12, y);
    }

    /** 快速匹配卡片单模式列：模式名（主题色）+ 人数 + 玩家名单（最多 2 行，超出自动滚动轮播）。 */
    private void drawQuickModeColumn(DrawContext context, TextRenderer tr,
                                     Snapshot.ModeRow mode, int colX, int colRight, int y) {
        context.drawText(tr, Text.literal(mode != null ? mode.mode : "—"), colX, y + 28, ModernUi.accent(), true);
        int count = mode != null ? mode.count : 0;
        context.drawText(tr, LangUtil.tr("cssf.gui.queue.queued_count", count), colX, y + 42, ModernUi.TEXT_PRIMARY, true);

        int lineY = y + 58;
        int lineMaxW = colRight - colX;
        if (mode == null || mode.players.isEmpty()) {
            context.drawText(tr, LangUtil.tr("cssf.gui.queue.no_players"), colX, lineY, ModernUi.TEXT_FADED, true);
            return;
        }
        // 名单超出 2 行时按时间滚动轮播（每 1.2 秒滚动一行，循环展示全部玩家）
        int n = mode.players.size();
        int shift = n > 2 ? (int) ((System.currentTimeMillis() / 1200) % n) : 0;
        for (int k = 0; k < 2 && k < n; k++) {
            String name = mode.players.get((shift + k) % n);
            context.drawText(tr, truncate(tr, name, lineMaxW), colX, lineY, ModernUi.TEXT_SECONDARY, true);
            lineY += 12;
        }
    }

    // ===== 行4+：地图状态行 =====

    /**
     * 【作用】绘制单张地图的状态卡片：左列地图名/ID/结算方式/模式标签，
     * 中列按状态（禁用/对局中/冷却/可用）渲染文案与排队人数、正在匹配的玩家名单，
     * 右列渐变地图图；行高按当前轮换模式的玩家数动态计算。
     */
    private void drawMapRow(DrawContext context, TextRenderer tr, Snapshot.MapRow map,
                            int x, int y, int width, int height, int mouseX, int mouseY) {
        drawRowFrame(context, x, y, width, height, null);

        MapConfig cfg = findMap(map.id);
        int cellA = 200;
        int imgW = Math.min(IMAGE_CELL_WIDTH, width - cellA - 20);
        int imgX = x + width - imgW; // 图片右缘贴齐行边框
        context.fill(x + cellA, y + 4, x + cellA + 1, y + height - 4, CELL_BORDER);

        // 左列：地图名 + ID + 结算方式；右下角标识当前展示的模式（每 3 秒竞技/休闲轮换）
        context.drawText(tr, Text.literal(cfg != null ? cfg.getDisplayName() : map.id),
                x + 12, y + 12, ModernUi.TEXT_PRIMARY, true);
        String idText = "ID:" + map.id;
        context.drawText(tr, Text.literal(idText), x + cellA - 10 - tr.getWidth(idText),
                y + 14, ModernUi.TEXT_SECONDARY, true);
        // 【作用】左列结算方式：爆破图按回合结算（winCondition 字段不适用），死亡竞赛图按击杀/计时
        String settleText = cfg == null ? "" : (cfg.isBombMap() ? LangUtil.trs("cssf.gui.queue.settle_bomb")
                : cfg.getWinCondition() == MapConfig.WinCondition.KILLS ? LangUtil.trs("cssf.gui.queue.settle_kills") : LangUtil.trs("cssf.gui.queue.settle_timer"));
        context.drawText(tr, Text.literal(settleText), x + 12, y + height - 22, ModernUi.accent(), true);
        String modeTag = "[" + currentModeTag() + "]";
        context.drawText(tr, Text.literal(modeTag), x + cellA - 10 - tr.getWidth(modeTag),
                y + height - 22, ModernUi.TEXT_SECONDARY, true);

        // 当前轮换到的模式数据
        Snapshot.ModeRow modeData = currentModeData(map);
        int count = modeData != null ? modeData.count : 0;
        List<String> players = modeData != null ? modeData.players : List.of();

        // 中列：状态文本
        int midX = x + cellA + 12;
        int midW = imgX - 12 - midX;
        switch (map.status) {
            case "DISABLED" -> {
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.map_disabled"), midX, y + height / 2 - 5, ModernUi.DANGER, true);
            }
            case "IN_MATCH" -> {
                // 【作用】对局进行中：有活跃对局信息卡片时渲染比分/人数 + 右侧"观战对局"按钮
                //        （叠于地图图片底部中央）；无卡片（对局刚结束等瞬态）回退纯状态文案
                if (map.match != null) {
                    context.drawText(tr, LangUtil.tr("cssf.gui.queue.match_in_progress"),
                            midX, y + height / 2 - 17, ModernUi.DANGER, true);
                    String scoreText = "§c" + map.match.score1 + " §f: §9" + map.match.score2;
                    context.drawText(tr, Text.literal(scoreText), midX, y + height / 2 - 3,
                            ModernUi.TEXT_PRIMARY, true);
                    context.drawText(tr, LangUtil.trs("cssf.gui.queue.match_counts",
                            map.match.players, map.match.observers), midX, y + height / 2 + 10,
                            ModernUi.TEXT_SECONDARY, true);
                    drawSpectateButton(context, tr, map.match, imgX, imgW, y, height, mouseX, mouseY);
                } else {
                    context.drawText(tr, LangUtil.tr("cssf.gui.queue.map_in_match"),
                            midX, y + height / 2 - 5, ModernUi.DANGER, true);
                }
            }
            case "COOLDOWN" -> {
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.map_cooldown"),
                        midX, y + height / 2 - 5, ModernUi.DANGER, true);
            }
            default -> {
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.map_available"), midX, y + 10, ModernUi.GREEN, true);
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.matching_label"), midX, y + 28, ModernUi.TEXT_SECONDARY, true);
                // 队伍开局时才分配，队列不显示蓝红人数，只显示该模式排队总人数
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.queued_count", count), midX + 60, y + 28, ModernUi.TEXT_PRIMARY, true);
                int lineY = y + 44;
                context.drawText(tr, LangUtil.tr("cssf.gui.queue.matching_players"), midX, lineY, ModernUi.TEXT_SECONDARY, true);
                lineY += 12;
                if (players.isEmpty()) {
                    context.drawText(tr, LangUtil.tr("cssf.gui.queue.none"), midX, lineY, ModernUi.TEXT_FADED, true);
                } else {
                    int shown = 0;
                    StringBuilder line = new StringBuilder();
                    for (String name : players) {
                        String piece = (line.length() == 0 ? "" : "  ") + name;
                        if (tr.getWidth(line.toString() + piece) > midW - 8 && line.length() > 0) {
                            context.drawText(tr, Text.literal(line.toString()), midX, lineY, ModernUi.TEXT_PRIMARY, true);
                            lineY += 12;
                            line.setLength(0);
                            shown++;
                            if (shown >= MAX_PLAYERS_LINES - 2) {
                                context.drawText(tr, LangUtil.tr("cssf.gui.queue.more_players", players.size()),
                                        midX, lineY, ModernUi.TEXT_FADED, true);
                                line.setLength(0);
                                break;
                            }
                        }
                        line.append(piece);
                    }
                    if (line.length() > 0) {
                        context.drawText(tr, Text.literal(line.toString()), midX, lineY, ModernUi.TEXT_PRIMARY, true);
                    }
                }
            }
        }

        // 右列：地图图片 + 渐变
        drawGradientImage(context, map.id, imgX, y + 6, imgW, height - 12);
    }

    // ===== 观战对局按钮 =====

    /**
     * 【作用】绘制"观战对局"按钮：叠于右列地图图片底部中央（卡片右侧），深色底 + 主题色边框，
     *         悬停高亮；点击后由宿主界面弹出确认对话框（openSpectateConfirm）。
     *         本帧按钮屏幕矩形与对局信息写入 spectateBtnRect/spectateBtnMatch（mouseClicked 命中判定用）。
     * 【被谁使用】drawMapRow 的 IN_MATCH 分支（每帧）。
     */
    private void drawSpectateButton(DrawContext context, TextRenderer tr, Snapshot.MatchInfo match,
                                    int imgX, int imgW, int rowY, int rowHeight, int mouseX, int mouseY) {
        int btnW = 76;
        int btnH = 18;
        int btnX = imgX + Math.max(0, (imgW - btnW) / 2);
        int btnY = rowY + rowHeight - btnH - 8;
        boolean hovered = mouseX >= btnX && mouseX <= btnX + btnW && mouseY >= btnY && mouseY <= btnY + btnH;
        // 按钮底衬：悬停加深 + 主题色描边，保证在地图图片上可读
        context.fill(btnX, btnY, btnX + btnW, btnY + btnH, hovered ? 0xF2144A8C : 0xB3121418);
        context.drawBorder(btnX, btnY, btnW, btnH, hovered ? 0xFFFFFFFF : ModernUi.accent());
        String label = LangUtil.trs("cssf.gui.queue.btn_spectate");
        context.drawText(tr, label, btnX + (btnW - tr.getWidth(Text.literal(label))) / 2,
                btnY + (btnH - 8) / 2, ModernUi.TEXT_PRIMARY, true);
        spectateBtnRect = new int[]{btnX, btnY, btnW, btnH};
        spectateBtnMatch = match;
    }

    /**
     * 【作用】队列页点击处理：命中"观战对局"按钮时弹出确认对话框（含对局基本信息）。
     * 【被谁使用】MatchMenuScreen#mouseClicked（selectedTab == TAB_QUEUE 时转发）。仅客户端。
     */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0 && spectateBtnRect != null && spectateBtnMatch != null) {
            int[] r = spectateBtnRect;
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                menu.openSpectateConfirm(spectateBtnMatch);
                return true;
            }
        }
        return false;
    }

    // ===== 公共绘制 =====

    /**
     * 【作用】绘制状态卡片公共底框：ModernUi 深色圆角卡片；title 非空时在卡片左上角
     * 以主题色绘制卡片标题（快速匹配/我的/战队卡片带标题，地图卡片沿用内部布局不带标题）。
     */
    private void drawRowFrame(DrawContext context, int x, int y, int width, int height, String title) {
        ModernUi.card(context, x, y, x + width, y + height, false);
        if (title != null) {
            context.drawText(menu.font(), Text.literal(title), x + 12, y + 8, ModernUi.accent(), true);
        }
    }

    /** 徽标框：黄色边框 + 徽标图（徽标字段统一解析：URL 徽标客户端下载 / base64 id 查分片缓存；未就绪/无徽标 = 深色实心块） */
    static void drawBadge(DrawContext context, int x, int y, int size) {
        context.fill(x, y, x + size, y + size, 0xFF111111);
        Base64ImageDecoder.CardTexture tex = null;
        var mine = cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache.getInstance().getMine();
        if (mine.inClan && mine.clan != null && mine.clan.badge != null && !mine.clan.badge.isEmpty()) {
            tex = cn.woshiikun_1145.mcmod.choco.cssf.client.util.UrlImageCache.resolveBadgeTexture(mine.clan.badge);
        }
        if (tex != null) {
            context.drawTexture(tex.id(), x, y, size, size, 0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
        }
        context.drawBorder(x, y, size, size, 0xFFFFD700);
    }

    /**
     * 【作用】头像框：深色底 + 白色细边框 + 头像图（按服务端下发的绑定 (avatarType, avatarId)
     *         经 FaceImageCache 异步获取——QQ 拼接直链 / B站先解析直链再下载；未加载/未设置时画占位
     *         ——有绑定画深色块保持布局，未绑定不画框）。
     * 【被谁使用】本类 drawOwnRow（徽标右侧）、ClanTabPanel（成员列表名字左侧）、
     *             ProfileTabPanel（履历页头像）、PersonalizeTabPanel（个性化页预览为独立实现）。
     */
    static void drawAvatar(DrawContext context, int x, int y, int size, String avatarType, String avatarId) {
        if (avatarType == null || avatarType.isEmpty() || avatarId == null || avatarId.isEmpty()) return;
        context.fill(x, y, x + size, y + size, 0xFF111111);
        Base64ImageDecoder.CardTexture tex = cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache.getTexture(avatarType, avatarId);
        if (tex != null) {
            context.drawTexture(tex.id(), x, y, size, size, 0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
        }
        context.drawBorder(x, y, size, size, 0x66FFFFFF);
    }

    /**
     * 【作用】地图图片：等比缩放居中铺满单元格（cover，保持长宽比，不拉伸变形，超出部分居中裁剪），
     * 再叠加从左到右的渐显遮罩——左端遮罩最重（图片隐入背景、与文字区自然过渡），右端完全露出。
     * 地图未配置背景图时不绘制任何色块（右侧留出卡片底色，不再显示黑色色块）。
     * 嵌套裁剪与页面裁剪范围求交（DrawContext 嵌套 scissor 不自动相交），防止滚动中的行把图片画到页面外。
     * 【被谁使用】本类 drawOwnRow / drawMapRow 右列。
     */
    private void drawGradientImage(DrawContext context, String mapId, int x, int y, int width, int height) {
        if (width <= 0 || height <= 0) return;
        Base64ImageDecoder.CardTexture tex = "quick".equals(mapId)
                ? MatchMenuScreen.getQuickCardTexture()
                : cn.woshiikun_1145.mcmod.choco.cssf.client.util.UrlImageCache.resolveBackgroundTexture(backgroundOf(mapId));
        // 未配置背景图：不绘制黑色占位块，直接留空（卡片底色即视觉留白）
        if (tex == null) return;
        int clipY1 = Math.max(y, pageTop);
        int clipY2 = Math.min(y + height, pageBottom);
        if (clipY2 <= clipY1) return; // 整行已滚出页面可视区
        context.enableScissor(x, clipY1, x + width, clipY2);
        context.fill(x, y, x + width, y + height, 0xFF0D0D15);
        {
            // cover 居中：等比缩放至铺满单元格，超出部分居中裁剪（与匹配页卡片背景同款算法）
            double scale = Math.max((double) width / tex.width(), (double) height / tex.height());
            int drawW = (int) Math.round(tex.width() * scale);
            int drawH = (int) Math.round(tex.height() * scale);
            int dx = x - (drawW - width) / 2;
            int dy = y - (drawH - height) / 2;
            context.drawTexture(tex.id(), dx, dy, drawW, drawH,
                    0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
        }
        // 渐变遮罩：alpha 左 0xCC（最重）→ 右 0（完全露出）；条宽向上取整保证右边缘全覆盖
        int stripW = (width + IMAGE_STRIP_COUNT - 1) / IMAGE_STRIP_COUNT;
        for (int i = 0; i < IMAGE_STRIP_COUNT; i++) {
            float ratio = (float) i / (IMAGE_STRIP_COUNT - 1); // 0 左 → 1 右
            int alpha = (int) (0xCC * (1 - ratio));
            int color = (alpha << 24) | 0x0D0D15;
            context.fill(x + i * stripW, y, Math.min(x + (i + 1) * stripW, x + width), y + height, color);
        }
        context.disableScissor();
    }

    /**
     * 【作用】按显示宽度截断文本并追加省略号（§ 格式码不占宽度、直接参与测量；
     * 截断落在 § 后时丢弃悬空的 § 字符，避免渲染出乱码）。
     * 【被谁使用】drawOwnRow / drawClanRow / drawQuickModeColumn 中长文案、ProfileTabPanel 排行玩家名。
     */
    static String truncate(TextRenderer tr, String s, int maxWidth) {
        if (maxWidth <= 0) return "";
        if (tr.getWidth(s) <= maxWidth) return s;
        String t = s;
        while (!t.isEmpty() && tr.getWidth(t + "…") > maxWidth) {
            t = t.substring(0, t.length() - 1);
        }
        if (t.endsWith("§")) {
            t = t.substring(0, t.length() - 1);
        }
        return t + "…";
    }

    // 【作用】按地图 ID 从 ConfigDataCache 查找背景图 Base64（无则返回空串）
    private static String backgroundOf(String mapId) {
        for (MapConfig cfg : ConfigDataCache.getInstance().getMaps()) {
            if (cfg.getId().equals(mapId)) {
                return cfg.getBackgroundBase64() != null ? cfg.getBackgroundBase64() : "";
            }
        }
        return "";
    }

    // 【作用】按地图 ID 从 ConfigDataCache 查地图配置（找不到返回 null，行内改用原始 ID 展示）
    private static MapConfig findMap(String mapId) {
        for (MapConfig cfg : ConfigDataCache.getInstance().getMaps()) {
            if (cfg.getId().equals(mapId)) return cfg;
        }
        return null;
    }

    // 【作用】空串/null 兜底（模式名缺失时显示为空）
    private static String orDefault(String s, String def) {
        return s == null || s.isEmpty() ? def : s;
    }
}
