package cn.woshiikun_1145.mcmod.choco.cssf.client.ui;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

/**
 * 【作用】CSSF 现代 UI 高层绘制助手：统一深色主题配色（深灰面板/亮白文字/浅灰次要文字/
 *         主题色强调）与通用控件外观（圆角面板、扁平圆角按钮、纯文字标签页、卡片、
 *         键值对行）。全部方法为纯绘制，不注册控件；点击命中由调用方自行登记矩形。
 * 【被谁使用】MatchMenuScreen/ShopScreen 与各标签页面板（统一视觉风格）。
 */
@Environment(EnvType.CLIENT)
public final class ModernUi {

    // ===== 主题配色字段（深色为初值；界面模式切换时由 applyTheme 整体重写） =====
    // 说明：配色为 public static 可变字段而非方法——全部面板/界面以"字段引用"方式取色，
    // 模式切换仅重写字段即可全局生效（含已绘制的下一帧），无需改动任何调用点。
    /** 面板底色（深灰，近不透明，透出模糊世界隐约可见） */
    public static int PANEL_BG = 0xF0202023;
    /** 面板描边 */
    public static int PANEL_BORDER = 0x30FFFFFF;
    /** 二级面板/卡片底色 */
    public static int CARD_BG = 0xFF26282B;
    /** 卡片悬停底色 */
    public static int CARD_BG_HOVER = 0xFF2E3134;
    /** 卡片描边 */
    public static int CARD_BORDER = 0x28FFFFFF;
    /** 按钮底色 */
    public static int BTN_BG = 0xFF35383B;
    /** 按钮悬停底色 */
    public static int BTN_BG_HOVER = 0xFF45484D;
    /** 按钮禁用底色 */
    public static int BTN_BG_DISABLED = 0xFF262829;
    /** 主要文字（亮白） */
    public static int TEXT_PRIMARY = 0xFFF2F2F2;
    /** 次要文字（浅灰） */
    public static int TEXT_SECONDARY = 0xFFA0A0A0;
    /** 弱化文字 */
    public static int TEXT_FADED = 0xFF6A6A6A;
    /** 主行动绿色（开始按钮） */
    public static final int GREEN = 0xFF2ECC71;
    /** 主行动绿色（悬停） */
    public static final int GREEN_HOVER = 0xFF38DA7C;
    /** 主行动绿色（禁用） */
    public static final int GREEN_DISABLED = 0xFF22533A;
    /** 危险红（取消/删除类） */
    public static final int DANGER = 0xFFE74C3C;
    /** 危险红（悬停） */
    public static final int DANGER_HOVER = 0xFFFF6B5B;
    /** 选中态白色高亮描边（商店选中格） */
    public static final int SELECTED = 0xFFFFFFFF;

    /**
     * 【作用】按客户端配置的界面模式（dark 深色 / light 浅色）整体重写配色字段；
     *         GREEN/DANGER/SELECTED 等彩色强调色双模式通用，不随主题切换。
     * 【被谁使用】ClientConfig#loadIfNeed（启动加载后）、ClientConfig#setUiMode（设置页切换）。
     * 参数：无
     * 返回值：无
     */
    public static void applyTheme() {
        boolean light = ClientConfig.UI_MODE_LIGHT.equals(ClientConfig.getUiMode());
        PANEL_BG = light ? 0xF0F0F1F3 : 0xF0202023;
        PANEL_BORDER = light ? 0x30000000 : 0x30FFFFFF;
        CARD_BG = light ? 0xFFE9EAEC : 0xFF26282B;
        CARD_BG_HOVER = light ? 0xFFDEE1E3 : 0xFF2E3134;
        CARD_BORDER = light ? 0x28000000 : 0x28FFFFFF;
        BTN_BG = light ? 0xFFD9DBDD : 0xFF35383B;
        BTN_BG_HOVER = light ? 0xFFC9CDCE : 0xFF45484D;
        BTN_BG_DISABLED = light ? 0xFFE2E3E5 : 0xFF262829;
        TEXT_PRIMARY = light ? 0xFF1C1C1E : 0xFFF2F2F2;
        TEXT_SECONDARY = light ? 0xFF5F6165 : 0xFFA0A0A0;
        TEXT_FADED = light ? 0xFF9C9EA2 : 0xFF6A6A6A;
    }

    private ModernUi() {}

    // ==================== 基础 ====================

    /** 缓动函数 easeOutCubic：动画加速起步、平滑收尾。 */
    public static float easeOutCubic(float t) {
        t = Math.max(0f, Math.min(1f, t));
        float inv = 1f - t;
        return 1f - inv * inv * inv;
    }

    /** ARGB 颜色按比例缩放 alpha（其余通道不变）。 */
    public static int withAlpha(int argb, float alpha) {
        int a = (int) (((argb >>> 24) & 0xFF) * Math.max(0f, Math.min(1f, alpha)));
        return (a << 24) | (argb & 0xFFFFFF);
    }

    /** 当前主题色（个性化设置）。 */
    public static int accent() {
        return ClientConfig.getThemeColorArgb();
    }

    /** 点是否在矩形内。 */
    public static boolean inRect(double mx, double my, float x, float y, float w, float h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    // ==================== 面板与卡片 ====================

    /** 深灰圆角悬浮面板（毛玻璃上的主容器）。 */
    public static void panel(DrawContext context, float x1, float y1, float x2, float y2, float alpha) {
        CssfUi.drawRoundedRect(x1, y1, x2, y2, 10f,
                withAlpha(PANEL_BG, alpha), withAlpha(PANEL_BORDER, alpha), 1f);
    }

    /** 局部深色卡片/区块（面板内分区容器，直角半径更小）。 */
    public static void card(DrawContext context, float x1, float y1, float x2, float y2, boolean hovered) {
        CssfUi.drawRoundedRect(x1, y1, x2, y2, 6f,
                hovered ? CARD_BG_HOVER : CARD_BG, CARD_BORDER, 1f);
    }

    // ==================== 按钮 ====================

    /**
     * 扁平圆角按钮：深灰底、悬停提亮、禁用置灰、文字居中（自绘，非原版控件）。
     * @return 悬停状态（供调用方复用）
     */
    public static boolean button(DrawContext context, TextRenderer tr, float x, float y, float w, float h,
                                 String label, boolean hovered, boolean disabled) {
        return coloredButton(context, tr, x, y, w, h, label,
                disabled ? BTN_BG_DISABLED : hovered ? BTN_BG_HOVER : BTN_BG,
                disabled ? TEXT_FADED : TEXT_PRIMARY, 6f);
    }

    /** 主题色按钮（强调操作）。 */
    public static boolean accentButton(DrawContext context, TextRenderer tr, float x, float y, float w, float h,
                                       String label, boolean hovered, boolean disabled) {
        int accent = accent();
        return coloredButton(context, tr, x, y, w, h, label,
                disabled ? BTN_BG_DISABLED : hovered ? lighten(accent, 1.18f) : accent,
                disabled ? TEXT_FADED : 0xFF101010, 6f);
    }

    /** 危险色按钮（取消/清除类）。 */
    public static boolean dangerButton(DrawContext context, TextRenderer tr, float x, float y, float w, float h,
                                       String label, boolean hovered, boolean disabled) {
        return coloredButton(context, tr, x, y, w, h, label,
                disabled ? BTN_BG_DISABLED : hovered ? DANGER_HOVER : DANGER,
                disabled ? TEXT_FADED : 0xFFFFFFFF, 6f);
    }

    /** 通用着色按钮绘制：圆角底 + 居中文字（无描边，纯色块更符合现代扁平风格）。 */
    private static boolean coloredButton(DrawContext context, TextRenderer tr, float x, float y, float w, float h,
                                         String label, int bg, int textColor, float radius) {
        CssfUi.drawRoundedRect(x, y, x + w, y + h, radius, bg, 0, 0f);
        int textY = (int) (y + (h - 8) / 2f);
        context.drawCenteredTextWithShadow(tr, Text.literal(label), (int) (x + w / 2f), textY, textColor);
        return true;
    }

    // ==================== 标签页 ====================

    /**
     * 极简纯文字标签页：无图标无边框；选中项主题色文字 + 底部 2px 主题色短横线，
     * 未选中浅灰；悬停过渡为亮白。宿主自绘滑动下划线时传 drawUnderline=false。
     * @return 悬停状态
     */
    public static boolean navTab(DrawContext context, TextRenderer tr, float cx, float y,
                                 String label, boolean selected, boolean hovered, float alpha) {
        return navTab(context, tr, cx, y, label, selected, hovered, alpha, true);
    }

    /** navTab 完整版（drawUnderline=false 时仅绘制文字，下划线由宿主动画绘制）。 */
    public static boolean navTab(DrawContext context, TextRenderer tr, float cx, float y,
                                 String label, boolean selected, boolean hovered, float alpha,
                                 boolean drawUnderline) {
        int width = tr.getWidth(label);
        int color = selected
                ? accent()
                : hovered ? TEXT_PRIMARY : TEXT_SECONDARY;
        context.drawText(tr, Text.literal(label), (int) (cx - width / 2f), (int) y,
                withAlpha(color, alpha), true);
        if (selected && drawUnderline) {
            // 底部主题色短横线（比文字略宽，视觉锚点）
            CssfUi.drawRoundedRect(cx - width / 2f - 4, y + 12, cx + width / 2f + 4, y + 14, 1f,
                    withAlpha(accent(), alpha), 0, 0f);
        }
        return hovered;
    }

    // ==================== 文本行 ====================

    /** 键值对行左侧类别名（右对齐到 valueX-8，保证所有值的左缘严格对齐）。 */
    public static void kvLabel(DrawContext context, TextRenderer tr, String label,
                               float valueX, float y, float alpha) {
        int w = tr.getWidth(label);
        context.drawText(tr, Text.literal(label), (int) (valueX - 8 - w), (int) y,
                withAlpha(TEXT_SECONDARY, alpha), true);
    }

    /** 键值对行右侧值（亮白）。 */
    public static void kvValue(DrawContext context, TextRenderer tr, String value,
                               float valueX, float y, int color, float alpha) {
        context.drawText(tr, Text.literal(value), (int) valueX, (int) y,
                withAlpha(color == 0 ? TEXT_PRIMARY : color, alpha), true);
    }

    /** 颜色提亮（RGB 各通道乘系数并钳制）。 */
    public static int lighten(int argb, float factor) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, (int) (((argb >> 16) & 0xFF) * factor));
        int g = Math.min(255, (int) (((argb >> 8) & 0xFF) * factor));
        int b = Math.min(255, (int) ((argb & 0xFF) * factor));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
