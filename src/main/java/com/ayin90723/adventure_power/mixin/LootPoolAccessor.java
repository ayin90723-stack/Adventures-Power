package com.ayin90723.adventure_power.mixin;

import net.minecraft.world.level.storage.loot.LootPool;
import net.minecraft.world.level.storage.loot.entries.LootPoolEntryContainer;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 {@link LootPool#entries} 与 {@link LootPool#functions} 字段
 * （package-private final）。
 * <p>
 * 供 {@link LootPoolMixin} 在满载而归额外滚取时：
 * <ul>
 *   <li>遍历 pool 的所有 entries，实现"每样一份"（打破 weight 单选）</li>
 *   <li>读取 pool 级 functions，经 {@code LootItemFunctions.compose + LootItemFunction.decorate}
 *       在取消原 {@code addRandomItems} 后复原与原版一致的 pool 级装饰链（数量/名称/耐久/附魔等）</li>
 * </ul>
 */
@Mixin(LootPool.class)
public interface LootPoolAccessor {

    @Accessor("entries")
    LootPoolEntryContainer[] adventure_power$getEntries();

    @Accessor("functions")
    LootItemFunction[] adventure_power$getFunctions();
}
