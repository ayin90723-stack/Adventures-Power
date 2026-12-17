package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.TrustedRead;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.ability.Ability;
import com.ayin90723.adventure_power.ability.AbilityRegistry;
import com.ayin90723.adventure_power.ability.SoulQuenchAbility;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.effect.HealingBlockEffect;
import com.ayin90723.adventure_power.util.AbilityGate;
import com.ayin90723.adventure_power.util.DamageUtil;
import com.ayin90723.adventure_power.util.DebugLog;
import com.ayin90723.adventure_power.util.FriendlyFireProtection;
import com.ayin90723.adventure_power.util.HealthUtil;
import com.ayin90723.adventure_power.util.PiercingGazeUtil;
import com.ayin90723.adventure_power.util.probe.BloodWriteEngine;
import com.ayin90723.adventure_power.util.probe.ProbeScales;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingAttackEvent;
import net.minecraftforge.event.entity.living.LivingEvent.LivingTickEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.Map;
import java.util.Set;

/**
 * 战斗类能力效果处理器。
 * <p>
 * 处理 5 种战斗能力的实际效果：
 * <ul>
 *   <li>灵巧 (Agility) — LivingAttackEvent 中概率闪避</li>
 *   <li>伤害抗性 (DamageResist) — LivingHurtEvent 中全伤害减免</li>
 *   <li>淬魂之力 (SoulQuench) — 真实伤害（绕过护甲/抗性）</li>
 *   <li>影杀 (ShadowKill) — 攻击者侧影子血量 + 饱和式秒杀（委托 {@link ShadowKillHelper}）</li>
 *   <li>禁疗之触 (HealingBlock) — 对目标施加禁疗标记</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = AdventurePower.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public class CombatAbilityHandler {


    /**
     * 破敌之眼觉醒禁无敌帧 - 目标侧标记到期时间（gameTime）。
     * 内存表（弱 key）替代 persistentData：标记仅影响当前实体实例，无需持久化，
     * 且避免每 tick 对全服实体做 persistentData 探测。实体 GC 后条目自动释放。
     */
    private static final Map<Entity, Long> PIERCING_GAZE_NO_IFRAME_END =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** 攻击方能力同 tick 结算去重表：v1.4.9.11 起统一使用带伤害源身份的三参键
     *  (attacker:target:identityHashCode(source))，同一 source 的穿透双 post 只结算一次，
     *  同 tick 不同 source 的真实多段命中各自结算。防破敌之眼穿透三连的双重 post
     *  导致淬魂/影杀/禁疗/嗜血同 tick 双结算；ServerTickEvent END 每 tick 清空
     *  （与影杀 SHADOW_KILL_TICKED 同生命周期）。
     *  v1.4.0：嗜血改走 {@link #tryMarkLifestealTick} 独立前缀 key——本表被
     *  CombatAbilityHandler（NORMAL 优先级）对任意玩家攻击者无条件先占位，
     *  共享 key 会让 LOW 优先级的嗜血监听器永远被跳过（v1.3.5 引入的失效 bug） */
    private static final Set<String> COMBAT_TICK_DEDUP = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 攻击方能力同 tick 去重入口（RecoveryHandler 嗜血等跨类调用）：
     *  add 成功 = 本 tick 首次结算；失败 = 已结算过，调用方应跳过 */
    public static boolean tryMarkCombatTick(Player attacker, LivingEntity target) {
        return COMBAT_TICK_DEDUP.add(attacker.getUUID() + ":" + target.getUUID());
    }

    /** 审查修 v1.4.9.10：带伤害源的去重入口——同一 tick 的同一次攻击（含穿透三连的
     *  二次 post，复用同一 DamageSource 实例）只结算一次；不同箭/不同挥击的 source
     *  实例不同，互不吞并（原 (attacker,target) 键会把同 tick 多段真实命中并成一次）。 */
    public static boolean tryMarkCombatTick(Player attacker, LivingEntity target,
                                            net.minecraft.world.damagesource.DamageSource source) {
        int srcId = source == null ? 0 : System.identityHashCode(source);
        return COMBAT_TICK_DEDUP.add(attacker.getUUID() + ":" + target.getUUID() + ":" + srcId);
    }

    /** 嗜血专用同 tick 去重（v1.4.0 新增）：独立前缀 key，与攻击方能力组不互斥——
     *  只防嗜血自身在穿透三连的双重 post 下同 tick 双吸血。
     *  审查修 v1.4.9.11：key 追加 DamageSource 身份（与 {@link #tryMarkCombatTick} 三参键同款），
     *  同 tick 第二发不同 source 的真实命中不再被吞。 */
    public static boolean tryMarkLifestealTick(Player attacker, LivingEntity target,
                                               net.minecraft.world.damagesource.DamageSource source) {
        int srcId = source == null ? 0 : System.identityHashCode(source);
        return COMBAT_TICK_DEDUP.add("lifesteal:" + attacker.getUUID() + ":" + target.getUUID() + ":" + srcId);
    }

    /** 每 tick 清空去重表（tick 末，跨 tick 的攻击不受影响） */
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            COMBAT_TICK_DEDUP.clear();
        }
    }

    // ==================== 1. 灵巧 — 概率闪避 ====================

    @SubscribeEvent
    public static void onLivingAttack(LivingAttackEvent event) {
        if (event.isCanceled()) return;
        LivingEntity receiver = event.getEntity();
        if (!(receiver instanceof Player player)) return;
        if (receiver.level().isClientSide()) return;

        AbilityGate.getActiveProgress(player, AbilityIds.AGILITY).ifPresent(progress -> {
            Ability ability = AbilityRegistry.get(AbilityIds.AGILITY);
            if (ability == null) return;

            float chance = AbilityGate.awakenedRatio(ability,
                AbilityGate.effectiveCount(progress, AbilityIds.AGILITY), progress.isFullyUnlocked());
            if (player.getRandom().nextFloat() < chance) {
                event.setCanceled(true);
                if (player.level() instanceof ServerLevel serverLevel) {
                    serverLevel.sendParticles(ParticleTypes.WITCH,
                        player.getX(), player.getY() + 1.0, player.getZ(),
                        20, 0.4, 0.5, 0.4, 0.15);
                }
            }
        });
    }

    // ==================== 2~5: LivingHurtEvent 入口 ====================

    @SubscribeEvent(receiveCanceled = true)
    public static void onLivingHurt(LivingHurtEvent event) {
        // 事件已发标记（v1.3.3）：任何 post 的 LivingHurtEvent 必然触发本监听器——
        // 标记 = 事件已发的直接证据，供 Layer 0（Player.attack）决定是否补发。
        // 不依赖 Layer 2.5 redirect：redirect 注入失败（require=0 静默失效）时
        // 原版事件照常 post，本监听器照常 mark，Layer 0 据此不重复补发（防淬魂/嗜血双结算）。
        // v1.3.6：按目标实体记录（per-entity），嵌套 hurt（Boss AOE）不污染本实体判定
        PiercingGazeUtil.markVanillaHurtEventPosted(event.getEntity());

        LivingEntity target = event.getEntity();
        if (target.level().isClientSide()) return;

        DamageSource source = event.getSource();

        // 内部伤害源（淬魂/审判）不触发模组能力，防止递归时觉醒标记/易伤/减伤/影杀被重复应用
        if (DamageUtil.isInternalSource(source)) return;

        // 兼容拔刀剑/投射物等 causingEntity 缺失的伤害：通过 resolveAttacker 追溯真正的攻击者
        Entity rawAttacker = PiercingGazeUtil.resolveAttacker(source);

        // 受伤方能力仅处理未取消的事件
        if (!event.isCanceled()) {
            // 审查修 v1.4.9.11（CMB-02）：穿透三连的手动预览事件只用于按 max 合并第三方
            // 加伤/限伤（随后同一 source 会由 actuallyHurt 内 ForgeHooks.onLivingHurt 的真实
            // 事件统一结算），本模组防御方觉醒禁疗易伤只在真实事件应用一次——否则同一命中
            // 会被乘两次（1.2× → 1.44×）。补偿性补发事件（非预览）仍照常应用一次。
            if (!PiercingGazeUtil.isHurtEventPreview(event)) {
                handleHealingBlockVuln(event, target);
            }
            handleDamageResist(event, target);
        }

        // 攻击方能力（取一次 progress 复用，避免每个能力各查一次 Capability）
        if (rawAttacker instanceof Player attacker) {
            if (FriendlyFireProtection.isOwnerTarget(attacker, target)) return;
            // 攻击方伤害能力（淬魂/影杀）不豁免事件取消：v1.3.3 前为"保证生效"不加检查，
            // 该职责已由破敌之眼穿透（手动 post 的事件本身未取消）覆盖——
            // 被其他模组 cancel 的伤害（否定类机制）不再强行结算
            if (event.isCanceled()) return;
            // 同 tick 去重（淬魂/影杀/禁疗/嗜血共享）：穿透三连的手动 post + actuallyHurt 内
            // ForgeHooks 二次 post 会让攻击方能力同 tick 双结算——按 (attacker, target, source 身份)
            // 同 tick 只结算一次（影杀内部 SHADOW_KILL_TICKED 用同款三参键作双保险）。
            // 放在 progress 门禁之后：非冒险者每次命中无需写去重集合（纯微优化，语义不变）
            var progress = AdventureProgressCapability.getAdventureProgress(attacker).orElse(null);
            if (progress == null) return;
            if (!progress.isAdventurer() && !progress.isFullyUnlocked()) return;
            if (!tryMarkCombatTick(attacker, target, event.getSource())) return;

            if (progress.isAbilityEnabled(AbilityIds.HEALING_BLOCK)) handleHealingBlock(event, target, attacker, progress);
            if (progress.isFullyUnlocked() && progress.isAbilityEnabled(AbilityIds.PIERCING_GAZE)) handlePiercingGazeAwakened(event, target, attacker, progress);
            if (progress.isAbilityEnabled(AbilityIds.SOUL_QUENCH)) handleSoulQuench(event, target, attacker, progress);
            if (progress.isAbilityEnabled(AbilityIds.SHADOW_KILL)) ShadowKillHelper.handleShadowKill(event, target, attacker, progress);
        }
    }

    /** 破敌之眼觉醒：破无敌一击后，目标 N tick 内无法获得无敌帧（piercing_gaze+fullyUnlocked 已在 onLivingHurt 门禁） */
    private static void handlePiercingGazeAwakened(LivingHurtEvent event, LivingEntity target, Player attacker, IAdventureProgress progress) {
        // PVP 禁用（v1.4.9.1 可配置，默认 false）：禁无敌帧标记对玩家不生效（与穿透链共用
        // piercing_gaze_pvp_enabled，破敌之眼对玩家目标整体开关）
        // 审查修 v1.4.9.10：复用 shouldPierce 单一门禁（原自建判据缺友伤段，友伤保护在该层
        // 失效；后续新增排除条件只改 shouldPierce 时此处不再漂移）
        if (!PiercingGazeUtil.shouldPierce(event.getSource(), target)) return;
        if (target.invulnerableTime <= 0) return;
        long endTime = target.level().getGameTime() + ModConfig.AWAKEN_PIERCING_GAZE_NO_IFRAME_TICKS.get();
        PIERCING_GAZE_NO_IFRAME_END.put(target, endTime);
    }

    // ==================== 2. 伤害抗性 — 全伤害减免 ====================

    private static void handleDamageResist(LivingHurtEvent event, LivingEntity target) {
        if (!(target instanceof Player player)) return;
        AbilityGate.getActiveProgress(player, AbilityIds.DAMAGE_RESIST).ifPresent(progress -> {
            Ability ability = AbilityRegistry.get(AbilityIds.DAMAGE_RESIST);
            if (ability == null) return;

            float ratio = AbilityGate.awakenedRatio(ability,
                AbilityGate.effectiveCount(progress, AbilityIds.DAMAGE_RESIST), progress.isFullyUnlocked());
            event.setAmount(event.getAmount() * (1.0f - ratio));
        });
    }

    // ==================== 3. 淬魂之力 — 真实伤害 ====================

    /**
     * 淬魂之力：真实百分比伤害，绕过护甲/抗性/无敌帧。
     * <p>
     * 公式：额外伤害 = flatDamage + maxHP×hpRatio + currentHP×hpRatio
     * 通过自定义 DamageSource（bypasses_armor + bypasses_invulnerability +
     * bypasses_enchantments + bypasses_cooldown）施加，若 hurt() 被外部
     * mod 拦截则通过 HealthUtil 直写血量兜底。
     */
    private static void handleSoulQuench(LivingHurtEvent event, LivingEntity target, Player attacker, IAdventureProgress progress) {
        // PVP 分层分支（v1.4.9.1，soul_quench_pvp_enabled 默认 false 整体禁用）：开启后对玩家
        // 仅走"自定义伤害"——下方 hurt(soulStrike) 管线照常结算，受击方真血保护/死亡抗拒等
        // 防御体系公平生效；引擎语义三件对玩家恒短路：①清盾（对象图探测与玩家防御自冲突）
        // ②清无敌帧（保留原版 PVP 节奏）③兜底直写（由下方 `!pvpBranch` 条件在**本调用点**
        // 短路）。措辞更正（2026-09）：`BloodWriteEngine` 内部**没有**玩家守卫——引擎入口只对玩家
        // 跳过"清盾"（Boss 血量存储设计）；"对玩家短路"是各调用点用 pvpBranch 自己做的，
        // 勿误以为引擎能兜底。读侧无冲突：
        // getEffectiveHealth 对玩家=DataItem 直读（只读不写，不碰真血备份通道）。
        // 边界声明（v1.4.9.5 注释对齐实现）：soul_strike 属内部伤害源，onLivingHurt 入口
        // （isInternalSource 早退）不触发受击方伤害抗性/觉醒易伤——淬魂的"真实伤害"语义
        // 本就不吃抗性（与 PVE 一致），PVP 的"公平"指 hurt 管线防御层（死亡抗拒免死/
        // 真血篡改保护）照常工作，非指吃目标抗性
        boolean pvpBranch = target instanceof Player;
        if (pvpBranch && !ModConfig.SOUL_QUENCH_PVP_ENABLED.get()) return;

        // v1.4.3 灵魂打击（破盾，用户构思）：淬魂直击灵魂——护盾类次分量先清零（每刀维持，
        // 对面回充下刀再清）。清盾后 getEffectiveHealth 读到的即真血：下方伤害基准/觉醒
        // 斩杀线/兜底写入全部自动基于真血，多存储合成血 Boss（真血+护盾）恢复单分量模型
        // （识别两级：结构级[getHealth 覆写分量集合 − 死亡判定消费字段，混淆免疫]优先，
        // 名字词根兜底——见 MultiStoreWriter.clearShieldComponents）。普通目标零影响（负缓存空转）
        if (!pvpBranch) {
            com.ayin90723.adventure_power.util.probe.MultiStoreWriter.clearShieldComponents(target);
        }

        int milestones = AbilityGate.effectiveCount(progress, AbilityIds.SOUL_QUENCH);
        Ability raw = AbilityRegistry.get(AbilityIds.SOUL_QUENCH);
        if (!(raw instanceof SoulQuenchAbility ability)) return;

        float flatDamage = ability.flatDamage(milestones);
        float hpRatio = ability.hpRatio(milestones);

        float extraDamage = flatDamage
            + target.getMaxHealth() * hpRatio
            // 架空参照读数：自定义血条 Boss（亚波伦）原版槽被架空，getHealthDirect 读到不动值，
            // 百分比基准必须取真实血量，否则百分比伤害失真
            + HealthUtil.getEffectiveHealth(target) * hpRatio;
        DebugLog.soulQuench("[淬魂] target={} maxHP={} curHP={} flat={} hpRatio={} extraDamage={}",
            target, target.getMaxHealth(), HealthUtil.getEffectiveHealth(target),
            flatDamage, hpRatio, extraDamage);

        if (HealingBlockEffect.isActive(target)) {
            extraDamage *= ModConfig.SOUL_QUENCH_HEALING_BLOCK_MULTIPLIER.get().floatValue();
            DebugLog.soulQuench("[淬魂] 禁疗倍率 ×{} → extraDamage={}",
                ModConfig.SOUL_QUENCH_HEALING_BLOCK_MULTIPLIER.get().floatValue(), extraDamage);
        }

        // 觉醒：斩杀线 — 目标低于阈值 HP 时伤害按配置倍率放大（默认 2.0=翻倍）
        if (progress.isFullyUnlocked()) {
            float threshold = ModConfig.AWAKEN_SOUL_QUENCH_EXECUTE_THRESHOLD.get().floatValue();
            if (HealthUtil.getEffectiveHealth(target) <= target.getMaxHealth() * threshold) {
                extraDamage *= ModConfig.AWAKEN_SOUL_QUENCH_EXECUTE_MULTIPLIER.get().floatValue();
                DebugLog.soulQuench("[淬魂] 觉醒斩杀线触发（≤{}%）：×{} → extraDamage={}",
                    threshold * 100, ModConfig.AWAKEN_SOUL_QUENCH_EXECUTE_MULTIPLIER.get().floatValue(), extraDamage);
            }
        }

        if (extraDamage <= 0.0F) return;

        // 构建穿透伤害类型：绕过护甲/无敌/附魔保护/攻击冷却
        var source = DamageUtil.createSoulStrike(target.level(), attacker);

        float healthBefore = HealthUtil.getEffectiveHealth(target);
        float absorptionBefore = target.getAbsorptionAmount();
        target.hurt(source, extraDamage);
        float healthAfter = HealthUtil.getEffectiveHealth(target);
        float absorptionAfter = target.getAbsorptionAmount();
        // 审查修 v1.4.9.10：判据纳入伤害吸收（与 PiercingGazeUtil 同口径）——只比血量会把
        // "吸收吃掉伤害"误判为 hurt 被拦截，随后引擎再直写全额，资源双倍扣除
        float actualDealt = (healthBefore + absorptionBefore) - (healthAfter + absorptionAfter);
        DebugLog.soulQuench("[淬魂] hurt 结算: 期望={} 实际={} hpBefore={} hpAfter={} alive={}",
            extraDamage, actualDealt, healthBefore, HealthUtil.getEffectiveHealth(target), target.isAlive());

        // 清零无敌帧 + 受击闪烁：hurt() 后原版会将 invulnerableTime 设为 10
        // （PVP 分层分支恒短路：保留原版 PVP 无敌帧节奏，不参与）
        if (!pvpBranch) {
            target.invulnerableTime = 0;
            clearHurtTime(target);
        }

        // 兜底：hurt() 被外部 mod（Boss 限伤/硬上限等）拦截 → 走五层改血引擎
        // v1.4.2：拦截判定容差量纲化（大血量目标读数 ulp 地板，原裸 0.01 下限会误判拦截）
        // （PVP 分层分支恒短路：引擎直写与玩家侧真血防御自冲突——玩家目标 hurt 未生效
        // 就让它未生效，不做直写补刀）
        float epsilon = ProbeScales.interceptTolerance(extraDamage, healthBefore);
        // 审查修（判据收束，约定 14）：存活判定用容器/字段事实，不用可覆写的 isAlive()。
        // isFactuallyDead = isRemoved || dead 字段（fix-a2 起纳入）|| deathTime>0。
        // 审查修 v1.4.9.11（F-01/CMB-01）：本兜底另显式排除 dead 字段与 healthAfter<=0——
        // hurt 内 die() 已执行（dead=true、deathTime==0、尚未移除）或血量已归零的致死一击
        // 绝不进入直写：否则会把刚死目标写回正血（dead=true/health>0 的活死人，甚至触发二次
        // die/双发死亡事件）。“0 血未死/假死型但伤害未致死（healthAfter>0 且 dead=false）”及
        // 血量已降但未死、仅被限伤的拦截路径照常由兜底补足差额。
        boolean deathProcessed = healthAfter <= 0.0F
            || ((com.ayin90723.adventure_power.mixin.LivingEntityFieldsAccessor) target).adventure_power$isDead();
        if (!pvpBranch && !deathProcessed && !TrustedRead.isFactuallyDead(target)
            && actualDealt < extraDamage - epsilon) {
            // 审查修 v1.4.9.10：只补扣"尚未落到血量上的差额"（吸收已吃掉的部分不再重复扣）。
            // 审查修 v1.4.9.11（F-01）：基数必须是 hurt 之后的 healthAfter——actualDealt 已含
            // 已落地的血量伤害 (healthBefore-healthAfter)，从 healthBefore 起算会重复扣已落地
            // 部分（致死时把目标写回正血，部分限伤时甚至治疗）。只补完全未落地的差额且绝不高于当前血量。
            float applied = Math.max(0.0F, actualDealt);
            float remaining = Math.max(0.0F, extraDamage - applied);
            float correctedHealth = Math.max(0.0F, healthAfter - remaining);
            DebugLog.soulQuench("[淬魂] 兜底直写: hp {} → {}（hurt 被拦截/限伤，实际扣 {}，未落地差额 {}）",
                healthAfter, correctedHealth, actualDealt, remaining);
            // 五层引擎：L1 通用 setter → L2 对象图插针 → L3 类静态容器 → 封存补探 → exhausted
            // （L0 hurt 已由上方完成并判定拦截；设计文档 docs/quench-upgrade-proposal.md）
            BloodWriteEngine.execute(target, correctedHealth, DebugLog.EngineCaller.SOUL_QUENCH);
            if (correctedHealth <= 0.0F) {
                // v1.4.5 原则修正（原十七轮"写 0 后对面自然死接管"的前提不成立：die() 服务端
                // 唯一调用点是 hurt() 尾部，直写 0 后普通怪只会被 tickDeath 20 tick 静默移除，
                // 零掉落零经验零事件；"对面自己正规 died"是个别 Boss 自带死亡检查的个例）：
                //  - 磨血区间（写值>0）不碰死亡流程（不变）；
                //  - 本兜底的致死一刀由两条路径收口死亡结算，此处不直接调 DeathFinalizer：
                //    ① 管线内触发（事件由外层 hurt 的 actuallyHurt post）--兜底写发生在
                //    外层 hurt 内部，其尾部 die 检查兜住（直接补会双发 LivingDeathEvent，
                //    die 的事件 post 在 dead 守卫之前，击杀回馈类监听器双结算）；
                //    ② 破敌手动 post 语境--穿透三连收口的 afterPierceFallback 已统一
                //    调 DeathFinalizer 补完原版 die；
                //  - 拦死者不裸调 die（半开门/被对面当遭遇中断恢复，十七轮教训）--处决=影杀。
                // 下方归属补偿保留：兜住拦死者稍后自然死与第三方手动 post 的边角
                clearHurtTime(target);
                target.invulnerableTime = 0;
                target.setLastHurtByMob(attacker);
                target.setLastHurtByPlayer(attacker);
            }
        }

        // 命中反馈：灵魂蓝火粒子（服务端广播，附近玩家可见；0 = 关闭）
        int particleCount = ModConfig.SOUL_QUENCH_PARTICLE_COUNT.get();
        if (particleCount > 0 && target.level() instanceof ServerLevel serverLevel) {
            serverLevel.sendParticles(ParticleTypes.SOUL_FIRE_FLAME,
                target.getX(), target.getY() + target.getBbHeight() * 0.5, target.getZ(),
                particleCount, 0.3, 0.3, 0.3, 0.02);
        }
    }

    /** 清零实体 hurtTime（反射方式），防止个别 Boss 将 hurtTime>0 作为额外无敌判据 */
    public static void clearHurtTime(LivingEntity target) {
        if (target instanceof Player) return; // PVP 保留原版 10tick 无敌窗口
        if (HURT_TIME_FIELD == null) return;
        try {
            HURT_TIME_FIELD.setInt(target, 0);
        } catch (IllegalAccessException ignored) {}
    }

    static final java.lang.reflect.Field HURT_TIME_FIELD;
    static {
        // f_20916_ = hurtTime（f_19802_ 是 invulnerableTime，曾误写该字段导致清除失效）
        HURT_TIME_FIELD = HealthUtil.reflectField(LivingEntity.class, "f_20916_", "hurtTime");
    }


    // ==================== 5. 禁疗之触 — 攻击施加禁疗 ====================

    private static void handleHealingBlock(LivingHurtEvent event, LivingEntity target, Player attacker, IAdventureProgress progress) {
        // PVP 分层分支（v1.4.9.1，healing_block_pvp_enabled 默认 false 整体禁用）：开启后对玩家
        // 挂禁疗标记 + 觉醒易伤——heal/药水回血被拦属常规 PVP 效果；"不许活"的终局层对玩家
        // 恒短路（不随本开关放开）：FORCE_KILL 归零链与终局复验的底层玩家守卫
        // （HealingBlockEffect.scheduleFinalityRecheck / ExecutionFinalizer Player guard）保留；
        // 钳制走玩家专用路径（clampBack 跳过引擎，INTERNAL 直写——v1.4.0 预留方案）
        if (target instanceof Player && !ModConfig.HEALING_BLOCK_PVP_ENABLED.get()) return;
        int milestones = AbilityGate.effectiveCount(progress, AbilityIds.HEALING_BLOCK);
        Ability ability = AbilityRegistry.get(AbilityIds.HEALING_BLOCK);
        if (ability == null) return;

        int durationSeconds = (int) ability.value(milestones);
        int durationTicks = durationSeconds * 20;
        HealingBlockEffect.apply(target, durationTicks);

        if (progress.isFullyUnlocked()) {
            long endTime = target.level().getGameTime() + durationTicks;
            // 觉醒易伤与禁疗同期：内存 + NBT 双源（防 getPersistentData 被重写的 Boss 标记丢失）
            HealingBlockEffect.applyVuln(target, endTime);
        }
    }

    /** 禁疗之触觉醒易伤：被禁疗标记的目标受伤 +X%（与禁疗同期到期）。
     *  审查修 v1.4.9.11：穿透三连的手动预览事件（{@link PiercingGazeUtil#isHurtEventPreview(LivingHurtEvent)}）
     *  不调用本方法，只有真正结算伤害的事件应用一次。 */
    private static void handleHealingBlockVuln(LivingHurtEvent event, LivingEntity target) {
        Long endTime = HealingBlockEffect.getVulnEnd(target);
        if (endTime == null) return;
        if (target.level().getGameTime() > endTime) {
            HealingBlockEffect.removeVuln(target);
            return;
        }
        float mult = ModConfig.AWAKEN_HEALING_BLOCK_VULN.get().floatValue();
        event.setAmount(event.getAmount() * mult);
    }

    /** 破敌之眼觉醒：标记期间目标无法获得无敌帧（内存表快路径，实体未标记时零开销） */
    @SubscribeEvent
    public static void onLivingTick(LivingTickEvent event) {
        LivingEntity entity = event.getEntity();
        if (entity.level().isClientSide()) return;
        // 99% 实体无无敌帧且无标记，先短路再查表
        if (entity.invulnerableTime <= 0) return;
        Long endTime = PIERCING_GAZE_NO_IFRAME_END.get(entity);
        if (endTime == null) return;
        if (entity.level().getGameTime() > endTime) {
            PIERCING_GAZE_NO_IFRAME_END.remove(entity);
            return;
        }
        if (entity.invulnerableTime > 0) {
            entity.invulnerableTime = 0;
        }
    }
}
