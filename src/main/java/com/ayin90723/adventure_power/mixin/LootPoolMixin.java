package com.ayin90723.adventure_power.mixin;

import com.ayin90723.adventure_power.handler.LootAllHandler;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootPool;
import net.minecraft.world.level.storage.loot.entries.LootPoolEntry;
import net.minecraft.world.level.storage.loot.entries.LootPoolEntryContainer;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.functions.LootItemFunctions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

/**
 * 满载而归 - 绕过 pool 级条件 + 打破 weight 单选。
 * <p>
 * 注入 {@link LootPool#addRandomItems(Consumer, LootContext)}（SRG m_79053_）HEAD，
 * 当 {@link LootAllHandler#BYPASS} 标志位为 true 时：
 * <ul>
 *   <li>遍历该 pool 的所有 entries（经 {@link LootPoolAccessor}），每个调用一次 createItemStack
 *       --createItemStack 内部的 canRun 已被 {@link LootPoolEntryContainerMixin} 让总返回 true</li>
 *   <li>cancel 原方法的 weight 抽取 + rolls 滚动逻辑</li>
 *   <li>保留 pool 级 functions 装饰：与原版 {@code addRandomItems} 一样先
 *       {@code LootItemFunction.decorate(LootItemFunctions.compose(functions), consumer, context)}，
 *       再把装饰后的 consumer 交给各 entry 的 createItemStack（entry 级函数仍由 createItemStack 应用）</li>
 * </ul>
 * <p>
 * 效果：每个 entry 至少生成一份（每样一份），无视 pool 级 compositeCondition（原方法不执行，
 * 条件检查被跳过），无视 weight 概率；pool 级 functions（set_count/set_name/耐久/附魔等）照常生效。
 * <p>
 * 标志位隔离：原版掉落 BYPASS=false，走原 weight 抽取，不受影响。
 */
@Mixin(LootPool.class)
public abstract class LootPoolMixin {

    @Inject(method = "m_79053_", at = @At("HEAD"), cancellable = true)
    private void adventure_power$lootAllAddItems(Consumer<ItemStack> consumer, LootContext context, CallbackInfo ci) {
        if (LootAllHandler.BYPASS.get() > 0) {
            LootPoolAccessor accessor = (LootPoolAccessor) (Object) this;
            LootPoolEntryContainer[] entries = accessor.adventure_power$getEntries();
            if (entries != null) {
                // 取消原方法会一并跳过它开头的 pool 级 functions 装饰——此处按原版同款复原：
                // compositeFunction = LootItemFunctions.compose(functions)，decorate 把
                // functions 应用到每份生成的物品（pool 级 conditions 的豁免保持原设计不变）。
                LootItemFunction[] functions = accessor.adventure_power$getFunctions();
                Consumer<ItemStack> decorated = LootItemFunction.decorate(
                    LootItemFunctions.compose(functions != null ? functions : new LootItemFunction[0]),
                    consumer, context);
                for (LootPoolEntryContainer entryContainer : entries) {
                    if (entryContainer != null) {
                        // expand 把 entryContainer 展开为 LootPoolEntry（其内部 canRun 已被
                        // LootPoolEntryContainerMixin 让总返回 true，无视条件），直接调 createItemStack
                        // 生成物品 -- 打破 weight 单选，每个 entry 各生成一份；consumer 为已装饰链
                        entryContainer.expand(context, lootPoolEntry -> lootPoolEntry.createItemStack(decorated, context));
                    }
                }
            }
            ci.cancel();
        }
    }
}
