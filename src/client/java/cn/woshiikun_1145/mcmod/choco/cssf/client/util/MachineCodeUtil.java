package cn.woshiikun_1145.mcmod.choco.cssf.client.util;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.ComputerSystem;
import oshi.hardware.HardwareAbstractionLayer;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 【作用】客户端机器码采集（OSHI 硬件指纹）：主板序列号 + CPU ID + 主机名 → SHA-256
 *         （64 位小写 hex）。客户端初始化时后台线程预采集（OSHI 首次枚举硬件耗时数百毫秒，
 *         不能在 JOIN 网络回调中同步执行），结果 volatile 缓存，进程内只采集一次。
 *         采集状态：null = 尚未完成（客户端刚启动）、空串 = 失败（OSHI/JNA 异常或全空标识）、
 *         其余 = 64 位 hex 机器码。采集失败不重试（本次启动按无机器码处理，下次启动重试）。
 * 【被谁使用】CssfClient#onInitializeClient（启动预采集）、ClientNetworkHandler（JOIN 上报与
 *           采集完成补发回调）。仅客户端。
 */
@Environment(EnvType.CLIENT)
public final class MachineCodeUtil {

    private static final SystemInfo SYSTEM_INFO = new SystemInfo();

    /** 采集结果缓存（null=未完成、空串=失败、64 位 hex=成功） */
    private static volatile String cachedCode = null;
    /** 预采集只启动一次的标志 */
    private static volatile boolean prefetchStarted = false;
    /** 采集完成回调（ClientNetworkHandler 注册：若已连接服务器则补发真实机器码） */
    private static volatile Runnable completionCallback = null;

    private MachineCodeUtil() {
    }

    /**
     * 【作用】注册采集完成回调（仅注册，采集完成时在采集线程触发一次）。
     * 【被谁使用】ClientNetworkHandler#register（客户端网络初始化）。仅客户端。
     * 参数：callback 回调（内部自行切主线程）
     * 返回值：无
     */
    public static void setCompletionCallback(Runnable callback) {
        completionCallback = callback;
        // 回调注册晚于采集完成的情形（理论上不会发生，兜底立即触发一次）
        if (cachedCode != null && callback != null) {
            callback.run();
        }
    }

    /**
     * 【作用】启动后台预采集线程（幂等，多次调用只采集一次；daemon 线程不阻塞退出）。
     * 【被谁使用】CssfClient#onInitializeClient（客户端初始化）。仅客户端。
     * 参数：无
     * 返回值：无
     */
    public static void prefetch() {
        if (prefetchStarted) return;
        prefetchStarted = true;
        Thread worker = new Thread(() -> {
            String code = collect();
            cachedCode = code;
            Runnable callback = completionCallback;
            if (callback != null) callback.run();
        }, "CSSF-MachineCode");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 【作用】查询当前采集状态。
     * 【被谁使用】ClientNetworkHandler JOIN 上报（未完成发空串）与采集完成补发（只补发成功值）。仅客户端。
     * 参数：无
     * 返回值：null = 尚未采集完成；空串 = 采集失败；其余 = 64 位 hex 机器码
     */
    public static String get() {
        return cachedCode;
    }

    /**
     * 【作用】执行硬件指纹采集：主板序列号 + CPU ID + 主机名拼接后取 SHA-256。
     *         序列号无效（空/null）时以其余标识兜底；全部为空或采集链路异常返回空串。
     * 【被谁使用】prefetch（采集线程内部）。仅客户端。
     * 参数：无
     * 返回值：64 位 hex 或空串（失败）
     */
    private static String collect() {
        try {
            HardwareAbstractionLayer hardware = SYSTEM_INFO.getHardware();
            ComputerSystem computerSystem = hardware.getComputerSystem();
            CentralProcessor processor = hardware.getProcessor();

            // 主板序列号在部分整机/虚拟机上返回占位文本或空——仅剔除 null/空白，占位文本按原样参与哈希
            String baseboard = computerSystem.getBaseboard().getSerialNumber();
            String processorId = processor.getProcessorIdentifier().getProcessorID();
            String hostname;
            try {
                hostname = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                // 主机名仅为辅助标识，获取失败按空串参与哈希
                hostname = "";
            }

            String raw = (baseboard == null ? "" : baseboard.trim()) + processorId + hostname;
            if (raw.isBlank()) return "";
            return sha256Hex(raw);
        } catch (Throwable t) {
            // OSHI/JNA 在个别平台初始化失败：机器码不可用，本次启动按无机器码处理
            return "";
        }
    }

    /**
     * 【作用】SHA-256 摘要并转 64 位小写 hex。
     * 【被谁使用】collect（采集内部）。仅客户端。
     * 参数：input 原始拼接串
     * 返回值：64 位小写 hex
     */
    private static String sha256Hex(String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }
}
