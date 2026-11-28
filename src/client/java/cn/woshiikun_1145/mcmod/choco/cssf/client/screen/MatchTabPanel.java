package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.QueueStatusCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder.CardTexture;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.ToastManager;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.UrlImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernTextField;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【作用】主菜单"匹配"标签页面板：清晰的四区布局——
 *         顶部：一级模式导航（休闲模式/竞技模式）+ 二级地图类型筛选（全部/爆破模式/死斗模式）；
 *         左侧：辅助区（地图预设组合管理 + 单选时的地图信息 + 取消匹配）；
 *         中央：地图卡片网格（多选，快速匹配为独立卡片）；
 *         右下角：主行动点（大号绿色"开始"按钮）。
 *         地图多选：点卡片切换选中态；预设 = 玩家把当前选中集合保存为组合（客户端配置持久化），
 *         应用预设恢复选中集合，未保存过预设时默认全选。
 *         开始 = 以选中集合加入匹配队列（服务端任一候选地图满足人数即开局）。
 * 【被谁使用】仅 MatchMenuScreen 使用（draw/mouseClicked/mouseScrolled/onShow/initWidgets/disposeWidgets）。
 */
@Environment(EnvType.CLIENT)
public class MatchTabPanel {

    /** 左侧辅助区宽度（预设 + 地图信息） */
    private static final int SIDEBAR_W = 176;
    /** 地图卡片尺寸与间距 */
    private static final int CARD_W = 148;
    private static final int CARD_H = 92;
    private static final int CARD_GAP = 10;
    /** 卡片网格纵向滚动步长 */
    private static final int SCROLL_STEP = 24;

    /** 快速匹配卡片本地标识（客户端识别，不作为地图 ID 外发） */
    private static final String QUICK_CARD_ID = "quick";

    // 筛选值
    private static final String FILTER_ALL = "all";
    private static final String FILTER_BOMB = "bomb";
    private static final String FILTER_DM = "dm";

    private final MatchMenuScreen menu;

    /** 一级模式：CASUAL / COMPETITIVE（JOIN_QUEUE 第 4 字段外发） */
    private String selectedMode = "CASUAL";
    /** 二级地图类型筛选 */
    private String filter = FILTER_ALL;

    /** 选中地图 ID 集合（保序）；快速匹配为独立开关（选中时清空地图集合） */
    private final Set<String> selectedMaps = new LinkedHashSet<>();
    private boolean quickSelected = false;

    /** 地图卡片数据（refreshMaps 重建；含快速匹配首卡） */
    private final List<MapCardData> mapCards = new ArrayList<>();
    /** 卡片网格纵向滚动偏移 */
    private int scrollOffset = 0;

    /** 预设命名输入框（保存当前选中集合用） */
    ModernTextField presetNameField;

    /** 本帧绘制的按钮命中表 */
    private final List<Btn> buttons = new ArrayList<>();
    private record Btn(String id, float x, float y, float w, float h) {}
    /** 本帧绘制的卡片命中表（id + 区域） */
    private final List<Btn> cardRects = new ArrayList<>();

    /** 布局缓存（draw 回写，供命中检测使用） */
    private float gridX, gridY;
    private int gridW, gridH;
    private int cardsPerRow = 1;
    private int totalGridHeight = 0;
    private float sidebarX, sidebarY;
    private int sidebarW, sidebarH;
    private float startBtnX, startBtnY, startBtnW, startBtnH;

    public MatchTabPanel(MatchMenuScreen menu) {
        this.menu = menu;
        refreshMaps();
    }

    /** 由 MatchMenuScreen.refreshMaps 回调（服务端配置同步完成），重载地图卡片列表。 */
    public void refreshMaps() {
        mapCards.clear();
        mapCards.add(new MapCardData(QUICK_CARD_ID, LangUtil.trs("cssf.gui.matchtab.quick_card_name"), LangUtil.trs("cssf.gui.matchtab.quick_card_desc"), "", 0));
        List<MapConfig> maps = ConfigDataCache.getInstance().getMaps();
        if (maps != null) {
            for (MapConfig config : maps) {
                if (!config.isEnabled()) continue;
                String type = config.isBombMap() ? LangUtil.trs("cssf.gui.matchtab.type_bomb")
                        : (config.getWinCondition() == MapConfig.WinCondition.KILLS ? LangUtil.trs("cssf.gui.matchtab.type_kills") : LangUtil.trs("cssf.gui.matchtab.type_time"));
                mapCards.add(new MapCardData(config.getId(), config.getDisplayName(), type,
                        config.getBackgroundBase64() != null ? config.getBackgroundBase64() : "",
                        config.getTotalMinPlayers()));
            }
        }
        // 过滤已不存在的选中项（配置热更新后地图被移除）
        selectedMaps.removeIf(id -> findMap(id) == null);
    }

    /** 切到匹配页时调用（滚动复位由导航切入时保持现状；无网络动作）。 */
    public void onShow() {
        // 预设为空且无任何选中 → 默认全选（首次使用引导）
        if (selectedMaps.isEmpty() && !quickSelected && ClientConfig.getMapPresets().isEmpty()) {
            for (MapCardData card : mapCards) {
                if (!QUICK_CARD_ID.equals(card.id)) selectedMaps.add(card.id);
            }
        }
    }

    // ==================== 控件 ====================

    /** 由 MatchMenuScreen.init() 调用（窗口尺寸变化时重建）。 */
    public void initWidgets() {
        if (presetNameField != null) disposeWidgets();
        presetNameField = new ModernTextField(LangUtil.trs("cssf.gui.matchtab.preset_name_hint"));
        presetNameField.setMaxLength(24);
        presetNameField.setVisible(false);
    }

    /** 离开匹配页时清空输入框内容（切换标签页后不残留旧输入）。 */
    public void clearInputs() {
        if (presetNameField != null) {
            presetNameField.setText("");
            presetNameField.setVisible(false);
        }
        ModernTextField.clearFocus();
    }

    /** 界面退出时置空自绘输入框。 */
    public void disposeWidgets() {
        ModernTextField.clearFocus();
        presetNameField = null;
    }

    // ==================== 绘制 ====================

    /**
     * 匹配页主渲染：顶部双级导航 → 左侧辅助区（预设/地图信息/取消匹配）→
     * 中央地图卡片网格（多选）→ 右下角大绿色开始按钮。
     */
    public void draw(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        buttons.clear();
        cardRects.clear();
        // 自绘输入框每帧先置隐藏，再由侧边栏绘制流程按布局重新置显（防切页后残留）
        if (presetNameField != null) presetNameField.setVisible(false);

        boolean inQueue = QueueStatusCache.getInstance().get().own.inQueue;

        // ===== 顶部：一级模式导航（左） + 二级类型筛选（右） =====
        drawTopTabs(context, tr, x, y, width, mouseX, mouseY);

        // ===== 主区域（导航行下方） =====
        int bodyY = y + 34;
        int bodyH = height - 34;

        // ===== 左侧辅助区 =====
        sidebarX = x;
        sidebarY = bodyY;
        sidebarW = SIDEBAR_W;
        sidebarH = bodyH;

        // ===== 中央卡片网格区 =====
        gridX = x + SIDEBAR_W + 12;
        gridY = bodyY;
        gridW = width - SIDEBAR_W - 12 - 16;

        // ===== 右下角主行动按钮几何（先于网格计算：网格可视区需为其预留底部空间） =====
        // 方角紧凑按钮：140~180 宽 × 30 高（缩小后的尺寸）
        startBtnW = Math.max(140, Math.min(180, gridW * 0.4f));
        startBtnH = 30;
        startBtnX = gridX + gridW - startBtnW;
        startBtnY = gridY + bodyH - startBtnH;
        // 网格可视区底部预留"按钮高 + 间距"：任何界面尺寸下按钮都不再覆盖最后一行卡片
        //（此前按钮直接画在网格之上，大尺寸下会压住末行卡片且滚轮永远无法把该行滚到按钮上方）
        gridH = Math.max(CARD_H + CARD_GAP, (int) (bodyH - startBtnH - 10));

        drawSidebar(context, tr, sidebarX, sidebarY, sidebarW, sidebarH, mouseX, mouseY);
        drawGrid(context, tr, gridX, gridY, gridW, gridH, mouseX, mouseY);

        boolean actionHover = ModernUi.inRect(mouseX, mouseY, startBtnX, startBtnY, startBtnW, startBtnH);
        if (inQueue) {
            // 已在队列：按钮替换为取消匹配（效果与 /cssf queue leave 相同，不新增独立按钮）
            context.fill((int) startBtnX, (int) startBtnY, (int) (startBtnX + startBtnW), (int) (startBtnY + startBtnH),
                    actionHover ? ModernUi.DANGER_HOVER : ModernUi.DANGER);
            context.drawCenteredTextWithShadow(tr, LangUtil.tr("cssf.gui.matchtab.cancel_match"),
                    (int) (startBtnX + startBtnW / 2), (int) (startBtnY + (startBtnH - 8) / 2), ModernUi.TEXT_PRIMARY);
            buttons.add(new Btn("cancel", startBtnX, startBtnY, startBtnW, startBtnH));
        } else {
            boolean canStart = quickSelected || !selectedMaps.isEmpty();
            context.fill((int) startBtnX, (int) startBtnY, (int) (startBtnX + startBtnW), (int) (startBtnY + startBtnH),
                    canStart ? (actionHover ? ModernUi.GREEN_HOVER : ModernUi.GREEN) : ModernUi.GREEN_DISABLED);
            context.drawCenteredTextWithShadow(tr, LangUtil.tr("cssf.gui.matchtab.start_match"),
                    (int) (startBtnX + startBtnW / 2), (int) (startBtnY + (startBtnH - 8) / 2),
                    canStart ? 0xFF0D2416 : ModernUi.TEXT_FADED);
            if (canStart) {
                buttons.add(new Btn("start", startBtnX, startBtnY, startBtnW, startBtnH));
            }
        }
    }

    /** 顶部双级导航：一级模式（休闲/竞技）居左，二级类型筛选（全部/爆破/死斗）居右。
     *  两组各自带滑动主题色下划线动画（与主导航同款 14.0 系数插值）。 */
    private void drawTopTabs(DrawContext context, TextRenderer tr, int x, int y, int width, int mouseX, int mouseY) {
        // 一级：模式
        float modeCenterX = 0f;
        float modeLabelW = 0f;
        float modeX = x;
        for (String[] mode : new String[][]{{"CASUAL", LangUtil.trs("cssf.gui.matchtab.mode_casual")}, {"COMPETITIVE", LangUtil.trs("cssf.gui.matchtab.mode_competitive")}}) {
            int w = tr.getWidth(mode[1]) + 24;
            boolean selected = selectedMode.equals(mode[0]);
            boolean hovered = ModernUi.inRect(mouseX, mouseY, modeX, y, w, 22);
            ModernUi.navTab(context, tr, modeX + w / 2f, y + 4, mode[1], selected, hovered, 1f, false);
            if (selected) {
                modeCenterX = modeX + w / 2f;
                modeLabelW = tr.getWidth(mode[1]) + 8;
            }
            if (hovered || selected) {
                buttons.add(new Btn("mode:" + mode[0], modeX, y, w, 22));
            }
            modeX += w + 14;
        }
        drawSlidingUnderline(modeCenterX, modeLabelW, y + 16, modeUnderline);

        // 二级：地图类型筛选（右对齐）
        float filterCenterX = 0f;
        float filterLabelW = 0f;
        float filterX = x + width;
        String[][] filters = {
                {FILTER_ALL, LangUtil.trs("cssf.gui.matchtab.filter_all")}, {FILTER_BOMB, LangUtil.trs("cssf.gui.matchtab.filter_bomb")}, {FILTER_DM, LangUtil.trs("cssf.gui.matchtab.filter_dm")}
        };
        for (int i = filters.length - 1; i >= 0; i--) {
            int w = tr.getWidth(filters[i][1]) + 24;
            filterX -= w;
            boolean selected = filter.equals(filters[i][0]);
            boolean hovered = ModernUi.inRect(mouseX, mouseY, filterX, y, w, 22);
            ModernUi.navTab(context, tr, filterX + w / 2f, y + 4, filters[i][1], selected, hovered, 1f, false);
            if (selected) {
                filterCenterX = filterX + w / 2f;
                filterLabelW = tr.getWidth(filters[i][1]) + 8;
            }
            if (hovered || selected) {
                buttons.add(new Btn("filter:" + filters[i][0], filterX, y, w, 22));
            }
            filterX -= 10;
        }
        drawSlidingUnderline(filterCenterX, filterLabelW, y + 16, filterUnderline);
    }

    /** 模式导航下划线滑动动画状态。 */
    private final UnderlineAnim modeUnderline = new UnderlineAnim();
    /** 类型筛选导航下划线滑动动画状态。 */
    private final UnderlineAnim filterUnderline = new UnderlineAnim();

    /** 导航下划线滑动动画状态（中心 X / 宽度向选中项平滑过渡）。 */
    private static final class UnderlineAnim {
        float x;
        float w;
        long lastMs;
    }

    /*
    此方法更新并绘制一组导航的滑动主题色下划线（与主导航同款 14.0 系数插值，首次绘制直接落位）
    调用方：MatchTabPanel#drawTopTabs
    参数：selectedCenterX 选中项中心 X；selectedLabelW 选中项文字宽；y 下划线顶部 Y；anim 该组动画状态
    返回值：无
    */
    private void drawSlidingUnderline(float selectedCenterX, float selectedLabelW, float y, UnderlineAnim anim) {
        long now = System.currentTimeMillis();
        float factor = anim.lastMs == 0 ? 1f
                : (float) Math.min(1.0, (now - anim.lastMs) / 1000.0 * 14.0);
        anim.lastMs = now;
        anim.x += (selectedCenterX - anim.x) * factor;
        anim.w += (selectedLabelW - anim.w) * factor;
        if (anim.w > 1f) {
            CssfUi.drawRoundedRect(anim.x - anim.w / 2f, y, anim.x + anim.w / 2f, y + 2, 1f,
                    ModernUi.accent(), 0, 0f);
        }
    }

    /** 左侧辅助区：预设组合管理 + 地图信息（单选时）。 */
    private void drawSidebar(DrawContext context, TextRenderer tr,
                             float x, float y, int w, int h, int mouseX, int mouseY) {
        ModernUi.card(context, x, y, x + w, y + h, false);
        float innerX = x + 10;
        float innerW = w - 20;
        float cy = y + 10;

        // ===== 预设 =====
        context.drawText(tr, LangUtil.tr("cssf.gui.matchtab.preset_title"), (int) innerX, (int) cy, ModernUi.accent(), true);
        cy += 16;

        Map<String, List<String>> presets = ClientConfig.getMapPresets();
        if (presets.isEmpty()) {
            context.drawText(tr, LangUtil.tr("cssf.gui.matchtab.preset_hint_1"), (int) innerX, (int) cy, ModernUi.TEXT_SECONDARY, true);
            cy += 11;
            context.drawText(tr, LangUtil.tr("cssf.gui.matchtab.preset_hint_2"), (int) innerX, (int) cy, ModernUi.TEXT_SECONDARY, true);
            cy += 16;
        } else {
            for (Map.Entry<String, List<String>> e : presets.entrySet()) {
                if (cy > y + h - 60) break;
                boolean hover = ModernUi.inRect(mouseX, mouseY, innerX, cy, innerW, 16);
                if (hover) {
                    CssfUi.drawRoundedRect(innerX, cy - 1, innerX + innerW, cy + 15, 3, ModernUi.CARD_BG_HOVER, 0, 0f);
                }
                String label = LangUtil.trs("cssf.gui.matchtab.preset_entry", e.getKey(), e.getValue().size());
                context.drawText(tr, Text.literal(label), (int) innerX + 2, (int) cy,
                        ModernUi.withAlpha(ModernUi.TEXT_PRIMARY, 1f), true);
                // 删除（右端 ✕）
                float delX = innerX + innerW - 12;
                boolean delHover = ModernUi.inRect(mouseX, mouseY, delX, cy, 12, 16);
                context.drawText(tr, Text.literal("✕"), (int) delX, (int) cy,
                        delHover ? ModernUi.DANGER_HOVER : ModernUi.TEXT_FADED, true);
                buttons.add(new Btn("presetDel:" + e.getKey(), delX, cy, 12, 16));
                buttons.add(new Btn("presetApply:" + e.getKey(), innerX, cy, innerW - 14, 16));
                cy += 18;
            }
            cy += 2;
        }

        // 保存预设：名称输入框 + 保存按钮
        if (presetNameField != null && !selectedMaps.isEmpty()) {
            if (cy + 20 < y + h) {
                presetNameField.setBounds((int) innerX, (int) cy, (int) (innerW - 46), 16);
                presetNameField.setVisible(true);
                ModernUi.button(context, tr, innerX + innerW - 42, cy - 1, 42, 18, LangUtil.trs("cssf.gui.matchtab.btn_save"),
                        ModernUi.inRect(mouseX, mouseY, innerX + innerW - 42, cy - 1, 42, 18), false);
                buttons.add(new Btn("presetSave", innerX + innerW - 42, cy - 1, 42, 18));
                cy += 22;
            } else {
                presetNameField.setVisible(false);
            }
        } else if (presetNameField != null) {
            presetNameField.setVisible(false);
        }

        cy += 4;

        // ===== 地图信息（仅单选一张真实地图时） =====
        if (selectedMaps.size() == 1 && !quickSelected) {
            MapConfig cfg = findMap(selectedMaps.iterator().next());
            if (cfg != null) {
                CssfUi.drawRoundedRect(innerX, cy, innerX + innerW, cy + 92, 5, 0xFF1E2022, ModernUi.CARD_BORDER, 1f);
                float iy = cy + 8;
                context.drawText(tr, LangUtil.tr("cssf.gui.matchtab.map_info"), (int) (innerX + 8), (int) iy, ModernUi.accent(), true);
                iy += 15;
                iy = drawInfoLine(context, tr, LangUtil.trs("cssf.gui.matchtab.info_name"), cfg.getDisplayName(), innerX + 8, innerW - 16, iy);
                iy = drawInfoLine(context, tr, LangUtil.trs("cssf.gui.matchtab.info_type"), cfg.isBombMap() ? LangUtil.trs("cssf.gui.matchtab.type_bomb") : LangUtil.trs("cssf.gui.matchtab.type_dm"), innerX + 8, innerW - 16, iy);
                iy = drawInfoLine(context, tr, "ID", cfg.getId(), innerX + 8, innerW - 16, iy);
                drawInfoLine(context, tr, LangUtil.trs("cssf.gui.matchtab.info_min_players"), LangUtil.trs("cssf.gui.matchtab.info_min_players_value", cfg.getTotalMinPlayers()), innerX + 8, innerW - 16, iy);
                cy += 102;
            }
        }
    }

    /** 信息行（键值对：左标签右对齐 + 值亮白），返回下一行 Y。 */
    private float drawInfoLine(DrawContext context, TextRenderer tr, String key, String value,
                               float x, float w, float y) {
        int valueW = tr.getWidth(value);
        context.drawText(tr, Text.literal(key), (int) x, (int) y, ModernUi.TEXT_SECONDARY, true);
        context.drawText(tr, Text.literal(value),
                (int) (x + w - valueW), (int) y, ModernUi.TEXT_PRIMARY, true);
        return y + 14;
    }

    /** 中央地图卡片网格（多选，超出可视区滚动）。 */
    private void drawGrid(DrawContext context, TextRenderer tr,
                          float x, float y, int w, int h, int mouseX, int mouseY) {
        List<MapCardData> visible = filteredCards();
        if (visible.isEmpty()) {
            String hint = ConfigDataCache.getInstance().isLoaded() ? LangUtil.trs("cssf.gui.matchtab.no_matching_maps") : LangUtil.trs("cssf.gui.matchtab.syncing");
            context.drawText(tr, Text.literal(hint), (int) (x + 12), (int) (y + 12), ModernUi.TEXT_SECONDARY, true);
            return;
        }

        cardsPerRow = Math.max(1, (int) ((w - 8) / (CARD_W + CARD_GAP)));
        int cardW = Math.min(CARD_W, (int) ((w - 8 - (cardsPerRow - 1) * CARD_GAP) / (float) cardsPerRow));
        int rows = (visible.size() + cardsPerRow - 1) / cardsPerRow;
        totalGridHeight = rows * (CARD_H + CARD_GAP);
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, totalGridHeight - h)));

        context.enableScissor((int) x, (int) y, (int) (x + w), (int) (y + h));
        for (int i = 0; i < visible.size(); i++) {
            int row = i / cardsPerRow;
            int col = i % cardsPerRow;
            float cardX = x + col * (cardW + CARD_GAP);
            float cardY = y - scrollOffset + row * (CARD_H + CARD_GAP);
            if (cardY > y + h || cardY + CARD_H < y) continue;
            drawCard(context, tr, visible.get(i), cardX, cardY, cardW, mouseX, mouseY);
        }
        context.disableScissor();
    }

    /**
     * 单张地图卡片：背景图（cover）+ 深色遮罩 + 名称/类型（中央）+ ID/最低人数（底部）+ 选中态。
     */
    private void drawCard(DrawContext context, TextRenderer tr, MapCardData card,
                          float x, float y, int w, int mouseX, int mouseY) {
        boolean selected = QUICK_CARD_ID.equals(card.id) ? quickSelected : selectedMaps.contains(card.id);
        boolean hovered = ModernUi.inRect(mouseX, mouseY, x, y, w, CARD_H);

        // 卡片背景图（等比裁剪铺满 cover；无图时深色兜底）
        CardTexture tex = QUICK_CARD_ID.equals(card.id)
                ? MatchMenuScreen.getQuickCardTexture()
                : UrlImageCache.resolveBackgroundTexture(card.backgroundBase64);
        if (tex != null) {
            double scale = Math.max((double) w / tex.width(), (double) CARD_H / tex.height());
            int drawW = (int) Math.round(tex.width() * scale);
            int drawH = (int) Math.round(tex.height() * scale);
            int dx = (int) (x - (drawW - w) / 2);
            int dy = (int) (y - (drawH - CARD_H) / 2);
            context.enableScissor((int) x, (int) y, (int) (x + w), (int) (y + CARD_H));
            context.drawTexture(tex.id(), dx, dy, drawW, drawH,
                    0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
            context.disableScissor();
            // 压暗遮罩（背景图上文字可读）
            CssfUi.drawRoundedRect(x, y, x + w, y + CARD_H, 5, 0x9E14161A, 0, 0f);
        } else {
            CssfUi.drawRoundedRect(x, y, x + w, y + CARD_H, 5, 0xFF1A2A3A, 0, 0f);
        }

        // 边框：选中 = 主题色粗边；悬停 = 白色细边；默认 = 弱边
        int border = selected ? ModernUi.accent() : hovered ? 0x66FFFFFF : ModernUi.CARD_BORDER;
        CssfUi.drawRoundedRect(x, y, x + w, y + CARD_H, 5, 0, border, selected ? 2f : 1f);

        // 中央：名称 + 类型
        context.drawCenteredTextWithShadow(tr, Text.literal(card.displayName),
                (int) (x + w / 2f), (int) (y + CARD_H / 2f - 16),
                selected ? ModernUi.accent() : ModernUi.TEXT_PRIMARY);
        context.drawCenteredTextWithShadow(tr, Text.literal(card.mapType),
                (int) (x + w / 2f), (int) (y + CARD_H / 2f + 2), ModernUi.TEXT_SECONDARY);

        // 底部：ID（左）+ 最低人数（右）
        context.drawText(tr, Text.literal(card.id), (int) x + 5, (int) (y + CARD_H - 12), ModernUi.TEXT_FADED, true);
        String minText = card.minPlayers > 0 ? LangUtil.trs("cssf.gui.matchtab.min_players", card.minPlayers) : "";
        if (!minText.isEmpty()) {
            context.drawText(tr, Text.literal(minText), (int) (x + w - 5 - tr.getWidth(minText)),
                    (int) (y + CARD_H - 12), ModernUi.TEXT_FADED, true);
        }

        // 选中角标（右上角复选框：主题色边框 + 主题色 ✓，与界面强调色统一）
        if (selected) {
            int bx = (int) (x + w - 18);
            int by = (int) (y + 6);
            CssfUi.drawRoundedRect(bx, by, bx + 14, by + 14, 3,
                    ModernUi.withAlpha(ModernUi.PANEL_BG, 0xB4), ModernUi.accent(), 1f);
            context.drawCenteredTextWithShadow(tr, Text.literal("✔"), bx + 7, by + 3, ModernUi.accent());
        }

        cardRects.add(new Btn(card.id, x, y, w, CARD_H));
    }

    // ==================== 交互 ====================

    /** 筛选后的卡片列表（二级类型筛选）。 */
    private List<MapCardData> filteredCards() {
        List<MapCardData> result = new ArrayList<>();
        for (MapCardData card : mapCards) {
            if (QUICK_CARD_ID.equals(card.id)) {
                result.add(card);
                continue;
            }
            if (FILTER_BOMB.equals(filter) && !card.mapType.equals(LangUtil.trs("cssf.gui.matchtab.type_bomb"))) continue;
            if (FILTER_DM.equals(filter) && card.mapType.equals(LangUtil.trs("cssf.gui.matchtab.type_bomb"))) continue;
            result.add(card);
        }
        return result;
    }

    /** 按地图 ID 查配置（找不到返回 null）。 */
    private static MapConfig findMap(String mapId) {
        for (MapConfig cfg : ConfigDataCache.getInstance().getMaps()) {
            if (cfg.getId().equals(mapId)) return cfg;
        }
        return null;
    }

    /** 匹配页滚轮：滚动卡片网格。 */
    public void scroll(double verticalAmount) {
        scrollOffset = (int) Math.max(0, Math.min(
                scrollOffset - verticalAmount * SCROLL_STEP,
                Math.max(0, totalGridHeight - gridH)));
    }

    /** 匹配页点击命中：自绘输入框 → 按钮命中表 → 卡片多选。 */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != 0) return false;
        if (presetNameField != null && presetNameField.mouseClicked(mouseX, mouseY, button)) return true;
        for (Btn b : buttons) {
            if (ModernUi.inRect(mouseX, mouseY, b.x, b.y, b.w, b.h)) {
                handleAction(b.id);
                return true;
            }
        }
        for (Btn c : cardRects) {
            if (ModernUi.inRect(mouseX, mouseY, c.x, c.y, c.w, c.h)) {
                toggleCard(c.id);
                return true;
            }
        }
        return false;
    }

    /** 键盘路由：持有焦点的预设名称输入框优先处理，消费返回 true。 */
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        return presetNameField != null && presetNameField.keyPressed(keyCode, scanCode, modifiers);
    }

    /** 输入字符路由（含中文 IME 上屏）：持有焦点的预设名称输入框优先处理。 */
    public boolean charTyped(char chr, int modifiers) {
        return presetNameField != null && presetNameField.charTyped(chr, modifiers);
    }

    /** 自绘输入框浮层渲染：由 MatchMenuScreen 在批处理内容全量提交后调用。 */
    public void renderFields(DrawContext context, TextRenderer tr, int mouseX, int mouseY) {
        if (presetNameField != null) presetNameField.render(context, tr, mouseX, mouseY);
    }

    /** 卡片点击：多选切换（快速匹配为互斥开关）。 */
    private void toggleCard(String id) {
        if (QUICK_CARD_ID.equals(id)) {
            quickSelected = !quickSelected;
            if (quickSelected) {
                selectedMaps.clear();
            }
            return;
        }
        if (!selectedMaps.add(id)) {
            selectedMaps.remove(id);
        }
        if (!selectedMaps.isEmpty()) {
            quickSelected = false;
        }
    }

    /** 按钮动作：模式/筛选切换、预设保存/应用/删除、取消匹配、开始匹配。 */
    private void handleAction(String id) {
        if (id.startsWith("mode:")) {
            selectedMode = id.substring(5);
        } else if (id.startsWith("filter:")) {
            filter = id.substring(7);
            scrollOffset = 0;
        } else if (id.startsWith("presetApply:")) {
            List<String> ids = ClientConfig.getMapPresets().get(id.substring(12));
            if (ids != null) {
                selectedMaps.clear();
                selectedMaps.addAll(ids);
                quickSelected = false;
                ToastManager.show(LangUtil.trs("cssf.gui.matchtab.toast_preset_applied", id.substring(12)));
            }
        } else if (id.startsWith("presetDel:")) {
            String name = id.substring(10);
            ClientConfig.deleteMapPreset(name);
            ToastManager.show(LangUtil.trs("cssf.gui.matchtab.toast_preset_deleted", name));
        } else if (id.equals("presetSave")) {
            String name = presetNameField != null ? presetNameField.getText().trim() : "";
            if (name.isEmpty()) {
                ToastManager.show(LangUtil.trs("cssf.gui.matchtab.toast_preset_name_empty"));
                return;
            }
            ClientConfig.saveMapPreset(name, new ArrayList<>(selectedMaps));
            presetNameField.setText("");
            ToastManager.show(LangUtil.trs("cssf.gui.matchtab.toast_preset_saved", name, selectedMaps.size()));
        } else if (id.equals("cancel")) {
            // 取消匹配：与 /cssf queue leave 同一服务端入口
            ClientPlayNetworking.send(new MatchActionPayload(
                    MatchActionPayload.ActionType.LEAVE_QUEUE, "", 0, ""));
        } else if (id.equals("start")) {
            startMatch();
        }
    }

    /**
     * 开始匹配：快速匹配走 JOIN_QUICK；多选地图以逗号连接发 JOIN_QUEUE（服务端注册到
     * 每张候选地图队列，任一满足人数即开局）。空闲时发包后关闭菜单；已在队列保持界面打开。
     */
    private void startMatch() {
        if (MinecraftClient.getInstance().player == null) return;
        // 配置缓存未同步（握手未完成）时禁止发起匹配
        if (!ConfigDataCache.getInstance().isLoaded()) {
            ToastManager.show(LangUtil.trs("cssf.gui.matchtab.toast_syncing"));
            return;
        }
        if (quickSelected) {
            ClientPlayNetworking.send(new MatchActionPayload(
                    MatchActionPayload.ActionType.JOIN_QUICK, "", 0, selectedMode));
        } else if (!selectedMaps.isEmpty()) {
            ClientPlayNetworking.send(new MatchActionPayload(
                    MatchActionPayload.ActionType.JOIN_QUEUE, String.join(",", selectedMaps), 0, selectedMode));
        } else {
            return;
        }
        // 已在队列时保持界面打开（服务端回发 Toast）；空闲时关闭界面等待结果
        if (!QueueStatusCache.getInstance().get().own.inQueue) {
            menu.close();
        }
    }

    /** 地图卡片数据：id 为服务端地图 ID；快速匹配为本地伪 ID（不外发）。 */
    private static class MapCardData {
        final String id;
        final String displayName;
        final String mapType;
        final String backgroundBase64;
        final int minPlayers;

        MapCardData(String id, String displayName, String mapType, String backgroundBase64, int minPlayers) {
            this.id = id;
            this.displayName = displayName;
            this.mapType = mapType;
            this.backgroundBase64 = backgroundBase64;
            this.minPlayers = minPlayers;
        }
    }
}
