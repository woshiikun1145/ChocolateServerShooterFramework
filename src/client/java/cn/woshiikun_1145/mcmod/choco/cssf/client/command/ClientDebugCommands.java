package cn.woshiikun_1145.mcmod.choco.cssf.client.command;

import cn.woshiikun_1145.mcmod.choco.cssf.client.core.ClientModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.client.hud.HudOverlay;
import cn.woshiikun_1145.mcmod.choco.cssf.client.hud.VoteHudOverlay;
import cn.woshiikun_1145.mcmod.choco.cssf.client.screen.MatchReadyScreen;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchReadyPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.VoteHudPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

/**
 * 【作用】客户端本地调试命令（/cssfc debug，根节点独立于服务端 /cssf，纯客户端演示分支无需服务端参与）：
 *         exception_protect_test_client（触发客户端保护模式完整流程）、
 *         hud_test mvp_banner|victory_banner|spectate_ui <t|f>（HUD 演示数据开关）、
 *         hud_test vote（模拟投票 HUD 面板）、hud_test match_succeeded（本地驱动
 *         匹配成功确认界面三阶段流程模拟：队伍偏好 → 名牌投票 → 结算播报，不开局）。
 *         根节点 /cssf_client 与服务端命令树零交集：Fabric 客户端命令按根节点拦截且同名根
 *         不合并 Tab 补全，独立根节点保证服务端 /cssf 全部子命令（含 hud_test
 *         match_info_hud）可达、客户端命令 Tab 补全正常。
 * 【被谁使用】CssfClient#onInitializeClient（注册回调）。仅客户端。
 */
@Environment(EnvType.CLIENT)
public final class ClientDebugCommands {

    /** 模拟投票 HUD 的面板 id（与服务端真实投票 id 空间隔离，END 时按 id 滑出） */
    private static final String DEBUG_VOTE_ID = "debug-vote";

    /** 【作用】hud_test 开关参数的 Tab 补全建议（与服务端 suggestDebugToggle 同口径）。 */
    private static final com.mojang.brigadier.suggestion.SuggestionProvider<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> TOGGLE_SUGGESTIONS =
            (ctx, builder) -> builder.suggest("t").suggest("f").suggest("true").suggest("false").buildFuture();

    // ==================== match_succeeded 本地流程模拟状态 ====================
    // 0=未进行；1=TEAM 阶段展示中；2=NAMETAGS 阶段展示中（客户端 tick 推进，10 秒一步）
    private static int debugFlowPhase = 0;
    private static long debugFlowDeadline = 0;
    /** 本地模拟每步时长（与服务端流程 STEP_SECONDS 对齐） */
    private static final long DEBUG_STEP_SECONDS = 10;

    // 工具容器，禁止实例化
    private ClientDebugCommands() {
    }

    /**
     * 【作用】注册客户端调试命令树与 match_succeeded 模拟流程的 tick 推进。
     *         根节点使用独立的 §e/cssf_client§r（CSSF Client）：Fabric 客户端命令按根节点拦截，
     *         若与服务端 /cssf 同名会吞掉服务端独有子命令（如 hud_test match_info_hud
     *         报客户端语法错误不可达）且 Tab 补全不合并——独立根节点后服务端命令不受影响。
     * 【被谁使用】CssfClient#onInitializeClient。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> dispatcher.register(
                ClientCommandManager.literal("cssf_client")
                        .then(ClientCommandManager.literal("debug")
                                .then(ClientCommandManager.literal("exception_protect_test_client")
                                        .executes(ClientDebugCommands::runExceptionProtectTest))
                                .then(ClientCommandManager.literal("hud_test")
                                        .then(ClientCommandManager.literal("mvp_banner")
                                                .then(ClientCommandManager.argument("enabled", StringArgumentType.word())
                                                        .suggests(TOGGLE_SUGGESTIONS)
                                                        .executes(ctx -> runHudTest(ctx, "mvp_banner"))))
                                        .then(ClientCommandManager.literal("victory_banner")
                                                .then(ClientCommandManager.argument("enabled", StringArgumentType.word())
                                                        .suggests(TOGGLE_SUGGESTIONS)
                                                        .executes(ctx -> runHudTest(ctx, "victory_banner"))))
                                        .then(ClientCommandManager.literal("spectate_ui")
                                                .then(ClientCommandManager.argument("enabled", StringArgumentType.word())
                                                        .suggests(TOGGLE_SUGGESTIONS)
                                                        .executes(ctx -> runHudTest(ctx, "spectate_ui"))))
                                        .then(ClientCommandManager.literal("vote")
                                                .executes(ClientDebugCommands::runVoteHudTest))
                                        .then(ClientCommandManager.literal("match_succeeded")
                                                .executes(ClientDebugCommands::runMatchSucceededTest))))));
        // match_succeeded 模拟流程推进：END_CLIENT_TICK 检查步进截止（无流程时零开销）
        ClientTickEvents.END_CLIENT_TICK.register(client -> ClientModGuardian.run(
                LangUtil.trs("cssf.client.debug.where_flow_tick"), () -> tickDebugFlow(client)));
    }

    /**
     * 【作用】exception_protect_test_client 执行器：直接抛出一次测试异常进入客户端保护模式
     *         完整流程（控制台堆栈 + client_fatalerr.log + 保护弹窗 + 快速重启选项），不崩溃游戏。
     * 【被谁使用】register 注册的命令分支。仅客户端。
     * 参数：ctx 命令上下文（未使用）
     * 返回值：命令结果（1）
     */
    private static int runExceptionProtectTest(CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx) {
        ClientModGuardian.engage(LangUtil.trs("cssf.client.net.where_debug_exception_test"),
                new RuntimeException(LangUtil.trs("cssf.client.net.debug_exception_message")));
        return 1;
    }

    /**
     * 【作用】hud_test <mvp_banner|victory_banner|spectate_ui> <t|f> 执行器：本地切换 HUD 演示数据开关
     *        （直接调用 HudOverlay.setDebugBanner，不再经服务端 HUDTEST 通道）。
     * 【被谁使用】register 注册的命令分支。仅客户端。
     * 参数：ctx 命令上下文（含 enabled 参数）；target 演示目标
     * 返回值：命令结果（1=已切换 / 0=参数无效）
     */
    private static int runHudTest(CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx, String target) {
        Boolean enable = parseToggle(StringArgumentType.getString(ctx, "enabled"));
        if (enable == null) {
            ctx.getSource().sendFeedback(Text.literal(LangUtil.trs("cssf.cmd.debug.hudtest_usage")));
            return 0;
        }
        HudOverlay.setDebugBanner(target, enable);
        ctx.getSource().sendFeedback(Text.literal(enable
                ? LangUtil.trs("cssf.cmd.debug.hudtest_on", target, target)
                : LangUtil.trs("cssf.cmd.debug.hudtest_off", target)));
        return 1;
    }

    /**
     * 【作用】hud_test vote 执行器：本地构造模拟投票 HUD 载荷（30 秒本地倒计时，
     *         到时 VoteHudOverlay 自动按超时滑出），直接送 VoteHudOverlay 显示。
     * 【被谁使用】register 注册的命令分支。仅客户端。
     * 参数：ctx 命令上下文
     * 返回值：命令结果（1）
     */
    private static int runVoteHudTest(CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx) {
        VoteHudOverlay.onPayload(new VoteHudPayload(
                VoteHudPayload.VoteHudEvent.START,
                DEBUG_VOTE_ID,
                LangUtil.trs("cssf.cmd.debug.votehud_title"),
                LangUtil.trs("cssf.cmd.debug.votehud_source"),
                0, 0, 30, -1, false));
        ctx.getSource().sendFeedback(Text.literal(LangUtil.trs("cssf.cmd.debug.votehud_sent")));
        return 1;
    }

    /**
     * 【作用】hud_test match_succeeded 执行器：启动匹配成功确认界面的本地模拟流程——
     *         先展示队伍偏好（TEAM）阶段，10 秒后推进名牌投票（NAMETAGS），再 10 秒收尾播报
     *         （模拟结算只播报不开局）。玩家在界面上的选择只更新本地展示，不发真实流程包。
     * 【被谁使用】register 注册的命令分支。仅客户端。
     * 参数：ctx 命令上下文
     * 返回值：命令结果（1）
     */
    private static int runMatchSucceededTest(CommandContext<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource> ctx) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) return 0;
        debugFlowPhase = 1;
        debugFlowDeadline = System.currentTimeMillis() + DEBUG_STEP_SECONDS * 1000L;
        client.player.sendMessage(LangUtil.tr("cssf.msg.flow.debug_start"), false);
        client.player.sendMessage(LangUtil.tr("cssf.msg.flow.match_success",
                client.player.getName().getString()), false);
        client.setScreen(new MatchReadyScreen(MatchReadyPayload.STEP_TEAM,
                LangUtil.trs("cssf.msg.flow.debug_map_name"),
                LangUtil.trs("cssf.msg.queue.mode_competitive"),
                (int) DEBUG_STEP_SECONDS, 0, 0, 0, "", "", null));
        return 1;
    }

    /**
     * 【作用】match_succeeded 模拟流程的 tick 推进：TEAM 展示到期 → 推进 NAMETAGS；
     *         NAMETAGS 到期 → 下发 DONE 关闭界面并播报模拟结算。无进行中流程时零开销。
     * 【被谁使用】register 注册的 END_CLIENT_TICK 回调。仅客户端。
     * 参数：client 客户端实例
     * 返回值：无
     */
    private static void tickDebugFlow(MinecraftClient client) {
        if (debugFlowPhase <= 0 || System.currentTimeMillis() < debugFlowDeadline) return;
        if (client.player == null) {
            debugFlowPhase = 0;
            return;
        }
        if (debugFlowPhase == 1) {
            // TEAM 到期：模拟服务端按无偏好默认值推进名牌投票阶段（保持当前界面原地更新）
            debugFlowPhase = 2;
            debugFlowDeadline = System.currentTimeMillis() + DEBUG_STEP_SECONDS * 1000L;
            if (client.currentScreen instanceof MatchReadyScreen screen) {
                screen.updateTo(MatchReadyPayload.STEP_NAMETAGS,
                        LangUtil.trs("cssf.msg.flow.debug_map_name"),
                        LangUtil.trs("cssf.msg.queue.mode_competitive"),
                        (int) DEBUG_STEP_SECONDS, 0, 0, 0, "", "");
            }
            return;
        }
        // NAMETAGS 到期：模拟结算（只播报不开局，票数 0/0 为本地模拟占位），关闭流程界面
        debugFlowPhase = 0;
        if (client.currentScreen instanceof MatchReadyScreen screen) {
            screen.updateTo(MatchReadyPayload.STEP_DONE, "", "", 0, 0, 0, 0, "", "");
        }
        client.player.sendMessage(LangUtil.tr("cssf.msg.flow.debug_nametags_settled", 0, 0), false);
    }

    /**
     * 【作用】解析 t|f 布尔开关参数（与原服务端 debugHudTest 同口径）。
     * 【被谁使用】runHudTest。仅客户端。
     * 参数：arg 参数原文
     * 返回值：true/false；无法识别返回 null
     */
    private static Boolean parseToggle(String arg) {
        return switch (arg.trim().toLowerCase()) {
            case "t", "true", "1", "开" -> true;
            case "f", "false", "0", "关" -> false;
            default -> null;
        };
    }
}
