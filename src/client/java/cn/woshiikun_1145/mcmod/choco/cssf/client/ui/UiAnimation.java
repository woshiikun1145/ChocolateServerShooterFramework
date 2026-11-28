package cn.woshiikun_1145.mcmod.choco.cssf.client.ui;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * 【作用】GUI 动画进度计时器：记录动画起点，按时长输出 0~1 归一化进度（线性），
 *         配合 ModernUi.easeOutCubic 等缓动函数使用。用于主菜单打开/关闭的缩放渐显渐隐。
 * 【被谁使用】MatchMenuScreen（打开/关闭动画）；可复用于其他界面动画。
 */
@Environment(EnvType.CLIENT)
public final class UiAnimation {

    /** 未启动标记（progress 恒为 1，即动画不生效直接到位） */
    private static final long NOT_STARTED = 0;

    private final long durationMs;
    private long startMs = NOT_STARTED;

    public UiAnimation(long durationMs) {
        this.durationMs = Math.max(1, durationMs);
    }

    /** 从头开始播放动画。 */
    public void restart() {
        startMs = System.currentTimeMillis();
    }

    /** 当前归一化进度（0~1；未启动或已到时返回 1）。 */
    public float progress() {
        if (startMs == NOT_STARTED) return 1f;
        long elapsed = System.currentTimeMillis() - startMs;
        if (elapsed >= durationMs) return 1f;
        return Math.max(0f, elapsed / (float) durationMs);
    }

    /** 动画是否已播完（含未启动）。 */
    public boolean done() {
        return progress() >= 1f;
    }
}
