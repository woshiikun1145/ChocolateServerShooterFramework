package cn.woshiikun_1145.mcmod.choco.cssf.client.hud;

import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload.VoteHudEvent;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【作用】投票 HUD 覆盖层（CS2 风格左侧滑入投票面板）：屏幕左侧垂直堆叠的深色半透明面板，
 *         每个面板对应一个进行中的投票（开局投票/踢人投票/加时投票/名牌投票，按 voteId 区分）。
 *         面板内容：白色标题（如"踢出玩家：xxx？"/"是否立刻开局？"/"本局是否显示玩家名牌？"）、
 *         发起者行（"由 xxx 发起投票"）、绿色✔+同意数、红色✘+反对数、剩余时间（客户端本地逐秒递减）、
 *         底部"按 F7 同意 / F8 反对"或"您投票给：同意/反对"。
 *         动画：新投票从屏幕左侧外滑入（约 20 tick=1 秒缓动），END（或本地倒计时归零）后滑出并移除；
 *         多个投票纵向堆叠（间距 6px），滑入/滑出逐帧按实时缓动插值。
 *         配色对齐 CS2 截图：面板 0xC0101010、绿 0xFF3BD14B、红 0xFFE0473B。
 * 【被谁使用】CssfClient#onInitializeClient 调用 init() 注册到 HudRenderCallback；
 *             ClientNetworkHandler 的 VoteHudPayload 接收器调用 onPayload、DISCONNECT 回调调用 clear。
 */
@Environment(EnvType.CLIENT)
public final class VoteHudOverlay implements HudRenderCallback {

    // 饿汉式单例（HudRenderCallback 事件监听器）
    private static final VoteHudOverlay INSTANCE = new VoteHudOverlay();

    // ==================== 样式常量（GUI 缩放坐标，配色对齐参考截图） ====================
    /** 面板底色（深色半透明） */
    private static final int PANEL_BG = 0xC0101010;
    /** 同意/通过色（绿） */
    private static final int COLOR_GREEN = 0xFF3BD14B;
    /** 反对/未通过色（红） */
    private static final int COLOR_RED = 0xFFE0473B;
    /** 次要文字色（发起者行/提示行，灰） */
    private static final int COLOR_MUTED = 0xFFB0B0B0;
    /** 面板宽度（GUI 像素） */
    private static final int PANEL_WIDTH = 134;
    /** 面板内行高 */
    private static final int LINE_H = 9;
    /** 面板内边距 */
    private static final int PADDING = 4;
    /** 面板内容行数：标题/发起者/同意/反对/剩余时间/按键提示 */
    private static final int CONTENT_ROWS = 6;
    /** 多面板纵向堆叠间距 */
    private static final int STACK_GAP = 6;
    /** 面板堆叠起始 y（屏幕高度 1/4 处，左侧） */
    private static final float STACK_TOP_RATIO = 0.32f;
    /** 滑入缓动时长（约 20 tick = 1 秒） */
    private static final long SLIDE_IN_MILLIS = 1000L;
    /** END 后滑出时长 */
    private static final long SLIDE_OUT_MILLIS = 600L;

    /** 单个投票面板条目（voteId 唯一；字段随服务端 START/UPDATE/END 包更新） */
    private static final class Entry {
        String title = "";
        String initiator = "";
        int yes = 0;
        int no = 0;
        /** 本人票态：-1 未投 / 0 反对 / 1 同意（服务端逐玩家定向下发） */
        int myVote = -1;
        /** 本地倒计时基准：收到包时的剩余秒数与收包时间戳（剩余 = base - (now - at)/1000） */
        int baseRemaining = 0;
        long remainingAt = System.currentTimeMillis();
        /** START 时刻（滑入动画起点，final 保证重建面板时重新计时） */
        final long bornAt = System.currentTimeMillis();
        /** 是否已结束（END 到达或本地倒计时归零） */
        boolean ended = false;
        /** END 时刻（滑出动画起点） */
        long endedAt = 0;
        /** 结束结果（仅 ended=true 时有意义） */
        boolean passed = false;
    }

    // 进行中的投票面板（voteId → 条目；LinkedHashMap 保持发起顺序实现自上而下堆叠）
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    private VoteHudOverlay() {
    }

    /**
     * 【作用】注册投票 HUD 渲染回调（HudRenderCallback，游戏内每帧渲染）。
     * 【被谁使用】仅被 CssfClient#onInitializeClient 调用一次。
     */
    public static void init() {
        HudRenderCallback.EVENT.register((context, tickCounter) ->
                cn.woshiikun_1145.mcmod.choco.cssf.client.core.ClientModGuardian.run(LangUtil.trs("cssf.hud.where_vote_render"), () -> INSTANCE.onHudRender(context, tickCounter)));
    }

    /**
     * 【作用】处理服务端投票 HUD 状态包：START 新建面板（滑入）、UPDATE 刷新票数/剩余秒数/
     *         本人票态、END 标记结果（附结果滑出）。丢失 START 时 UPDATE 可重建面板（丢包降级），
     *         未知 voteId 的 END 忽略。
     * 【被谁使用】ClientNetworkHandler 的 VoteHudPayload 接收器（客户端主线程）。
     */
    public static void onPayload(VoteHudPayload payload) {
        if (payload == null || payload.voteId() == null || payload.voteId().isEmpty()) return;
        String voteId = payload.voteId();
        Entry entry = INSTANCE.entries.get(voteId);
        if (payload.event() == VoteHudEvent.START) {
            // 重复 START（同 voteId 面板未清）：移除重建，保证滑入动画重新播放
            INSTANCE.entries.remove(voteId);
            entry = new Entry();
            INSTANCE.entries.put(voteId, entry);
        } else if (entry == null) {
            if (payload.event() == VoteHudEvent.UPDATE) {
                // 丢失 START 的降级：以 UPDATE 重建面板（保持 HUD 可用）
                entry = new Entry();
                INSTANCE.entries.put(voteId, entry);
            } else {
                // END 无对应面板：直接忽略
                return;
            }
        }
        entry.title = payload.title() == null ? "" : payload.title();
        entry.initiator = payload.initiator() == null ? "" : payload.initiator();
        entry.yes = Math.max(0, payload.yesVotes());
        entry.no = Math.max(0, payload.noVotes());
        entry.myVote = payload.myVote();
        entry.baseRemaining = Math.max(0, payload.remainingSeconds());
        entry.remainingAt = System.currentTimeMillis();
        if (payload.event() == VoteHudEvent.END) {
            entry.ended = true;
            entry.endedAt = System.currentTimeMillis();
            entry.passed = payload.passed();
        }
    }

    /** 【作用】清空全部投票面板（断线/换服时复位，防残留上一服务器数据）。
     *  【被谁使用】ClientNetworkHandler 的 DISCONNECT 回调。 */
    public static void clear() {
        INSTANCE.entries.clear();
    }

    /**
     * 【作用】每帧渲染左侧投票面板堆叠：先清理已结束（滑出完成）的面板，再按发起顺序
     *         自上而下堆叠绘制（深色半透明底、标题、发起者、✔/✘ 票数、剩余时间、按键提示），
     *         滑入/滑出按实时毫秒缓动插值（新面板从屏幕左侧外滑入，END 后滑出并移除）。
     * 【被谁使用】HudRenderCallback（init 注册后由渲染循环每帧回调）。
     */
    @Override
    public void onHudRender(DrawContext context, net.minecraft.client.render.RenderTickCounter tickCounter) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.options == null) return;
        TextRenderer textRenderer = client.textRenderer;
        if (textRenderer == null) return;
        long now = System.currentTimeMillis();

        // 清理已结束且滑出动画完成的面板
        Iterator<Map.Entry<String, Entry>> it = INSTANCE.entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> e = it.next();
            Entry entry = e.getValue();
            if (!entry.ended) {
                // 本地倒计时归零（服务端 END 丢失/延迟时兜底）：按未通过处理并开始滑出
                if (remainingSecondsOf(entry, now) <= 0 && entry.baseRemaining > 0) {
                    entry.ended = true;
                    entry.endedAt = now;
                    entry.passed = false;
                }
            }
            if (entry.ended && now - entry.endedAt > SLIDE_OUT_MILLIS) {
                it.remove();
            }
        }
        if (INSTANCE.entries.isEmpty()) return;

        int scaledHeight = context.getScaledWindowHeight();
        int panelHeight = PADDING * 2 + CONTENT_ROWS * LINE_H;
        float y = scaledHeight * STACK_TOP_RATIO;

        for (Entry entry : INSTANCE.entries.values()) {
            // 水平偏移：滑入（左外 → 0）或滑出（0 → 左外）缓动
            float offsetX;
            if (entry.ended) {
                float outProgress = MathHelper.clamp((now - entry.endedAt) / (float) SLIDE_OUT_MILLIS, 0f, 1f);
                offsetX = -PANEL_WIDTH * easeInCubic(outProgress);
            } else {
                float inProgress = MathHelper.clamp((now - entry.bornAt) / (float) SLIDE_IN_MILLIS, 0f, 1f);
                offsetX = -PANEL_WIDTH * (1f - easeOutCubic(inProgress));
            }

            int x = (int) offsetX;
            int top = Math.round(y);
            int bottom = top + panelHeight;
            int left = x;
            int right = x + PANEL_WIDTH;

            // 深色半透明面板底
            context.fill(left, top, right, bottom, PANEL_BG);

            int textX = left + PADDING;
            int rowY = top + PADDING;

            // 行 1：标题（白色，超宽截断加 …）
            context.drawText(textRenderer, clip(textRenderer, entry.title, PANEL_WIDTH - PADDING * 2),
                    textX, rowY, 0xFFFFFFFF, true);
            rowY += LINE_H;

            // 行 2：发起者行（灰）
            String initiatorLine = (entry.initiator == null || entry.initiator.isEmpty())
                    ? LangUtil.trs("cssf.hud.vote_initiator_none") : LangUtil.trs("cssf.hud.vote_initiator", entry.initiator);
            context.drawText(textRenderer, clip(textRenderer, initiatorLine, PANEL_WIDTH - PADDING * 2),
                    textX, rowY, COLOR_MUTED, true);
            rowY += LINE_H;

            // 行 3：绿色✔ + 同意数（数右对齐）
            context.drawText(textRenderer, Text.literal("✔"), textX, rowY, COLOR_GREEN, true);
            String yesText = String.valueOf(entry.yes);
            context.drawText(textRenderer, Text.literal(yesText),
                    right - PADDING - textRenderer.getWidth(yesText), rowY, COLOR_GREEN, true);
            rowY += LINE_H;

            // 行 4：红色✘ + 反对数（数右对齐）
            context.drawText(textRenderer, Text.literal("✘"), textX, rowY, COLOR_RED, true);
            String noText = String.valueOf(entry.no);
            context.drawText(textRenderer, Text.literal(noText),
                    right - PADDING - textRenderer.getWidth(noText), rowY, COLOR_RED, true);
            rowY += LINE_H;

            // 行 5：剩余时间（已结束显示结果）
            if (entry.ended) {
                String resultText = entry.passed ? LangUtil.trs("cssf.hud.vote_passed") : LangUtil.trs("cssf.hud.vote_failed");
                context.drawText(textRenderer, Text.literal(resultText), textX, rowY,
                        entry.passed ? COLOR_GREEN : COLOR_RED, true);
            } else {
                int remaining = Math.max(0, remainingSecondsOf(entry, now));
                context.drawText(textRenderer, LangUtil.tr("cssf.hud.vote_remaining", remaining),
                        textX, rowY, COLOR_MUTED, true);
            }
            rowY += LINE_H;

            // 行 6：按键提示（未投票）/ 本人票态回显（已投票）
            String hint;
            int hintColor;
            if (entry.myVote == 1) {
                hint = LangUtil.trs("cssf.hud.vote_mine_yes");
                hintColor = COLOR_GREEN;
            } else if (entry.myVote == 0) {
                hint = LangUtil.trs("cssf.hud.vote_mine_no");
                hintColor = COLOR_RED;
            } else {
                hint = LangUtil.trs("cssf.hud.vote_hint_keys");
                hintColor = COLOR_MUTED;
            }
            context.drawText(textRenderer, Text.literal(hint), textX, rowY, hintColor, true);

            // 下一块面板向下堆叠（间距 6px）
            y += panelHeight + STACK_GAP;
        }
    }

    // 面板本地剩余秒数：以最近一次收包的剩余秒数为基准按实时递减（服务端每票更新一次基准）
    private static int remainingSecondsOf(Entry entry, long now) {
        long elapsedMillis = Math.max(0, now - entry.remainingAt);
        return entry.baseRemaining - (int) (elapsedMillis / 1000L);
    }

    // 缓动函数：滑入 ease-out（先快后慢）
    private static float easeOutCubic(float p) {
        float q = 1f - p;
        return 1f - q * q * q;
    }

    // 缓动函数：滑出 ease-in（先慢后快）
    private static float easeInCubic(float p) {
        return p * p * p;
    }

    // 文本按面板宽度截断（超宽追加 …；纯客户端展示，不影响服务端数据）
    private static Text clip(TextRenderer textRenderer, String text, int maxWidth) {
        if (text == null || text.isEmpty()) return Text.literal("");
        if (textRenderer.getWidth(text) <= maxWidth) return Text.literal(text);
        String ellipsis = "…";
        int cut = text.length();
        while (cut > 0 && textRenderer.getWidth(text.substring(0, cut) + ellipsis) > maxWidth) {
            cut--;
        }
        return Text.literal(text.substring(0, Math.max(0, cut)) + ellipsis);
    }
}
