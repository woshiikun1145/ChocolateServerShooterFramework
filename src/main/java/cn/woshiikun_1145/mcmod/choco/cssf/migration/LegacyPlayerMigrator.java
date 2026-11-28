package cn.woshiikun_1145.mcmod.choco.cssf.migration;

import cn.woshiikun_1145.mcmod.choco.cssf.Cssf;
import cn.woshiikun_1145.mcmod.choco.cssf.util.LangUtil;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import net.minecraft.util.collection.DefaultedList;

import java.util.Set;

/**
 * 【作用】旧版 CSTMM 玩家数据进服迁移：把玩家背包中旧命名空间的物品（cstmm:*）替换为
 *         同名新命名空间物品（cssf:*，保留数量与组件），并把玩家持久化 tag 中的旧拆弹装备
 *         标记（cstmm_defuse_kit，经 commandTags 随玩家存档保存）改写为新 tag（cssf_defuse_kit）。
 *         文件迁移（{@link LegacyConfigMigrator}）无法覆盖世界存档内的实体 NBT，本类补齐
 *         旧存档玩家数据的延续。
 * 【被谁使用】EventListener#register 的玩家加入回调（JOIN 事件最早步骤，先于档案建档）。
 * 幂等性：无旧物品/旧 tag 的玩家零操作，可重复触发；
 *         异常全程自捕获——迁移失败仅告警，绝不影响进服后续流程。
 */
public final class LegacyPlayerMigrator {

    /** 旧命名空间（更名前） */
    private static final String LEGACY_NAMESPACE = "cstmm";
    /** 新命名空间（更名后） */
    private static final String NEW_NAMESPACE = "cssf";
    /** 旧拆弹装备持久化 tag（玩家 commandTags，随存档保存） */
    private static final String LEGACY_DEFUSE_KIT_TAG = "cstmm_defuse_kit";
    /** 新拆弹装备持久化 tag（与 BombInteractionManager.DEFUSE_KIT_TAG 一致） */
    private static final String NEW_DEFUSE_KIT_TAG = "cssf_defuse_kit";

    private LegacyPlayerMigrator() {
    }

    /**
     * 【作用】对刚加入服务器的玩家执行一次性旧数据迁移（背包物品 + 持久化 tag）。
     * 【被谁使用】EventListener#register 的 JOIN 回调（最早步骤调用）。
     */
    public static void migratePlayer(ServerPlayerEntity player) {
        try {
            int migrated = migrateInventory(player);
            boolean tagMigrated = migrateDefuseKitTag(player);
            if (migrated > 0) {
                player.sendMessage(LangUtil.tr("cssf.msg.migration.items_migrated", migrated), false);
                Cssf.LOGGER.info("[CSSF - Migration] Migrated {} legacy item(s) for {}", migrated, player.getUuid());
            }
            if (tagMigrated) {
                Cssf.LOGGER.info("[CSSF - Migration] Migrated legacy defuse-kit tag for {}", player.getUuid());
            }
        } catch (Exception e) {
            // 迁移失败不阻断进服流程：仅告警（旧物品保持原样，下次进服自动重试）
            Cssf.LOGGER.warn("[CSSF - Migration] Player data migration failed for {}",
                    player.getUuid(), e);
        }
    }

    /**
     * 【作用】扫描玩家背包（主背包 36 格 + 盔甲 4 格 + 副手 1 格），把旧命名空间物品原位替换为
     *         新命名空间同名物品：数量不变，组件（自定义数据/耐久等）经 applyComponentsFrom 保留；
     *         新命名空间无对应物品注册时跳过并告警。返回迁移物品数。
     * @param player 目标玩家（服务端玩家实体）
     */
    private static int migrateInventory(ServerPlayerEntity player) {
        var inventory = player.getInventory();
        int migrated = migrateList(inventory.main, player);
        migrated += migrateList(inventory.armor, player);
        migrated += migrateList(inventory.offHand, player);
        return migrated;
    }

    /**
     * 【作用】对单个物品槽列表逐格迁移旧命名空间物品（原位替换）。
     * @param slots 物品槽列表（main/armor/offHand）
     * @param player 目标玩家（仅用于告警日志定位）
     */
    private static int migrateList(DefaultedList<ItemStack> slots, ServerPlayerEntity player) {
        int migrated = 0;
        for (int i = 0; i < slots.size(); i++) {
            ItemStack stack = slots.get(i);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            Identifier id = Registries.ITEM.getId(stack.getItem());
            if (!LEGACY_NAMESPACE.equals(id.getNamespace())) {
                continue;
            }
            Identifier newId = Identifier.of(NEW_NAMESPACE, id.getPath());
            Item newItem = Registries.ITEM.get(newId);
            if (newItem == Items.AIR) {
                // 新命名空间下无同名物品（异常情形）：保留原物品并告警，不静默吞掉
                Cssf.LOGGER.warn("[CSSF - Migration] No cssf counterpart for {} (player {}), skipped",
                        id, player.getUuid());
                continue;
            }
            ItemStack replaced = new ItemStack(newItem, stack.getCount());
            replaced.applyComponentsFrom(stack.getComponents());
            slots.set(i, replaced);
            migrated++;
        }
        return migrated;
    }

    /**
     * 【作用】把玩家持久化 commandTags 中的旧拆弹装备 tag（cstmm_defuse_kit）改写为
     *         新 tag（cssf_defuse_kit）。无旧 tag 时零操作。返回是否发生了迁移。
     * @param player 目标玩家（服务端玩家实体）
     */
    private static boolean migrateDefuseKitTag(ServerPlayerEntity player) {
        Set<String> tags = player.getCommandTags();
        if (!tags.contains(LEGACY_DEFUSE_KIT_TAG)) {
            return false;
        }
        tags.remove(LEGACY_DEFUSE_KIT_TAG);
        tags.add(NEW_DEFUSE_KIT_TAG);
        return true;
    }
}
