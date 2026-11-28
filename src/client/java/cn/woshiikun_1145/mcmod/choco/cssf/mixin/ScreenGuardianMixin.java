package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.core.ClientModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.client.gui.screen.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 【作用】界面输入事件兜底（客户端保护模式的最后一道防线）：原版 Screen.wrapScreenError
 *         把鼠标点击/键盘/字符输入事件里的未捕获异常包装成 CrashException 直接崩溃游戏。
 *         本 Mixin 重定向其内部的 Runnable.run 调用——若异常堆栈来自 CSSF 代码，
 *         转交 {@link ClientModGuardian} 进入客户端保护模式（控制台+日志+保护弹窗）并吞掉
 *         异常让游戏继续运行；非 CSSF 异常原样重抛走原版崩溃流程（不掩盖其他模组/原版问题）。
 *         保护已启用期间，任何再次到达的界面事件异常同样被吞掉（engage 幂等仅追加日志）。
 * 【被谁使用】mixin 配置（chocolateservershooterframework.mixins.json client 段）自动应用。
 */
@Mixin(Screen.class)
public abstract class ScreenGuardianMixin {

    @Redirect(method = "wrapScreenError",
            at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V"))
    private static void cssf$guardScreenError(Runnable original) {
        try {
            original.run();
        } catch (Throwable t) {
            if (isCssfError(t)) {
                // CSSF 来源异常：进入/保持客户端保护模式并吞掉，游戏继续运行
                ClientModGuardian.engage(LangUtil.trs("cssf.protect.where_screen_event"), t);
                return;
            }
            throw t;
        }
    }

    /** 异常堆栈是否来自 CSSF 代码（逐帧扫描调用栈，命中本模组包名即认定）。 */
    private static boolean isCssfError(Throwable t) {
        for (StackTraceElement e : t.getStackTrace()) {
            if (e.getClassName().startsWith("cn.woshiikun_1145.mcmod.choco.cssf.")) {
                return true;
            }
        }
        return false;
    }
}
