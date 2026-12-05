package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.HistoryCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchHistoryEntry;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】主菜单"战绩"标签页面板：近 10 次对局的卡片列表（每卡左侧结果色条——
 *         胜利绿/失败红/平局灰，卡面展示结果、地图、模式、比分、个人击杀/死亡、
 *         K/D、时长与相对时间），点击卡片展开详情——队友/对手左右对称两列名单
 *         （CS2 记分板风格，向中线镜像：每行成员头像（仅已设置头像绑定的玩家显示，
 *         绑定取历史快照并回退本人/战队名册当前绑定）+ 名字 + 击杀/死亡/K·D，
 *         自己一行以主题色高亮）。
 *         空间不足整体滚动；无战绩/加载中均有空态提示。数据来源：HistoryCache。
 * 【被谁使用】仅 MatchMenuScreen 使用（drawContent 委托 draw、mouseScrolled 委托 scroll、
 *           mouseClicked 委托点击）；切到本页时 onShow 发送 REQUEST_HISTORY 请求战绩。
 */
@Environment(EnvType.CLIENT)
public class HistoryTabPanel {

    /** 收起状态卡片高度 */
    private static final int CARD_H = 46;
    /** 卡片间距 */
    private static final int CARD_GAP = 6;
    /** 详情区每个成员行高（含 10px 头像） */
    private static final int MEMBER_ROW_H = 14;
    /** 详情区成员头像边长 */
    private static final int AVATAR_SIZE = 10;
    /** 相对时间超过 30 天时回退的日期格式 */
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final MatchMenuScreen menu;

    /** 展开的卡片下标（-1 = 全部收起；同一时间至多展开一张） */
    private int expandedIndex = -1;
    /** 滚动偏移与内容总高（每帧 draw 回写 contentHeight 供 scroll 钳制） */
    private int scrollOffset = 0;
    private int contentHeight = 0;
    private int viewportH = 0;
    /** 本帧登记的卡片命中矩形（{index, x, y, w, h}） */
    private final List<int[]> cardRects = new ArrayList<>();

    // 【作用】构造面板并持有宿主 Screen（借用其 font 桥接方法）
    public HistoryTabPanel(MatchMenuScreen menu) {
        this.menu = menu;
    }

    /**
     * 【作用】切到战绩页时请求自己的近 10 次对局历史战绩（服务端立即回包）。
     * 【被谁使用】MatchMenuScreen#selectTab。
     */
    public void onShow() {
        try {
            ClientPlayNetworking.send(new cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads
                    .MatchActionPayload(
                    cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads
                            .MatchActionPayload.ActionType.REQUEST_HISTORY, "", 0, ""));
        } catch (Exception ignored) {
            // 未握手/未连接时发送失败：忽略，页面仍可展示本地缓存
        }
    }

    /**
     * 【作用】战绩页主渲染：标题行 + 战绩卡片列表（视口外跳过绘制，命中矩形仍登记）；
     *         加载中/无战绩时居中空态提示。
     * 【被谁使用】MatchMenuScreen#drawContent。
     */
    public void draw(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        cardRects.clear();
        viewportH = height;

        // 标题行
        context.drawText(tr, LangUtil.tr("cssf.gui.history.title"), x + 8, y + 4,
                ModernUi.TEXT_SECONDARY, true);

        List<MatchHistoryEntry> entries = HistoryCache.getInstance().get();
        if (entries == null) {
            context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.gui.history.loading"), x + width / 2, y + height / 2 - 4,
                    ModernUi.TEXT_SECONDARY);
            contentHeight = 0;
            return;
        }
        if (entries.isEmpty()) {
            context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.gui.history.empty"),
                    x + width / 2, y + height / 2 - 4, ModernUi.TEXT_SECONDARY);
            contentHeight = 0;
            return;
        }

        int innerX = x + 8;
        int innerW = width - 16;
        int rowY = y + 18 - scrollOffset;

        for (int i = 0; i < entries.size(); i++) {
            MatchHistoryEntry entry = entries.get(i);
            boolean expanded = i == expandedIndex;
            int cardH = expanded ? CARD_H + detailHeightOf(entry) : CARD_H;
            // 视口相交才绘制（完全滚出的卡片不画，点击矩形仍登记保证展开状态稳定）
            if (rowY + cardH >= y && rowY <= y + height) {
                drawCard(context, tr, entry, i, innerX, rowY, innerW, cardH, expanded, mouseX, mouseY);
            }
            cardRects.add(new int[]{i, innerX, rowY, innerW, cardH});
            rowY += cardH + CARD_GAP;
        }
        // 【修改】内容总高必须还原 scrollOffset（rowY 含 -scrollOffset 偏移）——否则滚动越多
        //        contentHeight 越小、钳制上限越低，形成负反馈：滚动只能停在 (内容高-视口)/2 处
        //        （此前队列页同款问题的根因）
        contentHeight = rowY - y - CARD_GAP + scrollOffset;
    }

    /** 绘制单张战绩卡片：结果色条 + 概要两行；展开时在下方追加队友/对手详情区。 */
    private void drawCard(DrawContext context, TextRenderer tr, MatchHistoryEntry entry, int index,
                          int cardX, int cardY, int cardW, int cardH, boolean expanded,
                          int mouseX, int mouseY) {
        boolean hovered = ModernUi.inRect(mouseX, mouseY, cardX, cardY, cardW, cardH);
        ModernUi.card(context, cardX, cardY, cardX + cardW, cardY + cardH, hovered);

        // 结果：0 平局 / 1 胜利 / -1 失败
        int result = resultOf(entry);
        int resultColor = result == 1 ? ModernUi.GREEN : result == -1 ? ModernUi.DANGER : ModernUi.TEXT_SECONDARY;
        String resultLabel = result == 1 ? LangUtil.trs("cssf.gui.history.result_win") : result == -1 ? LangUtil.trs("cssf.gui.history.result_lose") : LangUtil.trs("cssf.gui.history.result_draw");

        // 左侧结果色条
        context.fill(cardX + 5, cardY + 6, cardX + 8, cardY + cardH - 6, resultColor);

        // ===== 概要第一行：结果 + 地图 + 模式 + 比分 + 相对时间 =====
        int line1Y = cardY + 7;
        int cx = cardX + 14;
        context.drawText(tr, Text.literal(resultLabel), cx, line1Y, resultColor, true);
        cx += tr.getWidth(resultLabel) + 8;
        context.drawText(tr, Text.literal(entry.getMapName()), cx, line1Y, ModernUi.TEXT_PRIMARY, true);
        cx += tr.getWidth(entry.getMapName()) + 8;
        context.drawText(tr, Text.literal(modeLabel(entry)), cx, line1Y, ModernUi.TEXT_FADED, true);

        // 比分靠右（相对时间更靠右）
        String score = entry.getScore1() + " : " + entry.getScore2();
        int scoreX = cardX + cardW - 14 - tr.getWidth(score) - 8 - tr.getWidth(relativeTime(entry.getTimestamp()));
        context.drawText(tr, Text.literal(score), scoreX, line1Y, ModernUi.withAlpha(ModernUi.accent(), 1f), true);
        String time = relativeTime(entry.getTimestamp());
        context.drawText(tr, Text.literal(time), cardX + cardW - 14 - tr.getWidth(time), line1Y,
                ModernUi.TEXT_FADED, true);

        // ===== 概要第二行：击杀/死亡/K/D + 时长 =====
        int line2Y = cardY + 21;
        int deaths = Math.max(0, entry.getDeaths());
        String kd = deaths == 0 ? String.valueOf(entry.getKills())
                : String.format("%.2f", (double) entry.getKills() / deaths);
        context.drawText(tr, LangUtil.tr("cssf.gui.history.kills_deaths_kd", entry.getKills(), deaths, kd),
                cardX + 14, line2Y, ModernUi.TEXT_SECONDARY, true);
        String dur = LangUtil.trs("cssf.gui.history.duration", formatDuration(entry.getDurationSeconds()));
        context.drawText(tr, Text.literal(dur), cardX + cardW - 14 - tr.getWidth(dur), line2Y,
                ModernUi.TEXT_FADED, true);

        // 展开指示箭头（第二行右侧、时长左侧）
        String arrow = expanded ? "▾" : "▸";
        context.drawText(tr, Text.literal(arrow), cardX + cardW - 14 - tr.getWidth(dur) - 14 - tr.getWidth(arrow),
                line2Y, ModernUi.TEXT_FADED, true);

        // ===== 展开详情：队友 / 对手左右对称两列名单（CS2 记分板风格，向中线镜像） =====
        if (expanded) {
            int detailY = cardY + CARD_H + 2;
            int colW = (cardW - 36) / 2;
            drawMemberColumn(context, tr, entry, true, cardX + 14, detailY, colW);
            drawMemberColumn(context, tr, entry, false, cardX + 14 + colW + 12, detailY, colW);
        }
    }

    /**
     * 【作用】绘制详情区单列成员名单（左右对称设计，向两列中线镜像）：
     *         左列（队友）= 头像+名字靠列左缘、统计靠列右缘；右列（对手）镜像——
     *         统计靠列左缘、头像+名字靠列右缘。统计行 = 击杀/死亡/K·D；
     *         头像取成员的头像绑定（FaceImageCache 异步加载，未绑定/未就绪画名字首字占位）。
     * 【被谁使用】drawCard（展开详情时每列各调用一次）。
     * 参数：teammates true=队友列（左）/false=对手列（右）；colX/colY 列左上角；colW 列宽
     * 返回值：无
     */
    private void drawMemberColumn(DrawContext context, TextRenderer tr, MatchHistoryEntry entry,
                                  boolean teammates, int colX, int colY, int colW) {
        // 列标题（队友主题色 / 对手弱化红），左右两列向中线镜像对齐
        String title = LangUtil.trs(teammates ? "cssf.gui.history.col_teammates" : "cssf.gui.history.col_opponents");
        int titleX = teammates ? colX : colX + colW - tr.getWidth(title);
        context.drawText(tr, title, titleX, colY, teammates ? ModernUi.accent() : ModernUi.DANGER, true);

        int rowY = colY + 14;
        for (MatchHistoryEntry.Member m : entry.getPlayers()) {
            // 队伍归属过滤（非法队伍值按对手处理，防 NPE 之外还要防列越界）
            boolean sameTeam = m.getTeam() == entry.getMyTeam();
            if (sameTeam != teammates) continue;
            boolean self = isSelf(m.getUuid());

            // 统计行文本（击杀/死亡/K·D；死亡为 0 时 K/D 退化为击杀数）
            int deaths = Math.max(0, m.getDeaths());
            String kd = deaths == 0 ? String.valueOf(m.getKills())
                    : String.format("%.2f", (double) m.getKills() / deaths);
            String stats = LangUtil.trs("cssf.gui.history.member_stats", m.getKills(), deaths, kd);

            // 头像仅在成员有头像绑定时绘制（未设置头像的玩家不显示头像、不留空位）
            String[] binding = resolveBinding(m);
            boolean hasAvatar = binding != null;

            // 名字超宽截断（为头像与统计行预留固定宽度）
            String name = m.getName();
            int reserve = (hasAvatar ? AVATAR_SIZE + 4 : 0) + tr.getWidth(stats) + 8;
            int nameMax = colW - reserve;
            if (tr.getWidth(name) > nameMax) {
                name = tr.trimToWidth(name, Math.max(1, nameMax - 6)) + "…";
            }

            // 文本行：左列 = 头像/名字靠列左缘、统计靠列右缘；右列镜像 = 统计靠列左缘、头像/名字贴列右缘
            int avatarX = teammates ? colX : colX + colW - AVATAR_SIZE;
            if (hasAvatar) {
                drawMemberAvatar(context, tr, m, binding, avatarX, rowY + 1);
            }
            int nameX;
            int statsX;
            if (teammates) {
                nameX = colX + (hasAvatar ? AVATAR_SIZE + 4 : 0);
                statsX = colX + colW - tr.getWidth(stats);
            } else {
                statsX = colX;
                nameX = colX + colW - (hasAvatar ? AVATAR_SIZE + 4 : 0) - tr.getWidth(name);
            }
            int nameColor = self ? ModernUi.accent() : ModernUi.TEXT_PRIMARY;
            context.drawText(tr, Text.literal(name), nameX, rowY + 1, nameColor, true);
            context.drawText(tr, Text.literal(stats), statsX, rowY + 1,
                    self ? ModernUi.withAlpha(ModernUi.accent(), 0.85f) : ModernUi.TEXT_SECONDARY, true);
            rowY += MEMBER_ROW_H;
        }
    }

    /**
     * 【作用】成员头像绑定解析：历史条目自带的绑定快照优先；缺失时回退——
     *         ①本人取客户端持有的当前绑定（FaceImageCache.FaceCache），
     *         ②同名战队成员取战队名册的当前绑定（ClanCache）。
     *         均未命中返回 null（不绘制头像）。
     * 【被谁使用】drawMemberColumn（每个成员行一次）。
     * 参数：m 历史成员条目
     * 返回值：{avatarType, avatarId} 二元数组，或 null
     */
    private static String[] resolveBinding(MatchHistoryEntry.Member m) {
        if (!m.getAvatarType().isEmpty() && !m.getAvatarId().isEmpty()) {
            return new String[]{m.getAvatarType(), m.getAvatarId()};
        }
        // 本人：客户端始终持有自己的当前头像绑定（旧战绩条目缺头像字段时由此兜底）
        var player = MinecraftClient.getInstance().player;
        if (player != null && m.getUuid() != null && m.getUuid().equals(player.getUuid().toString())
                && !cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache.FaceCache.getOwnType().isEmpty()) {
            return new String[]{
                    cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache.FaceCache.getOwnType(),
                    cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache.FaceCache.getOwnId()};
        }
        // 同名战队成员（战队名册携带成员当前头像绑定；历史条目按名字对齐）
        ClanCache.ClanInfo clan = ClanCache.getInstance().getMine().clan;
        if (clan != null) {
            for (ClanCache.ClanInfo.MemberEntry me : clan.members) {
                if (me.name.equals(m.getName()) && !me.avatarType.isEmpty() && !me.avatarId.isEmpty()) {
                    return new String[]{me.avatarType, me.avatarId};
                }
            }
        }
        return null;
    }

    /** 绘制单个成员头像（10x10，队色描边）：纹理经 FaceImageCache 异步加载，未就绪先画名字首字占位。 */
    private void drawMemberAvatar(DrawContext context, TextRenderer tr, MatchHistoryEntry.Member m,
                                  String[] binding, int x, int y) {
        context.fill(x, y, x + AVATAR_SIZE, y + AVATAR_SIZE, 0xFF161616);
        var face = cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache
                .getTexture(binding[0], binding[1]);
        if (face != null) {
            context.drawTexture(face.id(), x, y, AVATAR_SIZE, AVATAR_SIZE,
                    0f, 0f, face.width(), face.height(), face.width(), face.height());
        } else {
            String initial = m.getName().isEmpty() ? "?" : m.getName().substring(0, 1);
            context.drawText(tr, Text.literal(initial), x + 3, y + 1, 0xFF6A6A6A, false);
        }
        // 描边按队伍着色（1 红 / 2 蓝），与 HUD 花名册同口径
        context.drawBorder(x, y, AVATAR_SIZE, AVATAR_SIZE,
                m.getTeam() == 1 ? 0xFFFF5555 : 0xFF5566FF);
    }

    // 详情区高度：列标题行 + 较大一列的成员行数（两队成员数可能不等）
    private int detailHeightOf(MatchHistoryEntry entry) {
        int mates = 0;
        int opps = 0;
        for (MatchHistoryEntry.Member m : entry.getPlayers()) {
            if (m.getTeam() == entry.getMyTeam()) mates++;
            else opps++;
        }
        int rows = Math.max(mates, opps);
        return 14 + rows * MEMBER_ROW_H + 6;
    }

    // 派生胜负结果：0 平局 / 1 本人队伍胜 / -1 本人队伍败
    private static int resultOf(MatchHistoryEntry entry) {
        if (entry.getWinnerTeam() == 0) return 0;
        return entry.getMyTeam() == entry.getWinnerTeam() ? 1 : -1;
    }

    // 模式标签：竞技/休闲 · 爆破/死亡竞赛
    private static String modeLabel(MatchHistoryEntry entry) {
        return ("competitive".equals(entry.getMode()) ? LangUtil.trs("cssf.gui.history.mode_competitive") : LangUtil.trs("cssf.gui.history.mode_casual"))
                + " · " + (entry.isBomb() ? LangUtil.trs("cssf.gui.history.mode_bomb") : LangUtil.trs("cssf.gui.history.mode_dm"));
    }

    // 相对时间：<1 分钟"刚刚"、<1 小时分钟、<1 天小时、<30 天天、否则回退日期
    private static String relativeTime(long timestamp) {
        long diff = System.currentTimeMillis() - timestamp;
        if (diff < 60_000L) return LangUtil.trs("cssf.gui.history.time_just_now");
        if (diff < 3_600_000L) return LangUtil.trs("cssf.gui.history.time_minutes_ago", diff / 60_000L);
        if (diff < 86_400_000L) return LangUtil.trs("cssf.gui.history.time_hours_ago", diff / 3_600_000L);
        if (diff < 30L * 86_400_000L) return LangUtil.trs("cssf.gui.history.time_days_ago", diff / 86_400_000L);
        return DATE_FMT.format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()));
    }

    // 对局时长格式化：秒 → "m:ss"（超过 1 小时 → "h:mm:ss"）
    private static String formatDuration(int seconds) {
        int h = seconds / 3600;
        int m = (seconds % 3600) / 60;
        int s = seconds % 60;
        return h > 0
                ? String.format("%d:%02d:%02d", h, m, s)
                : String.format("%d:%02d", m, s);
    }

    // 成员是否为本人（本地玩家 UUID 比对；未进世界时恒为 false）
    private static boolean isSelf(String uuid) {
        var player = MinecraftClient.getInstance().player;
        return player != null && uuid != null && uuid.equals(player.getUuid().toString());
    }

    /**
     * 【作用】滚动战绩列表（以内容总高为上限）。
     * 【被谁使用】MatchMenuScreen#mouseScrolled。
     */
    public void scroll(double verticalAmount) {
        scrollOffset = Math.max(0, scrollOffset - (int) (verticalAmount * 20));
        scrollOffset = Math.min(scrollOffset, Math.max(0, contentHeight - viewportH + 8));
    }

    /**
     * 【作用】战绩页点击处理：命中卡片时切换展开/收起（同一时间至多展开一张）。
     * @return true 表示点击已被本面板消费（宿主不再向下分发）
     * 【被谁使用】MatchMenuScreen#mouseClicked。
     */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != 0) return false;
        for (int[] r : cardRects) {
            if (mouseX >= r[1] && mouseX <= r[1] + r[3] && mouseY >= r[2] && mouseY <= r[2] + r[4]) {
                expandedIndex = expandedIndex == r[0] ? -1 : r[0];
                return true;
            }
        }
        return false;
    }
}
