package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.config.ModConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 加速·追风者 - 疾跑时大幅降低饱食消耗。
 * <p>
 * 由 {@link PlayerTickDispatcher} 分发调用（已统一门禁）。速度加成改由
 * {@link ExplorationAbilityHandler} 同步 MOVEMENT_SPEED 属性（常驻，无图标），
 * 本类仅保留疾跑相关：饱食补偿 + 觉醒推开。
 * <p>
 * 觉醒：疾跑碰撞推开半径内敌对生物（Monster）。
 */
public class SwiftHandler {

    private static final Map<UUID, Long> lastPush = new HashMap<>();
    /** 审查修 v1.4.9.10：上 tick 的 walkDist，用于按实际位移回补疾跑饱食消耗 */
    private static final Map<UUID, Double> lastWalkDist = new HashMap<>();

    public static void onTick(Player player, IAdventureProgress progress) {
        if (!progress.isAbilityEnabled(AbilityIds.SWIFT)) return;

        // 水下额外加速（海豚祝福，无图标无粒子）- 常驻，不限疾跑
        if (player.isInWater()) {
            int dur = ModConfig.SWIFT_WATER_DURATION.get();
            MobEffectInstance dolphin = player.getEffect(MobEffects.DOLPHINS_GRACE);
            // 审查修（遗漏补，同 AllSeeingHandler/恩赐永驻惯例）：排除无限时长现存实例——
            // 原条件对 duration==-1 恒真 → 每 tick 构造实例 + addEffect，而 addEffect 对已存在
            // 实例只走 update()（isShorterDurationThan 对无限时长恒 false）→ 恒 false、不发包，
            // 纯浪费。无限时长无需刷新
            if (dolphin == null
                || (dolphin.getDuration() >= 0 && dolphin.getDuration() < dur / 2)) {
                player.addEffect(new MobEffectInstance(MobEffects.DOLPHINS_GRACE, dur, 0, false, false, false));
            }
        }

        if (!player.isSprinting()) {
            lastPush.remove(player.getUUID());
            lastWalkDist.remove(player.getUUID());
            return;
        }

        // 饱食消耗补偿：按本 tick 实际位移抵消原版疾跑消耗的 reduction 比例。
        // 审查修 v1.4.9.10：原实现每 tick 固定 -0.1×reduction，而原版疾跑消耗是
        // 0.1/格（满速约 0.028/tick），固定回补使 exhaustionLevel 无界负值（addExhaustion
        // 无下限），饥饿系统对疾跑玩家整体停摆。
        float reduction = ModConfig.SWIFT_EXHAUSTION_REDUCTION.get().floatValue();
        if (reduction > 0.0F) {
            double walk = player.walkDist;
            Double prev = lastWalkDist.put(player.getUUID(), walk);
            if (prev != null) {
                double moved = walk - prev;
                // moved <= 0：重生/传送/坐标系切换；moved >= 2：异常跳变——本 tick 不回补
                if (moved > 0.0 && moved < 2.0) {
                    player.getFoodData().addExhaustion((float) (-0.1 * moved * reduction));
                }
            }
        }

        // 觉醒：推开半径内敌对生物
        if (!progress.isFullyUnlocked()) return;
        if (!(player.level() instanceof ServerLevel serverLevel)) return;
        // 限频基准用服务器全局 tick（lastPush 静态 Map 不随 shiftTimers 平移，跨维度会冻结）
        long currentTime = serverLevel.getServer().getTickCount();
        long last = lastPush.getOrDefault(player.getUUID(), -1L);
        if (last != -1L && currentTime - last < 5) return;
        lastPush.put(player.getUUID(), currentTime);

        double radius = ModConfig.AWAKEN_SWIFT_PUSH_RADIUS.get();
        double strength = ModConfig.AWAKEN_SWIFT_PUSH_STRENGTH.get();
        double px = player.getX(), py = player.getY(), pz = player.getZ();
        AABB box = new AABB(px - radius, py - radius, pz - radius, px + radius, py + radius, pz + radius);
        // v1.4.9.1 目标集可配置：默认仅 Monster 子类（避免把中立/被动生物也拉进 AABB 查询再
        // 过滤），awaken_swift_push_monsters_only=false 时一切非玩家生物都会被推开（Player
        // 排除不随配置放开——推玩家属 PVP 位移干扰，不在本开关语义内）
        boolean monstersOnly = ModConfig.AWAKEN_SWIFT_PUSH_MONSTERS_ONLY.get();
        List<LivingEntity> mobs = serverLevel.getEntitiesOfClass(LivingEntity.class, box,
            e -> e != player && e.isAlive()
                && !(e instanceof Player)
                // 审查修 P2：觉醒推开同样过友好火力保护（同影杀 AOE / 净魂光环口径）——
                // monsters_only=false 时"一切非玩家生物"会包含玩家自己驯服的宠物
                && !com.ayin90723.adventure_power.util.FriendlyFireProtection.isOwnerTarget(player, e)
                && (!monstersOnly || e instanceof Monster));
        for (LivingEntity m : mobs) {
            if (m.isRemoved()) continue;
            double dx = m.getX() - px;
            double dz = m.getZ() - pz;
            double dist = Math.sqrt(dx * dx + dz * dz);
            if (dist < 0.1 || dist > radius) continue;
            m.setDeltaMovement(m.getDeltaMovement().add(dx / dist * strength, 0.3, dz / dist * strength));
            m.hurtMarked = true;
        }
    }

    public static void onLogout(UUID uuid) {
        lastPush.remove(uuid);
    }
}
