package cn.woshiikun_1145.mcmod.choco.cssf.client;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombInteractionManager;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombEntity;
import cn.woshiikun_1145.mcmod.choco.cssf.client.hud.HudOverlay;
import cn.woshiikun_1145.mcmod.choco.cssf.client.core.ClientModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.client.network.ClientNetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.client.render.BombEntityRenderer;
import cn.woshiikun_1145.mcmod.choco.cssf.client.screen.LastWordsScreen;
import cn.woshiikun_1145.mcmod.choco.cssf.client.screen.MatchMenuScreen;
import cn.woshiikun_1145.mcmod.choco.cssf.client.screen.ShopScreen;
import cn.woshiikun_1145.mcmod.choco.cssf.client.util.ToastManager;
import cn.woshiikun_1145.mcmod.choco.cssf.entity.ModEntities;
import cn.woshiikun_1145.mcmod.choco.cssf.item.ModItems;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.MatchActionPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.MatchPayloads.HeldItemPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.util.math.Box;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 【作用】客户端模组主入口：初始化时注册网络包处理器、HUD 渲染器与 4 个游戏内按键，
 *         并在每客户端 tick 轮询按键，驱动打开菜单/商城界面与发送投票包。
 * 【被谁使用】由 fabric.mod.json 客户端入口点声明，Fabric Loader 在客户端启动时调用；
 *             MatchMenuScreen#init 读取本类的 keyOpenMenu/keyOpenShop 显示按键提示。
 */
@Environment(EnvType.CLIENT)
public class CssfClient implements ClientModInitializer {
    // 客户端日志器，供本类及客户端其他类输出日志
    public static final Logger LOGGER = LoggerFactory.getLogger(Cssf.MOD_ID + "-client");

    // 打开对战菜单按键（默认分号），本类 tick 触发界面，MatchMenuScreen#init 用于显示按键提示
    public static KeyBinding keyOpenMenu;

    // 【作用】主手物品上报计数器：每 20 tick（1 秒）上报一次（观察者 HUD 武器列数据源） */
    private int heldItemReportCounter = 0;
    // 打开商城按键（默认单引号），本类 tick 触发 ShopScreen
    public static KeyBinding keyOpenShop;
    // 投票赞成按键（默认 F7），本类 tick 触发发送 VOTE_YES 动作包
    public static KeyBinding keyVoteYes;
    // 投票反对按键（默认 F8），本类 tick 触发发送 VOTE_NO 动作包
    public static KeyBinding keyVoteNo;
    // 安放 C4 按键（默认未绑定）：与原版使用键等效触发安放，键位在 控制 设置中自定义
    public static KeyBinding keyPlantBomb;
    // 拆除 C4 按键（默认未绑定）：与原版使用键等效触发拆除，键位在 控制 设置中自定义
    public static KeyBinding keyDefuseBomb;

    /**
     * 【作用】Fabric 客户端初始化回调：依次注册网络包处理器、按键绑定与 HUD 覆盖层。
     * 【被谁使用】Fabric Loader 依据 fabric.mod.json 客户端入口点在客户端启动时调用，仅此一处。
     */
    @Override
    public void onInitializeClient() {
        LOGGER.info("[CSSF - Client] Initializing client...");

        // 旧版 CSTMM 客户端缓存自动迁移（config/cstmm/client → config/cssf/client）：
        // 与服务端共用同一迁移入口，幂等（单机集成服两端各调一次，第二次因旧目录已改名而跳过）
        cn.woshiikun_1145.mcmod.choco.cssf.migration.LegacyConfigMigrator.migrate();
        // 【作用】IMBlocker 兼容：自绘输入框不在其文本框收集名单，主菜单被屏蔽 IME——
        //        自动把 MatchMenuScreen 写入其 screenWhitelist（未装 IMBlocker 时静默跳过）
        cn.woshiikun_1145.mcmod.choco.cssf.client.util.ImBlockerCompat.ensureWhitelisted();

        // 【作用】机器码预采集（OSHI 硬件指纹，后台线程）：JOIN 上报与封禁校验的数据源，
        //        提前采集避免首次连接时机器码尚未就绪（就绪后经补发回调上报真实值）
        cn.woshiikun_1145.mcmod.choco.cssf.client.util.MachineCodeUtil.prefetch();

        // 现代 GUI 自定义 shader（毛玻璃 ui_blur / 圆角矩形 ui_rounded）注册：
        // 资源在 assets/cssf/shaders/core/，首次使用时由 ShaderProgramManager 懒加载
        cn.woshiikun_1145.mcmod.choco.cssf.client.ui.CssfUi.register();

        ClientNetworkHandler.register();
        registerKeyBindings();
        // 【作用】客户端本地调试命令（/cssf debug 纯客户端演示分支：保护模式测试/HUD 演示开关/流程模拟）
        cn.woshiikun_1145.mcmod.choco.cssf.client.command.ClientDebugCommands.register();
        HudOverlay.init();
        // 【作用】移动输入冻结由 client/mixin/InputMixin 实现（Input.tick TAIL 清输入；
        //        END_CLIENT_TICK 帧末清零会被下一 tick 的 input.tick 重算覆盖而失效，故弃用）
        // 投票 HUD 渲染（CS2 风格左侧滑入投票面板：开局/踢人/加时/名牌投票状态堆叠显示）
        cn.woshiikun_1145.mcmod.choco.cssf.client.hud.VoteHudOverlay.init();
        // Toast 提示栏 HUD 渲染（游戏内屏幕右上）：主菜单/商店/配置界面打开时由界面自身渲染
        // （保证 Toast 浮于界面面板之上，不被遮挡），此处跳过防重复；整段在保护上下文中运行
        HudRenderCallback.EVENT.register((context, tickCounter) -> ClientModGuardian.run(LangUtil.trs("cssf.client.where_toast_render"), () -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.currentScreen instanceof MatchMenuScreen
                    || client.currentScreen instanceof ShopScreen
                    || client.currentScreen instanceof cn.woshiikun_1145.mcmod.choco.cssf.client.screen.ConfigScreen) {
                return;
            }
            ToastManager.renderFor(context, client.textRenderer,
                    client.getWindow().getScaledWidth(), client.getWindow().getScaledHeight());
        }));
        // C4 实体渲染器注册（绿色长方体占位外观）
        EntityRendererRegistry.register(ModEntities.C4, BombEntityRenderer::new);
        // C4 掉落实体渲染器注册（cssf:c4 物品模型自转悬浮外观）
        EntityRendererRegistry.register(ModEntities.C4_DROP,
                cn.woshiikun_1145.mcmod.choco.cssf.client.render.C4DropEntityRenderer::new);
        // 爆破对局包点位置 billboard 标记（AFTER_ENTITIES，非爆破对局/无包点每帧零开销）
        cn.woshiikun_1145.mcmod.choco.cssf.client.render.BombsiteMarkerRenderer.init();

        // ===== 手雷系统（移植 CounterStrikeGrenades，阶段 1） =====
        // 【作用】客户端钩子注入：common 侧实体/物品经 GrenadeHooks.client 触发纯客户端效果
        cn.woshiikun_1145.mcmod.choco.cssf.grenade.util.GrenadeHooks.client =
                new cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.GrenadeClientHooksImpl();
        // 【作用】手雷实体渲染器注册（*_t 投掷模型 + 自转插值）
        registerGrenadeRenderers();
        // 【作用】烟雾粒子工厂注册（cssf:smoke_particle → SmokeGrenadeParticle.Factory）
        net.fabricmc.fabric.api.client.particle.v1.ParticleFactoryRegistry.getInstance().register(
                cn.woshiikun_1145.mcmod.choco.cssf.particle.ModParticles.SMOKE_PARTICLE,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.SmokeGrenadeParticle.Factory::new);
        // 【作用】闪光白屏 overlay 挂 HUD 渲染回调（致盲时序推进 + 绘制）
        cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.FlashbangEffects.FlashbangBlindEffectRenderer.register();
        // 【作用】其他玩家被闪白闪粒子（客户端 tick）
        cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.FlashbangEffects.FlashbangParticleEffectRenderer.register();
        // 【作用】烟雾粒子生成器逐 tick 推进
        cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.SmokeRenderManager.register();
        // 【作用】手雷投掷输入状态机（GLFW 按键轮询 + C2S 投掷包）
        cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.input.ThrowActionHandler.register();
        // 【作用】手雷 S2C 数据包接收器（闪光爆闪 / 烟雾扩散方块）
        cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.GrenadeClientPayloads.register();

        LOGGER.info("[CSSF - Client] Client initialized successfully!");
    }

    /**
     * 【作用】注册全部手雷实体的渲染器（构造器方法引用逐类型注册：
     *         lambda 的参数原样传给构造器，按代码规范以 GrenadeEntityRenderer::new 表达，
     *         泛型实体类型由各 EntityType 声明处推断）。
     * 【被谁使用】仅本类 onInitializeClient。
     */
    private void registerGrenadeRenderers() {
        EntityRendererRegistry.register(ModEntities.HEGRENADE,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.GrenadeEntityRenderer::new);
        EntityRendererRegistry.register(ModEntities.FLASHBANG,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.GrenadeEntityRenderer::new);
        EntityRendererRegistry.register(ModEntities.SMOKEGRENADE,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.GrenadeEntityRenderer::new);
        EntityRendererRegistry.register(ModEntities.INCENDIARY,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.GrenadeEntityRenderer::new);
        EntityRendererRegistry.register(ModEntities.MOLOTOV,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.GrenadeEntityRenderer::new);
        EntityRendererRegistry.register(ModEntities.DECOY,
                cn.woshiikun_1145.mcmod.choco.cssf.client.grenade.render.GrenadeEntityRenderer::new);
    }

    // 爆破交互按键状态（按住状态翻转时才发包，避免每 tick 刷包）
    private static boolean plantHeld = false;
    private static boolean defuseHeld = false;
    // 安放中/安放完成后仍按着使用键 → 抑制拆除触发，直到松键后重新按下
    // （修复：安放完成瞬间手上的 C4 消失、附近出现炸弹实体，若仍按着右键会立刻误发拆除 start）
    private static boolean suppressDefuseUntilRelease = false;

    /**
     * 【作用】注册打开菜单/商城、投票赞成/反对 4 个按键绑定，并挂每客户端 tick 轮询回调处理按键。
     * 【被谁使用】仅被本类 onInitializeClient 调用。
     */
    private void registerKeyBindings() {
        keyOpenMenu = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.cssf.open_menu",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_SEMICOLON,
                "category.cssf"
        ));

        keyOpenShop = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.cssf.open_shop",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_APOSTROPHE,
                "category.cssf"
        ));

        keyVoteYes = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.cssf.vote_yes",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F7,
                "category.cssf"
        ));

        keyVoteNo = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.cssf.vote_no",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F8,
                "category.cssf"
        ));

        // 安放/拆除 C4 按键：默认未绑定（UNKNOWN_KEY），与原版使用键（右键）任一按住即触发，
        // 键位可在 控制 → CSSF 匹配系统 分类下自定义
        keyPlantBomb = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.cssf.plant_bomb",
                InputUtil.Type.KEYSYM,
                InputUtil.UNKNOWN_KEY.getCode(),
                "category.cssf"
        ));
        keyDefuseBomb = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.cssf.defuse_bomb",
                InputUtil.Type.KEYSYM,
                InputUtil.UNKNOWN_KEY.getCode(),
                "category.cssf"
        ));

        // 【作用】每客户端 tick 末尾轮询按键：整段在保护上下文中运行（异常转客户端保护模式，
        //        不崩溃游戏）；先检查挂起的崩溃提示与保护模式门禁，再按握手状态决定是否响应按键
        ClientTickEvents.END_CLIENT_TICK.register(client -> ClientModGuardian.run("END_CLIENT_TICK", () -> {
            // "千万别点"挂起崩溃最先检查：tick 在主循环内且与当前屏幕无关，
            // 被其他模组顶号/断线切屏也无法绕过（必须在 player 判空之前）
            LastWordsScreen.throwIfCrashPending();

            // 客户端保护模式：模组功能全部停用（按键只提示，不发任何包）
            if (ClientModGuardian.isDisabled()) {
                if (client != null && client.player != null
                        && (keyOpenMenu.wasPressed() || keyOpenShop.wasPressed()
                        || keyVoteYes.wasPressed() || keyVoteNo.wasPressed())) {
                    client.player.sendMessage(LangUtil.tr("cssf.client.protect_mode_disabled"), false);
                }
                return;
            }

            if (client == null || client.player == null) return;

            // 【作用】对局内每秒上报主手物品串（完整 /give 格式含数据组件，ItemStrings.fromStack
            //        与商店解析同规则导出；空串 = 空手）：观察者 HUD 武器列据此完整重建物品渲染。
            //        观察者（旁观模式）与对局外玩家不上报，服务端仅接受红蓝成员的写入
            heldItemReportCounter++;
            if (heldItemReportCounter >= 20) {
                heldItemReportCounter = 0;
                if (HudOverlay.isInGame() && !client.player.isSpectator()) {
                    var mainStack = client.player.getMainHandStack();
                    String itemString = mainStack.isEmpty() ? ""
                            : cn.woshiikun_1145.mcmod.choco.cssf.util.ItemStrings.fromStack(
                                    mainStack, client.world.getRegistryManager());
                    ClientPlayNetworking.send(new HeldItemPayload(itemString));
                }
            }

            // 未握手成功时禁用全部功能
            if (!ClientHandshakeState.isHandshaked()) {
                if (keyOpenMenu.wasPressed() || keyOpenShop.wasPressed()
                        || keyVoteYes.wasPressed() || keyVoteNo.wasPressed()) {
                    client.player.sendMessage(LangUtil.tr("cssf.client.not_handshaked"), false);
                }
                return;
            }

            if (keyOpenMenu.wasPressed()) {
                if (client.currentScreen == null) {
                    client.setScreen(new MatchMenuScreen());
                } else if (client.currentScreen instanceof MatchMenuScreen) {
                    client.currentScreen.close();
                }
                return;
            }

            if (keyOpenShop.wasPressed()) {
                if (client.currentScreen == null) {
                    client.setScreen(new ShopScreen());
                } else if (client.currentScreen instanceof ShopScreen) {
                    client.currentScreen.close();
                }
                return;
            }

            // 【作用】按下投票键时构造对应投票动作包并直接发送给服务端
            if (keyVoteYes.wasPressed() && client.player != null) {
                MatchActionPayload payload = new MatchActionPayload(
                        MatchActionPayload.ActionType.VOTE_YES, "", 0, ""
                );
                ClientPlayNetworking.send(payload);
                return;
            }

            if (keyVoteNo.wasPressed() && client.player != null) {
                MatchActionPayload payload = new MatchActionPayload(
                        MatchActionPayload.ActionType.VOTE_NO, "", 0, ""
                );
                ClientPlayNetworking.send(payload);
            }

            // 【爆破交互】手持 C4 长按右键安放 / 靠近 C4 长按右键拆除（均为使用键）：
            // 按住状态（无界面打开时）翻转时发 start/stop，条件校验与进度累计在服务端
            tickBombInteraction(client);
        }));

        LOGGER.info("[CSSF - Client] Registered key bindings");
    }

    /**
     * 【作用】每客户端 tick 检测爆破交互按键（安放=手持 cssf:c4 + 右键（使用键）按住；
     *         拆除=3 格内存在 C4 实体 + 右键（使用键）按住），按住状态翻转时发
     *         PLANT_BOMB/DEFUSE_BOMB 的 start/stop 请求。阵营/包点/范围等条件由服务端校验并反馈。
     *         按住期间玩家自行移动（按住移动/跳跃键）也会翻转成 stop → 中断进度；
     *         被他人推动等被动位移不改变按键状态，进度继续累计。
     * 【被谁使用】本类 END_CLIENT_TICK 回调（仅游戏内且握手成功时）。
     */
    private static void tickBombInteraction(net.minecraft.client.MinecraftClient client) {
        var player = client.player;
        if (player == null) {
            plantHeld = false;
            defuseHeld = false;
            suppressDefuseUntilRelease = false;
            return;
        }
        boolean screenOpen = client.currentScreen != null;
        // 安放与拆除触发键：原版使用键（右键）或自定义安放/拆除键（默认未绑定）任一按住即触发
        boolean useHeld = !screenOpen && client.options.useKey.isPressed();
        boolean plantKeyHeld = !screenOpen && keyPlantBomb.isPressed();
        boolean defuseKeyHeld = !screenOpen && keyDefuseBomb.isPressed();
        // 玩家自行移动（按住原版移动/跳跃键）：只有自行移动才中断安放/拆除；
        // 被他人推动、击退等被动位移时玩家没有移动输入，进度照常累计
        boolean selfMoving = !screenOpen && (client.options.forwardKey.isPressed()
                || client.options.backKey.isPressed() || client.options.leftKey.isPressed()
                || client.options.rightKey.isPressed() || client.options.jumpKey.isPressed());

        // 安放：主手手持 C4（已在安放中则切换手持也算）且按住（使用键或自定义安放键）、未自行移动；
        // 已开始后切换手持不中断（plantHeld 保持 start 状态），服务端校验阵营/包点/阶段（自由安放开关放宽）
        boolean planting = (useHeld || plantKeyHeld) && !selfMoving
                && (plantHeld || player.getMainHandStack().isOf(ModItems.C4));
        if (planting != plantHeld) {
            plantHeld = planting;
            ClientPlayNetworking.send(new MatchActionPayload(
                    MatchActionPayload.ActionType.PLANT_BOMB, "", 0, planting ? "start" : "stop"));
            // 按住触发键期间自行移动 → 本地提示中断原因（松键引起的 stop 不提示）
            if (!planting && selfMoving && (useHeld || plantKeyHeld)) {
                player.sendMessage(LangUtil.tr("cssf.client.move_while_plant"), true);
            }
        }
        // 安放期间一直按着触发键 → 抑制拆除，直至全部触发键松开
        // （安放完成后继续按住右键/安放键不触发拆弹，需松开后重新按下）
        if (planting) {
            suppressDefuseUntilRelease = true;
        } else if (!useHeld && !plantKeyHeld && !defuseKeyHeld) {
            suppressDefuseUntilRelease = false;
        }

        // 拆除：附近（3 格）有 C4 实体且（使用键或自定义拆除键）按住；服务端要求 CT 且在拆除距离内。
        // 安放后未松键重按（suppressDefuseUntilRelease）时不触发
        boolean nearBomb = false;
        if (!screenOpen && client.world != null) {
            Box box = player.getBoundingBox().expand(BombInteractionManager.DEFUSE_RANGE_CLIENT);
            nearBomb = !client.world.getEntitiesByClass(BombEntity.class, box, e -> true).isEmpty();
        }
        boolean defusing = (useHeld || defuseKeyHeld) && nearBomb && !suppressDefuseUntilRelease
                && !selfMoving;
        if (defusing != defuseHeld) {
            defuseHeld = defusing;
            ClientPlayNetworking.send(new MatchActionPayload(
                    MatchActionPayload.ActionType.DEFUSE_BOMB, "", 0, defusing ? "start" : "stop"));
            // 按住触发键期间自行移动 → 本地提示中断原因（松键引起的 stop 不提示）
            if (!defusing && selfMoving && (useHeld || defuseKeyHeld)) {
                player.sendMessage(LangUtil.tr("cssf.client.move_while_defuse"), true);
            }
        }
    }
}
