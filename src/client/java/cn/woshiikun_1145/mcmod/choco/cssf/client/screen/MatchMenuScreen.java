package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.client.CssfClient;
import cn.woshiikun_1145.mcmod.choco.cssf.client.music.MvpMusicPlayer;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ImeFocusBridge;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernTextField;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.UiAnimation;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.Base64ImageDecoder.CardTexture;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.ToastManager;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ConfigDataCache;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ClientHandshakeState;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.RequestQueueStatusPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.QueueStatusCache;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.sound.SoundEvent;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.Util;
import org.lwjgl.glfw.GLFW;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 【作用】主匹配菜单界面（客户端）：居中悬浮的 16:9 圆角面板 + 极简顶部纯文字导航，
 *         共七个标签页——个性化 / 队列 / 匹配 / 战队 / 对战数据 / 战绩 / 设置；未选择标签时为欢迎页。
 *         菜单外背景模糊（CssfUi.drawConfiguredBlur），面板深灰圆角（ModernUi.panel），
 *         打开放大渐显、关闭缩小渐隐（UiAnimation）。
 * 【被谁使用】CssfClient（keyOpenMenu 快捷键打开）；ClientNetworkHandler（配置同步回调
 *           refreshMaps、服务端弹窗调 showPopup）。
 * 网络去向（C2S）：订阅制队列状态（RequestQueueStatusPayload）由本类管理；
 *           其余业务包（入队/退队/档案/战队/商店）由各标签页面板自行发送。
 * 入站数据来源（S2C，均由 ClientNetworkHandler 接收）：地图卡片 ← ConfigDataCache（refreshMaps）；
 *           服务端弹窗 ← showPopup；队列快照 ← QueueStatusCache；履历 ← 各面板读取对应缓存。
 */
@Environment(EnvType.CLIENT)
public class MatchMenuScreen extends Screen {

    // ==================== 标签页定义 ====================
    /** 顶部导航顺序：设置 | 个性化 | 队列 | 匹配 | 战队 | 对战数据 | 战绩（selectedTab = -1 为欢迎页） */
    public static final int TAB_PERSONALIZE = 0;
    public static final int TAB_QUEUE = 1;
    public static final int TAB_MATCH = 2;
    public static final int TAB_CLAN = 3;
    public static final int TAB_PROFILE = 4;
    public static final int TAB_HISTORY = 5;
    public static final int TAB_SETTINGS = 6;

    private static final String[] NAV_LABELS = {"cssf.gui.menu.nav.settings", "cssf.gui.menu.nav.personalize", "cssf.gui.menu.nav.queue", "cssf.gui.menu.nav.match", "cssf.gui.menu.nav.clan", "cssf.gui.menu.nav.history", "cssf.gui.menu.nav.stats"};
    private static final int[] NAV_IDS = {TAB_SETTINGS, TAB_PERSONALIZE, TAB_QUEUE, TAB_MATCH, TAB_CLAN, TAB_PROFILE, TAB_HISTORY};

    /** 顶部导航行高（含上下留白）与导航条底部主题色下划线高度 */
    private static final int NAV_HEIGHT = 34;

    // ==================== 面板与动画 ====================
    // 面板矩形（GUI 缩放坐标，每帧按动画进度计算）
    private int panelX, panelY, panelW, panelH;
    // 打开动画（放大渐显）/ 关闭动画（缩小渐隐）/ 标签页切换动画（内容滑入渐显）
    private final UiAnimation openAnim = new UiAnimation(220);
    private final UiAnimation closeAnim = new UiAnimation(180);
    private final UiAnimation tabAnim = new UiAnimation(150);
    private boolean closing = false;

    /** 当前选中标签页（-1 = 未选择，欢迎页） */
    private int selectedTab = -1;

    // 导航项命中矩形（每帧渲染时重算，[x, y, w, h]）
    private final List<int[]> navRects = new ArrayList<>();
    // 主题色下划线滑动动画状态（中心 X / 宽度向选中标签平滑过渡；未选标签时宽度收缩为 0）
    private float navUnderlineX = 0f;
    private float navUnderlineW = 0f;
    private long navUnderlineLastMs = 0;

    // 服务端弹窗通知（独立组件 PopupNotice：状态/绘制/输入拦截封装，非空时阻塞其他交互直到确定）
    private final cn.woshiikun_1145.mcmod.choco.cssf.client.util.PopupNotice popupNotice =
            new cn.woshiikun_1145.mcmod.choco.cssf.client.util.PopupNotice();

    /**
     * 标签页面板：仅字段初始化时保存 Screen 引用（this-escape 抑制），
     * 控件初始化在 init()（面板经 font()/addTextField() 等桥接取 protected 成员）。
     */
    @SuppressWarnings("this-escape")
    private final PersonalizeTabPanel personalizePanel = new PersonalizeTabPanel(this);
    @SuppressWarnings("this-escape")
    private final QueueTabPanel queuePanel = new QueueTabPanel(this);

    // 【作用】观战对局确认对话框（队列页"观战对局"按钮弹出，含对局基本信息；确认后发 JOIN_SPECTATE）
    private final ConfirmDialog spectateDialog = new ConfirmDialog(this, this::font);
    @SuppressWarnings("this-escape")
    private final MatchTabPanel matchPanel = new MatchTabPanel(this);
    @SuppressWarnings("this-escape")
    private final ClanTabPanel clanPanel = new ClanTabPanel(this);
    @SuppressWarnings("this-escape")
    private final ProfileTabPanel profilePanel = new ProfileTabPanel(this);
    @SuppressWarnings("this-escape")
    private final HistoryTabPanel historyPanel = new HistoryTabPanel(this);
    @SuppressWarnings("this-escape")
    private final SettingsTabPanel settingsPanel = new SettingsTabPanel(this);

    /** 输入法桥接（隐藏原版输入框替身）：自绘输入框获得焦点时指向它，
     *  让 IMBlocker 等输入法管理模组识别到"文本框已聚焦"并启用输入法（修复无法切换中英文） */
    private ImeFocusBridge imeBridge;

    public MatchMenuScreen() {
        super(LangUtil.tr("cssf.gui.menu.title"));
    }

    /** 由 ClientNetworkHandler 在配置同步完成时回调，重载匹配页地图卡片（纯本地更新，不发包） */
    public void refreshMaps() {
        matchPanel.refreshMaps();
    }

    @Override
    protected void init() {
        super.init();
        // IME 桥接替身（窗口 resize 时 Screen 重调 init，一并重建）
        imeBridge = new ImeFocusBridge(this.textRenderer);
        // 全部控件由各面板在 initWidgets 中经桥接方法创建（窗口尺寸变化时 Screen 重调 init）
        clanPanel.initWidgets();
        personalizePanel.initWidgets();
        matchPanel.initWidgets();
        settingsPanel.initWidgets();

        // 打开主菜单即订阅队列状态推送（退出菜单在 removed() 退订）——
        // 队列页与匹配页共用同一份推送快照，空闲时零流量
        setQueueStatusSubscription(true);

        // 新实例（或窗口 resize 重建）时重放打开动画：resize 期间动画接近完成无感知
        openAnim.restart();
        closing = false;
    }

    // ==================== 关闭（缩小渐隐后真正退出） ====================

    /** 关闭菜单：先播放缩小渐隐动画，动画结束后才真正退出界面。 */
    @Override
    public void close() {
        if (closing) {
            forceClose();
            return;
        }
        closing = true;
        closeAnim.restart();
    }

    /** 动画结束后/强制退出：直接关闭（清理在 removed() 统一执行）。 */
    private void forceClose() {
        if (this.client != null) {
            this.client.setScreen(null);
        }
    }

    // ==================== 渲染 ====================

    // 重写 renderBackground：模糊与面板均由 render() 自绘，不使用原版渐变背景
    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // 留空：本界面的背景 = 毛玻璃（blur）+ 深灰圆角面板
    }

    /** 主渲染入口：毛玻璃 → 圆角面板 → 顶部导航 → 内容区分发 → 控件/Toast/弹窗。 */
    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        // IME 桥接同步：自绘输入框焦点 ↔ 原版 Screen 焦点（状态变更守卫，每帧无开销）
        imeBridge.sync(this);
        // 关闭动画播完 → 真正退出（removed() 统一清理）
        if (closing && closeAnim.done()) {
            forceClose();
            return;
        }

        float progress = closing ? closeAnim.progress() : openAnim.progress();
        float ease = ModernUi.easeOutCubic(progress);
        // 缩放：打开 0.94→1.0 放大；关闭 1.0→0.94 缩小；透明度同步渐变
        float alpha = closing ? 1f - ease : ease;
        float scale = 0.94f + 0.06f * (closing ? ease : ease);

        // 非当前页的面板控件每帧隐藏（文本框/滑块是 Screen children，面板 draw 只在本页执行，
        // 切走后不隐藏会把输入框残留画到其他标签页上——战队搜索框残留的根因）
        // 滑块等 Screen children 在非当前页/关闭动画期间隐藏
        // （自绘输入框由可见性标记 + 宿主浮层渲染控制，无需在此隐藏）
        if (selectedTab != TAB_SETTINGS || closing) {
            settingsPanel.hideWidgets();
        }

        // ===== 毛玻璃：菜单外区域隐约可见模糊世界（模式由设置页配置） =====
        CssfUi.drawConfiguredBlur();

        // ===== 面板几何：16:9 悬浮面板（占屏 88%），动画围绕中心缩放 =====
        float cx = this.width / 2f;
        float cy = this.height / 2f;
        float baseW = Math.min(this.width * 0.88f, this.height * 0.88f * 16f / 9f);
        float baseH = baseW * 9f / 16f;
        if (baseH > this.height * 0.92f) {
            baseH = this.height * 0.92f;
            baseW = Math.min(this.width * 0.88f, baseH * 16f / 9f);
        }
        panelW = Math.round(baseW * scale);
        panelH = Math.round(baseH * scale);
        panelX = Math.round(cx - panelW / 2f);
        panelY = Math.round(cy - panelH / 2f);

        // ===== 深灰圆角面板 =====
        ModernUi.panel(context, panelX, panelY, panelX + panelW, panelY + panelH, alpha);

        // ===== 顶部极简纯文字导航（居中排布，选中主题色 + 下划线） =====
        drawNav(context, mouseX, mouseY, alpha);

        // ===== 内容区分发（scissor 裁剪在面板内容区内；切页时内容滑入 + 渐显） =====
        // 弹窗打开时内容照常绘制：PopupNotice 会对其做毛玻璃模糊，保证弹窗背后是模糊的完整菜单
        int contentX = panelX + 18;
        int contentY = panelY + NAV_HEIGHT + 8;
        int contentW = panelW - 36;
        int contentH = panelH - NAV_HEIGHT - 26;

        if (!closing) {
            float tabEase = ModernUi.easeOutCubic(tabAnim.progress());
            int slide = (int) ((1f - tabEase) * 22);
            context.enableScissor(contentX, contentY, contentX + contentW, contentY + contentH);
            drawContent(context, contentX + slide, contentY, contentW, contentH, mouseX, mouseY, alpha);
            context.disableScissor();
            // 渐显遮罩：切页动画未结束时以面板底色覆盖内容区（透明度随进度衰减）。
            // 必须先 context.draw() 提交批处理内容再绘制遮罩（立即绘制），否则文字等
            // 批处理内容在帧末统一提交时会盖在遮罩上，表现为遮罩对文字不生效
            if (tabEase < 1f) {
                context.draw();
                CssfUi.drawRoundedRect(contentX, contentY, contentX + contentW, contentY + contentH, 4,
                        ModernUi.withAlpha(ModernUi.PANEL_BG, 1f - tabEase), 0, 0f);
            }

            // 下拉选项浮层（履历排序 / 设置模糊模式）：全立即模式——overlay 内先 context.draw()
            // 提交全部批处理内容，再直接将不透明矩形与文字写入 framebuffer，物理盖住下层
            if (selectedTab == TAB_PROFILE) {
                profilePanel.drawDropdownOverlay(context, mouseX, mouseY);
            } else if (selectedTab == TAB_SETTINGS) {
                settingsPanel.drawDropdownOverlay(context, mouseX, mouseY);
            }

            // 自绘输入框浮层（与下拉选项浮层同机制）：先 context.draw() 全量提交批处理内容
            // （面板底色/卡片/文字），再立即绘制输入框——输入框物理压在面板底色之上，
            // 自身文字落在自身矩形之后，杜绝穿透。切页动画期间跳过（内容随面板整体滑入渐显）
            if (tabAnim.done()) {
                context.draw();
                switch (selectedTab) {
                    case TAB_CLAN -> clanPanel.renderFields(context, textRenderer, mouseX, mouseY);
                    case TAB_PERSONALIZE -> personalizePanel.renderFields(context, textRenderer, mouseX, mouseY);
                    case TAB_MATCH -> matchPanel.renderFields(context, textRenderer, mouseX, mouseY);
                    case TAB_SETTINGS -> settingsPanel.renderFields(context, textRenderer, mouseX, mouseY);
                    default -> { }
                }
            }
        }

        // 版本号：面板右下角（弱化色）
        String versionText = "v" + ClientHandshakeState.getClientVersion();
        context.drawText(textRenderer, versionText,
                panelX + panelW - textRenderer.getWidth(versionText) - 10,
                panelY + panelH - 14, ModernUi.withAlpha(ModernUi.TEXT_FADED, alpha), true);

        // ===== 控件层（文本框/滑块等 Screen children）=====
        if (!closing) {
            super.render(context, mouseX, mouseY, delta);
        }

        // 右窗口上侧 Toast 提示栏（弹窗打开时位于其下层，随背景一起被毛玻璃模糊）
        ToastManager.renderFor(context, textRenderer, this.width, this.height);

        // 服务端弹窗：最顶层渲染（自带配置化毛玻璃 + 半透明遮罩，对话框绘制在毛玻璃之上；
        // 不可再自绘全屏遮罩，否则毛玻璃采样到的是被压黑的画面、背景变纯黑）
        if (popupNotice.isOpen()) {
            popupNotice.render(context, textRenderer, this.width, this.height, mouseX, mouseY);
        }

        // 观战确认对话框：与服务端弹窗同级顶层（两者不会同时打开；各自全屏遮罩阻塞交互）
        if (spectateDialog.isOpen()) {
            spectateDialog.render(context, mouseX, mouseY, delta);
        }
    }

    /** 顶部导航：居中排布的纯文字标签（个性化 | 队列 | 匹配 | 战队 | 对战数据 | 战绩 | 设置）。
     *  窄面板（小窗口 / 大 GUI 缩放）下逐级压缩项间距与热区，防止导航溢出面板边缘。 */
    private void drawNav(DrawContext context, int mouseX, int mouseY, float alpha) {
        navRects.clear();
        // 按面板宽度从宽到窄逐级选取间距/热区组合，取第一组能放下面板的；都不行时取最紧凑组合
        int[] gapSteps = {26, 18, 12, 8, 4};
        int[] padSteps = {14, 10, 7, 5, 3};
        int gap = gapSteps[gapSteps.length - 1];
        int pad = padSteps[padSteps.length - 1];
        for (int i = 0; i < gapSteps.length; i++) {
            int total = gapSteps[i] * (NAV_LABELS.length - 1);
            for (String label : NAV_LABELS) {
                total += textRenderer.getWidth(LangUtil.trs(label)) + padSteps[i] * 2;
            }
            if (total <= panelW - 24) {
                gap = gapSteps[i];
                pad = padSteps[i];
                break;
            }
        }

        // 计算导航总宽：每项 = 文字宽 + 左右点击热区
        int totalWidth = 0;
        int[] widths = new int[NAV_LABELS.length];
        for (int i = 0; i < NAV_LABELS.length; i++) {
            widths[i] = textRenderer.getWidth(LangUtil.trs(NAV_LABELS[i])) + pad * 2;
            totalWidth += widths[i];
        }
        totalWidth += gap * (NAV_LABELS.length - 1);

        float navTextY = panelY + (NAV_HEIGHT - 10) / 2f;
        float x = panelX + (panelW - totalWidth) / 2f;
        for (int i = 0; i < NAV_LABELS.length; i++) {
            int w = widths[i];
            boolean selected = selectedTab == NAV_IDS[i];
            boolean hovered = !closing && !popupNotice.isOpen()
                    && ModernUi.inRect(mouseX, mouseY, x, panelY, w, NAV_HEIGHT);
            // 下划线由下方滑动动画统一绘制（文字标签不各自绘制）
            ModernUi.navTab(context, textRenderer, x + w / 2f, navTextY,
                    LangUtil.trs(NAV_LABELS[i]), selected, hovered, alpha, false);
            navRects.add(new int[]{(int) x, panelY, w, NAV_HEIGHT});
            x += w + gap;
        }

        // 主题色下划线滑动动画：中心 X / 宽度向选中标签平滑过渡（欢迎页时收缩为 0）
        long now = System.currentTimeMillis();
        float factor = navUnderlineLastMs == 0 ? 1f
                : (float) Math.min(1.0, (now - navUnderlineLastMs) / 1000.0 * 14.0);
        navUnderlineLastMs = now;
        float targetX = panelX + panelW / 2f;
        float targetW = 0f;
        for (int i = 0; i < NAV_LABELS.length; i++) {
            if (selectedTab == NAV_IDS[i]) {
                int[] r = navRects.get(i);
                targetX = r[0] + r[2] / 2f;
                targetW = textRenderer.getWidth(LangUtil.trs(NAV_LABELS[i])) + 8f;
            }
        }
        navUnderlineX += (targetX - navUnderlineX) * factor;
        navUnderlineW += (targetW - navUnderlineW) * factor;
        if (navUnderlineW > 1f) {
            CssfUi.drawRoundedRect(navUnderlineX - navUnderlineW / 2f, navTextY + 12,
                    navUnderlineX + navUnderlineW / 2f, navTextY + 14, 1f,
                    ModernUi.withAlpha(ModernUi.accent(), alpha), 0, 0f);
        }
    }

    /** 内容区分发器：按 selectedTab 将绘制委托给本页 drawXxx 方法（欢迎页或对应面板）。 */
    private void drawContent(DrawContext context, int x, int y, int width, int height,
                             int mouseX, int mouseY, float alpha) {
        switch (selectedTab) {
            case TAB_PERSONALIZE -> personalizePanel.draw(context, x, y, width, height, mouseX, mouseY);
            case TAB_QUEUE -> queuePanel.draw(context, x, y, width, height, mouseX, mouseY);
            case TAB_MATCH -> matchPanel.draw(context, x, y, width, height, mouseX, mouseY);
            case TAB_CLAN -> clanPanel.draw(context, x, y, width, height, mouseX, mouseY);
            case TAB_PROFILE -> profilePanel.draw(context, x, y, width, height, mouseX, mouseY);
            case TAB_HISTORY -> historyPanel.draw(context, x, y, width, height, mouseX, mouseY);
            case TAB_SETTINGS -> settingsPanel.draw(context, x, y, width, height, mouseX, mouseY);
            default -> drawWelcome(context, x, y, width, height, alpha);
        }
    }

    /** 欢迎页（未选择标签）：全部文字居中，跟随主题色。 */
    private void drawWelcome(DrawContext context, int x, int y, int width, int height, float alpha) {
        int centerX = x + width / 2;
        int lineY = y + height / 2 - 44;

        context.drawCenteredTextWithShadow(textRenderer,
                Text.literal("Chocolate Server Shooter Framework"), centerX, lineY,
                ModernUi.withAlpha(ModernUi.accent(), alpha));
        lineY += 22;
        context.drawCenteredTextWithShadow(textRenderer,
                LangUtil.tr("cssf.gui.menu.welcome_subtitle"), centerX, lineY,
                ModernUi.withAlpha(ModernUi.TEXT_SECONDARY, alpha));
        lineY += 30;

        // 按键提示实时读取当前键位绑定（玩家改键后提示随之变化）
        String menuKey = CssfClient.keyOpenMenu.getBoundKeyLocalizedText().getString();
        String shopKey = CssfClient.keyOpenShop.getBoundKeyLocalizedText().getString();
        context.drawCenteredTextWithShadow(textRenderer,
                LangUtil.tr("cssf.gui.menu.welcome_key_hint", menuKey, shopKey),
                centerX, lineY, ModernUi.withAlpha(ModernUi.TEXT_SECONDARY, alpha));
        lineY += 18;

        // 快速匹配入口只是队列，不计入地图数量
        int enabledMaps = 0;
        for (var m : ConfigDataCache.getInstance().getMaps()) {
            if (m.isEnabled()) enabledMaps++;
        }
        context.drawCenteredTextWithShadow(textRenderer,
                LangUtil.tr("cssf.gui.menu.welcome_map_count", enabledMaps), centerX, lineY,
                ModernUi.withAlpha(ModernUi.TEXT_PRIMARY, alpha));
    }

    /** 服务端弹窗通知（打开期间阻塞其他交互直到确定）。 */
    public void showPopup(String message) {
        popupNotice.show(message);
    }

    /**
     * 【作用】打开"观战对局"确认对话框：展示对局基本信息（地图显示名/模式/当前比分/
     *         对局人数/观战人数），确认后发送 JOIN_SPECTATE（target=会话 id）；
     *         服务端再做互斥校验（不在对局/队列/死亡状态）。
     * 【被谁使用】QueueTabPanel#mouseClicked（"观战对局"按钮命中）。仅客户端。
     */
    public void openSpectateConfirm(QueueStatusCache.Snapshot.MatchInfo match) {
        // 地图显示名按 id 从配置缓存解析（与服务端/HUD 同口径，缺失回退 id）
        String mapDisplay = match.mapId;
        for (MapConfig cfg : ConfigDataCache.getInstance().getMaps()) {
            if (cfg.getId().equals(match.mapId)) {
                mapDisplay = cfg.getDisplayName() == null || cfg.getDisplayName().isEmpty()
                        ? match.mapId : cfg.getDisplayName();
                break;
            }
        }
        String score = match.score1 + " : " + match.score2;
        Text message = Text.literal(LangUtil.trs("cssf.gui.queue.spectate_confirm_info",
                mapDisplay, match.mode, score, match.players, match.observers));
        spectateDialog.show(LangUtil.tr("cssf.gui.queue.spectate_confirm"), message,
                () -> ClientPlayNetworking.send(new MatchActionPayload(
                        MatchActionPayload.ActionType.JOIN_SPECTATE, "", 0, match.id)));
    }

    // ==================== 输入 ====================

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // 弹窗打开时吞掉键盘（任意键关闭弹窗，独立组件承载）
        if (popupNotice.keyPressed()) {
            return true;
        }
        // 关闭动画进行中：吞掉全部输入（防重复触发）
        if (closing) {
            return true;
        }
        // 观战确认对话框打开时吞掉全部按键（ESC 仅关闭对话框，不进入输入框/关闭界面）
        if (spectateDialog.isOpen()) {
            return spectateDialog.handleKeyPressed(keyCode, scanCode, modifiers);
        }
        // 自绘输入框按键路由（当前页持有焦点的输入框优先处理编辑键；ESC 不消费，供对话框/界面关闭）
        if (routeFieldKey(keyCode, scanCode, modifiers)) {
            return true;
        }
        // 战队页创建/编辑对话框打开时，仅 ESC 关闭对话框（丢弃输入）——其他按键正常进入输入框
        if (selectedTab == TAB_CLAN && clanPanel.isCreateDialogOpen() && keyCode == GLFW.GLFW_KEY_ESCAPE) {
            clanPanel.closeDialog();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char chr, int modifiers) {
        // 弹窗/动画期间吞掉字符输入
        if (popupNotice.isOpen() || spectateDialog.isOpen() || closing || !openAnim.done() || !tabAnim.done()) {
            return true;
        }
        // 自绘输入框字符路由（含中文 IME 上屏）
        boolean consumed = switch (selectedTab) {
            case TAB_CLAN -> clanPanel.charTyped(chr, modifiers);
            case TAB_PERSONALIZE -> personalizePanel.charTyped(chr, modifiers);
            case TAB_MATCH -> matchPanel.charTyped(chr, modifiers);
            case TAB_SETTINGS -> settingsPanel.charTyped(chr, modifiers);
            default -> false;
        };
        return consumed || super.charTyped(chr, modifiers);
    }

    /** 键盘路由：当前页持有焦点的自绘输入框优先处理，消费返回 true。 */
    private boolean routeFieldKey(int keyCode, int scanCode, int modifiers) {
        return switch (selectedTab) {
            case TAB_CLAN -> clanPanel.keyPressed(keyCode, scanCode, modifiers);
            case TAB_PERSONALIZE -> personalizePanel.keyPressed(keyCode, scanCode, modifiers);
            case TAB_MATCH -> matchPanel.keyPressed(keyCode, scanCode, modifiers);
            case TAB_SETTINGS -> settingsPanel.keyPressed(keyCode, scanCode, modifiers);
            default -> false;
        };
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // 弹窗打开时吞掉全部点击（独立组件承载，仅确定按钮可关闭）
        if (popupNotice.mouseClicked(mouseX, mouseY)) {
            return true;
        }
        // 观战确认对话框打开时吞掉全部点击（仅是/否按钮生效）
        if (spectateDialog.isOpen()) {
            spectateDialog.handleMouseClicked(mouseX, mouseY, button);
            return true;
        }
        // 开/关动画进行中吞掉点击
        if (closing || !openAnim.done()) {
            return true;
        }
        // 切页动画进行中吞掉点击（内容正在滑入，命中区尚未就位）
        if (!tabAnim.done()) {
            return true;
        }
        // 点击自绘输入框外部时取消其焦点（对齐 vanilla 输入框行为）
        ModernTextField focusedField = ModernTextField.getFocused();
        if (focusedField != null && !focusedField.contains(mouseX, mouseY)) {
            focusedField.setFocused(false);
        }
        // 顶部导航点击
        for (int i = 0; i < navRects.size(); i++) {
            int[] r = navRects.get(i);
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                selectTab(NAV_IDS[i]);
                return true;
            }
        }

        // 各页面板点击（仅当前页处理）
        if (selectedTab == TAB_QUEUE && queuePanel.mouseClicked(mouseX, mouseY, button)) return true;
        if (selectedTab == TAB_CLAN) {
            if (clanPanel.mouseClicked(mouseX, mouseY, button)) return true;
            if (clanPanel.handleRowClick(mouseX, mouseY, panelX + 18, panelY + NAV_HEIGHT + 8,
                    panelW - 36, panelH - NAV_HEIGHT - 26)) return true;
        }
        if (selectedTab == TAB_PERSONALIZE && personalizePanel.mouseClicked(mouseX, mouseY, button)) return true;
        if (selectedTab == TAB_PROFILE && profilePanel.mouseClicked(mouseX, mouseY, button)) return true;
        if (selectedTab == TAB_MATCH && matchPanel.mouseClicked(mouseX, mouseY, button)) return true;
        if (selectedTab == TAB_HISTORY && historyPanel.mouseClicked(mouseX, mouseY, button)) return true;
        if (selectedTab == TAB_SETTINGS && settingsPanel.mouseClicked(mouseX, mouseY, button)) return true;
        return super.mouseClicked(mouseX, mouseY, button);
    }

    /** 观战确认对话框打开时转发鼠标释放（其是/否按钮为手动渲染，需要显式转发才触发点击回调）。 */
    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (spectateDialog.isOpen()) {
            spectateDialog.handleMouseReleased(mouseX, mouseY, button);
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    /** 切换标签页：内容滑入动画 + 回调面板 onShow；离开页时清空其输入框；离开战队页清理对话框。 */
    private void selectTab(int tabId) {
        if (selectedTab == tabId) return;
        int previous = selectedTab;
        selectedTab = tabId;
        // 切页动画：新内容从右侧 22px 滑入并渐显
        tabAnim.restart();
        // 自绘输入框焦点随切页取消（隐藏页不再接收按键路由）
        ModernTextField.clearFocus();
        switch (tabId) {
            case TAB_PERSONALIZE -> personalizePanel.onShow();
            case TAB_MATCH -> matchPanel.onShow();
            case TAB_CLAN -> clanPanel.onShow();
            case TAB_PROFILE -> profilePanel.onShow();
            case TAB_HISTORY -> historyPanel.onShow();
        }
        // 离开页清理：输入框内容清空（防残留旧输入）、战队页关闭对话框丢弃输入
        if (previous == TAB_MATCH && tabId != TAB_MATCH) {
            matchPanel.clearInputs();
        }
        if (previous == TAB_PERSONALIZE && tabId != TAB_PERSONALIZE) {
            personalizePanel.clearInputs();
        }
        if (previous == TAB_SETTINGS && tabId != TAB_SETTINGS) {
            settingsPanel.clearInputs();
        }
        if (previous == TAB_CLAN && tabId != TAB_CLAN) {
            clanPanel.resetDialogState();
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (popupNotice.isOpen() || closing) {
            return true;
        }
        switch (selectedTab) {
            case TAB_PERSONALIZE -> personalizePanel.scroll(verticalAmount);
            case TAB_QUEUE -> queuePanel.scroll(verticalAmount);
            case TAB_MATCH -> matchPanel.scroll(verticalAmount);
            case TAB_CLAN -> clanPanel.scroll(verticalAmount);
            case TAB_PROFILE -> profilePanel.scroll(verticalAmount);
            case TAB_HISTORY -> historyPanel.scroll(verticalAmount);
            case TAB_SETTINGS -> settingsPanel.scroll(verticalAmount);
            default -> {
                return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
            }
        }
        return true;
    }

    // ==================== 生命周期 ====================

    /** 界面退出时统一清理：停止 MVP 音乐试听 + 各面板控件摘除 + 队列订阅退订。 */
    @Override
    public void removed() {
        super.removed();
        // 界面退出：弹窗瞬时复位（不播关闭动画，动画只在界面存活期内播放）
        popupNotice.reset();
        // 需求：退出界面时自动停止 MVP 音乐试听
        MvpMusicPlayer.stop();
        // 物理摘除各页面板文本控件（防"框框"残留）+ 清理对话框状态
        clanPanel.disposeWidgets();
        clanPanel.resetDialogState();
        personalizePanel.disposeWidgets();
        matchPanel.disposeWidgets();
        settingsPanel.disposeWidgets();
        // 退出队列页订阅（幂等，未订阅时无效果）
        setQueueStatusSubscription(false);
    }

    /** 队列页订阅开关：进入页面订阅（服务端立即回发快照），离开页面退订。 */
    private void setQueueStatusSubscription(boolean subscribe) {
        ClientPlayNetworking.send(new RequestQueueStatusPayload(subscribe));
    }

    /** 不暂停游戏：服务器界面惯例（单人打开时世界继续运行）。 */
    @Override
    public boolean shouldPause() {
        return false;
    }

    // ==================== 面板桥接 ====================

    /** 当前玩家名（面板展示用）。 */
    public String getPlayerName() {
        var player = MinecraftClient.getInstance().player;
        return player != null ? player.getName().getString() : "";
    }

    /** 面板桥接：Screen.textRenderer 是 protected，面板类经此访问。 */
    public TextRenderer font() {
        return textRenderer;
    }

    /** 面板桥接：添加滑块等通用控件（Screen.addDrawableChild 是 protected）。 */
    public net.minecraft.client.gui.widget.ClickableWidget addPanelWidget(
            net.minecraft.client.gui.widget.ClickableWidget widget) {
        return this.addDrawableChild(widget);
    }

    /** 面板桥接：物理摘除滑块等通用控件。 */
    public void removePanelWidget(net.minecraft.client.gui.widget.ClickableWidget widget) {
        this.remove(widget);
    }

    // ==================== 静态工具（面板/彩蛋共用） ====================

    /**
     * 调用系统浏览器打开外部链接（关于区按钮的去向，不经过服务端）。
     * 【被谁使用】PersonalizeTabPanel（关于子页）、triggerSecretAction。
     */
    static void openUrl(String url) {
        Util.getOperatingSystem().open(url);
    }

    /** 播放模组内置音效（assets/cssf/sound/<name>.ogg，经 sounds.json 注册）。 */
    static void playModSound(String name) {
        MinecraftClient.getInstance().getSoundManager().play(
                PositionedSoundInstance.master(SoundEvent.of(Identifier.of("cssf", name)), 1.0f));
    }

    /** 以玩家本人身份发送聊天消息（等效于玩家在聊天栏主动发送）。 */
    static void sendChatMessage(String message) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null && client.getNetworkHandler() != null) {
            client.getNetworkHandler().sendChatMessage(message);
        }
    }

    /** "千万别点"：五选一随机行为（B 站视频 / otto / 遗言崩溃 / 警报音 / 猫娘发言）。 */
    static void triggerSecretAction() {
        switch (ThreadLocalRandom.current().nextInt(5)) {
            case 0 -> openUrl("https://www.bilibili.com/video/BV1GJ411x7h7");
            case 1 -> playModSound("otto");
            case 2 -> MinecraftClient.getInstance().setScreen(new LastWordsScreen());
            case 3 -> playModSound("wt_rwr");
            default -> sendChatMessage(LangUtil.trs("cssf.gui.menu.secret_cat"));
        }
    }

    // ==================== 卡片背景纹理 ====================

    // base64 解码/纹理注册已抽离至 client.util.Base64ImageDecoder（地图卡片背景、战队徽标共用）
    private static CardTexture quickCardTexture = null;
    private static boolean quickTextureLoadFailed = false;

    /** 加载内置的快速匹配卡片背景（jar 内 /card_bg/quick.png），失败只警告一次并回退纯色。 */
    static CardTexture getQuickCardTexture() {
        if (quickCardTexture != null || quickTextureLoadFailed) return quickCardTexture;
        try (InputStream in = MatchMenuScreen.class.getResourceAsStream("/card_bg/quick.png")) {
            if (in == null) {
                Cssf.LOGGER.warn("[CSSF - MatchMenuScreen] /card_bg/quick.png not found in jar, using placeholder");
            } else {
                quickCardTexture = Base64ImageDecoder.registerTexture(NativeImage.read(in));
            }
        } catch (Exception e) {
            Cssf.LOGGER.warn("[CSSF - MatchMenuScreen] Failed to load quick card background", e);
        }
        quickTextureLoadFailed = quickCardTexture == null;
        return quickCardTexture;
    }
}
