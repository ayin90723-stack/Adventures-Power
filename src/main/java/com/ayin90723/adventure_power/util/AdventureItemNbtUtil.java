package com.ayin90723.adventure_power.util;

import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.item.ModItems;
import com.ayin90723.adventure_power.milestone.Milestone;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.List;

/**
 * 冒险饰品 NBT 工具 - 物品 NBT 扫描/同步/迁移/替换。
 * <p>
 * 管理冒险的开始/终点物品上的里程碑解锁状态 NBT，用于：
 * <ul>
 *   <li>Capability 数据丢失时从物品 NBT 兜底恢复（维度切换/登录/克隆）</li>
 *   <li>解锁里程碑时同步写入物品 NBT（数据三层备份之一）</li>
 *   <li>全解锁时将"冒险的开始"替换为"冒险的终点"</li>
 *   <li>旧版 AdventureStage NBT 迁移到新里程碑格式</li>
 * </ul>
 * <p>
 * 从 AdventureProgressCapability 拆出。Capability 查询走 AdventureProgressCapability，
 * 持久化与客户端同步由调用方经 {@link SyncUtil} 完成。
 */
public final class AdventureItemNbtUtil {

    private AdventureItemNbtUtil() {}

    private static final String OLD_STAGE_KEY = PersistentDataKeys.OLD_STAGE_KEY;

    /** 检查玩家是否持有冒险的开始或终点（任意一个） */
    public static boolean playerHasAdventureItem(Player player) {
        return ItemInventoryHelper.hasAnyAdventureSlot(player,
            stack -> stack.is(ModItems.ADVENTURE_BEGIN.get()) || stack.is(ModItems.ADVENTURE_END.get()));
    }

    /** 检查玩家是否持有冒险的终点（仅终点，不包含开始） */
    public static boolean playerHasAdventureEnd(Player player) {
        return ItemInventoryHelper.hasAnyAdventureSlot(player,
            stack -> stack.is(ModItems.ADVENTURE_END.get()));
    }

    /**
     * 从全身物品（背包/盔甲/副手/Curios）中的冒险饰品 NBT 恢复 Capability 里程碑状态。
     * 用于维度切换/登录时 Capability 数据丢失的兜底恢复。
     *
     * @return true 表示成功恢复了至少一个里程碑
     */
    public static boolean recoverProgressFromItems(Player player, IAdventureProgress progress) {
        List<Milestone> all = MilestoneRegistry.getAll();
        boolean[] found = new boolean[all.size()];
        java.util.Map<String, Integer> granted = new java.util.HashMap<>();
        scanAllItemsForMilestones(player, found, granted);
        boolean anyMilestone = false;
        for (int i = 0; i < all.size(); i++) {
            if (found[i]) {
                progress.unlockMilestone(all.get(i).id());
                anyMilestone = true;
            }
        }
        // 指令后门解锁记录同样纳入第三层备份恢复（含解锁时刻里程碑数，保证 count 平移精确）
        for (java.util.Map.Entry<String, Integer> e : granted.entrySet()) {
            progress.setCommandGrantedAtCount(e.getKey(), e.getValue());
            anyMilestone = true;
        }
        if (anyMilestone) {
            progress.activateAdventurer();
            // 审查修 P3#2：注册表为空（里程碑系统 enabled:false）时 all.size()==0，
            // 0 >= 0 恒真会把仅有指令解锁记录的玩家误激活 fullyUnlocked（不可逆，
            // 违背"永不回退"不变式）——空注册表跳过全解锁判定
            // 审查修 P3#5：玩家佩戴"冒险的终点"本身即全解锁的强证据，直接恢复
            // fullyUnlocked（数据包扩张 10→12 + capability 损毁叠加时，10 < 12 的
            // 数量判定会永远丢失觉醒状态）
            // 审查修 v1.4.9.10：原条件「all.isEmpty() && 持终点」把强证据判据挂进了"注册表为空"
            // 分支——数据包扩张（10→12）/里程碑被禁后注册表非空，持终点玩家仍只走下面的数量判定，
            // 觉醒状态丢失（正是 P3#5 注释描述的场景）。持「冒险的终点」本身即全解锁，与注册表
            // 规模无关；数量判定保留在下方作为另一条证据路径。
            if (playerHasAdventureEnd(player)) {
                progress.activateFullyUnlocked();
            }
            if (!all.isEmpty() && progress.getUnlockedMilestoneCount() >= all.size()) {
                progress.activateFullyUnlocked();
            }
            if (progress.isFullyUnlocked()) {
                // 恢复路径同时升级饰品：持有「开始」的全部解锁玩家替换为「终点」
                //（与 grantMilestone 的级联行为一致；无饰品时 replaceBeginWithEnd 无操作）
                replaceBeginWithEnd(player);
            }
            syncAllAdventureItemNbt(player, progress);
        }
        return anyMilestone;
    }

    private static void scanAllItemsForMilestones(Player player, boolean[] found, java.util.Map<String, Integer> grantedOut) {
        List<Milestone> all = MilestoneRegistry.getAll();
        ItemInventoryHelper.forEachAdventureSlot(player, stack ->
            scanItemForMilestones(stack, all, found, grantedOut));
    }

    private static void scanItemForMilestones(ItemStack stack, List<Milestone> all, boolean[] found,
                                              java.util.Map<String, Integer> grantedOut) {
        if (!stack.is(ModItems.ADVENTURE_BEGIN.get()) && !stack.is(ModItems.ADVENTURE_END.get())) return;
        migrateOldStage(stack);
        CompoundTag tag = stack.getOrCreateTag();
        for (int i = 0; i < all.size(); i++) {
            if (tag.getBoolean(PersistentDataKeys.milestoneNbtKey(all.get(i).id()))) {
                found[i] = true;
            }
        }
        // 指令后门解锁记录（id -> 解锁时刻里程碑数）
        CompoundTag grantedTag = tag.getCompound(PersistentDataKeys.COMMAND_GRANTED_KEY);
        for (String id : grantedTag.getAllKeys()) {
            grantedOut.put(id, grantedTag.getInt(id));
        }
    }

    /** 将 Capability 里程碑状态同步写入玩家所有冒险饰品 NBT */
    public static void syncAllAdventureItemNbt(Player player, IAdventureProgress progress) {
        ItemInventoryHelper.forEachInventoryList(player, list -> syncStackList(list, progress));
        ItemInventoryHelper.forEachCuriosSlot(player, (handler, i, stack) -> {
            if (stack.is(ModItems.ADVENTURE_BEGIN.get()) || stack.is(ModItems.ADVENTURE_END.get())) {
                writeMilestonesToStack(stack, progress);
                handler.getStacks().setStackInSlot(i, stack);
            }
        });
    }

    private static void syncStackList(NonNullList<ItemStack> list, IAdventureProgress progress) {
        for (ItemStack stack : list) {
            if (!stack.isEmpty() && (stack.is(ModItems.ADVENTURE_BEGIN.get()) || stack.is(ModItems.ADVENTURE_END.get()))) {
                writeMilestonesToStack(stack, progress);
            }
        }
    }

    /** 向指定冒险饰品写入里程碑解锁状态 NBT。
     *  审查修 P2#1：注册表外的死 ID（/reload 缩水窗口期 capability 保留下来的解锁记录）
     *  同样回写 true——只按注册表写会在注册表恢复前把死 ID 键覆写成 false，第三层备份销毁。 */
    public static void writeMilestonesToStack(ItemStack stack, IAdventureProgress progress) {
        CompoundTag tag = stack.getOrCreateTag();
        for (Milestone m : MilestoneRegistry.getAll()) {
            tag.putBoolean(PersistentDataKeys.milestoneNbtKey(m.id()), progress.isMilestoneUnlocked(m.id()));
        }
        for (String id : progress.getUnlockedMilestoneIds()) {
            if (!MilestoneRegistry.contains(id)) {
                tag.putBoolean(PersistentDataKeys.milestoneNbtKey(id), true);
            }
        }
        // 指令后门解锁的被禁用能力（含解锁时刻里程碑数，第三层备份）
        CompoundTag grantedTag = new CompoundTag();
        for (String id : progress.getCommandGrantedAbilities()) {
            grantedTag.putInt(id, progress.getCommandGrantedAtCount(id));
        }
        if (grantedTag.isEmpty()) {
            tag.remove(PersistentDataKeys.COMMAND_GRANTED_KEY);
        } else {
            tag.put(PersistentDataKeys.COMMAND_GRANTED_KEY, grantedTag);
        }
        stack.setTag(tag);
    }

    // ===== 旧 NBT 迁移 =====

    /** 清理玩家身上冒险饰品的旧 AdventureStage NBT（迁移到新里程碑格式）。
     *  v1.4.0：改为覆盖全部冒险槽位（含 Curios）——此前只扫背包/盔甲/副手，
     *  Curios 槽内旧键仅在 recover 路径才会被迁移，正常佩戴玩家身上可残留无害旧键 */
    public static void cleanOldStageNbt(Player player) {
        ItemInventoryHelper.forEachAdventureSlot(player, stack -> migrateOldStage(stack));
    }

    /** 旧 AdventureStage NBT 迁移到新里程碑格式 */
    public static void migrateOldStage(ItemStack stack) {
        CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(OLD_STAGE_KEY)) {
            int oldStage = tag.getInt(OLD_STAGE_KEY);
            if (oldStage >= 1) tag.putBoolean(PersistentDataKeys.milestoneNbtKey("nether"), true);
            if (oldStage >= 2) tag.putBoolean(PersistentDataKeys.milestoneNbtKey("wither"), true);
            if (oldStage >= 3) tag.putBoolean(PersistentDataKeys.milestoneNbtKey("warden"), true);
            if (oldStage >= 4) tag.putBoolean(PersistentDataKeys.milestoneNbtKey("dragon"), true);
            if (oldStage >= 5) tag.putBoolean(PersistentDataKeys.milestoneNbtKey("elytra"), true);
            tag.remove(OLD_STAGE_KEY);
            stack.setTag(tag);
        }
    }

    // ===== 冒险饰品替换 =====

    /** 全里程碑达成时，将冒险的开始替换为冒险的终点。
     *  搜索顺序：Curios -> 背包 -> 盔甲 -> 副手。
     *  v1.4.0：替换<b>全部</b>实例（此前只替换第一份）——创造模式取出的多份
     *  冒险的开始会全部升级为终点，避免「终点仅通过替换获得」语义下多份 begin 残留；
     *  每份替换独立 {@code new ItemStack}（v1.4.0 二次审查：共享实例会让多个槽位
     *  指向同一对象，存在物品复制路径） */
    public static void replaceBeginWithEnd(Player player) {
        boolean[] replaced = {false};

        // 1. 优先搜索 Curios 槽位（正常佩戴位置），替换全部 begin
        ItemInventoryHelper.forEachCuriosSlot(player, (handler, i, stack) -> {
            if (stack.is(ModItems.ADVENTURE_BEGIN.get())) {
                ItemStack endItem = new ItemStack(ModItems.ADVENTURE_END.get());
                replaceStack(stack, endItem);
                handler.getStacks().setStackInSlot(i, endItem);
                replaced[0] = true;
            }
        });

        // 2. 兜底搜索背包/盔甲/副手，替换全部 begin
        ItemInventoryHelper.forEachInventoryList(player, list -> {
            replaced[0] |= replaceAllInList(list);
        });

        if (replaced[0]) {
            player.displayClientMessage(
                Component.translatable("msg.adventure_power.curio_evolved"),
                false);
        }
        // 注：完全解锁激活 + 计分板 + 数据同步由调用方 grantMilestone 统一处理，此处仅做物品替换
    }

    /** 将物品列表中所有冒险的开始替换为终点（每份独立实例），返回是否发生替换 */
    private static boolean replaceAllInList(NonNullList<ItemStack> list) {
        boolean any = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).is(ModItems.ADVENTURE_BEGIN.get())) {
                ItemStack endItem = new ItemStack(ModItems.ADVENTURE_END.get());
                replaceStack(list.get(i), endItem);
                list.set(i, endItem);
                any = true;
            }
        }
        return any;
    }

    /** 将旧物品的 NBT 迁移到新物品 */
    private static void replaceStack(ItemStack oldStack, ItemStack newStack) {
        CompoundTag oldTag = oldStack.getOrCreateTag();
        CompoundTag newTag = newStack.getOrCreateTag();
        for (String key : oldTag.getAllKeys()) {
            newTag.put(key, oldTag.get(key));
        }
    }
}
