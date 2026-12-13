package cn.woshiikun_1145.mcmod.choco.cssf.client.screen;

import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ui.ModernUi;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 【作用】匹配成功确认界面（弹出式，服务端三阶段流程驱动，CS2 弹窗样式重设计）：
 *         深灰圆角大面板 + 主题色标题 + 右上角 × 关闭按钮 + 已匹配玩家名单（本人主题色高亮）+
 *         选择按钮行（开局投票=是/否/弃权；队伍偏好=T/CT/无偏好，死斗对局服务端跳过此步；
 *         名牌投票=显示/隐藏/弃权）+ 投票状况卡片（主题色描边圆角，是/否/弃权名单实时更新）。
 *         打开渐显放大（150ms）/ 关闭渐隐缩小（150ms 播完才真正退出）。
 *         × / ESC 关闭为临时隐藏：服务端任何投票更新或阶段推进包都会重新弹出（修复
 *         "关闭后不再弹出无法继续投票"问题），直到收到 DONE 流程结束才真正关闭。
 *         每步 10 秒倒计时，超时由服务端按默认值处理（投票=反对、偏好=无偏好、名牌=弃票）。
 * 【被谁使用】ClientNetworkHandler 的 MatchReadyPayload 接收器（收到 START_VOTE/TEAM/NAMETAGS
 *           时打开/更新，收到 DONE 时关闭）；ClientDebugCommands（match_succeeded 本地模拟）。
 */
@Environment(EnvType.CLIENT)
public class MatchReadyScreen extends Screen {

    // ==================== 面板布局常量（GUI 缩放坐标） ====================
    private static final int PANEL_W = 340;
    private static final int PANEL_H = 196;
    private static final int BTN_W = 88;
    private static final int BTN_H = 24;
    /** 弹出/退出动画时长（毫秒） */
    private static final long ANIM_MS = 150;

    /** 被本界面覆盖的原有界面（打开前客户端的当前界面）：渲染时先绘制它再叠毛玻璃与弹窗，
     *  关闭（DONE/动画完成）时恢复回该界面——弹窗表现为"在原有界面之上"而非替换。 */
    private final Screen behind;
    /** 流程当前步骤（STEP_START_VOTE/TEAM/NAMETAGS，updateTo 可随服务端阶段推进切换） */
    private String step;
    private String mapName;
    private String modeName;
    /** 本步截止时间（毫秒），由服务端下发的 remainingSeconds 换算，本地按真实时间倒计时显示 */
    private long deadline;
    /** 已提交本步选择（提交后按钮禁用，等待其他玩家） */
    private boolean submitted = false;
    /** 已匹配玩家名单（解析自 playersJson，玩家行展示，本人高亮） */
    private List<String> playerNames = List.of();
    /** 投票状况名单（解析自 votesJson：yes/no/abstain 三组名字列表，名牌投票行标签换显示/隐藏） */
    private final Map<String, List<String>> voteGroups = new HashMap<>();

    // ==================== 动画状态 ====================
    /** 打开动画起点（毫秒） */
    private final long openAt = System.currentTimeMillis();
    /** 关闭动画起点（0=未在关闭中）；播完才真正 setScreen(behind) */
    private long closeAt = 0;
    /** 关闭完成标记（防止重复触发 finishClose） */
    private boolean closeFinished = false;

    /** 本帧按钮命中表（render 期登记，mouseClicked 命中执行动作） */
    private final List<ChoiceBtn> buttons = new ArrayList<>();
    private record ChoiceBtn(int x, int y, int w, int h, String action) {}

    public MatchReadyScreen(String step, String mapName, String modeName, int remainingSeconds,
                            int yesVotes, int noVotes, int totalVoters,
                            String playersJson, String votesJson, Screen behind) {
        super(LangUtil.tr("cssf.gui.ready.title"));
        this.behind = behind;
        applyStep(step, mapName, modeName, remainingSeconds, yesVotes, noVotes, totalVoters,
                playersJson, votesJson);
    }

    /**
     * 服务端阶段推进/投票更新时更新本界面状态（保持底层原有界面不变）。
     * 同一阶段的投票更新广播（阶段①②③都会在玩家投票后推送）：保留已提交状态与倒计时，
     * 仅刷新玩家名单与投票状况名单（实时票数已由 votesJson 的分项名单完整表达）。
     */
    public void updateTo(String step, String mapName, String modeName, int remainingSeconds,
                         int yesVotes, int noVotes, int totalVoters,
                         String playersJson, String votesJson) {
        if (step != null && step.equals(this.step)) {
            this.playerNames = parseNames(playersJson);
            parseVotes(votesJson);
            return;
        }
        applyStep(step, mapName, modeName, remainingSeconds, yesVotes, noVotes, totalVoters,
                playersJson, votesJson);
    }

    private void applyStep(String step, String mapName, String modeName, int remainingSeconds,
                           int yesVotes, int noVotes, int totalVoters,
                           String playersJson, String votesJson) {
        this.step = step;
        this.mapName = mapName;
        this.modeName = modeName;
        this.deadline = System.currentTimeMillis() + Math.max(0, remainingSeconds) * 1000L;
        this.submitted = false;
        this.buttons.clear();
        this.playerNames = parseNames(playersJson);
        parseVotes(votesJson);
    }

    /** 【作用】解析玩家名单 JSON（名字数组）；损坏时返回空列表。 */
    private static List<String> parseNames(String json) {
        List<String> names = new ArrayList<>();
        if (json == null || json.isEmpty()) return names;
        try {
            JsonElement root = JsonParser.parseString(json);
            if (root.isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray()) {
                    if (el.isJsonPrimitive()) names.add(el.getAsString());
                }
            }
        } catch (Exception ignored) {
        }
        return names;
    }

    /** 【作用】解析投票状况 JSON（{"yes":[...],"no":[...],"abstain":[...]}）；损坏时保留旧值清空。 */
    private void parseVotes(String json) {
        voteGroups.clear();
        for (String key : new String[]{"yes", "no", "abstain"}) {
            voteGroups.put(key, new ArrayList<>());
        }
        if (json == null || json.isEmpty()) return;
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            for (String key : voteGroups.keySet()) {
                JsonElement arr = o.get(key);
                if (arr != null && arr.isJsonArray()) {
                    for (JsonElement el : arr.getAsJsonArray()) {
                        if (el.isJsonPrimitive()) voteGroups.get(key).add(el.getAsString());
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void init() {
        super.init();
    }

    /**
     * 【作用】当前动画进度（0~1）：打开渐显放大，关闭中反向渐隐缩小；easing=easeOutCubic。
     */
    private float animProgress() {
        long now = System.currentTimeMillis();
        float t;
        if (closeAt > 0) {
            t = 1f - clamp01((now - closeAt) / (float) ANIM_MS);
        } else {
            t = clamp01((now - openAt) / (float) ANIM_MS);
        }
        // easeOutCubic
        return 1f - (1f - t) * (1f - t) * (1f - t);
    }

    /** 【作用】按当前动画 alpha 系数调暗颜色（渐显/渐隐作用于面板全部元素）。 */
    private static int withAnimAlpha(int argb, float t) {
        int a = (int) (((argb >>> 24) & 0xFF) * t);
        return (argb & 0xFFFFFF) | (a << 24);
    }

    /** 【作用】钳制到 [0,1]。 */
    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        buttons.clear();

        // 原有界面之上渲染：先绘制被覆盖的界面（视觉保留），再在其上叠毛玻璃与弹窗
        if (behind != null) {
            behind.render(context, mouseX, mouseY, delta);
        }
        // 先提交批处理内容（保证 behind 界面完整落屏），模糊实时捕获当前画面（无残留）
        context.draw();
        CssfUi.drawConfiguredBlur();

        float anim = animProgress();
        // 关闭动画播完：真正退出（恢复被覆盖界面）
        if (closeAt > 0 && anim <= 0.01f && !closeFinished) {
            closeFinished = true;
            close();
            return;
        }

        int px = (this.width - PANEL_W) / 2;
        int py = (this.height - PANEL_H) / 2;

        // 弹出动画：面板内容绕中心缩放（0.94→1.0）+ 全元素 alpha 渐变
        context.getMatrices().push();
        float scale = 0.94f + 0.06f * anim;
        int cx = px + PANEL_W / 2;
        int cy = py + PANEL_H / 2;
        context.getMatrices().translate(cx, cy, 0);
        context.getMatrices().scale(scale, scale, 1f);
        context.getMatrices().translate(-cx, -cy, 0);

        int accent = ModernUi.accent();

        // 深灰圆角面板（强制完全不透明：半透明底色会让下层界面/HUD 的文字透出淡淡字形，
        // 表现为"底部文字穿透"；保留 PANEL_BG 的 RGB 以兼容深浅主题，alpha 固定 0xFF 再乘动画系数）
        CssfUi.drawRoundedRect(px, py, px + PANEL_W, py + PANEL_H, 12,
                withAnimAlpha(ModernUi.PANEL_BG | 0xFF000000, anim),
                withAnimAlpha(ModernUi.PANEL_BORDER, anim), 1f);

        int ix = px + 16;
        int iw = PANEL_W - 32;
        int y = py + 12;

        // 标题（居中，主题色）
        String title = LangUtil.trs(voteStep() ? "cssf.gui.ready.title_vote"
                : teamStep() ? "cssf.gui.ready.title_matched" : "cssf.gui.ready.title_settings");
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(title),
                cx, y, withAnimAlpha(accent, anim));
        y += 14;

        // 地图/模式（副标题）
        if (!voteStep()) {
            context.drawCenteredTextWithShadow(textRenderer,
                    Text.literal(LangUtil.trs("cssf.gui.ready.map_mode", mapName, modeName)),
                    cx, y, withAnimAlpha(ModernUi.TEXT_SECONDARY, anim));
            y += 12;
        }

        // 问题/说明文字（居中）
        String question = voteStep() ? LangUtil.trs("cssf.gui.ready.q_vote")
                : weatherStep() ? LangUtil.trs("cssf.gui.ready.q_weather")
                : teamStep() ? LangUtil.trs("cssf.gui.ready.q_team") : LangUtil.trs("cssf.gui.ready.q_nametags");
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(question), cx, y,
                withAnimAlpha(ModernUi.TEXT_PRIMARY, anim));
        y += 14;

        // 已匹配玩家名单（本人主题色高亮）
        String myName = client != null && client.player != null
                ? client.player.getName().getString() : "";
        drawPlayerLine(context, ix, iw, y, myName, anim);
        y += 16;

        // 按钮行（已提交后显示等待提示）
        if (submitted) {
            String waiting = LangUtil.trs("cssf.gui.ready.submitted");
            context.drawCenteredTextWithShadow(textRenderer, Text.literal(waiting), cx, y + BTN_H / 2 - 4,
                    withAnimAlpha(ModernUi.TEXT_SECONDARY, anim));
        } else if (voteStep()) {
            int totalW = BTN_W * 3 + 10 * 2;
            int bx = cx - totalW / 2;
            bx = drawChoiceButton(context, bx, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_yes"),
                    "YES", mouseX, mouseY, anim, true);
            bx = drawChoiceButton(context, bx + 10, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_no"),
                    "NO", mouseX, mouseY, anim, true);
            drawChoiceButton(context, bx + 10, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_abstain"),
                    "ABSTAIN", mouseX, mouseY, anim, true);
        } else if (weatherStep()) {
            // 天气投票：使用配置天气 / 跟随真实天气 / 弃权（与开局投票同款三按钮样式）
            int totalW = BTN_W * 3 + 10 * 2;
            int bx = cx - totalW / 2;
            bx = drawChoiceButton(context, bx, y, BTN_W, LangUtil.trs("cssf.gui.ready.btn_weather_use"),
                    "USE", mouseX, mouseY, anim, true);
            bx = drawChoiceButton(context, bx + 10, y, BTN_W, LangUtil.trs("cssf.gui.ready.btn_weather_skip"),
                    "SKIP", mouseX, mouseY, anim, true);
            drawChoiceButton(context, bx + 10, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_abstain"),
                    "ABSTAIN", mouseX, mouseY, anim, true);
        } else if (teamStep()) {
            int bw = 76;
            int totalW = bw * 3 + 10 * 2;
            int bx = cx - totalW / 2;
            bx = drawChoiceButton(context, bx, y, bw, LangUtil.trs("cssf.gui.ready.btn_t"),
                    "T", mouseX, mouseY, anim, true);
            bx = drawChoiceButton(context, bx + 10, y, bw, LangUtil.trs("cssf.gui.ready.btn_ct"),
                    "CT", mouseX, mouseY, anim, true);
            drawChoiceButton(context, bx + 10, y, bw, LangUtil.trs("cssf.gui.ready.btn_none"),
                    "NONE", mouseX, mouseY, anim, true);
        } else {
            int totalW = BTN_W * 3 + 10 * 2;
            int bx = cx - totalW / 2;
            bx = drawChoiceButton(context, bx, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_show"),
                    "SHOW", mouseX, mouseY, anim, true);
            bx = drawChoiceButton(context, bx + 10, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_hide"),
                    "HIDE", mouseX, mouseY, anim, true);
            drawChoiceButton(context, bx + 10, y, BTN_W, LangUtil.trs("cssf.gui.ready.row_abstain"),
                    "ABSTAIN", mouseX, mouseY, anim, true);
        }
        y += BTN_H + 8;

        // 投票状况卡片（主题色描边圆角：是/否/弃权三行名单）
        drawVoteStatusCard(context, ix, iw, y, accent, anim);
        y += 62;

        // 底部倒计时小字
        int remaining = (int) Math.max(0, (deadline - System.currentTimeMillis()) / 1000L);
        context.drawCenteredTextWithShadow(textRenderer,
                LangUtil.tr("cssf.gui.ready.countdown", remaining), cx,
                py + PANEL_H - 12,
                remaining <= 3 ? withAnimAlpha(ModernUi.DANGER, anim) : withAnimAlpha(ModernUi.TEXT_FADED, anim));

        // 右上角 × 关闭按钮（主题色；临时隐藏，服务端更新会重新弹出）
        int closeX = px + PANEL_W - 20;
        int closeY = py + 6;
        boolean closeHover = ModernUi.inRect(mouseX, mouseY, closeX, closeY, 14, 14);
        context.drawText(textRenderer, "✕", closeX + 3, closeY + 2,
                withAnimAlpha(closeHover ? 0xFFFF8888 : accent, anim), true);
        buttons.add(new ChoiceBtn(closeX, closeY, 14, 14, "CLOSE"));

        context.getMatrices().pop();
    }

    /**
     * 【作用】已匹配玩家名单行："已匹配到的玩家：p1 p2 p3"——本人名字主题色高亮（图 1），
     *         逐名拼接着色文本；宽度超限整行截断。
     * 【被谁使用】render。仅客户端。
     * 参数：context 绘制上下文；x 行左缘；w 行可用宽；y 行顶；myName 本机玩家名；anim 动画 alpha
     * 返回值：无
     */
    private void drawPlayerLine(DrawContext context, int x, int w, int y, String myName, float anim) {
        StringBuilder line = new StringBuilder(LangUtil.trs("cssf.gui.ready.players_label"));
        int drawn = textRenderer.getWidth(line.toString());
        int accent = ModernUi.accent();
        // 名单部分逐名绘制（便于本人高亮），超宽即停
        int cursorX = x + drawn;
        String label = line.toString();
        context.drawText(textRenderer, label, x, y, withAnimAlpha(ModernUi.TEXT_SECONDARY, anim), true);
        boolean truncated = false;
        for (int i = 0; i < playerNames.size(); i++) {
            String name = playerNames.get(i);
            int nameW = textRenderer.getWidth(name) + 6;
            if (cursorX + nameW > x + w) {
                truncated = true;
                break;
            }
            int color = name.equals(myName) ? accent : ModernUi.TEXT_PRIMARY;
            context.drawText(textRenderer, name, cursorX, y, withAnimAlpha(color, anim), true);
            cursorX += nameW;
        }
        if (truncated) {
            String ellipsis = "…";
            context.drawText(textRenderer, ellipsis, Math.min(cursorX, x + w - 6), y,
                    withAnimAlpha(ModernUi.TEXT_FADED, anim), true);
        }
    }

    /**
     * 【作用】选择按钮绘制（主题色填充方角，悬停提亮；图 1 样式）：命中矩形登记到 buttons。
     * 【被谁使用】render（按钮行）。仅客户端。
     * 参数：context 绘制上下文；x/y/w 几何；label 按钮文字；action 动作串；mouseX/mouseY 鼠标；
     *       anim 动画 alpha；enabled 是否可点（已提交后仅 CLOSE 可点）
     * 返回值：按钮右缘 X（供排布）
     */
    private int drawChoiceButton(DrawContext context, int x, int y, int w, String label,
                                 String action, int mouseX, int mouseY, float anim, boolean enabled) {
        boolean hover = enabled && ModernUi.inRect(mouseX, mouseY, x, y, w, BTN_H);
        int fill = hover ? ModernUi.BTN_BG_HOVER : ModernUi.accent();
        context.fill(x, y, x + w, y + BTN_H, withAnimAlpha(fill, anim));
        context.drawBorder(x, y, w, BTN_H, withAnimAlpha(ModernUi.PANEL_BORDER, anim));
        int textX = x + (w - textRenderer.getWidth(Text.literal(label))) / 2;
        context.drawText(textRenderer, label, textX, y + BTN_H / 2 - 4,
                withAnimAlpha(0xFFFFFFFF, anim), false);
        buttons.add(new ChoiceBtn(x, y, w, BTN_H, action));
        return x + w;
    }

    /**
     * 【作用】投票状况卡片（主题色描边圆角）：标题居中 + 三行名单（开局投票=同意/反对/弃权；
     *         队伍偏好=T/CT/无偏好；名牌投票=显示/隐藏/弃权），每行行首标签 + 冒号 + 名单拼接，超宽截断。
     * 【被谁使用】render。仅客户端。
     * 参数：context 绘制上下文；x/w 卡片左缘与宽；y 卡片顶；accent 主题色；anim 动画 alpha
     * 返回值：无
     */
    private void drawVoteStatusCard(DrawContext context, int x, int w, int y, int accent, float anim) {
        CssfUi.drawRoundedRect(x, y, x + w, y + 58, 8,
                withAnimAlpha(0x66000000, anim), withAnimAlpha(accent, anim), 1f);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(LangUtil.trs("cssf.gui.ready.vote_panel_title")),
                x + w / 2, y + 4, withAnimAlpha(accent, anim));
        String yesLabel = voteStep() ? LangUtil.trs("cssf.gui.ready.row_yes")
                : weatherStep() ? LangUtil.trs("cssf.gui.ready.btn_weather_use")
                : teamStep() ? LangUtil.trs("cssf.gui.ready.btn_t")
                : LangUtil.trs("cssf.gui.ready.row_show");
        String noLabel = voteStep() ? LangUtil.trs("cssf.gui.ready.row_no")
                : weatherStep() ? LangUtil.trs("cssf.gui.ready.btn_weather_skip")
                : teamStep() ? LangUtil.trs("cssf.gui.ready.btn_ct")
                : LangUtil.trs("cssf.gui.ready.row_hide");
        drawVoteRow(context, x + 8, w - 16, y + 18, yesLabel, voteGroups.get("yes"), anim);
        drawVoteRow(context, x + 8, w - 16, y + 30, noLabel, voteGroups.get("no"), anim);
        // 第三组行标签随步骤切换：队伍偏好阶段为"无偏好"（服务端把 NONE 归入 abstain 组）
        drawVoteRow(context, x + 8, w - 16, y + 42,
                LangUtil.trs(teamStep() ? "cssf.gui.ready.btn_none" : "cssf.gui.ready.row_abstain"),
                voteGroups.get("abstain"), anim);
    }

    /**
     * 【作用】投票状况单行：行首标签主题色 + 名单白字拼接，超宽以 … 截断。
     * 【被谁使用】drawVoteStatusCard。仅客户端。
     * 参数：context 绘制上下文；x 行左缘；w 行可用宽；y 行顶；label 行首标签；names 名单；anim 动画 alpha
     * 返回值：无
     */
    private void drawVoteRow(DrawContext context, int x, int w, int y, String label, List<String> names, float anim) {
        String joined = String.join(" ", names);
        String prefix = label + "：";
        int prefixW = textRenderer.getWidth(prefix);
        context.drawText(textRenderer, prefix, x, y, withAnimAlpha(ModernUi.accent(), anim), true);
        int avail = w - prefixW;
        String shown = joined;
        if (textRenderer.getWidth(joined) > avail && avail > 8) {
            shown = trimToWidth(joined, avail - 6) + "…";
        }
        if (!shown.isEmpty()) {
            context.drawText(textRenderer, shown, x + prefixW, y, withAnimAlpha(ModernUi.TEXT_PRIMARY, anim), true);
        }
    }

    /** 【作用】按像素宽截断字符串（保留能完整显示的最长前缀）。 */
    private String trimToWidth(String text, int maxWidth) {
        if (maxWidth <= 0) return "";
        int end = text.length();
        while (end > 0 && textRenderer.getWidth(text.substring(0, end)) > maxWidth) {
            end--;
        }
        return text.substring(0, end);
    }

    /** 【作用】当前步骤是否为开局投票。 */
    private boolean voteStep() {
        return MatchReadyPayload.STEP_START_VOTE.equals(step);
    }

    /** 【作用】当前步骤是否为天气投票（地图配置了天气时的开局流程插入步）。 */
    private boolean weatherStep() {
        return MatchReadyPayload.STEP_WEATHER.equals(step);
    }

    /** 【作用】当前步骤是否为队伍偏好。 */
    private boolean teamStep() {
        return MatchReadyPayload.STEP_TEAM.equals(step);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            for (ChoiceBtn b : buttons) {
                if (ModernUi.inRect(mouseX, mouseY, b.x(), b.y(), b.w(), b.h())) {
                    // × 关闭按钮：临时隐藏（动画退出，不发回包；服务端更新会重新弹出）
                    if ("CLOSE".equals(b.action())) {
                        beginClose();
                        return true;
                    }
                    if (!submitted) {
                        // 按步骤路由回包动作：开局投票（YES/NO/ABSTAIN）/ 天气投票（USE/SKIP/ABSTAIN）/
                        // 队伍偏好 / 名牌投票
                        MatchActionPayload.ActionType action;
                        if (voteStep()) {
                            action = MatchActionPayload.ActionType.MATCH_READY_START_VOTE;
                        } else if (weatherStep()) {
                            action = MatchActionPayload.ActionType.MATCH_READY_WEATHER;
                        } else if (teamStep()) {
                            action = MatchActionPayload.ActionType.MATCH_READY_TEAM;
                        } else {
                            action = MatchActionPayload.ActionType.MATCH_READY_VOTE;
                        }
                        ClientPlayNetworking.send(new MatchActionPayload(action, "", 0, b.action()));
                        submitted = true;
                    }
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

    // ESC 允许随时关闭弹窗（临时隐藏，服务端照常推进；更新包会重新弹出）
    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            beginClose();
            return true;
        }
        return true;
    }

    /**
     * 【作用】开始关闭动画（×/ESC 触发）：置关闭起点，render 在动画播完后真正退出。
     *         不再置任何"已关闭"标记——服务端投票更新/阶段推进包仍会重新弹出本界面。
     * 【被谁使用】mouseClicked（CLOSE）、keyPressed（ESC）。仅客户端。
     * 参数：无
     * 返回值：无
     */
    private void beginClose() {
        if (closeAt == 0) {
            closeAt = System.currentTimeMillis();
        }
    }

    /** 流程结束（DONE）或动画完成时关闭：恢复回被覆盖的原有界面（无则退出到游戏）。 */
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
