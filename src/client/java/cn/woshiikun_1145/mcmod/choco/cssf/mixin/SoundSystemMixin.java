package cn.woshiikun_1145.mcmod.choco.cssf.mixin;

import cn.woshiikun_1145.mcmod.choco.cssf.client.cache.ClientConfig;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.SoundSystem;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 【作用】模组音效音量控制：SoundSystem.getAdjustedVolume(SoundInstance) 是所有 MC 音效播放
 *         的最终音量来源（含服务端广播的 PlaySoundS2CPacket），在返回值上按客户端配置的
 *         模组音效音量倍率（ClientConfig.soundEffectsVolume，0~4，1=100%）缩放命名空间为
 *         cssf 的音效；其他命名空间（原版/其他模组）不受影响。
 *         MVP 音乐不经过 MC 声音系统（JLayer 直播 PCM），音量由 ClientConfig.mvpMusicVolume
 *         在 MvpMusicPlayer 独立控制。
 * 【被谁使用】chocolateservershooterframework.mixins.json（client 列表）。仅客户端。
 */
@Mixin(SoundSystem.class)
public abstract class SoundSystemMixin {

    @Inject(method = "getAdjustedVolume(Lnet/minecraft/client/sound/SoundInstance;)F",
            at = @At("RETURN"), cancellable = true)
    private void cssf$scaleModSoundVolume(SoundInstance sound, CallbackInfoReturnable<Float> cir) {
        // 【作用】闪光弹致盲声音屏蔽（移植 CounterStrikeGrenades 的 PlaySoundEvent 逻辑）：
        //         致盲期间非豁免音效音量置 0（豁免判定见 FlashbangBlindEffectRenderer.isSuppressed）
        if (cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.FlashbangEffects.FlashbangBlindEffectRenderer.isSuppressed(sound)) {
            cir.setReturnValue(0f);
            return;
        }
        if (cir.getReturnValueF() <= 0f) return;
        Identifier id = sound.getId();
        if (id == null || !ClientConfig.MOD_SOUND_NAMESPACE.equals(id.getNamespace())) return;
        float mult = ClientConfig.getSoundEffectsVolume();
        if (mult != 1.0f) {
            cir.setReturnValue(cir.getReturnValueF() * mult);
        }
    }
}
