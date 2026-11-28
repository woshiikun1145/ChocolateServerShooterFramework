package cn.woshiikun_1145.mcmod.choco.cssf.config;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.util.BlockPosAdapter;
import cn.woshiikun_1145.mcmod.choco.cssf.util.GearSlots;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.math.BlockPos;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 配置管理器 - 仅服务端
 * 管理 maps.json 和 global.json
 * 【作用】加载/保存/更新全部配置：地图列表（出生点、边界、胜负规则、商店商品、
 *         config/cssf/configs/maps.json）与全局配置（默认装备、快超时等，global.json）。
 *         读写用 ReentrantReadWriteLock 保护；加载失败保留内存配置，绝不回写覆盖用户文件。
 * 【被谁使用】Cssf（启动 load）、ModCommands（/cssf reload）、NetworkHandler（配置界面下发
 *           buildConfigJson、客户端提交保存 updateMap/removeMap/updateGlobalConfig）、
 *           MatchManager / QueueManager / QuickMatchEngine（读地图配置）、
 *           VoteManager / EquipmentManager（踢人冷却、商店商品、全局装备）。仅服务端。
 */
public class ConfigManager {
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .serializeNulls()
            .registerTypeAdapter(BlockPos.class, new BlockPosAdapter())
            .create();

    private static ConfigManager instance;

    private final Path configDir;
    private final Path mapsPath;
    private final Path globalPath;

    private List<MapConfig> maps;
    private GlobalConfig globalConfig;

    /** 配置版本号：任何配置变更（加载/更新/删除/重载）时递增，
     *  供 NetworkHandler 判断"核心配置 JSON+哈希"缓存是否需要重建（哈希握手省带宽用） */
    private volatile long configVersion = 0;

    /** 读写锁：地图/全局配置的读（getMaps/getMap 等，tick 高频）与写（加载/保存/更新）互斥 */
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private ConfigManager() {
        Path configRoot = FabricLoader.getInstance().getConfigDir();
        this.configDir = configRoot.resolve("cssf/configs");
        this.mapsPath = configDir.resolve("maps.json");
        this.globalPath = configDir.resolve("global.json");

        this.maps = new ArrayList<>();
        this.globalConfig = new GlobalConfig();

        try {
            Files.createDirectories(configDir);
        } catch (IOException e) {
            Cssf.LOGGER.error("[CSSF - ConfigManager] Failed to create config directory", e);
        }
    }

    // 单例入口（懒加载）
    public static ConfigManager getInstance() {
        if (instance == null) {
            instance = new ConfigManager();
        }
        return instance;
    }

    /**
     * 加载所有配置
     * 【被谁使用】Cssf（服务器启动时调用一次）。仅服务端。
     */
    public void load() {
        lock.writeLock().lock();
        try {
            loadMaps();
            loadGlobal();
            configVersion++;
            Cssf.LOGGER.info("[CSSF - ConfigManager] Loaded {} maps and global config", maps.size());
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 保存所有配置
     * 【被谁使用】当前项目内暂无外部调用方（预留的全量保存入口；实际写盘走 saveMaps/saveGlobal）。
     */
    public void save() {
        lock.writeLock().lock();
        try {
            saveMaps();
            saveGlobal();
            Cssf.LOGGER.info("[CSSF - ConfigManager] Saved all configurations");
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ========== Maps ==========

    // 【作用】从 maps.json 加载地图列表：逐条跳过 null/无 id 条目，兼容旧版 minPlayers 字段迁移；
    //        文件不存在则创建默认地图；加载失败保留内存配置不回写
    private void loadMaps() {
        if (!Files.exists(mapsPath)) {
            Cssf.LOGGER.info("[CSSF - ConfigManager] maps.json not found, creating default...");
            createDefaultMaps();
            saveMaps();
            return;
        }

        try (Reader reader = new InputStreamReader(Files.newInputStream(mapsPath), StandardCharsets.UTF_8)) {
            JsonArray arr = GSON.fromJson(reader, JsonArray.class);
            if (arr != null) {
                // 逐条跳过 null（坏坐标被 BlockPosAdapter 置 null）或无效条目，
                // 绝不让单条坏数据导致整个文件加载失败后被空配置回写
                List<MapConfig> valid = new ArrayList<>(arr.size());
                for (int i = 0; i < arr.size(); i++) {
                    JsonElement el = arr.get(i);
                    MapConfig map = (el == null) ? null : GSON.fromJson(el, MapConfig.class);
                    if (map == null) {
                        Cssf.LOGGER.warn("[CSSF - ConfigManager] maps.json entry #{} is null or malformed, skipping it", i);
                        continue;
                    }
                    if (map.getId() == null || map.getId().isBlank()) {
                        Cssf.LOGGER.warn("[CSSF - ConfigManager] maps.json entry #{} has no id, skipping it", i);
                        continue;
                    }
                    // 旧版本迁移：仅有 minPlayers（总最低人数）时，按每队 minPlayers/2 推导两队最低人数
                    if (el.isJsonObject() && !el.getAsJsonObject().has("minRedPlayers")
                            && !el.getAsJsonObject().has("minBluePlayers") && el.getAsJsonObject().has("minPlayers")) {
                        int legacy = Math.max(1, map.getMinPlayers() / 2);
                        map.setMinRedPlayers(legacy);
                        map.setMinBluePlayers(legacy);
                        Cssf.LOGGER.info("[CSSF - ConfigManager] Migrated map '{}': minPlayers={} -> minRed/minBlue={}/{}",
                                map.getId(), map.getMinPlayers(), legacy, legacy);
                    }
                    // 旧版本迁移：地图类型 NORMAL（普通图）→ DEATHMATCH（死亡竞赛），
                    // 内存中即时生效，下次保存 maps.json 时落盘为新值
                    if (el.isJsonObject()) {
                        JsonElement rawType = el.getAsJsonObject().get("gameType");
                        if (rawType != null && rawType.isJsonPrimitive()
                                && "NORMAL".equalsIgnoreCase(rawType.getAsString())) {
                            map.setGameType("DEATHMATCH");
                            Cssf.LOGGER.info("[CSSF - ConfigManager] Migrated map '{}': gameType NORMAL -> DEATHMATCH",
                                    map.getId());
                        }
                        // 旧版本迁移：包点"中心坐标+半径"（x/y/z/radius）→ 两点式长方体（x1/y1/z1/x2/y2/z2），
                        // 直接改写 JSON 元素后由下方 Gson 解析，下次保存 maps.json 时落盘为新格式
                        migrateLegacyBombsites(map.getId(), el.getAsJsonObject());
                    }
                    // 规范化显式 null 字段与残缺出生点，防止下游选点 NPE / 无终局对局
                    normalizeMap(map);
                    valid.add(map);
                }
                this.maps = valid;
                Cssf.LOGGER.info("[CSSF - ConfigManager] Loaded {} maps", maps.size());
            } else {
                // 空文件：仅在内存中使用默认配置，不回写，避免覆盖用户文件
                Cssf.LOGGER.warn("[CSSF - ConfigManager] maps.json is empty, using in-memory defaults (file kept untouched)");
                createDefaultMaps();
            }
        } catch (Exception e) {
            // JSON 语法错误（JsonSyntaxException）或 IO 故障：保留内存配置，绝不回写覆盖用户文件
            Cssf.LOGGER.error("[CSSF - ConfigManager] Failed to load maps.json, keeping current config", e);
        }
    }

    /**
     * 【作用】旧版包点格式迁移：中心坐标+半径（x/y/z/radius）→ 两点式长方体（x1/y1/z1/x2/y2/z2）。
     *         在 loadMaps 解析流程内直接改写地图 JSON 元素，仅当包点条目含旧 x 且缺新 x1 时执行；
     *         半径缺失/非法按旧版兜底值 3 处理（旧 Bombsite.getRadius 非正数回退 3）。
     *         迁移后下次保存 maps.json 时落盘为新格式。
     * 【被谁使用】loadMaps（服务端内部）。
     */
    private static void migrateLegacyBombsites(String mapId, JsonObject mapObj) {
        JsonElement sitesEl = mapObj.get("bombsites");
        if (sitesEl == null || !sitesEl.isJsonArray()) return;
        boolean migrated = false;
        for (JsonElement siteEl : sitesEl.getAsJsonArray()) {
            if (siteEl == null || !siteEl.isJsonObject()) continue;
            JsonObject site = siteEl.getAsJsonObject();
            if (!site.has("x") || site.has("x1")) continue;
            int r = 3;
            if (site.has("radius") && site.get("radius").isJsonPrimitive()) {
                try { r = Math.max(3, site.get("radius").getAsInt()); } catch (Exception ignored) {}
            }
            try {
                int x = site.get("x").getAsInt();
                int y = site.get("y").getAsInt();
                int z = site.get("z").getAsInt();
                site.addProperty("x1", x - r);
                site.addProperty("y1", y - r);
                site.addProperty("z1", z - r);
                site.addProperty("x2", x + r);
                site.addProperty("y2", y + r);
                site.addProperty("z2", z + r);
                migrated = true;
            } catch (Exception e) {
                Cssf.LOGGER.warn("[CSSF - ConfigManager] Map '{}' has a malformed legacy bombsite entry, skipped", mapId);
            }
        }
        if (migrated) {
            Cssf.LOGGER.info("[CSSF - ConfigManager] Migrated map '{}': bombsites center+radius -> two-corner cuboid", mapId);
        }
    }

    /**
     * 校验地图是否可写盘：id 非空（无 id 无法被更新/删除/查询定位，且会使 getMap 的 id 过滤 NPE）、
     * redSpawns/blueSpawns 非 null/空且不含 null 元素（残缺坐标反序列化产物，会导致选点 NPE）。
     * 无效时 warn 并返回 false。
     */
    private boolean isValidMapForSave(MapConfig map) {
        if (map == null) {
            Cssf.LOGGER.warn("[CSSF - ConfigManager] Rejected saving null map entry");
            return false;
        }
        if (map.getId() == null || map.getId().isBlank()) {
            Cssf.LOGGER.warn("[CSSF - ConfigManager] Rejected saving map without a valid id");
            return false;
        }
        String label = map.getId();
        if (map.getRedSpawns() == null || map.getRedSpawns().isEmpty() || map.getRedSpawns().contains(null)) {
            Cssf.LOGGER.warn("[CSSF - ConfigManager] Rejected saving map '{}': redSpawns is null, empty or contains malformed (null) entries", label);
            return false;
        }
        if (map.getBlueSpawns() == null || map.getBlueSpawns().isEmpty() || map.getBlueSpawns().contains(null)) {
            Cssf.LOGGER.warn("[CSSF - ConfigManager] Rejected saving map '{}': blueSpawns is null, empty or contains malformed (null) entries", label);
            return false;
        }
        return true;
    }

    /**
     * 【作用】规范化地图配置中可为 null 的对象字段（JSON 显式 null 不经构造器默认值，
     *         手改 maps.json 或外部提交可引入）：枚举兜底默认值（KILLS/OVERTIME，否则对局无终局条件）、
     *         文本兜底空串、边界/出生点列表兜底空对象，剔除出生点列表内的 null 元素
     *         （BlockPosAdapter 对残缺坐标返回 null、Gson 会收集进列表，防止选点返回 null 令 setupPlayer NPE），
     *         并把本图默认装备的旧简写槽位改写为 armor.* 与 weapon.* 规范全称（简写输入兼容，仅存储形式统一）。
     *         有修正时输出 warn 便于定位坏数据。
     * 【被谁使用】loadMaps（磁盘加载后）、updateMap（客户端提交落盘前）。
     */
    private static void normalizeMap(MapConfig map) {
        if (map == null) return;
        boolean fixed = false;
        if (map.getWinCondition() == null) { map.setWinCondition(MapConfig.WinCondition.KILLS); fixed = true; }
        if (map.getTieRule() == null) { map.setTieRule(MapConfig.TieRule.OVERTIME); fixed = true; }
        if (map.getDisplayName() == null) { map.setDisplayName(""); fixed = true; }
        if (map.getBackgroundBase64() == null) { map.setBackgroundBase64(""); fixed = true; }
        if (map.getBoundary() == null) { map.setBoundary(new MapConfig.Boundary()); fixed = true; }
        if (map.getRedBoundary() == null) { map.setRedBoundary(new MapConfig.Boundary()); fixed = true; }
        if (map.getBlueBoundary() == null) { map.setBlueBoundary(new MapConfig.Boundary()); fixed = true; }
        if (map.getRedSpawns() == null) { map.setRedSpawns(new ArrayList<>()); fixed = true; }
        if (map.getBlueSpawns() == null) { map.setBlueSpawns(new ArrayList<>()); fixed = true; }
        int before = map.getRedSpawns().size() + map.getBlueSpawns().size();
        map.getRedSpawns().removeIf(java.util.Objects::isNull);
        map.getBlueSpawns().removeIf(java.util.Objects::isNull);
        int removed = before - map.getRedSpawns().size() - map.getBlueSpawns().size();
        // 本图默认装备槽位简写迁移（getDefaultGear 对 null 兜底空列表，normalizeGear 原地改写）
        int gearMigrated = GearSlots.normalizeGear(map.getDefaultGear());
        if (fixed || removed > 0 || gearMigrated > 0) {
            Cssf.LOGGER.warn("[CSSF - ConfigManager] Map '{}' had explicit-null fields and/or {} malformed (null) spawn entries"
                            + " and/or {} gear slot shorthand(s), normalized",
                    map.getId(), removed, gearMigrated);
        }
    }

    // 【作用】把有效地图列表写盘到 maps.json（写前逐条校验，无效地图不落盘）
    private void saveMaps() {
        // 写盘之前校验：无效地图不落盘（内存列表保留原值，等管理员修正后可再保存）
        List<MapConfig> toSave = new ArrayList<>(maps.size());
        for (MapConfig map : maps) {
            if (isValidMapForSave(map)) {
                toSave.add(map);
            }
        }
        try (Writer writer = new OutputStreamWriter(Files.newOutputStream(mapsPath), StandardCharsets.UTF_8)) {
            GSON.toJson(toSave, writer);
        } catch (IOException e) {
            Cssf.LOGGER.error("[CSSF - ConfigManager] Failed to save maps.json", e);
        }
    }

    /** 为单张地图填充默认商品（商店按地图各一份）
     * 【被谁使用】createDefaultMaps（生成三张默认地图时）。 */
    private void addDefaultShopItems(MapConfig map) {
        map.getShopItems().add(new GlobalConfig.ShopItem("minecraft:diamond_sword", 0, 0));
        map.getShopItems().add(new GlobalConfig.ShopItem("minecraft:bow", 0, 0));
        map.getShopItems().add(new GlobalConfig.ShopItem("minecraft:cooked_beef 64", 0, 0));
        map.getShopItems().add(new GlobalConfig.ShopItem("minecraft:arrow 64", 0, 0));
        map.getShopItems().add(new GlobalConfig.ShopItem("minecraft:totem_of_undying", 0, 0));
    }

    // 【作用】生成内置默认地图（1v1 竞技场、花园、炼狱小镇）含边界/出生点/商品
    private void createDefaultMaps() {
        this.maps = new ArrayList<>();

        // 1v1 地图
        MapConfig map1v1 = new MapConfig();
        map1v1.setId("1v1");
        map1v1.setDisplayName(LangUtil.trs("cssf.msg.config.default_map_1v1"));
        map1v1.setEnabled(true);
        map1v1.setWinCondition(MapConfig.WinCondition.KILLS);
        map1v1.setTargetKills(10);
        map1v1.setMinRedPlayers(1);
        map1v1.setMinBluePlayers(1);
        map1v1.setBackgroundBase64("");
        map1v1.getBoundary().setMinX(-6200); map1v1.getBoundary().setMinY(120); map1v1.getBoundary().setMinZ(-6500);
        map1v1.getBoundary().setMaxX(-6100); map1v1.getBoundary().setMaxY(130); map1v1.getBoundary().setMaxZ(-6200);
        map1v1.getRedSpawns().add(new BlockPos(-6154, 125, -6483));
        map1v1.getBlueSpawns().add(new BlockPos(-6154, 125, -6250));
        addDefaultShopItems(map1v1);
        maps.add(map1v1);

        // 花园 地图
        MapConfig mapGarden = new MapConfig();
        mapGarden.setId("garden");
        mapGarden.setDisplayName(LangUtil.trs("cssf.msg.config.default_map_garden"));
        mapGarden.setEnabled(true);
        mapGarden.setWinCondition(MapConfig.WinCondition.KILLS);
        mapGarden.setTargetKills(10);
        mapGarden.setMinRedPlayers(1);
        mapGarden.setMinBluePlayers(1);
        mapGarden.setBackgroundBase64("");
        mapGarden.getBoundary().setMinX(-6400); mapGarden.getBoundary().setMinY(195); mapGarden.getBoundary().setMinZ(2060);
        mapGarden.getBoundary().setMaxX(-6370); mapGarden.getBoundary().setMaxY(210); mapGarden.getBoundary().setMaxZ(2110);
        mapGarden.getRedSpawns().add(new BlockPos(-6388, 204, 2100));
        mapGarden.getBlueSpawns().add(new BlockPos(-6417, 200, 2071));
        addDefaultShopItems(mapGarden);
        maps.add(mapGarden);

        // 小镇 地图
        MapConfig mapTown = new MapConfig();
        mapTown.setId("town");
        mapTown.setDisplayName(LangUtil.trs("cssf.msg.config.default_map_town"));
        mapTown.setEnabled(true);
        mapTown.setWinCondition(MapConfig.WinCondition.TIMER);
        mapTown.setMaxDuration(1800);
        mapTown.setTieRule(MapConfig.TieRule.OVERTIME);
        mapTown.setMinRedPlayers(2);
        mapTown.setMinBluePlayers(2);
        mapTown.setReinforceable(true);
        mapTown.setBackgroundBase64("");
        mapTown.getBoundary().setMinX(-6280); mapTown.getBoundary().setMinY(60); mapTown.getBoundary().setMinZ(-6570);
        mapTown.getBoundary().setMaxX(-6120); mapTown.getBoundary().setMaxY(70); mapTown.getBoundary().setMaxZ(-6480);
        mapTown.getRedSpawns().add(new BlockPos(-6274, 67, -6497));
        mapTown.getBlueSpawns().add(new BlockPos(-6135, 62, -6558));
        addDefaultShopItems(mapTown);
        maps.add(mapTown);

        Cssf.LOGGER.info("[CSSF - ConfigManager] Created default maps (1v1, garden, town)");
    }

    // ========== Global ==========

    // 【作用】从 global.json 加载全局配置；文件不存在则创建默认；失败保留内存配置不回写
    private void loadGlobal() {
        if (!Files.exists(globalPath)) {
            Cssf.LOGGER.info("[CSSF - ConfigManager] global.json not found, creating default...");
            createDefaultGlobal();
            saveGlobal();
            return;
        }

        try (Reader reader = new InputStreamReader(Files.newInputStream(globalPath), StandardCharsets.UTF_8)) {
            GlobalConfig loaded = GSON.fromJson(reader, GlobalConfig.class);
            if (loaded != null) {
                // JSON 中显式 null 列表字段会覆盖构造器兜底，这里恢复为空列表避免下游 NPE
                if (loaded.getDefaultGear() == null) loaded.setDefaultGear(new ArrayList<>());
                // 旧版本迁移：默认装备槽位简写（head/chest/...）→ 规范全称（armor.head/...），
                // 内存中即时生效，下次保存 global.json 时落盘为新值
                int gearMigrated = GearSlots.normalizeGear(loaded.getDefaultGear());
                if (gearMigrated > 0) {
                    Cssf.LOGGER.info("[CSSF - ConfigManager] Migrated {} gear slot shorthand(s) to canonical armor.*/weapon.* names",
                            gearMigrated);
                }
                this.globalConfig = loaded;
                Cssf.LOGGER.info("[CSSF - ConfigManager] Loaded global config with {} gear items",
                        globalConfig.getDefaultGear().size());
            } else {
                Cssf.LOGGER.warn("[CSSF - ConfigManager] global.json is empty, using in-memory defaults (file kept untouched)");
                createDefaultGlobal();
            }
        } catch (Exception e) {
            // JSON 语法错误或 IO 故障：保留内存配置，绝不回写覆盖用户文件
            Cssf.LOGGER.error("[CSSF - ConfigManager] Failed to load global.json, keeping current config", e);
        }
    }

    // 【作用】把全局配置写盘到 global.json
    private void saveGlobal() {
        try (Writer writer = new OutputStreamWriter(Files.newOutputStream(globalPath), StandardCharsets.UTF_8)) {
            GSON.toJson(globalConfig, writer);
        } catch (IOException e) {
            Cssf.LOGGER.error("[CSSF - ConfigManager] Failed to save global.json", e);
        }
    }

    // 【作用】生成默认全局配置（钻石套默认装备、快超时 30 秒）
    private void createDefaultGlobal() {
        this.globalConfig = new GlobalConfig();

        // ========== 默认发放装备 ==========
        // 注意：商店商品已迁移到每张地图的配置（见 MapConfig.shopItems，默认值在 createDefaultMaps 中填充）
        globalConfig.getDefaultGear().add(new GlobalConfig.EquipSlot("armor.head", "minecraft:diamond_helmet"));
        globalConfig.getDefaultGear().add(new GlobalConfig.EquipSlot("armor.chest", "minecraft:diamond_chestplate"));
        globalConfig.getDefaultGear().add(new GlobalConfig.EquipSlot("armor.legs", "minecraft:diamond_leggings"));
        globalConfig.getDefaultGear().add(new GlobalConfig.EquipSlot("armor.feet", "minecraft:diamond_boots"));

        // ========== 新增：默认游戏参数 ==========
        // 注意：准备时间、边界警告/惩罚、踢人冷却、补位规则已迁移到 MapConfig（按地图配置）
        globalConfig.setQuickTimeout(30);

        Cssf.LOGGER.info("[CSSF - ConfigManager] Created default global config with game parameters");
    }

    // ========== Public Accessors ==========

    /**
     * 【作用】返回全部地图配置的副本列表（读锁保护）。
     * 【被谁使用】QueueManager（可用地图列表）、QuickMatchEngine（快速匹配选图）、
     *           NetworkHandler（配置界面下发、客户端提交时的删除检测）、ModCommands（列出地图）。
     */
    public List<MapConfig> getMaps() {
        lock.readLock().lock();
        try {
            return new ArrayList<>(maps);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 【作用】按 id 查询单张地图配置（不存在返回 null）。
     * 【被谁使用】MatchManager / QueueManager / QuickMatchEngine（开局、排队、匹配选图）、
     *           VoteManager（踢人冷却读取）、EquipmentManager（商店商品读取）、NetworkHandler。
     */
    public MapConfig getMap(String id) {
        lock.readLock().lock();
        try {
            return maps.stream()
                    .filter(m -> m.getId() != null && m.getId().equals(id))
                    .findFirst()
                    .orElse(null);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 【作用】新增或更新一张地图（按 id 定位替换；写前校验无效地图直接拒绝）并写盘。
     * 【被谁使用】NetworkHandler（客户端配置界面提交保存时逐张调用）。仅服务端。
     */
    public void updateMap(MapConfig map) {
        // 先规范化显式 null 字段与残缺出生点（客户端提交的 JSON 不经构造器默认值），再校验：
        // 无效地图直接拒绝（不更新内存、不落盘），保存入口拿不到玩家，仅 warn + 拒绝
        normalizeMap(map);
        if (!isValidMapForSave(map)) {
            return;
        }
        lock.writeLock().lock();
        try {
            for (int i = 0; i < maps.size(); i++) {
                if (maps.get(i).getId().equals(map.getId())) {
                    maps.set(i, map);
                    saveMaps();
                    configVersion++;
                    return;
                }
            }
            maps.add(map);
            saveMaps();
            configVersion++;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 【作用】按 id 删除地图并写盘。
     * 【被谁使用】NetworkHandler（客户端配置界面提交保存时删除被移除的地图，调用前已校验对局占用）。仅服务端。
     */
    public void removeMap(String id) {
        lock.writeLock().lock();
        try {
            maps.removeIf(m -> m.getId().equals(id));
            saveMaps();
            configVersion++;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 返回共享实例（调用方只读，不得修改）。
     * 该方法被每秒 tick（边界检测等）高频调用，避免每次 JSON 序列化+反序列化深拷贝的开销。
     */
    public GlobalConfig getGlobalConfig() {
        lock.readLock().lock();
        try {
            return globalConfig;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 【作用】整体替换全局配置并写盘。
     * 【被谁使用】NetworkHandler（客户端配置界面提交保存时）。仅服务端。
     */
    public void updateGlobalConfig(GlobalConfig config) {
        lock.writeLock().lock();
        try {
            // 旧客户端/旧界面提交的简写槽位统一归一为 armor.*/weapon.* 全称后再落盘
            GearSlots.normalizeGear(config.getDefaultGear());
            this.globalConfig = config;
            saveGlobal();
            configVersion++;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 【作用】读取配置版本号（任何配置变更时递增），供 NetworkHandler 判断核心配置 JSON/哈希缓存是否失效。
     * 【被谁使用】NetworkHandler（配置哈希握手缓存的失效判断）。仅服务端。
     */
    public long getConfigVersion() {
        return configVersion;
    }

    /**
     * 重新加载配置（保留运行时状态）
     * 【被谁使用】ModCommands（/cssf reload 管理员命令，不重启服务器热更新配置）。仅服务端。
     */
    public void reload() {
        Cssf.LOGGER.info("[CSSF - ConfigManager] Reloading configurations...");
        lock.writeLock().lock();
        try {
            loadMaps();
            loadGlobal();
            configVersion++;
        } finally {
            lock.writeLock().unlock();
        }
        Cssf.LOGGER.info("[CSSF - ConfigManager] Reloaded {} maps and global config", maps.size());
    }
}
