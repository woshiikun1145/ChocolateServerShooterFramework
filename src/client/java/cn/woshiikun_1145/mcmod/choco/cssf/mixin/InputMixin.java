package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.hud.HudOverlay;
import net.minecraft.client.input.KeyboardInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 【作用】原版玩家输入计算拦截（移动冻结的实现载体）：玩家移动输入每 tick 由
 *         KeyboardInput.tick 从按键状态重算（完全重写且不调用基类 Input.tick——
 *         此前 mixin 打在基类上永不触发，移动限制因此无效），故在 KeyboardInput.tick
 *         计算完成后强制清零：准备阶段（爆破冻结/死斗开局准备）与对局暂停中，
 *         前进/侧移/跳跃输入全部归零（视角转动不受影响，不清 Y 轴速度防悬空）。
 * 【被谁使用】mixins json client 段注册；由 Mixin 框架织入 KeyboardInput。仅客户端。
 */
@Mixin(KeyboardInput.class)
public class InputMixin {

    /**
     * 【作用】输入计算末尾注入：满足冻结条件（对局准备阶段/暂停中、非观察者、非旁观模式）
     *         时清空移动输入。
     * 【被谁使用】Mixin 框架（KeyboardInput.tick TAIL 织入）。仅客户端。
     * 参数：slowDown 缓速参数（原版逻辑用，此处忽略）；f 缓速系数；ci 取消回调
     * 返回值：无
     */
    @Inject(method = "tick", at = @At("TAIL"))
    private void cssf$freezeInput(boolean slowDown, float f, CallbackInfo ci) {
        if (!HudOverlay.shouldFreezeMovement()) return;
        KeyboardInput self = (KeyboardInput) (Object) this;
        self.movementForward = 0;
        self.movementSideways = 0;
        self.jumping = false;
    }
}
