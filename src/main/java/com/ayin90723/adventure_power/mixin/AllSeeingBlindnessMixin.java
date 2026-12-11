package com.ayin90723.adventure_power.mixin;

import com.ayin90723.adventure_power.handler.AllSeeingHandler;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 全视之眼 — 免疫失明（v1.4.9.10）。
 * <p>
 * 注入 {@code LivingEntity.canBeAffected(MobEffectInstance)} HEAD：能力启用时直接返回 false，
 * 失明效果根本不会进入效果表（无 tick 延迟、无 buff 栏闪烁）。
 * <p>
 * 动机：原版同时拥有失明与夜视时，画面渲染为全黑（只能看见脚下），高难整合包常用
 * 永久失明开局；全视之眼会在 tick 里主动施加夜视，二者叠加反而比单失明更糟。
 * <p>
 * 绕过 {@code canBeAffected} 的通道（{@code forceAddEffect}/NBT 直注）由
 * {@link AllSeeingHandler#onTick} 的清除分支兜底；两层共用
 * {@link AllSeeingHandler#blocksBlindness(Player)} 单一判定源。
 */
@Mixin(value = LivingEntity.class, priority = 1900)
public class AllSeeingBlindnessMixin {

    @Inject(method = "m_7301_", at = @At("HEAD"), cancellable = true)
    private void adventure_power$blockBlindness(MobEffectInstance effectInstance,
                                                CallbackInfoReturnable<Boolean> cir) {
        if (effectInstance == null || effectInstance.getEffect() != MobEffects.BLINDNESS) return;
        if (!((Object) this instanceof Player player)) return;
        if (player.level().isClientSide()) return;
        if (AllSeeingHandler.blocksBlindness(player)) {
            cir.setReturnValue(false);
        }
    }
}