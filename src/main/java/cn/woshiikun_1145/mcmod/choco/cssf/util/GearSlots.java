package cn.woshiikun_1145.mcmod.choco.cssf.util;

import cn.woshiikun_1145.mcmod.choco.cssf.config.GlobalConfig;

import java.util.List;

/**
 * 【作用】默认装备槽位工具：以 /item replace 语法全称（armor.head/chest/legs/feet、
 *         weapon.mainhand/offhand）为规范键，简写 head/chest/legs/feet/mainhand/offhand
 *         作为输入别名兼容；提供归一键、合法性判定与装备列表旧简写批量迁移。
 *         供命令侧（ModCommands）、配置界面校验（ConfigScreenSupport）与配置层（ConfigManager）共用。
 * 【被谁使用】ModCommands（gear set/remove 的覆盖与删除匹配）、ConfigScreenSupport（配置界面槽位校验）、
 *           ConfigManager（global.json/maps.json 加载与提交时的简写迁移）。
 */
public final class GearSlots {

    // 默认装备合法槽位的规范全称：落盘与归一匹配统一使用此写法，简写仅在输入侧兼容
    public static final List<String> CANONICAL_SLOTS = List.of(
            "armor.head", "armor.chest", "armor.legs", "armor.feet", "weapon.mainhand", "weapon.offhand");

    // 【作用】工具容器，禁止实例化
    private GearSlots() {
    }

    /**
     * 【作用】把槽位写法归一为规范全称键：简写与 /item 全称等价归一（如 head 与 armor.head
     *         均归一为 armor.head），供同槽覆盖/删除的跨写法匹配；无别名的写法（armor.body、
     *         container.N）原样小写返回。null/空槽位（JSON 显式 null 等异常数据）返回空串，永不抛异常。
     * 【被谁使用】ModCommands（gear set/remove）、ConfigScreenSupport（槽位校验）、
     *           本类 normalizeGear/isValid。
     * 参数：slot 槽位写法（简写、全称、armor.body、container.N 或任意串）
     * 返回值：规范全称键（小写）；slot 为 null 时返回空串
     */
    public static String canonicalKey(String slot) {
        if (slot == null) return "";
        return switch (slot.toLowerCase()) {
            case "head", "armor.head" -> "armor.head";
            case "chest", "armor.chest" -> "armor.chest";
            case "legs", "armor.legs" -> "armor.legs";
            case "feet", "armor.feet" -> "armor.feet";
            case "mainhand", "weapon.mainhand" -> "weapon.mainhand";
            case "offhand", "weapon.offhand" -> "weapon.offhand";
            default -> slot.toLowerCase();
        };
    }

    /**
     * 【作用】校验默认装备槽位合法性（配置界面与命令同口径）：规范键 ∈ {@link #CANONICAL_SLOTS}，
     *         或无别名的 armor.body（发放时进背包/掉落），或 container.0~35（写主背包 N 号槽）。
     * 【被谁使用】ModCommands（gear set 槽位校验）、ConfigScreenSupport（配置界面保存校验）。
     * 参数：slot 槽位写法（简写或全称均可）
     * 返回值：true=合法，false=非法
     */
    public static boolean isValid(String slot) {
        String key = canonicalKey(slot);
        if (CANONICAL_SLOTS.contains(key)) return true;
        if (key.equals("armor.body")) return true;
        if (key.startsWith("container.")) {
            try {
                int idx = Integer.parseInt(key.substring("container.".length()));
                return idx >= 0 && idx <= 35;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * 【作用】把装备列表内的旧简写槽位批量改写为规范全称（原地 setSlot），简写输入兼容不变，
     *         仅存储形式统一。条目为 null 或槽位为 null 时跳过。
     * 【被谁使用】ConfigManager（loadGlobal/normalizeMap/updateGlobalConfig 的加载与提交迁移）。
     * 参数：gear 装备条目列表（可为 null）
     * 返回值：实际改写的条目数
     */
    public static int normalizeGear(List<GlobalConfig.EquipSlot> gear) {
        if (gear == null) return 0;
        int changed = 0;
        for (GlobalConfig.EquipSlot entry : gear) {
            if (entry == null || entry.getSlot() == null) continue;
            String canonical = canonicalKey(entry.getSlot());
            if (!canonical.equals(entry.getSlot())) {
                entry.setSlot(canonical);
                changed++;
            }
        }
        return changed;
    }
}
