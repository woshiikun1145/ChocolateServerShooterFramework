package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ShopDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.UrlImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.ShopDataS2CPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.ItemStrings;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】商店界面（CS 购买页风格）：居中悬浮圆角面板（约占屏 40%~50%）+ 毛玻璃，
 *         瞬间出现/瞬间消失；核心区为严格 5 列（分类列）× 5 行矩阵网格——
 *         爆破图第 1 列固定"装备"列（仅 CT 显示拆弹装备，T 方空列），第 2~5 列为配置分类列；
 *         死亡竞赛图 5 列全部为配置分类列（免费发放）。列内商品超过 5 行时逐列滚轮滚动。
 *         顶部信息栏：左上 $余额（绿色）、中部剩余购买时间 MM:SS（爆破图）。
 *         视觉状态：悬停/选中格子白色高亮边框；余额不足或窗口关闭的格子蒙半透明灰不可点。
 *         撤回：本人可退款商品的格子上显示 ↺ 撤回按钮（每种商品各可退款一次，多个商品可同时
 *         退款），点击发 REFUND_ITEM 携带商品平铺索引（服务端精确组件校验收回物品并返款）。
 *         不绘制全屏遮罩——对局信息 GUI 保持可见。
 * 【被谁使用】CssfClient（keyOpenShop 快捷键打开）；ClientNetworkHandler 收到商店数据包后调 refresh()。
 */
@Environment(EnvType.CLIENT)
public class ShopScreen extends Screen {

    // ==================== 布局常量 ====================
    private static final int SHOP_COLS = 5;
    private static final int SHOP_ROWS = 5;
    private static final int COL_GAP = 6;
    private static final int PANEL_PAD = 12;
    private static final int INFO_BAR_H = 20;
    private static final int HEADER_H = 16;

    // 列布局几何缓存（init 计算；窗口尺寸变化时 Screen 重调 init）
    private int cellW = 60;
    private int cellH = 28;
    private int panelX, panelY, panelW, panelH;
    private int gridTop;
    private int gridBottom;
    // 列头名称，与 columns 一一对应
    private final List<String> headers = new ArrayList<>();

    // 分类列滚动偏移（像素，逐列独立）
    private final int[] colOffsets = new int[SHOP_COLS];
    // 每列商品格数据（init 从缓存构建；render 按滚动偏移绘位、mouseClicked 按同几何命中）
    private final List<List<Cell>> columns = new ArrayList<>();

    /**
     * 【作用】商品格数据：购买索引（爆破图第 1 列拆弹装备 = -1，其余为分类列拼接索引）、
     *         名称、价格文案、图标串（base64/URL，空 = 物品栏贴图 stack）、物品栈与可购状态。
     */
    private record Cell(int buyIndex, String name, String priceText, String icon, ItemStack stack, boolean affordable) {}

    // 【作用】构造即向服务端请求商店数据（C2S REQUEST_SHOP），显示内容等回包后再刷新
    public ShopScreen() {
        super(LangUtil.tr("cssf.gui.shop.title"));
        ClientPlayNetworking.send(new MatchActionPayload(
                MatchActionPayload.ActionType.REQUEST_SHOP, "", 0, ""));
    }

    @Override
    protected void init() {
        super.init();
        ShopDataCache cache = ShopDataCache.getInstance();
        headers.clear();
        columns.clear();

        boolean canShow = cache.hasData() && cache.isEligible() && !cache.getColumns().isEmpty();
        if (canShow) {
            initGrid(cache);
        } else {
            for (int c = 0; c < SHOP_COLS; c++) {
                headers.add("");
                columns.add(new ArrayList<>());
            }
        }
        computeLayout();
    }

    /** 计算面板与网格几何（居中悬浮，约占屏 40%~50%）。 */
    private void computeLayout() {
        int availableW = this.width - 40;
        // 单格宽：由面板目标宽（约屏宽 55%）反推并钳制在可读范围
        cellW = (int) Math.max(54, Math.min(120, (availableW * 0.55f - (SHOP_COLS - 1) * COL_GAP - PANEL_PAD * 2) / SHOP_COLS));
        cellH = (int) Math.max(26, Math.min(54, cellW * 0.42f));
        panelW = PANEL_PAD * 2 + SHOP_COLS * cellW + (SHOP_COLS - 1) * COL_GAP;
        int gridH = SHOP_ROWS * (cellH + COL_GAP) - COL_GAP;
        panelH = INFO_BAR_H + 6 + HEADER_H + 2 + gridH + PANEL_PAD;
        panelX = (this.width - panelW) / 2;
        panelY = (this.height - panelH) / 2;
        gridTop = panelY + INFO_BAR_H + 6 + HEADER_H + 2;
        gridBottom = gridTop + SHOP_ROWS * (cellH + COL_GAP) - COL_GAP;

        // 窗口变化后钳制各列滚动偏移
        for (int c = 0; c < SHOP_COLS; c++) {
            int content = columns.get(c).size() * (cellH + COL_GAP);
            int maxOffset = Math.max(0, content - (gridBottom - gridTop));
            colOffsets[c] = Math.min(Math.max(0, colOffsets[c]), maxOffset);
        }
    }

    /** 构建网格数据：列头名称与每列商品格（爆破图第 1 列 = 拆弹装备购买项）。 */
    private void initGrid(ShopDataCache cache) {
        List<ShopDataS2CPayload.ColumnData> serverCols = cache.getColumns();
        boolean bomb = cache.isBombMode();

        for (int c = 0; c < SHOP_COLS; c++) {
            List<Cell> cells = new ArrayList<>();
            String headerName = "";

            if (bomb && c == 0) {
                // 第 1 列：装备列（仅 CT 显示拆弹装备购买项；T 方空列）；
                // 已持有（服务端 tag 态下发）时置灰显示"已持有"不可点（限购：每人一个）
                headerName = LangUtil.trs("cssf.gui.shop.header_equip");
                if (cache.hasDefuser()) {
                    int price = cache.getDefuserPrice();
                    boolean owned = cache.ownedDefuser();
                    boolean affordable = !owned && cache.isBuyWindowOpen() && cache.getMoney() >= price;
                    cells.add(new Cell(-1, LangUtil.trs("cssf.gui.shop.defuser_name"), owned ? LangUtil.trs("cssf.gui.shop.owned") : "$" + price,
                            "", ItemStack.EMPTY, affordable));
                }
                // 第 1 列固定项（拆弹装备，仅 CT）之后：地图配置的附加商品（服务端已按队伍过滤）
                if (!serverCols.isEmpty()) {
                    ShopDataS2CPayload.ColumnData col = serverCols.get(0);
                    for (int r = 0; r < col.items().size(); r++) {
                        GlobalConfig.ShopItem item = col.items().get(r);
                        int buyIndex = flatIndexBase(serverCols, 0) + r;
                        String name = resolveDisplayName(item);
                        boolean affordable = cache.isBuyWindowOpen()
                                && cache.getMoney() >= Math.max(0, item.getPrice());
                        cells.add(new Cell(buyIndex, name, "$" + Math.max(0, item.getPrice()),
                                item.getIcon() == null ? "" : item.getIcon(),
                                stackOf(item.getItemId()), affordable));
                    }
                }
            } else {
                // 服务端下发的列：爆破图 [0]=装备列（空商品），1..4=分类列；死亡竞赛图 0..4=分类列。
                // 两种模式分类列下标都与网格列号一致（爆破图第 1 列在上分支单独处理）
                int idx = c;
                if (idx < serverCols.size()) {
                    ShopDataS2CPayload.ColumnData col = serverCols.get(idx);
                    headerName = col.name();
                    int flatBase = flatIndexBase(serverCols, idx);
                    for (int r = 0; r < col.items().size(); r++) {
                        GlobalConfig.ShopItem item = col.items().get(r);
                        int buyIndex = flatBase + r;
                        String name = resolveDisplayName(item);
                        boolean affordable = !bomb
                                || (cache.isBuyWindowOpen() && cache.getMoney() >= Math.max(0, item.getPrice()));
                        String priceText = bomb || item.getPrice() > 0
                                ? "$" + Math.max(0, item.getPrice()) : LangUtil.trs("cssf.gui.shop.free");
                        cells.add(new Cell(buyIndex, name, priceText,
                                item.getIcon() == null ? "" : item.getIcon(),
                                stackOf(item.getItemId()), affordable));
                    }
                }
            }
            headers.add(headerName);
            columns.add(cells);
        }
    }

    /** 商品显示名解析：显示名未填（空/null）→ 回退物品自身名字；物品解析失败再回退 itemId 字符串。 */
    private String resolveDisplayName(GlobalConfig.ShopItem item) {
        String name = item.getDisplayName() == null ? "" : item.getDisplayName();
        if (!name.isEmpty()) return name;
        ItemStack stack = stackOf(item.getItemId());
        if (!stack.isEmpty()) return stack.getName().getString();
        return item.getItemId() == null ? "" : item.getItemId();
    }

    /**
     * 【作用】计算某分类列首商品的平铺购买索引（与客户端渲染列顺序、服务端平铺列表一致）：
     *         逐列累加前列商品数。爆破图 columns[0] 为"装备列"：拆弹装备固定走 index=-1，
     *         其附加商品从索引 0 起（与服务端平铺列表顺序一致）；死亡竞赛图从 columns[0] 起。
     */
    private int flatIndexBase(List<ShopDataS2CPayload.ColumnData> serverCols, int colIdx) {
        int base = 0;
        for (int i = 0; i < colIdx; i++) {
            base += serverCols.get(i).items().size();
        }
        return base;
    }

    /** 鼠标所在列（网格区内返回 0..4，否则 -1）。 */
    private int columnAt(double mx, double my) {
        if (my < gridTop || my > gridBottom) return -1;
        for (int c = 0; c < SHOP_COLS; c++) {
            int x = panelX + PANEL_PAD + c * (cellW + COL_GAP);
            if (mx >= x && mx < x + cellW) return c;
        }
        return -1;
    }

    /**
     * 【作用】购买物品：爆破图 index=-1 = 拆弹装备（第 1 列），其余为分类列拼接索引；
     *         死亡竞赛图为分类列拼接索引（免费发放）。条件校验、扣费与限购全部在服务端；
     *         购买成功后服务端推送数据刷新余额/状态。不在客户端发"已发送"提示：
     *         结果（成功/余额不足等）由服务端统一反馈，避免双重提示刷屏。
     */
    private void buyItem(int index) {
        ClientPlayNetworking.send(new MatchActionPayload(
                MatchActionPayload.ActionType.BUY_ITEM, String.valueOf(index), 0, ""));
    }

    /** 撤回指定商品的最近一次购买（mapName 携带商品平铺索引；服务端精确组件校验收回物品并返款）。 */
    private void refundItem(int index) {
        ClientPlayNetworking.send(new MatchActionPayload(
                MatchActionPayload.ActionType.REFUND_ITEM, String.valueOf(index), 0, ""));
    }

    /**
     * 收到服务端商店数据后刷新界面（由 ClientNetworkHandler 调用）。
     * 状态同步为订阅制：服务端在购买窗口翻转、结算/奖励改钱、购买成功时主动推送，
     * 客户端仅在打开时发一次 REQUEST_SHOP，不再定时轮询。
     */
    public void refresh() {
        clearChildren();
        init();
    }

    /** 鼠标滚轮：购买区内按所在列滚动商品列表（每列独立）。 */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double hAmount, double vAmount) {
        ShopDataCache cache = ShopDataCache.getInstance();
        if (cache.hasData() && cache.isEligible()) {
            int col = columnAt(mouseX, mouseY);
            if (col >= 0 && columns.size() > col) {
                int content = columns.get(col).size() * (cellH + COL_GAP);
                int maxOffset = Math.max(0, content - (gridBottom - gridTop));
                colOffsets[col] = Math.max(0, Math.min(maxOffset,
                        colOffsets[col] - (int) Math.round(vAmount * (cellH + COL_GAP))));
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, hAmount, vAmount);
    }

    /** 鼠标点击：撤回按钮 → 商品格购买（仅可购格）。 */
    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        ShopDataCache cache = ShopDataCache.getInstance();
        if (cache.hasData() && cache.isEligible() && button == 0) {
            int col = columnAt(mouseX, mouseY);
            if (col >= 0 && columns.size() > col) {
                int offset = Math.max(0, colOffsets[col]);
                List<Cell> cells = columns.get(col);
                int x = panelX + PANEL_PAD + col * (cellW + COL_GAP);
                for (int r = 0; r < cells.size(); r++) {
                    int y = gridTop - offset + r * (cellH + COL_GAP);
                    if (y + cellH < gridTop || y > gridBottom) continue;
                    if (mouseX >= x && mouseX < x + cellW && mouseY >= y && mouseY < y + cellH) {
                        Cell cell = cells.get(r);
                        // 撤回按钮（格内左下角 ↺，可退款商品的格子显示——每种商品各退一次）
                        if (cache.isRefundable(cell.buyIndex())) {
                            int ux = x + 3, uy = y + cellH - 14;
                            if (cache.isBuyWindowOpen()
                                    && mouseX >= ux && mouseX < ux + 14 && mouseY >= uy && mouseY < uy + 12) {
                                refundItem(cell.buyIndex());
                                return true;
                            }
                        }
                        // 不可购（窗口关闭/余额不足）的格子不发购买请求，提示由服务端校验兜底
                        if (cell.affordable()) {
                            buyItem(cell.buyIndex());
                        }
                        return true;
                    }
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    // 重写 renderBackground：毛玻璃与面板均由 render() 自绘，不使用原版渐变/模糊背景
    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // 留空
    }

    /**
     * 【作用】主渲染：毛玻璃 → 居中悬浮圆角面板 → 顶部信息栏（余额/剩余购买时间）→
     *         5 列 × 5 行矩阵网格（列头 + scissor 裁剪的商品格）→ 撤回按钮 → 状态提示。
     *         无全屏遮罩（对局信息 GUI 保持可见）；瞬间出现/消失（无动画）。
     */
    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        // 毛玻璃：面板外区域隐约可见模糊世界（模式由设置页配置）
        CssfUi.drawConfiguredBlur();

        // 悬浮圆角面板（深灰，不透明度高保证网格可读）
        CssfUi.drawRoundedRect(panelX, panelY, panelX + panelW, panelY + panelH, 10,
                ModernUi.PANEL_BG, ModernUi.PANEL_BORDER, 1f);

        ShopDataCache cache = ShopDataCache.getInstance();
        drawInfoBar(context, cache);

        boolean canShow = cache.hasData() && cache.isEligible() && !cache.getColumns().isEmpty();
        if (canShow) {
            renderGrid(context, mouseX, mouseY, cache);
        } else {
            drawStatus(context, cache);
        }

        // 右上 Toast 提示栏（本界面打开期间 HUD 回调跳过渲染，由界面自身绘制保证浮于面板之上）
        cn.woshiikun_1145.mcmod.choco.cssf.client.util.ToastManager.renderFor(
                context, textRenderer, this.width, this.height);

        // 不调用 super.render：本界面无 Screen 子控件（全部自绘），保持对局信息 GUI 可见
    }

    /** 顶部信息栏：左上 $余额（绿色）、中部剩余购买时间（爆破图）。 */
    private void drawInfoBar(DrawContext context, ShopDataCache cache) {
        int infoY = panelY + 6;
        if (cache.isBombMode()) {
            context.drawText(textRenderer, Text.literal("$" + cache.getMoney()),
                    panelX + PANEL_PAD + 2, infoY, ModernUi.GREEN, true);
            int remaining = cache.getBuyWindowRemaining();
            String timeText = remaining > 0
                    ? LangUtil.trs("cssf.gui.shop.buy_time", remaining / 60, String.format("%02d", remaining % 60))
                    : LangUtil.trs("cssf.gui.shop.window_closed");
            int timeColor = remaining > 0 && remaining <= 5 ? ModernUi.DANGER : ModernUi.TEXT_PRIMARY;
            context.drawCenteredTextWithShadow(textRenderer, Text.literal(timeText),
                    panelX + panelW / 2, infoY, timeColor);
        } else {
            context.drawCenteredTextWithShadow(textRenderer, LangUtil.tr("cssf.gui.shop.dm_title"),
                    panelX + panelW / 2, infoY, ModernUi.accent());
        }
    }

    /** 状态提示（无数据 / 不可购 / 未配置，居中于面板）。 */
    private void drawStatus(DrawContext context, ShopDataCache cache) {
        String hint;
        if (!cache.hasData()) {
            hint = LangUtil.trs("cssf.gui.shop.status_loading");
        } else if (!cache.isEligible()) {
            hint = cache.isBombMode() ? LangUtil.trs("cssf.gui.shop.status_bomb_only") : LangUtil.trs("cssf.gui.shop.status_not_in_match");
        } else {
            hint = LangUtil.trs("cssf.gui.shop.status_no_items");
        }
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(hint),
                panelX + panelW / 2, panelY + panelH / 2 - 5,
                cache.isEligible() ? ModernUi.TEXT_SECONDARY : 0xFFFF55);
    }

    /** 网格渲染：每列列头（编号 + 名称）+ scissor 裁剪的商品格（滚动）。 */
    private void renderGrid(DrawContext context, int mouseX, int mouseY, ShopDataCache cache) {
        for (int c = 0; c < SHOP_COLS; c++) {
            int x = panelX + PANEL_PAD + c * (cellW + COL_GAP);

            // 列头：编号（金色）+ 名称（醒目分类标题）
            String headerName = c < headers.size() ? headers.get(c) : "";
            context.drawText(textRenderer, String.valueOf(c + 1), x, gridTop - HEADER_H, 0xFFD700, true);
            context.drawText(textRenderer, textRenderer.trimToWidth(headerName, cellW - 10),
                    x + 9, gridTop - HEADER_H, ModernUi.TEXT_PRIMARY, true);

            // 商品格：scissor 裁剪列体后按滚动偏移绘制
            if (columns.size() > c) {
                int offset = Math.max(0, colOffsets[c]);
                List<Cell> cells = columns.get(c);
                context.enableScissor(x, gridTop, x + cellW, gridBottom);
                for (int r = 0; r < cells.size(); r++) {
                    int y = gridTop - offset + r * (cellH + COL_GAP);
                    renderCell(context, x, y, cells.get(r), mouseX, mouseY, cache);
                }
                context.disableScissor();
            }
        }
    }

    /**
     * 单个商品格：圆角底 + 悬停提亮 + 图标（物品贴图/解码图）+ 名称 + 价格；
     * 选中（悬停）格子白色边框；不可购整格蒙半透明灰；最近一次可退款购买显示 ↺ 撤回按钮。
     */
    private void renderCell(DrawContext context, int x, int y, Cell cell, int mouseX, int mouseY, ShopDataCache cache) {
        boolean hovered = mouseX >= x && mouseX < x + cellW && mouseY >= y && mouseY < y + cellH;

        // 底色：可购=深灰，不可购=更暗；悬停提亮
        int bg = cell.affordable() ? (hovered ? 0xFF3A3D42 : 0xFF2A2C30) : 0xFF212226;
        // 选中（悬停）格子白色边框；默认弱边
        int border = hovered && cell.affordable() ? ModernUi.SELECTED : ModernUi.CARD_BORDER;
        CssfUi.drawRoundedRect(x, y, x + cellW, y + cellH, 4, bg, border, hovered ? 1.2f : 1f);

        // 图标：icon 串非空走 base64/URL 解码，否则画物品栏贴图
        int textX;
        if (!cell.icon().isEmpty()) {
            var tex = cell.icon().startsWith("http://") || cell.icon().startsWith("https://")
                    ? UrlImageCache.get(cell.icon())
                    : Base64ImageDecoder.decode(cell.icon());
            if (tex != null) {
                context.drawTexture(tex.id(), x + 5, y + 6, 16, 16,
                        0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
            }
            textX = x + 24;
        } else if (!cell.stack().isEmpty()) {
            context.drawItem(cell.stack(), x + 4, y + 5);
            textX = x + 24;
        } else {
            textX = x + 6;
        }

        // 名称（第 1 行）+ 价格（第 2 行，右对齐）；不可购时灰字
        int nameColor = cell.affordable() ? ModernUi.TEXT_PRIMARY : ModernUi.TEXT_FADED;
        int priceColor = cell.affordable() ? 0xFFFF55 : ModernUi.TEXT_FADED;
        context.drawText(textRenderer, textRenderer.trimToWidth(cell.name(), x + cellW - textX - 4),
                textX, y + 3, nameColor, true);
        int priceW = textRenderer.getWidth(cell.priceText());
        context.drawText(textRenderer, cell.priceText(),
                x + cellW - priceW - 5, y + cellH - 12, priceColor, true);

        // 不可购时叠加半透明灰遮罩（视觉置灰）
        if (!cell.affordable()) {
            CssfUi.drawRoundedRect(x, y, x + cellW, y + cellH, 4, 0x56000000, 0, 0f);
        }

        // 撤回按钮：可退款商品的格子左下角 ↺（购买窗口关闭时置灰不可点；每种商品各可退一次）
        if (cache.isRefundable(cell.buyIndex())) {
            int ux = x + 3;
            int uy = y + cellH - 13;
            boolean refundHover = cache.isBuyWindowOpen()
                    && mouseX >= ux && mouseX < ux + 14 && mouseY >= uy && mouseY < uy + 12;
            context.drawText(textRenderer, Text.literal("↺"), ux, uy,
                    !cache.isBuyWindowOpen() ? ModernUi.TEXT_FADED
                            : refundHover ? ModernUi.GREEN_HOVER : ModernUi.GREEN, true);
        }
    }

    /**
     * 物品串 → ItemStack（/give 格式等，统一走 ItemStrings；仅用于预览贴图与显示名，
     * 解析失败返回空栈）。无世界时跳过组件仅显示基础物品。
     */
    private ItemStack stackOf(String raw) {
        if (raw == null || raw.isEmpty()) return ItemStack.EMPTY;
        MinecraftClient client = MinecraftClient.getInstance();
        var lookup = client.world != null ? client.world.getRegistryManager() : null;
        return ItemStrings.toStack(raw, lookup);
    }

    // 不暂停游戏：服务器界面惯例（单人打开时世界继续运行）
    @Override
    public boolean shouldPause() {
        return false;
    }
}
