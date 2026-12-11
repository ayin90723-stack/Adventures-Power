package com.ayin90723.adventure_power.mixin;

import com.ayin90723.adventure_power.util.AbilityGate;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.util.HealthUtil;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 死亡抗拒 —— 双层拦截（setHealth HEAD + tick TAIL 钳制）。
 * <p>
 * <b>层1 — setHealth HEAD</b>：无敌期间拒绝一切通过 {@code setHealth()} 的降血，
 * 覆盖 {@code hurt()}、{@code actuallyHurt()}、外部直调三条路径。
 * <p>
 * <b>层2 — tick TAIL 钳制</b>：在实体 tick 末尾检测并恢复被 {@code catchSetTrueHealth}
 * （VarHandle 直写 {@code DataItem.value} 字段）绕过的血量。这是唯一能反制
 * RevelationFix 底层字段直写的机制——不经过任何方法调用，只能在 tick 末通过
 * {@link HealthUtil#setAllHealthLikeRaw} 把值写回去。
 *
 * @see RejectHealthManipMixin
 * @see AdventureProgressCapability#onPlayerDeath
 */
@Mixin(value = LivingEntity.class, priority = 1500)
public abstract class DeathDefyMixin {

    /** 死亡抗拒无敌期钳制目标：maxHealth 有限且 >0 时取 maxHealth（= 回满血，支持坚韧之躯等
     *  提升的最大生命值），否则回退本常量。与 DeathDefyHandler.restoreHealth 同公式。
     *  审查修 v1.4.9.10（D4）：原"取 maxHealth 与 20 的较大值"的 20 下限在 maxHealth 被污染
     *  到 (0,20) 时会把钳制目标抬到上限之上，直写出 health > maxHealth 的非法态——该下限已删除。 */
    private static final float DEATH_DEFY_CLAMP_HEALTH = 20.0F;

    // ===== 层1：setHealth() HEAD 拦截 =====

    @Inject(method = "m_21153_", at = @At("HEAD"), cancellable = true)
    private void onSetHealthDeathDefy(float newHealth, CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (!(self instanceof Player player)) return;
        if (player.level().isClientSide()) return;

        float currentHealth = HealthUtil.getHealthDirect(player);
        // 拒绝特殊浮点值：NaN 任何比较都返回 false，+Infinity 被误判为回血
        if (HealthUtil.isSpecialFloat(newHealth)) {
            ci.cancel();
            return;
        }
        if (newHealth >= currentHealth) return;
        // 模组内部降血（vitality 关闭/启用时的血量裁剪等）放行——与 RejectHealthManipMixin/TrueHealthMixin
        // 一致：本拦截防的是外部攻击在无敌期的降血，不拦模组自身的状态维护
        if (HealthUtil.INTERNAL_HEALTH_WRITE.get()) return;

        // 原版 maxHealth clamp 归位放行（与 RejectHealthManip 数据层同批收束）：
        // 无敌期窗口内生命上限下移（药水到期/装备卸下）的合法归位不可拦截——
        // 本层 cancel 后无重放事件，血停新上限之上要等下次 hurt 才自纠。
        // 判定收束 HealthUtil.isMaxHealthClampSettle（三层共用唯一判定源）
        if (HealthUtil.isMaxHealthClampSettle(player, newHealth)) return;

        // ProgressCache 按 tick 缓存 progress 引用，避免 setHealth 高频调用每次 resolve
        // 审查修（收束）：三连门禁走 AbilityGate 唯一判定源（同文件层2 已用同一 API，
        // 此处原为内联拷贝——同一文件两种写法）
        var progress = com.ayin90723.adventure_power.util.ProgressCache.get(player);
        if (progress != null && AbilityGate.isActive(progress, AbilityIds.DEATH_DEFY)
              && progress.isDeathDefyInvulnerable(player.level().getGameTime())) {
            ci.cancel();
        }
    }

    // ===== 层2：tick TAIL 兜底钳制 =====

    /**
     * tick 末尾兜底：反制 {@code catchSetTrueHealth} 通过 VarHandle 直写
     * {@code DataItem.value} 的降血——这是唯一不经过任何方法调用的伤害路径。
     * <p>
     * 比对目标血量和实际血量，若实际血量低于目标则将所有血量相关数据条目
     * 强制写回目标值。目标血量随 {@code getMaxHealth()} 取（未污染时即回满血）；
     * 审查修 v1.4.9.10（D4）起仅当 maxHealth 非有限/非正时回退常量 20，恒不高于上限
     * （旧 {@code max(20, maxHealth)} 在污染到 (0,20) 时会造出 health > maxHealth）。
     */
    @Inject(method = "m_8119_", at = @At("TAIL"))
    private void onTickTailClamp(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (!(self instanceof Player player)) return;
        if (player.level().isClientSide()) return;

        var progress = com.ayin90723.adventure_power.util.ProgressCache.get(player);
        if (progress == null) return;
        if (!AbilityGate.isActive(progress, AbilityIds.DEATH_DEFY)) return;
        if (!progress.isDeathDefyInvulnerable(player.level().getGameTime())) return;

        float current = HealthUtil.getHealthDirect(player);
        // 钳制目标与 DeathDefyHandler.restoreHealth 同公式：maxHealth 有限且 >0 时取 maxHealth，
        // 否则回退常量 20。审查修 v1.4.9.10（D4）：原 max(20, maxHealth) 在 maxHealth 被污染到
        // (0,20) 时目标高于上限，setHealthDirect 直写出 health > maxHealth 的非法态
        // 审查修（遗漏补，与 DeathDefyHandler 同款有限性守卫）：Math.max 对 NaN 传播，
        // maxHealth 被 modifier 通道污染成 NaN 时 clampTarget 也是 NaN → `current < NaN` 恒 false
        // → 本 tick 兜底钳制静默失效（玩家停在 0 血不死也不被救回）；+Inf 时算出 +Inf、写入被
        // 数据层 isSpecialFloat 拦下，同样不放行。降级为下限常量即可（与事件的救场语义一致）
        float maxHealth = player.getMaxHealth();
        float clampTarget = Float.isFinite(maxHealth) && maxHealth > 0.0F
            ? maxHealth : DEATH_DEFY_CLAMP_HEALTH;
        if (current < clampTarget) {
            // catchSetTrueHealth 直写了 DataItem.value → getHealth() 已反映新值
            // setAllHealthLikeRaw 遍历所有血量条目并直接用反射写回，
            // 覆盖 VarHandle 直写的结果。
            // 只走 setHealthDirect 直写：player.setHealth 内部 clamp(value, 0, maxHealth) 会按污染值截断——
            // 审查修 v1.4.9.10 起目标恒 ≤ maxHealth，直写只为绕过方法层拦截（与 DeathDefyHandler 同修复）；
            // TrueHealth backup 由下次 getHealth 惰性同步（DataItem > backup 视为合法回血）
            // [审查修 v1.4.9.8] 门禁评估结论：**不加 isHealBlockedByDeath 门禁**
            // 本层是 N-1 点名与 TrueHealthMixin:581 ③ 同型的"升血"写入点。按 13-verify-event.md
            // §原#1 终裁（"成立但影响被显著夸大 → 降为 P2/P3"）+ 本轮独立核对，本点无需补门禁：
            //   - 本层门禁是 isDeathDefyInvulnerable(gameTime)（本方法上方的无敌期判定），与 backup 无关；
            //     其真正写出升量的场景「无敌期 + 当前血量 < clampTarget」中，DeathDefyHandler 触发时
            //     已 setHealthDirect 到还原值并同步 backup，故此处写入与真血链路是同一语义值
            //     （恒等重写，见 verify §原#1(c) 的不变量论证）。
            //   - 补 isHealBlockedByDeath 会在其**唯一可达场景**（原生死亡中、血量 0）使本层完全
            //     停止工作，而该场景恰是"die 动画期间延迟到账伤害"需要下限保护、且
            //     DeathDefyHandler.invulEnd 已设置、语义上正应受本层保护之处 —— 收益 0、代价非零
            //     （verify §原#1(e) 明确"不建议实施原报告的补丁"）。
            //   - N-1 点名的三点已全部评估：本处 + TrueHealthMixin:581（条件自否定，见该处注释）
            //     + HealingBlockMixin.onTickTailClamp（写向相反=降向，不适用）。
            HealthUtil.setHealthDirect(player, clampTarget);
        }
    }
}
