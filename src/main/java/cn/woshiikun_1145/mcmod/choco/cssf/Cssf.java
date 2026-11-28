package cn.woshiikun_1145.mcmod.choco.cssf;

import cn.woshiikun_1145.mcmod.choco.cssf.command.ModCommands;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.core.ModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.listener.EventListener;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchScheduler;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.PlayerDataManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 【作用】模组服务端主入口：Fabric 初始化时注册网络、命令、事件监听与服务器生命周期/每 tick 回调，
 * 并持有当前服务器实例供各管理器获取。
 * 【被谁使用】由 Fabric Loader 在服务端启动时反射调用 onInitialize（外部 API 入口）；
 * getServer() 被 MatchManager、QueueManager、VoteManager、BoundaryChecker、PlayerDataManager、
 * ClanManager、ModCommands、NetworkHandler 等大量服务端类调用；LOGGER/MOD_ID 被全项目引用。
 */
public class Cssf implements ModInitializer {
    // 模组 ID（与 fabric.mod.json 一致），供 NetworkHandler 获取 ModContainer 等使用
    public static final String MOD_ID = "chocolateservershooterframework";
    // 全模组统一日志器，被各管理器/监听器/网络层引用
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    // 已初始化标记，防止重复初始化
    private static boolean initialized = false;
    // 当前运行的服务器实例，SERVER_STARTED 时赋值、SERVER_STOPPED 时清空
    private static MinecraftServer serverInstance = null;

    // Fabric ModInitializer 入口：仅服务端生效（客户端加载会因缺少服务端逻辑而空实现）
    @Override
    public void onInitialize() {
        // 防重复初始化：重复进入直接跳过
        if (initialized) {
            LOGGER.warn("[CSSF - Main] Cssf already initialized, skipping duplicate initialization.");
            return;
        }
        initialized = true;

        LOGGER.info("[CSSF - Main] Initializing mod...");

        // 旧版 CSTMM 数据文件自动迁移（config/cstmm → config/cssf，旧目录改名留备份）：
        // 必须在任何数据加载（SERVER_STARTED 的配置/档案加载）之前完成，迁移失败仅告警不阻断
        cn.woshiikun_1145.mcmod.choco.cssf.migration.LegacyConfigMigrator.migrate();

        // 按序注册各子系统：物品与实体（须在注册表冻结前）→ 网络通道 → 指令 → 事件监听 → 生命周期/每 tick 回调
        // 每步经 ModGuardian.run 包装：注册阶段发生异常即进入保护模式（后续步骤跳过、
        // 已注册的入口全部停用），服务器可正常启动
        ModGuardian.run("注册物品", cn.woshiikun_1145.mcmod.choco.cssf.item.ModItems::initialize);
        ModGuardian.run("注册实体", cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities::initialize);
        ModGuardian.run("注册音效", cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds::initialize);
        ModGuardian.run("注册粒子", cn.woshiikun_1145.mcmod.choco.cssf.particle.ModParticles::initialize);
        ModGuardian.run("注册网络通道", NetworkHandler::register);
        ModGuardian.run("注册指令", this::registerCommands);
        ModGuardian.run("注册事件监听", EventListener::register);
        ModGuardian.run("注册生命周期回调", this::registerServerEvents);
        ModGuardian.run("注册每tick回调", this::registerTickListener);

        LOGGER.info("[CSSF - Main] Mod initialized successfully!");
    }

    // 注册 /match 等服务端指令（ModCommands::register 为具体实现）
    private void registerCommands() {
        CommandRegistrationCallback.EVENT.register(ModCommands::register);
    }

    // 注册服务器生命周期回调：启动时加载配置与数据，停服时持久化保存
    private void registerServerEvents() {
        // 服务器启动完成：缓存实例并加载全局配置、玩家数据、背包存储
        // （加载失败进入保护模式：模组停用但服务器可正常运行）
        ServerLifecycleEvents.SERVER_STARTED.register(server -> ModGuardian.run("启动加载配置与数据", () -> {
            serverInstance = server;
            LOGGER.info("[CSSF - Main] Server started, loading configurations...");
            ConfigManager.getInstance().load();
            PlayerDataManager.getInstance().loadAll();
            // initialize 内部会设置 RegistryLookup 并调用 loadBags，无需单独调用
            InventoryManager.initialize(server.getRegistryManager());
            // 兜底清理：清掉上次运行残留的头顶名字前缀队伍（对局中崩溃/强杀时
            // 计分板队伍已持久化到 scoreboard.dat，不清理则重启后玩家头顶仍带前缀）
            cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager.clearAllNameTagTeams();
        }));

        // 服务器即将关闭：持久化玩家数据与背包存储，防止数据丢失。
        // 停服阶段保护模式已无意义，这里用独立 try/catch 记录但不中断——
        // 确保第一项保存失败不会跳过第二项保存
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            LOGGER.info("[CSSF - Main] Server stopping, saving all data...");
            try {
                PlayerDataManager.getInstance().saveAll();
            } catch (Throwable t) {
                LOGGER.error("[CSSF - Main] Failed to save player profiles", t);
            }
            try {
                InventoryManager.getInstance().saveAll();
            } catch (Throwable t) {
                LOGGER.error("[CSSF - Main] Failed to save bags", t);
            }
            // 兜底清理头顶名字前缀队伍（对局进行中停服时 endMatch 未走，防止前缀随计分板持久化；
            // 本清理先于世界保存执行，scoreboard.dat 落盘即为干净状态）
            try {
                cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager.clearAllNameTagTeams();
            } catch (Throwable t) {
                LOGGER.error("[CSSF - Main] Failed to clear name-tag teams", t);
            }
        });

        // 服务器已完全停止：清除缓存实例，避免悬挂引用
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> ModGuardian.run("清理服务器实例", () -> {
            serverInstance = null;
        }));
    }

    // 注册每服务器 tick 回调：驱动对局调度器（计时/开局/结算）
    // 调度体内部的异常由 MatchScheduler.onTick 的 ModGuardian 包装统一处理
    private void registerTickListener() {
        ServerTickEvents.END_SERVER_TICK.register(MatchScheduler.getInstance()::onTick);
        // 【作用】手雷公共 API：每 tick 递减闪光致盲剩余时长（原版 CSGrenadesAPI.onServerTick）
        ServerTickEvents.END_SERVER_TICK.register(server -> cn.woshiikun_1145.mcmod.choco.cssf.api.grenade.CSGrenadesAPI.onServerTick());
    }

    /** 【作用】获取当前服务器实例，供各管理器访问玩家/世界/注册表（服务端）。 */
    public static MinecraftServer getServer() {
        return serverInstance;
    }

    /** 【作用】查询模组是否已完成初始化（当前项目内暂无调用方，保留的状态查询入口）。 */
    public static boolean isInitialized() {
        return initialized;
    }
}
