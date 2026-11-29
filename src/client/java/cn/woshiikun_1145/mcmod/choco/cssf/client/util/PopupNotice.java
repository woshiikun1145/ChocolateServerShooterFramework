package cn.woshiikun_1145.mcmod.choco.cssf.client.util;

import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.UiAnimation;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;

import java.util.List;

/**
 * 【作用】模态弹窗通知（独立组件）：居中深色圆角对话框 + 主题色边框/标题 + 自动换行正文 +
 *         确定按钮；打开期间吞掉全部鼠标/键盘输入（仅确定按钮可关闭）。
 *         现代化动画：打开缩放渐显（0.94→1.0，200ms ease-out），关闭缩小渐隐（150ms，
 *         动画播完才真正关闭），遮罩透明度随动画同步缩放。
 *         将弹窗的状态（消息/按钮矩形）、绘制与输入拦截从宿主界面中抽离为独立方法，
 *         宿主只需持有实例并四处一行委托（show/render/mouseClicked/keyPressed）。
 * 【被谁使用】MatchMenuScreen（服务端 PopupPayload "POPUP:" 通道的弹窗承载）；
 *             ConfigScreen 走 ConfirmDialog 承载（语义相同、样式不同，未用本类）。
 */
@Environment(EnvType.CLIENT)
public final class PopupNotice {

    /** 弹窗消息（null = 无弹窗） */
    private String message;
    /** 确认回调（null = 提示模式：单"确定"按钮；非 null = 确认模式："是/否"两按钮，仅"是"触发回调） */
    private Runnable onConfirm = null;
    /** 本帧确定按钮矩形（x, y, w, h；渲染时记录供点击命中） */
    private int[] buttonRect;
    /** 本帧"否"按钮矩形（仅确认模式登记） */
    private int[] cancelRect;
    /** 关闭动画进行中标志（动画播完后才真正清空消息） */
    private boolean closing = false;
    /** 打开动画（放大渐显）/ 关闭动画（缩小渐隐） */
    private final UiAnimation openAnim = new UiAnimation(200);
    private final UiAnimation closeAnim = new UiAnimation(150);

    /** 弹出弹窗（重复调用覆盖旧消息并重放打开动画）。 */
    public void show(String message) {
        this.message = message;
        this.onConfirm = null;
        this.closing = false;
        this.buttonRect = null;
        this.cancelRect = null;
        this.openAnim.restart();
    }

    /**
     * 【作用】弹出确认弹窗（现代化样式，毛玻璃遮罩杜绝下层文字穿透）：
     *         "是"触发回调后关闭，"否"/任意按键仅关闭（不触发回调）。
     * 【被谁使用】MatchMenuScreen（观战对局确认弹窗）。仅客户端。
     */
    public void showConfirm(String message, Runnable onConfirm) {
        this.message = message;
        this.onConfirm = onConfirm;
        this.closing = false;
        this.buttonRect = null;
        this.cancelRect = null;
        this.openAnim.restart();
    }

    /** 是否打开中（含关闭动画期间——期间仍需阻塞宿主输入）。 */
    public boolean isOpen() {
        return message != null;
    }

    /** 关闭弹窗：先播放缩小渐隐动画，播完后真正清空。 */
    public void close() {
        if (closing) {
            reset();
            return;
        }
        closing = true;
        closeAnim.restart();
    }

    /** 立即清空（不播动画；宿主界面退出清理用）。 */
    public void reset() {
        this.message = null;
        this.onConfirm = null;
        this.closing = false;
        this.buttonRect = null;
        this.cancelRect = null;
    }

    /**
     * 【作用】渲染弹窗（含开关动画）：毛玻璃（对当前画面含宿主界面内容做高斯模糊）→
     *         半透明遮罩 → 居中圆角对话框（标题"提示" + 自动换行正文 + 确定按钮），
     *         全部颜色透明度随动画进度缩放；关闭动画播完时在本帧末真正清空。
     *         由宿主在其渲染入口独占分支调用（打开期间不再绘制下层内容）。
     */
    public void render(DrawContext context, TextRenderer tr, int screenW, int screenH, int mouseX, int mouseY) {
        if (message == null) return;
        // 关闭动画播完 → 真正清空（下一帧宿主即恢复下层渲染）
        if (closing && closeAnim.done()) {
            reset();
            return;
        }
        float progress = closing ? closeAnim.progress() : openAnim.progress();
        float ease = ModernUi.easeOutCubic(progress);
        float alpha = closing ? 1f - ease : ease;

        // 毛玻璃：先提交宿主批处理内容（保证宿主界面完整落屏），再对当前 framebuffer
        // （世界 + 宿主界面）实时捕获并模糊——不透明模糊层物理盖住全部宿主文字/控件，杜绝残留；
        // 其上再叠半透明遮罩压暗
        context.draw();
        CssfUi.drawConfiguredBlur();
        context.fill(0, 0, screenW, screenH, ModernUi.withAlpha(0x80000000, alpha));

        // 对话框几何：围绕中心缩放（0.94→1.0）
        int boxW = Math.min(300, screenW - 40);
        List<OrderedText> lines = tr.wrapLines(Text.literal(message), boxW - 24);
        int boxH = 52 + lines.size() * 12;
        float scale = 0.94f + 0.06f * ease;
        float bw = boxW * scale;
        float bh = boxH * scale;
        float bx = (screenW - bw) / 2f;
        float by = (screenH - bh) / 2f;
        CssfUi.drawRoundedRect(bx, by, bx + bw, by + bh, 8,
                ModernUi.withAlpha(0xFF212121, alpha), ModernUi.withAlpha(ModernUi.accent(), alpha), 1f);

        // 标题与正文（按缩放后中心排布）
        int cx = Math.round(bx + bw / 2f);
        context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.client.popup_title"), cx, Math.round(by + 8),
                ModernUi.withAlpha(ModernUi.accent(), alpha));
        int ly = Math.round(by + 26);
        for (OrderedText line : lines) {
            context.drawTextWithShadow(tr, line, Math.round(bx + 12), ly,
                    ModernUi.withAlpha(0xFFE0E0E0, alpha));
            ly += 12;
        }

        // 按钮：确认模式渲染"是/否"两按钮并排，提示模式渲染单个"确定"按钮
        // （透明度随动画缩放；关闭动画期间不登记命中矩形）
        int btnW = 90;
        int btnH = 20;
        int btnY = Math.round(by + bh - btnH - 10);
        if (onConfirm != null) {
            int yesX = Math.round(bx + bw / 2f - btnW - 5);
            int noX = Math.round(bx + bw / 2f + 5);
            boolean yesHover = !closing && mouseX >= yesX && mouseX <= yesX + btnW && mouseY >= btnY && mouseY <= btnY + btnH;
            boolean noHover = !closing && mouseX >= noX && mouseX <= noX + btnW && mouseY >= btnY && mouseY <= btnY + btnH;
            CssfUi.drawRoundedRect(yesX, btnY, yesX + btnW, btnY + btnH, 6,
                    ModernUi.withAlpha(yesHover ? ModernUi.BTN_BG_HOVER : ModernUi.BTN_BG, alpha), 0, 0f);
            context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.gui.dialog.btn_yes"),
                    yesX + btnW / 2, btnY + (btnH - 8) / 2, ModernUi.withAlpha(ModernUi.TEXT_PRIMARY, alpha));
            CssfUi.drawRoundedRect(noX, btnY, noX + btnW, btnY + btnH, 6,
                    ModernUi.withAlpha(noHover ? ModernUi.BTN_BG_HOVER : ModernUi.BTN_BG, alpha), 0, 0f);
            context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.gui.dialog.btn_no"),
                    noX + btnW / 2, btnY + (btnH - 8) / 2, ModernUi.withAlpha(ModernUi.TEXT_PRIMARY, alpha));
            if (!closing) {
                buttonRect = new int[]{yesX, btnY, btnW, btnH};
                cancelRect = new int[]{noX, btnY, btnW, btnH};
            }
        } else {
            int btnX = Math.round(bx + (bw - btnW) / 2f);
            boolean hover = !closing && mouseX >= btnX && mouseX <= btnX + btnW && mouseY >= btnY && mouseY <= btnY + btnH;
            int bg = hover ? ModernUi.BTN_BG_HOVER : ModernUi.BTN_BG;
            CssfUi.drawRoundedRect(btnX, btnY, btnX + btnW, btnY + btnH, 6,
                    ModernUi.withAlpha(bg, alpha), 0, 0f);
            context.drawCenteredTextWithShadow(tr, LangUtil.trs("cssf.client.popup_ok"), btnX + btnW / 2, btnY + (btnH - 8) / 2,
                    ModernUi.withAlpha(ModernUi.TEXT_PRIMARY, alpha));
            // 关闭动画期间不更新命中矩形（输入仍被吞，但不可再点确定）
            if (!closing) {
                buttonRect = new int[]{btnX, btnY, btnW, btnH};
                cancelRect = null;
            }
        }
    }

    /**
     * 【作用】打开期间吞掉全部鼠标点击（防穿透到下层）：提示模式仅"确定"命中时关闭；
     *         确认模式"是"命中时先捕获回调再关闭并触发（close 会清空回调），"否"命中仅关闭。
     * @return true 表示点击已被弹窗消费（宿主不再向下分发）
     */
    public boolean mouseClicked(double mouseX, double mouseY) {
        if (message == null) return false;
        if (!closing && buttonRect != null) {
            int[] r = buttonRect;
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                Runnable action = onConfirm;
                close();
                if (action != null) action.run();
                return true;
            }
            int[] c = cancelRect;
            if (c != null && mouseX >= c[0] && mouseX <= c[0] + c[2] && mouseY >= c[1] && mouseY <= c[1] + c[3]) {
                close();
                return true;
            }
        }
        return true;
    }

    /**
     * 【作用】打开期间任意按键关闭（吞键防穿透；关闭动画期间仅吞键）。
     * @return true 表示按键已被弹窗消费
     */
    public boolean keyPressed() {
        if (message == null) return false;
        if (!closing) {
            close();
        }
        return true;
    }
}
