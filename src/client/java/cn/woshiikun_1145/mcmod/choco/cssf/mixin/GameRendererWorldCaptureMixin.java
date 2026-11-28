package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 【作用】背景模糊的世界画面捕获（Iris 光影兼容）：在 {@code GameRenderer.renderWorld}
 *         （yarn，世界+手渲染完成）的 HEAD/TAIL 注入——TAIL 时点=主渲染目标里是完整的世界画面
 *         （无任何 GUI 内容），且主帧缓冲刚由原版/光影管线（Iris 最终 pass 写回后 bindWrite）
 *         完成绑定。此刻立即把世界画面拷贝到 CssfUi 的副本纹理，GUI 阶段的背景模糊直接采样
 *         该副本——避开世界渲染结束与 GUI 绘制之间的所有帧缓冲/纹理单元状态变更（Iris 改绑、
 *         纹理单元解绑等），修复 Iris 下模糊背景只含 GUI 内容（世界丢失）的问题。
 * 【被谁使用】mixin 配置（chocolateservershooterframework.mixins.json client 段）自动应用。
 */
@Mixin(GameRenderer.class)
public class GameRendererWorldCaptureMixin {

    // 世界帧开始：复位"本帧已捕获世界画面"标记（世界未渲染时标记保持 false，
    // 背景模糊回退到调用时点捕获）
    @Inject(method = "renderWorld", at = @At("HEAD"))
    private void cssf$onWorldFrameBegin(RenderTickCounter deltaTracker, CallbackInfo ci) {
        CssfUi.onWorldFrameBegin();
    }

    // 世界帧结束：捕获完整世界画面到副本纹理（捕获失败仅告警，模糊回退调用时点捕获）
    @Inject(method = "renderWorld", at = @At("TAIL"))
    private void cssf$onWorldFrameEnd(RenderTickCounter deltaTracker, CallbackInfo ci) {
        CssfUi.onWorldFrameEnd();
    }
}
