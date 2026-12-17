package com.ayin90723.adventure_power.mixin;

import com.ayin90723.adventure_power.effect.HealingBlockEffect;
import com.ayin90723.adventure_power.util.DebugLog;
import com.ayin90723.adventure_power.util.HealthUtil;
import com.ayin90723.adventure_power.util.probe.BloodWriteEngine;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 禁疗之触 —— 三层拦截：源头改写 + 低点跟踪 + tick 末钳制。
 * <p>
 * <b>源头层 ({@code setHealth} HEAD)</b>：禁疗期间，若外部把血量往<b>高</b>写
 * （回血请求），<b>先 cancel 原调用</b>（请求不落地）；压回低点分两条路：
 * 对 Boss 走 {@link BloodWriteEngine#execute}（磨血语义写低点，见 {@code onSetHealthHead} 内的
 * 引擎调用），对<b>玩家</b>（{@code healing_block_pvp_enabled=true} 后可达）<b>纯拒绝即止、
 * 不进引擎</b>——玩家是标准数据通道，压回交钳制层（tick TAIL + {@code ServerTickEnd}
 * 双层兜底），见 {@code onSetHealthHead} 的玩家分支。仿 Jerotes 泽林变体"灾害凝视"的 {@code setHealth} 空实现
 * （外部改血直接作废）精神。
 * <p>
 * [审查修 v1.4.9.8] 本段原称"立即用 setHealthLikeAny 压回低点并 cancel 原调用——
 * 真血字段和原版槽都不会被写高，血条不动"，只描述了 Boss 路径、未反映 v1.4.9.5
 * 新增的玩家分支（依据 12-verify-mixin.md §P1-4 终裁：类 javadoc 过期，权威文档
 * docs/能力详解.md:525 已记"对玩家纯拒绝即止不进引擎"，故此处按文档对齐）。
 * 默认配置下（healing_block_pvp_enabled=false + CombatAbilityHandler 早退）玩家分支
 * 不可达，该批只修注释、不动逻辑（死亡抗拒无敌期跳过见类末尾 PVP 分层段，P2-18）。
 * <p>
 * <b>跟踪层 ({@code setHealth} RETURN)</b>：记录每次合法血量下降后的新低点，
 * 只要实体走 {@code LivingEntity.setHealth()} 路径就会同步追踪值（死亡抗拒无敌期除外，
 * 见下方 PVP 分层段）。
 * <p>
 * <b>钳制层 ({@code tick()} TAIL + ServerTickEnd)</b>：tick 末尾做最终检查，
 * 血量高于低点则先直写真血，再走完整 {@code setHealth()} 链——对覆写
 * setHealth 且自写字段/自发包的 Boss（如妖怪的归家灵梦，setHealth →
 * setCombatProgress → 原版槽 + progress 字段 + 网络同步包），仅直写字段
 * 不会触发其客户端同步，血条会停在回满值；走完整链才能让它的同步机制
 * 把低值推给客户端，血条稳定在低点。
 * <p>
 * 覆盖所有回血路径：原版 heal()（LivingHealEvent cancel）、原版 setHealth
 * （HEAD 改写）、重写 setHealth 不调 super 的 Boss（tick 末直写真血兜底）。
 * <p>
 * <b>PVP 分层（v1.4.9.11 审查修 P2-18/DEF-01）</b>：死亡抗拒仍可救场，禁疗只禁治疗/回血、
 * 不禁死亡抗拒。目标处于死亡抗拒无敌期时，本类三层（HEAD 源头拦截 / RETURN 低点更新 /
 * tick 末钳制）一律不介入——救场前致死伤害留下的低点 0 不得把 {@code DeathDefyHandler}
 * 恢复的血量钳回；低点由救场处理器经 {@code HealingBlockEffect.resetTrackedLowPointAfterRescue}
 * 重置为恢复血量，禁疗标记与觉醒易伤保留，无敌结束后钳制以恢复血量为新起点。
 */
@Mixin(value = LivingEntity.class, priority = 2000)
public class HealingBlockMixin {

    /** 源头层：{@code setHealth()} HEAD —— 禁疗期间回血请求取消（玩家纯拒绝即止，Boss 另走引擎压回低点）；死亡抗拒无敌期跳过 */
    @Inject(method = "m_21153_", at = @At("HEAD"), cancellable = true)
    private void onSetHealthHead(float health, CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (self.level().isClientSide()) {
            return;
        }
        if (!HealingBlockEffect.isActive(self)) {
            return;
        }
        // 审查修 P2-18/DEF-01：死亡抗拒无敌期禁疗不介入（源头层同样跳过，避免把无敌期内
        // 合法的血量抬升当作回血请求 cancel；低点已由救场处理器重置为恢复血量）
        if (HealingBlockEffect.isDeathDefyInvulnerable(self)) {
            return;
        }
        Float tracked = HealingBlockEffect.getTrackedHealth(self);
        if (tracked == null) {
            return;
        }
        // 回血请求（写高）：源头掐断 —— 先 cancel 原调用（请求不落地），
        // 压回低点分两条路（Boss 走引擎 / 玩家纯拒绝，见下）
        // [审查修 v1.4.9.8] 本行原称"真血压回低点 + cancel 原调用，原版槽/自写字段都不会被
        // 写高，客户端血条纹丝不动"——该承诺只对 Boss 路径成立；玩家分支仅 cancel 不压回
        // （压回由 tick TAIL 钳制层兜底），与类 javadoc 同批修正，依据 12-verify-mixin.md §P1-4。
        if (health > tracked) {
            DebugLog.healingBlock("[禁疗] setHealth HEAD 拦截回血: {} -> 低点 {}（原请求 {}）",
                self, tracked, health);
            // v1.4.9.5 审查修：PVP 禁疗开放后玩家目标不跑引擎——引擎为 Boss 血量存储设计，
            // 玩家是标准 DataItem 通道（与 clampBack 的玩家 INTERNAL 直写分支同口径，
            // 此前仅 clampBack 配了玩家分支、源头层漏配）。拒写已足够：血量停留当前值，
            // 低点压回由 tick 末钳制层兜底（对玩家走 INTERNAL setHealth 直写）
            if (self instanceof net.minecraft.world.entity.player.Player) {
                ci.cancel();
                return;
            }
            // v1.4.3 二十轮：清盾前置已下沉引擎 execute 磨血分支统一处理（调用点零纪律）；
            // 禁疗语义：cancel 拒绝回血请求无条件执行，写低点交给引擎（清盾后读数≤低点时
            // 引擎磨血通道自然无降向空间不写血）
            // v1.4.2：五层引擎（磨血语义）覆盖静态 Map/加密存储型高级 Boss
            BloodWriteEngine.execute(self, tracked, com.ayin90723.adventure_power.util.DebugLog.EngineCaller.HEALING_BLOCK);
            ci.cancel();
        }
    }

    /** 跟踪层：{@code setHealth()} RETURN 时同步追踪低点 */
    @Inject(method = "m_21153_", at = @At("RETURN"))
    private void onSetHealthReturn(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (self.level().isClientSide()) {
            return;
        }
        if (!HealingBlockEffect.isActive(self)) {
            return;
        }
        // 审查修 P2-18/DEF-01：无敌期不更新低点——救场写回的满血不是新的合法低点，
        // 无敌期内任何 setHealth 都不应把低点下探（否则救场血会被后续钳制回低点）
        if (HealingBlockEffect.isDeathDefyInvulnerable(self)) {
            return;
        }
        Float tracked = HealingBlockEffect.getTrackedHealth(self);
        // 架空参照读数：自定义血条实体（亚波伦）原版槽被架空，getHealthDirect 读到不动值，
        // 跟踪层必须取真实血量才能正确记录低点
        float current = HealthUtil.getEffectiveHealth(self);
        if (tracked != null) {
            float newTracked = Math.min(current, tracked);
            if (newTracked < tracked) {
                DebugLog.healingBlock("[禁疗] setHealth 跟踪: {} → 新低点 {}（原低点 {}）", self, newTracked, tracked);
            }
            HealingBlockEffect.updateTrackedHealth(self, newTracked);
        }
    }

    /**
     * 钳制层：{@code tick()} TAIL —— 实体自身 tick 末尾做最终血量钳制。
     * <p>
     * 注入在 {@code LivingEntity.tick()} 返回点（同一 tick 内、晚于
     * {@code LivingTickEvent} 与该实体本 tick 的药水效果处理）。两点边界：
     * ① {@code ServerTickEvent.END} 是整个服务端 tick 结束后（所有实体
     * tick 完成）才触发，时序晚于本注入点——真正意义上的最后一层是
     * {@code HealingBlockEffect.EventHandler#onServerTickEnd}；
     * ② {@code Mob} 覆写 {@code tick()}（super.tick() → aiStep() → mobTick()），
     * 本注入点在 {@code super.tick()} 返回处，早于其 {@code aiStep()}/{@code mobTick()}
     * ——Boss 若在这两处直写自愈，由 ServerTickEnd 终极钳制兜底。
     * 对标泽林变体"灾害凝视"的血量钳制设计（其钳制在自身 {@code aiStep()} 中
     * 对目标事后压回，存在 1 tick 窗口且无 ServerTickEnd 级兜底）。
     */
    @Inject(method = "m_8119_", at = @At("TAIL"))
    private void onTickTailClamp(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (self.level().isClientSide()) {
            return;
        }
        if (!HealingBlockEffect.isActive(self)) {
            return;
        }
        // 审查修 P2-18/DEF-01：死亡抗拒无敌期跳过 tick 末钳制——原顺序下本层先把救场
        // 血量钳回致死低点 0，DeathDefyMixin tick TAIL 再拉回满血，形成 0↔满血震荡并使
        // 下一 tick baseTick 读到 0 血推进 deathTime/tickDeath。
        if (HealingBlockEffect.isDeathDefyInvulnerable(self)) {
            return;
        }
        Float tracked = HealingBlockEffect.getTrackedHealth(self);
        if (tracked == null) {
            return;
        }
        // 架空参照读数：与 onSetHealthReturn 一致，自定义血条实体取真实血量检测回血
        float current = HealthUtil.getEffectiveHealth(self);
        if (current > tracked) {
            DebugLog.healingBlock("[禁疗] tick 末钳制: {} > {} → 直写 {}", current, tracked, tracked);
            HealingBlockEffect.clampBack(self, tracked);
            current = tracked;
        }
        HealingBlockEffect.updateTrackedHealth(self, Math.min(current, tracked));
    }
}
