package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.AdventurePower;
import com.mojang.logging.LogUtils;
import com.ayin90723.adventure_power.ability.Ability;
import com.ayin90723.adventure_power.ability.AbilityRegistry;
import com.ayin90723.adventure_power.ability.ShadowKillAbility;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.util.DamageUtil;
import com.ayin90723.adventure_power.util.probe.BloodWriteEngine;
import com.ayin90723.adventure_power.util.probe.gate.GateOracle;
import com.ayin90723.adventure_power.util.DebugLog;
import com.ayin90723.adventure_power.util.HealthUtil;
import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.mixin.LivingEntityFieldsAccessor;
import com.ayin90723.adventure_power.util.PersistentDataKeys;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent.BossBarColor;
import net.minecraft.world.BossEvent.BossBarOverlay;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.event.TickEvent.Phase;
import net.minecraftforge.event.TickEvent.ServerTickEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 影杀 (ShadowKill) 能力辅助类。
 * <p>
 * 影杀机制：攻击者在自身 NBT 中维护每个目标的独立"影子血量"，
 * 每次攻击按 (固定值 + 最大生命值 x 比例) 削减影子血量。
 * 影子血量归零时触发饱和式秒杀，绕过一切防御手段直接斩杀目标。
 * 觉醒后，斩杀触发 AOE 链式斩杀：对周围怪物按比例削减影子血量，归零者继续斩杀。
 * <p>
 * 影子血量存储在 <b>攻击者（玩家）</b>侧 persistentData，而非目标侧，
 * 使 Boss 无法通过 NBT 清理/阶段切换等手段逃脱。
 * 每个攻击者对每个目标拥有独立的 BossBar 显示影子血量进度。
 */
@Mod.EventBusSubscriber(modid = AdventurePower.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public class ShadowKillHelper {

    private static final org.slf4j.Logger LOGGER = LogUtils.getLogger();

    // ==================== 影杀 — 影子血量 NBT 键 (攻击者侧存储) ====================
    private static final String NBT_SP_DATA = PersistentDataKeys.SHADOW_HP_DATA;
    private static final String NBT_SP_TOTAL_HP = PersistentDataKeys.SHADOW_HP_TOTAL;
    private static final String NBT_SP_SHADOW_HP = PersistentDataKeys.SHADOW_HP_CURRENT;
    private static final String NBT_SP_END_TIME = PersistentDataKeys.SHADOW_HP_END_TIME;

    /** 防重入：正在斩杀中的目标 */
    private static final Set<UUID> KILLING = ConcurrentHashMap.newKeySet();

    /**
     * 同 tick 去重：防止穿透三连同一 source 双 post 导致影杀调两次（双倍削减）。
     * 审查修 v1.4.9.11（CMB-03/DIF-07）：与 CombatAbilityHandler 三参键同款，key 为
     * (attacker:target:identityHashCode(source))——同一 DamageSource 的重复 post 只结算一次，
     * 同 tick 不同 DamageSource 实例的真实多段命中（多箭/多段）各自结算，不再被二元键吞掉；
     * 多人同 tick 攻击同一目标时不同攻击者互不跳过。
     */
    private static final Set<String> SHADOW_KILL_TICKED = ConcurrentHashMap.newKeySet();

    // 审查修 v1.4.9.11（CMB-11）：原 MISSING_TARGET_TICKS 宽限计数自 C6 改为“查不到不清理”
    // 后已无写入路径（只删不增的死状态），连同 missingKey 与各处清理调用一并删除；
    // 目标有效性清理只认容器事实死亡（见 cleanupInvalidTargets），未加载目标由 NBT 硬过期兜底。

    /**
     * 每攻击者对每目标的影子血量 BossBar：attacker UUID -> target UUID -> bar。
     * <p>多人独立：A、B 同打一 Boss 各有独立 bar 显示各自影子血量，互不干扰；
     * 玩家登出只清自己的 bar，不影响他人；target 死亡时清所有攻击者对该 target 的 bar。</p>
     */
    private static final Map<UUID, Map<UUID, ServerBossEvent>> SHADOW_HP_BARS = new ConcurrentHashMap<>();

    /** 影子血量过期清理 tick 计数器，每 N tick 执行一次全局清理 */
    private static int shadowHpCleanupTick = 0;

    // ==================== 影杀主入口 ====================

    /**
     * 处理影杀：削减攻击者对目标的影子血量，归零时触发斩杀。
     *
     * @param event    LivingHurtEvent 事件
     * @param target   受伤实体
     * @param attacker 攻击玩家
     */
    public static void handleShadowKill(LivingHurtEvent event, LivingEntity target, Player attacker, IAdventureProgress progress) {
        if (target instanceof Player) return;  // PVP 无效
        // 审查修 v1.4.9.11（CMB-06）：不用可覆写/谎报的 isAlive()；只跳过已由容器/字段事实
        // 进入死亡流程的目标（isRemoved/dead/deathTime>0），0 血未死/假死型仍可累积影子进度
        if (isDeathProcessStarted(target)) return;

        // 跳过内部穿透伤害，防重入
        if (DamageUtil.isInternalSource(event.getSource())) return;
        if (KILLING.contains(target.getUUID())) return;
        // 同 tick 去重（审查修 v1.4.9.11 CMB-03）：key 含 DamageSource 身份（与 CombatAbilityHandler
        // 三参键同款）——同一 source 的双 post 只削一次；同 tick 不同 source 的真实第二发照常结算
        int srcId = event.getSource() == null ? 0 : System.identityHashCode(event.getSource());
        if (!SHADOW_KILL_TICKED.add(attacker.getUUID() + ":" + target.getUUID() + ":" + srcId)) return;

        Ability raw = AbilityRegistry.get(AbilityIds.SHADOW_KILL);
        if (!(raw instanceof ShadowKillAbility ability)) return;

        // 影杀为固定值能力（无成长），指令解锁后数值天然一致，无需 count 平移
        float flatDamage = ability.flatDamage();
        float hpRatio = ability.hpRatio();

        // 从攻击者侧读取影子血量
        CompoundTag playerData = attacker.getPersistentData();
        CompoundTag shadowData = playerData.getCompound(NBT_SP_DATA);
        long gameTime = attacker.level().getGameTime();

        // 懒清理过期条目
        cleanupExpiredShadowData(shadowData, gameTime, attacker.getUUID());

        String targetKey = target.getUUID().toString();
        float totalHP, shadowHP;
        boolean isNew = false;

        CompoundTag entry;
        if (shadowData.contains(targetKey)) {
            entry = shadowData.getCompound(targetKey);
            totalHP = entry.getFloat(NBT_SP_TOTAL_HP);
            shadowHP = entry.getFloat(NBT_SP_SHADOW_HP);
        } else {
            totalHP = target.getMaxHealth();
            shadowHP = totalHP;
            isNew = true;
            entry = new CompoundTag();
        }

        // 削减影子血量
        float damage = flatDamage + totalHP * hpRatio;
        shadowHP = Math.max(0.0F, shadowHP - damage);
        DebugLog.shadowKill("[影杀] target={} 影子血量 {} → {}（伤害 {}，{}）",
            target, shadowHP + damage, shadowHP, damage, isNew ? "新目标" : "续削");

        // 写回攻击者侧 NBT（复用 entry，已有条目不需新建）
        entry.putFloat(NBT_SP_TOTAL_HP, totalHP);
        entry.putFloat(NBT_SP_SHADOW_HP, shadowHP);
        entry.putLong(NBT_SP_END_TIME, gameTime + ModConfig.SHADOW_KILL_DATA_EXPIRE_TICKS.get());
        if (isNew) {
            shadowData.put(targetKey, entry);
        }
        playerData.put(NBT_SP_DATA, shadowData);

        // 更新 BossBar
        updateShadowHPBossBar(target, attacker, shadowHP, totalHP);

        // 粒子反馈
        if (target.level() instanceof ServerLevel sl) {
            sl.sendParticles(ParticleTypes.SOUL_FIRE_FLAME,
                target.getX(), target.getY() + target.getBbHeight() * 0.7, target.getZ(),
                5, 0.3, 0.3, 0.3, 0.02);
            if (isNew) {
                sl.sendParticles(ParticleTypes.SCULK_SOUL,
                    target.getX(), target.getY() + target.getBbHeight() * 0.5, target.getZ(),
                    30, 0.8, 0.8, 0.8, 0.05);
            }
        }

        // 影子血量归零 → 饱和式秒杀
        if (shadowHP <= 0.0F) {
            DebugLog.shadowKill("[影杀] 影子归零 → 饱和式秒杀 target={} attacker={}", target, attacker);
            shadowData.remove(targetKey);
            if (shadowData.isEmpty()) {
                playerData.remove(NBT_SP_DATA);
            } else {
                playerData.put(NBT_SP_DATA, shadowData);
            }
            removeShadowHPBossBar(target);

            event.setCanceled(true);  // 取消原事件伤害，避免与下面 hurt() 叠加。
            // 取舍（v1.4.0 审查确认）：cancel 使嗜血的 LOW 优先级攻击吸血跳过本次（不收
            // canceled 事件）——影杀为必杀一击，吸血意义让位于击杀回馈（LivingDeathEvent
            // 仍触发，RecoveryHandler 的击杀回馈正常结算），刻意不在此手动补吸血
            target.setLastHurtByMob(attacker);
            target.setLastHurtByPlayer(attacker);
            executeShadowKill(target, attacker);

            // 觉醒：影杀 AOE 爆炸
            if (progress.isFullyUnlocked()) {
                shadowKillAoe(attacker, target);
            }
        }
    }

    // ==================== 饱和式秒杀 ====================

    /**
     * 饱和式秒杀 — 当 hurt() / die() 全部被拦截时的最终手段。
     * 通过多层移除链逐层递增，确保无 Boss 可拦截。
     * <p>
     * v1.4.0 审查修复：分段异常保护——本方法运行在 LivingHurtEvent 分发链上，任一层
     * 未捕获异常会中断同事件的其他监听器且后续层全部跳过（Boss 停留"0 血未移除"
     * 中间态）。各段独立降级捕获：归零段/战利品段失败不阻断移除段；移除段（⑥~⑨）
     * 逐层捕获，保证任一层失败其余层仍执行。
     * <p>
     * v1.4.6：善后段②~⑨提权为 {@link com.ayin90723.adventure_power.util.ExecutionFinalizer}
     * （处决语义所有者共用工具：影杀处决 + 禁疗终局层"不许活"兜底），本类只保留归零段①①b①c。
     */
    private static void saturationKill(LivingEntity target, DamageSource source) {
        Level level = target.level();
        if (!(level instanceof ServerLevel serverLevel)) return;

        // ① 五层改血引擎归零（v1.4.2：淬魂强化同款，处决语义 writeValue=0）——
        //     L1 setter 扫描 → L2 对象图插针（亚波伦 FloatWrapped/灵梦 CombatProgress，WritePath 缓存）
        //     → L3 类静态容器（GraeMod UomWither CACHE 型）→ L4 广义写路径 → DataItem 兜底。
        //     与淬魂共享 per-class 探针缓存（影子血条磨完首次处决探测，后续直接快路径）；
        //     全层失败时引擎内部 raw 兜底等价于原 setHealthLikeAny 行为
        // ①b 全 float 同步数据保险丝 — 砧板之刃[神]同款：清空所有 float 同步条目，
        //     覆盖"不联动 getHealth 的隐藏 float 条目"（插针发现不了的旁路）。
        //     目标即将被删除，副作用（缩放/动画清零）随实体消失
        // ①c GateOracle 语义开门（v1.4.3）：engine-exhausted（数值探针全败）时改用
        //     isAlive/isDeadOrDying 语义翻转定位存活许可（许可标志/进度/KILL_TOOL 击杀工具），
        //     让目标走正规死亡链（战利品/事件/簿记对方自清，无幽灵残留）——开门优先、
        //     影杀善后兜底：SYNC_DEAD 直接返回；PENDING 轮询等待（超时降级链末端自动补跑
        //     ExecutionFinalizer 善后段，v1.4.6 提权自 finalizeSaturationKill）；FAILED 继续
        //     既有饱和链。淬魂磨血不触发（伤害语义与开门语义冲突，接入点仅在处决）
        // 审查修 v1.4.9.10：gate/gateEntered 提到 try 外——catch 需要判断是否已进入 GateOracle
        GateOracle.OpenResult gate = null;
        boolean gateEntered = false;
        try {
            boolean zeroed = BloodWriteEngine.execute(target, 0.0F, com.ayin90723.adventure_power.util.DebugLog.EngineCaller.SHADOW_KILL);
            // v1.4.3 六轮：触发判据改用容器层事实 isRemoved（五轮的 isAlive 判定被 liveness
            // 覆写骗过——太阳神使 isAlive 覆写按真血计算，写 0 后返回 false"宣称已死"，但
            // isRemoved=false、deathTime=0：die 从未执行，GateOpen 永不触达，移除链杀掉后
            // Integrity 复活。改为：写入失败（exhausted）或实体尚未从世界移除（die 没跑——
            // 影杀语境 hurt 已被拦、die 不会自动执行；死亡表演中的实体 deathTime>0 但
            // isRemoved 仍 false，开门补正规 die 同样合理）即试语义开门。
            // 普通怪 hurt 已死不进 saturationKill；进来的无覆写者由"不适用"快速 FAILED 零退化
            if (!zeroed || !target.isRemoved()) {
                // 审查修 P2（可观测性）：GateOracle 的探针日志走 DebugLog.probe，而该门禁要求
                // 调用方上下文非空——它只在 BloodWriteEngine.execute 的 try 内存在，返回即还原。
                // 若在此直接调 tryOpen，ThreadLocal 已为 null → [GateOracle] 分析/走梯/开门/放弃
                // 全部静默，现场排障拿不到任何证据（同一根因也使 HealingBlockEffect 的终局复验
                // 日志全灭）。故在同步走梯期间显式恢复调用方归属（与本调用点语义一致=影杀）；
                // 窗口末的异步回调由 GateAttempt.caller 快照 + GateOracle.registerPending 一并覆盖
                // （该快照取自本处设置的值，故本处的包裹是异步日志归属的前提，勿删）
                DebugLog.EngineCaller prevCaller = DebugLog.setEngineCaller(DebugLog.EngineCaller.SHADOW_KILL);
                gateEntered = true; // 审查修 v1.4.9.10：已进入 GateOracle（善后可能已在其内部跑过）
                try {
                    gate = GateOracle.tryOpen(target, source,
                        () -> com.ayin90723.adventure_power.util.ExecutionFinalizer.finalizeKill(
                            target, source, serverLevel, DebugLog.EngineCaller.SHADOW_KILL));
                } finally {
                    DebugLog.restoreEngineCaller(prevCaller);
                }
                // SYNC_DEAD=正规链自清（十二轮：死亡表演型 Boss 覆写 remove 延迟容器移除，
                // 服务端已死但客户端收不到包——模型残留直到重进；挂 pending 窗口确认移除后
                // 补发客户端移除包，窗口末仍存活则 finalizeFallback 强制收尾）；
                // PENDING=轮询等待（超时降级自动补跑善后）；
                // FAILED=升级梯全败且善后已由 finalizeFallback 跑过（七轮修复：直接 return，
                // 旧实现落回主流程二次善后——双掉装备/双发死亡事件实测实锤）；NOT_APPLICABLE=
                // 未做任何事（无覆写/开关关/异常），继续原饱和链
                if (gate == GateOracle.OpenResult.SYNC_DEAD) {
                    com.ayin90723.adventure_power.util.ExecutionFinalizer.schedulePostKillSync(
                        target, serverLevel, DebugLog.EngineCaller.SHADOW_KILL);
                    return;
                }
                if (gate != GateOracle.OpenResult.NOT_APPLICABLE) return;
            }
            HealthUtil.zeroAllSynchedFloats(target);
        } catch (Exception e) {
            LOGGER.error("[ShadowKill] 归零段失败（①①b①c），继续移除链 target={}", target, e);
            // 审查修 v1.4.9.10：GateOracle 已进入且未回 NOT_APPLICABLE 时不再补跑处决善后——
            // FAILED 的善后已由 tryOpen 内部 finalizeFallback 跑过、PENDING 已挂轮询，tryOpen
            // 自身抛异常时无法确认，一律按"可能已善后"处理；双跑 = 双发死亡事件 + 双掉战利品。
            // NOT_APPLICABLE（未做任何事）与进入前异常仍按原逻辑落下方 finalizeKill
            if (gateEntered && gate != GateOracle.OpenResult.NOT_APPLICABLE) {
                LOGGER.warn("[ShadowKill] 归零段异常时 GateOracle 已介入（{}），跳过处决善后防双跑 target={}",
                    gate != null ? gate : "tryOpen 未返回", target);
                return;
            }
        }

        com.ayin90723.adventure_power.util.ExecutionFinalizer.finalizeKill(
            target, source, serverLevel, DebugLog.EngineCaller.SHADOW_KILL);
    }

    // ==================== 影杀辅助：BossBar ====================

    private static void updateShadowHPBossBar(LivingEntity target, Player player,
                                               float shadowHP, float totalHP) {
        if (!(player instanceof ServerPlayer sp)) return;
        float progress = totalHP > 0.0F ? Math.max(0.0F, Math.min(1.0F, shadowHP / totalHP)) : 0.0F;
        String nameShadow = String.format("%.1f", shadowHP);
        String nameTotal = String.format("%.1f", totalHP);

        // 双层 computeIfAbsent：每个攻击者对每个目标拥有独立 BossBar，多人同打一 Boss 互不覆盖
        ServerBossEvent bar = SHADOW_HP_BARS
            .computeIfAbsent(player.getUUID(), k -> new ConcurrentHashMap<>())
            .computeIfAbsent(target.getUUID(), uuid -> {
                ServerBossEvent b = new ServerBossEvent(
                    Component.translatable("ability.adventure_power.shadow_kill.bar", nameShadow, nameTotal),
                    BossBarColor.PURPLE, BossBarOverlay.PROGRESS);
                b.setVisible(true);
                return b;
            });
        bar.setName(Component.translatable("ability.adventure_power.shadow_kill.bar", nameShadow, nameTotal));
        bar.setProgress(progress);
        bar.addPlayer(sp);
    }

    private static void removeShadowHPBossBar(LivingEntity target) {
        // target 死亡/斩杀：遍历所有攻击者，移除他们对该 target 的 BossBar
        UUID targetUuid = target.getUUID();
        for (Map<UUID, ServerBossEvent> inner : SHADOW_HP_BARS.values()) {
            ServerBossEvent bar = inner.remove(targetUuid);
            if (bar != null) {
                bar.removeAllPlayers();
            }
        }
    }

    /** 清理 shadowData 中所有已过期的条目及其 BossBar */
    private static void cleanupExpiredShadowData(CompoundTag shadowData, long gameTime, UUID attackerId) {
        java.util.List<String> expired = new java.util.ArrayList<>();
        for (String uuidKey : shadowData.getAllKeys()) {
            CompoundTag entry = shadowData.getCompound(uuidKey);
            if (entry.getLong(NBT_SP_END_TIME) <= gameTime) {
                expired.add(uuidKey);
            }
        }
        for (String uuidKey : expired) {
            shadowData.remove(uuidKey);
            removeShadowHPBossBarByUUID(attackerId, uuidKey);
        }
    }

    /** 按攻击者精准移除某目标的 BossBar（审查修 v1.4.9.11 CMB-10）：只清 attackerId 自己的
     *  内层条目，多人同打一目标时不误删其他攻击者仍在使用的 bar；target 死亡/斩杀的
     *  全量清理仍走 {@link #removeShadowHPBossBar}。 */
    private static void removeShadowHPBossBarByUUID(UUID attackerId, String uuidStr) {
        try {
            UUID targetId = UUID.fromString(uuidStr);
            Map<UUID, ServerBossEvent> inner = SHADOW_HP_BARS.get(attackerId);
            if (inner == null) return;
            ServerBossEvent bar = inner.remove(targetId);
            if (bar != null) bar.removeAllPlayers();
            if (inner.isEmpty()) {
                SHADOW_HP_BARS.remove(attackerId, inner);
            }
        } catch (IllegalArgumentException ignored) {}
    }

    // ==================== 觉醒影杀 AOE ====================

    /**
     * 觉醒影杀 AOE：对斩杀目标周围实体施加影子血量削减，归零时触发斩杀。
     */
    private static void shadowKillAoe(Player attacker, LivingEntity killed) {
        double radius = ModConfig.AWAKEN_SHADOW_KILL_AOE_RADIUS.get();
        float ratio = ModConfig.AWAKEN_SHADOW_KILL_AOE_RATIO.get().floatValue();
        int maxTargets = ModConfig.AWAKEN_SHADOW_KILL_AOE_MAX_TARGETS.get();

        AABB aabb = killed.getBoundingBox().inflate(radius);
        // v1.4.9.1 目标集可配置：默认仅 Monster 子类，awaken_shadow_kill_aoe_monsters_only=false
        // 时一切非玩家生物进 AOE（Player 排除不随配置放开——处决链语义）
        boolean monstersOnly = ModConfig.AWAKEN_SHADOW_KILL_AOE_MONSTERS_ONLY.get();
        java.util.List<LivingEntity> nearby = killed.level().getEntitiesOfClass(LivingEntity.class, aabb,
            // 审查修 v1.4.9.11（CMB-06 同源）：目标集判据同样不用可覆写 isAlive()，
            // 改用容器/字段事实；0 血未死/假死型（尚未进入死亡流程）仍可被 AOE 削减/处决
            e -> e != attacker && e != killed && !isDeathProcessStarted(e)
                && !(e instanceof Player)
                // 审查修 P2：AOE 次级目标必须过友好火力保护——主目标链
                // （CombatAbilityHandler.onLivingHurt:146）有该门禁，AOE 却漏接，
                // 且 executeShadowKill 走内部伤害源会在 onLivingHurt 入口
                // （isInternalSource 早退）绕过它，事件层也兜不住。默认 monsters_only=true
                // 时 Monster 不含宠物故不暴露；改成 false（"一切非玩家生物"）即会链式处决
                // 玩家自己的狼/猫/女仆。与主目标链（CombatAbilityHandler）及觉醒光环/推开
                // 三处同款门禁对齐——全库 isOwnerTarget 共 9 处调用点，本处属"觉醒 AOE 目标集"组
                && !com.ayin90723.adventure_power.util.FriendlyFireProtection.isOwnerTarget(attacker, e)
                && (!monstersOnly || e instanceof net.minecraft.world.entity.monster.Monster));

        int count = 0;
        CompoundTag playerData = attacker.getPersistentData();
        CompoundTag shadowData = playerData.getCompound(NBT_SP_DATA);
        long gameTime = attacker.level().getGameTime();

        // 懒清理过期条目（与 handleShadowKill 保持一致）
        cleanupExpiredShadowData(shadowData, gameTime, attacker.getUUID());

        long expireTicks = ModConfig.SHADOW_KILL_DATA_EXPIRE_TICKS.get();
        for (LivingEntity target : nearby) {
            if (count >= maxTargets) break;

            String targetKey = target.getUUID().toString();
            float totalHP, existingShadow;
            if (shadowData.contains(targetKey)) {
                // 已有条目：保留原始 totalHP 快照，不被目标当前 maxHealth 变化污染
                CompoundTag oldEntry = shadowData.getCompound(targetKey);
                totalHP = oldEntry.getFloat(NBT_SP_TOTAL_HP);
                existingShadow = oldEntry.getFloat(NBT_SP_SHADOW_HP);
            } else {
                totalHP = target.getMaxHealth();
                existingShadow = totalHP;
            }
            float aoeReduction = totalHP * ratio;
            float newShadow = Math.max(0.0F, existingShadow - aoeReduction);

            // 粒子反馈
            if (killed.level() instanceof ServerLevel sl) {
                sl.sendParticles(ParticleTypes.SCULK_SOUL,
                    target.getX(), target.getY() + target.getBbHeight() * 0.5, target.getZ(),
                    10, 0.5, 0.5, 0.5, 0.02);
            }

            // 影子血量归零 → 触发斩杀
            if (newShadow <= 0.0F) {
                shadowData.remove(targetKey);
                removeShadowHPBossBar(target);
                // 审查修 P2（击杀归属）：直杀路径在 executeShadowKill 前显式补归属
                //（见 handleShadowKill），AOE 链漏了——executeShadowKill 走
                // ExecutionFinalizer（不做归属补偿，只有 DeathFinalizer 做），
                // lastHurtByPlayer 保持空 → createLootContext 不注入 LAST_DAMAGE_PLAYER
                // → killed_by_player 类掉落条件失败、死亡消息归属退化、依赖
                // lastHurtByPlayerTime 的击杀统计/稀有掉落失效
                target.setLastHurtByMob(attacker);
                target.setLastHurtByPlayer(attacker);
                executeShadowKill(target, attacker);
                count++;
                continue;
            }

            // 正常削减：写回 NBT
            CompoundTag entry = new CompoundTag();
            entry.putFloat(NBT_SP_TOTAL_HP, totalHP);
            entry.putFloat(NBT_SP_SHADOW_HP, newShadow);
            entry.putLong(NBT_SP_END_TIME, gameTime + expireTicks);
            shadowData.put(targetKey, entry);

            updateShadowHPBossBar(target, attacker, newShadow, totalHP);
            count++;
        }
        if (!shadowData.isEmpty()) {
            playerData.put(NBT_SP_DATA, shadowData);
        } else {
            playerData.remove(NBT_SP_DATA);
        }
    }

    // ==================== 执行斩杀 ====================

    /** 死亡流程是否已由容器/字段事实启动（不读可覆写的 isAlive）：
     *  已移除、dead 字段已置位、或 deathTime>0（死亡动画推进中）。 */
    private static boolean isDeathProcessStarted(LivingEntity target) {
        if (target.isRemoved()) return true;
        LivingEntityFieldsAccessor fields = (LivingEntityFieldsAccessor) target;
        return fields.adventure_power$isDead() || fields.adventure_power$getDeathTime() > 0;
    }

    /**
     * 审查修 v1.4.9.11（CMB-06）：executeShadowKill 之后是否仍需饱和处决链——未移除，且不是
     * "dead 已置位且血量<=0"的正常死亡窗口（原版 tickDeath 会接管移除，不再重复善后）。
     * 0 血未死（dead=false）、假死型（isAlive 谎报 false）以及 dead=true 但血量仍>0 的
     * 活死人/未推进尸体均返回 true，进入 saturationKill 走引擎归零/GateOracle/处决善后。
     */
    private static boolean needsSaturationKill(LivingEntity target) {
        if (target.isRemoved()) return false;
        LivingEntityFieldsAccessor fields = (LivingEntityFieldsAccessor) target;
        return !(fields.adventure_power$isDead() && target.getHealth() <= 0.0F);
    }

    /**
     * 执行影杀斩杀：清无敌帧 → hurt(内部 shadow_kill 伤害源) → saturationKill 兜底。
     * <p>
     * 使用内部伤害源而非普通玩家源：斩杀伤害不会重新触发嗜血吸血/淬魂追加/
     * 影杀影子血量削减等模组能力结算（isInternalSource 统一拦截）。
     * NBT 清理和 BossBar 移除由调用方负责。
     */
    private static void executeShadowKill(LivingEntity target, Player attacker) {
        DamageSource killSource = DamageUtil.createShadowKill(target.level(), attacker);
        CombatAbilityHandler.clearHurtTime(target);
        target.invulnerableTime = 0;
        KILLING.add(target.getUUID());
        try {
            // 用 maxHealth×倍率 替代 Float.MAX_VALUE：足够秒杀任何 Boss，
            // 又不会让其他模组做 amount×ratio 时溢出为 Infinity/NaN 导致异常/卡死。
            // v1.4.9.5 配置化（约定 4）：倍率入 TOML（shadow_kill_damage_multiple，默认 10）
            target.hurt(killSource, target.getMaxHealth()
                * ModConfig.SHADOW_KILL_DAMAGE_MULTIPLE.get().floatValue());
        } finally {
            KILLING.remove(target.getUUID());
        }
        if (needsSaturationKill(target)) {
            saturationKill(target, killSource);
        }
    }

    // ==================== 事件处理器 ====================

    /** 任意实体死亡时，遍历所有在线玩家清理该目标的影子血量数据和 BossBar */
    @SubscribeEvent
    public static void onLivingDeath(LivingDeathEvent event) {
        if (event.isCanceled()) return; // v1.4.0：死亡被其他模组取消（复活类机制）时不清理影子进度
        LivingEntity target = event.getEntity();
        if (target.level().isClientSide()) return;

        removeShadowHPBossBar(target);
        String targetKey = target.getUUID().toString();
        for (Player onlinePlayer : target.level().players()) {
            CompoundTag playerData = onlinePlayer.getPersistentData();
            CompoundTag shadowData = playerData.getCompound(NBT_SP_DATA);
            if (shadowData.contains(targetKey)) {
                // 目标已死：清除该攻击者对应的影子条目
                shadowData.remove(targetKey);
                if (shadowData.isEmpty()) {
                    playerData.remove(NBT_SP_DATA);
                } else {
                    playerData.put(NBT_SP_DATA, shadowData);
                }
            }
        }
    }

    /**
     * 每 N tick 遍历所有在线玩家，清理 persistentData 中过期的影子血量条目
     * 以及对应的 BossBar。防止玩家长时间不攻击导致过期数据/残血条堆积。
     * 周期由 ModConfig.SHADOW_KILL_CLEANUP_INTERVAL 控制。
     */
    @SubscribeEvent
    public static void onServerTick(ServerTickEvent event) {
        if (event.phase != Phase.END) return;

        // 防御性兜底：外部模组 cancel hurt() 导致 ThreadLocal 深度残留时归零
        // （hurt 不跨 tick，tick 末深度必为 0 是不变量，无条件归零安全）
        HealthUtil.resetHurtDepthPerTick();

        // 每 tick 清去重标记（防影杀同 tick 双倍削减）
        SHADOW_KILL_TICKED.clear();

        int interval = ModConfig.SHADOW_KILL_CLEANUP_INTERVAL.get();
        shadowHpCleanupTick++;
        if (shadowHpCleanupTick < interval) return;
        shadowHpCleanupTick = 0;

        MinecraftServer server = event.getServer();
        if (server == null) return;

        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            CompoundTag playerData = sp.getPersistentData();
            CompoundTag shadowData = playerData.getCompound(NBT_SP_DATA);
            if (shadowData.isEmpty()) continue;

            long gameTime = sp.level().getGameTime();
            cleanupExpiredShadowData(shadowData, gameTime, sp.getUUID());
            cleanupInvalidTargets(shadowData, server, sp.getUUID());

            if (shadowData.isEmpty()) {
                playerData.remove(NBT_SP_DATA);
            } else {
                playerData.put(NBT_SP_DATA, shadowData);
            }
        }
    }

    /**
     * 清理 shadowData 中已"死亡"的 target 条目（只认容器事实死亡）。
     * <p>
     * 审查修 v1.4.9.10：删除"目标查不到（{@code level.getEntity(uuid)} 返回 null）连续 2 个清理
     * 周期即清空"的路径——区块卸载/远行时 getEntity 同样返回 null，旧实现会在目标仍存活时把
     * 影子血量与 BossBar 静默抹掉（玩家跨维度或离开加载范围就白磨）。现只认
     * {@link com.ayin90723.adventure_power.util.TrustedRead#isFactuallyDead}（isRemoved/deathTime
     * 容器事实，不受 getHealth/isAlive 覆写影响；0 血未移除的幽灵态不会被误清）。
     * 未加载区块内的目标保持现状，由 NBT_SP_END_TIME 硬过期兜底；死亡事件
     * {@code onLivingDeath} 仍是主清理路径。
     */
    private static void cleanupInvalidTargets(CompoundTag shadowData, MinecraftServer server, UUID attackerId) {
        for (ServerLevel level : server.getAllLevels()) {
            for (String uuidKey : new ArrayList<>(shadowData.getAllKeys())) {
                try {
                    UUID uuid = UUID.fromString(uuidKey);
                    Entity entity = level.getEntity(uuid);
                    if (entity instanceof LivingEntity living
                        && com.ayin90723.adventure_power.util.TrustedRead.isFactuallyDead(living)) {
                        shadowData.remove(uuidKey);
                        removeShadowHPBossBarByUUID(attackerId, uuidKey);
                    }
                } catch (IllegalArgumentException ignored) {}
            }
        }
    }

    /**
     * 玩家登出时清理该玩家关联的所有影子血量 BossBar，
     * 防止 BossBar 持有的 ServerPlayer 引用在玩家离线后变为无效，造成内存泄漏。
     * 影子血量数据本身保留在 persistentData 中，下次登录时继续使用。
     * <p>多人安全：仅移除该攻击者自己的 bar（attacker UUID 为外层 key），
     * 不影响其他玩家对同一目标的 bar。</p>
     */
    @SubscribeEvent
    public static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        Map<UUID, ServerBossEvent> inner = SHADOW_HP_BARS.remove(event.getEntity().getUUID());
        if (inner != null) {
            for (ServerBossEvent bar : inner.values()) {
                bar.removeAllPlayers();
            }
        }
    }

    /**
     * 玩家死亡重生/换维度（Clone）时清理该玩家的影子血量 BossBar，
     * 否则 bar 仍持有死亡旧实例，重生后同目标重复广播浪费带宽（客户端按 UUID 去重不显示重复）。
     * 影子血量数据：死亡清零（刻意设计），维度切换由 CapabilityLifecycleHandler 转移。
     */
    @SubscribeEvent
    public static void onPlayerClone(PlayerEvent.Clone event) {
        UUID attackerId = event.getEntity().getUUID();
        Map<UUID, ServerBossEvent> inner = SHADOW_HP_BARS.remove(attackerId);
        if (inner != null) {
            for (ServerBossEvent bar : inner.values()) {
                bar.removeAllPlayers();
            }
        }
    }
}
