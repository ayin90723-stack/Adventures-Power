package com.ayin90723.adventure_power.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 暴露 {@link Entity#getPersistentData()} 背后的原始字段（Forge 补丁字段 {@code persistentData}，
 * 不带 SRG 名）。
 * <p>
 * 用途（v1.4.9.10）：{@code HealingBlockEffect.isActive} 位于全服每次 setHealth / heal / tick 的
 * 热路径，原实现调 {@code getPersistentData()} 会为从未使用该通道的实体惰性 {@code new CompoundTag()}
 * （与类注释宣称的"避免惰性分配"相反）。直读字段拿到 null 即短路，零分配。
 * <p>
 * 写路径仍走 {@code getPersistentData()}（需要惰性创建），本 accessor 只用于只读判定。
 */
@Mixin(Entity.class)
public interface EntityPersistentDataAccessor {

    /** 原始 persistentData 字段（可能为 null）；不触发惰性创建。 */
    @Accessor("persistentData")
    CompoundTag adventure_power$getPersistentDataRaw();
}