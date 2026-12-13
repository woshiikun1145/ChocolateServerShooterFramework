package cn.woshiikun_1145.mcmod.choco.cssf.command;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.bomb.BombInteractionManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.ConfigManager;
import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.config.MapConfig;
import cn.woshiikun_1145.mcmod.choco.cssf.core.ModGuardian;
import cn.woshiikun_1145.mcmod.choco.cssf.data.Clan;
import cn.woshiikun_1145.mcmod.choco.cssf.data.MatchSession;
import cn.woshiikun_1145.mcmod.choco.cssf.data.PlayerProfile;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.MatchScheduler;
import cn.woshiikun_1145.mcmod.choco.cssf.match.PauseManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.QueueManager;
import cn.woshiikun_1145.mcmod.choco.cssf.match.VoteManager;
import cn.woshiikun_1145.mcmod.choco.cssf.network.CommandHintCache;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.network.payload.ConfigPayloads.OpenConfigScreenPayload;
import cn.woshiikun_1145.mcmod.choco.cssf.service.ClanManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.InventoryManager.InventorySnapshot;
import cn.woshiikun_1145.mcmod.choco.cssf.service.MachineCodeManager;
import cn.woshiikun_1145.mcmod.choco.cssf.service.PlayerDataManager;
import cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer;
import cn.woshiikun_1145.mcmod.choco.cssf.sound.MatchSoundPlayer.MatchSoundTimings;
import cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds;
import cn.woshiikun_1145.mcmod.choco.cssf.util.BandwidthTracker;
import cn.woshiikun_1145.mcmod.choco.cssf.util.GearSlots;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.command.CommandRegistryAccess;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.item.ItemStack;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【作用】/cssf 命令树的注册与全部子命令执行逻辑（服务端 Brigadier 命令）。
 * 【被谁使用】Cssf#onInitialize 经 CommandRegistrationCallback.EVENT 注册（Fabric 服务端命令注册回调）。
 * /cssf 命令树。结构一览：
 * <pre>
 * /cssf queue    join &lt;地图&gt; [模式] / quick [模式] / leave / status   （玩家）
 * /cssf match    status / list / forceend &lt;ID&gt;（forceend 需 OP≥2）
 * /cssf vote     kick &lt;玩家&gt; / kickyes / kickno
 * /cssf config / reload                                             （OP≥2）
 * /cssf data     get player|clan|map|global / edit player|clan|map|global / create player|clan / cover player|clan / restore bags / delete player|clan|map   （OP≥2，支持离线玩家）
 * /cssf ban      machinecode add &lt;玩家&gt; / add id &lt;机器码&gt; / remove &lt;机器码&gt; / list / get &lt;玩家&gt;   （OP≥2 机器码封禁）
 * /cssf debug    hud_test match_info_hud &lt;t|f&gt; / bandwidth start|stop|get|view / exception_protect_test [confirm] / allow_c4 to_be_planted_freely &lt;t|f&gt; / item_parse_test &lt;物品串&gt; / audio_test &lt;c4_defuse|c4_explosion|t_win|ct_win&gt; / read_errs（保护模式可用）/ get_logs &lt;fatalerr|latest|all&gt;（保护模式可用）/ restart_cssf（仅保护模式可用）  （OP≥2 调试；纯客户端演示分支在独立根命令 /cssfc debug，见 ClientDebugCommands）
 * </pre>
 * 每个节点按 registerXxx 方法拆分注册，执行逻辑为独立静态方法，便于增删子命令。
 */
public class ModCommands {

    // data get clan 展示战队创建时间用的格式化器（服务器本地时区）
    private static final DateTimeFormatter CREATED_AT_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    // data get/edit map 支持的全部字段名（小写规范化后）
    private static final String[] MAP_FIELDS = {
            "id", "displayname", "enabled", "wincondition", "targetkills", "maxduration", "tierule",
            "boundary", "redboundary", "blueboundary", "redspawns", "bluespawns",
            "minplayers", "cooldownseconds", "minredplayers", "minblueplayers", "preparetime",
            "boundarywarningtime", "boundarypenaltykills", "kickcooldownseconds",
            "reinforcementmode", "maxredplayers", "maxblueplayers", "reinforceable",
            "dimension", "background", "shopitems", "shopcolumns", "gametype", "bombsites", "bombsettings",
            "weather", "time", "defaultgear", "bombshop"
    };

    /** 地图背景图字段（Base64）最大长度（字符），超过拒绝写入（配置界面同规则校验） */
    private static final int MAX_BACKGROUND_LENGTH = 327680;

    // 默认装备合法槽位的规范全称（简写兼容由 GearSlots 输入侧归一承担；InventoryManager.applyToSlot 两种写法均可装备）
    private static final List<String> GEAR_SLOTS = GearSlots.CANONICAL_SLOTS;

    /**
     * 【作用】校验默认装备槽位（与配置界面 ConfigScreenSupport.validateGearSlots 同口径）：
     *         简写 head/chest/legs/feet/mainhand/offhand 与 /item replace 语法
     *         armor.head/chest/legs/feet、weapon.mainhand/offhand 等价归一后校验，
     *         另支持 armor.body 与 container.0~35（armor.body 玩家无该槽位，发放时进背包/掉落；
     *         container.N 写主背包 N 号槽）。归一与校验逻辑统一在 {@link GearSlots}。
     * 【被谁使用】dataEditGlobal 的 gear set 分支。
     */
    private static boolean isValidGearSlot(String slot) {
        return GearSlots.isValid(slot);
    }

    // data get clan 的合法单查字段
    private static final List<String> CLAN_GET_FIELDS =
            List.of("name", "abbr", "limit", "leader", "members", "badge", "createdat");
    // data edit clan 的合法字段
    private static final List<String> CLAN_EDIT_FIELDS = List.of("name", "abbr", "limit", "leader", "badge");

    /**
     * 【作用】校验战队名写法：引号内名字首尾不得有空白（{@code " Team Kun"} 不合法——
     *         名字必须被引号直接包裹，正确写法 {@code "Team Kun"}）。
     * @return null 表示合法，否则返回可直接发给玩家的错误消息
     * 【被谁使用】dataGetClan / dataEditClan / dataDeleteClan（string() 参数剥引号后的名字校验）。
     */
    private static String checkClanNameFormat(String name) {
        if (!name.isEmpty() && (name.charAt(0) == ' ' || name.charAt(name.length() - 1) == ' ')) {
            return LangUtil.trs("cssf.cmd.clan_name_format_err", name, name.trim());
        }
        return null;
    }

    /**
     * 【作用】注册 /cssf 命令树根节点，并挂接 queue/match/vote/config/reload/data 各子命令分支。
     * 【被谁使用】Cssf#onInitialize（以方法引用注册到 Fabric CommandRegistrationCallback，服务端命令注册阶段调用）。
     */
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher,
                                CommandRegistryAccess registryAccess,
                                CommandManager.RegistrationEnvironment environment) {

        var cssf = CommandManager.literal("cssf")
                .requires(source -> source.hasPermissionLevel(0))
                .executes(guard("cssf", ModCommands::showHelp));

        registerQueue(cssf);
        registerMatch(cssf);
        registerVote(cssf);
        registerConfigAndReload(cssf);
        registerData(cssf);
        registerBan(cssf);
        registerDebug(cssf);

        dispatcher.register(cssf);
        Cssf.LOGGER.info("[CSSF - Commands] Registered commands under /cssf");
    }

    // ==================== /cssf ban（OP≥2 机器码封禁） ====================

    /**
     * 【作用】注册 /cssf ban 机器码封禁子命令树：machinecode add &lt;玩家&gt;（按在线玩家封禁其上报
     *         机器码）、add id &lt;机器码&gt;（直接按机器码封禁）、remove &lt;机器码&gt;（完整值或唯一前缀）、
     *         list（封禁名单）、get &lt;玩家&gt;（查询在线玩家机器码）。
     * 【被谁使用】register（命令注册阶段调用）。仅服务端。
     */
    private static void registerBan(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        var ban = CommandManager.literal("ban")
                .requires(source -> source.hasPermissionLevel(2))
                .executes(usage(LangUtil.trs("cssf.cmd.usage.ban_machinecode")));

        var machinecode = CommandManager.literal("machinecode")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.ban_machinecode")));
        machinecode.then(CommandManager.literal("add")
                .then(CommandManager.argument("player", EntityArgumentType.player())
                        .executes(guard("ban.machinecode.add_player", ModCommands::banMachineCodeAddPlayer)))
                .then(CommandManager.literal("id")
                        .then(CommandManager.argument("code", StringArgumentType.word())
                                .executes(guard("ban.machinecode.add_id", ModCommands::banMachineCodeAddId)))));
        machinecode.then(CommandManager.literal("remove")
                .then(CommandManager.argument("code", StringArgumentType.word())
                        .executes(guard("ban.machinecode.remove", ModCommands::banMachineCodeRemove))));
        machinecode.then(CommandManager.literal("list")
                .executes(guard("ban.machinecode.list", ModCommands::banMachineCodeList)));
        machinecode.then(CommandManager.literal("get")
                .then(CommandManager.argument("player", EntityArgumentType.player())
                        .executes(guard("ban.machinecode.get", ModCommands::banMachineCodeGet))));

        ban.then(machinecode);
        cssf.then(ban);
    }

    /*
    此方法用于按在线玩家封禁其上报的机器码（封禁后同机器换账号也无法进服）
    调用方：registerBan 的 machinecode add <玩家> 分支
    参数：ctx 命令上下文（player 目标在线玩家）
    返回值：1 成功 / 0 失败
    */
    private static int banMachineCodeAddPlayer(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
        MachineCodeManager manager = MachineCodeManager.getInstance();
        String code = manager.getCode(target.getUuid());
        if (code.isEmpty()) {
            ctx.getSource().sendError(Text.literal(
                    LangUtil.trs("cssf.cmd.ban.machinecode.no_code", target.getName().getString())));
            return 0;
        }
        if (!manager.banCode(code, target.getName().getString())) {
            ctx.getSource().sendError(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.already_banned")));
            return 0;
        }
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.ban.machinecode.add_done", code, target.getName().getString())));
        return 1;
    }

    /*
    此方法用于直接按机器码封禁（适用于封禁名单中已有记录、但目标玩家当前不在线的情形）
    调用方：registerBan 的 machinecode add id <机器码> 分支
    参数：ctx 命令上下文（code 64 位十六进制机器码）
    返回值：1 成功 / 0 失败
    */
    private static int banMachineCodeAddId(CommandContext<ServerCommandSource> ctx) {
        String code = StringArgumentType.getString(ctx, "code").toLowerCase();
        MachineCodeManager manager = MachineCodeManager.getInstance();
        if (!manager.isValidCode(code)) {
            ctx.getSource().sendError(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.invalid_code")));
            return 0;
        }
        if (!manager.banCode(code, "?")) {
            ctx.getSource().sendError(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.already_banned")));
            return 0;
        }
        ctx.getSource().sendMessage(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.add_id_done", code)));
        return 1;
    }

    /*
    此方法用于解封机器码（输入完整机器码或唯一前缀；前缀命中多条时拒绝并要求完整输入）
    调用方：registerBan 的 machinecode remove <机器码> 分支
    参数：ctx 命令上下文（code 机器码完整值或前缀）
    返回值：1 成功 / 0 失败
    */
    private static int banMachineCodeRemove(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "code");
        MachineCodeManager manager = MachineCodeManager.getInstance();
        List<MachineCodeManager.BannedMachineCode> hits = manager.findBanned(input);
        if (hits.isEmpty()) {
            ctx.getSource().sendError(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.remove_not_found")));
            return 0;
        }
        if (hits.size() > 1) {
            ctx.getSource().sendError(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.remove_ambiguous")));
            return 0;
        }
        manager.removeBanned(hits.get(0).code);
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.ban.machinecode.remove_done", hits.get(0).code)));
        return 1;
    }

    /*
    此方法用于展示机器码封禁名单（逐条：序号 / 完整机器码 / 封禁时留档的玩家名 / 封禁时间）
    调用方：registerBan 的 machinecode list 分支
    参数：ctx 命令上下文
    返回值：1 成功
    */
    private static int banMachineCodeList(CommandContext<ServerCommandSource> ctx) {
        List<MachineCodeManager.BannedMachineCode> codes = MachineCodeManager.getInstance().getBannedCodes();
        if (codes.isEmpty()) {
            ctx.getSource().sendMessage(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.list_empty")));
            return 1;
        }
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.ban.machinecode.list_header", String.valueOf(codes.size()))));
        int index = 1;
        for (MachineCodeManager.BannedMachineCode entry : codes) {
            String time = CREATED_AT_FORMAT.format(Instant.ofEpochMilli(entry.time));
            ctx.getSource().sendMessage(Text.literal(LangUtil.trs("cssf.cmd.ban.machinecode.list_item",
                    String.valueOf(index++), entry.code,
                    entry.player == null || entry.player.isEmpty() ? "?" : entry.player, time)));
        }
        return 1;
    }

    /*
    此方法用于查询在线玩家上报的机器码（供管理员复制后执行 add id 封禁离线目标）
    调用方：registerBan 的 machinecode get <玩家> 分支
    参数：ctx 命令上下文（player 目标在线玩家）
    返回值：1 成功 / 0 失败
    */
    private static int banMachineCodeGet(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
        MachineCodeManager manager = MachineCodeManager.getInstance();
        String code = manager.getCode(target.getUuid());
        if (code.isEmpty()) {
            ctx.getSource().sendError(Text.literal(
                    LangUtil.trs("cssf.cmd.ban.machinecode.no_code", target.getName().getString())));
            return 0;
        }
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.ban.machinecode.get_result", target.getName().getString(), code)));
        return 1;
    }

    // ==================== /cssf debug（OP≥2 调试） ====================

    /**
     * 【作用】注册 /cssf debug 调试子命令树：match_info_hud（强制显示比赛信息栏）、
     *         bandwidth（服务器带宽记录 start/stop/get/view）。
     * 【被谁使用】register（命令注册阶段调用）。仅服务端。
     */
    private static void registerDebug(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        var debug = CommandManager.literal("debug")
                .requires(source -> source.hasPermissionLevel(2))
                .executes(usage(LangUtil.trs("cssf.cmd.usage.debug")));

        // ----- hud_test：HUD 显示调试（match_info_hud 强制广播真实首个对局信息栏，仅服务端负责） -----
        // 纯客户端演示分支（mvp_banner/victory_banner/spectate_ui/vote/match_succeeded）已迁移到
        // 客户端本地命令（client/command/ClientDebugCommands），同名 /cssf debug 路径本地执行不经过服务端
        debug.then(CommandManager.literal("hud_test")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.debug_hud_test")))
                .then(CommandManager.literal("match_info_hud")
                        .then(CommandManager.argument("enabled", StringArgumentType.word())
                                .suggests(ModCommands::suggestDebugToggle)
                                .executes(guard("debug.hud_test.match_info_hud", ModCommands::debugMatchInfoHud)))));

        // ----- bandwidth：服务器带宽记录 -----
        debug.then(CommandManager.literal("bandwidth")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.debug_bandwidth")))
                .then(CommandManager.literal("start").executes(guard("debug.bandwidth.start", ctx -> debugBandwidth(ctx, "start"))))
                .then(CommandManager.literal("stop").executes(guard("debug.bandwidth.stop", ctx -> debugBandwidth(ctx, "stop"))))
                .then(CommandManager.literal("get").executes(guard("debug.bandwidth.get", ctx -> debugBandwidth(ctx, "get"))))
                .then(CommandManager.literal("view").executes(guard("debug.bandwidth.view", ctx -> debugBandwidth(ctx, "view")))));

        // ----- exception_protect_test：保护模式触发测试（两步确认，验证全局异常保护链路） -----
        debug.then(CommandManager.literal("exception_protect_test")
                .executes(guard("debug.exception_protect_test", ctx -> exceptionProtectTest(ctx, false)))
                .then(CommandManager.literal("confirm")
                        .executes(guard("debug.exception_protect_test.confirm", ctx -> exceptionProtectTest(ctx, true)))));

        // ----- allow_c4：C4 安放限制开关（to_be_planted_freely = T 可在任意位置安放，不要求站在包点内） -----
        debug.then(CommandManager.literal("allow_c4")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.debug_allow_c4")))
                .then(CommandManager.literal("to_be_planted_freely")
                        .then(CommandManager.argument("enabled", StringArgumentType.word())
                                .suggests(ModCommands::suggestDebugToggle)
                                .executes(guard("debug.allow_c4.to_be_planted_freely", ModCommands::debugAllowC4FreePlanting)))));

        // ----- item_parse_test：物品字符串解析校验（等价 /give 格式），成功直接发放到执行者背包 -----
        debug.then(CommandManager.literal("item_parse_test")
                .then(CommandManager.argument("itemString", StringArgumentType.greedyString())
                        .executes(guard("debug.item_parse_test", ModCommands::debugItemParseTest))));

        // ----- audio_test：模拟战局对应情形下的完整播报序列（非定位试听给执行者） -----
        var audioTest = CommandManager.literal("audio_test")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.debug_audio_test")));
        audioTest.then(CommandManager.literal("c4_defuse")
                .executes(guard("debug.audio_test.c4_defuse", ctx -> debugTestSound(ctx, "c4_defuse"))));
        audioTest.then(CommandManager.literal("c4_explosion")
                .executes(guard("debug.audio_test.c4_explosion", ctx -> debugTestSound(ctx, "c4_explosion"))));
        audioTest.then(CommandManager.literal("t_win")
                .executes(guard("debug.audio_test.t_win", ctx -> debugTestSound(ctx, "t_win"))));
        audioTest.then(CommandManager.literal("ct_win")
                .executes(guard("debug.audio_test.ct_win", ctx -> debugTestSound(ctx, "ct_win"))));
        debug.then(audioTest);

        // ----- read_errs：读取服务端日志（logs/latest.log）最近的 ERROR 条目 -----
        // 保护模式启用后仍可用（只读日志，与 get_logs 同为救急排障命令）
        debug.then(CommandManager.literal("read_errs")
                .executes(guardAllowProtected("debug.read_errs", ModCommands::debugReadErrors)));

        // ----- restart_cssf：保护模式下强制重启模组服务（解除保护并重载配置与数据） -----
        debug.then(CommandManager.literal("restart_cssf")
                .executes(guardAllowProtected("debug.restart_cssf", ModCommands::debugRestartCssf)));

        // ----- get_logs：下载错误日志到 config/cssf/download/<服务器名>/<时间戳>/ -----
        // 保护模式启用后仍需可用（仅复制文件，不走普通 guard 的停用拦截）
        debug.then(CommandManager.literal("get_logs")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.debug_get_logs")))
                .then(CommandManager.argument("log", StringArgumentType.word())
                        .suggests(ModCommands::suggestLogNames)
                        .executes(guardAllowProtected("debug.get_logs", ModCommands::debugGetLogs))));

        cssf.then(debug);
    }

    /**
     * debug audio_test <c4_defuse|c4_explosion|t_win|ct_win>：模拟战局对应情形下的完整播报序列，
     * 按真实对局的触发时序非定位试听给执行者——
     * c4_defuse    = 拆除成功：拆除确认音 + 语音播报同时响起，1 秒后 CT 回合胜利音；
     * c4_explosion = C4 起爆：1.5 秒引信音 → 爆炸轰鸣，爆炸 1 秒后 T 回合胜利音；
     * t_win        = T 全歼 CT 回合胜利音（立即）；
     * ct_win       = CT 全歼 T/超时回合胜利音（立即）。
     * 【被谁使用】registerDebug 的 audio_test 分支。
     */
    private static int debugTestSound(CommandContext<ServerCommandSource> ctx, String which) {
        if (!(ctx.getSource().getEntity() instanceof ServerPlayerEntity player)) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.player_only_sound"));
            return 0;
        }
        switch (which) {
            case "c4_defuse" -> {
                MatchSoundPlayer.playToPlayer(player, ModSounds.C4_DEFUSED.value(), 1.0f, 1.0f);
                MatchSoundPlayer.playToPlayer(player, ModSounds.C4_DEFUSED_ANNOUNCE.value(), 1.0f, 1.0f);
                MatchScheduler.scheduleDelayed(MatchSoundTimings.DEFUSED_WIN_DELAY_MILLIS, () ->
                        MatchSoundPlayer.playToPlayer(player, ModSounds.CT_WIN.value(), 1.0f, 1.0f));
            }
            case "c4_explosion" -> {
                MatchSoundPlayer.playToPlayer(player, ModSounds.C4_DETONATION.value(), 1.0f, 1.0f);
                MatchScheduler.scheduleDelayed(MatchSoundTimings.DETONATION_LEAD_MILLIS, () ->
                        MatchSoundPlayer.playToPlayer(player, ModSounds.C4_EXPLOSION.value(), 1.0f, 1.0f));
                MatchScheduler.scheduleDelayed(
                        MatchSoundTimings.DETONATION_LEAD_MILLIS + MatchSoundTimings.EXPLOSION_WIN_DELAY_MILLIS, () ->
                        MatchSoundPlayer.playToPlayer(player, ModSounds.T_WIN.value(), 1.0f, 1.0f));
            }
            case "t_win" ->
                    MatchSoundPlayer.playToPlayer(player, ModSounds.T_WIN.value(), 1.0f, 1.0f);
            case "ct_win" ->
                    MatchSoundPlayer.playToPlayer(player, ModSounds.CT_WIN.value(), 1.0f, 1.0f);
            default -> {
                player.sendMessage(LangUtil.tr("cssf.cmd.debug.audio_unknown", which), false);
                return 0;
            }
        }
        player.sendMessage(LangUtil.tr("cssf.cmd.debug.audio_done", which), false);
        return 1;
    }

    /** 日志尾部最多读取的字节数（约 2000 行，覆盖常规排障窗口，避免整读超大日志） */
    private static final int READ_ERRS_TAIL_BYTES = 256 * 1024;
    /** latest.log 行格式：[HH:mm:ss] [线程/级别]: 消息（级别捕获组用于筛 ERROR；不匹配的行视为上一条目的堆栈/续行） */
    private static final Pattern READ_ERRS_LINE = Pattern.compile(
            "^\\[(\\d{1,2}:\\d{2}:\\d{2})\\] \\[([^/\\]]+)/(\\w+)\\]: (.*)$");

    /**
     * debug read_errs：读取服务端日志 logs/latest.log 末尾（最多 256KB），解析最近 3 条 ERROR
     * 级别条目并按"最新在前"输出：时间 + 线程 + 消息（超长截断 256 字符），堆栈/续行只提示行数
     * 不逐行输出（避免刷屏，完整内容引导查看 logs/latest.log）。
     * 支持控制台执行；日志文件缺失或不可读时给出明确提示。
     * 【被谁使用】registerDebug 的 read_errs 分支。
     */
    private static int debugReadErrors(CommandContext<ServerCommandSource> ctx) {
        Path logPath = FabricLoader.getInstance().getGameDir().resolve("logs").resolve("latest.log");
        if (!Files.exists(logPath)) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.readerrs_no_file", logPath));
            return 0;
        }

        // 【作用】尾部截读：只读文件末尾 READ_ERRS_TAIL_BYTES 字节，避免整读随运行时间无限增长的 latest.log
        String tail;
        try (FileChannel channel = FileChannel.open(logPath, StandardOpenOption.READ)) {
            long size = channel.size();
            int readBytes = (int) Math.min(size, READ_ERRS_TAIL_BYTES);
            channel.position(size - readBytes);
            ByteBuffer buffer = ByteBuffer.allocate(readBytes);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) break;
            }
            tail = new String(buffer.array(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.readerrs_read_fail", e.getMessage()));
            return 0;
        }

        // 【作用】逐行解析日志条目：行首匹配 [时间] [线程/级别]: 的为条目头，
        //        仅 ERROR 级别计入结果；不匹配的行是上一条目的堆栈/续行（上一条为 ERROR 时累加计数）
        List<String> headers = new ArrayList<>();   // ERROR 条目 "时间|线程"
        List<String> messages = new ArrayList<>();  // 对应消息正文
        List<Integer> stackCounts = new ArrayList<>(); // 对应堆栈/续行行数
        String[] lines = tail.split("\n", -1);
        boolean prevIsError = false;
        for (int i = 1; i < lines.length; i++) { // 首行可能从字节截断处开始，跳过
            String line = lines[i];
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            Matcher m = READ_ERRS_LINE.matcher(line);
            if (m.matches()) {
                prevIsError = "ERROR".equals(m.group(3));
                if (prevIsError) {
                    headers.add(m.group(1) + "|" + m.group(2));
                    messages.add(m.group(4));
                    stackCounts.add(0);
                }
            } else if (prevIsError && !headers.isEmpty()) {
                stackCounts.set(stackCounts.size() - 1, stackCounts.get(stackCounts.size() - 1) + 1);
            }
        }

        if (headers.isEmpty()) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.readerrs_no_errors"));
            return 0;
        }

        int total = headers.size();
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.readerrs_header", total));
        int from = Math.max(0, total - 3);
        int shown = 0;
        for (int i = total - 1; i >= from; i--) {
            shown++;
            String[] meta = headers.get(i).split("\\|", 2);
            String msg = NetworkHandler.truncateByUtf8Bytes(messages.get(i), 256);
            String stack = stackCounts.get(i) > 0 ? LangUtil.trs("cssf.cmd.debug.readerrs_stack_suffix", stackCounts.get(i)) : "";
            ctx.getSource().sendMessage(Text.literal(
                    LangUtil.trs("cssf.cmd.debug.readerrs_entry", shown, meta[0], meta[1], msg) + stack));
        }
        return 1;
    }

    /**
     * debug restart_cssf：保护模式下强制重启模组服务（仅保护模式可用）。
     * 执行内容见 {@link ModGuardian#restartServices}：清空调度器挂起任务 → 解除保护模式 →
     * 兜底结算残留对局 → 重载配置/玩家数据/背包存储 → 清理残留头顶前缀队伍。
     * 重启过程中任一步再次异常会自动重新进入保护模式（日志与公屏均有提示）。
     * 支持控制台执行。
     * 【被谁使用】registerDebug 的 restart_cssf 分支。
     */
    private static int debugRestartCssf(CommandContext<ServerCommandSource> ctx) {
        if (!ModGuardian.isDisabled()) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.restart_not_protected"));
            return 0;
        }
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.restart_started"));
        ModGuardian.restartServices();
        if (ModGuardian.isDisabled()) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.restart_reprotected"));
        } else {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.restart_done"));
        }
        return 1;
    }

    /**
     * debug get_logs <fatalerr|latest|all>：把指定错误日志复制到
     * config/cssf/download/&lt;服务器名&gt;/&lt;yyyyMMdd-HHmmss&gt;/ 下（"下载"即服务端落盘副本，
     * 便于管理员从服主目录取走）。保护模式启用后依然可用（guardAllowProtected）。
     * 【被谁使用】registerDebug 的 get_logs 分支。
     */
    private static int debugGetLogs(CommandContext<ServerCommandSource> ctx) {
        String which = StringArgumentType.getString(ctx, "log").trim().toLowerCase();
        List<Path> sources = new ArrayList<>();
        if (which.equals("fatalerr") || which.equals("all")) {
            sources.add(ModGuardian.fatalErrorLogPath());
        }
        if (which.equals("latest") || which.equals("all")) {
            sources.add(FabricLoader.getInstance().getGameDir().resolve("logs").resolve("latest.log"));
        }
        if (sources.isEmpty()) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_unknown", which));
            return 0;
        }
        List<Path> existing = new ArrayList<>();
        for (Path path : sources) {
            if (Files.exists(path)) existing.add(path);
        }
        if (existing.isEmpty()) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_none"));
            return 0;
        }

        // 【修改】玩家执行：日志内容经 S2C 分片下发，由客户端写盘到
        //         config/cssf/download/<服务器地址>/<时间戳>/（玩家无需到服务器文件系统取件）
        if (ctx.getSource().getEntity() instanceof ServerPlayerEntity player) {
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            List<String> sent = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            for (Path source : existing) {
                try {
                    NetworkHandler.sendLogDownload(player, source, timestamp);
                    sent.add(source.getFileName().toString());
                } catch (IOException e) {
                    failed.add(LangUtil.trs("cssf.cmd.debug.getlogs_fail_item", source.getFileName(),
                            e.getClass().getSimpleName(), e.getMessage()));
                }
            }
            if (!sent.isEmpty()) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_sent",
                        timestamp, String.join(", ", sent)));
            }
            if (!failed.isEmpty()) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_send_failed",
                        String.join("; ", failed)));
            }
            return sent.isEmpty() ? 0 : 1;
        }

        // 控制台执行（无客户端可写盘）：回退为服务端落盘（原逻辑）
        String serverName = serverNameForDownload(ctx);
        Path dir = FabricLoader.getInstance().getConfigDir()
                .resolve("cssf").resolve("download").resolve(serverName)
                .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        try {
            Files.createDirectories(dir);
            List<String> copied = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            for (Path source : existing) {
                Path target = dir.resolve(source.getFileName().toString());
                // 【修复】逐文件隔离复制 + 瞬时锁定重试：latest.log 正被服务器写入/被其他
                //         程序占用（如双开客户端、日志查看器）时 Windows 会报文件占用，
                //         此前单文件失败会让整批报"下载失败"且已成功部分被掩盖；
                //         占用多为瞬时，短间隔重试通常即可通过
                IOException lastError = null;
                for (int attempt = 0; attempt < 3 && lastError == null; attempt++) {
                    try {
                        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                        copied.add(target.getFileName().toString());
                    } catch (IOException e) {
                        lastError = e;
                        try {
                            Thread.sleep(150);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                if (lastError != null) {
                    failed.add(LangUtil.trs("cssf.cmd.debug.getlogs_fail_item", source.getFileName(),
                            lastError.getClass().getSimpleName(), lastError.getMessage()));
                }
            }
            if (!copied.isEmpty()) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_copied",
                        dir, String.join(", ", copied)));
            }
            if (!failed.isEmpty()) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_copy_failed",
                        String.join("; ", failed)));
            }
            return copied.isEmpty() ? 0 : 1;
        } catch (IOException e) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.getlogs_mkdir_fail", e.getMessage()));
            return 0;
        }
    }

    /** 下载目录的服务器名（取存档/关卡名；非法文件名字符替换为下划线） */
    private static String serverNameForDownload(CommandContext<ServerCommandSource> ctx) {
        String name = null;
        try {
            name = ctx.getSource().getServer().getSaveProperties().getLevelName();
        } catch (Throwable ignored) {
            // 部分环境取不到存档名时回退 server
        }
        if (name == null || name.isBlank()) name = "server";
        name = name.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        return name.length() > 64 ? name.substring(0, 64) : name;
    }

    /**
     * debug item_parse_test <物品字符串>：按商店/默认装备同款解析规则（"物品ID 数量" / SNBT 组件，
     * 与 /give 格式一致）校验物品字符串，解析成功直接发放到执行者背包并回显物品名/数量/注册 ID，
     * 失败给出明确错误——用于验证配置界面"手持添加"导出的组件串与手填 itemId 是否有效。
     * 【被谁使用】registerDebug 的 item_parse_test 分支。
     */
    private static int debugItemParseTest(CommandContext<ServerCommandSource> ctx) {
        if (!(ctx.getSource().getEntity() instanceof ServerPlayerEntity player)) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.itemparse_player_only"));
            return 0;
        }
        String itemString = StringArgumentType.getString(ctx, "itemString").trim();
        if (itemString.isEmpty()) {
            player.sendMessage(LangUtil.tr("cssf.cmd.debug.itemparse_usage"), false);
            return 0;
        }
        ItemStack stack = InventoryManager.getInstance()
                .parseAndBuild(player, itemString);
        if (stack == null || stack.isEmpty()) {
            player.sendMessage(LangUtil.tr("cssf.cmd.debug.itemparse_fail", itemString), false);
            return 0;
        }
        player.getInventory().offerOrDrop(stack);
        player.sendMessage(LangUtil.tr("cssf.cmd.debug.itemparse_ok", stack.getName().getString(),
                stack.getCount(), net.minecraft.registry.Registries.ITEM.getId(stack.getItem())), false);
        return 1;
    }

    /**
     * debug allow_c4 to_be_planted_freely <t|f>：允许/不允许 T 在任意位置安放 C4（不要求站在包点内）。
     * 仅内存态开关（重启恢复默认"不允许"），对全部爆破对局生效。
     * 【被谁使用】registerDebug 的 allow_c4 分支。
     */
    private static int debugAllowC4FreePlanting(CommandContext<ServerCommandSource> ctx) {
        String arg = StringArgumentType.getString(ctx, "enabled").trim().toLowerCase();
        Boolean enable = switch (arg) {
            case "t", "true", "1", "开" -> true;
            case "f", "false", "0", "关" -> false;
            default -> null;
        };
        if (enable == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.allowc4_usage"));
            return 0;
        }
        BombInteractionManager.setFreePlantingAllowed(enable);
        if (enable) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.allowc4_on"));
        } else {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.allowc4_off"));
        }
        return 1;
    }

    /**
     * debug match_info_hud <t|f>：强制显示/关闭比赛信息栏（仅作用于执行者自己的客户端）。
     * 开启后仅执行命令的管理员每秒收到首个活跃对局的 HUD（服务端单目标推送）；
     * 关闭时立即向执行者发清空包复位其客户端 HUD。
     * 【被谁使用】registerDebug 的 match_info_hud 分支。
     */
    private static int debugMatchInfoHud(CommandContext<ServerCommandSource> ctx) {
        // 信息栏是客户端显示：仅支持游戏内玩家执行，只影响执行者自己的客户端
        if (!(ctx.getSource().getEntity() instanceof ServerPlayerEntity executor)) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.matchhud_player_only"));
            return 0;
        }
        String arg = StringArgumentType.getString(ctx, "enabled").trim().toLowerCase();
        Boolean enable = switch (arg) {
            case "t", "true", "1", "开" -> true;
            case "f", "false", "0", "关" -> false;
            default -> null;
        };
        if (enable == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.matchhud_usage"));
            return 0;
        }
        MatchManager.getInstance().setMatchHudForced(enable, executor.getUuid());
        if (enable) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.matchhud_on"));
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.matchhud_on_hint"));
        } else {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.matchhud_off"));
        }
        return 1;
    }

    /**
     * debug bandwidth <start|stop|get|view>：服务器带宽记录（Netty 管线字节统计）。
     * 【被谁使用】registerDebug 的 bandwidth 分支（四个字面量子命令共用本执行器）。
     */
    private static int debugBandwidth(CommandContext<ServerCommandSource> ctx, String action) {
        switch (action) {
            case "start" -> {
                BandwidthTracker.startRecording();
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.bandwidth_start"));
            }
            case "stop" -> {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.bandwidth_stop", BandwidthTracker.stopRecording()));
            }
            case "get" -> {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.bandwidth_get", BandwidthTracker.getCurrentBandwidth()));
            }
            case "view" -> {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.bandwidth_view", BandwidthTracker.getViewReport()));
            }
            default -> {
                return 0;
            }
        }
        return 1;
    }

    /** 保护模式测试确认的有效期（毫秒）：发起后需在该窗口内 confirm */
    private static final long PROTECT_TEST_CONFIRM_WINDOW_MS = 30_000;
    /** 保护模式测试确认截止时间戳（0 = 未发起）；单一调试开关，不区分发起者 */
    private static volatile long protectTestConfirmUntil = 0;

    /**
     * debug exception_protect_test [confirm]：保护模式触发测试（两步确认）。
     * 不带 confirm：记录确认窗口（30 秒）并发出危险操作警告；
     * 带 confirm：在窗口内则从执行器内抛出人为测试异常——由本命令的 guard 包装捕获，
     * 走与生产完全相同的保护链路（ModGuardian.engage → 控制台堆栈 → 全服广播 → 强制结算对局 → 模组停用）。
     * 保护模式已启用时本命令会被 guard 直接拦截并提示。
     * 【被谁使用】registerDebug 的 exception_protect_test 分支。
     */
    private static int exceptionProtectTest(CommandContext<ServerCommandSource> ctx, boolean confirmed) {
        if (ModGuardian.isDisabled()) {
            // 正常情况下 guard 已拦截；双保险提示
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.protecttest_active"));
            return 0;
        }
        if (!confirmed) {
            protectTestConfirmUntil = System.currentTimeMillis() + PROTECT_TEST_CONFIRM_WINDOW_MS;
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.protecttest_warning"));
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.protecttest_confirm_hint"));
            Cssf.LOGGER.warn("[CSSF - ModCommands] Protection-mode test initiated, awaiting confirm within {}s",
                    PROTECT_TEST_CONFIRM_WINDOW_MS / 1000);
            return 1;
        }
        if (System.currentTimeMillis() > protectTestConfirmUntil) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.protecttest_timeout"));
            return 0;
        }
        protectTestConfirmUntil = 0;
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.debug.protecttest_confirmed"));
        throw new RuntimeException(LangUtil.trs("cssf.cmd.debug.protecttest_exc"));
    }

    // ==================== /cssf queue ====================

    private static void registerQueue(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        var queue = CommandManager.literal("queue")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.queue")));

        queue.then(CommandManager.literal("join")
                .then(CommandManager.argument("map", StringArgumentType.string())
                        .suggests(ModCommands::suggestMapIds)
                        .executes(guard("queue.join", ModCommands::queueJoin))
                        .then(CommandManager.argument("mode", StringArgumentType.word())
                                .suggests(ModCommands::suggestModes)
                                .executes(guard("queue.join", ModCommands::queueJoin)))));

        queue.then(CommandManager.literal("quick")
                .executes(guard("queue.quick", ModCommands::queueQuick))
                .then(CommandManager.argument("mode", StringArgumentType.word())
                        .suggests(ModCommands::suggestModes)
                        .executes(guard("queue.quick", ModCommands::queueQuick))));

        queue.then(CommandManager.literal("leave")
                .executes(guard("queue.leave", ModCommands::queueLeave)));

        queue.then(CommandManager.literal("status")
                .executes(guard("queue.status", ModCommands::queueStatus)));

        cssf.then(queue);
    }

    // /cssf queue join <地图> [模式]：加入指定地图的匹配队列
    private static int queueJoin(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = requirePlayer(ctx);
        if (player == null) return 0;
        String mapId = StringArgumentType.getString(ctx, "map");
        QueueManager.getInstance().joinQueue(player, mapId, 0, modeOf(ctx));
        return 1;
    }

    // /cssf queue quick [模式]：加入快速匹配队列
    private static int queueQuick(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = requirePlayer(ctx);
        if (player == null) return 0;
        QueueManager.getInstance().joinQuickQueue(player, modeOf(ctx));
        return 1;
    }

    // /cssf queue leave：退出匹配队列
    private static int queueLeave(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = requirePlayer(ctx);
        if (player == null) return 0;
        QueueManager.getInstance().leaveQueue(player);
        return 1;
    }

    /** 队列状态：自身所在队列 + 快速匹配队列人数（合并原 match status_quick） */
    private static int queueStatus(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = requirePlayer(ctx);
        if (player == null) return 0;
        UUID uuid = player.getUuid();
        String state;
        if (MatchManager.getInstance().isInGame(uuid)) {
            state = LangUtil.trs("cssf.cmd.queue.state_in_game");
        } else if (QueueManager.getInstance().isInQueue(uuid)) {
            state = LangUtil.trs("cssf.cmd.queue.state_in_queue");
        } else {
            state = LangUtil.trs("cssf.cmd.queue.state_idle");
        }
        int quickSize = QueueManager.getInstance().getQuickQueueSize();
        player.sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.queue.status", state, quickSize,
                        quickSize >= 2 ? LangUtil.trs("cssf.cmd.queue.status_matching")
                                : LangUtil.trs("cssf.cmd.queue.status_waiting"))
        ), false);
        return 1;
    }

    // ==================== /cssf match ====================

    private static void registerMatch(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        var match = CommandManager.literal("match")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.match")));

        match.then(CommandManager.literal("status")
                .executes(guard("match.status", ModCommands::matchStatus)));

        match.then(CommandManager.literal("list")
                .executes(guard("match.list", ModCommands::matchList)));

        // forceend <id>：支持 match list 显示的 8 位短 ID（Tab 可补全）
        match.then(CommandManager.literal("forceend")
                .requires(source -> source.hasPermissionLevel(2))
                .then(CommandManager.argument("id", StringArgumentType.string())
                        .suggests(ModCommands::suggestSessionIds)
                        .executes(guard("match.forceend", ModCommands::forceEndSession))));

        // pause <id>：管理员强制不限时暂停对局（HUD 时间位显示 --:--；/cssf match resume 恢复）
        match.then(CommandManager.literal("pause")
                .requires(source -> source.hasPermissionLevel(2))
                .then(CommandManager.argument("id", StringArgumentType.string())
                        .suggests(ModCommands::suggestSessionIds)
                        .executes(guard("match.pause", ModCommands::forcePauseSession))));

        // resume <id>：管理员恢复被暂停的对局（含强制暂停/暂停投票/断线暂停）
        match.then(CommandManager.literal("resume")
                .requires(source -> source.hasPermissionLevel(2))
                .then(CommandManager.argument("id", StringArgumentType.string())
                        .suggests(ModCommands::suggestSessionIds)
                        .executes(guard("match.resume", ModCommands::forceResumeSession))));

        cssf.then(match);
    }

    // ==================== /cssf vote ====================

    private static void registerVote(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        var vote = CommandManager.literal("vote")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.vote")));

        vote.then(CommandManager.literal("kickyes")
                .executes(guard("vote.kickyes", ctx -> {
                    ServerPlayerEntity player = requirePlayer(ctx);
                    if (player == null) return 0;
                    VoteManager.getInstance().handleVote(player, true);
                    return 1;
                })));

        vote.then(CommandManager.literal("kickno")
                .executes(guard("vote.kickno", ctx -> {
                    ServerPlayerEntity player = requirePlayer(ctx);
                    if (player == null) return 0;
                    VoteManager.getInstance().handleVote(player, false);
                    return 1;
                })));

        vote.then(CommandManager.literal("kick")
                .then(CommandManager.argument("player", EntityArgumentType.player())
                        .executes(guard("vote.kick", ctx -> {
                            ServerPlayerEntity player = requirePlayer(ctx);
                            if (player == null) return 0;
                            ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
                            if (target == player) {
                                player.sendMessage(LangUtil.tr("cssf.cmd.vote.kick_self"), false);
                                return 0;
                            }
                            VoteManager.getInstance().startKickVote(player, target);
                            return 1;
                        }))));

        vote.then(CommandManager.literal("pause")
                .executes(guard("vote.pause", ctx -> {
                    ServerPlayerEntity player = requirePlayer(ctx);
                    if (player == null) return 0;
                    VoteManager.getInstance().startPauseVote(player);
                    return 1;
                })));

        vote.then(CommandManager.literal("pauseyes")
                .executes(guard("vote.pauseyes", ctx -> {
                    ServerPlayerEntity player = requirePlayer(ctx);
                    if (player == null) return 0;
                    VoteManager.getInstance().handlePauseVoteInput(player, true);
                    return 1;
                })));

        vote.then(CommandManager.literal("pauseno")
                .executes(guard("vote.pauseno", ctx -> {
                    ServerPlayerEntity player = requirePlayer(ctx);
                    if (player == null) return 0;
                    VoteManager.getInstance().handlePauseVoteInput(player, false);
                    return 1;
                })));

        cssf.then(vote);
    }

    // ==================== /cssf config | reload ====================

    private static void registerConfigAndReload(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        cssf.then(CommandManager.literal("config")
                .requires(source -> source.hasPermissionLevel(2))
                .executes(guard("config", ctx -> {
                    ServerPlayerEntity player = requirePlayer(ctx);
                    if (player == null) return 0;
                    ServerPlayNetworking.send(player, new OpenConfigScreenPayload());
                    // "正在打开配置界面..."提示改由客户端收到 OpenConfigScreenPayload 后以 Toast 弹出
                    return 1;
                })));

        cssf.then(CommandManager.literal("reload")
                .requires(source -> source.hasPermissionLevel(2))
                .executes(guard("reload", ctx -> {
                    ConfigManager.getInstance().reload();
                    ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.reload_done"));
                    return 1;
                })));
    }

    // ==================== /cssf data（OP≥2） ====================

    private static void registerData(LiteralArgumentBuilder<ServerCommandSource> cssf) {
        var data = CommandManager.literal("data")
                .requires(source -> source.hasPermissionLevel(2))
                .executes(usage(LangUtil.trs("cssf.cmd.usage.data")));

        // ----- create：强行创建指定对象的数据文件（已存在则提示） -----
        // create player <玩家名|UUID>
        // create clan "<战队名>" [缩写] [队长]（缩写/队长可省略；含空格战队名必须加引号）
        data.then(CommandManager.literal("create")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.data_create")))
                .then(CommandManager.literal("player")
                        .then(CommandManager.argument("player", StringArgumentType.string())
                                .suggests(ModCommands::suggestProfileNames)
                                .executes(guard("data.create.player", ctx -> dataCreatePlayer(ctx, false)))))
                .then(CommandManager.literal("clan")
                        .then(CommandManager.argument("clan", StringArgumentType.string())
                                .suggests(ModCommands::suggestClanNames)
                                .executes(guard("data.create.clan", ctx -> dataCreateClan(ctx, false)))
                                .then(CommandManager.argument("abbr", StringArgumentType.word())
                                        .executes(guard("data.create.clan", ctx -> dataCreateClan(ctx, false)))
                                        .then(CommandManager.argument("leader", StringArgumentType.string())
                                                .suggests(ModCommands::suggestProfileNames)
                                                .executes(guard("data.create.clan", ctx -> dataCreateClan(ctx, false))))))));

        // ----- cover：强行覆盖指定对象的数据文件（不存在则强行创建） -----
        data.then(CommandManager.literal("cover")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.data_cover")))
                .then(CommandManager.literal("player")
                        .then(CommandManager.argument("player", StringArgumentType.string())
                                .suggests(ModCommands::suggestProfileNames)
                                .executes(guard("data.cover.player", ctx -> dataCreatePlayer(ctx, true)))))
                .then(CommandManager.literal("clan")
                        .then(CommandManager.argument("clan", StringArgumentType.string())
                                .suggests(ModCommands::suggestClanNames)
                                .executes(guard("data.cover.clan", ctx -> dataCreateClan(ctx, true)))
                                .then(CommandManager.argument("abbr", StringArgumentType.word())
                                        .executes(guard("data.cover.clan", ctx -> dataCreateClan(ctx, true)))
                                        .then(CommandManager.argument("leader", StringArgumentType.string())
                                                .suggests(ModCommands::suggestProfileNames)
                                                .executes(guard("data.cover.clan", ctx -> dataCreateClan(ctx, true))))))));

        // ----- restore bags（保留原有能力） -----
        data.then(CommandManager.literal("restore")
                .then(CommandManager.literal("bags")
                        .then(CommandManager.argument("player", EntityArgumentType.player())
                                .executes(guard("data.restore.bags", ctx -> {
                                    ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
                                    boolean restored;
                                    try {
                                        restored = InventoryManager.getInstance().restoreInventory(target);
                                    } catch (Exception e) {
                                        // 恢复属于救急操作：失败只回报给执行者，不触发全局保护模式
                                        Cssf.LOGGER.error("[CSSF - Commands] /cssf data restore bags failed for {}", target.getUuid(), e);
                                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.restore_fail", e.getClass().getSimpleName()));
                                        return 0;
                                    }
                                    if (restored) {
                                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.restore_all", target.getName()));
                                    } else {
                                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.restore_none"));
                                    }
                                    return 1;
                                }))
                                .then(CommandManager.argument("slot", IntegerArgumentType.integer(0, 40))
                                        .executes(guard("data.restore.bags.slot", ctx -> {
                                            ServerPlayerEntity target = EntityArgumentType.getPlayer(ctx, "player");
                                            int slot = IntegerArgumentType.getInteger(ctx, "slot");
                                            boolean restored;
                                            try {
                                                restored = InventoryManager.getInstance().restoreSlot(target, slot);
                                            } catch (Exception e) {
                                                // 单格恢复同样按救急命令处理：不触发全局保护模式
                                                Cssf.LOGGER.error("[CSSF - Commands] /cssf data restore bags slot {} failed for {}", slot, target.getUuid(), e);
                                                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.restore_fail", e.getClass().getSimpleName()));
                                                return 0;
                                            }
                                            if (restored) {
                                                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.restore_slot", target.getName(), slot));
                                            } else {
                                                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.restore_slot_none"));
                                            }
                                            return 1;
                                        }))))));

        // ----- get player / get clan / get map|global（单图/全局字段查询）/ get raw_file <配置项>（JSON 文件原文） -----
        data.then(CommandManager.literal("get")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.data_get")))
                .then(CommandManager.literal("player")
                        .then(CommandManager.argument("player", StringArgumentType.string())
                                .suggests(ModCommands::suggestProfileNames)
                                // 省略字段输出档案摘要；指定字段输出单值
                                .executes(guard("data.get.player", ModCommands::dataGetPlayer))
                                .then(CommandManager.argument("field", StringArgumentType.word())
                                        .suggests(ModCommands::suggestPlayerGetFields)
                                        .executes(guard("data.get.player", ModCommands::dataGetPlayer)))))
                // 战队名：string() 由 Brigadier 原生支持引号包裹空格（剥引号、处理转义）；
                // 含空格名字必须加引号（无引号输入读到空格即停，后续词解析失败）；
                // 引号内名字首尾不得有空白（" Team Kun" 不合法，执行器拒绝并提示正确写法）
                .then(CommandManager.literal("clan")
                        .then(CommandManager.argument("clan", StringArgumentType.string())
                                .suggests(ModCommands::suggestClanNames)
                                // 省略字段输出战队摘要；指定字段输出单值
                                .executes(guard("data.get.clan", ModCommands::dataGetClan))
                                .then(CommandManager.argument("field", StringArgumentType.word())
                                        .suggests(ModCommands::suggestClanGetFields)
                                        .executes(guard("data.get.clan", ModCommands::dataGetClan)))))
                // 单张地图查询：省略字段输出全字段摘要；指定字段输出单值
                .then(CommandManager.literal("map")
                        .then(CommandManager.argument("mapId", StringArgumentType.string())
                                .suggests(ModCommands::suggestAnyMapIds)
                                .executes(guard("data.get.map", ModCommands::dataGetMap))
                                .then(CommandManager.argument("field", StringArgumentType.word())
                                        .suggests(ModCommands::suggestMapFields)
                                        .executes(guard("data.get.map", ModCommands::dataGetMap)))))
                // 全局配置单字段查询（无字段的 global.json 原文查看已迁移至 raw_file global）
                .then(CommandManager.literal("global")
                        .executes(guard("data.get.global", ctx -> {
                            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_global_migrated"));
                            return 0;
                        }))
                        .then(CommandManager.argument("field", StringArgumentType.word())
                                .suggests(ModCommands::suggestGlobalFields)
                                .executes(guard("data.get.global", ModCommands::dataGetGlobal))))
                // JSON 配置文件原文查看（原 get maps|clans|global 的文件原文输出统一迁移至此）
                .then(CommandManager.literal("raw_file")
                        .executes(usage(LangUtil.trs("cssf.cmd.usage.data_raw_file")))
                        .then(CommandManager.literal("maps")
                                .executes(guard("data.get.raw_file.maps", ctx -> dataGetConfigItem(ctx, "maps"))))
                        .then(CommandManager.literal("global")
                                .executes(guard("data.get.raw_file.global", ctx -> dataGetConfigItem(ctx, "global"))))
                        .then(CommandManager.literal("clans")
                                .executes(guard("data.get.raw_file.clans", ctx -> dataGetConfigItem(ctx, "clans"))))));

        // ----- edit player / edit clan / edit map / edit global -----
        data.then(CommandManager.literal("edit")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.data_edit")))
                .then(CommandManager.literal("player")
                        .then(CommandManager.argument("player", StringArgumentType.string())
                                .suggests(ModCommands::suggestProfileNames)
                                .then(CommandManager.argument("field", StringArgumentType.word())
                                        .suggests(ModCommands::suggestPlayerFields)
                                        .then(CommandManager.argument("value", IntegerArgumentType.integer(0))
                                                .executes(guard("data.edit.player", ModCommands::dataEditPlayer))))
                                // 头像编辑分支：/cssf data edit player <玩家> avatar <qq|bili|clear> [账号ID]
                                //（Brigadier 字面量优先于同名字段参数，"avatar" 会进入本分支而非 field）
                                .then(CommandManager.literal("avatar")
                                        .then(CommandManager.argument("type", StringArgumentType.word())
                                                .suggests(ModCommands::suggestAvatarTypes)
                                                .executes(guard("data.edit.player.avatar", ModCommands::dataEditPlayerAvatar))
                                                .then(CommandManager.argument("id", StringArgumentType.string())
                                                        .executes(guard("data.edit.player.avatar", ModCommands::dataEditPlayerAvatar)))))
                                // 改名分支：/cssf data edit player <玩家> name <新名字>
                                .then(CommandManager.literal("name")
                                        .then(CommandManager.argument("newName", StringArgumentType.greedyString())
                                                .executes(guard("data.edit.player.name", ModCommands::dataEditPlayerName))))
                                // MVP 音乐分支：/cssf data edit player <玩家> mvpmusic <音乐名|clear>
                                .then(CommandManager.literal("mvpmusic")
                                        .then(CommandManager.argument("musicName", StringArgumentType.greedyString())
                                                .suggests(ModCommands::suggestMvpMusicNames)
                                                .executes(guard("data.edit.player.mvpmusic", ModCommands::dataEditPlayerMvpMusic))))))
                // 战队名：string() 原生引号支持；字段 word、值 greedy 均为独立参数
                .then(CommandManager.literal("clan")
                        .then(CommandManager.argument("clan", StringArgumentType.string())
                                .suggests(ModCommands::suggestClanNames)
                                .then(CommandManager.argument("field", StringArgumentType.word())
                                        .suggests(ModCommands::suggestClanFields)
                                        .then(CommandManager.argument("value", StringArgumentType.greedyString())
                                                .suggests(ModCommands::suggestClanValue)
                                                .executes(guard("data.edit.clan", ModCommands::dataEditClan))))))
                // 地图配置命令侧编辑：全部字段走 <字段> <值(greedy)>，列表用 add/remove/clear 子操作
                .then(CommandManager.literal("map")
                        .then(CommandManager.argument("mapId", StringArgumentType.string())
                                .suggests(ModCommands::suggestAnyMapIds)
                                .then(CommandManager.argument("field", StringArgumentType.word())
                                        .suggests(ModCommands::suggestMapFields)
                                        .then(CommandManager.argument("value", StringArgumentType.greedyString())
                                                .executes(guard("data.edit.map", ModCommands::dataEditMap))))))
                // 全局配置命令侧编辑：quicktimeout / gear set|remove|clear
                .then(CommandManager.literal("global")
                        .then(CommandManager.argument("field", StringArgumentType.word())
                                .suggests(ModCommands::suggestGlobalFields)
                                .then(CommandManager.argument("value", StringArgumentType.greedyString())
                                        .executes(guard("data.edit.global", ModCommands::dataEditGlobal))))));

        // ----- delete player / delete clan / delete map（管理员删除数据） -----
        data.then(CommandManager.literal("delete")
                .executes(usage(LangUtil.trs("cssf.cmd.usage.data_delete")))
                .then(CommandManager.literal("player")
                        .then(CommandManager.argument("player", StringArgumentType.string())
                                .suggests(ModCommands::suggestProfileNames)
                                // 省略数据类型默认 all（战绩档案 + 背包快照）
                                .executes(guard("data.delete.player", ModCommands::dataDeletePlayer))
                                .then(CommandManager.argument("target", StringArgumentType.word())
                                        .suggests(ModCommands::suggestDeleteTargets)
                                        .executes(guard("data.delete.player", ModCommands::dataDeletePlayer)))))
                // 战队名：string() 原生引号支持（含空格名字必须加引号）
                .then(CommandManager.literal("clan")
                        .then(CommandManager.argument("clan", StringArgumentType.string())
                                .suggests(ModCommands::suggestClanNames)
                                .executes(guard("data.delete.clan", ModCommands::dataDeleteClan))))
                // 删除地图：正在对局中使用的地图拒绝删除（防对局僵死）
                .then(CommandManager.literal("map")
                        .then(CommandManager.argument("mapId", StringArgumentType.string())
                                .suggests(ModCommands::suggestAnyMapIds)
                                .executes(guard("data.delete.map", ModCommands::dataDeleteMap)))));

        cssf.then(data);
    }

    /** data get player：查看玩家档案（支持离线玩家与 UUID；可选字段输出单值） */
    private static int dataGetPlayer(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "player");
        String field = optionalField(ctx);
        PlayerProfile profile = PlayerDataManager.getInstance().findProfile(input);
        if (profile == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.profile_not_found", input));
            return 0;
        }
        if (field != null) {
            String value = switch (field) {
                case "kills" -> String.valueOf(profile.getTotalKills());
                case "deaths" -> String.valueOf(profile.getTotalDeaths());
                case "matches" -> String.valueOf(profile.getTotalMatches());
                case "wins" -> String.valueOf(profile.getTotalWins());
                case "penaltydeaths" -> String.valueOf(profile.getPenaltyDeaths());
                case "kd" -> profile.getKDString();
                case "name" -> profile.getPlayerName();
                case "uuid" -> profile.getPlayerUuid().toString();
                case "avatar" -> profile.getAvatarType().isEmpty()
                        ? LangUtil.trs("cssf.cmd.data.avatar_unbound") : profile.getAvatarType() + " " + profile.getAvatarId();
                case "mvpmusic" -> profile.getMvpMusicName().isEmpty()
                        ? LangUtil.trs("cssf.cmd.data.mvpmusic_none") : profile.getMvpMusicName();
                // bags 不属于档案字段：读 InventoryManager 的已保存快照概要
                case "bags" -> bagSummary(profile.getPlayerUuid());
                default -> null;
            };
            if (value == null) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_player_unknown_field", field));
                return 0;
            }
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_player_field", field, value));
            return 1;
        }
        int matches = profile.getTotalMatches();
        double winRate = matches > 0 ? profile.getTotalWins() * 100.0 / matches : 0;
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.data.profile_summary",
                        profile.getPlayerName(), profile.getPlayerUuid(),
                        profile.getTotalKills(), profile.getTotalDeaths(), profile.getKDString(),
                        matches, profile.getTotalWins(),
                        String.format(LangUtil.trs("cssf.cmd.data.profile_winrate_fmt"), winRate),
                        profile.getPenaltyDeaths(),
                        profile.getAvatarType().isEmpty() ? LangUtil.trs("cssf.cmd.data.avatar_unbound")
                                : profile.getAvatarType() + " " + profile.getAvatarId(),
                        profile.getMvpMusicName().isEmpty() ? LangUtil.trs("cssf.cmd.data.mvpmusic_none")
                                : profile.getMvpMusicName())));
        return 1;
    }

    /** data get clan：查看战队信息（成员/上限/徽标/创建时间；可选字段输出单值）。
     *  战队名含空格必须加引号（string() 参数由 Brigadier 原生读引号、剥引号、处理转义）；
     *  名字与字段是独立参数，无切分歧义。 */
    private static int dataGetClan(CommandContext<ServerCommandSource> ctx) {
        String name = StringArgumentType.getString(ctx, "clan");
        String field = optionalField(ctx);
        String nameErr = checkClanNameFormat(name);
        if (nameErr != null) {
            ctx.getSource().sendMessage(Text.literal(nameErr));
            return 0;
        }
        Clan clan = ClanManager.getInstance().getClan(name);
        if (clan == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.clan_not_found", name));
            return 0;
        }
        String leaderName = "?";
        for (Clan.Member m : clan.getMembers()) {
            if (m.getUuid().equals(clan.getLeader())) {
                leaderName = m.getName();
                break;
            }
        }
        if (field != null) {
            String value = switch (field) {
                case "name" -> clan.getName();
                case "abbr" -> clan.getAbbreviation();
                case "limit" -> String.valueOf(clan.getMemberLimit());
                case "leader" -> leaderName;
                case "members" -> memberListPreview(clan);
                case "createdat" -> CREATED_AT_FORMAT.format(Instant.ofEpochMilli(clan.getCreatedAt()));
                case "badge" -> badgeValueOrHint(clan);
                default -> null;
            };
            if (value == null) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_clan_unknown_field", field));
                return 0;
            }
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_clan_field", field, value));
            return 1;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(LangUtil.trs("cssf.cmd.data.clan_info_header",
                clan.getName(), clan.getAbbreviation(), leaderName, clan.getMembers().size(),
                clan.getMemberLimit() > 0 ? LangUtil.trs("cssf.cmd.data.clan_limit_suffix", clan.getMemberLimit())
                        : LangUtil.trs("cssf.cmd.data.clan_no_limit")));
        // 成员列表最多展示 20 名，防止超大战队刷屏
        int shown = Math.min(clan.getMembers().size(), 20);
        for (int i = 0; i < shown; i++) {
            Clan.Member m = clan.getMembers().get(i);
            sb.append("§7- ").append(m.getUuid().equals(clan.getLeader()) ? LangUtil.trs("cssf.cmd.data.clan_leader_tag") : "")
                    .append("§f").append(m.getName()).append('\n');
        }
        if (clan.getMembers().size() > shown) {
            sb.append(LangUtil.trs("cssf.cmd.data.clan_more_members", clan.getMembers().size()));
        }
        String badge = clan.getBadgeBase64();
        sb.append(LangUtil.trs("cssf.cmd.data.clan_badge_label")).append(badge.isEmpty() ? LangUtil.trs("cssf.cmd.data.clan_badge_none")
                : ClanManager.isBadgeUrl(badge) ? "§bURL §f" + badge
                : LangUtil.trs("cssf.cmd.data.badge_base64_chars", badge.length())).append('\n');
        sb.append(LangUtil.trs("cssf.cmd.data.clan_created_label")).append(CREATED_AT_FORMAT.format(Instant.ofEpochMilli(clan.getCreatedAt())));
        ctx.getSource().sendMessage(Text.literal(sb.toString()));
        return 1;
    }

    /**
     * 读取可选的 "field" 参数；未提供（上层无该参数节点）时返回 null。
     * 【被谁使用】dataGetPlayer / dataGetClan（get 单字段查询）。
     */
    private static String optionalField(CommandContext<ServerCommandSource> ctx) {
        try {
            String field = StringArgumentType.getString(ctx, "field");
            return field.isEmpty() ? null : field.toLowerCase();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 成员名列表预览（最多 20 名，超出截断），供 get clan members 字段输出 */
    private static String memberListPreview(Clan clan) {
        int shown = Math.min(clan.getMembers().size(), 20);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            sb.append(clan.getMembers().get(i).getName());
        }
        if (clan.getMembers().size() > shown) {
            sb.append(LangUtil.trs("cssf.cmd.data.member_preview_more", clan.getMembers().size()));
        }
        return sb.length() == 0 ? LangUtil.trs("cssf.cmd.data.member_preview_empty") : sb.toString();
    }

    /** 徽标字段输出：URL 全文；base64 超过聊天输出上限时给出长度与文件位置提示 */
    private static String badgeValueOrHint(Clan clan) {
        String badge = clan.getBadgeBase64();
        if (badge.isEmpty()) return LangUtil.trs("cssf.cmd.data.badge_value_none");
        if (ClanManager.isBadgeUrl(badge)) return badge;
        if (badge.length() <= CHAT_JSON_MAX_CHARS) return badge;
        return LangUtil.trs("cssf.cmd.data.badge_value_too_long", badge.length());
    }

    /** data edit player：修改档案战绩字段（支持离线玩家，改后写盘并同步在线客户端） */
    private static int dataEditPlayer(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "player");
        String field = StringArgumentType.getString(ctx, "field").toLowerCase();
        int value = IntegerArgumentType.getInteger(ctx, "value");
        PlayerDataManager dataManager = PlayerDataManager.getInstance();
        PlayerProfile profile = dataManager.findProfile(input);
        if (profile == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.profile_not_found", input));
            return 0;
        }
        switch (field) {
            case "kills" -> profile.setTotalKills(value);
            case "deaths" -> profile.setTotalDeaths(value);
            case "matches" -> profile.setTotalMatches(value);
            case "wins" -> profile.setTotalWins(value);
            case "penaltydeaths" -> profile.setPenaltyDeaths(value);
            default -> {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.edit_player_unknown_field", field));
                return 0;
            }
        }
        dataManager.persistAndSync(profile.getPlayerUuid());
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.edit_player_ok",
                profile.getPlayerName(), field, value));
        return 1;
    }

    /**
     * data edit player ... avatar：管理员设置/清除玩家头像绑定（支持离线玩家，改后写盘并同步在线客户端）。
     * 用法：avatar qq <QQ号> / avatar bili <UID> / avatar clear（清除）；
     * 校验复用 PlayerDataManager.setAvatarBinding（平台限 qq/bili、账号 ID 纯数字），
     * 与客户端个性化页提交同一规则；成功后经 NetworkHandler.syncAvatarBinding 同步三处展示点。
     * 【被谁使用】registerData 的 edit player avatar 分支（type 节点带/不带 id 两个 execute 路径）。
     */
    private static int dataEditPlayerAvatar(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "player");
        String type = StringArgumentType.getString(ctx, "type").trim().toLowerCase();
        // avatar clear 在 type 节点即执行（无 id 参数）；qq/bili 绑定路径才读取 id
        String id = "";
        try {
            id = StringArgumentType.getString(ctx, "id").trim();
        } catch (IllegalArgumentException ignored) {
            // clear 路径没有 id 参数
        }
        PlayerProfile profile = PlayerDataManager.getInstance().findProfile(input);
        if (profile == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.profile_not_found", input));
            return 0;
        }
        // clear = 清除头像绑定（服务端存空串）；qq/bili 缺账号 ID 时给出用法提示
        if (type.equals("clear")) {
            type = "";
            id = "";
        } else if (id.isEmpty()) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.avatar_usage"));
            return 0;
        }
        String err = PlayerDataManager.getInstance().setAvatarBinding(profile.getPlayerUuid(), type, id);
        if (err != null) {
            ctx.getSource().sendMessage(Text.literal(err));
            return 0;
        }
        // 在线玩家同步三处展示点（档案/战队成员列表/队列页）；离线仅落盘，进服自动读取
        NetworkHandler.syncAvatarBinding(profile.getPlayerUuid());
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.avatar_ok",
                profile.getPlayerName(),
                type.isEmpty() ? LangUtil.trs("cssf.cmd.data.avatar_cleared")
                        : type + " " + id + LangUtil.trs("cssf.cmd.data.sync_suffix")));
        return 1;
    }

    /**
     * data edit player ... mvpmusic：管理员设置/清除玩家 MVP 音乐选择（支持离线玩家，改后写盘并同步在线客户端）。
     * 用法：mvpmusic <音乐名> / mvpmusic clear；音乐名即 index_file.json 的 music_name。
     * 【被谁使用】registerData 的 edit player mvpmusic 分支。
     */
    private static int dataEditPlayerMvpMusic(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "player");
        String raw = StringArgumentType.getString(ctx, "musicName").trim();
        String name = "clear".equalsIgnoreCase(raw) ? "" : raw;
        PlayerProfile profile = PlayerDataManager.getInstance().findProfile(input);
        if (profile == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.profile_not_found", input));
            return 0;
        }
        String err = PlayerDataManager.getInstance().setMvpMusic(profile.getPlayerUuid(), name);
        if (err != null) {
            ctx.getSource().sendMessage(Text.literal(err));
            return 0;
        }
        // setMvpMusic 已落盘；在线玩家再同步一次档案（个性化页回显）
        PlayerDataManager.getInstance().persistAndSync(profile.getPlayerUuid());
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.mvpmusic_ok",
                profile.getPlayerName(),
                name.isEmpty() ? LangUtil.trs("cssf.cmd.data.avatar_cleared")
                        : name + LangUtil.trs("cssf.cmd.data.sync_suffix")));
        return 1;
    }

    /** data edit clan：修改战队字段（name/abbr/limit/leader），校验与索引重建复用 ClanManager。
     *  战队名含空格必须加引号（string() 参数由 Brigadier 原生处理）；字段/值为独立参数。 */
    private static int dataEditClan(CommandContext<ServerCommandSource> ctx) {
        String name = StringArgumentType.getString(ctx, "clan");
        String field = StringArgumentType.getString(ctx, "field").toLowerCase();
        String value = StringArgumentType.getString(ctx, "value").trim();
        String nameErr = checkClanNameFormat(name);
        if (nameErr != null) {
            ctx.getSource().sendMessage(Text.literal(nameErr));
            return 0;
        }
        ClanManager clans = ClanManager.getInstance();
        Clan clan = clans.getClan(name);
        if (clan == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.clan_not_found", name));
            return 0;
        }
        String err = switch (field) {
            case "name" -> clans.adminRename(clan, value);
            case "abbr" -> clans.adminSetAbbr(clan, value);
            case "limit" -> {
                Integer limit = parseIntOrNull(value);
                yield limit == null ? LangUtil.trs("cssf.cmd.data.clan_limit_not_number") : clans.adminSetMemberLimit(clan, limit);
            }
            case "leader" -> clans.adminSetLeader(clan, value);
            case "badge" -> clans.adminSetBadge(clan, value);
            default -> LangUtil.trs("cssf.cmd.data.edit_clan_unknown_field", field);
        };
        if (err != null) {
            ctx.getSource().sendMessage(Text.literal(err));
            return 0;
        }
        // badge 的值可能是超长 base64，成功提示只给摘要防刷屏
        String shownValue = field.equals("badge")
                ? (value.isEmpty() || value.equalsIgnoreCase("clear") ? LangUtil.trs("cssf.cmd.data.badge_cleared")
                        : ClanManager.isBadgeUrl(value) ? value
                        : LangUtil.trs("cssf.cmd.data.badge_base64_chars", value.length()))
                : value;
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.edit_clan_ok",
                clan.getName(), field, shownValue));
        return 1;
    }

    /**
     * data edit player ... name：管理员修改玩家档案的显示名（支持离线玩家，改后写盘并同步在线客户端）。
     * 仅影响档案展示名（履历/查询），不改玩家本体 UUID。
     * 【被谁使用】registerData 的 edit player name 分支。
     */
    private static int dataEditPlayerName(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "player");
        String newName = StringArgumentType.getString(ctx, "newName").trim();
        PlayerProfile profile = PlayerDataManager.getInstance().findProfile(input);
        if (profile == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.profile_not_found", input));
            return 0;
        }
        if (newName.isEmpty() || newName.length() > 64) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.name_invalid"));
            return 0;
        }
        String oldName = profile.getPlayerName();
        profile.setPlayerName(newName);
        PlayerDataManager.getInstance().persistAndSync(profile.getPlayerUuid());
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.name_ok", oldName, newName));
        return 1;
    }

    /**
     * data get player bags 的快照概要：内存快照状态 + 磁盘文件核对（bags/<uuid>.json 是否
     * 存在/大小/写入时间）——验证"内存+磁盘"双份保存（磁盘文件在对局期间存在、恢复后清理，
     * 休闲模式不动背包故两者皆无属正常）。
     */
    private static String bagSummary(UUID uuid) {
        // 【作用】磁盘核对：bag 文件存在性/大小/最后写入时间
        java.nio.file.Path diskFile = InventoryManager.getInstance().getBagFile(uuid);
        String diskState;
        try {
            if (!Files.exists(diskFile)) {
                diskState = LangUtil.trs("cssf.cmd.data.bag_disk_missing");
            } else {
                diskState = LangUtil.trs("cssf.cmd.data.bag_disk_written", Files.size(diskFile),
                        CREATED_AT_FORMAT.format(java.time.Instant.ofEpochMilli(
                                Files.getLastModifiedTime(diskFile).toMillis())));
            }
        } catch (IOException e) {
            diskState = LangUtil.trs("cssf.cmd.data.bag_disk_error", e.getMessage());
        }

        InventorySnapshot snap = InventoryManager.getInstance().getSnapshot(uuid);
        if (snap == null) {
            return LangUtil.trs("cssf.cmd.data.bag_mem_none", diskState);
        }
        int count = 0;
        // 统计主背包 + 盔甲 + 副手中的非空物品
        for (ItemStack st : snap.getMainInventory()) if (st != null && !st.isEmpty()) count++;
        for (ItemStack st : snap.getArmor()) if (st != null && !st.isEmpty()) count++;
        if (!snap.getOffhand().isEmpty()) count++;
        return LangUtil.trs("cssf.cmd.data.bag_mem_has",
                CREATED_AT_FORMAT.format(Instant.ofEpochMilli(snap.getSavedAt())), count, diskState);
    }

    // ==================== data get/edit/delete map（地图配置命令侧管理） ====================

    /**
     * data get map：查看单张地图配置（省略字段输出全字段摘要，指定字段输出单值）。
     * 【被谁使用】registerData 的 get map 分支。
     */
    private static int dataGetMap(CommandContext<ServerCommandSource> ctx) {
        String mapId = StringArgumentType.getString(ctx, "mapId");
        String field = optionalField(ctx);
        MapConfig map = ConfigManager.getInstance().getMap(mapId);
        if (map == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.map_not_found", mapId));
            return 0;
        }
        if (field != null) {
            String f = normalizeMapField(field);
            String value = mapFieldSingleValue(map, f);
            if (value == null) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.map_unknown_field",
                        field, String.join(" ", MAP_FIELDS)));
                return 0;
            }
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_map_field", f, value));
            return 1;
        }
        // 【作用】爆破图的队伍按 T/CT 方称呼（死亡竞赛图按红/蓝队）；red/blue 字段语义在爆破图对应 T/CT 侧
        boolean bomb = map.isBombMap();
        String minLabel = bomb ? LangUtil.trs("cssf.cmd.data.map_label_min_bomb") : LangUtil.trs("cssf.cmd.data.map_label_min_dm");
        String maxLabel = bomb ? LangUtil.trs("cssf.cmd.data.map_label_max_bomb") : LangUtil.trs("cssf.cmd.data.map_label_max_dm");
        String redBoundaryLabel = bomb ? LangUtil.trs("cssf.cmd.data.map_label_redboundary_bomb") : LangUtil.trs("cssf.cmd.data.map_label_redboundary_dm");
        String blueBoundaryLabel = bomb ? LangUtil.trs("cssf.cmd.data.map_label_blueboundary_bomb") : LangUtil.trs("cssf.cmd.data.map_label_blueboundary_dm");
        String redSpawnLabel = bomb ? LangUtil.trs("cssf.cmd.data.map_label_redspawn_bomb") : LangUtil.trs("cssf.cmd.data.map_label_redspawn_dm");
        String blueSpawnLabel = bomb ? LangUtil.trs("cssf.cmd.data.map_label_bluespawn_bomb") : LangUtil.trs("cssf.cmd.data.map_label_bluespawn_dm");
        // 全字段摘要
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.data.map_summary",
                        map.getId(), map.getDisplayName(), map.isEnabled(), map.getWinCondition().name(),
                        map.getTargetKills(), map.getMaxDuration(), map.getTieRule().name(),
                        minLabel, map.getMinRedPlayers(), map.getMinBluePlayers(), maxLabel,
                        map.getMaxRedPlayers() == 0 ? LangUtil.trs("cssf.cmd.data.map_no_limit") : map.getMaxRedPlayers(),
                        map.getMaxBluePlayers() == 0 ? LangUtil.trs("cssf.cmd.data.map_no_limit") : map.getMaxBluePlayers(),
                        map.getReinforcementMode(),
                        map.isReinforceable() ? LangUtil.trs("cssf.cmd.data.map_reinforce_on")
                                : LangUtil.trs("cssf.cmd.data.map_reinforce_off"),
                        map.getPrepareTime(), map.getCooldownSeconds(), map.getKickCooldownSeconds(),
                        map.getBoundaryWarningTime(), map.getBoundaryPenaltyKills(), map.getDimension(),
                        boundaryText(map.getBoundary()), redBoundaryLabel, boundaryText(map.getRedBoundary()),
                        blueBoundaryLabel, boundaryText(map.getBlueBoundary()), redSpawnLabel,
                        spawnListText(map.getRedSpawns()), blueSpawnLabel, spawnListText(map.getBlueSpawns()),
                        shopListText(map.getShopItems()), shopColumnsText(map), map.getGameType(),
                        bomb ? LangUtil.trs("cssf.cmd.data.map_bombsites_suffix", mapFieldSingleValue(map, "bombsites")) : "",
                        map.getBackgroundBase64().isEmpty() ? LangUtil.trs("cssf.cmd.data.value_none")
                                : LangUtil.trs("cssf.cmd.data.badge_base64_chars", map.getBackgroundBase64().length()))));
        return 1;
    }

    /**
     * data edit map：命令侧修改地图配置的任意字段（改后写盘并广播全服）。
     * 标量/枚举/布尔直接赋值；边界 6 整数或 clear；出生点/商店用 add/remove/clear 子操作。
     * 【被谁使用】registerData 的 edit map 分支。
     */
    private static int dataEditMap(CommandContext<ServerCommandSource> ctx) {
        String mapId = StringArgumentType.getString(ctx, "mapId");
        String field = normalizeMapField(StringArgumentType.getString(ctx, "field").toLowerCase());
        String value = StringArgumentType.getString(ctx, "value").trim();
        MapConfig map = ConfigManager.getInstance().getMap(mapId);
        if (map == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.map_not_found", mapId));
            return 0;
        }
        String err = applyMapFieldEdit(map, field, value);
        if (err != null) {
            ctx.getSource().sendMessage(Text.literal(err));
            return 0;
        }
        // updateMap 内部校验出生点非空、按 id 替换、写盘并递增配置版本
        ConfigManager.getInstance().updateMap(map);
        // 广播全服：在线客户端立即拿到新配置（无需重连）
        NetworkHandler.broadcastConfigUpdate();
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.edit_map_ok",
                map.getId(), field, mapFieldSingleValue(map, field)));
        return 1;
    }

    /**
     * data delete map：删除地图配置（正在对局中使用的地图拒绝删除，防对局僵死；删后写盘并广播全服）。
     * 【被谁使用】registerData 的 delete map 分支。
     */
    private static int dataDeleteMap(CommandContext<ServerCommandSource> ctx) {
        String mapId = StringArgumentType.getString(ctx, "mapId");
        ConfigManager configManager = ConfigManager.getInstance();
        MapConfig map = configManager.getMap(mapId);
        if (map == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.map_not_found", mapId));
            return 0;
        }
        // 与配置界面保存同一保护：非 ENDED 对局占用的地图禁止删除
        boolean inUse = MatchManager.getInstance().getAllActiveSessions().stream()
                .anyMatch(s -> s.getMapName().equals(map.getId())
                        && s.getPhase() != MatchSession.GamePhase.ENDED);
        if (inUse) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.map_delete_in_use", map.getId()));
            return 0;
        }
        configManager.removeMap(map.getId());
        NetworkHandler.broadcastConfigUpdate();
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.map_deleted", map.getId()));
        return 1;
    }

    // ==================== data get/edit global（全局配置命令侧管理） ====================

    /**
     * data get global <字段>：查看全局配置单字段（quicktimeout / gear）。
     * 不带字段时由 registerData 提示迁移（global.json 原文查看已移至 /cssf data get raw_file global）。
     * 【被谁使用】registerData 的 get global <字段> 分支。
     */
    private static int dataGetGlobal(CommandContext<ServerCommandSource> ctx) {
        String field = normalizeGlobalField(optionalField(ctx));
        GlobalConfig global = ConfigManager.getInstance().getGlobalConfig();
        String value = switch (field) {
            case "quicktimeout" -> global.getQuickTimeout() + LangUtil.trs("cssf.cmd.data.seconds_suffix");
            case "gear" -> gearListText(global);
            case "mvpmusicurl" -> global.getMvpMusicUrl().isEmpty() ? LangUtil.trs("cssf.cmd.data.mvpurl_none") : global.getMvpMusicUrl();
            case "economy" -> economyListText(global.getBombEconomy());
            default -> null;
        };
        if (value == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.global_unknown_field", field));
            return 0;
        }
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.get_global_field", field, value));
        return 1;
    }

    /**
     * data edit global：命令侧修改全局配置（quicktimeout 直接赋值；gear 用 set/remove/clear 子操作；
     * 改后写盘并广播全服）。
     * 【被谁使用】registerData 的 edit global 分支。
     */
    private static int dataEditGlobal(CommandContext<ServerCommandSource> ctx) {
        String field = normalizeGlobalField(StringArgumentType.getString(ctx, "field").toLowerCase());
        String value = StringArgumentType.getString(ctx, "value").trim();
        // getGlobalConfig 返回共享实例：命令在服务器主线程修改后立即经 updateGlobalConfig 落盘
        GlobalConfig global = ConfigManager.getInstance().getGlobalConfig();
        String[] t = value.isEmpty() ? new String[0] : value.split("\\s+");
        switch (field) {
            case "quicktimeout" -> {
                Integer v = t.length == 1 ? parseIntOrNull(t[0]) : null;
                if (v == null || v < 1) {
                    ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.quicktimeout_invalid"));
                    return 0;
                }
                global.setQuickTimeout(v);
            }
            case "gear" -> {
                // 【共用】装备槽位编辑逻辑与本图 defaultgear（applyMapFieldEdit）同款，抽 applyGearListEdit
                String err = applyGearListEdit(global.getDefaultGear(), t);
                if (err != null) {
                    ctx.getSource().sendMessage(Text.literal(err));
                    return 0;
                }
            }
            case "economy" -> {
                // 爆破图经济参数：economy <字段> <值>（12 个整数字段 + casual 0~1 小数）
                if (t.length != 2) {
                    ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.economy_usage"));
                    return 0;
                }
                String f2 = t[0].toLowerCase();
                GlobalConfig.BombEconomy eco = global.getBombEconomy();
                if ("casual".equals(f2)) {
                    double v;
                    try {
                        v = Double.parseDouble(t[1]);
                    } catch (NumberFormatException e) {
                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.economy_double"));
                        return 0;
                    }
                    if (v < 0 || v > 1) {
                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.economy_double"));
                        return 0;
                    }
                    eco.setCasualMoneyMultiplier(v);
                } else {
                    Integer v = parseIntOrNull(t[1]);
                    if (v == null || v < 0) {
                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.economy_int", f2));
                        return 0;
                    }
                    switch (f2) {
                        case "start" -> eco.setStartMoney(v);
                        case "max" -> eco.setMaxMoney(v);
                        case "kill" -> eco.setKillReward(v);
                        case "plant" -> eco.setPlantReward(v);
                        case "defuse" -> eco.setDefuseReward(v);
                        case "winelim" -> eco.setWinBonusElimination(v);
                        case "winobj" -> eco.setWinBonusObjective(v);
                        case "losebase" -> eco.setLoseBonusBase(v);
                        case "loseinc" -> eco.setLoseBonusStep(v);
                        case "losetop" -> eco.setLoseBonusMax(v);
                        case "buywindow" -> eco.setBuyWindowSeconds(v);
                        case "defuserprice" -> eco.setDefuserPrice(v);
                        default -> {
                            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.economy_unknown", f2));
                            return 0;
                        }
                    }
                }
                // 【写回】getBombEconomy 在 JSON 缺字段时返回兜底新实例，必须显式 set 回防编辑丢失
                //（与 ConfigScreen 经济页同口径）
                global.setBombEconomy(eco);
            }
            case "mvpmusicurl" -> {
                // 空值 = 清除配置（客户端不播放 MVP 音乐）；非空必须是 http(s) 地址
                if (value.isEmpty()) {
                    global.setMvpMusicUrl("");
                } else {
                    String url = String.join(" ", t);
                    if (!isHttpUrl(url)) {
                        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.mvpurl_invalid"));
                        return 0;
                    }
                    global.setMvpMusicUrl(url);
                }
            }
            default -> {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.global_unknown_field", field));
                return 0;
            }
        }
        ConfigManager.getInstance().updateGlobalConfig(global);
        NetworkHandler.broadcastConfigUpdate();
        String shown = switch (field) {
            case "quicktimeout" -> global.getQuickTimeout() + LangUtil.trs("cssf.cmd.data.seconds_suffix");
            case "mvpmusicurl" -> global.getMvpMusicUrl().isEmpty() ? LangUtil.trs("cssf.cmd.data.mvpurl_none") : global.getMvpMusicUrl();
            case "economy" -> economyListText(global.getBombEconomy());
            default -> gearListText(global);
        };
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.edit_global_ok", field, shown));
        return 1;
    }

    /** http/https 地址粗校验（命令/配置界面共用，只拦明显非法输入） */
    private static boolean isHttpUrl(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    /** 字段名规范化：地图字段的常见别名统一到 MAP_FIELDS 中的规范名 */
    private static String normalizeMapField(String field) {
        return switch (field) {
            case "name" -> "displayname";
            case "backgroundbase64" -> "background";
            case "redspawn" -> "redspawns";
            case "bluespawn" -> "bluespawns";
            case "shop" -> "shopitems";
            default -> field;
        };
    }

    /** 字段名规范化：全局字段别名统一 */
    private static String normalizeGlobalField(String field) {
        if (field == null) return null;
        return switch (field) {
            case "defaultgear" -> "gear";
            case "mvp_music_url", "mvpmusic" -> "mvpmusicurl";
            default -> field;
        };
    }

    /** 边界的展示文本：未配置（全 0）时给出提示 */
    private static String boundaryText(MapConfig.Boundary b) {
        if (b == null || !b.isConfigured()) return LangUtil.trs("cssf.cmd.data.boundary_none");
        return "min(" + b.getMinX() + ", " + b.getMinY() + ", " + b.getMinZ() + ")"
                + " max(" + b.getMaxX() + ", " + b.getMaxY() + ", " + b.getMaxZ() + ")";
    }

    /** 出生点列表展示文本 */
    private static String spawnListText(List<BlockPos> spawns) {
        if (spawns == null || spawns.isEmpty()) return LangUtil.trs("cssf.cmd.data.spawns_empty");
        StringBuilder sb = new StringBuilder(LangUtil.trs("cssf.cmd.data.count_ge", spawns.size()));
        for (int i = 0; i < spawns.size(); i++) {
            BlockPos p = spawns.get(i);
            if (i > 0) sb.append("、");
            sb.append("(").append(p.getX()).append(",").append(p.getY()).append(",").append(p.getZ()).append(")");
        }
        return sb.toString();
    }

    /** 商店商品列表展示文本 */
    private static String shopListText(List<GlobalConfig.ShopItem> items) {
        if (items == null || items.isEmpty()) return LangUtil.trs("cssf.cmd.data.value_empty");
        StringBuilder sb = new StringBuilder(LangUtil.trs("cssf.cmd.data.count_xiang", items.size()));
        for (int i = 0; i < items.size(); i++) {
            GlobalConfig.ShopItem it = items.get(i);
            if (i > 0) sb.append("、");
            sb.append(LangUtil.trs("cssf.cmd.data.shop_item_fmt", it.getItemId(), it.getPrice(),
                    it.getMaxPurchase() == 0 ? LangUtil.trs("cssf.cmd.data.shop_limit_unlimited") : it.getMaxPurchase()));
        }
        return sb.toString();
    }

    /**
     * 商店分类列展示文本（购买页网格布局的列配置）：
     * 死亡竞赛图 = 通用 5 列；爆破图 = T 方与 CT 方两套列分开显示
     * （未独立配置的队伍显示"回退通用列"）。列内商品过多时仅展示前 4 项摘要防聊天刷屏。
     */
    private static String shopColumnsText(MapConfig map) {
        if (map.isBombMap()) {
            boolean fallback = map.getShopColumnsT().isEmpty() && map.getShopColumnsCT().isEmpty();
            return LangUtil.trs("cssf.cmd.data.columns_t_prefix") + (fallback
                    ? LangUtil.trs("cssf.cmd.data.columns_fallback") + columnListText(map.getBombShopColumnsForTeam(true))
                    : columnListText(map.getShopColumnsT()))
                    + LangUtil.trs("cssf.cmd.data.columns_ct_prefix") + (fallback
                    ? LangUtil.trs("cssf.cmd.data.columns_fallback") + columnListText(map.getBombShopColumnsForTeam(false))
                    : columnListText(map.getShopColumnsCT()));
        }
        return columnListText(map.getShopColumns());
    }

    /** 单套分类列的摘要文本（每列列名 + 前 4 项商品/价格）。 */
    private static String columnListText(List<MapConfig.ShopColumn> cols) {
        if (cols.isEmpty()) {
            return LangUtil.trs("cssf.cmd.data.columns_empty");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            MapConfig.ShopColumn col = cols.get(i);
            if (i > 0) sb.append("\n");
            sb.append(LangUtil.trs("cssf.cmd.data.column_header", i + 1, col.getName(), col.getItems().size()));
            List<GlobalConfig.ShopItem> items = col.getItems();
            for (int j = 0; j < Math.min(4, items.size()); j++) {
                if (j > 0) sb.append("、");
                sb.append(items.get(j).getItemId()).append("/$").append(items.get(j).getPrice());
            }
            if (items.size() > 4) sb.append(LangUtil.trs("cssf.cmd.data.column_more", items.size()));
        }
        return sb.toString();
    }

    /** 默认装备列表展示文本（全局默认装备） */
    private static String gearListText(GlobalConfig global) {
        return gearListText(global.getDefaultGear());
    }

    /** 装备槽位列表展示文本（全局 gear 与本图 defaultgear 共用） */
    private static String gearListText(List<GlobalConfig.EquipSlot> gear) {
        if (gear == null || gear.isEmpty()) return LangUtil.trs("cssf.cmd.data.value_empty");
        StringBuilder sb = new StringBuilder(LangUtil.trs("cssf.cmd.data.count_xiang", gear.size()));
        for (int i = 0; i < gear.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append(gear.get(i).getSlot()).append("=").append(gear.get(i).getItemId());
        }
        return sb.toString();
    }

    /**
     * 【作用】装备槽位列表编辑（set/remove/clear）：全局 gear（dataEditGlobal）与本图 defaultgear
     *         （applyMapFieldEdit）共用。set 按规范全称键覆盖同槽旧配置（简写输入自动替换为全称，
     *         槽位之后全部 tokens 合并为物品串）；remove 按槽删除；clear 清空。
     * 参数：gear 目标装备列表（就地修改）；t 子操作 tokens（t[0]=set/remove/clear）
     * 返回值：null = 成功；否则可直接发给玩家的错误消息
     */
    private static String applyGearListEdit(List<GlobalConfig.EquipSlot> gear, String[] t) {
        if (t.length == 0) return LangUtil.trs("cssf.cmd.data.gear_usage", String.join(" ", GEAR_SLOTS));
        switch (t[0].toLowerCase()) {
            case "set" -> {
                if (t.length < 3) return LangUtil.trs("cssf.cmd.data.gear_set_usage");
                String slot = t[1].toLowerCase();
                if (!isValidGearSlot(slot)) {
                    return LangUtil.trs("cssf.cmd.data.gear_bad_slot", t[1], String.join(" ", GEAR_SLOTS));
                }
                String itemId = String.join(" ", Arrays.copyOfRange(t, 2, t.length));
                String slotKey = GearSlots.canonicalKey(slot);
                gear.removeIf(s -> GearSlots.canonicalKey(s.getSlot()).equals(slotKey));
                gear.add(new GlobalConfig.EquipSlot(slotKey, itemId));
            }
            case "remove" -> {
                if (t.length != 2) return LangUtil.trs("cssf.cmd.data.gear_remove_usage");
                String slotKey = GearSlots.canonicalKey(t[1].toLowerCase());
                boolean removed = gear.removeIf(s -> GearSlots.canonicalKey(s.getSlot()).equals(slotKey));
                if (!removed) return LangUtil.trs("cssf.cmd.data.gear_not_configured");
            }
            case "clear" -> gear.clear();
            default -> { return LangUtil.trs("cssf.cmd.data.gear_unknown_sub", t[0]); }
        }
        return null;
    }

    /**
     * 【作用】解析商店商品 tokens（物品ID [价格] [限购]，兼容 "minecraft:cooked_beef 64" 数量后缀
     *         消歧：末 1~2 位纯数字视为价格/限购）并加入列表——shopitems / bombshop 列内商品 /
     *         bombshop 装备列附加商品共用。
     * 参数：items 目标商品列表（就地 add）；tokens 从物品ID 开始的 tokens（不含子操作词）
     * 返回值：null = 成功；否则错误消息
     */
    private static String applyShopItemAdd(List<GlobalConfig.ShopItem> items, String[] tokens) {
        if (tokens.length == 0) return LangUtil.trs("cssf.cmd.data.shopedit_add_usage");
        Integer price = 0;
        Integer maxP = 0;
        int itemEnd = tokens.length;
        if (tokens.length >= 3) {
            Integer p = parseIntOrNull(tokens[tokens.length - 2]);
            Integer m = parseIntOrNull(tokens[tokens.length - 1]);
            if (p != null && m != null) {
                price = p;
                maxP = m;
                itemEnd -= 2;
            }
        }
        if (itemEnd == tokens.length && tokens.length >= 2) {
            Integer p = parseIntOrNull(tokens[tokens.length - 1]);
            if (p != null) {
                price = p;
                itemEnd -= 1;
            }
        }
        if (price < 0 || maxP < 0) return LangUtil.trs("cssf.cmd.data.shopedit_negative");
        String itemId = String.join(" ", Arrays.copyOfRange(tokens, 0, itemEnd));
        if (itemId.isBlank()) return LangUtil.trs("cssf.cmd.data.shopedit_item_empty");
        items.add(new GlobalConfig.ShopItem(itemId, price, maxP));
        return null;
    }

    /**
     * 【作用】爆破图购买页 T/CT 分类列编辑（add/remove/clear/item add/item remove）。
     * 参数：cols 目标分类列列表（就地修改）；t 子操作 tokens（t[0]=add/remove/clear/item）
     * 返回值：null = 成功；否则错误消息
     */
    private static String applyBombShopColumnEdit(List<MapConfig.ShopColumn> cols, String[] t) {
        switch (t[0].toLowerCase()) {
            case "add" -> {
                if (t.length != 2) return LangUtil.trs("cssf.cmd.data.bombshop_add_usage");
                cols.add(new MapConfig.ShopColumn(t[1]));
            }
            case "remove" -> {
                if (t.length != 2) return LangUtil.trs("cssf.cmd.data.bombshop_remove_usage");
                Integer idx = parseIntOrNull(t[1]);
                if (idx == null || idx < 0 || idx >= cols.size()) {
                    return LangUtil.trs("cssf.cmd.data.bombshop_column_index", cols.size());
                }
                cols.remove((int) idx);
            }
            case "clear" -> cols.clear();
            case "item" -> {
                if (t.length < 3) return LangUtil.trs("cssf.cmd.data.bombshop_usage");
                Integer colIdx = parseIntOrNull(t[1]);
                if (colIdx == null || colIdx < 0 || colIdx >= cols.size()) {
                    return LangUtil.trs("cssf.cmd.data.bombshop_column_index", cols.size());
                }
                List<GlobalConfig.ShopItem> items = new ArrayList<>(cols.get(colIdx).getItems());
                switch (t[2].toLowerCase()) {
                    case "add" -> {
                        String err = applyShopItemAdd(items, Arrays.copyOfRange(t, 3, t.length));
                        if (err != null) return err;
                    }
                    case "remove" -> {
                        if (t.length != 4) return LangUtil.trs("cssf.cmd.data.bombshop_item_remove_usage");
                        Integer itIdx = parseIntOrNull(t[3]);
                        if (itIdx == null || itIdx < 0 || itIdx >= items.size()) {
                            return LangUtil.trs("cssf.cmd.data.shop_index_invalid", items.size());
                        }
                        items.remove((int) itIdx);
                    }
                    default -> { return LangUtil.trs("cssf.cmd.data.bombshop_usage"); }
                }
                cols.get(colIdx).setItems(items);
            }
            default -> { return LangUtil.trs("cssf.cmd.data.bombshop_usage"); }
        }
        return null;
    }

    /**
     * 【作用】爆破图购买页第 1 列（装备列）附加商品编辑（add/remove/clear）：
     *         add 的 tokens 末位可为 t/ct/both（商品适用队伍，缺省 BOTH）。
     * 参数：col1 目标附加商品列表（就地修改）；t 子操作 tokens（t[0]=add/remove/clear）
     * 返回值：null = 成功；否则错误消息
     */
    private static String applyBombShopCol1Edit(List<GlobalConfig.ShopItem> col1, String[] t) {
        switch (t[0].toLowerCase()) {
            case "add" -> {
                String team = "BOTH";
                String[] toks = t;
                if (toks.length >= 2) {
                    String last = toks[toks.length - 1].toLowerCase();
                    if (last.equals("t") || last.equals("ct") || last.equals("both")) {
                        team = toks[toks.length - 1].toUpperCase();
                        toks = Arrays.copyOfRange(toks, 0, toks.length - 1);
                    }
                }
                String err = applyShopItemAdd(col1, Arrays.copyOfRange(toks, 1, toks.length));
                if (err != null) return err;
                col1.get(col1.size() - 1).setTeam(team);
            }
            case "remove" -> {
                if (t.length != 2) return LangUtil.trs("cssf.cmd.data.bombshop_item_remove_usage");
                Integer idx = parseIntOrNull(t[1]);
                if (idx == null || idx < 0 || idx >= col1.size()) {
                    return LangUtil.trs("cssf.cmd.data.shop_index_invalid", col1.size());
                }
                col1.remove((int) idx);
            }
            case "clear" -> col1.clear();
            default -> { return LangUtil.trs("cssf.cmd.data.bombshop_usage"); }
        }
        return null;
    }

    /** 【作用】爆破图经济参数一览文本（get/edit global economy 展示）。 */
    private static String economyListText(GlobalConfig.BombEconomy e) {
        return LangUtil.trs("cssf.cmd.data.economy_list",
                e.getStartMoney(), e.getMaxMoney(), e.getKillReward(), e.getPlantReward(), e.getDefuseReward(),
                e.getWinBonusElimination(), e.getWinBonusObjective(), e.getLoseBonusBase(), e.getLoseBonusStep(),
                e.getLoseBonusMax(), e.getBuyWindowSeconds(), e.getDefuserPrice(), e.getCasualMoneyMultiplier());
    }

    /** 地图字段的单值展示文本（未知字段返回 null） */
    private static String mapFieldSingleValue(MapConfig map, String field) {
        return switch (field) {
            case "id" -> map.getId();
            case "displayname" -> map.getDisplayName();
            case "enabled" -> String.valueOf(map.isEnabled());
            case "wincondition" -> map.getWinCondition().name();
            case "targetkills" -> String.valueOf(map.getTargetKills());
            case "maxduration" -> String.valueOf(map.getMaxDuration());
            case "tierule" -> map.getTieRule().name();
            case "boundary" -> boundaryText(map.getBoundary());
            case "redboundary" -> boundaryText(map.getRedBoundary());
            case "blueboundary" -> boundaryText(map.getBlueBoundary());
            case "redspawns" -> spawnListText(map.getRedSpawns());
            case "bluespawns" -> spawnListText(map.getBlueSpawns());
            case "minplayers" -> String.valueOf(map.getMinPlayers());
            case "cooldownseconds" -> String.valueOf(map.getCooldownSeconds());
            case "minredplayers" -> String.valueOf(map.getMinRedPlayers());
            case "minblueplayers" -> String.valueOf(map.getMinBluePlayers());
            case "preparetime" -> String.valueOf(map.getPrepareTime());
            case "boundarywarningtime" -> String.valueOf(map.getBoundaryWarningTime());
            case "boundarypenaltykills" -> String.valueOf(map.getBoundaryPenaltyKills());
            case "kickcooldownseconds" -> String.valueOf(map.getKickCooldownSeconds());
            case "reinforcementmode" -> map.getReinforcementMode();
            case "maxredplayers" -> String.valueOf(map.getMaxRedPlayers());
            case "maxblueplayers" -> String.valueOf(map.getMaxBluePlayers());
            case "reinforceable" -> String.valueOf(map.isReinforceable());
            case "dimension" -> map.getDimension();
            case "weather" -> map.getWeatherOverride();
            case "time" -> {
                // 预设值直接展示；自定义刻数附上实际刻数便于核对
                String v = map.getTimeOverride();
                yield "DEFAULT".equals(v) ? v : v + " (" + map.getEffectiveTimeTicks() + ")";
            }
            case "background" -> map.getBackgroundBase64().isEmpty()
                    ? LangUtil.trs("cssf.cmd.data.value_none")
                    : LangUtil.trs("cssf.cmd.data.badge_base64_chars", map.getBackgroundBase64().length());
            case "shopitems" -> shopListText(map.getShopItems());
            case "shopcolumns" -> shopColumnsText(map);
            case "gametype" -> map.getGameType();
            case "bombsites" -> {
                List<MapConfig.Bombsite> sites = map.getBombsites();
                if (sites.isEmpty()) yield LangUtil.trs("cssf.cmd.data.value_none");
                StringBuilder sb = new StringBuilder(LangUtil.trs("cssf.cmd.data.count_ge", sites.size()));
                for (int i = 0; i < sites.size(); i++) {
                    MapConfig.Bombsite b = sites.get(i);
                    if (i > 0) sb.append("、");
                    sb.append(b.getName()).append("(").append(b.getX1()).append(",").append(b.getY1())
                            .append(",").append(b.getZ1()).append(" ~ ").append(b.getX2()).append(",")
                            .append(b.getY2()).append(",").append(b.getZ2()).append(")");
                }
                yield sb.toString();
            }
            case "bombsettings" -> {
                MapConfig.BombSettings s = map.getBombSettings();
                yield LangUtil.trs("cssf.cmd.data.bombsettings_fmt",
                        s.getRoundTimeSeconds(), s.getC4TimerSeconds(), s.getPlantTimeSeconds(),
                        s.getDefuseSeconds(), s.getDefuseKitSeconds(), s.getRoundIntermissionSeconds(),
                        s.getExplosionSoundRange(), s.getBeepSoundRange(), s.getExplosionM(), s.getExplosionH(),
                        s.getExplosionLA(), s.getExplosionLB(), s.getExplosionBackDamage());
            }
            case "defaultgear" -> gearListText(map.getDefaultGear());
            case "bombshop" -> {
                String col1 = map.getShopColumn1Items().isEmpty()
                        ? LangUtil.trs("cssf.cmd.data.value_none")
                        : shopListText(map.getShopColumn1Items());
                yield shopColumnsText(map) + "\n" + LangUtil.trs("cssf.cmd.data.bombshop_col1_prefix") + col1;
            }
            default -> null;
        };
    }

    /**
     * 【作用】把命令值应用到地图字段上（含解析与校验），非法输入返回可直接发给玩家的错误消息。
     * 【被谁使用】dataEditMap（应用成功后由调用方统一写盘并广播）。
     */
    private static String applyMapFieldEdit(MapConfig map, String field, String value) {
        String[] t = value.isEmpty() ? new String[0] : value.split("\\s+");
        switch (field) {
            case "id" -> {
                if (t.length != 1 || t[0].isBlank()) return LangUtil.trs("cssf.cmd.data.mapedit_id_usage");
                String newId = t[0];
                if (!newId.equals(map.getId())) {
                    // 与删除同一保护：正在对局中使用的地图禁止改名——会话持有的旧 ID 改名后将查不到
                    // 配置（tickFighting 因 config == null 跳过），胜负判定/倒计时/边界检查全部停摆
                    boolean inUse = MatchManager.getInstance().getAllActiveSessions().stream()
                            .anyMatch(s -> s.getMapName().equals(map.getId())
                                    && s.getPhase() != MatchSession.GamePhase.ENDED);
                    if (inUse) return LangUtil.trs("cssf.cmd.data.map_rename_in_use", map.getId());
                    boolean dup = ConfigManager.getInstance().getMaps().stream()
                            .anyMatch(m -> m != map && m.getId().equals(newId));
                    if (dup) return LangUtil.trs("cssf.cmd.data.map_id_dup", newId);
                    map.setId(newId);
                }
            }
            case "displayname" -> {
                if (value.isEmpty()) return LangUtil.trs("cssf.cmd.data.mapedit_displayname_usage");
                map.setDisplayName(value);
            }
            case "enabled" -> {
                Boolean b = parseBoolOrNull(value);
                if (b == null) return LangUtil.trs("cssf.cmd.data.mapedit_enabled_usage");
                map.setEnabled(b);
            }
            case "reinforceable" -> {
                Boolean b = parseBoolOrNull(value);
                if (b == null) return LangUtil.trs("cssf.cmd.data.mapedit_reinforceable_usage");
                map.setReinforceable(b);
            }
            case "wincondition" -> {
                if (t.length != 1) return LangUtil.trs("cssf.cmd.data.mapedit_wincondition_usage");
                if (t[0].equalsIgnoreCase("KILLS")) map.setWinCondition(MapConfig.WinCondition.KILLS);
                else if (t[0].equalsIgnoreCase("TIMER")) map.setWinCondition(MapConfig.WinCondition.TIMER);
                else return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", t[0], "KILLS TIMER");
            }
            case "tierule" -> {
                if (t.length != 1) return LangUtil.trs("cssf.cmd.data.mapedit_tierule_usage");
                if (t[0].equalsIgnoreCase("OVERTIME")) map.setTieRule(MapConfig.TieRule.OVERTIME);
                else if (t[0].equalsIgnoreCase("DRAW")) map.setTieRule(MapConfig.TieRule.DRAW);
                else return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", t[0], "OVERTIME DRAW");
            }
            case "reinforcementmode" -> {
                if (t.length != 1) return LangUtil.trs("cssf.cmd.data.mapedit_reinforce_usage");
                if (t[0].equalsIgnoreCase("CONDITIONAL")) map.setReinforcementMode("CONDITIONAL");
                else if (t[0].equalsIgnoreCase("ALWAYS")) map.setReinforcementMode("ALWAYS");
                else return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", t[0], "CONDITIONAL ALWAYS");
            }
            // 天气覆盖：DEFAULT=跟随真实天气；CLEAR/RAIN/THUNDER/SNOW 为对局内客户端视角固定天气
            case "weather" -> {
                if (t.length != 1) return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", value, "DEFAULT CLEAR RAIN THUNDER SNOW");
                if (!MapConfig.WEATHER_VALUES.contains(t[0].toUpperCase()))
                    return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", t[0], "DEFAULT CLEAR RAIN THUNDER SNOW");
                map.setWeatherOverride(t[0]);
            }
            // 时间覆盖：DEFAULT=跟随真实时间；DAY/DUSK/NIGHT 预设或 0~24000 自定义刻数（读取时统一归一校验）
            case "time" -> {
                if (t.length != 1) return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", value, "DEFAULT DAY DUSK NIGHT 0~24000");
                String upper = t[0].toUpperCase();
                boolean valid = MapConfig.TIME_PRESET_VALUES.contains(upper)
                        || (upper.matches("[0-9]+") && upper.length() <= 5 && Long.parseLong(upper) <= 24000);
                if (!valid) return LangUtil.trs("cssf.cmd.data.mapedit_invalid_value", t[0], "DEFAULT DAY DUSK NIGHT 0~24000");
                map.setTimeOverride(t[0]);
            }
            case "boundary", "redboundary", "blueboundary" -> {
                MapConfig.Boundary b = switch (field) {
                    case "boundary" -> map.getBoundary();
                    case "redboundary" -> map.getRedBoundary();
                    default -> map.getBlueBoundary();
                };
                // JSON 显式 null 时兜底重建，避免对 null 边界取 setter NPE
                if (b == null) {
                    b = new MapConfig.Boundary();
                    if (field.equals("boundary")) map.setBoundary(b);
                    else if (field.equals("redboundary")) map.setRedBoundary(b);
                    else map.setBlueBoundary(b);
                }
                return applyBoundaryEdit(b, t);
            }
            case "redspawns", "bluespawns" -> {
                List<BlockPos> spawns = field.equals("redspawns") ? map.getRedSpawns() : map.getBlueSpawns();
                if (spawns == null) {
                    spawns = new ArrayList<>();
                    if (field.equals("redspawns")) map.setRedSpawns(spawns);
                    else map.setBlueSpawns(spawns);
                }
                if (t.length == 0) return LangUtil.trs("cssf.cmd.data.spawnedit_usage");
                switch (t[0].toLowerCase()) {
                    case "add" -> {
                        if (t.length != 4) return LangUtil.trs("cssf.cmd.data.spawnedit_add_usage");
                        Integer x = parseIntOrNull(t[1]);
                        Integer y = parseIntOrNull(t[2]);
                        Integer z = parseIntOrNull(t[3]);
                        if (x == null || y == null || z == null) return LangUtil.trs("cssf.cmd.data.coords_all_int");
                        spawns.add(new BlockPos(x, y, z));
                    }
                    case "remove" -> {
                        if (t.length != 2) return LangUtil.trs("cssf.cmd.data.remove_index_usage");
                        Integer idx = parseIntOrNull(t[1]);
                        if (idx == null || idx < 0 || idx >= spawns.size())
                            return LangUtil.trs("cssf.cmd.data.spawn_index_invalid", spawns.size());
                        if (spawns.size() <= 1) return LangUtil.trs("cssf.cmd.data.spawn_keep_one");
                        spawns.remove((int) idx);
                    }
                    case "clear" -> {
                        return LangUtil.trs("cssf.cmd.data.spawn_clear_denied");
                    }
                    default -> {
                        return LangUtil.trs("cssf.cmd.data.subop_unknown", t[0]);
                    }
                }
            }
            case "shopitems" -> {
                List<GlobalConfig.ShopItem> items = map.getShopItems();
                if (t.length == 0) return LangUtil.trs("cssf.cmd.data.shopedit_usage");
                switch (t[0].toLowerCase()) {
                    case "add" -> {
                        // 【共用】商品解析与本图 bombshop 列内商品/装备列附加商品同款（applyShopItemAdd）
                        String err = applyShopItemAdd(items, Arrays.copyOfRange(t, 1, t.length));
                        if (err != null) return err;
                    }
                    case "remove" -> {
                        if (t.length != 2) return LangUtil.trs("cssf.cmd.data.remove_index_usage");
                        Integer idx = parseIntOrNull(t[1]);
                        if (idx == null || idx < 0 || idx >= items.size())
                            return LangUtil.trs("cssf.cmd.data.shop_index_invalid", items.size());
                        items.remove((int) idx);
                    }
                    case "clear" -> items.clear();
                    default -> {
                        return LangUtil.trs("cssf.cmd.data.subop_unknown", t[0]);
                    }
                }
            }
            case "shopcolumns" -> {
                // 商店分类列（购买页网格布局）：命令侧仅支持 clear 清空（T/CT/通用三套全部清空，
                // 清空后购买页回退旧版平铺 shopItems）；列名称/图标/商品的可视化编辑在配置界面
                if (t.length == 1 && t[0].equalsIgnoreCase("clear")) {
                    map.setShopColumns(new ArrayList<>());
                    map.setShopColumnsT(new ArrayList<>());
                    map.setShopColumnsCT(new ArrayList<>());
                } else {
                    return LangUtil.trs("cssf.cmd.data.columnedit_clear_only");
                }
            }
            case "dimension" -> {
                if (t.length != 1 || t[0].isBlank()) return LangUtil.trs("cssf.cmd.data.mapedit_dimension_usage");
                map.setDimension(t[0]);
            }
            case "gametype" -> {
                if (t.length != 1) return LangUtil.trs("cssf.cmd.data.mapedit_gametype_usage");
                String upper = t[0].toUpperCase();
                if (!upper.equals("DEATHMATCH") && !upper.equals("BOMB")) {
                    return LangUtil.trs("cssf.cmd.data.mapedit_gametype_invalid");
                }
                map.setGameType(upper);
            }
            case "bombsites" -> {
                // 包点编辑：add <名> <x1> <y1> <z1> <x2> <y2> <z2>（两角点长方体）/ remove <名|序号> / clear
                //（爆破图专用；切回 DEATHMATCH 时 setGameType 自动清空包点）
                List<MapConfig.Bombsite> sites = new ArrayList<>(map.getBombsites());
                if (t.length == 0) return LangUtil.trs("cssf.cmd.data.siteedit_usage");
                switch (t[0].toLowerCase()) {
                    case "add" -> {
                        if (t.length != 8) return LangUtil.trs("cssf.cmd.data.siteedit_add_usage");
                        Integer x1 = parseIntOrNull(t[2]);
                        Integer y1 = parseIntOrNull(t[3]);
                        Integer z1 = parseIntOrNull(t[4]);
                        Integer x2 = parseIntOrNull(t[5]);
                        Integer y2 = parseIntOrNull(t[6]);
                        Integer z2 = parseIntOrNull(t[7]);
                        if (x1 == null || y1 == null || z1 == null || x2 == null || y2 == null || z2 == null) {
                            return LangUtil.trs("cssf.cmd.data.coords_int");
                        }
                        sites.add(new MapConfig.Bombsite(t[1], x1, y1, z1, x2, y2, z2));
                        map.setBombsites(sites);
                    }
                    case "remove" -> {
                        if (t.length != 2) return LangUtil.trs("cssf.cmd.data.siteedit_remove_usage");
                        Integer idx = parseIntOrNull(t[1]);
                        if (idx != null) {
                            if (idx < 0 || idx >= sites.size()) return LangUtil.trs("cssf.cmd.data.site_index_invalid", sites.size());
                            sites.remove((int) idx);
                        } else {
                            boolean removed = sites.removeIf(b -> b.getName().equalsIgnoreCase(t[1]));
                            if (!removed) return LangUtil.trs("cssf.cmd.data.site_not_found", t[1]);
                        }
                        map.setBombsites(sites);
                    }
                    case "clear" -> map.setBombsites(new ArrayList<>());
                    default -> {
                        return LangUtil.trs("cssf.cmd.data.subop_unknown", t[0]);
                    }
                }
            }
            case "bombsettings" -> {
                // C4 参数编辑：<字段> <值>（getBombSettings 为 null 时返回兜底新对象，改完必须 setBombSettings 写回）
                MapConfig.BombSettings s = map.getBombSettings();
                if (t.length != 2) return LangUtil.trs("cssf.cmd.data.bombsettings_usage");
                String f2 = t[0].toLowerCase();
                switch (f2) {
                    case "roundtime", "c4timer", "planttime", "defusetime", "defusekittime", "intermission", "soundrange", "beep" -> {
                        Integer v = parseIntOrNull(t[1]);
                        if (v == null) return LangUtil.trs("cssf.cmd.data.bombsettings_int", f2);
                        switch (f2) {
                            case "roundtime" -> s.setRoundTimeSeconds(v);
                            case "c4timer" -> s.setC4TimerSeconds(v);
                            case "planttime" -> s.setPlantTimeSeconds(v);
                            case "defusetime" -> s.setDefuseSeconds(v);
                            case "defusekittime" -> s.setDefuseKitSeconds(v);
                            case "intermission" -> s.setRoundIntermissionSeconds(v);
                            case "beep" -> s.setBeepSoundRange(v);
                            default -> s.setExplosionSoundRange(v);
                        }
                    }
                    case "m", "h", "la", "lb", "db" -> {
                        Double v;
                        try {
                            v = Double.parseDouble(t[1]);
                        } catch (NumberFormatException e) {
                            return LangUtil.trs("cssf.cmd.data.bombsettings_num", f2);
                        }
                        switch (f2) {
                            case "m" -> s.setExplosionM(v);
                            case "h" -> s.setExplosionH(v);
                            case "la" -> s.setExplosionLA(v);
                            case "lb" -> s.setExplosionLB(v);
                            default -> s.setExplosionBackDamage(v);
                        }
                    }
                    default -> {
                        return LangUtil.trs("cssf.cmd.data.bombsettings_unknown", f2);
                    }
                }
                map.setBombSettings(s);
            }
            // 本图默认装备：与全局 gear 同款子操作（applyGearListEdit 共用）；空列表 = 回退全局默认装备
            case "defaultgear" -> {
                List<GlobalConfig.EquipSlot> gear = new ArrayList<>(map.getDefaultGear());
                String err = applyGearListEdit(gear, t);
                if (err != null) return err;
                map.setDefaultGear(gear);
            }
            // 爆破图购买页命令侧编辑：t|ct 分类列增删与列内商品增删、col1 装备列附加商品增删（仅爆破图）
            case "bombshop" -> {
                if (!map.isBombMap()) return LangUtil.trs("cssf.cmd.data.bombshop_not_bomb");
                if (t.length == 0) return LangUtil.trs("cssf.cmd.data.bombshop_usage");
                switch (t[0].toLowerCase()) {
                    case "t", "ct" -> {
                        if (t.length < 2) return LangUtil.trs("cssf.cmd.data.bombshop_usage");
                        List<MapConfig.ShopColumn> cols = new ArrayList<>(
                                "t".equals(t[0]) ? map.getShopColumnsT() : map.getShopColumnsCT());
                        String err = applyBombShopColumnEdit(cols, Arrays.copyOfRange(t, 1, t.length));
                        if (err != null) return err;
                        if ("t".equals(t[0])) map.setShopColumnsT(cols);
                        else map.setShopColumnsCT(cols);
                    }
                    case "col1" -> {
                        List<GlobalConfig.ShopItem> col1 = new ArrayList<>(map.getShopColumn1Items());
                        String err = applyBombShopCol1Edit(col1, Arrays.copyOfRange(t, 1, t.length));
                        if (err != null) return err;
                        map.setShopColumn1Items(col1);
                    }
                    default -> { return LangUtil.trs("cssf.cmd.data.bombshop_usage"); }
                }
            }
            case "background" -> {
                if (t.length == 1 && t[0].equalsIgnoreCase("clear")) {
                    map.setBackgroundBase64("");
                } else {
                    if (value.isEmpty()) return LangUtil.trs("cssf.cmd.data.background_usage");
                    if (!value.startsWith("http://") && !value.startsWith("https://")
                            && value.length() > MAX_BACKGROUND_LENGTH) {
                        return LangUtil.trs("cssf.cmd.data.background_too_long",
                                value.length(), MAX_BACKGROUND_LENGTH);
                    }
                    map.setBackgroundBase64(value);
                }
            }
            // 全部整数字段统一解析，按字段各自的下限校验后写入对应 setter
            case "targetkills", "maxduration", "minplayers", "cooldownseconds", "minredplayers",
                 "minblueplayers", "preparetime", "boundarywarningtime", "boundarypenaltykills",
                 "kickcooldownseconds", "maxredplayers", "maxblueplayers" -> {
                Integer v = t.length == 1 ? parseIntOrNull(t[0]) : null;
                int min = (field.equals("targetkills") || field.equals("maxduration")
                        || field.equals("boundarywarningtime")
                        || field.equals("minredplayers") || field.equals("minblueplayers")) ? 1 : 0;
                if (v == null || v < min) return LangUtil.trs("cssf.cmd.data.mapedit_int_min", field, min);
                switch (field) {
                    case "targetkills" -> map.setTargetKills(v);
                    case "maxduration" -> map.setMaxDuration(v);
                    case "minplayers" -> map.setMinPlayers(v);
                    case "cooldownseconds" -> map.setCooldownSeconds(v);
                    case "minredplayers" -> map.setMinRedPlayers(v);
                    case "minblueplayers" -> map.setMinBluePlayers(v);
                    case "preparetime" -> map.setPrepareTime(v);
                    case "boundarywarningtime" -> map.setBoundaryWarningTime(v);
                    case "boundarypenaltykills" -> map.setBoundaryPenaltyKills(v);
                    case "kickcooldownseconds" -> map.setKickCooldownSeconds(v);
                    case "maxredplayers" -> map.setMaxRedPlayers(v);
                    default -> map.setMaxBluePlayers(v);
                }
            }
            default -> {
                return LangUtil.trs("cssf.cmd.data.map_unknown_field",
                        field, String.join(" ", MAP_FIELDS));
            }
        }
        return null;
    }

    /** 边界编辑：6 个整数（minX minY minZ maxX maxY maxZ）或 clear 清空（全 0 = 未配置） */
    private static String applyBoundaryEdit(MapConfig.Boundary b, String[] t) {
        if (t.length == 1 && t[0].equalsIgnoreCase("clear")) {
            b.setMinX(0); b.setMinY(0); b.setMinZ(0);
            b.setMaxX(0); b.setMaxY(0); b.setMaxZ(0);
            return null;
        }
        if (t.length != 6) return LangUtil.trs("cssf.cmd.data.boundary_usage");
        int[] v = new int[6];
        for (int i = 0; i < 6; i++) {
            Integer n = parseIntOrNull(t[i]);
            if (n == null) return LangUtil.trs("cssf.cmd.data.coords_all_int");
            v[i] = n;
        }
        b.setMinX(v[0]); b.setMinY(v[1]); b.setMinZ(v[2]);
        b.setMaxX(v[3]); b.setMaxY(v[4]); b.setMaxZ(v[5]);
        return null;
    }

    /** 布尔值解析：true/false/1/0，非法返回 null */
    private static Boolean parseBoolOrNull(String s) {
        return switch (s.toLowerCase()) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> null;
        };
    }

    /**
     * data delete player：删除玩家数据（支持离线玩家与 UUID）。
     * target 省略默认 all；profile=战绩档案、bags=背包快照、avatar=清除头像绑定、all=档案+背包。
     * 【被谁使用】registerData 的 delete player 分支。
     */
    private static int dataDeletePlayer(CommandContext<ServerCommandSource> ctx) {
        String input = StringArgumentType.getString(ctx, "player");
        String target = "all";
        try {
            target = StringArgumentType.getString(ctx, "target");
        } catch (IllegalArgumentException ignored) {
            // 可选参数省略：默认删除全部数据
        }
        PlayerProfile profile = PlayerDataManager.getInstance().findProfile(input);
        if (profile == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.profile_not_found", input));
            return 0;
        }
        UUID uuid = profile.getPlayerUuid();
        PlayerDataManager dataManager = PlayerDataManager.getInstance();
        InventoryManager inventoryManager = InventoryManager.getInstance();

        boolean any;
        String deleted;
        switch (target) {
            case "profile" -> {
                any = dataManager.deleteProfile(uuid);
                deleted = LangUtil.trs("cssf.cmd.data.del_profile_label");
            }
            case "bags" -> {
                any = inventoryManager.deleteSavedInventory(uuid);
                deleted = LangUtil.trs("cssf.cmd.data.del_bags_label");
            }
            case "avatar" -> {
                // 清除头像绑定（avatarType/avatarId 置空并落盘，校验/写盘复用 setAvatarBinding）；
                // 原本就无绑定时按无可删数据处理
                boolean hadBinding = !profile.getAvatarType().isEmpty();
                String err = dataManager.setAvatarBinding(uuid, "", "");
                if (err != null) {
                    ctx.getSource().sendMessage(Text.literal(err));
                    return 0;
                }
                any = hadBinding;
                deleted = LangUtil.trs("cssf.cmd.data.del_avatar_label");
                if (hadBinding) {
                    // 在线玩家同步三处展示点（档案/战队成员列表/队列页）；离线仅落盘
                    NetworkHandler.syncAvatarBinding(uuid);
                }
            }
            case "all" -> {
                boolean p = dataManager.deleteProfile(uuid);
                boolean b = inventoryManager.deleteSavedInventory(uuid);
                any = p || b;
                deleted = (p ? LangUtil.trs("cssf.cmd.data.del_profile_label") : "") + (p && b ? "、" : "")
                        + (b ? LangUtil.trs("cssf.cmd.data.del_bags_label") : "");
            }
            default -> {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.delete_bad_target", target));
                return 0;
            }
        }
        if (!any) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.delete_nothing"));
            return 0;
        }
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.delete_ok",
                profile.getPlayerName(), deleted));
        return 1;
    }

    /** data delete clan：删除战队（等同解散：清除索引并落盘，在线成员收到通知与最新 MINE） */
    private static int dataDeleteClan(CommandContext<ServerCommandSource> ctx) {
        String name = StringArgumentType.getString(ctx, "clan");
        String nameErr = checkClanNameFormat(name);
        if (nameErr != null) {
            ctx.getSource().sendMessage(Text.literal(nameErr));
            return 0;
        }
        String err = ClanManager.getInstance().deleteByAdmin(name);
        if (err != null) {
            ctx.getSource().sendMessage(Text.literal(err));
            return 0;
        }
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.delete_clan_ok", name.trim()));
        return 1;
    }

    // ==================== data create / cover（管理员强行创建/覆盖数据文件） ====================

    /** 玩家身份解析结果（UUID + 展示名） */
    private record ProfileIdentity(UUID uuid, String name) {}

    /**
     * data create|cover player：强行创建/覆盖玩家档案文件（支持在线玩家、离线玩家名、UUID）。
     * create 已存在时提示；cover 无条件重置为全新默认档案（不存在则创建）。
     */
    private static int dataCreatePlayer(CommandContext<ServerCommandSource> ctx, boolean overwrite) {
        String input = StringArgumentType.getString(ctx, "player").trim();
        ProfileIdentity identity = resolveProfileIdentity(ctx.getSource(), input);
        if (identity == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.player_not_found", input));
            return 0;
        }
        PlayerDataManager manager = PlayerDataManager.getInstance();
        if (!overwrite && manager.hasProfileData(identity.uuid())) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.player_file_exists",
                    identity.name(), identity.uuid()));
            return 0;
        }
        if (overwrite) {
            manager.overwriteProfile(identity.uuid(), identity.name());
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.player_covered",
                    identity.name(), identity.uuid()));
        } else {
            manager.createProfile(identity.uuid(), identity.name());
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.player_created",
                    identity.name(), identity.uuid()));
        }
        return 1;
    }

    /**
     * data create|cover clan：强行创建/覆盖战队档案（名称必填，缩写/队长可选）。
     * 缩写省略时：覆盖已有战队沿用原缩写，否则取名称前 4 个字符；队长支持在线玩家名/离线玩家名/UUID，
     * 省略时不指定队长（空战队档案）。
     * create 名称或缩写已存在时提示；cover 已存在则重置成员/徽标/创建时间后重建。
     */
    private static int dataCreateClan(CommandContext<ServerCommandSource> ctx, boolean overwrite) {
        String name = StringArgumentType.getString(ctx, "clan");
        String abbr = "";
        try {
            abbr = StringArgumentType.getString(ctx, "abbr").trim();
        } catch (IllegalArgumentException ignored) {
            // 未提供缩写参数
        }
        String nameErr = checkClanNameFormat(name);
        if (nameErr != null) {
            ctx.getSource().sendMessage(Text.literal(nameErr));
            return 0;
        }
        String leaderInput = "";
        try {
            leaderInput = StringArgumentType.getString(ctx, "leader").trim();
        } catch (IllegalArgumentException ignored) {
            // 未提供队长参数
        }
        UUID leaderUuid = null;
        String leaderName = "";
        if (!leaderInput.isEmpty()) {
            ProfileIdentity leader = resolveProfileIdentity(ctx.getSource(), leaderInput);
            if (leader == null) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.leader_not_found", leaderInput));
                return 0;
            }
            leaderUuid = leader.uuid();
            leaderName = leader.name();
        }
        ClanManager clans = ClanManager.getInstance();
        Clan existing = clans.getClan(name);
        if (!overwrite && existing != null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.clan_file_exists", name.trim()));
            return 0;
        }
        if (abbr.isEmpty()) {
            abbr = existing != null ? existing.abbreviation : deriveClanAbbr(name);
        }
        String err = overwrite
                ? clans.overwriteByAdmin(name, abbr, leaderUuid, leaderName)
                : clans.createByAdmin(name, abbr, leaderUuid, leaderName);
        if (err != null) {
            ctx.getSource().sendMessage(Text.literal(err));
            return 0;
        }
        String leaderSuffix = leaderUuid == null ? LangUtil.trs("cssf.cmd.data.leader_unspecified")
                : LangUtil.trs("cssf.cmd.data.leader_suffix", leaderName);
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs(overwrite ? "cssf.cmd.data.clan_covered_prefix" : "cssf.cmd.data.clan_created_prefix")
                        + name.trim() + LangUtil.trs("cssf.cmd.data.clan_abbr_suffix", abbr) + leaderSuffix));
        return 1;
    }

    /** 未指定战队缩写时按名称推导：仅保留中英文/数字，取前 4 个字符（不足则原样） */
    private static String deriveClanAbbr(String name) {
        String cleaned = name.replaceAll("[^\\p{L}\\p{N}]", "");
        if (cleaned.isEmpty()) cleaned = "CLAN";
        return cleaned.length() > 4 ? cleaned.substring(0, 4) : cleaned;
    }

    /**
     * 解析玩家身份：在线玩家 → 玩家名/UUID；离线 → 用户缓存（曾进服）；纯 UUID → 缓存名兜底 UUID 字符串。
     * @return null 表示无法解析（用户缓存与在线列表均无此玩家）
     */
    private static ProfileIdentity resolveProfileIdentity(ServerCommandSource source, String input) {
        if (input.isEmpty()) return null;
        var server = source.getServer();
        var onlineByName = server.getPlayerManager().getPlayer(input);
        if (onlineByName != null) {
            return new ProfileIdentity(onlineByName.getUuid(), onlineByName.getName().getString());
        }
        UUID uuid = null;
        try {
            uuid = UUID.fromString(input);
        } catch (IllegalArgumentException ignored) {
            // 非 UUID：按玩家名查询用户缓存
        }
        var userCache = server.getUserCache();
        if (uuid != null) {
            var onlineByUuid = server.getPlayerManager().getPlayer(uuid);
            if (onlineByUuid != null) {
                return new ProfileIdentity(uuid, onlineByUuid.getName().getString());
            }
            String name = null;
            if (userCache != null) {
                var cached = userCache.getByUuid(uuid);
                if (cached != null && cached.isPresent()) name = cached.get().getName();
            }
            return new ProfileIdentity(uuid, name == null ? input : name);
        }
        if (userCache != null) {
            var cached = userCache.findByName(input);
            if (cached != null && cached.isPresent()) {
                return new ProfileIdentity(cached.get().getId(), cached.get().getName());
            }
        }
        return null;
    }

    /**
     * data get raw_file maps|global|clans：读取磁盘上的 JSON 原文（原 get maps|clans|global 无字段行为）。
     * 小内容直接聊天输出；大内容（含 base64 背景图/徽标的文件可达数 MB）只回
     * 文件路径与开头预览，避免刷爆聊天栏。读磁盘而非内存序列化——返回的即"原文"，
     * 手改未 reload 的差异也如实呈现。
     * item 由各字面量分支直接传入（注册处无名为 "item" 的参数，不能从 ctx 读取）。
     */
    private static int dataGetConfigItem(CommandContext<ServerCommandSource> ctx, String item) {
        Path file = configItemFile(item);
        if (file == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.rawfile_unknown", item));
            return 0;
        }
        if (!java.nio.file.Files.exists(file)) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.rawfile_missing", file));
            return 0;
        }
        String json;
        try {
            json = java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.rawfile_read_fail", e.getMessage()));
            return 0;
        }
        if (json.length() <= CHAT_JSON_MAX_CHARS) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.rawfile_content", item, json));
            return 1;
        }
        ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.data.rawfile_too_long",
                item, json.length(), file, json.substring(0, 600)));
        return 1;
    }

    /** 聊天直接输出 JSON 原文的字符数上限，超过则只回文件路径 + 预览 */
    private static final int CHAT_JSON_MAX_CHARS = 1500;

    /** data get raw_file 配置项 → 磁盘 JSON 文件路径；未知配置项返回 null */
    private static Path configItemFile(String item) {
        Path root = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir();
        return switch (item) {
            case "maps" -> root.resolve("cssf/configs/maps.json");
            case "global" -> root.resolve("cssf/configs/global.json");
            case "clans" -> root.resolve("cssf/data/clans.json");
            default -> null;
        };
    }

    // ==================== 通用执行工具 ====================

    /** 顶层帮助：/cssf 不带参数时展示子命令一览 */
    private static int showHelp(CommandContext<ServerCommandSource> ctx) {
        ctx.getSource().sendMessage(Text.literal(
                LangUtil.trs("cssf.cmd.help")));
        return 1;
    }

    /** 无参数节点的用法提示 */
    private static com.mojang.brigadier.Command<ServerCommandSource> usage(String text) {
        return ctx -> {
            ctx.getSource().sendMessage(Text.literal(LangUtil.trs("cssf.cmd.usage_prefix") + text));
            return 0;
        };
    }

    /**
     * 【作用】命令执行器全局异常保护包装：保护模式启用时提示命令不可用；
     *         执行器抛出 CommandSyntaxException（Brigadier 语义错误，如目标玩家不存在）时
     *         仅向执行源回显错误消息；抛出任意其他 Throwable 时才经 ModGuardian.engage
     *         进入保护模式（错误堆栈打印到控制台并禁用模组），不再向 Brigadier 上抛导致
     *         服务器崩溃。
     * @param where 命令路径（仅用于保护模式日志定位）
     */
    private static Command<ServerCommandSource> guard(String where, Command<ServerCommandSource> inner) {
        return ctx -> {
            if (ModGuardian.isDisabled()) {
                ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.guard_disabled"));
                return 0;
            }
            try {
                return inner.run(ctx);
            } catch (CommandSyntaxException e) {
                // 【修复】Brigadier 语义错误（如 EntityArgumentType 目标玩家不存在、SNBT 解析失败）：
                //         这是预期的用户输入错误，向执行源回显错误消息即可——此前落入下方 Throwable
                //         分支被当作崩溃，触发保护模式并公屏广播 CommandSyntaxException
                ctx.getSource().sendError(Text.literal(
                        e.getMessage() == null || e.getMessage().isBlank() ? LangUtil.trs("cssf.cmd.syntax_error") : e.getMessage()));
                return 0;
            } catch (Throwable t) {
                ModGuardian.engage("命令 /cssf " + where, t);
                return 0;
            }
        };
    }

    /**
     * 【作用】与 {@link #guard} 相同，但保护模式启用后仍允许执行——用于只读/救急类命令
     *         （如 debug get_logs：保护模式触发后正需要下载 fatalerr.log）。
     */
    private static Command<ServerCommandSource> guardAllowProtected(String where, Command<ServerCommandSource> inner) {
        return ctx -> {
            try {
                return inner.run(ctx);
            } catch (CommandSyntaxException e) {
                // 【修复】Brigadier 语义错误不触发保护模式（与 guard 同口径）
                ctx.getSource().sendError(Text.literal(
                        e.getMessage() == null || e.getMessage().isBlank() ? LangUtil.trs("cssf.cmd.syntax_error") : e.getMessage()));
                return 0;
            } catch (Throwable t) {
                ModGuardian.engage("命令 /cssf " + where, t);
                return 0;
            }
        };
    }

    /** 取执行命令的玩家；非玩家（控制台/命令方块）执行时发提示并返回 null */
    private static ServerPlayerEntity requirePlayer(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendMessage(LangUtil.tr("cssf.cmd.player_only"));
        }
        return player;
    }

    /** 模式参数：CASUAL（忽略大小写）按休闲，其余按竞技兜底（与网络包路径同一兜底语义） */
    private static String modeOf(CommandContext<ServerCommandSource> ctx) {
        String mode;
        try {
            mode = StringArgumentType.getString(ctx, "mode");
        } catch (IllegalArgumentException e) {
            return "COMPETITIVE";
        }
        return "CASUAL".equalsIgnoreCase(mode.trim()) ? "CASUAL" : "COMPETITIVE";
    }

    // 安全转 int，失败返回 null
    private static Integer parseIntOrNull(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ==================== Tab 补全 ====================

    /** forceend 的 id 参数补全：列出进行中对局的 8 位短 ID */
    private static CompletableFuture<Suggestions> suggestSessionIds(CommandContext<ServerCommandSource> ctx,
                                                                    SuggestionsBuilder builder) {
        for (MatchSession session : MatchManager.getInstance().getAllActiveSessions()) {
            if (session.getPhase() == MatchSession.GamePhase.ENDED) continue;
            String shortId = session.getSessionId().substring(0, 8);
            if (shortId.startsWith(builder.getRemaining().toLowerCase())) {
                builder.suggest(shortId);
            }
        }
        return builder.buildFuture();
    }

    /** queue join 的地图参数补全：已启用地图的 ID */
    private static CompletableFuture<Suggestions> suggestMapIds(CommandContext<ServerCommandSource> ctx,
                                                                SuggestionsBuilder builder) {
        String remaining = stripQuote(builder.getRemaining()).toLowerCase();
        for (MapConfig map : ConfigManager.getInstance().getMaps()) {
            if (!map.isEnabled()) continue;
            if (map.getId().toLowerCase().startsWith(remaining)) {
                builder.suggest(map.getId());
            }
        }
        return builder.buildFuture();
    }

    /** 匹配模式补全 */
    private static CompletableFuture<Suggestions> suggestModes(CommandContext<ServerCommandSource> ctx,
                                                               SuggestionsBuilder builder) {
        String remaining = builder.getRemaining().toLowerCase();
        if ("competitive".startsWith(remaining)) builder.suggest("COMPETITIVE");
        if ("casual".startsWith(remaining)) builder.suggest("CASUAL");
        return builder.buildFuture();
    }

    /** data get/edit player 的玩家名补全：在线玩家 + 全部已知档案名（含离线） */
    private static CompletableFuture<Suggestions> suggestProfileNames(CommandContext<ServerCommandSource> ctx,
                                                                      SuggestionsBuilder builder) {
        String remaining = stripQuote(builder.getRemaining()).toLowerCase();
        LinkedHashSet<String> names = new LinkedHashSet<>();
        var server = Cssf.getServer();
        if (server != null) {
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                names.add(p.getName().getString());
            }
        }
        for (PlayerProfile profile : PlayerDataManager.getInstance().getAllProfiles().values()) {
            if (profile.getPlayerName() != null) names.add(profile.getPlayerName());
        }
        for (String name : names) {
            if (name.toLowerCase().startsWith(remaining)) builder.suggest(name);
        }
        return builder.buildFuture();
    }

    // ==================== 战队补全数据源（按运行环境切换） ====================
    // 建议 provider 在双端执行：ClanManager 战队数据只在服务端进程。
    //  - SERVER（专用服/服务端进程）：直接用 ClanManager（数据在本地，控制台 Tab 也有效）；
    //  - CLIENT（玩家客户端）：只读 clan_hints 包同步的 CommandHintCache，缓存未到时
    //    返回空建议（绝不在客户端触碰 ClanManager——其本地实例为空且无意义）。
    private static final boolean IS_SERVER_ENV =
            net.fabricmc.loader.api.FabricLoader.getInstance().getEnvironmentType()
                    == net.fabricmc.api.EnvType.SERVER;

    /** 【作用】全部战队名（SERVER=ClanManager 本地数据；CLIENT=clan_hints 缓存，未到则空）。
     *  包私有：suggestClanNames（战队名 Tab 补全）的数据源。 */
    static List<String> hintClanNames() {
        if (IS_SERVER_ENV) return ClanManager.getInstance().getAllClanNames();
        return CommandHintCache.isEmpty() ? List.of() : CommandHintCache.getNames();
    }

    /** 【作用】战队成员名列表（同上按环境切换数据源；不存在返回空表）。
     *  供 suggestClanValue 的 leader 字段值建议（转让目标成员列表）。 */
    private static List<String> hintMembers(String clanName) {
        if (IS_SERVER_ENV) {
            Clan clan = ClanManager.getInstance().getClan(clanName);
            if (clan == null) return List.of();
            List<String> names = new ArrayList<>();
            for (Clan.Member m : clan.getMembers()) names.add(m.getName());
            return names;
        }
        List<String> members = CommandHintCache.isEmpty() ? null : CommandHintCache.getMembers(clanName);
        return members == null ? List.of() : members;
    }

    /** data get/edit/delete/cover clan 等命令的战队名补全（string() 参数）：
     *  【修改】Tab 默认提供带引号的完整名建议（"战队名"）——string() 参数含空格的战队名必须
     *  整体加引号，此前无引号输入建议裸词，选中含空格名后解析会读错位（执行器报参数缺失）。
     *  引号输入场景：剥掉前导引号做前缀匹配，建议仍为 前导引号 + 完整名 + 闭引号；
     *  已闭引号则补全阶段结束。Tab 选中建议时会整体替换当前参数输入段，引号前缀差异自然覆盖。
     *  provider 异常整体兜底降级为无建议（Brigadier 会静默吞异常，留日志便于排查）。 */
    private static CompletableFuture<Suggestions> suggestClanNames(CommandContext<ServerCommandSource> ctx,
                                                                   SuggestionsBuilder builder) {
        try {
            String remaining = builder.getRemaining();
            if (remaining.startsWith("\"")) {
                // 引号输入：剥掉前导引号做前缀匹配，建议 = 前导引号 + 完整名 + 闭引号
                String prefix = remaining.substring(1).toLowerCase();
                if (prefix.indexOf('"') >= 0) return builder.buildFuture(); // 已闭引号，补全阶段结束
                for (String name : hintClanNames()) {
                    if (name.toLowerCase().startsWith(prefix)) builder.suggest("\"" + name + "\"");
                }
                return builder.buildFuture();
            }
            // 【修改】无引号输入：同样建议带引号的完整名（Tab 选中即合法引号写法）
            String low = remaining.toLowerCase();
            for (String name : hintClanNames()) {
                if (name.toLowerCase().startsWith(low)) builder.suggest("\"" + name + "\"");
            }
            return builder.buildFuture();
        } catch (Exception e) {
            Cssf.LOGGER.warn("[CSSF - Commands] suggestClanNames failed", e);
            return Suggestions.empty();
        }
    }

    /** data edit player 的字段补全（avatar 走独立字面量分支，仅作提示展示） */
    private static CompletableFuture<Suggestions> suggestPlayerFields(CommandContext<ServerCommandSource> ctx,
                                                                      SuggestionsBuilder builder) {
        for (String field : new String[]{"kills", "deaths", "matches", "wins", "penaltyDeaths", "avatar", "mvpmusic"}) {
            if (field.toLowerCase().startsWith(builder.getRemaining().toLowerCase())) builder.suggest(field);
        }
        return builder.buildFuture();
    }

    /** data edit player mvpmusic 的音乐名补全（来自当前 index 曲目清单的服务端不可知，仅提示 clear） */
    private static CompletableFuture<Suggestions> suggestMvpMusicNames(CommandContext<ServerCommandSource> ctx,
                                                                       SuggestionsBuilder builder) {
        if ("clear".startsWith(builder.getRemaining())) builder.suggest("clear");
        return builder.buildFuture();
    }

    /** data edit player avatar 的类型补全：qq / bili / clear（清除头像） */
    private static CompletableFuture<Suggestions> suggestAvatarTypes(CommandContext<ServerCommandSource> ctx,
                                                                     SuggestionsBuilder builder) {
        for (String type : new String[]{"qq", "bili", "clear"}) {
            if (type.startsWith(builder.getRemaining().toLowerCase())) builder.suggest(type);
        }
        return builder.buildFuture();
    }

    /** data get clan 的字段补全（独立尾参数，裸词建议即可正常展示） */
    private static CompletableFuture<Suggestions> suggestClanGetFields(CommandContext<ServerCommandSource> ctx,
                                                                       SuggestionsBuilder builder) {
        for (String field : CLAN_GET_FIELDS) {
            if (field.startsWith(builder.getRemaining().toLowerCase())) builder.suggest(field);
        }
        return builder.buildFuture();
    }

    /** data edit clan 的字段补全（独立尾参数，裸词建议即可正常展示） */
    private static CompletableFuture<Suggestions> suggestClanFields(CommandContext<ServerCommandSource> ctx,
                                                                    SuggestionsBuilder builder) {
        for (String field : CLAN_EDIT_FIELDS) {
            if (field.startsWith(builder.getRemaining().toLowerCase())) builder.suggest(field);
        }
        return builder.buildFuture();
    }

    /**
     * 【作用】data edit clan 的值补全（value 为独立尾参数，remaining 即值前缀，裸词建议即可）：
     *         按已输入字段取候选——leader=本战队成员名（转让目标）、badge=clear、
     *         limit=常用数字；name/abbr 为自由文本无建议。字段未知时不给建议。
     * 【被谁使用】registerData 的 edit clan value 参数节点。
     */
    private static CompletableFuture<Suggestions> suggestClanValue(CommandContext<ServerCommandSource> ctx,
                                                                   SuggestionsBuilder builder) {
        try {
            // 字段取自同一命令树的上游参数节点（Brigadier 解析成功才会调本 provider）
            String field;
            String clanName;
            try {
                field = StringArgumentType.getString(ctx, "field").toLowerCase();
                clanName = StringArgumentType.getString(ctx, "clan");
            } catch (IllegalArgumentException e) {
                return builder.buildFuture();
            }
            for (String s : clanValueSuggestions(clanName, field)) {
                if (s.startsWith(builder.getRemaining())) builder.suggest(s);
            }
            return builder.buildFuture();
        } catch (Exception e) {
            // 补全期异常不影响命令本身：降级为无建议
            Cssf.LOGGER.warn("[CSSF - Commands] suggestClanValue failed", e);
            return Suggestions.empty();
        }
    }

    /**
     * 【作用】data edit clan 的值建议候选：leader=本战队成员名（转让目标）、badge=clear（清空）、
     *         limit=常用数字；name/abbr 为自由文本无建议。
     * 【被谁使用】suggestClanValue。
     */
    private static List<String> clanValueSuggestions(String clanName, String field) {
        switch (field) {
            case "leader":
                return hintMembers(clanName);
            case "badge":
                return List.of("clear");
            case "limit":
                return List.of("10", "20", "30", "50", "0");
            default:
                return List.of();
        }
    }

    /** data get player 的单字段补全 */
    private static CompletableFuture<Suggestions> suggestPlayerGetFields(CommandContext<ServerCommandSource> ctx,
                                                                         SuggestionsBuilder builder) {
        for (String field : new String[]{"kills", "deaths", "matches", "wins", "penaltydeaths", "kd", "name", "uuid", "avatar", "mvpmusic", "bags"}) {
            if (field.startsWith(builder.getRemaining().toLowerCase())) builder.suggest(field);
        }
        return builder.buildFuture();
    }

    /** data delete player 的数据类型补全 */
    private static CompletableFuture<Suggestions> suggestDeleteTargets(CommandContext<ServerCommandSource> ctx,
                                                                       SuggestionsBuilder builder) {
        for (String target : new String[]{"profile", "bags", "avatar", "all"}) {
            if (target.startsWith(builder.getRemaining().toLowerCase())) builder.suggest(target);
        }
        return builder.buildFuture();
    }

    /** data get/edit/delete map 的地图 ID 补全（含禁用地图，管理操作需要能定位到全部地图） */
    private static CompletableFuture<Suggestions> suggestAnyMapIds(CommandContext<ServerCommandSource> ctx,
                                                                   SuggestionsBuilder builder) {
        String remaining = stripQuote(builder.getRemaining()).toLowerCase();
        for (MapConfig map : ConfigManager.getInstance().getMaps()) {
            if (map.getId().toLowerCase().startsWith(remaining)) builder.suggest(map.getId());
        }
        return builder.buildFuture();
    }

    /** data get/edit map 的字段补全（同一字段集合，edit 侧不含只读限制——当前全部字段均可编辑） */
    private static CompletableFuture<Suggestions> suggestMapFields(CommandContext<ServerCommandSource> ctx,
                                                                   SuggestionsBuilder builder) {
        String remaining = builder.getRemaining().toLowerCase();
        for (String field : MAP_FIELDS) {
            if (field.startsWith(remaining)) builder.suggest(field);
        }
        return builder.buildFuture();
    }

    /** data get/edit global 的字段补全 */
    private static CompletableFuture<Suggestions> suggestGlobalFields(CommandContext<ServerCommandSource> ctx,
                                                                      SuggestionsBuilder builder) {
        for (String field : new String[]{"quicktimeout", "gear", "mvpmusicurl", "economy"}) {
            if (field.startsWith(builder.getRemaining().toLowerCase())) builder.suggest(field);
        }
        return builder.buildFuture();
    }

    /** debug match_info_hud 的开关值补全（t/f 及别名） */
    private static CompletableFuture<Suggestions> suggestDebugToggle(CommandContext<ServerCommandSource> ctx,
                                                                     SuggestionsBuilder builder) {
        String remaining = builder.getRemaining().toLowerCase();
        if ("true".startsWith(remaining)) builder.suggest("t");
        if ("false".startsWith(remaining)) builder.suggest("f");
        return builder.buildFuture();
    }

    /** debug get_logs 的日志类型补全：fatalerr / latest / all */
    private static CompletableFuture<Suggestions> suggestLogNames(CommandContext<ServerCommandSource> ctx,
                                                                  SuggestionsBuilder builder) {
        String remaining = builder.getRemaining().toLowerCase();
        for (String option : List.of("fatalerr", "latest", "all")) {
            if (option.startsWith(remaining)) builder.suggest(option);
        }
        return builder.buildFuture();
    }

    /** 带引号参数（StringArgumentType.string()）补全时剥掉前导引号再匹配 */
    private static String stripQuote(String remaining) {
        return remaining.startsWith("\"") ? remaining.substring(1) : remaining;
    }

    // ==================== 对局查询/管理 ====================

    /**
     * 【作用】/cssf match status：展示执行玩家当前对局详情（地图/队伍/阶段/比分/剩余时间），未在对局时提示其队列状态。
     * 【被谁使用】ModCommands 内部：registerMatch 挂接的命令执行体（仅玩家可用）。
     */
    private static int matchStatus(CommandContext<ServerCommandSource> context) {
        ServerPlayerEntity player = requirePlayer(context);
        if (player == null) return 0;

        UUID uuid = player.getUuid();
        MatchSession session = MatchManager.getInstance().getPlayerSession(uuid);

        if (session != null) {
            // 【作用】爆破图按当前攻防身份显示 T 方/CT 方，死亡竞赛图显示红队/蓝队
            String team = session.teamDisplayName(session.getPlayerTeam(uuid));
            String phase = switch (session.getPhase()) {
                case PREPARING -> LangUtil.trs("cssf.cmd.match.phase_preparing", session.getPrepCounter());
                case FIGHTING -> LangUtil.trs("cssf.cmd.match.phase_fighting");
                case ENDED -> LangUtil.trs("cssf.cmd.match.phase_ended");
                default -> LangUtil.trs("cssf.cmd.match.phase_idle");
            };
            player.sendMessage(Text.literal(
                    LangUtil.trs("cssf.cmd.match.status",
                            session.getMapName(), team, phase,
                            session.getRedKills(), session.getBlueKills(),
                            session.getRemainingSeconds() > 0
                                    ? LangUtil.trs("cssf.cmd.match.remaining", session.getRemainingSeconds()) : "")
            ), false);
            return 1;
        }

        if (QueueManager.getInstance().isInQueue(uuid)) {
            player.sendMessage(LangUtil.tr("cssf.cmd.match.in_queue_wait"), false);
            return 1;
        }

        player.sendMessage(LangUtil.tr("cssf.cmd.match.not_in_anything"), false);
        return 1;
    }

    /**
     * 【作用】/cssf match list：列出全部进行中对局（地图/红蓝人数/阶段/8 位短 ID），供管理员配合 forceend 使用。
     * 【被谁使用】ModCommands 内部：registerMatch 挂接的命令执行体。
     */
    private static int matchList(CommandContext<ServerCommandSource> context) {
        List<MatchSession> sessions = MatchManager.getInstance().getAllActiveSessions();

        if (sessions.isEmpty()) {
            context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.list_empty"));
            return 1;
        }

        context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.list_header"));
        for (MatchSession session : sessions) {
            String phase = switch (session.getPhase()) {
                case PREPARING -> LangUtil.trs("cssf.cmd.match.list_phase_preparing");
                case FIGHTING -> LangUtil.trs("cssf.cmd.match.list_phase_fighting");
                case ENDED -> LangUtil.trs("cssf.cmd.match.list_phase_ended");
                default -> LangUtil.trs("cssf.cmd.match.list_phase_idle");
            };
            // 【作用】爆破图按攻防身份显示 T/CT 人数；死亡竞赛图显示红/蓝人数
            int team1Count = session.getRedPlayers().size();
            int team2Count = session.getBluePlayers().size();
            String counts = session.isBombMode()
                    ? (session.isTTeam(1) ? "T:§e" + team1Count + " §7CT:§9" + team2Count
                            : "T:§e" + team2Count + " §7CT:§9" + team1Count)
                    : LangUtil.trs("cssf.cmd.match.counts_dm", team1Count, team2Count);
            String line = String.format("§f%s §7| %s §7| %s §7| ID: §f%s",
                    session.getMapName(),
                    counts,
                    phase,
                    session.getSessionId().substring(0, 8)
            );
            context.getSource().sendMessage(Text.literal(line));
        }
        return 1;
    }

    /**
     * 【作用】/cssf match forceend <ID>（OP≥2）：按完整或前缀匹配对局 ID 强制结束指定对局（前缀命中多个时列出让管理员细化）。
     * 【被谁使用】ModCommands 内部：registerMatch 挂接的命令执行体。
     */
    /**
     * 【作用】按命令参数 id 解析对局会话（精确 → 8 位前缀唯一匹配）；
     *         未找到/多义时已向命令源发送提示并返回 null（多义时列出候选短 ID）。
     * 【被谁使用】forceEndSession / forcePauseSession / forceResumeSession（match 子命令共用）。仅服务端。
     * 参数：context 命令上下文；sessionId 参数原文（完整 UUID 或 8 位短 ID 前缀）
     * 返回值：命中的会话；null=未找到或多义（提示已发送）
     */
    private static MatchSession resolveSessionByArg(CommandContext<ServerCommandSource> context, String sessionId) {
        MatchManager matchManager = MatchManager.getInstance();
        MatchSession session = matchManager.getSession(sessionId);

        // 精确查找失败时按前缀匹配（match list 仅展示前 8 位短 ID）
        if (session == null) {
            List<MatchSession> matched = new ArrayList<>();
            for (MatchSession s : matchManager.getAllActiveSessions()) {
                if (s.getSessionId().startsWith(sessionId)) {
                    matched.add(s);
                }
            }
            if (matched.size() == 1) {
                session = matched.get(0);
            } else if (matched.size() > 1) {
                context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.forceend_ambiguous", matched.size()));
                for (MatchSession s : matched) {
                    context.getSource().sendMessage(LangUtil.tr(
                            "cssf.cmd.match.forceend_candidate",
                            s.getMapName(), s.getSessionId().substring(0, 8)));
                }
                return null;
            }
        }

        if (session == null) {
            context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.session_not_found", sessionId));
        }
        return session;
    }

    private static int forceEndSession(CommandContext<ServerCommandSource> context) {
        MatchSession session = resolveSessionByArg(context, StringArgumentType.getString(context, "id"));
        if (session == null) return 0;
        if (session.getPhase() == MatchSession.GamePhase.ENDED) {
            context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.session_ended"));
            return 1;
        }

        MatchManager.getInstance().endMatch(session, LangUtil.trs("cssf.cmd.match.forceend_reason"), 0);
        context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.forceend_done",
                session.getSessionId().substring(0, 8)));
        return 1;
    }

    /**
     * 【作用】管理员强制不限时暂停对局（/cssf match pause <id>）：写入 FORCE 暂停原因
     *         （剩余秒数 -1，HUD 时间位显示 --:--），恢复走 /cssf match resume。
     * 【被谁使用】registerMatch（match pause 命令分发）。仅服务端。
     * 参数：context 命令上下文（含 id 参数）
     * 返回值：命令结果（1=成功 / 0=未执行）
     */
    private static int forcePauseSession(CommandContext<ServerCommandSource> context) {
        MatchSession session = resolveSessionByArg(context, StringArgumentType.getString(context, "id"));
        if (session == null) return 0;
        if (session.getPhase() == MatchSession.GamePhase.ENDED) {
            context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.session_ended"));
            return 1;
        }
        if (session.isPaused()) {
            context.getSource().sendMessage(LangUtil.tr("cssf.msg.pause.already_paused"));
            return 0;
        }

        PauseManager.getInstance().applyPause(session, MatchSession.PauseReason.FORCE, -1, 0);
        context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.pause_done",
                session.getSessionId().substring(0, 8)));
        return 1;
    }

    /**
     * 【作用】管理员恢复被暂停的对局（/cssf match resume <id>）：清空暂停状态并恢复对局推进。
     * 【被谁使用】registerMatch（match resume 命令分发）。仅服务端。
     * 参数：context 命令上下文（含 id 参数）
     * 返回值：命令结果（1=成功 / 0=未执行）
     */
    private static int forceResumeSession(CommandContext<ServerCommandSource> context) {
        MatchSession session = resolveSessionByArg(context, StringArgumentType.getString(context, "id"));
        if (session == null) return 0;
        if (!session.isPaused()) {
            context.getSource().sendMessage(LangUtil.tr("cssf.msg.pause.not_paused"));
            return 0;
        }

        PauseManager.getInstance().resume(session);
        context.getSource().sendMessage(LangUtil.tr("cssf.cmd.match.resume_done",
                session.getSessionId().substring(0, 8)));
        return 1;
    }
}
