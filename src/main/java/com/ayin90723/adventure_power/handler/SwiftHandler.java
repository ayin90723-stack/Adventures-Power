package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.config.ModConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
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
    /** 上 tick 的 walkDist（Entity.move 中 walkDist += 实际水平位移 × 0.6），用于按实际位移回补疾跑饱食消耗 */
    private static final Map<UUID, Double> lastWalkDist = new HashMap<>();

    /** walkDist 增量换算回实际水平位移的系数（Entity.move：walkDist += horizontalDistance × 0.6） */
    private static final double WALK_DIST_TO_HORIZONTAL = 1.0 / 0.6;

    public static void onTick(Player player, IAdventureProgress progress) {
        UUID uuid = player.getUUID();
        if (!progress.isAbilityEnabled(AbilityIds.SWIFT)) {
            // 能力关闭：丢弃位移/推击基准，重新开启首个 tick 不把关闭期间的位移计入补偿
            lastWalkDist.remove(uuid);
            lastPush.remove(uuid);
            return;
        }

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
            lastPush.remove(uuid);
            lastWalkDist.remove(uuid);
            return;
        }

        // 饱食消耗补偿（与原版 Player.checkMovementStatistics 同口径）：
        // 原版只在「着地 + 疾跑」且未走游泳/水中/可攀爬/乘客等提前返回分支时，
        // 按实际水平位移每格收取 0.1 exhaustion（cm = round(水平位移×100)，
        // 消耗 = 0.1 × cm × 0.01）；腾空/游泳/水中分支不收取（或只收 0.01/格）。
        // walkDist 增量只是实际水平位移的 0.6 倍，须除以 0.6 还原后再套原版公式；
        // 补偿量不超过本 tick 原版消耗 × reduction，且写回前 clamp 到 ≥0——
        // FoodData.addExhaustion 只有上限没有下限，负回补会把 exhaustionLevel 扣成负值。
        double walk = player.walkDist;
        Double prev = lastWalkDist.put(uuid, walk);
        float reduction = ModConfig.SWIFT_EXHAUSTION_REDUCTION.get().floatValue();
        if (reduction > 0.0F && prev != null && isVanillaGroundSprintExhaustionTick(player)) {
            double moved = walk - prev;
            // moved <= 0：重生/传送/坐标系切换；moved >= 2（≈实际 3.33 格/tick）：异常跳变——本 tick 不回补
            if (moved > 0.0 && moved < 2.0) {
                double hdist = moved * WALK_DIST_TO_HORIZONTAL;
                int cm = Math.round((float) hdist * 100.0F);
                float vanillaExhaustion = 0.1F * cm * 0.01F;
                float refund = vanillaExhaustion * Math.min(1.0F, reduction);
                if (refund > 0.0F) {
                    var food = player.getFoodData();
                    float current = food.getExhaustionLevel();
                    float next = Math.max(0.0F, current - refund);
                    if (next < current) {
                        food.setExhaustion(next);
                    }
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

    /** 与原版 Player.checkMovementStatistics 的疾跑消耗分支同口径（调用方已保证 isSprinting）：
     *  仅着地且未走游泳/水中/可攀爬/乘客等提前返回分支的 tick，原版才收取 0.1/格疾跑消耗；
     *  其余 tick 原版不收取（或只收 0.01/格），本模组也不补偿。 */
    private static boolean isVanillaGroundSprintExhaustionTick(Player player) {
        return player.onGround()
            && !player.isPassenger()
            && !player.isSwimming()
            && !player.isEyeInFluid(FluidTags.WATER)
            && !player.isInWater()
            && !player.onClimbable();
    }

    public static void onLogout(UUID uuid) {
        lastPush.remove(uuid);
        lastWalkDist.remove(uuid);
    }
}
