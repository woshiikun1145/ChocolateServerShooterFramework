package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.client.core.ClientModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.List;

/**
 * 【作用】客户端保护模式界面：CSSF 客户端发生任意不可恢复异常时由 ClientModGuardian 弹出
 *         （替代游戏崩溃），展示异常位置/摘要/堆栈前若干行与日志路径，提供两个选项——
 *         "快速重启 CSSF"（ClientModGuardian.restartClient：解除保护+清缓存+恢复功能）
 *         与"关闭"（保持保护模式，客户端功能停用直到重启游戏）；ESC 等同"关闭"。
 * 【被谁使用】仅 ClientModGuardian#engage（触发保护时 setScreen）。
 */
@Environment(EnvType.CLIENT)
public class ClientProtectionScreen extends Screen {

    /** 公屏展示的堆栈行上限（完整堆栈见 client_fatalerr.log） */
    private static final int STACK_LINES = 5;

    private final String where;
    private final Throwable error;

    /** 两个按钮的区域（render 每帧计算，mouseClicked 使用） */
    private int[] restartBtnRect;
    private int[] closeBtnRect;

    /*
    此方法用于构造保护模式界面
    调用方：ClientModGuardian#engage
    参数：where 异常位置描述；error 捕获到的异常
    返回值：无
    */
    public ClientProtectionScreen(String where, Throwable error) {
        super(LangUtil.tr("cssf.protect.screen_title"));
        this.where = where;
        this.error = error;
    }

    // 不暂停游戏：单人打开时世界继续运行
    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // 留空：不绘制原版模糊背景（同 PopupScreen，避免弹窗文字被糊掉）
    }

    /** 界面绘制：全屏遮罩 → 居中对话框（标题 + 异常信息 + 堆栈摘要 + 两按钮）。 */
    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(0, 0, this.width, this.height, 0xB0000000);

        int boxW = Math.min(460, this.width - 40);
        List<OrderedText> errorLines = this.textRenderer.wrapLines(
                Text.literal(error == null ? LangUtil.trs("cssf.protect.unknown_error") : error.toString()), boxW - 24);
        StackTraceElement[] stack = error == null ? new StackTraceElement[0] : error.getStackTrace();
        int stackCount = Math.min(STACK_LINES, stack.length);
        int boxH = 96 + errorLines.size() * 12 + stackCount * 11;
        int bx = (this.width - boxW) / 2;
        int by = (this.height - boxH) / 2;
        context.fill(bx, by, bx + boxW, by + boxH, 0xFF212121);
        int accent = ClientConfig.getThemeColorArgb();
        context.drawBorder(bx, by, boxW, boxH, 0xFFE74C3C);
        context.drawCenteredTextWithShadow(this.textRenderer, LangUtil.trs("cssf.protect.title_colored"), this.width / 2, by + 8, 0xFFFFFF);
        context.drawCenteredTextWithShadow(this.textRenderer,
                LangUtil.trs("cssf.protect.message"), this.width / 2, by + 24, 0xFFFFFF);

        int ly = by + 42;
        context.drawTextWithShadow(this.textRenderer, LangUtil.trs("cssf.protect.location", where), bx + 12, ly, 0xFFE0E0E0);
        ly += 12;
        for (OrderedText line : errorLines) {
            context.drawTextWithShadow(this.textRenderer, line, bx + 12, ly, 0xFFFF5555);
            ly += 12;
        }
        for (int i = 0; i < stackCount; i++) {
            String line = stack[i].toString();
            context.drawTextWithShadow(this.textRenderer,
                    line.length() > boxW / 6 ? line.substring(0, boxW / 6) + "..." : line,
                    bx + 12, ly, 0xFF909090);
            ly += 11;
        }
        context.drawTextWithShadow(this.textRenderer,
                LangUtil.trs("cssf.protect.stacktrace_path"), bx + 12, ly, 0xFF808080);

        // 两按钮：快速重启 CSSF（主题色）/ 关闭（保持保护模式）
        int btnW = 130, btnH = 20;
        int btnY = by + boxH - btnH - 10;
        int rx = bx + 12;
        boolean restartHover = mouseX >= rx && mouseX <= rx + btnW && mouseY >= btnY && mouseY <= btnY + btnH;
        context.fill(rx, btnY, rx + btnW, btnY + btnH, restartHover ? 0xFF45484D : 0xFF35383B);
        context.drawBorder(rx, btnY, btnW, btnH, accent);
        context.drawCenteredTextWithShadow(this.textRenderer, LangUtil.trs("cssf.protect.restart_button"), rx + btnW / 2, btnY + 6, accent);
        restartBtnRect = new int[]{rx, btnY, btnW, btnH};

        int cx = bx + boxW - 12 - 70;
        boolean closeHover = mouseX >= cx && mouseX <= cx + 70 && mouseY >= btnY && mouseY <= btnY + btnH;
        context.fill(cx, btnY, cx + 70, btnY + btnH, closeHover ? 0xFF4E4E4E : 0xFF3A3A3A);
        context.drawBorder(cx, btnY, 70, btnH, 0xFF666666);
        context.drawCenteredTextWithShadow(this.textRenderer, LangUtil.trs("cssf.protect.close_button"), cx + 35, btnY + 6, 0xFFAAAAAA);
        closeBtnRect = new int[]{cx, btnY, 70, btnH};
    }

    /** 快速重启 CSSF：交由 ClientModGuardian 执行（解除保护+清缓存+恢复功能+关界面）。 */
    private void restart() {
        ClientModGuardian.restartClient();
    }

    /** 关闭界面（保持保护模式：功能停用，直到重启游戏）。 */
    private void closeProtected() {
        if (this.client != null) this.client.setScreen(null);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // ESC = 关闭（保持保护模式）；其余按键全吞（保护界面期间不应有穿透交互）
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            closeProtected();
        }
        return true;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (restartBtnRect != null) {
            int[] r = restartBtnRect;
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                restart();
                return true;
            }
        }
        if (closeBtnRect != null) {
            int[] r = closeBtnRect;
            if (mouseX >= r[0] && mouseX <= r[0] + r[2] && mouseY >= r[1] && mouseY <= r[1] + r[3]) {
                closeProtected();
            }
        }
        // 其余点击全吞（模态界面）
        return true;
    }
}
