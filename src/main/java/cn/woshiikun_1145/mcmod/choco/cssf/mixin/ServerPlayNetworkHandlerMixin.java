package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombInteractionManager;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 【作用】服务端玩家动作包拦截（C4 主动扔出）：玩家按丢弃键（Q 丢单个 / Ctrl+Q 丢整组）时，
 *         若主手为 cssf:c4 且玩家在活跃对局中，转换为 C4 掉落实体（cssf:item_c4，沿视线抛出）
 *         并取消原版 minecraft:item 掉落物生成——满足"C4 携带者主动扔出时 minecraft:item 的
 *         C4 变为 cssf:item_c4"的需求；非对局丢弃走原版不受影响。
 * 【被谁使用】mixins json 服务端段注册；由 Mixin 框架织入 ServerPlayNetworkHandler。仅服务端。
 */
@Mixin(ServerPlayNetworkHandler.class)
public class ServerPlayNetworkHandlerMixin {

    /**
     * 【作用】拦截玩家动作包：DROP_ITEM / DROP_ALL_ITEMS 且命中 C4 扔出转换时取消原版掉落处理。
     * 【被谁使用】Mixin 框架（onPlayerAction HEAD 织入）。仅服务端。
     * 参数：packet 玩家动作包；ci 取消回调
     * 返回值：无
     */
    @Inject(method = "onPlayerAction", at = @At("HEAD"), cancellable = true)
    private void cssf$interceptC4Drop(PlayerActionC2SPacket packet, CallbackInfo ci) {
        PlayerActionC2SPacket.Action action = packet.getAction();
        if (action != PlayerActionC2SPacket.Action.DROP_ITEM
                && action != PlayerActionC2SPacket.Action.DROP_ALL_ITEMS) {
            return;
        }
        ServerPlayerEntity player = ((ServerPlayNetworkHandler) (Object) this).player;
        if (BombInteractionManager.tryConvertC4Drop(player, action == PlayerActionC2SPacket.Action.DROP_ALL_ITEMS)) {
            ci.cancel();
        }
    }
}
