package cn.woshiikun_1145.mcmod.choco.cssf.client.core;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.client.ClientHandshakeState;
import cn.woshiikun_1145.mcmod.choco.cssf.client.network.ClientNetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.client.screen.ClientProtectionScreen;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.ToastManager;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.ConfigPayloads.RequestConfigSyncPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 【作用】客户端模组全局异常保护（客户端保护模式）中枢：客户端任意入口（每 tick 按键轮询、
 *         S2C 接收器、连接事件、HUD 渲染回调、界面输入事件——后者经 ScreenGuardianMixin
 *         在 Screen.wrapScreenError 处兜底）发生会击穿到游戏崩溃的未捕获异常时，
 *         由 {@link #engage} 捕获并进入保护模式——完整堆栈打印到控制台并追加写入
 *         config/cssf/debug/logs/client_fatalerr.log（与服务端 fatalerr.log 分开），
 *         弹出 {@link ClientProtectionScreen} 保护界面（提供"快速重启 CSSF"选项），
 *         此后客户端模组功能全部停用（各入口经 {@link #isDisabled} / {@link #run} 跳过，
 *         S2C 接收器不再处理任何数据），游戏本体继续运行不受影响。
 *         保护模式持续到"快速重启 CSSF"（{@link #restartClient}）或游戏重启。
 * 【被谁使用】CssfClient（END_CLIENT_TICK/Toast HUD 回调）、ClientNetworkHandler（全部
 *           S2C 接收器与 JOIN/DISCONNECT/Tick 回调，经 exec 包装）、ScreenGuardianMixin
 *           （界面输入事件兜底）、HudOverlay/VoteHudOverlay（HUD 渲染回调包装）、
 *           ClientProtectionScreen（快速重启按钮）。仅客户端。
 */
@Environment(EnvType.CLIENT)
public final class ClientModGuardian {

    /** 保护模式是否已启用（volatile：网络线程写入经 execute 后实际都在渲染线程发生） */
    private static volatile boolean protectionActive = false;

    /** 不可恢复异常日志文件：config/cssf/debug/logs/client_fatalerr.log（保护模式触发时追加写入） */
    private static final DateTimeFormatter FATAL_LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private ClientModGuardian() {}

    /** 保护模式是否已启用（客户端模组功能是否已全部停用）。 */
    public static boolean isDisabled() {
        return protectionActive;
    }

    /**
     * 【作用】在保护上下文中运行任务：保护已启用时直接跳过（客户端模组停用语义）；
     *         任务抛出任意 Throwable（含 Error）时调用 {@link #engage} 启用保护模式，不向调用方抛出。
     * @param where 任务位置描述（仅用于控制台日志定位）
     */
    public static void run(String where, Runnable task) {
        if (protectionActive) return;
        try {
            task.run();
        } catch (Throwable t) {
            engage(where, t);
        }
    }

    /**
     * 【作用】S2C 接收器的执行入口：把任务投递到客户端主线程并在保护上下文中运行。
     *         接收器写法由 context.client().execute(() -> ...) 平移为本方法，
     *         括号层级不变（execute 与 run 的包装都在本方法内部完成）。
     * 【被谁使用】ClientNetworkHandler / GrenadeClientPayloads 的全部 S2C 接收器。
     * 参数：context 接收器上下文；where 接收器标识（日志定位）；task 接收器任务
     * 返回值：无
     */
    public static void exec(ClientPlayNetworking.Context context, String where, Runnable task) {
        context.client().execute(() -> run(where, task));
    }

    /**
     * 【作用】启用保护模式（幂等：重复触发只追加日志）：
     *         ① 完整异常堆栈打印到控制台；② 追加写入 client_fatalerr.log；
     *         ③ 弹出保护模式界面（异常位置/摘要 + "快速重启 CSSF"/"关闭"两个选项）。
     *         本方法自身绝不允许抛出——所有副作用均单独兜底。
     */
    public static void engage(String where, Throwable t) {
        if (protectionActive) {
            // 保护已启用后各入口本应被跳过；再次到达说明有未包装路径，记录但不重复启用
            Cssf.LOGGER.error("[CSSF - 客户端保护模式] {} 再次发生未捕获异常（保护已启用，仅记录）：", where, t);
            appendFatalLog(where, t);
            return;
        }
        protectionActive = true;

        // ① 完整错误信息与堆栈打印到控制台
        Cssf.LOGGER.error("============================================================");
        Cssf.LOGGER.error("[CSSF] 客户端保护模式已启用：{} 发生任意不可恢复异常，客户端模组功能已停用", where);
        Cssf.LOGGER.error("[CSSF] 游戏本体将继续运行；可通过保护界面快速重启 CSSF，或重启游戏恢复", t);
        Cssf.LOGGER.error("[CSSF] 异常完整堆栈如下：", t);
        Cssf.LOGGER.error("============================================================");

        appendFatalLog(where, t);
        openProtectionScreen(where, t);
    }

    /** client_fatalerr.log 的绝对路径（与服务端 fatalerr.log 分开，避免互相覆盖）。 */
    public static Path fatalErrorLogPath() {
        return net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()
                .resolve("cssf").resolve("debug").resolve("logs").resolve("client_fatalerr.log");
    }

    /**
     * 【作用】把不可恢复异常的完整信息追加写入 client_fatalerr.log。
     *         自身绝不允许抛出：写盘失败只记录到控制台。
     */
    private static void appendFatalLog(String where, Throwable t) {
        try {
            Path path = fatalErrorLogPath();
            Files.createDirectories(path.getParent());
            StringBuilder sb = new StringBuilder();
            sb.append("==================== CSSF CLIENT FATAL ERROR ====================\n");
            sb.append("time: ").append(LocalDateTime.now().format(FATAL_LOG_TIME)).append('\n');
            sb.append("where: ").append(where).append('\n');
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            sb.append(sw);
            if (!sb.toString().endsWith("\n")) sb.append('\n');
            Files.writeString(path, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable logFailure) {
            Cssf.LOGGER.error("[CSSF - 客户端保护模式] 写入 client_fatalerr.log 失败：", logFailure);
        }
    }

    /**
     * 【作用】弹出保护模式界面（幂等：已在保护界面则不重复打开；经 execute 切回主线程执行，
     *         engage 可能来自渲染线程的 mixin 或网络任务，均为安全时序）。
     * 【被谁使用】本类 engage。
     */
    private static void openProtectionScreen(String where, Throwable t) {
        try {
            MinecraftClient client = MinecraftClient.getInstance();
            client.execute(() -> {
                if (!(client.currentScreen instanceof ClientProtectionScreen)) {
                    client.setScreen(new ClientProtectionScreen(where, t));
                }
            });
        } catch (Throwable screenFailure) {
            Cssf.LOGGER.error("[CSSF - 客户端保护模式] 打开保护界面失败：", screenFailure);
        }
    }

    /**
     * 【作用】快速重启客户端模组（保护界面按钮）：解除保护模式 → 清空全部客户端缓存 →
     *         重置握手与同步状态（本会话版本一致性已在加入时验证，直接恢复功能开关）→
     *         请求全量配置同步 → 关闭保护界面回到游戏 → Toast 提示完成。
     *         各步骤独立兜底：任何一步抛异常经 run 重新进入保护模式（幂等，已完成步骤保留）。
     * 【被谁使用】ClientProtectionScreen 的"快速重启 CSSF"按钮。仅渲染线程。
     */
    public static void restartClient() {
        Cssf.LOGGER.info("[CSSF - 客户端保护模式] 正在快速重启客户端模组...");
        // 先解除保护再清理/恢复：清缓存等任务在保护关闭后才被执行
        protectionActive = false;
        Cssf.LOGGER.info("[CSSF - 客户端保护模式] 保护模式已解除，开始清理缓存与恢复功能");
        run(LangUtil.trs("cssf.protect.where_restart_clear_caches"), ClientNetworkHandler::clearClientCaches);
        run(LangUtil.trs("cssf.protect.where_restart_reset_sync"), ClientNetworkHandler::resetSyncState);
        run(LangUtil.trs("cssf.protect.where_restart_restore_handshake"), ClientHandshakeState::onClientRestart);
        run(LangUtil.trs("cssf.protect.where_restart_request_sync"), () ->
                ClientPlayNetworking.send(new RequestConfigSyncPayload("")));
        run(LangUtil.trs("cssf.protect.where_restart_close_screen"), () -> {
            MinecraftClient client = MinecraftClient.getInstance();
            client.execute(() -> {
                if (client.currentScreen instanceof ClientProtectionScreen) {
                    client.setScreen(null);
                }
            });
        });
        ToastManager.show(LangUtil.trs("cssf.protect.restart_done_toast"), 5000);
        Cssf.LOGGER.info("[CSSF - 客户端保护模式] 客户端模组重启完成（protectionActive={}）", protectionActive);
    }
}
