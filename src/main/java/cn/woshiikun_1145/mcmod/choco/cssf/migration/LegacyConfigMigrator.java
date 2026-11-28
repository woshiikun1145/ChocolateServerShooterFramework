package cn.woshiikun_1145.mcmod.choco.cssf.migration;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;

/**
 * 【作用】旧版 CSTMM 数据文件自动迁移：检测磁盘上遗留的 config/cstmm/ 目录（旧命名空间时代
 *         的配置/玩家/战队/背包数据与客户端缓存），整树复制到 config/cssf/，文本文件内容中
 *         的旧命名空间引用（cstmm: 物品/音效 ID）同步重写为 cssf:；迁移完成后把旧目录改名
 *         为 config/cstmm_migrated/ 留作备份。
 * 【被谁使用】Cssf#onInitialize（服务端启动最早期，先于 ConfigManager/ClanManager 等加载）
 *         与 CssfClient#onInitializeClient（客户端启动最早期）；单机集成服两端各调一次，
 *         第二次因旧目录已改名而直接跳过（幂等）。
 * 迁移规则：
 *  - 范围：config/cstmm/ 全部子目录（configs、data、client/cache、debug、download 等）；
 *  - 内容重写：.json/.txt 文本文件按 UTF-8 读取后替换 "cstmm:" → "cssf:"（命名空间引用形态），
 *    其余文件（音效/图片/音频缓存等二进制）按字节原样复制；
 *  - 幂等与安全：目标文件已存在则覆盖（重复迁移无害）；迁移全程异常自捕获——迁移失败只告警
 *    不阻断模组启动（失败时新目录缺失或残留旧目录，下次启动自动重试）；
 *  - 备份：成功后 config/cstmm/ → config/cstmm_migrated/（改名失败仅警告，下次启动重试改名）。
 */
public final class LegacyConfigMigrator {

    private LegacyConfigMigrator() {
    }

    /**
     * 【作用】执行旧版数据文件迁移（服务端/客户端共用同一入口）。
     * 【被谁使用】Cssf#onInitialize 与 CssfClient#onInitializeClient（启动最早期调用）。
     */
    public static void migrate() {
        try {
            Path root = FabricLoader.getInstance().getConfigDir();
            Path legacy = root.resolve("cstmm");
            if (!Files.exists(legacy)) {
                return; // 无旧数据（首次部署或已迁移改名），直接跳过
            }
            Path target = root.resolve("cssf");
            int copied = copyTree(legacy, target);
            Cssf.LOGGER.info("[CSSF - Migration] Detected legacy CSTMM data at {}, migrated {} file(s) to {}",
                    legacy, copied, target);

            // 备份改名：迁移过的目录不再触发本流程（幂等），改名失败下次启动重试
            Path backup = root.resolve("cstmm_migrated");
            try {
                Files.move(legacy, backup);
                Cssf.LOGGER.info("[CSSF - Migration] Legacy directory renamed to {} (backup)", backup);
            } catch (IOException e) {
                Cssf.LOGGER.warn("[CSSF - Migration] Failed to rename {} to {} (file may be locked); "
                        + "will retry on next start", legacy, backup, e);
            }
        } catch (Exception e) {
            // 迁移失败不阻断模组启动：仅告警（下次启动自动重试，复制为覆盖语义故可安全重跑）
            Cssf.LOGGER.warn("[CSSF - Migration] Legacy CSTMM data migration failed, "
                    + "mod will continue with current config", e);
        }
    }

    /**
     * 【作用】递归复制旧目录整树到目标目录：文本文件（.json/.txt）内容做旧命名空间重写，
     *         其余文件字节级原样复制。返回复制的文件数（目录不计）。
     * @param legacy 旧目录根（config/cstmm）
     * @param target 新目录根（config/cssf）
     */
    private static int copyTree(Path legacy, Path target) throws IOException {
        int[] count = {0};
        try (Stream<Path> files = Files.walk(legacy)) {
            List<Path> paths = files.sorted().toList();
            for (Path source : paths) {
                Path relative = legacy.relativize(source);
                Path dest = target.resolve(relative);
                if (Files.isDirectory(source)) {
                    Files.createDirectories(dest);
                    continue;
                }
                Files.createDirectories(dest.getParent());
                String name = source.getFileName().toString().toLowerCase();
                if (name.endsWith(".json") || name.endsWith(".txt")) {
                    // 文本文件：重写旧命名空间引用（cstmm: → cssf:）后写盘
                    String content = Files.readString(source, StandardCharsets.UTF_8);
                    Files.writeString(dest, content.replace("cstmm:", "cssf:"), StandardCharsets.UTF_8);
                } else {
                    // 二进制文件：字节级原样复制
                    Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
                }
                count[0]++;
            }
        }
        return count[0];
    }
}
