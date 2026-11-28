package cn.woshiikun_1145.mcmod.choco.cssf.item;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.grenade.entity.GrenadeType;
import cn.woshiikun_1145.mcmod.choco.cssf.grenade.item.CounterStrikeGrenadeItem;
import cn.woshiikun_1145.mcmod.choco.cssf.sound.ModSounds;
import net.fabricmc.fabric.api.itemgroup.v1.FabricItemGroup;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroup;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/**
 * 【作用】模组自定义物品注册表（命名空间固定为 cssf，与设计文档的物品 ID 约定一致）：
 *         cssf:c4 = C4 炸药（爆破模式 T 方安放用）；
 *         cssf:hegrenade / cssf:flashbang / cssf:smokegrenade = CS 手雷
 *         （移植自 CounterStrikeGrenades，阶段 1）。
 *         本模组的全部物品集中在独立创造模式物品栏（cssf:main）中展示，
 *         不再挂入原版战斗栏（2026-11-14 起，用户指定：CSSF 物品单独分类）。
 *         拆弹装备不再是物品——持有状态用玩家 tag（cssf_defuse_kit）表示，
 *         见 BombInteractionManager.DEFUSE_KIT_TAG。
 * 【被谁使用】Cssf.onInitialize（启动时注册）；EconomyManager（C4 禁购校验）、
 *           BombRoundManager（回合开始发放/掉落物清理）、阶段③的安放交互（手持判定）、
 *           手雷商店/默认装备配置（物品串直接引用上述 ID）。
 */
public class ModItems {

    /** CSSF 独立创造模式物品栏注册键（物品栏中单独的一页） */
    public static final RegistryKey<ItemGroup> CSSF_GROUP = RegistryKey.of(
            Registries.ITEM_GROUP.getKey(), Identifier.of("cssf", "main"));

    /** C4 炸药（不可堆叠，每个回合内仅一枚在循环流转） */
    public static final Item C4 = register("c4", new Item(new Item.Settings().maxCount(1)));

    /** 高爆手雷（HE）：爆炸伤害随距离线性衰减，引信 2 秒 */
    public static final Item HEGRENADE = register("hegrenade",
            new CounterStrikeGrenadeItem(GrenadeType.HEGRENADE, ModSounds.HEGRENADE_DRAW.value(),
                    new Item.Settings().maxCount(2).attributeModifiers(
                            CounterStrikeGrenadeItem.preventSwingModifiers())));

    /** 闪光弹：按角度/距离/遮挡计算致盲时长，无实体伤害 */
    public static final Item FLASHBANG = register("flashbang",
            new CounterStrikeGrenadeItem(GrenadeType.FLASH_BANG, ModSounds.FLASHBANG_DRAW.value(),
                    new Item.Settings().maxCount(2).attributeModifiers(
                            CounterStrikeGrenadeItem.preventSwingModifiers())));

    /** 烟雾弹：落地发烟，烟雾可被箭矢/子弹（TACZ）穿透打散 */
    public static final Item SMOKEGRENADE = register("smokegrenade",
            new CounterStrikeGrenadeItem(GrenadeType.SMOKE_GRENADE, ModSounds.SMOKE_GRENADE_DRAW.value(),
                    new Item.Settings().maxCount(2).attributeModifiers(
                            CounterStrikeGrenadeItem.preventSwingModifiers())));

    /** 燃烧弹：落地生成蓝白魂火（粒子），伤害随接触时间爬升 */
    public static final Item INCENDIARY = register("incendiary",
            new CounterStrikeGrenadeItem(GrenadeType.INCENDIARY, ModSounds.INCENDIARY_DRAW.value(),
                    new Item.Settings().maxCount(2).attributeModifiers(
                            CounterStrikeGrenadeItem.preventSwingModifiers())));

    /** 莫洛托夫：落地生成橙色火焰（粒子），伤害随接触时间爬升 */
    public static final Item MOLOTOV = register("molotov",
            new CounterStrikeGrenadeItem(GrenadeType.MOLOTOV, ModSounds.INCENDIARY_DRAW.value(),
                    new Item.Settings().maxCount(2).attributeModifiers(
                            CounterStrikeGrenadeItem.preventSwingModifiers())));

    /** 诱饵弹：落地后按持枪者射速模式模拟枪声误导敌人（TACZ 时用真实枪械音效/射速） */
    public static final Item DECOY = register("decoy",
            new CounterStrikeGrenadeItem(GrenadeType.DECOY_GRENADE, ModSounds.DECOY_DRAW.value(),
                    new Item.Settings().maxCount(2).attributeModifiers(
                            CounterStrikeGrenadeItem.preventSwingModifiers())));

    /** 按命名空间 cssf 注册物品并返回注册后的实例。 */
    private static Item register(String name, Item item) {
        return Registry.register(Registries.ITEM, Identifier.of("cssf", name), item);
    }

    /**
     * 【作用】物品注册入口（必须在注册表冻结前调用）：静态字段加载即完成注册；
     *         创建 CSSF 独立创造模式物品栏并把 C4 + 全部手雷挂入其中。
     * 【被谁使用】Cssf.onInitialize（ModGuardian 包装，异常时进入保护模式）。
     */
    public static void initialize() {
        // 【作用】注册独立物品栏：显示名用翻译键（zh_cn/en_us lang 提供），图标用 C4
        Registry.register(Registries.ITEM_GROUP, CSSF_GROUP, FabricItemGroup.builder()
                .displayName(Text.translatable("itemGroup.cssf"))
                .icon(() -> new ItemStack(C4))
                .build());
        // 【作用】把 CSSF 物品挂入独立物品栏（不再加入原版战斗栏）
        ItemGroupEvents.modifyEntriesEvent(CSSF_GROUP).register(entries -> {
            entries.add(C4);
            entries.add(HEGRENADE);
            entries.add(FLASHBANG);
            entries.add(SMOKEGRENADE);
            entries.add(INCENDIARY);
            entries.add(MOLOTOV);
            entries.add(DECOY);
        });
        Cssf.LOGGER.info("[CSSF - ModItems] Items registered: cssf:c4, cssf:hegrenade, cssf:flashbang, cssf:smokegrenade, cssf:incendiary, cssf:molotov, cssf:decoy (group cssf:main)");
    }
}
