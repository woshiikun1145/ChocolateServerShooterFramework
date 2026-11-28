package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.BadgeCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder.CardTexture;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.UrlImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache.ClanInfo;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache.ListData.ListRow;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClanCache.Mine;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.ClanPayloads.ClanActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.ClanPayloads.ClanActionPayload.ClanAction;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernTextField;
import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】主菜单"战队"标签页面板。
 * 【被谁使用】仅 MatchMenuScreen 使用（init/onShow/draw/mouseClicked/handleRowClick/scroll 等处调用）。
 * 未加入战队：左侧 1/3 展示选中战队详情（名称/缩写/徽标/队长/人数上限/加入按钮），
 * 右侧 2/3 为战队列表（随机 10 条，可搜索）+ 底部搜索栏与创建战队按钮（弹出创建对话框）。
 * 已加入战队：顶部战队信息，中部成员列表（可滚动，队长可踢人/转让），底部退出/解散按钮。
 * 文本框为 Screen 子控件（由 MatchMenuScreen.init 创建）；按钮为手动绘制 + 手动命中。
 */
@Environment(EnvType.CLIENT)
public class ClanTabPanel {

    // 按钮配色对齐 ModernUi 深色主题（卡片化面板底色见各 draw 方法）
    private static final int BTN = cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.BTN_BG;
    private static final int BTN_HOVER = cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.BTN_BG_HOVER;

    private final MatchMenuScreen menu;

    // 文本控件（自绘 ModernTextField，渲染由 MatchMenuScreen 浮层统一执行，非 Screen children）
    ModernTextField searchField;
    ModernTextField dlgNameField;
    ModernTextField dlgAbbrField;
    ModernTextField dlgBadgeField;
    ModernTextField dlgLimitField;

    private boolean createDialogOpen = false;
    /** false = 创建战队对话框，true = 编辑战队信息对话框（复用同一界面） */
    private boolean dialogEditMode = false;
    private String selectedClanName = null;
    private String dialogError = "";
    private int listScroll = 0;
    private int memberScroll = 0;
    private String searchQuery = "";

    /** 本帧绘制的按钮（id, arg, 区域），供鼠标命中 */
    private final List<Btn> buttons = new ArrayList<>();
    private record Btn(String id, String arg, int x, int y, int w, int h) {}

    // 【作用】构造面板并持有宿主 Screen（借用其 font/addTextField/removeTextField 等桥接方法）
    public ClanTabPanel(MatchMenuScreen menu) {
        this.menu = menu;
    }

    // ==================== 初始化 ====================

    /** 由 MatchMenuScreen.init() 调用（窗口尺寸变化时会重建）；先置空旧控件 */
    public void initWidgets() {
        if (searchField != null) disposeWidgets();
        searchField = makeField(LangUtil.trs("cssf.gui.clan.search_hint"));
        searchField.setMaxLength(128);
        dlgNameField = makeField(LangUtil.trs("cssf.gui.clan.dlg_name_hint"));
        dlgNameField.setMaxLength(128);
        dlgAbbrField = makeField(LangUtil.trs("cssf.gui.clan.dlg_abbr_hint"));
        dlgAbbrField.setMaxLength(10);
        dlgBadgeField = makeField(LangUtil.trs("cssf.gui.clan.dlg_badge_hint"));
        // 徽标输入框不设长度上限，可粘贴 base64 或 URL；
        // base64 解码后超 48KiB 时在提交前就地拦截（URL 不限大小），不发分片包
        dlgBadgeField.setMaxLength(Integer.MAX_VALUE);
        dlgLimitField = makeField(LangUtil.trs("cssf.gui.clan.dlg_limit_hint"));
        dlgLimitField.setMaxLength(6);
    }

    // 【作用】创建自绘文本输入框（可见性/几何由绘制流程每帧指定，渲染经宿主浮层统一执行）
    private ModernTextField makeField(String hint) {
        ModernTextField field = new ModernTextField(hint);
        field.setVisible(false);
        return field;
    }

    /** 界面退出时置空全部自绘输入框并清理焦点/对话框状态 */
    public void disposeWidgets() {
        ModernTextField.clearFocus();
        searchField = null;
        dlgNameField = null;
        dlgAbbrField = null;
        dlgBadgeField = null;
        dlgLimitField = null;
        createDialogOpen = false;
        dialogEditMode = false;
        dialogError = "";
    }

    /** 切到本页时请求我的战队 + 随机列表 */
    public void onShow() {
        send(ClanAction.REQUEST_MINE, "", "", "", 0);
        send(ClanAction.REQUEST_LIST, "", "", "", 0);
    }

    /** 界面退出时清理创建对话框状态（防"框框"残留），由 MatchMenuScreen.removed() 调用 */
    public void resetDialogState() {
        createDialogOpen = false;
        dialogEditMode = false;
        dialogError = "";
        if (dlgNameField != null) dlgNameField.setText("");
        if (dlgAbbrField != null) dlgAbbrField.setText("");
        if (dlgBadgeField != null) dlgBadgeField.setText("");
        if (dlgLimitField != null) dlgLimitField.setText("");
        if (searchField != null) searchField.setText("");
        searchQuery = "";
        ModernTextField.clearFocus();
    }

    /** 创建/编辑对话框是否打开（供 MatchMenuScreen 拦截 ESC：先关对话框再考虑关菜单） */
    public boolean isCreateDialogOpen() {
        return createDialogOpen;
    }

    /** 关闭对话框并丢弃输入（ESC / 取消共用） */
    public void closeDialog() {
        createDialogOpen = false;
        dialogEditMode = false;
        dialogError = "";
        if (dlgNameField != null) dlgNameField.setText("");
        if (dlgAbbrField != null) dlgAbbrField.setText("");
        if (dlgBadgeField != null) dlgBadgeField.setText("");
        if (dlgLimitField != null) dlgLimitField.setText("");
        ModernTextField.clearFocus();
    }

    /** 战队操作发送；徽标超过单包 30000 字符时自动分片上传（服务端集齐后执行动作） */
    private void send(ClanAction action, String t1, String t2, String badge, int number) {
        String b = badge == null ? "" : badge;
        if (b.length() <= ClanActionPayload.MAX_PART_CHARS) {
            ClientPlayNetworking.send(ClanActionPayload.single(action, t1, t2, b, number));
            return;
        }
        int total = (b.length() + ClanActionPayload.MAX_PART_CHARS - 1) / ClanActionPayload.MAX_PART_CHARS;
        for (int i = 0; i < total; i++) {
            int from = i * ClanActionPayload.MAX_PART_CHARS;
            int to = Math.min(from + ClanActionPayload.MAX_PART_CHARS, b.length());
            ClientPlayNetworking.send(new ClanActionPayload(action, t1, t2, b.substring(from, to), number, i, total));
        }
    }

    // ==================== 绘制 ====================

    /**
     * 【作用】战队页主渲染分发：创建/编辑对话框打开时独占绘制对话框，
     * 否则按"已加入战队 / 未加入战队"分别委托 drawInClan / drawBrowse；
     * 每帧先清空按钮命中表再重填。
     * 【被谁使用】MatchMenuScreen#drawContent（selectedTab == 3 时委托）
     */
    public void draw(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        // 控件已被摘除（界面退出流程）时跳过绘制，等待 initWidgets 重建
        if (searchField == null) return;
        buttons.clear();
        Mine mine = ClanCache.getInstance().getMine();

        if (createDialogOpen) {
            hideAllFields();
            drawCreateDialog(context, x, y, width, height, mouseX, mouseY);
            return;
        }

        if (mine.inClan && mine.clan != null) {
            hideAllFields();
            drawInClan(context, x, y, width, height, mouseX, mouseY, mine);
        } else {
            // 浏览视图：隐藏创建/编辑对话框的输入框（对话框关闭后仍置隐藏，避免残留悬浮空框）
            hideAllFields();
            drawBrowse(context, x, y, width, height, mouseX, mouseY);
        }
    }

    // 【作用】隐藏全部输入框（切视图/关对话框时置隐藏，防残留悬浮空框；搜索栏每帧由 drawBrowse 重显）
    private void hideAllFields() {
        if (searchField != null) searchField.setVisible(false);
        if (dlgNameField != null) dlgNameField.setVisible(false);
        if (dlgAbbrField != null) dlgAbbrField.setVisible(false);
        if (dlgBadgeField != null) dlgBadgeField.setVisible(false);
        if (dlgLimitField != null) dlgLimitField.setVisible(false);
    }

    // ---------- 未加入战队：详情(1/3) + 列表/搜索(2/3) ----------

    /**
     * 【作用】未加入战队的浏览视图：左侧 1/3 选中战队详情（徽标/信息/加入按钮），
     * 右侧 2/3 战队表格（滚动 + 选中高亮），底部搜索栏与"创建战队"按钮。
     */
    private void drawBrowse(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        int detailW = width / 3;

        // ===== 左侧详情面板 =====
        cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.card(context, x, y, x + detailW - 6, y + height, false);
        ClanInfo detail = resolveSelectedClan();
        int dx = x + 12;
        int dy = y + 12;
        if (detail == null) {
            context.drawText(tr, LangUtil.trs("cssf.gui.clan.click_detail_hint"), dx, y + height / 2 - 4, 0xAAAAAA, true);
        } else {
            // 徽标 64×64
            drawBadgeLarge(context, dx, dy, 64, detail.badge);
            dy += 72;
            context.drawText(tr, "§6" + detail.name, dx, dy, 0xFFFFFF, true); dy += 14;
            context.drawText(tr, LangUtil.trs("cssf.gui.clan.abbr_line", detail.abbr), dx, dy, 0xFFFFFF, true); dy += 14;
            context.drawText(tr, LangUtil.trs("cssf.gui.clan.leader_line", detail.leaderName), dx, dy, 0xFFFFFF, true); dy += 14;
            context.drawText(tr, detail.limit > 0
                            ? LangUtil.trs("cssf.gui.clan.members_limited", detail.memberCount, detail.limit)
                            : LangUtil.trs("cssf.gui.clan.members_unlimited", detail.memberCount),
                    dx, dy, 0xFFFFFF, true);
            dy += 20;
            boolean full = detail.limit > 0 && detail.memberCount >= detail.limit;
            addBtn(context, tr, buttons, "join:" + detail.name, full ? LangUtil.trs("cssf.gui.clan.btn_join_full") : LangUtil.trs("cssf.gui.clan.btn_join"),
                    dx, y + height - 34, detailW - 30, 20, mouseX, mouseY, full);
        }

        // ===== 右侧列表（表格） =====
        int lx = x + detailW + 6;
        int lw = width - detailW - 6;
        int listH = height - 30;
        cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.card(context, lx, y, lx + lw, y + listH, false);

        int rowH = 26;
        int headerH = 20;
        // 表头
        context.fill(lx + 1, y + 1, lx + lw - 1, y + headerH, 0xFF232323);
        int cx1 = lx + 10;
        int cx2 = lx + (int) (lw * 0.42);
        int cx3 = lx + (int) (lw * 0.60);
        int cx4 = lx + (int) (lw * 0.82);
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.header_name"), cx1, y + 6, 0xAAAAAA, true);
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.header_abbr"), cx2, y + 6, 0xAAAAAA, true);
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.header_leader"), cx3, y + 6, 0xAAAAAA, true);
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.header_count"), cx4, y + 6, 0xAAAAAA, true);

        List<ListRow> rows = ClanCache.getInstance().getList().clans;
        int maxVisible = Math.max(0, (listH - headerH - 4) / rowH);
        int start = Math.min(listScroll, Math.max(0, rows.size() - maxVisible));
        context.enableScissor(lx + 1, y + headerH + 1, lx + lw - 1, y + listH - 1);
        for (int i = start; i < rows.size() && i < start + maxVisible + 1; i++) {
            ListRow row = rows.get(i);
            int ry = y + headerH + 2 + (i - start) * rowH;
            if (ry + rowH > y + listH - 1) break;
            boolean sel = row.name.equals(selectedClanName);
            if (sel) context.fill(lx + 1, ry, lx + lw - 1, ry + rowH, 0x33FFD700);
            else if (mouseX >= lx && mouseX <= lx + lw && mouseY >= ry && mouseY < ry + rowH) {
                context.fill(lx + 1, ry, lx + lw - 1, ry + rowH, 0x22FFFFFF);
            }
            context.drawText(tr, "§f" + row.name, cx1, ry + 7, 0xFFFFFF, true);
            context.drawText(tr, "§e" + row.abbr, cx2, ry + 7, 0xFFFFFF, true);
            context.drawText(tr, "§7" + row.leaderName, cx3, ry + 7, 0xFFFFFF, true);
            context.drawText(tr, "§f" + row.memberCount + (row.limit > 0 ? "§7/" + row.limit : ""), cx4, ry + 7, 0xFFFFFF, true);
        }
        context.disableScissor();
        if (rows.isEmpty()) {
            // 搜索态与无战队态区分提示
            String emptyText = (searchQuery == null || searchQuery.isBlank())
                    ? LangUtil.trs("cssf.gui.clan.empty_list")
                    : LangUtil.trs("cssf.gui.clan.empty_search");
            context.drawText(tr, emptyText, lx + 12, y + headerH + 10, 0xAAAAAA, true);
        }

        // ===== 底部：搜索栏 + 创建战队 =====
        int by = y + height - 24;
        searchField.setBounds(lx + 4, by + 2, lw - 150, 16);
        searchField.setVisible(true);
        addBtn(context, tr, buttons, "search", LangUtil.trs("cssf.gui.clan.btn_search"), lx + lw - 140, by, 64, 20, mouseX, mouseY, false);
        addBtn(context, tr, buttons, "create", LangUtil.trs("cssf.gui.clan.btn_create"), lx + lw - 70, by, 66, 20, mouseX, mouseY, false);
    }

    /** 详情优先取 DETAIL 缓存，否则回退列表行数据 */
    private ClanInfo resolveSelectedClan() {
        ClanInfo detail = ClanCache.getInstance().getSelectedDetail();
        if (detail != null && detail.name.equals(selectedClanName)) return detail;
        for (ListRow row : ClanCache.getInstance().getList().clans) {
            if (row.name.equals(selectedClanName)) {
                ClanInfo info = new ClanInfo();
                info.name = row.name;
                info.abbr = row.abbr;
                info.leaderName = row.leaderName;
                info.memberCount = row.memberCount;
                info.limit = row.limit;
                info.badge = "";
                return info;
            }
        }
        return null;
    }

    // ---------- 已加入战队 ----------

    /**
     * 【作用】已加入战队视图：顶部战队信息（徽标/名称/队长/人数，队长显示标注），
     * 中部可滚动成员列表（在线状态/匹配状态，队长行尾有踢出/转让按钮），
     * 底部退出/解散/编辑信息按钮。
     */
    private void drawInClan(DrawContext context, int x, int y, int width, int height,
                            int mouseX, int mouseY, Mine mine) {
        TextRenderer tr = menu.font();
        ClanInfo clan = mine.clan;
        boolean isLeader = isMeLeader(clan);

        // ===== 顶部：名称/缩写/徽标 =====
        int topH = 56;
        cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.card(context, x, y, x + width, y + topH, false);
        drawBadgeLarge(context, x + 10, y + 10, 36, clan.badge);
        context.drawText(tr, "§6" + clan.name + " §7[§e" + clan.abbr + "§7]", x + 58, y + 12, 0xFFFFFF, true);
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.leader_line", clan.leaderName) + "  "
                + (clan.limit > 0
                ? LangUtil.trs("cssf.gui.clan.members_limited", clan.memberCount, clan.limit)
                : LangUtil.trs("cssf.gui.clan.members_unlimited", clan.memberCount)), x + 58, y + 30, 0xAAAAAA, true);
        if (isLeader) {
            context.drawText(tr, LangUtil.trs("cssf.gui.clan.tag_leader"), x + width - 60, y + 12, 0x55FF55, true);
        }

        // ===== 中部：成员列表（可滚动） =====
        int listY = y + topH + 8;
        int listH = height - topH - 8 - 34;
        cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi.card(context, x, listY, x + width, listY + listH, false);
        int rowH = 24;
        int maxVisible = Math.max(0, (listH - 4) / rowH);
        int start = Math.min(memberScroll, Math.max(0, clan.members.size() - maxVisible));
        context.enableScissor(x + 1, listY + 1, x + width - 1, listY + listH - 1);
        for (int i = start; i < clan.members.size() && i < start + maxVisible + 1; i++) {
            ClanInfo.MemberEntry m = clan.members.get(i);
            int ry = listY + 2 + (i - start) * rowH;
            if (ry + rowH > listY + listH - 1) break;
            // [队长] 标注（名字左侧）
            int nameX = x + 10;
            if (m.isLeader) {
                context.drawText(tr, LangUtil.trs("cssf.gui.clan.tag_leader"), x + 10, ry + 7, 0x55FF55, true);
                nameX = x + 10 + 46;
            }
            // 成员头像（个性化绑定，名字左侧 16px；未设置的成员不占位保持原布局）
            if (m.avatarType != null && !m.avatarType.isEmpty()) {
                QueueTabPanel.drawAvatar(context, nameX, ry + 4, 16, m.avatarType, m.avatarId);
                nameX += 20;
            }
            // 名字颜色：在线绿色 / 离线灰色
            context.drawText(tr, (m.online ? "§a" : "§7") + m.name, nameX, ry + 7, 0xFFFFFF, true);
            // 匹配状态：离线（灰色）/ 空闲（绿色）/ 正在匹配（主题色 "正在匹配：地图-模式"）
            boolean matching = m.online && m.matchState != null && !m.matchState.isEmpty();
            String stateText;
            if (!m.online) {
                stateText = LangUtil.trs("cssf.gui.clan.state_offline");
            } else if (matching) {
                stateText = LangUtil.trs("cssf.gui.clan.state_matching", m.matchState);
            } else {
                stateText = LangUtil.trs("cssf.gui.clan.state_idle");
            }
            // 右对齐锚定右缘（长文案向左延伸，不超出面板右边界）；
            // 队长视图右侧有踢出/转让按钮（占 x+width-122 起），状态文字右缘再左移让位
            int stateRight = isLeader ? x + width - 150 : x + width - 10;
            int stateX = Math.max(nameX + 20, stateRight - tr.getWidth(stateText));
            context.drawText(tr, stateText, stateX, ry + 7,
                    matching ? cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.getThemeColorArgb() : 0xFFFFFF, true);
            if (isLeader && !m.isLeader) {
                int bw = 52;
                int bx = x + width - bw * 2 - 18;
                addBtn(context, tr, buttons, "kick:" + m.name, LangUtil.trs("cssf.gui.clan.btn_kick"), bx, ry + 3, bw, 17, mouseX, mouseY, false);
                addBtn(context, tr, buttons, "transfer:" + m.name, LangUtil.trs("cssf.gui.clan.btn_transfer"), bx + bw + 8, ry + 3, bw, 17, mouseX, mouseY, false);
            }
        }
        context.disableScissor();
        if (clan.members.isEmpty()) {
            context.drawText(tr, LangUtil.trs("cssf.gui.clan.empty_members"), x + 12, listY + 10, 0xAAAAAA, true);
        }

        // ===== 底部：退出 / 解散（队长）/ 编辑信息（队长） =====
        int by = y + height - 28;
        addBtn(context, tr, buttons, "leave", LangUtil.trs("cssf.gui.clan.btn_leave"), x, by, 100, 22, mouseX, mouseY, false);
        if (isLeader) {
            addBtn(context, tr, buttons, "disband", LangUtil.trs("cssf.gui.clan.btn_disband"), x + 108, by, 100, 22, mouseX, mouseY, false);
            addBtn(context, tr, buttons, "edit", LangUtil.trs("cssf.gui.clan.btn_edit"), x + 216, by, 120, 22, mouseX, mouseY, false);
        }
    }

    // 【作用】判断当前玩家是否为本战队队长（决定踢出/转让/解散/编辑按钮的可见性）
    private boolean isMeLeader(ClanInfo clan) {
        String me = menu.getPlayerName();
        for (ClanInfo.MemberEntry m : clan.members) {
            if (m.isLeader && m.name.equals(me)) return true;
        }
        return false;
    }

    // ---------- 创建战队对话框 ----------

    /**
     * 【作用】绘制创建/编辑战队共用的居中对话框：全屏遮罩 + 四组"标签+输入框"
     * （名称/缩写/徽标/成员上限），错误提示行，创建(保存)/取消按钮；并保证焦点落在名称框。
     */
    private void drawCreateDialog(DrawContext context, int x, int y, int width, int height,
                                  int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        // 遮罩
        context.fill(x, y, x + width, y + height, 0xC8000000);
        // 对话框宽度自适应：窄内容区按剩余空间压缩（输入框等宽铺满随之收窄），不再溢出左右边缘
        int dw = Math.min(300, width - 20), dh = 200;
        int dx = x + (width - dw) / 2;
        int dy = y + (height - dh) / 2;
        context.fill(dx, dy, dx + dw, dy + dh, 0xFF212121);
        // 对话框边框与标题跟随主题色（个性化页设置，与弹窗样式统一）
        int accent = cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig.getThemeColorArgb();
        context.drawBorder(dx, dy, dw, dh, accent);
        context.drawCenteredTextWithShadow(tr, dialogEditMode ? LangUtil.trs("cssf.gui.clan.dlg_title_edit") : LangUtil.trs("cssf.gui.clan.dlg_title_create"),
                dx + dw / 2, dy + 8, accent);

        int lx = dx + 12;
        int ly = dy + 24;
        // 标签独占一行、输入框另起一行等宽铺满：旧版输入框从 lx+80 起与标签同行，
        // 而标签普遍宽于 80px，输入框背景会盖住标签尾部（"徽标Base64"标签被遮掉大半）
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.dlg_label_name"), lx, ly, 0xAAAAAA, true);
        placeField(dlgNameField, lx, ly + 11, dw - 24); ly += 30;
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.dlg_label_abbr"), lx, ly, 0xAAAAAA, true);
        placeField(dlgAbbrField, lx, ly + 11, dw - 24); ly += 30;
        // 徽标支持 Base64（解码后 ≤48KiB）或图片 URL（不限大小），均可留空
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.dlg_label_badge"), lx, ly, 0xAAAAAA, true);
        placeField(dlgBadgeField, lx, ly + 11, dw - 24); ly += 30;
        context.drawText(tr, LangUtil.trs("cssf.gui.clan.dlg_label_limit"), lx, ly, 0xAAAAAA, true);
        placeField(dlgLimitField, lx, ly + 11, dw - 24); ly += 30;
        if (!dialogError.isEmpty()) {
            context.drawText(tr, "§c" + dialogError, lx, ly, 0xFFFF55, true);
            ly += 14;
        }
        addBtn(context, tr, buttons, "dlgConfirm", dialogEditMode ? LangUtil.trs("cssf.gui.clan.dlg_btn_save") : LangUtil.trs("cssf.gui.clan.dlg_btn_create"),
                dx + dw / 2 - 104, dy + dh - 30, 100, 20, mouseX, mouseY, false);
        addBtn(context, tr, buttons, "dlgCancel", LangUtil.trs("cssf.gui.clan.dlg_btn_cancel"), dx + dw / 2 + 4, dy + dh - 30, 100, 20, mouseX, mouseY, false);

        // 对话框打开时置焦名称框（无焦点或焦点不在本对话框输入框时）
        ModernTextField focusedField = ModernTextField.getFocused();
        if (focusedField == null || !isDialogField(focusedField)) {
            dlgNameField.setFocused(true);
        }
    }

    // 【作用】判断给定输入框是否为本面板的任一文本框（对话框置焦判断）
    private boolean isDialogField(ModernTextField f) {
        return f == dlgNameField || f == dlgAbbrField || f == dlgBadgeField || f == dlgLimitField
                || f == searchField;
    }

    // 【作用】在对话框布局中定位一个自绘输入框（渲染由宿主浮层统一执行）
    private void placeField(ModernTextField field, int x, int y, int w) {
        field.setBounds(x, y, w, 16);
        field.setVisible(true);
    }

    /** 大徽标（详情/战队页顶部）：徽标字段统一解析（URL 徽标客户端下载 / base64 id 查分片缓存），未就绪或无徽标 = 黑色实心正方形 */
    private void drawBadgeLarge(DrawContext context, int x, int y, int size, String badgeValue) {
        context.fill(x, y, x + size, y + size, 0xFF111111);
        CardTexture tex = UrlImageCache.resolveBadgeTexture(badgeValue);
        if (tex != null) {
            context.drawTexture(tex.id(), x, y, size, size, 0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
        }
        context.drawBorder(x, y, size, size, 0xFFFFD700);
    }

    // ==================== 交互 ====================

    /**
     * 【作用】绘制一个手动按钮：底色/边框/居中文案（禁用置灰），hover 高亮；
     * 非禁用时登记到 buttons 命中表，供 mouseClicked 分发。
     */
    private void addBtn(DrawContext context, TextRenderer tr, List<Btn> list, String id, String label,
                        int x, int y, int w, int h, int mouseX, int mouseY, boolean disabled) {
        boolean hover = !disabled && mouseX >= x && mouseX <= x + w && mouseY >= y && mouseY <= y + h;
        context.fill(x, y, x + w, y + h, disabled ? 0xFF262626 : hover ? BTN_HOVER : BTN);
        context.drawBorder(x, y, w, h, disabled ? 0xFF333333 : 0xFF666666);
        context.drawCenteredTextWithShadow(tr, label, x + w / 2, y + (h - 8) / 2, disabled ? 0x777777 : 0xFFFFFF);
        if (!disabled) list.add(new Btn(id, "", x, y, w, h));
    }

    /**
     * 【作用】战队页鼠标点击：自绘输入框（搜索/对话框字段）优先命中 → 按钮命中表分发。
     * 【被谁使用】MatchMenuScreen#mouseClicked（selectedTab == 3 时优先调用）
     */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != 0) return false;
        for (ModernTextField f : fields()) {
            if (f.mouseClicked(mouseX, mouseY, button)) return true;
        }
        for (Btn b : buttons) {
            if (mouseX >= b.x && mouseX <= b.x + b.w && mouseY >= b.y && mouseY <= b.y + b.h) {
                handleAction(b.id);
                return true;
            }
        }
        // 列表行点击（选中战队）
        return false;
    }

    /** 本面板全部自绘输入框（非 null 项；字段路由/浮层渲染共用）。 */
    private List<ModernTextField> fields() {
        List<ModernTextField> list = new ArrayList<>();
        if (searchField != null) list.add(searchField);
        if (dlgNameField != null) list.add(dlgNameField);
        if (dlgAbbrField != null) list.add(dlgAbbrField);
        if (dlgBadgeField != null) list.add(dlgBadgeField);
        if (dlgLimitField != null) list.add(dlgLimitField);
        return list;
    }

    /** 键盘路由：持有焦点的输入框优先处理，消费返回 true。 */
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        for (ModernTextField f : fields()) {
            if (f.isFocused()) return f.keyPressed(keyCode, scanCode, modifiers);
        }
        return false;
    }

    /** 输入字符路由（含中文 IME 上屏）：持有焦点的输入框优先处理。 */
    public boolean charTyped(char chr, int modifiers) {
        for (ModernTextField f : fields()) {
            if (f.isFocused()) return f.charTyped(chr, modifiers);
        }
        return false;
    }

    /** 自绘输入框浮层渲染：由 MatchMenuScreen 在批处理内容全量提交后调用。 */
    public void renderFields(DrawContext context, TextRenderer tr, int mouseX, int mouseY) {
        for (ModernTextField f : fields()) {
            f.render(context, tr, mouseX, mouseY);
        }
    }

    /**
     * 【作用】按钮动作路由：搜索/创建/编辑/对话框确认与取消/加入/退出/解散/踢出/转让，
     * 统一经 send() 发 ClanActionPayload 到服务端；提交前做数字与徽标就地校验。
     */
    private void handleAction(String id) {
        if (id.equals("search")) {
            searchQuery = searchField.getText();
            send(ClanAction.REQUEST_LIST, searchQuery, "", "", 0);
        } else if (id.equals("create")) {
            createDialogOpen = true;
            dialogEditMode = false;
            dialogError = "";
            dlgNameField.setText("");
            dlgAbbrField.setText("");
            dlgBadgeField.setText("");
            dlgLimitField.setText("0");
            dlgNameField.setFocused(true);
        } else if (id.equals("edit")) {
            // 编辑战队信息：预填当前值（仅队长可见此按钮）
            Mine mineNow = ClanCache.getInstance().getMine();
            if (mineNow.inClan && mineNow.clan != null) {
                createDialogOpen = true;
                dialogEditMode = true;
                dialogError = "";
                dlgNameField.setText(mineNow.clan.name);
                dlgAbbrField.setText(mineNow.clan.abbr);
                // 徽标字段：URL 徽标直接预填 URL；base64 徽标取完整数据（分片未到齐时留空让玩家重贴）
                String curBadge = ClanManager.isBadgeUrl(mineNow.clan.badge)
                        ? mineNow.clan.badge : BadgeCache.get(mineNow.clan.badge);
                dlgBadgeField.setText(curBadge == null ? "" : curBadge);
                dlgLimitField.setText(String.valueOf(mineNow.clan.limit));
                dlgNameField.setFocused(true);
            }
        } else if (id.equals("dlgCancel")) {
            // 取消 = 丢弃输入：清空对话框全部输入框，避免残留到下次打开
            createDialogOpen = false;
            dialogEditMode = false;
            dialogError = "";
            dlgNameField.setText("");
            dlgAbbrField.setText("");
            dlgBadgeField.setText("");
            dlgLimitField.setText("");
            ModernTextField.clearFocus();
        } else if (id.equals("dlgConfirm")) {
            String name = dlgNameField.getText().trim();
            String abbr = dlgAbbrField.getText().trim();
            String badge = dlgBadgeField.getText().trim();
            int limit;
            try {
                limit = Integer.parseInt(dlgLimitField.getText().trim());
            } catch (NumberFormatException e) {
                dialogError = LangUtil.trs("cssf.gui.clan.error_limit_number");
                return;
            }
            if (name.isEmpty()) { dialogError = LangUtil.trs("cssf.gui.clan.error_name_empty"); return; }
            if (abbr.isEmpty()) { dialogError = LangUtil.trs("cssf.gui.clan.error_abbr_empty"); return; }
            // 徽标校验与服务端同规则（base64 解码后 ≤48KiB；URL 不限大小）：
            // 提交前就地拦截而不是发分片包等服务端拒收（届时对话框已关闭，无法就地修正）
            String badgeError = ClanManager.validateBadge(badge);
            if (badgeError != null) {
                dialogError = badgeError.replaceFirst("^§c", "");
                return;
            }
            send(dialogEditMode ? ClanAction.EDIT : ClanAction.CREATE, name, abbr, badge, limit);
            createDialogOpen = false;
            dialogEditMode = false;
            ModernTextField.clearFocus();
        } else if (id.startsWith("join:")) {
            send(ClanAction.JOIN, id.substring(5), "", "", 0);
        } else if (id.equals("leave")) {
            send(ClanAction.LEAVE, "", "", "", 0);
        } else if (id.equals("disband")) {
            send(ClanAction.DISBAND, "", "", "", 0);
        } else if (id.startsWith("kick:")) {
            send(ClanAction.KICK, id.substring(5), "", "", 0);
        } else if (id.startsWith("transfer:")) {
            send(ClanAction.TRANSFER, id.substring(9), "", "", 0);
        }
    }

    /**
     * 【作用】战队列表行点击命中检测：浏览视图下按行高反推行号，选中该战队并请求详情。
     * 【被谁使用】MatchMenuScreen#mouseClicked（selectedTab == 3 且按钮未命中时调用）
     */
    public boolean handleRowClick(double mouseX, double mouseY, int x, int y, int width, int height) {
        Mine mine = ClanCache.getInstance().getMine();
        if (mine.inClan || createDialogOpen) return false;
        int detailW = width / 3;
        int lx = x + detailW + 6;
        int lw = width - detailW - 6;
        int listH = height - 30;
        if (mouseX < lx || mouseX > lx + lw || mouseY < y + 20 || mouseY > y + listH - 26) return false;
        int rowH = 26;
        int idx = listScroll + (int) ((mouseY - y - 22) / rowH);
        List<ListRow> rows = ClanCache.getInstance().getList().clans;
        if (idx < 0 || idx >= rows.size()) return false;
        selectedClanName = rows.get(idx).name;
        send(ClanAction.REQUEST_DETAIL, selectedClanName, "", "", 0);
        return true;
    }

    /**
     * 【作用】滚动战队页：已加入战队时滚成员列表，否则滚战队列表。
     * 【被谁使用】MatchMenuScreen#mouseScrolled（selectedTab == 3 时转发）
     */
    public void scroll(double verticalAmount) {
        Mine mine = ClanCache.getInstance().getMine();
        if (mine.inClan) {
            memberScroll = Math.max(0, memberScroll - (int) (verticalAmount * 20));
        } else {
            listScroll = Math.max(0, listScroll - (int) (verticalAmount * 20));
        }
    }
}
