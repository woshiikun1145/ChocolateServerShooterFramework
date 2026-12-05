package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.UiAnimation;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernTextField;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;

/**
 * 【作用】主菜单"设置"标签页面板（由原个性化页的"控制/关于"子页独立合并而来）：
 *         顶部子导航（控制 | 显示 | 关于），子页切换带滑入渐显动画（与个性化页同款）。
 *         全部设置即时生效并落盘，无草稿闭环。
 * 子页内容：控制 = 模组音效音量 / MVP 音乐音量 / 下载线程数（滑块 + 数值输入框）；
 *         显示 = 背景模糊模式下拉菜单三选一（毛玻璃 / 高斯模糊 / 不模糊，默认毛玻璃）；
 *         关于 = 模组信息与仓库/反馈/彩蛋按钮。
 * 【被谁使用】仅 MatchMenuScreen 使用（initWidgets/draw/mouseClicked/hideWidgets/
 *           disposeWidgets/scroll）。
 */
@Environment(EnvType.CLIENT)
public class SettingsTabPanel {

    // ==================== 子页定义 ====================
    private static final int SUB_CONTROL = 0;
    private static final int SUB_DISPLAY = 1;
    private static final int SUB_ABOUT = 2;
    private static final String[] SUB_LABELS = {"cssf.gui.settings.subnav_control", "cssf.gui.settings.subnav_display", "cssf.gui.settings.subnav_about"};

    /** 键值对行的值列起点 X（相对内容区左缘）：与个性化页同布局 */
    private static final int VALUE_X = 150;
    /** 模糊模式下拉框按钮/选项统一宽度与高度（与履历页排序下拉框同规格） */
    private static final int DROPDOWN_W = 110;
    private static final int DROPDOWN_H = 16;
    /** 模糊模式下拉框选项 ID（下标与展开列表行序一致） */
    private static final String[] BLUR_OPTION_IDS = {
            ClientConfig.BLUR_FROSTED_GLASS, ClientConfig.BLUR_GAUSSIAN,
            ClientConfig.BLUR_BOX, ClientConfig.BLUR_MASK, ClientConfig.BLUR_NONE
    };
    /** 界面模式下拉框选项 ID（下标与展开列表行序一致） */
    private static final String[] UI_MODE_OPTION_IDS = {ClientConfig.UI_MODE_DARK, ClientConfig.UI_MODE_LIGHT};

    private final MatchMenuScreen menu;

    /** 当前子页 */
    private int subTab = SUB_CONTROL;
    /** 子页切换动画（内容滑入渐显，与个性化页同款） */
    private final UiAnimation subAnim = new UiAnimation(130);
    /** 子导航命中矩形（每帧重算） */
    private final List<int[]> subNavRects = new ArrayList<>();
    /** 子导航下划线滑动动画状态（中心 X / 宽度向选中子页平滑过渡，与主菜单导航同款） */
    private float subUnderlineX = 0f;
    private float subUnderlineW = 0f;
    private long subUnderlineLastMs = 0;

    /** 模糊模式下拉框展开状态与按钮矩形（每帧 draw 回写供命中使用） */
    private boolean blurDropdownOpen = false;
    private int[] blurDropdownRect = null;
    /** 界面模式下拉框展开状态与按钮矩形（每帧 draw 回写供命中使用） */
    private boolean uiModeDropdownOpen = false;
    private int[] uiModeDropdownRect = null;

    // ==================== 控件（滑块为 Screen children；输入框为自绘 ModernTextField） ====================
    private ModernTextField soundVolumeField;
    private ModernTextField musicVolumeField;
    private ModernTextField threadsField;
    private RangedSlider soundVolumeSlider;
    private RangedSlider musicVolumeSlider;
    private RangedSlider threadsSlider;

    /** 滚动偏移与滚动范围（每帧按内容高度钳制；关于页内容固定不滚动） */
    private int scrollOffset = 0;
    private int lastMaxScroll = 0;
    private int clipTop = Integer.MIN_VALUE;
    private int clipBottom = Integer.MAX_VALUE;

    /** 本帧绘制的按钮命中表（显示区模糊选项与关于页按钮） */
    private final List<Btn> buttons = new ArrayList<>();
    private record Btn(String id, float x, float y, float w, float h) {}

    public SettingsTabPanel(MatchMenuScreen menu) {
        this.menu = menu;
    }

    // ==================== 控件初始化 ====================

    /**
     * 【作用】由 MatchMenuScreen.init() 调用（窗口尺寸变化时重建）；滑块先摘除旧控件防重复累积，
     *         输入框为自绘 ModernTextField（初值直接读取当前生效配置，即时生效模式，无草稿）。
     * 【被谁使用】MatchMenuScreen#init。
     */
    public void initWidgets() {
        if (soundVolumeSlider != null) disposeWidgets();

        soundVolumeSlider = new RangedSlider(0, 400, "%",
                Math.round(ClientConfig.getSoundEffectsVolume() * 100), this::onSoundSlider);
        menu.addPanelWidget(soundVolumeSlider);
        soundVolumeField = makeField("0~400");
        soundVolumeField.setMaxLength(4);
        soundVolumeField.setText(String.valueOf(Math.round(ClientConfig.getSoundEffectsVolume() * 100)));
        soundVolumeField.setChangedListener(this::onSoundText);

        musicVolumeSlider = new RangedSlider(0, 400, "%",
                Math.round(ClientConfig.getMvpMusicVolume() * 100), this::onMusicSlider);
        menu.addPanelWidget(musicVolumeSlider);
        musicVolumeField = makeField("0~400");
        musicVolumeField.setMaxLength(4);
        musicVolumeField.setText(String.valueOf(Math.round(ClientConfig.getMvpMusicVolume() * 100)));
        musicVolumeField.setChangedListener(this::onMusicText);

        threadsSlider = new RangedSlider(1, 512, "", ClientConfig.getDownloadThreads(), this::onThreadsSlider);
        menu.addPanelWidget(threadsSlider);
        threadsField = makeField("1~512");
        threadsField.setMaxLength(3);
        threadsField.setText(String.valueOf(ClientConfig.getDownloadThreads()));
        threadsField.setChangedListener(this::onThreadsText);

        hideWidgets();
    }

    // 滑块回调：音效音量（即时写入配置并落盘）
    private void onSoundSlider(double v) {
        ClientConfig.setSoundEffectsVolume((float) (v / 100.0));
        if (soundVolumeField != null) soundVolumeField.setText(String.valueOf((long) v));
    }

    // 滑块回调：MVP 音乐音量（即时写入配置并落盘）
    private void onMusicSlider(double v) {
        ClientConfig.setMvpMusicVolume((float) (v / 100.0));
        if (musicVolumeField != null) musicVolumeField.setText(String.valueOf((long) v));
    }

    // 滑块回调：下载线程数（即时写入配置、落盘并同步给 MVP 资源下载器）
    private void onThreadsSlider(double v) {
        int threads = (int) v;
        ClientConfig.setDownloadThreads(threads);
        MvpMusicCache.setDownloadThreads(threads);
        if (threadsField != null) threadsField.setText(String.valueOf(threads));
    }

    // 输入框回调：音效音量文本 → 配置 + 滑块（非法/越界输入忽略）
    private void onSoundText(String s) {
        Integer v = parseIntIn(s, 0, 400);
        if (v == null) return;
        ClientConfig.setSoundEffectsVolume((float) (v / 100.0));
        if (soundVolumeSlider != null) soundVolumeSlider.setValue(v);
    }

    // 输入框回调：MVP 音乐音量文本 → 配置 + 滑块
    private void onMusicText(String s) {
        Integer v = parseIntIn(s, 0, 400);
        if (v == null) return;
        ClientConfig.setMvpMusicVolume((float) (v / 100.0));
        if (musicVolumeSlider != null) musicVolumeSlider.setValue(v);
    }

    // 输入框回调：线程数文本 → 配置 + 滑块 + 下载器
    private void onThreadsText(String s) {
        Integer v = parseIntIn(s, 1, 512);
        if (v == null) return;
        ClientConfig.setDownloadThreads(v);
        MvpMusicCache.setDownloadThreads(v);
        if (threadsSlider != null) threadsSlider.setValue(v);
    }

    /** 解析区间整数（非法/越界返回 null）。 */
    private static Integer parseIntIn(String s, int min, int max) {
        if (s == null || s.isBlank()) return null;
        try {
            int v = Integer.parseInt(s.trim());
            return v >= min && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 创建自绘文本输入框（可见性/几何由绘制流程每帧指定，渲染经宿主浮层统一执行）。 */
    private ModernTextField makeField(String hint) {
        ModernTextField field = new ModernTextField(hint);
        field.setVisible(false);
        return field;
    }

    /** 非设置页渲染帧由 MatchMenuScreen 调用：隐藏全部滑块控件（自绘输入框由可见性标记控制）。 */
    public void hideWidgets() {
        if (soundVolumeSlider != null) soundVolumeSlider.visible = false;
        if (musicVolumeSlider != null) musicVolumeSlider.visible = false;
        if (threadsSlider != null) threadsSlider.visible = false;
    }

    /** 离开设置页时调用：无草稿需要丢弃，收起下拉框并隐藏控件/焦点。 */
    public void clearInputs() {
        blurDropdownOpen = false;
        ModernTextField.clearFocus();
        hideWidgets();
    }

    /** 界面退出时摘除滑块控件并置空全部控件。 */
    public void disposeWidgets() {
        ModernTextField.clearFocus();
        if (soundVolumeSlider != null) menu.removePanelWidget(soundVolumeSlider);
        if (musicVolumeSlider != null) menu.removePanelWidget(musicVolumeSlider);
        if (threadsSlider != null) menu.removePanelWidget(threadsSlider);
        soundVolumeSlider = null;
        soundVolumeField = null;
        musicVolumeSlider = null;
        musicVolumeField = null;
        threadsSlider = null;
        threadsField = null;
        scrollOffset = 0;
    }

    // ==================== 绘制 ====================

    /**
     * 设置页主渲染：顶部子导航（控制 | 显示 | 关于）→ 按子页分发内容（键值对布局）。
     * 全部设置即时生效，无右下角操作闭环。
     * 【被谁使用】MatchMenuScreen#drawContent。
     */
    public void draw(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        buttons.clear();
        subNavRects.clear();
        if (soundVolumeSlider == null) return; // 控件已被摘除（界面退出流程），等待 initWidgets 重建
        // 每帧先全部置隐藏，再由控制子页绘制流程按可视区重新置显（防切子页后残留）
        soundVolumeField.setVisible(false);
        musicVolumeField.setVisible(false);
        threadsField.setVisible(false);

        // ===== 顶部子导航（居中排布，样式与主导航一致） =====
        drawSubNav(context, tr, x, y, width, mouseX, mouseY);

        // ===== 内容区（子导航下方；切子页时内容滑入 + 渐显） =====
        int contentY = y + 30;
        int contentH = height - 30;
        float ease = ModernUi.easeOutCubic(subAnim.progress());
        int slide = (int) ((1f - ease) * 18);
        int drawX = x + slide;
        float valueX = drawX + VALUE_X;

        // 记录内容区裁剪范围（Screen children 滚出可视区自动隐藏，防隐形控件残留）
        clipTop = contentY;
        clipBottom = contentY + contentH;

        context.enableScissor(x, contentY, x + width, contentY + contentH);
        switch (subTab) {
            case SUB_CONTROL -> drawControl(context, tr, drawX, contentY, width, valueX, mouseX, mouseY);
            case SUB_DISPLAY -> drawDisplay(context, tr, drawX, contentY, width, valueX, mouseX, mouseY);
            case SUB_ABOUT -> drawAbout(context, tr, drawX, contentY, width, mouseX, mouseY);
        }
        context.disableScissor();

        // 渐显遮罩：子页动画未结束时以面板底色覆盖内容区（透明度随进度衰减）。
        // 用批处理 fill 而非 CssfUi 立即绘制：本遮罩在内容 scissor 内，不能就地 flush
        // （会裁掉导航等区域外批处理内容）；批处理内容帧末统一提交时 gui 层在 text 层
        // 之后绘制，遮罩自然盖住文字
        if (ease < 1f) {
            context.fill(x, contentY, x + width, contentY + contentH,
                    ModernUi.withAlpha(ModernUi.PANEL_BG, 1f - ease));
        }

        // 滚动范围钳制（关于页内容固定高度不滚动）
        if (subTab == SUB_ABOUT) {
            lastMaxScroll = 0;
        } else {
            lastMaxScroll = Math.max(0, contentHeightOfSubTab() - contentH + 6);
        }
        if (scrollOffset > lastMaxScroll) scrollOffset = lastMaxScroll;
        if (scrollOffset < 0) scrollOffset = 0;
    }

    /** 子页内容估算高度（滚动范围用；与各 drawXxx 的实际布局一致）。 */
    private int contentHeightOfSubTab() {
        return switch (subTab) {
            case SUB_CONTROL -> 100;
            case SUB_DISPLAY -> 60;
            default -> 0;
        };
    }

    /** 顶部子导航：居中纯文字 + 滑动主题色下划线（与主菜单导航同款动画）。 */
    private void drawSubNav(DrawContext context, TextRenderer tr, int x, int y, int width, int mouseX, int mouseY) {
        int gap = 22;
        int pad = 12;
        int totalWidth = 0;
        int[] widths = new int[SUB_LABELS.length];
        for (int i = 0; i < SUB_LABELS.length; i++) {
            widths[i] = tr.getWidth(LangUtil.trs(SUB_LABELS[i])) + pad * 2;
            totalWidth += widths[i];
        }
        totalWidth += gap * (SUB_LABELS.length - 1);

        float cx = x + (width - totalWidth) / 2f;
        for (int i = 0; i < SUB_LABELS.length; i++) {
            int w = widths[i];
            boolean selected = subTab == i;
            boolean hovered = ModernUi.inRect(mouseX, mouseY, cx, y, w, 24);
            // 下划线由下方滑动动画统一绘制（文字标签不各自绘制）
            ModernUi.navTab(context, tr, cx + w / 2f, y + 3, LangUtil.trs(SUB_LABELS[i]), selected, hovered, 1f, false);
            subNavRects.add(new int[]{(int) cx, y, w, 24});
            cx += w + gap;
        }

        // 主题色下划线滑动动画：中心 X / 宽度向选中子页平滑过渡（首次绘制时直接落位）
        long now = System.currentTimeMillis();
        float factor = subUnderlineLastMs == 0 ? 1f
                : (float) Math.min(1.0, (now - subUnderlineLastMs) / 1000.0 * 14.0);
        subUnderlineLastMs = now;
        float targetX = cx;
        float targetW = 0f;
        for (int i = 0; i < SUB_LABELS.length; i++) {
            if (subTab == i) {
                int[] r = subNavRects.get(i);
                targetX = r[0] + r[2] / 2f;
                targetW = tr.getWidth(LangUtil.trs(SUB_LABELS[i])) + 8f;
            }
        }
        subUnderlineX += (targetX - subUnderlineX) * factor;
        subUnderlineW += (targetW - subUnderlineW) * factor;
        if (subUnderlineW > 1f) {
            float uy = y + 3 + 12;
            CssfUi.drawRoundedRect(subUnderlineX - subUnderlineW / 2f, uy,
                    subUnderlineX + subUnderlineW / 2f, uy + 2, 1f, ModernUi.accent(), 0, 0f);
        }
    }

    // ==================== 子页：控制 ====================

    private void drawControl(DrawContext context, TextRenderer tr, int x, int y, int width,
                             float valueX, int mouseX, int mouseY) {
        int baseY = y - scrollOffset;
        int rowY = baseY + 6;

        rowY = drawControlRow(context, tr, x, width, valueX, rowY, LangUtil.trs("cssf.gui.settings.kv_sound_volume"), soundVolumeSlider, soundVolumeField, "%");
        rowY = drawControlRow(context, tr, x, width, valueX, rowY, LangUtil.trs("cssf.gui.settings.kv_music_volume"), musicVolumeSlider, musicVolumeField, "%");
        rowY = drawControlRow(context, tr, x, width, valueX, rowY, LangUtil.trs("cssf.gui.settings.kv_threads"), threadsSlider, threadsField, "");
        // 提示文字（按内容区宽度截断，防止大界面尺寸下溢出面板）
        String hint1 = tr.trimToWidth(LangUtil.trs("cssf.gui.settings.hint_volume"), width - 28);
        context.drawText(tr, Text.literal(hint1),
                x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
        rowY += 12;
        String hint2 = tr.trimToWidth(LangUtil.trs("cssf.gui.settings.hint_instant"), width - 28);
        context.drawText(tr, Text.literal(hint2),
                x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
    }

    /** 控制区单行布局（CS2 行式）：左标签（右对齐）+ 滑块（自适应）+ 数值输入框 + 后缀，行底横线分隔。返回下一行 Y。 */
    private int drawControlRow(DrawContext context, TextRenderer tr, int x, int width, float valueX,
                               int rowY, String label, RangedSlider slider, ModernTextField field, String suffix) {
        if (slider == null || field == null) return rowY + 24;
        ModernUi.kvLabel(context, tr, label, valueX, rowY + 4, 1f);
        int sliderX = (int) valueX;
        int fieldX = x + width - 90;
        boolean inView = inClip(rowY, 16);
        slider.visible = inView;
        slider.setX(sliderX);
        slider.setY(rowY);
        slider.setWidth(Math.max(24, fieldX - sliderX - 10));
        slider.setHeight(16);
        field.setVisible(inView);
        field.setBounds(fieldX, rowY + 1, 44, 16);
        if (inView && suffix != null && !suffix.isEmpty()) {
            context.drawText(tr, Text.literal(suffix), fieldX + 47, rowY + 5, ModernUi.TEXT_SECONDARY, true);
        }
        // CS2 行底横线分隔（与显示子页同款）
        context.fill(x + 14, rowY + 22, x + width - 14, rowY + 23, CS_ROW_LINE);
        return rowY + 24;
    }

    // ==================== 子页：显示 ====================

    /** CS2 行式行高（含行底横线间隔） */
    private static final int CS_ROW_H = 26;
    /** CS2 行底分隔线颜色（半透明白） */
    private static final int CS_ROW_LINE = 0x30FFFFFF;

    /**
     * 【作用】显示子页（CS2 行式布局，图 3 风格）：每行 = 左标签 + 右侧值文字（无框，
     *         悬停/展开时画浅色底）+ ▼/▲ 箭头，行与行之间画横线分隔；
     *         展开的深色选项面板由 drawOptionList（全立即模式浮层）绘制。
     * 【被谁使用】主渲染按子页分发。仅客户端。
     * 参数：context 绘制上下文；tr 字体；x/width 内容区几何；valueX 值列起始 X；mouseX/mouseY 鼠标
     * 返回值：无
     */
    private void drawDisplay(DrawContext context, TextRenderer tr, int x, int y, int width,
                             float valueX, int mouseX, int mouseY) {
        int baseY = y - scrollOffset;
        int rowY = baseY + 6;

        // ---- 背景模糊模式行（CS2 行式：左标签 + 右值文字 ▼ + 行底横线）----
        rowY = drawDropdownRow(context, tr, x, width, rowY, mouseX, mouseY,
                LangUtil.trs("cssf.gui.settings.kv_blur"),
                (blurDropdownOpen ? "▲ " : "▼ ") + blurModeLabel(ClientConfig.getBlurMode()),
                blurDropdownOpen);
        blurDropdownRect = lastDropdownRect;
        rowY = drawDropdownRow(context, tr, x, width, rowY, mouseX, mouseY,
                LangUtil.trs("cssf.gui.settings.kv_ui_mode"),
                (uiModeDropdownOpen ? "▲ " : "▼ ") + uiModeLabel(ClientConfig.getUiMode()),
                uiModeDropdownOpen);
        uiModeDropdownRect = lastDropdownRect;
    }

    /**
     * 【作用】CS2 行式下拉行绘制助手：左标签（行左缘左对齐绘制，宽度自适应不截断——
     *         不使用 kvLabel 的值列右对齐锚点，避免标签位置被硬编码锚点截断）+ 右侧值文字
     *         （无边框，悬停/展开时浅色底）+ 箭头，行底画横线分隔；命中矩形记录到 lastDropdownRect。
     * 【被谁使用】drawDisplay（模糊模式/界面模式两行共用）。仅客户端。
     * 参数：context 绘制上下文；tr 字体；x/width 内容区几何；rowY 行顶；mouseX/mouseY 鼠标；
     *       label 左标签；valueText 值文字（含箭头前缀）；open 该行下拉是否展开
     * 返回值：下一行 Y
     */
    private int[] lastDropdownRect = null;

    private int drawDropdownRow(DrawContext context, TextRenderer tr, int x, int width, int rowY,
                                int mouseX, int mouseY, String label, String valueText, boolean open) {
        // 左标签：行左缘左对齐（CS2 图3 风格），文字完整显示
        context.drawText(tr, label, x + 14, rowY + 6, ModernUi.TEXT_SECONDARY, true);
        int valueW = tr.getWidth(valueText);
        int valueX = x + width - 14 - valueW;
        boolean hover = !open && ModernUi.inRect(mouseX, mouseY, valueX - 6, rowY, valueW + 14, CS_ROW_H);
        if (hover || open) {
            context.fill(valueX - 6, rowY + 1, x + width - 8, rowY + DROPDOWN_H + 3, 0x24FFFFFF);
        }
        context.drawText(tr, valueText, valueX, rowY + 5, ModernUi.TEXT_PRIMARY, false);
        // 行底横线（CS2 风格分隔线）
        context.fill(x + 14, rowY + DROPDOWN_H + 6, x + width - 14, rowY + DROPDOWN_H + 7, CS_ROW_LINE);
        lastDropdownRect = new int[]{valueX - 6, rowY, valueW + 14, DROPDOWN_H + 4};
        return rowY + CS_ROW_H;
    }

    /**
     * 【作用】绘制展开的下拉选项浮层（CS2 深色面板样式，图 3；模糊模式 / 界面模式共用，全立即模式）：
     *         先 context.draw() 全量提交批处理内容，再整体画一块深色不透明面板（右对齐于
     *         值文字下方）+ 每行选项文字直接写入 framebuffer（当前项白色加亮、悬停行浅色底）。
     *         矩形与文字的落屏顺序即代码顺序，物理上盖住一切先前内容，与批处理提交时序完全无关。
     * 【被谁使用】MatchMenuScreen#render（内容绘制与切页遮罩之后调用）。仅客户端。
     * 参数：context 绘制上下文；mouseX/mouseY 鼠标位置（选项悬停高亮）
     * 返回值：无
     */
    public void drawDropdownOverlay(DrawContext context, int mouseX, int mouseY) {
        if (blurDropdownOpen) {
            drawOptionList(context, mouseX, mouseY, blurDropdownRect, BLUR_OPTION_IDS,
                    ClientConfig.getBlurMode(), SettingsTabPanel::blurModeLabel);
        } else if (uiModeDropdownOpen) {
            drawOptionList(context, mouseX, mouseY, uiModeDropdownRect, UI_MODE_OPTION_IDS,
                    ClientConfig.getUiMode(), SettingsTabPanel::uiModeLabel);
        }
    }

    /**
     * 【作用】CS2 深色选项面板绘制（drawOptionList 的共用实现，模糊/界面模式同构）：
     *         整块深色不透明底 + 细描边 + 逐行选项（当前项白色文字，悬停行浅色底条）。
     * 【被谁使用】drawDropdownOverlay。仅客户端。
     */
    private void drawOptionList(DrawContext context, int mouseX, int mouseY, int[] r,
                                String[] ids, String current, java.util.function.UnaryOperator<String> labelFn) {
        if (r == null) return;
        TextRenderer tr = menu.font();
        // ① 全量提交批处理内容：framebuffer 上此刻是"已画好的全部下层内容"
        context.draw();
        int btnX = r[0];
        int btnY = r[1];
        int panelW = DROPDOWN_W + 24;
        int panelH = ids.length * DROPDOWN_H + 4;
        // 面板右缘对齐按钮右缘：向左展开（防溢出屏幕右侧）
        int rightEdge = btnX + r[2];
        int panelX = rightEdge - panelW;
        CssfUi.drawRoundedRect(panelX, btnY + r[3] + 2, panelX + panelW, btnY + r[3] + 2 + panelH, 3,
                0xF0141414, 0x55FFFFFF, 0.75f);
        // ③ 逐行选项文字直接写入 framebuffer（落屏在面板之后，物理浮于其上）
        for (int i = 0; i < ids.length; i++) {
            int optY = btnY + r[3] + 2 + 2 + i * DROPDOWN_H;
            boolean optHover = ModernUi.inRect(mouseX, mouseY, panelX, optY, panelW, DROPDOWN_H);
            boolean selected = ids[i].equals(current);
            if (optHover) {
                context.fill(panelX + 1, optY, panelX + panelW - 1, optY + DROPDOWN_H, 0x30FFFFFF);
            }
            CssfUi.drawTextImmediate(tr, labelFn.apply(ids[i]),
                    panelX + 8, optY + 4,
                    selected ? 0xFFFFFFFF : 0xFFAAAAAA, selected);
        }
    }

    /**
     * 【作用】展开选项面板的命中判定（mouseClicked 与 drawOptionList 面板几何共用）：
     *         面板右缘对齐按钮右缘向左展开（与 drawOptionList 同式），逐行判定命中选项序号。
     * 【被谁使用】mouseClicked（模糊/界面模式下拉共用）。仅客户端。
     * 参数：r 按钮命中矩形；optionCount 选项总数；mx/my 鼠标坐标
     * 返回值：命中的选项序号；未命中面板区域返回 null
     */
    private static Integer pickDropdownOption(int[] r, int optionCount, double mx, double my) {
        if (r == null) return null;
        int panelW = DROPDOWN_W + 24;
        int panelX = r[0] + r[2] - panelW;
        int panelTop = r[1] + r[3] + 2;
        for (int i = 0; i < optionCount; i++) {
            int optY = panelTop + 2 + i * DROPDOWN_H;
            if (ModernUi.inRect(mx, my, panelX, optY, panelW, DROPDOWN_H)) {
                return i;
            }
        }
        return null;
    }

    /** 模糊模式 ID → 显示名（未知值兜底"毛玻璃"）。 */
    private static String blurModeLabel(String mode) {        return switch (mode) {
            case ClientConfig.BLUR_GAUSSIAN -> LangUtil.trs("cssf.gui.settings.blur_gaussian");
            case ClientConfig.BLUR_BOX -> LangUtil.trs("cssf.gui.settings.blur_box");
            case ClientConfig.BLUR_MASK -> LangUtil.trs("cssf.gui.settings.blur_mask");
            case ClientConfig.BLUR_NONE -> LangUtil.trs("cssf.gui.settings.blur_none");
            default -> LangUtil.trs("cssf.gui.settings.blur_frosted");
        };
    }

    /** 界面模式 ID → 显示名（未知值兜底"深色"）。 */
    private static String uiModeLabel(String mode) {
        return ClientConfig.UI_MODE_LIGHT.equals(mode)
                ? LangUtil.trs("cssf.gui.settings.ui_mode_light")
                : LangUtil.trs("cssf.gui.settings.ui_mode_dark");
    }

    // ==================== 子页：关于 ====================

    private void drawAbout(DrawContext context, TextRenderer tr, int x, int y, int width, int mouseX, int mouseY) {
        int centerX = x + width / 2;
        int cy = y + 60;

        context.drawCenteredTextWithShadow(tr, Text.literal("Chocolate Server Shooter Framework"),
                centerX, cy, ModernUi.accent());
        cy += 18;
        context.drawCenteredTextWithShadow(tr, LangUtil.tr("cssf.gui.settings.about_version", cn.woshiikun_1145.mcmod.choco.cssf.client.ClientHandshakeState.getClientVersion()),
                centerX, cy, ModernUi.TEXT_SECONDARY);
        cy += 14;
        context.drawCenteredTextWithShadow(tr, LangUtil.tr("cssf.gui.settings.about_author"),
                centerX, cy, ModernUi.TEXT_SECONDARY);
        cy += 34;

        // 居中按钮组
        int bw = 150;
        ModernUi.button(context, tr, centerX - bw - 8, cy, bw, 20, LangUtil.trs("cssf.gui.settings.btn_repo"),
                ModernUi.inRect(mouseX, mouseY, centerX - bw - 8, cy, bw, 20), false);
        buttons.add(new Btn("aboutRepo", centerX - bw - 8, cy, bw, 20));
        ModernUi.button(context, tr, centerX + 8, cy, bw, 20, LangUtil.trs("cssf.gui.settings.btn_issue"),
                ModernUi.inRect(mouseX, mouseY, centerX + 8, cy, bw, 20), false);
        buttons.add(new Btn("aboutIssue", centerX + 8, cy, bw, 20));
        cy += 28;
        ModernUi.dangerButton(context, tr, centerX - bw / 2, cy, bw, 20, LangUtil.trs("cssf.gui.settings.btn_secret"),
                ModernUi.inRect(mouseX, mouseY, centerX - bw / 2, cy, bw, 20), false);
        buttons.add(new Btn("aboutSecret", centerX - bw / 2, cy, bw, 20));
    }

    // ==================== 交互 ====================

    /** 滚轮滚动（滚轮向下 = 查看下方内容）。 */
    public void scroll(double verticalAmount) {
        scrollOffset = (int) Math.max(0, Math.min(scrollOffset - verticalAmount * 20, lastMaxScroll));
    }

    /** 设置页点击命中：自绘输入框 → 模糊模式下拉框（展开时优先）→ 子导航 → 按钮命中表。 */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != 0) return false;

        // 自绘输入框优先命中（点框聚焦；点框外由宿主统一取消焦点）
        for (ModernTextField f : fields()) {
            if (f.mouseClicked(mouseX, mouseY, button)) return true;
        }

        // 模糊模式下拉框：展开时优先处理（点选项应用；点按钮/外部仅收起）
        if (blurDropdownOpen) {
            int[] r = blurDropdownRect;
            blurDropdownOpen = false;
            if (r != null) {
                Integer picked = pickDropdownOption(r, BLUR_OPTION_IDS.length, mouseX, mouseY);
                if (picked != null) {
                    ClientConfig.setBlurMode(BLUR_OPTION_IDS[picked]);
                    return true;
                }
                // 点在按钮上：仅收起并吞掉本次点击（防止穿透）
                if (ModernUi.inRect(mouseX, mouseY, r[0], r[1], r[2], r[3])) {
                    return true;
                }
            }
            // 点击下拉框外：仅收起，不吞掉点击（子导航等仍可正常交互）
        } else {
            int[] r = blurDropdownRect;
            if (r != null && ModernUi.inRect(mouseX, mouseY, r[0], r[1], r[2], r[3])) {
                // 收起状态下点按钮：展开选项列表（互斥：同屏一次只能展开一个下拉面板，类似战绩页排序下拉）
                blurDropdownOpen = true;
                uiModeDropdownOpen = false;
                return true;
            }
        }

        // 界面模式下拉框：与模糊模式下拉框同结构（展开时优先处理）
        if (uiModeDropdownOpen) {
            int[] r = uiModeDropdownRect;
            uiModeDropdownOpen = false;
            if (r != null) {
                Integer picked = pickDropdownOption(r, UI_MODE_OPTION_IDS.length, mouseX, mouseY);
                if (picked != null) {
                    ClientConfig.setUiMode(UI_MODE_OPTION_IDS[picked]);
                    return true;
                }
                // 点在按钮上：仅收起并吞掉本次点击（防止穿透）
                if (ModernUi.inRect(mouseX, mouseY, r[0], r[1], r[2], r[3])) {
                    return true;
                }
            }
            // 点击下拉框外：仅收起，不吞掉点击（子导航等仍可正常交互）
        } else {
            int[] r = uiModeDropdownRect;
            if (r != null && ModernUi.inRect(mouseX, mouseY, r[0], r[1], r[2], r[3])) {
                // 收起状态下点按钮：展开选项列表（互斥：同屏一次只能展开一个下拉面板）
                uiModeDropdownOpen = true;
                blurDropdownOpen = false;
                return true;
            }
        }

        for (int i = 0; i < subNavRects.size(); i++) {
            int[] r = subNavRects.get(i);
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                if (subTab != i) {
                    subTab = i;
                    scrollOffset = 0;
                    // 子页切换动画：新内容滑入渐显（同时收起下拉框与输入框焦点，防跨子页残留）
                    subAnim.restart();
                    blurDropdownOpen = false;
                    uiModeDropdownOpen = false;
                    ModernTextField.clearFocus();
                    hideWidgets();
                }
                return true;
            }
        }
        for (Btn b : buttons) {
            if (mouseX >= b.x && mouseX <= b.x + b.w && mouseY >= b.y && mouseY <= b.y + b.h) {
                handleAction(b.id);
                return true;
            }
        }
        return false;
    }

    /** 本面板全部自绘输入框（非 null 项；字段路由/浮层渲染共用）。 */
    private List<ModernTextField> fields() {
        List<ModernTextField> list = new ArrayList<>();
        if (soundVolumeField != null) list.add(soundVolumeField);
        if (musicVolumeField != null) list.add(musicVolumeField);
        if (threadsField != null) list.add(threadsField);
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

    /** 模组仓库地址（关于页"仓库/问题反馈"按钮与 README 共用）。 */
    private static final String REPO_URL = "https://github.com/woshiikun1145/ChocolateServerShooterFramework";

    /** 按钮动作：关于页外链/彩蛋（模糊模式已改为下拉框直接处理，不再走按钮命中表）。 */
    private void handleAction(String id) {
        if (id.equals("aboutRepo")) {
            MatchMenuScreen.openUrl(REPO_URL);
        } else if (id.equals("aboutIssue")) {
            MatchMenuScreen.openUrl(REPO_URL + "/issues");
        } else if (id.equals("aboutSecret")) {
            MatchMenuScreen.triggerSecretAction();
        }
    }

    /** 行是否在当前可视裁剪区内（Screen children 滚出可视区必须隐藏，防隐形控件残留）。 */
    private boolean inClip(float y, int height) {
        return y >= clipTop && y + height <= clipBottom;
    }

    /**
     * 区间整数滑块：内部值域 0~1 线性映射 [min, max]，拖动时经回调上报四舍五入后的整数值；
     * 后缀（如 "%"）仅用于滑块文案展示。设置页即时生效，回调直接写配置，无草稿去重需求。
     */
    private static final class RangedSlider extends SliderWidget {
        private final double min;
        private final double max;
        private final String suffix;
        private final DoubleConsumer onValue;

        private RangedSlider(double min, double max, String suffix, double initialValue, DoubleConsumer onValue) {
            super(0, 0, 120, 16, Text.literal(""), clamp01((initialValue - min) / (max - min)));
            this.min = min;
            this.max = max;
            this.suffix = suffix == null ? "" : suffix;
            this.onValue = onValue;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Text.literal(displayValue() + suffix));
        }

        @Override
        protected void applyValue() {
            onValue.accept(currentValue());
        }

        private double currentValue() {
            return Math.round(min + this.value * (max - min));
        }

        private String displayValue() {
            return String.valueOf((long) currentValue());
        }

        /** 由输入框反向同步滑块位置（不触发 applyValue，避免回调回路）。 */
        private void setValue(double v) {
            double nv = clamp01((v - min) / (max - min));
            if (Math.abs(nv - this.value) < 1e-6) return;
            this.value = nv;
            updateMessage();
        }

        private static double clamp01(double v) {
            return Math.max(0.0, Math.min(1.0, v));
        }
    }
}
