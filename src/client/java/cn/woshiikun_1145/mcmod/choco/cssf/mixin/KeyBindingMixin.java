package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.CssfClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 【作用】原版键位冲突修复（仅限 CSSF 安放/拆除键）：KeyBinding.setKeyPressed/onKeyPressed
 *         只通过 KEY_TO_BINDINGS（按键 → 单个绑定）分发按键事件——当自定义安放/拆除键与
 *         原版使用键等绑定同一按键时，注册顺序靠后的键位覆盖靠前的，被覆盖者永远收不到
 *         按压状态（表现为"键位设置不生效"或"原版右键失效"）。
 *         本 mixin 仅在冲突绑定中包含 CSSF 的安放/拆除键时接管分发（遍历全部注册键位，
 *         所有绑定到该按键的键位同步按压/释放/计数）；其余情况一律放行原版逻辑——
 *         0/1 个绑定命中时原版本就只处理这一个绑定；与其他模组键位之间的冲突不属于
 *         本模组修复范围，取消原版方法体反而会破坏其他模组对原版方法的注入
 *         （此前 YSM 动作轮盘无法打开即由此导致）。
 * 【被谁使用】chocolateservershooterframework.mixins.json（client 列表）。仅客户端。
 */
@Mixin(KeyBinding.class)
public abstract class KeyBindingMixin {

    @Inject(method = "setKeyPressed", at = @At("HEAD"), cancellable = true)
    private static void cssf$setKeyPressedAll(InputUtil.Key key, boolean pressed, CallbackInfo ci) {
        if (cssf$applyToAll(key, pressed, false)) {
            ci.cancel();
        }
    }

    @Inject(method = "onKeyPressed", at = @At("HEAD"), cancellable = true)
    private static void cssf$onKeyPressedAll(InputUtil.Key key, CallbackInfo ci) {
        if (cssf$applyToAll(key, true, true)) {
            ci.cancel();
        }
    }

    /**
     * 向所有绑定到 key 的键位分发按键事件：pressed=true 时按压，false 时释放；
     * countPress=true 时同时累加按压计数（等价原版 onKeyPressed，供 wasPressed 消费）。
     * @return 是否需要取消原版的单绑定分发逻辑
     */
    private static boolean cssf$applyToAll(InputUtil.Key key, boolean pressed, boolean countPress) {
        // 收集绑定到该按键的全部键位
        java.util.List<KeyBinding> matched = new java.util.ArrayList<>();
        for (KeyBinding binding : KeyBindingAccessor.cssf$getKeysById().values()) {
            if (((KeyBindingAccessor) binding).cssf$getBoundKey().equals(key)) {
                matched.add(binding);
            }
        }
        // 0/1 个命中：原版本就只处理这一个绑定，直接放行原版逻辑
        if (matched.size() <= 1) {
            return false;
        }
        // 多绑定冲突但不含 CSSF 安放/拆除键：不属于本模组修复范围，放行原版逻辑
        // （键位未注册完成时字段为 null，同样放行）
        if (CssfClient.keyPlantBomb == null && CssfClient.keyDefuseBomb == null
                || !matched.contains(CssfClient.keyPlantBomb)
                && !matched.contains(CssfClient.keyDefuseBomb)) {
            return false;
        }
        // 冲突涉及 CSSF 安放/拆除键才接管分发：全部键位同步按压/计数
        for (KeyBinding binding : matched) {
            binding.setPressed(pressed);
            if (countPress) {
                KeyBindingAccessor accessor = (KeyBindingAccessor) binding;
                accessor.cssf$setTimesPressed(accessor.cssf$getTimesPressed() + 1);
            }
        }
        return true;
    }
}
