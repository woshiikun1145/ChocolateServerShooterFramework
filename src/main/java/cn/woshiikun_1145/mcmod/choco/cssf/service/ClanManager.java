package cn.woshiikun_1145.mcmod.choco.cssf.service;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.data.Clan;
import cn.woshiikun_1145.mcmod.choco.cssf.network.NetworkHandler;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * 战队管理器：创建/加入/退出/解散/转让/踢人、查询与持久化。
 * 战队只影响匹配分队的偏好（同战队尽量同队、不同战队尽量不同队），
 * 不影响 KD、击杀、商店等任何其他功能。
 *
 * 持久化：config/cssf/data/clans.json，原子写盘（临时文件 + ATOMIC_MOVE）；
 * 加载失败（JsonParseException/IOException）时置 loadFailed，拒绝一切变更且绝不覆盖用户文件。
 *
 * 【被谁使用】NetworkHandler（处理玩家战队操作 payload、徽标分片下发、进服刷新成员显示名）、
 * QuickMatchEngine / QueueManager（匹配分队偏好、队列列表展示）、ModCommands（管理员战队命令）；
 * 静态工具 isBadgeUrl/validateBadge 与徽标常量还被客户端 ClanTabPanel、BadgeCache、UrlImageCache 引用。
 * 全部仅服务端逻辑。
 */
public class ClanManager {

    public static final int MAX_NAME_LENGTH = 128;
    public static final int MAX_ABBR_LENGTH = 10;
    /** 徽标解码后大小上限（48KiB）：防止超大徽标分片下发挤爆服务器带宽（仅对 base64 徽标生效；URL 徽标不限大小，由客户端自行下载，不占服务器带宽） */
    public static final int MAX_BADGE_BYTES = 48 * 1024;
    /** 徽标 base64 字符数上限 = 48KiB 解码后的 base64 长度（预过滤；精确校验见 validateBadge） */
    public static final int MAX_BADGE_LENGTH = ((MAX_BADGE_BYTES + 2) / 3) * 4;
    /** 随机展示的战队数量（队列/战队页列表） */
    public static final int RANDOM_LIST_SIZE = 10;

    /** 缩写字符集：仅限中日韩文字、英文、数字（用户指定） */
    private static final String ABBR_PATTERN = "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}a-zA-Z0-9]+";

    /*
    此方法用于返回战队数据文件损坏时的统一错误提示（经 lang 翻译键加载，不做静态缓存）
    调用方：本类 create/join/leave/disband/deleteByAdmin/overwriteByAdmin/transfer/edit/kick/
            adminSetBadge/adminSetMemberLimit/adminSetLeader/adminSetAbbr/adminRename 等校验入口（loadFailed 为 true 时）
    参数：无
    返回值：错误提示字符串
    */
    private static String loadFailedMsg() {
        return LangUtil.trs("cssf.msg.clan.load_failed");
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static ClanManager instance;

    /** key: 战队名小写 */
    private final Map<String, Clan> clansByName = new HashMap<>();
    /** key: 战队缩写小写 */
    private final Map<String, Clan> clansByAbbr = new HashMap<>();
    /** key: 成员 uuid */
    private final Map<UUID, Clan> clanByMember = new HashMap<>();
    private boolean loadFailed = false;

    private ClanManager() {
        load();
    }

    // 单例入口：首次调用时触发 load() 从磁盘加载战队数据
    public static ClanManager getInstance() {
        if (instance == null) {
            instance = new ClanManager();
        }
        return instance;
    }

    // 数据文件路径：config/cssf/data/clans.json
    private Path dataFile() {
        return FabricLoaderHolder.configDir().resolve("cssf").resolve("data").resolve("clans.json");
    }

    // ==================== 查询 ====================

    /**
     * 【作用】查询玩家所在战队（未加入返回 null）。
     * 【被谁使用】QuickMatchEngine（分队偏好）、QueueManager（队列列表展示战队标记）、
     *           NetworkHandler（登录/同步时推送玩家的战队信息）。仅服务端。
     */
    public Clan getClanByPlayer(UUID uuid) {
        return clanByMember.get(uuid);
    }

    /**
     * 【作用】按战队名（不区分大小写）查询战队。
     * 【被谁使用】ModCommands（管理员查询战队）、join（加入战队前查找目标）。仅服务端。
     */
    public Clan getClan(String name) {
        return name == null ? null : clansByName.get(name.toLowerCase());
    }

    /** 按徽标内容 id 反查战队（客户端徽标缓存缺失请求用）；战队数量少，直接遍历 */
    public Clan getClanByBadgeId(String badgeId) {
        if (badgeId == null || badgeId.isEmpty()) return null;
        for (Clan clan : clansByName.values()) {
            if (clan.getBadgeId().equals(badgeId)) return clan;
        }
        return null;
    }

    /** 全部战队名（/cssf data 命令 Tab 补全用） */
    public List<String> getAllClanNames() {
        List<String> names = new ArrayList<>();
        for (Clan clan : clansByName.values()) {
            names.add(clan.getName());
        }
        return names;
    }

    /** 全部战队对象（NetworkHandler 构建战队名提示快照 clan_hints 用）
     * 【被谁使用】NetworkHandler#buildClanHintsJson。仅服务端。 */
    public List<Clan> getAllClans() {
        return new ArrayList<>(clansByName.values());
    }

    /** 随机取 N 个战队（列表页“只随机展示10条”）
     * 【被谁使用】NetworkHandler（客户端战队列表页请求且无搜索词时随机展示）。仅服务端。 */
    public List<Clan> getRandomClans() {
        List<Clan> all = new ArrayList<>(clansByName.values());
        Collections.shuffle(all, new Random());
        return all.subList(0, Math.min(RANDOM_LIST_SIZE, all.size()));
    }

    /** 搜索：完整/部分匹配战队名称、缩写、队长名（不区分大小写）
     * 【被谁使用】NetworkHandler（客户端战队列表页搜索请求）。仅服务端。 */
    public List<Clan> search(String query) {
        String q = query == null ? "" : query.trim().toLowerCase();
        List<Clan> result = new ArrayList<>();
        if (q.isEmpty()) return result;
        for (Clan clan : clansByName.values()) {
            if (clan.getName().toLowerCase().contains(q)
                    || clan.getAbbreviation().toLowerCase().contains(q)
                    || leaderOrMemberNameContains(clan, q)) {
                result.add(clan);
            }
        }
        return result;
    }

    private boolean leaderOrMemberNameContains(Clan clan, String q) {
        for (Clan.Member m : clan.getMembers()) {
            if (m.getName() != null && m.getName().toLowerCase().contains(q)) return true;
        }
        return false;
    }

    // ==================== 徽标校验 ====================

    /** 徽标是否为图片 URL（http/https 开头）：URL 徽标由客户端自行下载，不占服务器带宽
     * 【被谁使用】服务端 NetworkHandler/ModCommands 与客户端 ClanTabPanel、BadgeCache、UrlImageCache
     *           （判断徽标走 URL 还是 base64 分支）。服务端与客户端通用。 */
    public static boolean isBadgeUrl(String badge) {
        return badge != null && (badge.startsWith("http://") || badge.startsWith("https://"));
    }

    /**
     * 校验徽标内容：URL 不限大小（由各客户端自行下载）；base64 解码后 ≤ MAX_BADGE_BYTES（48KiB）。
     * 返回 null 表示通过，否则返回可直接发给玩家的错误消息（客户端对话框复用同一规则）。
     * 【被谁使用】服务端 create/edit 创建与编辑校验；客户端 ClanTabPanel（创建/编辑对话框提交前预校验，
     *           与服务端保持同一规则）。
     */
    public static String validateBadge(String badge) {
        if (badge == null || badge.isEmpty()) return null;
        if (isBadgeUrl(badge)) {
            return null;
        }
        if (badge.length() > MAX_BADGE_LENGTH) {
            return oversizedMessage();
        }
        // 精确校验：剥掉 data URI 前缀与空白后按 base64 解码，比较解码字节数
        String s = badge.trim();
        int comma = s.indexOf(',');
        if (s.startsWith("data:") && comma > 0) s = s.substring(comma + 1);
        byte[] decoded;
        try {
            decoded = java.util.Base64.getMimeDecoder().decode(s.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            return LangUtil.trs("cssf.msg.clan.badge_invalid");
        }
        if (decoded.length > MAX_BADGE_BYTES) return oversizedMessage();
        return null;
    }

    private static String oversizedMessage() {
        return LangUtil.trs("cssf.msg.clan.badge_too_large", MAX_BADGE_BYTES / 1024);
    }

    /** 战队名称校验（非空/长度/禁用字符）；通过返回 null，否则返回可直接发给玩家的错误消息 */
    private static String validateClanName(String name) {
        if (name.isEmpty()) return LangUtil.trs("cssf.msg.clan.name_empty");
        if (name.length() > MAX_NAME_LENGTH) return LangUtil.trs("cssf.msg.clan.name_too_long", MAX_NAME_LENGTH);
        if (name.contains("§")) return LangUtil.trs("cssf.msg.clan.name_format_char");
        return null;
    }

    /** 战队缩写校验（非空/长度/字符集）；通过返回 null，否则返回可直接发给玩家的错误消息 */
    private static String validateAbbr(String abbr) {
        if (abbr.isEmpty()) return LangUtil.trs("cssf.msg.clan.abbr_empty");
        if (abbr.length() > MAX_ABBR_LENGTH) return LangUtil.trs("cssf.msg.clan.abbr_too_long", MAX_ABBR_LENGTH);
        if (!abbr.matches(ABBR_PATTERN)) return LangUtil.trs("cssf.msg.clan.abbr_charset");
        return null;
    }

    // ==================== 操作 ====================

    /** 创建战队；成功返回 null，失败返回错误消息
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 CREATE 操作）。仅服务端。 */
    public String create(ServerPlayerEntity player, String name, String abbr, String badge, int memberLimit) {
        if (loadFailed) return loadFailedMsg();
        UUID uuid = player.getUuid();
        if (clanByMember.containsKey(uuid)) return "POPUP:" + LangUtil.trs("cssf.msg.clan.already_in_clan_create");
        name = name == null ? "" : name.trim();
        abbr = abbr == null ? "" : abbr.trim();
        String nameError = validateClanName(name);
        if (nameError != null) return nameError;
        String abbrError = validateAbbr(abbr);
        if (abbrError != null) return abbrError;
        String badgeError = validateBadge(badge);
        if (badgeError != null) return badgeError;
        if (memberLimit < 0) return LangUtil.trs("cssf.msg.clan.limit_negative");
        String nameKey = name.toLowerCase();
        String abbrKey = abbr.toLowerCase();
        if (clansByName.containsKey(nameKey)) return LangUtil.trs("cssf.msg.clan.name_exists");
        if (clansByAbbr.containsKey(abbrKey)) return "POPUP:" + LangUtil.trs("cssf.msg.clan.abbr_exists");

        Clan clan = new Clan();
        clan.name = name;
        clan.abbreviation = abbr;
        clan.setBadgeBase64(badge == null ? "" : badge);
        clan.leader = uuid.toString();
        clan.memberLimit = memberLimit;
        clan.createdAt = System.currentTimeMillis();
        clan.members.add(new Clan.Member(uuid.toString(), player.getName().getString()));

        clansByName.put(nameKey, clan);
        clansByAbbr.put(abbrKey, clan);
        clanByMember.put(uuid, clan);
        save();
        NetworkHandler.sendClanMineTo(uuid);
        return null;
    }

    /** 加入战队（受成员上限约束）；成功返回 null，失败返回错误消息
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 JOIN 操作）。仅服务端。 */
    public String join(ServerPlayerEntity player, String clanName) {
        if (loadFailed) return loadFailedMsg();
        UUID uuid = player.getUuid();
        if (clanByMember.containsKey(uuid)) return "POPUP:" + LangUtil.trs("cssf.msg.clan.already_in_clan_join");
        Clan clan = getClan(clanName);
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_exists");
        if (clan.isFull()) return LangUtil.trs("cssf.msg.clan.full", clan.members.size(), clan.memberLimit);
        clan.members.add(new Clan.Member(uuid.toString(), player.getName().getString()));
        clanByMember.put(uuid, clan);
        save();
        pushMineToClan(clan);
        return null;
    }

    /** 退出战队：队长退出自动转让给最早加入的成员（仅剩队长时解散）
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 LEAVE 操作）。仅服务端。 */
    public String leave(ServerPlayerEntity player) {
        if (loadFailed) return loadFailedMsg();
        UUID uuid = player.getUuid();
        Clan clan = clanByMember.get(uuid);
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_in_clan");
        boolean isLeader = clan.leader.equals(uuid.toString());
        if (isLeader && clan.members.size() > 1) {
            // 自动转让给最早加入的其他成员（members[0] 为队长，取下一个）
            Clan.Member next = clan.members.get(1);
            transferTo(clan, next);
            notifyMemberOnline(clan, next, LangUtil.trs("cssf.msg.clan.leader_auto", clan.name));
        }
        removeMember(clan, uuid);
        if (clan.members.isEmpty()) {
            removeClan(clan);
            Cssf.LOGGER.info("[CSSF - ClanManager] Clan {} disbanded (last member left)", clan.name);
        } else {
            save();
        }
        pushMineToClan(clan);
        return null;
    }

    /** 解散战队（仅队长）
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 DISBAND 操作）。仅服务端。 */
    public String disband(ServerPlayerEntity player) {
        if (loadFailed) return loadFailedMsg();
        Clan clan = clanByMember.get(player.getUuid());
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_in_clan");
        if (!clan.leader.equals(player.getUuid().toString())) return LangUtil.trs("cssf.msg.clan.only_leader_disband");
        notifyAllOnline(clan, LangUtil.trs("cssf.msg.clan.disbanded_by_leader", clan.name));
        removeClan(clan);
        save();
        pushMineToClan(clan);
        return null;
    }

    /**
     * 【作用】管理员删除战队（/cssf data delete clan）：与队长解散同流程——通知在线成员、
     *         清除名称/缩写/成员三索引、落盘、向成员客户端推送最新 MINE（收到 inClan:false）。
     * 【被谁使用】ModCommands（/cssf data delete clan 命令）。仅服务端。
     * @return null 表示成功；否则为可直接发给玩家的错误消息
     */
    public String deleteByAdmin(String clanName) {
        if (loadFailed) return loadFailedMsg();
        Clan clan = getClan(clanName);
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_found_admin", clanName);
        notifyAllOnline(clan, LangUtil.trs("cssf.msg.clan.deleted_by_admin", clan.name));
        removeClan(clan);
        pushMineToClan(clan);
        Cssf.LOGGER.info("[CSSF - ClanManager] Clan {} deleted by admin", clan.name);
        return null;
    }

    /**
     * 【作用】管理员强行创建战队（/cssf data create clan）：跳过入队限制，直接生成指定名称/缩写
     *         的战队档案；可选指定队长（在线/离线均可）。名称或缩写已存在时拒绝。
     * 【被谁使用】ModCommands（/cssf data create clan 命令）。仅服务端。
     * @return null 表示成功；否则为可直接发给玩家的错误消息
     */
    public String createByAdmin(String name, String abbr, UUID leaderUuid, String leaderName) {
        if (loadFailed) return loadFailedMsg();
        name = name == null ? "" : name.trim();
        abbr = abbr == null ? "" : abbr.trim();
        String nameError = validateClanName(name);
        if (nameError != null) return nameError;
        String abbrError = validateAbbr(abbr);
        if (abbrError != null) return abbrError;
        if (clansByName.containsKey(name.toLowerCase())) return LangUtil.trs("cssf.msg.clan.name_exists");
        if (clansByAbbr.containsKey(abbr.toLowerCase())) return LangUtil.trs("cssf.msg.clan.abbr_exists");
        if (leaderUuid != null && clanByMember.containsKey(leaderUuid)) {
            return LangUtil.trs("cssf.msg.clan.leader_in_other_clan_create");
        }
        Clan clan = buildClan(name, abbr, leaderUuid, leaderName);
        registerClan(clan);
        save();
        if (leaderUuid != null) NetworkHandler.sendClanMineTo(leaderUuid);
        pushMineToClan(clan);
        Cssf.LOGGER.info("[CSSF - ClanManager] Clan {} created by admin (leader={})", name, leaderName);
        return null;
    }

    /**
     * 【作用】管理员强行覆盖战队档案（/cssf data cover clan）：已存在则清除名称/缩写/成员索引后
     *         以全新档案重建（成员、徽标、创建时间等全部重置），不存在则直接创建。
     * 【被谁使用】ModCommands（/cssf data cover clan 命令）。仅服务端。
     * @return null 表示成功；否则为可直接发给玩家的错误消息
     */
    public String overwriteByAdmin(String name, String abbr, UUID leaderUuid, String leaderName) {
        if (loadFailed) return loadFailedMsg();
        name = name == null ? "" : name.trim();
        abbr = abbr == null ? "" : abbr.trim();
        String nameError = validateClanName(name);
        if (nameError != null) return nameError;
        String abbrError = validateAbbr(abbr);
        if (abbrError != null) return abbrError;

        Clan existing = getClan(name);
        if (leaderUuid != null) {
            Clan current = clanByMember.get(leaderUuid);
            if (current != null && current != existing) {
                return LangUtil.trs("cssf.msg.clan.leader_in_other_clan_set");
            }
        }
        Clan byAbbr = clansByAbbr.get(abbr.toLowerCase());
        if (byAbbr != null && byAbbr != existing) return LangUtil.trs("cssf.msg.clan.abbr_exists");

        if (existing != null) {
            notifyAllOnline(existing, LangUtil.trs("cssf.msg.clan.overwritten_by_admin", existing.name));
            removeClan(existing);
            pushMineToClan(existing);
        }
        Clan clan = buildClan(name, abbr, leaderUuid, leaderName);
        registerClan(clan);
        save();
        if (leaderUuid != null) NetworkHandler.sendClanMineTo(leaderUuid);
        pushMineToClan(clan);
        Cssf.LOGGER.info("[CSSF - ClanManager] Clan {} overwritten by admin (leader={})", name, leaderName);
        return null;
    }

    /** 构造一个全新战队档案（不落盘、不建索引） */
    private Clan buildClan(String name, String abbr, UUID leaderUuid, String leaderName) {
        Clan clan = new Clan();
        clan.name = name;
        clan.abbreviation = abbr;
        clan.setBadgeBase64("");
        clan.leader = leaderUuid == null ? "" : leaderUuid.toString();
        clan.memberLimit = 0;
        clan.createdAt = System.currentTimeMillis();
        if (leaderUuid != null) {
            clan.members.add(new Clan.Member(leaderUuid.toString(), leaderName == null ? "" : leaderName));
        }
        return clan;
    }

    /** 把新战队登记进名称/缩写/成员三个索引（不含落盘） */
    private void registerClan(Clan clan) {
        clansByName.put(clan.name.toLowerCase(), clan);
        clansByAbbr.put(clan.abbreviation.toLowerCase(), clan);
        for (Clan.Member m : clan.members) {
            try {
                clanByMember.put(UUID.fromString(m.getUuid()), clan);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    /** 转让队长（仅队长，目标须为战队成员）
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 TRANSFER 操作）。仅服务端。 */
    public String transfer(ServerPlayerEntity player, String targetName) {
        if (loadFailed) return loadFailedMsg();
        Clan clan = clanByMember.get(player.getUuid());
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_in_clan");
        if (!clan.leader.equals(player.getUuid().toString())) return LangUtil.trs("cssf.msg.clan.only_leader_transfer");
        Clan.Member target = findMemberByName(clan, targetName);
        if (target == null) return LangUtil.trs("cssf.msg.clan.target_not_member");
        if (target.getUuid().equals(player.getUuid().toString())) return LangUtil.trs("cssf.msg.clan.already_leader");
        transferTo(clan, target);
        save();
        notifyMemberOnline(clan, target, LangUtil.trs("cssf.msg.clan.leader_promoted", clan.name));
        pushMineToClan(clan);
        return null;
    }

    /**
     * 编辑战队信息（仅队长）：四项全部可改；名称/缩写唯一性校验排除自身；
     * 成员上限允许改小到低于当前人数（不踢人，仅影响后续加入）。
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 EDIT 操作）。仅服务端。
     */
    public String edit(ServerPlayerEntity player, String name, String abbr, String badge, int memberLimit) {
        if (loadFailed) return loadFailedMsg();
        Clan clan = clanByMember.get(player.getUuid());
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_in_clan");
        if (!clan.leader.equals(player.getUuid().toString())) return LangUtil.trs("cssf.msg.clan.only_leader_edit");
        name = name == null ? "" : name.trim();
        abbr = abbr == null ? "" : abbr.trim();
        String nameError = validateClanName(name);
        if (nameError != null) return nameError;
        String abbrError = validateAbbr(abbr);
        if (abbrError != null) return abbrError;
        String badgeError = validateBadge(badge);
        if (badgeError != null) return badgeError;
        if (memberLimit < 0) return LangUtil.trs("cssf.msg.clan.limit_negative");
        // 唯一性校验（排除自身）
        Clan byName = clansByName.get(name.toLowerCase());
        if (byName != null && byName != clan) return LangUtil.trs("cssf.msg.clan.name_exists");
        Clan byAbbr = clansByAbbr.get(abbr.toLowerCase());
        if (byAbbr != null && byAbbr != clan) return "POPUP:" + LangUtil.trs("cssf.msg.clan.abbr_exists");

        // 名称/缩写变更需同步重建索引键
        if (!clan.name.equalsIgnoreCase(name)) {
            clansByName.remove(clan.name.toLowerCase());
            clansByName.put(name.toLowerCase(), clan);
        }
        if (!clan.abbreviation.equalsIgnoreCase(abbr)) {
            clansByAbbr.remove(clan.abbreviation.toLowerCase());
            clansByAbbr.put(abbr.toLowerCase(), clan);
        }
        clan.name = name;
        clan.abbreviation = abbr;
        clan.setBadgeBase64(badge == null ? "" : badge);
        clan.memberLimit = memberLimit;
        save();
        pushMineToClan(clan);
        return null;
    }

    /** 踢出成员（仅队长，支持按名踢出离线成员）
     * 【被谁使用】NetworkHandler（处理客户端 ClanActionPayload 的 KICK 操作）。仅服务端。 */
    public String kick(ServerPlayerEntity player, String targetName) {
        if (loadFailed) return loadFailedMsg();
        Clan clan = clanByMember.get(player.getUuid());
        if (clan == null) return LangUtil.trs("cssf.msg.clan.not_in_clan");
        if (!clan.leader.equals(player.getUuid().toString())) return LangUtil.trs("cssf.msg.clan.only_leader_kick");
        Clan.Member target = findMemberByName(clan, targetName);
        if (target == null) return LangUtil.trs("cssf.msg.clan.target_not_member");
        if (target.getUuid().equals(player.getUuid().toString())) return LangUtil.trs("cssf.msg.clan.kick_self_denied");
        removeMember(clan, UUID.fromString(target.getUuid()));
        save();
        notifyMemberOnline(clan, target, LangUtil.trs("cssf.msg.clan.kicked_notice", clan.name));
        pushMineToClan(clan);
        return null;
    }

    // ==================== 管理员命令支持（/cssf data get/edit clan） ====================

    /**
     * 管理员重命名战队：唯一性校验并重建名称索引；成功返回 null，失败返回错误消息。
     * 【被谁使用】ModCommands（/cssf data edit clan name 命令）。仅服务端。
     */
    public String adminRename(Clan clan, String newName) {
        if (loadFailed) return loadFailedMsg();
        newName = newName == null ? "" : newName.trim();
        String err = validateClanName(newName);
        if (err != null) return err;
        Clan byName = clansByName.get(newName.toLowerCase());
        if (byName != null && byName != clan) return LangUtil.trs("cssf.msg.clan.name_exists");
        clansByName.remove(clan.name.toLowerCase());
        clan.name = newName;
        clansByName.put(newName.toLowerCase(), clan);
        save();
        pushMineToClan(clan);
        return null;
    }

    /** 管理员改战队缩写：唯一性校验并重建缩写索引；成功返回 null，失败返回错误消息
     * 【被谁使用】ModCommands（/cssf data edit clan abbr 命令）。仅服务端。 */
    public String adminSetAbbr(Clan clan, String abbr) {
        if (loadFailed) return loadFailedMsg();
        abbr = abbr == null ? "" : abbr.trim();
        String err = validateAbbr(abbr);
        if (err != null) return err;
        Clan byAbbr = clansByAbbr.get(abbr.toLowerCase());
        if (byAbbr != null && byAbbr != clan) return "POPUP:" + LangUtil.trs("cssf.msg.clan.abbr_exists");
        clansByAbbr.remove(clan.abbreviation.toLowerCase());
        clan.abbreviation = abbr;
        clansByAbbr.put(abbr.toLowerCase(), clan);
        save();
        pushMineToClan(clan);
        return null;
    }

    /** 管理员改成员上限（允许改小到低于当前人数，不踢人，仅影响后续加入）；成功返回 null
     * 【被谁使用】ModCommands（/cssf data edit clan limit 命令）。仅服务端。 */
    public String adminSetMemberLimit(Clan clan, int limit) {
        if (loadFailed) return loadFailedMsg();
        if (limit < 0) return LangUtil.trs("cssf.msg.clan.limit_negative");
        clan.memberLimit = limit;
        save();
        pushMineToClan(clan);
        return null;
    }

    /**
     * 【作用】管理员改战队徽标：支持 URL（http/https 开头）、base64（复用 validateBadge，
     *         ≤48KiB；游戏内聊天命令有 256 字符上限，超长 base64 需经服务器控制台输入）、
     *         以及 clear/空串清空徽标；成员客户端自动收到最新 MINE（含新徽标分片按需下发）。
     * 【被谁使用】ModCommands（/cssf data edit clan badge 命令）。仅服务端。
     */
    public String adminSetBadge(Clan clan, String value) {
        if (loadFailed) return loadFailedMsg();
        value = value == null ? "" : value.trim();
        if (value.isEmpty() || value.equalsIgnoreCase("clear")) {
            clan.setBadgeBase64("");
            save();
            pushMineToClan(clan);
            return null;
        }
        String err = validateBadge(value);
        if (err != null) return err;
        clan.setBadgeBase64(value);
        save();
        pushMineToClan(clan);
        return null;
    }

    /** 管理员转让队长：目标须为战队成员（支持离线成员，按最近可见名匹配）；成功返回 null
     * 【被谁使用】ModCommands（/cssf data edit clan leader 命令）。仅服务端。 */
    public String adminSetLeader(Clan clan, String memberName) {
        if (loadFailed) return loadFailedMsg();
        Clan.Member target = findMemberByName(clan, memberName);
        if (target == null) return LangUtil.trs("cssf.msg.clan.target_not_member");
        if (target.getUuid().equals(clan.leader)) return LangUtil.trs("cssf.msg.clan.target_already_leader");
        transferTo(clan, target);
        save();
        notifyMemberOnline(clan, target, LangUtil.trs("cssf.msg.clan.leader_promoted_admin", clan.name));
        pushMineToClan(clan);
        return null;
    }

    /** 玩家名更新（上线时刷新成员显示名）
     * 【被谁使用】NetworkHandler（玩家进服事件处理中调用，保证离线成员名最新）。仅服务端。 */
    public void updateMemberName(UUID uuid, String name) {
        Clan clan = clanByMember.get(uuid);
        if (clan == null) return;
        for (Clan.Member m : clan.members) {
            if (m.getUuid().equals(uuid.toString())) {
                m.setName(name);
                return;
            }
        }
    }

    // ==================== 内部工具 ====================

    /**
     * 战队发生变化：向全体在线成员推送最新 MINE 状态（事件驱动，替代客户端轮询），
     * 并向队列状态订阅者重推快照——队列快照的 clan 行（inClan/名称/成员排队明细）依赖战队数据，
     * 若只推 MINE，"先匹配后入队/退队"的玩家队列页会一直显示旧战队状态（如"你还没有加入战队"）。
     */
    private void pushMineToClan(Clan clan) {
        for (Clan.Member m : clan.members) {
            try {
                NetworkHandler.sendClanMineTo(UUID.fromString(m.getUuid()));
            } catch (IllegalArgumentException ignored) {
            }
        }
        // 战队成员/信息变化影响队列快照内容，向所有订阅者（打开队列页的玩家）重推最新快照
        NetworkHandler.pushQueueStatusToSubscribers();
    }

    // 【作用】将队长移交给指定成员，并把新队长移到成员列表首位
    private void transferTo(Clan clan, Clan.Member newLeader) {
        clan.leader = newLeader.getUuid();
        // 队长移到成员列表首位（保持"最早加入在前"的次序语义）
        clan.members.remove(newLeader);
        clan.members.add(0, newLeader);
    }

    // 【作用】按显示名（不区分大小写）在战队内查找成员，支持离线成员
    private Clan.Member findMemberByName(Clan clan, String name) {
        if (name == null) return null;
        String n = name.trim();
        for (Clan.Member m : clan.members) {
            if (m.getName() != null && m.getName().equalsIgnoreCase(n)) return m;
        }
        return null;
    }

    // 【作用】从战队成员列表与成员索引中移除指定玩家
    private void removeMember(Clan clan, UUID uuid) {
        clan.members.removeIf(m -> m.getUuid().equals(uuid.toString()));
        clanByMember.remove(uuid);
    }

    // 【作用】从三个索引（名称/缩写/成员）中彻底清除战队并落盘
    private void removeClan(Clan clan) {
        clansByName.remove(clan.name.toLowerCase());
        clansByAbbr.remove(clan.abbreviation.toLowerCase());
        for (Clan.Member m : clan.members) {
            clanByMember.remove(UUID.fromString(m.getUuid()));
        }
        save();
    }

    // 【作用】向战队全体在线成员发送系统消息（离线成员跳过）
    private void notifyAllOnline(Clan clan, String message) {
        for (Clan.Member m : clan.members) {
            ServerPlayerEntity p = findOnlinePlayer(m);
            if (p != null) p.sendMessage(Text.literal(message), false);
        }
    }

    // 【作用】向单个成员发消息（仅在线时）
    private void notifyMemberOnline(Clan clan, Clan.Member member, String message) {
        ServerPlayerEntity p = findOnlinePlayer(member);
        if (p != null) p.sendMessage(Text.literal(message), false);
    }

    // 【作用】按 UUID 查找在线玩家实体，离线或 UUID 非法返回 null
    private ServerPlayerEntity findOnlinePlayer(Clan.Member member) {
        try {
            var server = Cssf.getServer();
            if (server == null) return null;
            return server.getPlayerManager().getPlayer(UUID.fromString(member.getUuid()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ==================== 持久化（原子写盘） ====================

    // 【作用】启动时从 clans.json 加载全部战队并重建三个索引；解析失败置 loadFailed 禁用战队系统
    private void load() {
        Path file = dataFile();
        if (!Files.exists(file)) return;
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Clan[] arr = GSON.fromJson(reader, Clan[].class);
            if (arr == null) return;
            for (Clan clan : arr) {
                if (clan == null || clan.name == null || clan.abbreviation == null || clan.members == null) continue;
                if (clan.leader == null) continue;
                if (clansByName.containsKey(clan.name.toLowerCase())) continue;
                // 剔除 null 成员与缺失 uuid 的坏条目（UUID.fromString(null) 抛 NPE 而非 IllegalArgumentException，
                // 且残留列表会令 removeMember 等 removeIf 操作 NPE）
                clan.members.removeIf(m -> m == null || m.getUuid() == null);
                clansByName.put(clan.name.toLowerCase(), clan);
                clansByAbbr.put(clan.abbreviation.toLowerCase(), clan);
                for (Clan.Member m : clan.members) {
                    try {
                        clanByMember.put(UUID.fromString(m.getUuid()), clan);
                    } catch (IllegalArgumentException ignored) {
                        // 坏条目跳过，不拖垮整个文件
                    }
                }
            }
            Cssf.LOGGER.info("[CSSF - ClanManager] Loaded {} clans", clansByName.size());
        } catch (JsonParseException | IOException | DirectoryIteratorException e) {
            loadFailed = true;
            Cssf.LOGGER.error("[CSSF - ClanManager] Failed to load clans.json - clan system disabled until file is fixed", e);
        }
    }

    // 【作用】把全部战队原子写盘（先写 .tmp 再 ATOMIC_MOVE 替换，崩溃不产生半写文件）
    // 【修改】异常捕获扩为 IOException | RuntimeException：GSON.toJson 抛 JsonIOException
    //        （RuntimeException）——此前只捕 IOException，异常上抛会中断战队变更调用链
    //        （命令报错、对局结算中断）；与 InventoryManager.saveBags 同口径兜底
    private void save() {
        if (loadFailed) return; // 加载失败绝不覆盖用户文件
        Path file = dataFile();
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(new ArrayList<>(clansByName.values()), writer);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            // 战队数据已变更：广播最新"战队名→成员名"提示快照，刷新客户端 Tab 补全缓存
            NetworkHandler.broadcastClanHints();
        } catch (IOException | RuntimeException e) {
            Cssf.LOGGER.error("[CSSF - ClanManager] Failed to save clans.json", e);
        }
    }

    /** 延迟持有 FabricLoader 配置目录（避免本类静态依赖顺序问题） */
    private static final class FabricLoaderHolder {
        static Path configDir() {
            return net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir();
        }
    }
}
