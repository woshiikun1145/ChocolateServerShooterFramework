package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicIndex;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicPlayer;
import cn.woshiikun_1145.mcmod.choco.cssf.client.network.ClientNetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.UiAnimation;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder.CardTexture;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.FaceImageCache.FaceCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.ToastManager;
import cn.woshiikun_1145.mcmod.choco.cssf.data.PlayerProfile;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.SetFacePayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.SetMvpMusicPayload;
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
import java.util.List;

/**
 * 【作用】主菜单"个性化"标签页面板：顶部子导航（外观 | 头像 | MVP音乐），
 *         经典键值对布局（左侧类别名右对齐 + 右侧控件，右缘严格对齐），
 *         右下角固定操作闭环三按钮——恢复到默认设置 / 放弃调整 / 应用更改。
 *         编辑采用"暂存-应用"模式：全部改动先写入草稿（不落盘不发包），
 *         仅"应用更改"一次性写入客户端配置并提交服务端档案（头像绑定 / MVP 音乐选择）；
 *         "放弃调整"回滚草稿；"恢复到默认设置"重置当前子页全部项（草稿级，仍需应用）。
 * 子页内容：外观 = 界面主题色（预设色板 + 自定义 HEX）；头像 = QQ/B站账号绑定与预览；
 *         MVP音乐 = 曲目清单（卡片式两列网格，分页/试听/选择草稿/重新下载缓存）。
 *         （原"控制/关于"子页已独立迁移至"设置"标签页 SettingsTabPanel。）
 * 【被谁使用】仅 MatchMenuScreen 使用（initWidgets/onShow/draw/mouseClicked/disposeWidgets/scroll）。
 */
@Environment(EnvType.CLIENT)
public class PersonalizeTabPanel {

    // ==================== 子页定义 ====================
    private static final int SUB_APPEARANCE = 0;
    private static final int SUB_AVATAR = 1;
    private static final int SUB_MUSIC = 2;
    private static final String[] SUB_LABELS = {"cssf.gui.personalize.subnav_appearance", "cssf.gui.personalize.subnav_avatar", "cssf.gui.personalize.subnav_music"};

    /** 预设主题色板（6 位 hex RGB），首项为模组默认橙 */
    private static final String[] PRESET_COLORS = {
            "FFAA00", "FF5555", "FF69B4", "55FF55", "55FFFF", "5555FF", "FFD700", "FFFFFF"
    };

    /** MVP 音乐列表页码（每页 6 条，2 列卡片 × 3 行） */
    private static final int MUSIC_PAGE_SIZE = 6;
    /** 键值对行的值列起点 X（相对内容区左缘）：所有控件右缘经各自右对齐规则对齐到该列 */
    private static final int VALUE_X = 150;

    private final MatchMenuScreen menu;

    /** 当前子页 */
    private int subTab = SUB_APPEARANCE;
    /** 子页切换动画（内容滑入渐显，与主菜单标签页切换同款） */
    private final UiAnimation subAnim = new UiAnimation(130);
    /** 子导航命中矩形（每帧重算） */
    private final List<int[]> subNavRects = new ArrayList<>();
    /** 子导航下划线滑动动画状态（中心 X / 宽度向选中子页平滑过渡，与主菜单导航同款） */
    private float subUnderlineX = 0f;
    private float subUnderlineW = 0f;
    private long subUnderlineLastMs = 0;

    // ==================== 草稿（暂存-应用闭环） ====================
    /** 草稿主题色（6 位 hex RGB） */
    private String draftTheme = ClientConfig.DEFAULT_THEME_COLOR;
    /** 草稿头像绑定：null = 未改动；"" = 清除绑定；"qq"/"bili" = 绑定对应平台（draftAvatarId 携带账号） */
    private String draftAvatarType = null;
    private String draftAvatarId = "";
    /** 草稿 MVP 音乐选择：null = 未改动；"" = 清除选择；其余 = music_name */
    private String draftMusicName = null;

    // ==================== 控件（Screen children，由面板控制可见/位置） ====================
    private ModernTextField hexField;
    private ModernTextField idField;

    /** 头像预览平台（草稿选择："qq"/"bili"） */
    private String previewType = "qq";
    /** 待预览绑定（"预览"按钮写入；预览框优先展示并按此触发头像下载，暂存/放弃时清除） */
    private String pendingPreviewType = "";
    private String pendingPreviewId = "";

    /** MVP 音乐列表页码 */
    private int musicPage = 0;

    /** 状态提示行（含 § 色号；5 秒后自动消失） */
    private String statusMsg = "";
    private long statusMsgAt = 0;

    /** 滚动偏移与滚动范围（每帧按内容高度钳制） */
    private int scrollOffset = 0;
    private int lastMaxScroll = 0;
    private int clipTop = Integer.MIN_VALUE;
    private int clipBottom = Integer.MAX_VALUE;

    /** 本帧绘制的按钮命中表 */
    private final List<Btn> buttons = new ArrayList<>();
    private record Btn(String id, float x, float y, float w, float h) {}

    public PersonalizeTabPanel(MatchMenuScreen menu) {
        this.menu = menu;
    }

    /**
     * 【作用】切到个性化页时调用：请求自己的档案（回显头像绑定与已选 MVP 音乐）并重载草稿、
     *         加载曲目清单。
     * 【被谁使用】MatchMenuScreen#selectTab。
     */
    public void onShow() {
        try {
            ClientPlayNetworking.send(new MatchActionPayload(MatchActionPayload.ActionType.REQUEST_PROFILE, "", 0, ""));
        } catch (Exception ignored) {
            // 未握手/未连接时发送失败：忽略，页面仍可展示本地缓存
        }
        reloadDraft();
        MvpMusicIndex.ensureLoaded(ConfigDataCache.getInstance().getGlobalConfig().getMvpMusicUrl());
    }

    // ==================== 草稿 ====================

    /** 以当前生效值重建草稿（初始化/放弃调整时调用）。 */
    private void reloadDraft() {
        draftTheme = ClientConfig.getThemeColor();
        draftAvatarType = null;
        draftAvatarId = "";
        draftMusicName = null;
        // 控件回显草稿值
        if (hexField != null) hexField.setText(draftTheme);
        if (idField != null) {
            String type = FaceCache.hasOwn() ? FaceCache.getOwnType() : previewType;
            idField.setText(FaceCache.hasOwn() ? FaceCache.getOwnId() : "");
            previewType = "bili".equals(type) ? "bili" : "qq";
        }
    }

    /** 是否存在未应用的改动（决定"应用更改"按钮的主题色高亮）。 */
    private boolean isDirty() {
        if (!draftTheme.equalsIgnoreCase(ClientConfig.getThemeColor())) return true;
        if (draftAvatarType != null) return true;
        if (draftMusicName != null) return true;
        return false;
    }

    // ==================== 控件初始化 ====================

    /** 由 MatchMenuScreen.init() 调用（窗口尺寸变化时重建）；先置空旧控件。 */
    public void initWidgets() {
        if (hexField != null) disposeWidgets();
        hexField = makeField("RRGGBB");
        hexField.setMaxLength(6);
        // HEX 只能是 6 位十六进制：过滤非十六进制字符（键入/粘贴统一生效），上限 6 由 maxLength 保证
        hexField.setInputFilter(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'));
        // 自定义 HEX 输入监听：1~6 位十六进制实时写入草稿——不足 6 位时在末尾补 0
        // 使其成为合法 6 位色值（如 66CCF → 66CCF0、99BE → 99BE00）；输入框内容保持
        // 原样不回写（避免补位字符打断继续输入），实际应用的色值以补零后为准。
        // 与已保存主题色不同时给出暂存提示（reloadDraft 回显相同值不提示）
        // 【修改】注册时机后移至初值回显与 reloadDraft 之后：此前先挂 listener 再用字段
        //        初值（默认色）setText，程序赋值被 listener 当成用户修改——已保存主题色
        //        ≠ 默认色时误报"已暂存主题色"（status 保留 5 秒，恰逢切换子页时可见，
        //        表现为"没改主题色却出现暂存提示"）
        idField = makeField(LangUtil.trs("cssf.gui.personalize.id_hint"));
        idField.setMaxLength(PlayerProfile.MAX_AVATAR_ID_LENGTH);

        hexField.setText(draftTheme);
        reloadDraft();
        hexField.setChangedListener(s -> {
            String t = s.trim();
            if (!t.isEmpty() && t.matches("[0-9a-fA-F]{1,6}")) {
                draftTheme = (t + "000000").substring(0, 6).toUpperCase();
                if (!draftTheme.equalsIgnoreCase(ClientConfig.getThemeColor())) {
                    setStatus(LangUtil.trs("cssf.gui.personalize.status_theme_staged_hex", draftTheme));
                }
            }
        });
    }

    /** 创建自绘文本输入框（可见性/几何由绘制流程每帧指定，渲染经宿主浮层统一执行）。 */
    private ModernTextField makeField(String hint) {
        ModernTextField field = new ModernTextField(hint);
        field.setVisible(false);
        return field;
    }

    /**
     * 离开个性化页时清理输入框：清空账号 ID 输入、丢弃全部未应用草稿
     * （主题色/头像绑定/MVP 音乐选择回滚为当前生效值）。
     */
    public void clearInputs() {
        if (idField != null) {
            idField.setText("");
        }
        pendingPreviewType = "";
        pendingPreviewId = "";
        reloadDraft();
    }

    /** 界面退出时置空全部自绘输入框。 */
    public void disposeWidgets() {
        ModernTextField.clearFocus();
        hexField = null;
        idField = null;
        scrollOffset = 0;
    }

    // ==================== 绘制 ====================

    /**
     * 个性化页主渲染：顶部子导航 → 按子页分发内容（键值对布局）→
     * 右下角固定操作闭环三按钮（恢复到默认设置 / 放弃调整 / 应用更改）。
     */
    public void draw(DrawContext context, int x, int y, int width, int height, int mouseX, int mouseY) {
        TextRenderer tr = menu.font();
        buttons.clear();
        subNavRects.clear();
        if (hexField == null) return; // 控件已被摘除（界面退出流程），等待 initWidgets 重建
        // 每帧先全部置隐藏，再由各子页绘制流程按可视区重新置显（防切子页后残留）
        hexField.setVisible(false);
        idField.setVisible(false);

        long now = System.currentTimeMillis();
        if (!statusMsg.isEmpty() && now - statusMsgAt > 5000) statusMsg = "";

        // ===== 顶部子导航（居中排布，样式与主导航一致） =====
        drawSubNav(context, tr, x, y, width, mouseX, mouseY);

        // ===== 内容区（子导航下方，底部留出闭环按钮行；切子页时内容滑入 + 渐显） =====
        int contentY = y + 30;
        int contentH = height - 30 - 34;
        float ease = ModernUi.easeOutCubic(subAnim.progress());
        int slide = (int) ((1f - ease) * 18);
        int drawX = x + slide;
        float valueX = drawX + VALUE_X;

        // 记录内容区裁剪范围（Screen children 滚出可视区自动隐藏，防隐形控件残留）
        clipTop = contentY;
        clipBottom = contentY + contentH;

        context.enableScissor(x, contentY, x + width, contentY + contentH);
        switch (subTab) {
            case SUB_APPEARANCE -> drawAppearance(context, tr, drawX, contentY, width, valueX, mouseX, mouseY);
            case SUB_AVATAR -> drawAvatar(context, tr, drawX, contentY, width, valueX, mouseX, mouseY);
            case SUB_MUSIC -> drawMusic(context, tr, drawX, contentY, width, valueX, mouseX, mouseY);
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

        // ===== 右下角固定操作闭环 =====
        drawClosureButtons(context, tr, x, y + height, width, mouseX, mouseY);

        // 滚动范围钳制
        lastMaxScroll = Math.max(0, contentHeightOfSubTab() - contentH + 6);
        if (scrollOffset > lastMaxScroll) scrollOffset = lastMaxScroll;
        if (scrollOffset < 0) scrollOffset = 0;
    }

    /** 子页内容估算高度（滚动范围用；与各 drawXxx 的实际布局一致）。 */
    private int contentHeightOfSubTab() {
        return switch (subTab) {
            case SUB_APPEARANCE -> 130;
            case SUB_AVATAR -> 190;
            case SUB_MUSIC -> 60 + (MUSIC_PAGE_SIZE / 2) * 52 + 40;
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

    /** 右下角操作闭环：恢复到默认设置 / 放弃调整 / 应用更改（有改动时主题色高亮）。 */
    private void drawClosureButtons(DrawContext context, TextRenderer tr, int x, int bottomY, int width, int mouseX, int mouseY) {
        int h = 20;
        int btnY = bottomY - h - 8;
        boolean dirty = isDirty();

        // 自右向左排布
        int applyW = 76;
        int discardW = 76;
        int resetW = 104;
        int applyX = x + width - applyW - 4;
        int discardX = applyX - discardW - 8;
        int resetX = discardX - resetW - 8;

        ModernUi.button(context, tr, resetX, btnY, resetW, h, LangUtil.trs("cssf.gui.personalize.btn_reset"),
                ModernUi.inRect(mouseX, mouseY, resetX, btnY, resetW, h), false);
        buttons.add(new Btn("reset", resetX, btnY, resetW, h));

        ModernUi.button(context, tr, discardX, btnY, discardW, h, LangUtil.trs("cssf.gui.personalize.btn_discard"),
                ModernUi.inRect(mouseX, mouseY, discardX, btnY, discardW, h), !dirty);
        if (dirty) buttons.add(new Btn("discard", discardX, btnY, discardW, h));

        boolean applyHover = ModernUi.inRect(mouseX, mouseY, applyX, btnY, applyW, h);
        if (dirty) {
            ModernUi.accentButton(context, tr, applyX, btnY, applyW, h, LangUtil.trs("cssf.gui.personalize.btn_apply"), applyHover, false);
            buttons.add(new Btn("apply", applyX, btnY, applyW, h));
        } else {
            ModernUi.button(context, tr, applyX, btnY, applyW, h, LangUtil.trs("cssf.gui.personalize.btn_apply"), applyHover, true);
        }
    }

    // ==================== 子页：外观（主题色） ====================

    private void drawAppearance(DrawContext context, TextRenderer tr, int x, int y, int width,
                                float valueX, int mouseX, int mouseY) {
        int baseY = y - scrollOffset;
        int rowY = baseY + 6;

        // 预设色板（键值对行：左标签，右值 = 色板一排）
        ModernUi.kvLabel(context, tr, LangUtil.trs("cssf.gui.personalize.kv_theme"), valueX, rowY + 4, 1f);
        int swatchX = (int) valueX;
        for (String hex : PRESET_COLORS) {
            int rgb = (int) (0xFF000000L | Long.parseLong(hex, 16));
            context.fill(swatchX, rowY, swatchX + 22, rowY + 22, rgb);
            boolean selected = hex.equalsIgnoreCase(draftTheme);
            context.drawBorder(swatchX, rowY, 22, 22, selected ? ModernUi.SELECTED : ModernUi.CARD_BORDER);
            if (selected) {
                context.drawBorder(swatchX - 1, rowY - 1, 24, 24, 0x88FFFFFF);
            }
            buttons.add(new Btn("swatch:" + hex, swatchX, rowY, 22, 22));
            swatchX += 30;
        }
        rowY += 34;

        // 自定义 HEX（键值对行）
        ModernUi.kvLabel(context, tr, LangUtil.trs("cssf.gui.personalize.kv_custom_hex"), valueX, rowY + 4, 1f);
        if (hexField != null) {
            hexField.setVisible(inClip(rowY, 16));
            hexField.setBounds((int) valueX, rowY, 70, 16);
        }
        rowY += 24;
        context.drawText(tr, LangUtil.tr("cssf.gui.personalize.hint_theme_apply"),
                x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
    }

    // ==================== 子页：头像 ====================

    private void drawAvatar(DrawContext context, TextRenderer tr, int x, int y, int width,
                            float valueX, int mouseX, int mouseY) {
        int baseY = y - scrollOffset;
        int rowY = baseY + 6;
        int previewSize = 56;

        // 头像预览（键值对行：左标签，右值 = 预览框 + 绑定控件区）
        ModernUi.kvLabel(context, tr, LangUtil.trs("cssf.gui.personalize.kv_avatar"), valueX, rowY + 4, 1f);

        // 预览框展示优先级：待预览绑定（"预览"按钮写入，按此触发头像下载）> 草稿绑定 > 服务端已保存绑定
        String type;
        String id;
        if (!pendingPreviewType.isEmpty()) {
            type = pendingPreviewType;
            id = pendingPreviewId;
        } else if (draftAvatarType != null) {
            type = draftAvatarType.isEmpty() ? "" : draftAvatarType;
            id = draftAvatarId;
        } else {
            type = FaceCache.getOwnType();
            id = FaceCache.getOwnId();
        }
        drawFacePreview(context, tr, (int) valueX, rowY, previewSize, type, id);

        // 平台选择 + 账号输入 + 预览/保存按钮（预览框右侧）
        float colX = valueX + previewSize + 14;
        float rightEdge = x + width - 14;
        float pw = 64;
        boolean qqSel = previewType.equals("qq");
        boolean biliSel = previewType.equals("bili");
        ModernUi.button(context, tr, colX, rowY, pw, 18, qqSel ? "✔ QQ" : "QQ", qqSel, false);
        buttons.add(new Btn("type:qq", colX, rowY, pw, 18));
        ModernUi.button(context, tr, colX + pw + 6, rowY, pw + 20, 18, biliSel ? LangUtil.trs("cssf.gui.personalize.btn_bili_selected") : LangUtil.trs("cssf.gui.personalize.btn_bili"), biliSel, false);
        buttons.add(new Btn("type:bili", colX + pw + 6, rowY, pw + 20, 18));

        if (idField != null) {
            idField.setVisible(inClip(rowY + 26, 16));
            idField.setBounds((int) colX, rowY + 26, (int) (rightEdge - colX - 96), 16);
        }
        ModernUi.button(context, tr, rightEdge - 46, rowY + 25, 46, 18, LangUtil.trs("cssf.gui.personalize.btn_preview"),
                ModernUi.inRect(mouseX, mouseY, rightEdge - 46, rowY + 25, 46, 18), false);
        buttons.add(new Btn("preview", rightEdge - 46, rowY + 25, 46, 18));
        ModernUi.accentButton(context, tr, rightEdge - 46, rowY + 49, 46, 18, LangUtil.trs("cssf.gui.personalize.btn_stage"),
                ModernUi.inRect(mouseX, mouseY, rightEdge - 46, rowY + 49, 46, 18), false);
        buttons.add(new Btn("save", rightEdge - 46, rowY + 49, 46, 18));

        if (!statusMsg.isEmpty()) {
            context.drawText(tr, Text.literal(statusMsg), (int) colX, rowY + 72, ModernUi.TEXT_PRIMARY, true);
        }
        rowY += previewSize + 24;

        context.drawText(tr, LangUtil.tr("cssf.gui.personalize.hint_avatar_save_1")
                , x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
        rowY += 11;
        context.drawText(tr, LangUtil.tr("cssf.gui.personalize.hint_avatar_save_2"),
                x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
    }

    // 头像预览框：深色底 + 边框 + 纹理（按绑定自行获取；未加载时占位）
    private void drawFacePreview(DrawContext context, TextRenderer tr, int x, int y, int size, String type, String id) {
        context.fill(x, y, x + size, y + size, 0xFF111111);
        CardTexture tex = FaceImageCache.getTexture(type, id);
        if (tex != null) {
            context.drawTexture(tex.id(), x, y, size, size,
                    0f, 0f, tex.width(), tex.height(), tex.width(), tex.height());
        } else if (type == null || type.isEmpty()) {
            context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.gui.personalize.face_empty"), x + size / 2, y + size / 2 - 4, 0xFFFFFF);
        }
        context.drawBorder(x, y, size, size, ModernUi.CARD_BORDER);
    }

    // ==================== 子页：MVP 音乐（卡片式两列网格） ====================

    private void drawMusic(DrawContext context, TextRenderer tr, int x, int y, int width,
                           float valueX, int mouseX, int mouseY) {
        int baseY = y - scrollOffset;
        int rowY = baseY + 6;

        // 顶部操作行：停止试听 / 刷新列表 / 重新下载缓存
        float rightEdge = x + width - 14;
        float btnW = 88;
        ModernUi.button(context, tr, rightEdge - btnW, rowY - 2, btnW, 18, LangUtil.trs("cssf.gui.personalize.btn_redownload"),
                ModernUi.inRect(mouseX, mouseY, rightEdge - btnW, rowY - 2, btnW, 18),
                !MvpMusicIndex.isLoading() && MvpMusicIndex.getTracks().isEmpty());
        buttons.add(new Btn("musicRedownload", rightEdge - btnW, rowY - 2, btnW, 18));
        ModernUi.button(context, tr, rightEdge - btnW * 2 - 8, rowY - 2, btnW, 18, LangUtil.trs("cssf.gui.personalize.btn_reload"),
                ModernUi.inRect(mouseX, mouseY, rightEdge - btnW * 2 - 8, rowY - 2, btnW, 18), false);
        buttons.add(new Btn("musicReload", rightEdge - btnW * 2 - 8, rowY - 2, btnW, 18));
        ModernUi.button(context, tr, rightEdge - btnW * 3 - 16, rowY - 2, btnW, 18, LangUtil.trs("cssf.gui.personalize.btn_stop_preview"),
                ModernUi.inRect(mouseX, mouseY, rightEdge - btnW * 3 - 16, rowY - 2, btnW, 18),
                !MvpMusicPlayer.isPlaying());
        buttons.add(new Btn("musicStop", rightEdge - btnW * 3 - 16, rowY - 2, btnW, 18));
        rowY += 24;

        // 当前选择（草稿）
        PlayerProfile profile = ClientNetworkHandler.PlayerProfileCache.getInstance().getProfile();
        String applied = profile == null ? "" : profile.getMvpMusicName();
        String current = draftMusicName != null ? draftMusicName : applied;
        ModernUi.kvLabel(context, tr, LangUtil.trs("cssf.gui.personalize.kv_current"), valueX, rowY, 1f);
        String currentLabel = current.isEmpty() ? LangUtil.trs("cssf.gui.personalize.music_none")
                : ("§a" + trackDisplayByName(current));
        ModernUi.kvValue(context, tr, currentLabel, valueX, rowY, 0, 1f);
        rowY += 20;

        // 曲目清单（每页 6 条，2 列卡片）
        List<MvpMusicIndex.Track> tracks = MvpMusicIndex.getTracks();
        int pageCount = Math.max(1, (tracks.size() + MUSIC_PAGE_SIZE - 1) / MUSIC_PAGE_SIZE);
        if (musicPage >= pageCount) musicPage = pageCount - 1;
        if (musicPage < 0) musicPage = 0;

        if (tracks.isEmpty()) {
            String tip = MvpMusicIndex.isLoading()
                    ? LangUtil.trs("cssf.gui.personalize.music_loading")
                    : MvpMusicIndex.getError().isEmpty()
                    ? LangUtil.trs("cssf.gui.personalize.music_empty")
                    : LangUtil.trs("cssf.gui.personalize.music_error");
            for (net.minecraft.text.OrderedText line : tr.wrapLines(Text.literal(tip), Math.max(40, width - 40))) {
                context.drawText(tr, line, x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_PRIMARY, 1f), true);
                rowY += 11;
            }
            return;
        }

        int cols = 2;
        int cardGap = 10;
        int cardH = 46;
        int cardW = (width - 16 - cardGap * (cols - 1)) / cols;
        int from = musicPage * MUSIC_PAGE_SIZE;
        int to = Math.min(tracks.size(), from + MUSIC_PAGE_SIZE);
        for (int i = from; i < to; i++) {
            MvpMusicIndex.Track track = tracks.get(i);
            int slot = i - from;
            int col = slot % cols;
            int row = slot / cols;
            int cardX = x + 8 + col * (cardW + cardGap);
            int cardY = rowY + row * (cardH + cardGap);
            drawMusicCard(context, tr, track, i, cardX, cardY, cardW, cardH,
                    track.musicName().equals(current), mouseX, mouseY);
        }
        int rows = (to - from + cols - 1) / cols;
        rowY += rows * (cardH + cardGap);

        // 翻页（仅多页时）
        if (pageCount > 1) {
            ModernUi.button(context, tr, x + 14, rowY, 56, 16, LangUtil.trs("cssf.gui.personalize.btn_prev"),
                    ModernUi.inRect(mouseX, mouseY, x + 14, rowY, 56, 16), musicPage <= 0);
            if (musicPage > 0) buttons.add(new Btn("musicPrev", x + 14, rowY, 56, 16));
            ModernUi.button(context, tr, x + 76, rowY, 56, 16, LangUtil.trs("cssf.gui.personalize.btn_next"),
                    ModernUi.inRect(mouseX, mouseY, x + 76, rowY, 56, 16), musicPage >= pageCount - 1);
            if (musicPage + 1 < pageCount) buttons.add(new Btn("musicNext", x + 76, rowY, 56, 16));
            context.drawText(tr, Text.literal((musicPage + 1) + "/" + pageCount), x + 140, rowY + 4,
                    ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
            rowY += 22;
        }

        // 状态区：预下载提示 + 操作提示
        if (MvpMusicCache.isPrefetching()) {
            context.drawText(tr, LangUtil.tr("cssf.gui.personalize.prefetching"),
                    x + 14, rowY, ModernUi.withAlpha(ModernUi.TEXT_SECONDARY, 1f), true);
            rowY += 12;
        }
        if (!statusMsg.isEmpty()) {
            context.drawText(tr, Text.literal(statusMsg), x + 14, rowY, ModernUi.TEXT_PRIMARY, true);
        }
    }

    /** 单张曲目卡片：左图标 + 曲名（超宽循环滚动）/作者两行 + 右侧"选择/试听"两枚小按钮；选中卡主题色边框。 */
    private void drawMusicCard(DrawContext context, TextRenderer tr, MvpMusicIndex.Track track, int index,
                               int cardX, int cardY, int cardW, int cardH, boolean selected,
                               int mouseX, int mouseY) {
        boolean hovered = ModernUi.inRect(mouseX, mouseY, cardX, cardY, cardW, cardH);
        // 卡片底：普通卡默认边框；选中卡主题色描边 + 悬停提亮
        CssfUi.drawRoundedRect(cardX, cardY, cardX + cardW, cardY + cardH, 5,
                hovered || selected ? ModernUi.CARD_BG_HOVER : ModernUi.CARD_BG,
                selected ? ModernUi.withAlpha(ModernUi.accent(), 1f) : ModernUi.CARD_BORDER,
                selected ? 1f : 0.5f);

        // 图标（优先读 cover/ 磁盘缓存；未下载完成时留空占位）
        CardTexture icon = MvpMusicCache.iconTexture(track);
        if (icon != null) {
            context.drawTexture(icon.id(), cardX + 7, cardY + 7, 32, 32,
                    0f, 0f, icon.width(), icon.height(), icon.width(), icon.height());
        } else {
            context.fill(cardX + 7, cardY + 7, cardX + 39, cardY + 39, 0xFF222222);
            context.drawBorder(cardX + 7, cardY + 7, 32, 32, ModernUi.CARD_BORDER);
        }

        // 右侧按钮列（选择/已选 + 试听）
        int btnW = 44;
        int btnX = cardX + cardW - btnW - 8;
        ModernUi.button(context, tr, btnX, cardY + 7, btnW, 16, selected ? LangUtil.trs("cssf.gui.personalize.btn_selected") : LangUtil.trs("cssf.gui.personalize.btn_select"),
                ModernUi.inRect(mouseX, mouseY, btnX, cardY + 7, btnW, 16), false);
        buttons.add(new Btn("select:" + index, btnX, cardY + 7, btnW, 16));
        ModernUi.button(context, tr, btnX, cardY + 25, btnW, 16, LangUtil.trs("cssf.gui.personalize.btn_preview_music"),
                ModernUi.inRect(mouseX, mouseY, btnX, cardY + 25, btnW, 16), false);
        buttons.add(new Btn("preview:" + index, btnX, cardY + 25, btnW, 16));

        // 文本区：曲名（超宽向左循环滚动 marquee）+ 作者
        int textX = cardX + 46;
        int textW = cardW - 46 - (btnW + 16) - 4;
        String title = (selected ? "§a" : "§f") + track.musicName();
        int fullW = tr.getWidth(title);
        if (fullW > textW) {
            // 曲名放不下：向左循环滚动显示（marquee）
            int period = fullW + 24;
            int shift = (int) ((System.currentTimeMillis() / 40) % period);
            context.enableScissor(textX, cardY + 6, textX + textW, cardY + 20);
            context.drawText(tr, title, textX - shift, cardY + 8, 0xFFFFFF, true);
            context.drawText(tr, title, textX - shift + period, cardY + 8, 0xFFFFFF, true);
            context.disableScissor();
        } else {
            context.drawText(tr, title, textX, cardY + 8, 0xFFFFFF, true);
        }
        String author = track.author().isEmpty() ? LangUtil.trs("cssf.gui.personalize.unknown_author") : track.author();
        context.drawText(tr, Text.literal("§8" + tr.trimToWidth(author, textW)), textX, cardY + 26,
                ModernUi.withAlpha(ModernUi.TEXT_FADED, 1f), true);
    }

    /** 按 music_name 查曲目显示名（找不到回退原名）。 */
    private String trackDisplayByName(String musicName) {
        for (MvpMusicIndex.Track t : MvpMusicIndex.getTracks()) {
            if (t.musicName().equals(musicName)) return t.display();
        }
        return musicName;
    }

    // ==================== 交互 ====================

    /** 滚轮滚动（滚轮向下 = 查看下方内容）。 */
    public void scroll(double verticalAmount) {
        scrollOffset = (int) Math.max(0, Math.min(scrollOffset - verticalAmount * 20, lastMaxScroll));
    }

    /** 个性化页点击命中：自绘输入框 → 子导航 → 按钮/色板命中表。 */
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button != 0) return false;
        for (ModernTextField f : fields()) {
            if (f.mouseClicked(mouseX, mouseY, button)) return true;
        }
        for (int i = 0; i < subNavRects.size(); i++) {
            int[] r = subNavRects.get(i);
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                if (subTab != i) {
                    subTab = i;
                    scrollOffset = 0;
                    // 子页切换动画：新内容滑入渐显（同时收起输入框焦点）
                    subAnim.restart();
                    ModernTextField.clearFocus();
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
        if (hexField != null) list.add(hexField);
        if (idField != null) list.add(idField);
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

    /** 按钮动作：草稿编辑（色板/HEX/平台/预览/暂存/选择曲目）与闭环操作（重置/放弃/应用）。 */
    private void handleAction(String id) {
        if (id.startsWith("swatch:")) {
            draftTheme = id.substring(7);
            if (hexField != null) hexField.setText(draftTheme);
            setStatus(LangUtil.trs("cssf.gui.personalize.status_theme_staged"));
        } else if (id.startsWith("type:")) {
            previewType = id.substring(5);
        } else if (id.equals("preview")) {
            // 预览：校验通过后写入待预览绑定（预览框按此触发 FaceImageCache 异步下载并展示）
            String value = idField != null ? idField.getText().trim() : "";
            String err = PlayerProfile.validateAvatarBinding(previewType, value);
            if (err != null) {
                setStatus(err);
                return;
            }
            pendingPreviewType = previewType;
            pendingPreviewId = value;
            setStatus(LangUtil.trs("cssf.gui.personalize.status_preview_loading"));
        } else if (id.equals("save")) {
            // 暂存头像绑定（草稿；应用更改时才发包）
            String value = idField != null ? idField.getText().trim() : "";
            String err = PlayerProfile.validateAvatarBinding(previewType, value);
            if (err != null) {
                setStatus(err);
                return;
            }
            draftAvatarType = previewType;
            draftAvatarId = value;
            // 暂存后预览使命完成：清除待预览绑定（预览框回落到草稿绑定）
            pendingPreviewType = "";
            pendingPreviewId = "";
            setStatus(LangUtil.trs("cssf.gui.personalize.status_avatar_staged"));
        } else if (id.startsWith("select:")) {
            // 选择 MVP 音乐（草稿；应用更改时才发包）
            MvpMusicIndex.Track track = trackAt(id.substring(7));
            if (track == null) return;
            if (!ClientConfig.isMvpMusicEnabled()) {
                setStatus(LangUtil.trs("cssf.gui.personalize.status_music_disabled"));
                return;
            }
            draftMusicName = track.musicName();
            setStatus(LangUtil.trs("cssf.gui.personalize.status_music_staged", track.display()));
        } else if (id.equals("musicStop")) {
            MvpMusicPlayer.stop();
            setStatus(LangUtil.trs("cssf.gui.personalize.status_stopped"));
        } else if (id.equals("musicReload")) {
            MvpMusicIndex.reload(ConfigDataCache.getInstance().getGlobalConfig().getMvpMusicUrl());
            musicPage = 0;
            ToastManager.show(LangUtil.trs("cssf.gui.personalize.toast_refreshing"));
        } else if (id.equals("musicRedownload")) {
            // 需求：重新下载缓存——清空当前服务器 MVP 资源磁盘缓存并重新预下载全部曲目
            int deleted = MvpMusicCache.redownloadAll(MvpMusicIndex.getTracks());
            ToastManager.show(LangUtil.trs("cssf.gui.personalize.toast_cache_cleared", deleted));
        } else if (id.startsWith("preview:")) {
            handleMusicPreview(id.substring(8));
        } else if (id.equals("musicPrev")) {
            if (musicPage > 0) musicPage--;
        } else if (id.equals("musicNext")) {
            int pageCount = Math.max(1, (MvpMusicIndex.getTracks().size() + MUSIC_PAGE_SIZE - 1) / MUSIC_PAGE_SIZE);
            if (musicPage + 1 < pageCount) musicPage++;
        } else if (id.equals("reset")) {
            // 恢复到默认设置：重置当前子页全部项（草稿级）
            resetCurrentSubTab();
        } else if (id.equals("discard")) {
            reloadDraft();
            setStatus(LangUtil.trs("cssf.gui.personalize.status_discarded"));
        } else if (id.equals("apply")) {
            applyDraft();
        }
    }

    /** 恢复默认（草稿级）：按当前子页重置对应草稿项。 */
    private void resetCurrentSubTab() {
        switch (subTab) {
            case SUB_APPEARANCE -> {
                draftTheme = ClientConfig.DEFAULT_THEME_COLOR;
                if (hexField != null) hexField.setText(draftTheme);
            }
            case SUB_AVATAR -> {
                draftAvatarType = "";
                draftAvatarId = "";
                if (idField != null) idField.setText("");
                setStatus(LangUtil.trs("cssf.gui.personalize.status_avatar_cleared"));
                return;
            }
            case SUB_MUSIC -> {
                draftMusicName = "";
                setStatus(LangUtil.trs("cssf.gui.personalize.status_music_cleared"));
                return;
            }
        }
        setStatus(LangUtil.trs("cssf.gui.personalize.status_subpage_reset"));
    }

    /** 应用更改：一次性落盘客户端配置 + 提交服务器档案（头像绑定 / MVP 音乐）。 */
    private void applyDraft() {
        // 客户端配置（主题色即时生效项）
        ClientConfig.setThemeColor(draftTheme);
        // 服务器档案项
        if (draftAvatarType != null) {
            ClientPlayNetworking.send(new SetFacePayload(draftAvatarType, draftAvatarId));
            ToastManager.show(LangUtil.trs("cssf.gui.personalize.toast_avatar_submitted"));
            draftAvatarType = null;
            draftAvatarId = "";
        }
        if (draftMusicName != null) {
            ClientPlayNetworking.send(new SetMvpMusicPayload(draftMusicName));
            ToastManager.show(LangUtil.trs("cssf.gui.personalize.toast_music_submitted"));
            draftMusicName = null;
        }
        setStatus(LangUtil.trs("cssf.gui.personalize.status_applied"));
    }

    /** 试听：确保资源已缓存后播放（与 MVP 播放共用播放器，单例互斥）。 */
    private void handleMusicPreview(String indexText) {
        MvpMusicIndex.Track track = trackAt(indexText);
        if (track == null) return;
        if (!ClientConfig.isMvpMusicEnabled()) {
            setStatus(LangUtil.trs("cssf.gui.personalize.status_music_disabled"));
            return;
        }
        setStatus(LangUtil.trs("cssf.gui.personalize.status_previewing", track.display()));
        var cached = MvpMusicCache.cachedMusic(track);
        if (cached != null) {
            MvpMusicPlayer.play(cached, track.display(), ClientConfig.getMvpMusicVolume());
        } else {
            MvpMusicCache.ensureMusic(track, path -> MinecraftClient.getInstance().execute(() ->
                    MvpMusicPlayer.play(path, track.display(), ClientConfig.getMvpMusicVolume())));
        }
    }

    /** 按曲目清单下标取曲目（越界返回 null）。 */
    private MvpMusicIndex.Track trackAt(String indexText) {
        try {
            int idx = Integer.parseInt(indexText);
            List<MvpMusicIndex.Track> tracks = MvpMusicIndex.getTracks();
            return (idx >= 0 && idx < tracks.size()) ? tracks.get(idx) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 更新状态提示（记录时间供 5 秒自动消失）。 */
    private void setStatus(String msg) {
        statusMsg = msg;
        statusMsgAt = System.currentTimeMillis();
    }

    /** 行是否在当前可视裁剪区内（Screen children 滚出可视区必须隐藏，防隐形控件残留）。 */
    private boolean inClip(float y, int height) {
        return y >= clipTop && y + height <= clipBottom;
    }
}
