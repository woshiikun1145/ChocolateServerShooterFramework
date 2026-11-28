package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

/**
 * 【作用】匹配成功确认界面（弹出式，服务端两步流程驱动）：
 *         第一步（step=TEAM）提示匹配成功并询问偏爱队伍（T 方 / CT 方 / 无偏好），
 *         第二步（step=NAMETAGS）名牌显示投票（显示 / 隐藏）；每步 10 秒倒计时，
 *         超时由服务端按默认值处理（偏好=无偏好、投票=弃票），客户端无需本地兜底提交。
 *         收到 step=DONE（开局已发起）时自动关闭。瞬开瞬关，不暂停游戏。
 * 【被谁使用】ClientNetworkHandler 的 MatchReadyPayload 接收器（收到 TEAM/NAMETAGS 时打开/更新，
 *           收到 DONE 时关闭）。
 */
@Environment(EnvType.CLIENT)
public class MatchReadyScreen extends Screen {

    private static final int PANEL_W = 300;
    private static final int PANEL_H = 170;

    /** 被本界面覆盖的原有界面（打开前客户端的当前界面）：渲染时先绘制它再叠毛玻璃与弹窗，
     *  关闭（DONE/确定后）时恢复回该界面——弹窗表现为"在原有界面之上"而非替换。 */
    private final Screen behind;
    /** 流程当前步骤（STEP_START_VOTE/TEAM/NAMETAGS，updateTo 可随服务端阶段推进切换） */
    private String step;
    private String mapName;
    private String modeName;
    /** 本步截止时间（毫秒），由服务端下发的 remainingSeconds 换算，本地按真实时间倒计时显示 */
    private long deadline;
    /** 已提交本步选择（提交后按钮区替换为等待提示） */
    private boolean submitted = false;

    /** 本帧按钮命中表（render 期登记，mouseClicked 命中执行动作） */
    private final List<ChoiceBtn> buttons = new ArrayList<>();
    private record ChoiceBtn(int x, int y, int w, int h, String action) {}

    public MatchReadyScreen(String step, String mapName, String modeName, int remainingSeconds, Screen behind) {
        super(LangUtil.tr("cssf.gui.ready.title"));
        this.behind = behind;
        applyStep(step, mapName, modeName, remainingSeconds);
    }

    /** 服务端阶段推进时更新本界面状态（保持底层原有界面不变）。 */
    public void updateTo(String step, String mapName, String modeName, int remainingSeconds) {
        applyStep(step, mapName, modeName, remainingSeconds);
    }

    private void applyStep(String step, String mapName, String modeName, int remainingSeconds) {
        this.step = step;
        this.mapName = mapName;
        this.modeName = modeName;
        this.deadline = System.currentTimeMillis() + Math.max(0, remainingSeconds) * 1000L;
        this.submitted = false;
        this.buttons.clear();
    }

    @Override
    protected void init() {
        super.init();
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        buttons.clear();

        // 原有界面之上渲染：先绘制被覆盖的界面（视觉保留），再在其上叠毛玻璃与弹窗
        if (behind != null) {
            behind.render(context, mouseX, mouseY, delta);
        }
        CssfUi.drawConfiguredBlur();
        int px = (this.width - PANEL_W) / 2;
        int py = (this.height - PANEL_H) / 2;
        CssfUi.drawRoundedRect(px, py, px + PANEL_W, py + PANEL_H, 10,
                ModernUi.PANEL_BG, ModernUi.PANEL_BORDER, 1f);

        int cx = px + PANEL_W / 2;
        int y = py + 16;
        boolean voteStep = MatchReadyPayload.STEP_START_VOTE.equals(step);
        boolean teamStep = MatchReadyPayload.STEP_TEAM.equals(step);

        // 标题与地图/模式
        context.drawCenteredTextWithShadow(textRenderer,
                LangUtil.tr(voteStep ? "cssf.gui.ready.title_vote"
                        : teamStep ? "cssf.gui.ready.title_matched" : "cssf.gui.ready.title_settings"),
                cx, y, ModernUi.accent());
        y += 16;
        if (voteStep) {
            context.drawCenteredTextWithShadow(textRenderer,
                    LangUtil.tr("cssf.gui.ready.map_full", mapName, modeName),
                    cx, y, ModernUi.TEXT_SECONDARY);
        } else {
            context.drawCenteredTextWithShadow(textRenderer,
                    LangUtil.tr("cssf.gui.ready.map_mode", mapName, modeName), cx, y, ModernUi.TEXT_SECONDARY);
        }
        y += 20;

        // 问题与超时说明
        String question = voteStep ? LangUtil.trs("cssf.gui.ready.q_vote")
                : teamStep ? LangUtil.trs("cssf.gui.ready.q_team") : LangUtil.trs("cssf.gui.ready.q_nametags");
        String timeoutNote = voteStep ? LangUtil.trs("cssf.gui.ready.timeout_vote")
                : teamStep ? LangUtil.trs("cssf.gui.ready.timeout_team") : LangUtil.trs("cssf.gui.ready.timeout_nametags");
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(question), cx, y, ModernUi.TEXT_PRIMARY);
        y += 14;
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(timeoutNote), cx, y, ModernUi.TEXT_FADED);
        y += 24;

        // 倒计时
        int remaining = (int) Math.max(0, (deadline - System.currentTimeMillis()) / 1000L);
        context.drawCenteredTextWithShadow(textRenderer,
                LangUtil.tr("cssf.gui.ready.countdown", remaining), cx, y, remaining <= 3 ? ModernUi.DANGER : ModernUi.TEXT_SECONDARY);
        y += 20;

        // 按钮区（提交后显示等待提示；动作在 mouseClicked 统一命中执行）
        if (submitted) {
            context.drawCenteredTextWithShadow(textRenderer, LangUtil.tr("cssf.gui.ready.submitted"),
                    cx, y + 6, ModernUi.TEXT_SECONDARY);
        } else if (voteStep) {
            int bw = 125;
            int gap = 10;
            int rowX = cx - (bw * 2 + gap) / 2;
            rowX = choiceButton(context, rowX, y, bw, LangUtil.trs("cssf.gui.ready.btn_yes"), "YES", mouseX, mouseY);
            choiceButton(context, rowX + gap, y, bw, LangUtil.trs("cssf.gui.ready.btn_no"), "NO", mouseX, mouseY);
        } else if (teamStep) {
            int bw = 80;
            int gap = 10;
            int rowX = cx - (bw * 3 + gap * 2) / 2;
            rowX = choiceButton(context, rowX, y, bw, LangUtil.trs("cssf.gui.ready.btn_t"), "T", mouseX, mouseY);
            rowX = choiceButton(context, rowX + gap, y, bw, LangUtil.trs("cssf.gui.ready.btn_ct"), "CT", mouseX, mouseY);
            choiceButton(context, rowX + gap, y, bw, LangUtil.trs("cssf.gui.ready.btn_none"), "NONE", mouseX, mouseY);
        } else {
            int bw = 125;
            int gap = 10;
            int rowX = cx - (bw * 2 + gap) / 2;
            rowX = choiceButton(context, rowX, y, bw, LangUtil.trs("cssf.gui.ready.btn_show"), "SHOW", mouseX, mouseY);
            choiceButton(context, rowX + gap, y, bw, LangUtil.trs("cssf.gui.ready.btn_hide"), "HIDE", mouseX, mouseY);
        }
    }

    /** 绘制一个选择按钮并登记命中矩形；返回按钮右缘 X（供排布）。 */
    private int choiceButton(DrawContext context, int x, int y, int w, String label,
                             String action, int mouseX, int mouseY) {
        boolean hover = ModernUi.inRect(mouseX, mouseY, x, y, w, 22);
        ModernUi.accentButton(context, textRenderer, x, y, w, 22, label, hover, false);
        buttons.add(new ChoiceBtn((int) x, (int) y, w, 22, action));
        return (int) x + w;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0 && !submitted) {
            // 按步骤路由回包动作：开局投票 / 队伍偏好 / 名牌投票
            MatchActionPayload.ActionType action;
            if (MatchReadyPayload.STEP_START_VOTE.equals(step)) {
                action = MatchActionPayload.ActionType.MATCH_READY_START_VOTE;
            } else if (MatchReadyPayload.STEP_TEAM.equals(step)) {
                action = MatchActionPayload.ActionType.MATCH_READY_TEAM;
            } else {
                action = MatchActionPayload.ActionType.MATCH_READY_VOTE;
            }
            for (ChoiceBtn b : buttons) {
                if (ModernUi.inRect(mouseX, mouseY, b.x(), b.y(), b.w(), b.h())) {
                    ClientPlayNetworking.send(new MatchActionPayload(action, "", 0, b.action()));
                    submitted = true;
                    return true;
                }
            }
        }
        // 吞掉全部点击（防穿透到下层）
        return true;
    }

    // 背景由 render() 自绘（毛玻璃 + 面板），不使用原版背景
    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // 留空
    }

    // ESC/任意键吞掉（不关闭界面：流程由服务端超时推进）
    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        return true;
    }

    /** 流程结束（DONE）或外部要求时关闭：恢复回被覆盖的原有界面（无则退出到游戏）。 */
    @Override
    public void close() {
        if (this.client != null) {
            this.client.setScreen(behind);
        }
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
