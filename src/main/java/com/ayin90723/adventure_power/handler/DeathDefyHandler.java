package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.AbilityGate;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.effect.HealingBlockEffect;
import com.ayin90723.adventure_power.util.ContainerRebuilder;
import com.ayin90723.adventure_power.util.HealthUtil;
import com.ayin90723.adventure_power.util.SyncUtil;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;

import java.util.stream.Collectors;

/**
 * 死亡抗拒 - 监听玩家死亡事件（HIGHEST 优先级），能力启用且冷却结束时取消死亡、回满血、进入无敌。
 * <p>
 * 从 AdventureProgressCapability 拆出。持久化与客户端同步统一走 {@link com.ayin90723.adventure_power.util.SyncUtil}。
 */
@EventBusSubscriber(modid = AdventurePower.MODID, bus = Bus.FORGE)
public class DeathDefyHandler {

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onPlayerDeath(LivingDeathEvent event) {
        // 审查修 P3#2：同优先级其他模组监听器（复活类机制）先取消死亡时不再白耗一次免死
        // 冷却——玩家实际未被本能力救回，取消+回血+写冷却全属无效消耗
        if (event.isCanceled()) return;
        if (!(event.getEntity() instanceof Player player)) return;
        if (player.level().isClientSide()) return;

        // 审查修 P2-19/DEF-02：两段式读取（读空→reviveCaps→重读）——外部 invalidateCaps
        // 窗口内单段 getAdventureProgress 读空会让死亡抗拒在致死事件上静默失效（且死亡
        // 已被放行结算）。服务端玩家复用容器审计同款入口；非 ServerPlayer 自定义子类退化原路径。
        IAdventureProgress progress = player instanceof ServerPlayer sp
            ? ContainerRebuilder.twoStageProgress(sp)
            : AdventureProgressCapability.getAdventureProgress(player).orElse(null);
        if (progress == null) return;
        if (!AbilityGate.isActive(progress, AbilityIds.DEATH_DEFY)) return;

        long currentTime = player.level().getGameTime();
        if (progress.getDeathDefyCooldownEnd() > currentTime) return; // 冷却中

        // 取消死亡
        event.setCanceled(true);

        // 清除所有有害药水效果（必须在 setHealth 之前，否则含降 maxHealth 的效果会导致回不满血）
        player.getActiveEffects().stream()
            .filter(e -> e.getEffect().getCategory() == MobEffectCategory.HARMFUL)
            .map(MobEffectInstance::getEffect)
            .collect(Collectors.toList())
            .forEach(player::removeEffect);
        player.clearFire();

        // 恢复血量：maxHealth 有限且 >0 时取 maxHealth（= 回满血，支持 Vitality 等能力
        // 提升的最大生命值），否则回退 20。
        // 审查修 v1.4.9.10（D4）：原"maxHealth 与 20 的较大值"的 20 下限，在 maxHealth 被
        // 外部模组（如亚波伦结界）临时污染到 (0,20) 时会直写出 health > maxHealth 的非法态，
        // 随后任何原版 setHealth 的内部 clamp 会把血量一次砍掉一大截（"回满血"变"暴跌"）；
        // 现在目标恒 ≤ 上限，且 maxHealth ≥ 20 时与旧值逐字相同（Vitality 语义不变）。
        // 仍走 setHealthDirect 直写：绕开 setHealth 方法层的拦截/钳制链（语义不变）。
        // 审查修 P2（有限性守卫）：Math.max 对 NaN 传播（任一参 NaN 即 NaN）——
        // maxHealth 被外部模组经 modifier 通道污染成 NaN 时，原写法算出 NaN：
        // ① setHealthDirect 走 data.set，而 RejectHealthManipDataMixin 的
        //    isSpecialFloat 判定排在 INTERNAL_HEALTH_WRITE 放行之前 → 写入被 cancel
        //    → 死亡事件已 cancel 而血量仍停在 0（比"复活血量过低"更糟）；
        // ② 若 true_health 启用，NaN 还会被写进 backup，污染真血备份（读取层重建要求
        //    至少一侧有限，两侧同时 NaN 时无法自愈）。降级为 20 即可（maxHealth 非有限/非正
        //    时的回退值，见下方公式）。注：setBaseValue(NaN) 已被 RejectHealthManipAttributeMixin
        //    拦下，但 addTransientModifier/addPermanentModifier 通道未设防
        float maxHealth = player.getMaxHealth();
        // 判定收束：与同批其余守卫统一走 HealthUtil.isSpecialFloat（等价否定式，避免同批两种拼写）
        float restoreHealth = !HealthUtil.isSpecialFloat(maxHealth) && maxHealth > 0.0F
            ? maxHealth : 20.0F;
        // 同公式在 DeathDefyMixin.onTickTailClamp（无敌期钳制目标），两处必须同步改
        HealthUtil.setHealthDirect(player, restoreHealth);
        // v1.4.9（2.5 二连 die 缺口修复）：救场瞬间同步 backup——原依赖"下一次
        // getHealth 惰性同步"（doTick 每 tick 读血，窗口微秒级），但攻击者可同栈打
        // "合法大伤害 hurt（backup 随 HURT_DEPTH 同步归零）→ 死亡抗拒救场 → 紧随
        // 直调 die()"二连击：直调 die 的 backup>0 门禁恰好读到旧值 0 → 死亡事件再次
        // 触发且冷却已进 → 真死。此处同步后，救场瞬间真血即恢复，"死亡抗拒触发 →
        // 真血同步恢复 → 锁定 → 无敌期"闭环（无敌期锁定已由 DeathDefyMixin 双层保证，
        // 缺的只有救场瞬间这一环）。TrueHealthHandler 事件层兜底无此问题（其 cancel
        // 前提本就是 backup > 0，写入值即 backup 值）
        // 审查修（同类问题排查）：仅 true_health 激活时才写——二连 die 第二击的拦截层
        // （TrueHealthServerPlayerMixin / TrueHealthHandler 第一道 / 重生门禁）全带
        // true_health 门禁，未解锁玩家无人消费该值；无条件写入会让 backup>0 残留注入
        // 未解锁玩家（persistentData 持久化，无撤销点），而容器守护链门禁只查
        // isAdventurer+backup>0（无 true_health 检查）会误纳其入受保护名单——容器抹除
        // 自动重建 + repairHealth 拉满血 = 真血效果未解锁生效。此处加门禁后 backup
        // 恢复"仅真血 gated 路径写入"的隐含不变量
        if (progress.isAbilityEnabled(AbilityIds.TRUE_HEALTH)) {
            progress.setBackupHealth(restoreHealth);
        }

        // 写入无敌和冷却结束时间
        long invulEnd = currentTime + ModConfig.DEATH_DEFY_INVUL_DURATION.get();
        long cooldownEnd = currentTime + ModConfig.DEATH_DEFY_COOLDOWN_DURATION.get();
        progress.setDeathDefyInvulEnd(invulEnd);
        progress.setDeathDefyCooldownEnd(cooldownEnd);

        // 审查修 P2-18/DEF-01（PVP 分层）：死亡抗拒仍可救场，禁疗只禁治疗/回血、不禁救场。
        // 救场前的致死伤害已把禁疗低点下探到 0，恢复到 restoreHealth 后把 TRACKED_HEALTH
        // 低点重置为恢复血量——禁疗标记与觉醒易伤保持不清除；无敌期内 HealingBlockMixin /
        // ServerTickEnd 跳过钳制，无敌结束后低点=恢复血量，后续禁疗回血钳制恢复正常。
        HealingBlockEffect.resetTrackedLowPointAfterRescue(player, restoreHealth);

        SyncUtil.syncCapabilityToPersistent(player, progress);
        SyncUtil.syncToClient(player);

        // 觉醒：触发死亡抗拒时自动释放一次免费旅者审判
        if (progress.isFullyUnlocked() && progress.isAbilityEnabled(AbilityIds.ACTIVE_SKILL)) {
            com.ayin90723.adventure_power.skill.ActiveSkillHandler.executeJudgment(
                (ServerPlayer) player);
        }

        if (player.level() instanceof ServerLevel serverLevel) {
            serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.TOTEM_USE, SoundSource.PLAYERS, 1.0F, 1.0F);
            serverLevel.sendParticles(ParticleTypes.TOTEM_OF_UNDYING,
                player.getX(), player.getY() + 1.5, player.getZ(),
                50, 0.5, 0.5, 0.5, 0.3);
        }
    }
}
