package cn.woshiikun_1145.mcmod.choco.cssf.client.core;

import cn.woshiikun_1145.mcmod.choco.cssf.client.ClientHandshakeState;
import cn.woshiikun_1145.mcmod.choco.cssf.client.hud.HudOverlay;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;

/**
 * 【作用】客户端移动输入冻结器（替代旧的缓慢 255/跳跃提升药水冻结方案）：
 *         每客户端 tick 检查冻结条件（准备阶段=爆破冻结/死斗开局准备，或对局暂停中），
 *         命中时清空玩家的移动输入（前进/侧移/跳跃），视角仍可自由转动；
 *         不清 Y 轴速度（防悬空不掉落），惯性由原版摩擦自然衰减。
 *         观察者视图与非旁观模式排除由 HudOverlay.shouldFreezeMovement 与 isSpectator 双重过滤。
 * 【被谁使用】CssfClient#onInitializeClient（注册 ClientTickEvents.END_CLIENT_TICK）。仅客户端。
 */
@Environment(EnvType.CLIENT)
public class ClientInputFreezer {

    // 单例容器，禁止实例化
    private ClientInputFreezer() {
    }

    /**
     * 【作用】注册客户端 tick 冻结回调（幂等由 Fabric 事件机制保证单次注册生效）。
     * 【被谁使用】CssfClient#onInitializeClient。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(client ->
                ClientModGuardian.run("移动输入冻结", () -> tick(client)));
    }

    /**
     * 【作用】单 tick 冻结推进：玩家在线、握手完成、满足冻结条件（对局准备阶段/暂停中、
     *         非观察者、非旁观模式）时清空移动输入。
     * 【被谁使用】register 注册的 END_CLIENT_TICK 回调。仅客户端。
     * 参数：client 客户端实例
     * 返回值：无
     */
    private static void tick(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) return;
        if (!ClientHandshakeState.isHandshaked()) return;
        if (!HudOverlay.shouldFreezeMovement()) return;
        if (player.isSpectator()) return;
        // 清空移动输入：前进/侧移归零、跳跃抑制；视角转动不受影响
        player.input.movementForward = 0;
        player.input.movementSideways = 0;
        player.input.jumping = false;
    }
}
