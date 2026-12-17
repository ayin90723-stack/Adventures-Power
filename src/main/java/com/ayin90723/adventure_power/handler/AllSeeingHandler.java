package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.AbilityGate;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.util.ProgressCache;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.config.ModConfig;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.player.Player;

/**
 * 全视之眼 - 夜视 + 去雾（下界/末地/水下）。
 * <p>
 * 由 {@link PlayerTickDispatcher} 分发调用（已统一门禁）。服务端 tick 循环刷新
 * 夜视（无图标无粒子，余量刷新避免每 tick 同步）；客户端去雾由
 * {@link AllSeeingClientHandler} + {@link com.ayin90723.adventure_power.ui.ClientHudDataCache#allSeeingEnabled} 处理。
 * <p>
 * 觉醒：威胁雷达（右下角列表）由客户端 {@link com.ayin90723.adventure_power.ui.AllSeeingRadarOverlay}
 * + {@link com.ayin90723.adventure_power.ui.ClientHudDataCache#radarTargets} 渲染，服务端无额外逻辑。
 */
public class AllSeeingHandler {

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    /** 夜视剩余时间低于此值（tick）时刷新。原版闪烁线为 200 tick（10 秒），
     *  默认 400 tick 留足余量，保证剩余永远 > 200，画面永不闪烁。 */
    private static final int NIGHT_VISION_REFRESH_AT = 400;

    /** 原版夜视闪烁线（tick）：剩余低于此值进入强度摆动（画面闪烁） */
    private static final int VANILLA_FLICKER_LINE = 200;

    /** 配置时长 ≤ 闪烁线时的一次性告警（v1.4.0；v1.4.9.5 记录上次告警值——
     *  运行期改配置后再改短仍能再次告警，静态布尔置位不复位的旧问题） */
    private static int lastWarnedDuration = -1;

    /** 玩家 persistentData 根级键：本模组当前施加的隐藏夜视来源声明（v1.4.9.11）。
     *  随玩家 NBT 落盘，跨重登/重启有效；Clone 时由 {@link #transferAppliedMarker} 转移。
     *  取代 v1.4.9.10 的 WeakHashMap<Player,…>（换实体实例即失联，重登后关闭能力清不掉）。 */
    private static final String APPLIED_MARKER_KEY = "MME_AllSeeingHiddenNightVision";

    public static void onTick(Player player, IAdventureProgress progress) {
        if (!progress.isAbilityEnabled(AbilityIds.ALL_SEEING)) {
            // 审查修 v1.4.9.10：能力关闭时移除本模组施加的隐藏夜视（原实现只有添加没有移除路径，
            // 关闭能力后夜视永久残留——效果实例随时间自我续期，玩家无从察觉来源）
            cleanupIfInactive(player);
            return;
        }

        // 审查修 v1.4.9.10：免疫失明——同时拥有失明+夜视时原版渲染为全黑（只能看见脚下），
        // 高难整合包常用永久失明开局。源头拦截见 AllSeeingBlindnessMixin（canBeAffected HEAD）；
        // 此处清除已存在实例，覆盖 forceAddEffect/NBT 直注等绕过 canBeAffected 的通道。
        if (player.hasEffect(MobEffects.BLINDNESS)) {
            player.removeEffect(MobEffects.BLINDNESS);
        }

        // 夜视：剩余低于安全余量时刷新（避免每 tick addEffect 的同步开销）。
        // 原版夜视剩余 < 200 tick 会进入强度摆动（画面闪烁）。
        // v1.4.0：刷新阈值随配置自适应——原固定 400 tick 在配置时长 < 400 时
        // 剩余永远低于阈值导致每 tick 刷新（addEffect 每 tick 同步）。
        // v1.4.9.5 公式修正：refreshAt = min(400, max(200, duration-200))——旧公式
        // max(200, duration-1) 在 duration∈[202,400] 时 refreshAt=duration-1，刷新后
        // 2 tick 即再满足条件（每 2 tick 重发效果包/约 10 包每秒）。新公式下刷新
        // 间隔 = duration-200（≥2），剩余永远 ≥ 200 不闪烁；duration ≤ 200 无法
        // 避免闪烁，启动一次性告警
        int duration = ModConfig.ALL_SEEING_NIGHT_VISION_DURATION.get();
        if (duration <= VANILLA_FLICKER_LINE && lastWarnedDuration != duration) {
            lastWarnedDuration = duration;
            LOGGER.warn(
                "[AllSeeingHandler] ALL_SEEING_NIGHT_VISION_DURATION 配置 {} tick ≤ {}，"
                    + "低于原版闪烁线，夜视画面会闪烁——建议配置 > {}",
                duration, VANILLA_FLICKER_LINE, VANILLA_FLICKER_LINE);
        }
        int refreshAt;
        if (duration <= VANILLA_FLICKER_LINE) {
            // 时长 ≤ 原版闪烁线（配置下限 60）：无法避免闪烁（上方已告警），但刷新阈值
            // 必须小于 duration——旧公式 max(200, duration-200)=200 ≥ duration 使剩余永远
            // < 阈值 → 每 tick 重建并同步。改为半程刷新（最小间隔约 duration/2 tick）。
            refreshAt = Math.max(1, duration / 2);
        } else {
            refreshAt = Math.min(NIGHT_VISION_REFRESH_AT,
                Math.max(VANILLA_FLICKER_LINE, duration - VANILLA_FLICKER_LINE));
        }
        MobEffectInstance existing = player.getEffect(MobEffects.NIGHT_VISION);
        // 二次审验 AUDx-02：来源判定只能认持久标记（本模组实际写入过），不能把任意外部
        // 隐藏 0 级夜视（其它模组/命令 showIcon=false 的无限时长夜视）凭形态认领为本模组来源，
        // 否则关闭能力/门禁失败时 cleanupIfInactive 会误删外部效果。
        boolean markedOurs = player.getPersistentData().getBoolean(APPLIED_MARKER_KEY);
        boolean existingIsOurs = markedOurs && isHiddenNightVision(existing);
        // 审查修（遗漏补，与 resendNightVision 同一根因）：必须排除"无限时长"现存实例。
        // 原条件只看 `existing.getDuration() < refreshAt`，而外部模组给的**无限时长**夜视
        // duration == -1（MobEffectInstance.INFINITE_DURATION）恒满足该不等式 → 每 tick 都调
        // addEffect；而 addEffect 对已存在实例只走 update()（判据 isShorterDurationThan 对
        // 无限时长恒 false）→ 恒返回 false、不发包也不更新 → 每 tick 一次纯浪费的对象分配
        // 与效果表查表（长期挂机场景持续）。无限时长本身无需刷新（客户端若在维度切换后丢包，
        // 由 resendNightVision 的直发包路径修复，那条路径不受本条件影响）。
        // 该守卫与同仓"恩赐永驻"续期（PlayerTickHandler）的既有惯例一致
        // （那里同样是 `effect.getDuration() < 0 → continue`，注释理由即"避免被降级为有限时长
        // 反复重建"）——本处属漏跟该惯例
        if (existing == null
            || (existingIsOurs && existing.getDuration() >= 0 && existing.getDuration() < refreshAt)) {
            // ambient=false, visible=false(无粒子), showIcon=false(无图标)
            player.addEffect(new MobEffectInstance(MobEffects.NIGHT_VISION, duration,
                0, false, false, false));
            // 持久化登记「本模组施加」，供 cleanupIfInactive 判定来源（跨重登/重启有效）
            markApplied(player);
        } else if (existingIsOurs) {
            // 已有本模组来源标记且仍是隐藏夜视（未到刷新阈值）：标记随 persistentData 跨重登
            // 保留，无需再认领外部隐藏实例（v1.4.9.11 二次审验 AUDx-02）。
        }
        // existing 为外部可见/环境/更高等级夜视时不覆盖也不登记（原 addEffect 会把外部可见实例
        // 的 showIcon/ambient 标志改写成隐藏并随后误当本模组来源删除）；等其自然到期后再由
        // existing == null 分支施加本模组隐藏夜视。
    }

    /** 本模组隐藏夜视的判据：无图标、非环境、0 级——外部可见夜视（showIcon=true 或 ambient=true）
     *  与更高等级夜视不命中，后续清理不误删。 */
    private static boolean isHiddenNightVision(MobEffectInstance instance) {
        return instance != null
            && !instance.showIcon()
            && !instance.isAmbient()
            && instance.getAmplifier() == 0;
    }

    /** 持久化声明「当前隐藏夜视由本模组施加」（玩家 persistentData 根级键，随 NBT 落盘）。 */
    private static void markApplied(Player player) {
        var data = player.getPersistentData();
        if (!data.getBoolean(APPLIED_MARKER_KEY)) {
            data.putBoolean(APPLIED_MARKER_KEY, true);
        }
    }

    /** Clone 时转移隐藏夜视来源标记（v1.4.9.11）：非死亡克隆（保留效果）才携带；
     *  死亡时效果已随死亡清除，不携带陈旧标记（防误删重生后外部给予的隐藏夜视）。
     *  由 {@link PlayerStateHandler#onPlayerClone} 与
     *  {@link CapabilityLifecycleHandler#onPlayerClone} 两处 Clone 清理清单调用。 */
    public static void transferAppliedMarker(Player original, Player replacement, boolean wasDeath) {
        if (!wasDeath && original.getPersistentData().getBoolean(APPLIED_MARKER_KEY)) {
            replacement.getPersistentData().putBoolean(APPLIED_MARKER_KEY, true);
        } else {
            replacement.getPersistentData().remove(APPLIED_MARKER_KEY);
        }
    }

    /** 全视之眼失明免疫判定（唯一判定源，供 {@code AllSeeingBlindnessMixin} 与 tick 清除共用）。
     *  审查修 v1.4.9.10：能力启用 + 冒险者身份由 AbilityGate 统一门禁。 */
    public static boolean blocksBlindness(Player player) {
        var progress = ProgressCache.get(player);
        return progress != null && AbilityGate.isActive(progress, AbilityIds.ALL_SEEING);
    }

    /**
     * 移除本模组施加的隐藏夜视（v1.4.9.10 审查修；v1.4.9.11 改持久化来源标记，跨重登/重启有效）。
     * <p>
     * 判据：①玩家 persistentData 中有本模组来源标记（{@link #APPLIED_MARKER_KEY}）
     * ②当前确实存在夜视实例 ③该实例隐藏（无图标、非环境、0 级）——外部可见/环境夜视
     * 不误删，仅放弃本模组来源声明。由 {@link PlayerTickDispatcher} 在「能力关闭」
     * （{@link #onTick} 早退分支）与「门禁失败」（非冒险者/未全解锁）两处调用。
     * 移除后不主动重加；能力重新开启时 onTick 会重新施加并重新登记。
     */
    public static void cleanupIfInactive(Player player) {
        if (player.level().isClientSide()) return;
        var data = player.getPersistentData();
        if (!data.getBoolean(APPLIED_MARKER_KEY)) return;
        MobEffectInstance existing = player.getEffect(MobEffects.NIGHT_VISION);
        if (existing == null) {
            data.remove(APPLIED_MARKER_KEY);
            return;
        }
        if (!isHiddenNightVision(existing)) {
            // 外部可见/环境/更高等级夜视：保留效果，只放弃本模组的来源声明
            data.remove(APPLIED_MARKER_KEY);
            return;
        }
        player.removeEffect(MobEffects.NIGHT_VISION);
        if (!player.hasEffect(MobEffects.NIGHT_VISION)) {
            // 移除成功才清标记；若被外部取消 Remove 事件（效果仍在）保留标记，下 tick 重试
            data.remove(APPLIED_MARKER_KEY);
        }
    }

    /**
     * 本模组自身隐藏夜视的清理授权（二次审验 AUDx-03）：觉醒+恩赐永驻会取消一切正面
     * 效果移除事件（MobEffectEvent.Remove），使 cleanupIfInactive 的 removeEffect 恒被
     * 取消、标记永久残留并每 tick 重试。仅当①持久标记声明为本模组来源②当前实例确为
     * 隐藏夜视③全视之眼当前未激活（能力关闭或冒险者门禁失败）时，允许移除事件放行；
     * 外部/可见/更高等级夜视不命中，正常开启期间他人驱散仍受恩赐永驻保护。
     */
    public static boolean allowsOwnCleanup(Player player, IAdventureProgress progress) {
        if (progress == null) return false;
        if (!player.getPersistentData().getBoolean(APPLIED_MARKER_KEY)) return false;
        if (!isHiddenNightVision(player.getEffect(MobEffects.NIGHT_VISION))) return false;
        return !AbilityGate.isActive(progress, AbilityIds.ALL_SEEING);
    }

    /**
     * 维度切换后强制重发夜视效果（v1.4.0 修复夜视同步慢）。
     * <p>
     * <b>根因（字节码实锤）</b>：两条维度切换路径对效果的同步不对称——传送门
     * {@code ServerPlayer.changeDimension} 发 RespawnPacket 后<b>重发全部活跃效果包</b>
     * （方法体内 getActiveEffects + ClientboundUpdateMobEffectPacket 循环）；而末地出口
     * {@code ServerPlayer.teleportTo}（六参，跨维度 tp 同路径）只发 RespawnPacket
     * <b>不重发效果</b>。客户端 handleRespawn 重建 LocalPlayer（效果表为空）后，
     * 服务端夜视实例还活着、剩余时长未低于刷新阈值（400 tick）→ onTick 的刷新条件
     * 不满足、不补发 → 客户端夜视丢失最长 2400-400=2000 tick（约 100 秒）。
     * 与翱翔 v1.4.0 修复（teleportTo 不重发 abilities）同族。
     * <p>
     * 本方法直接发 {@code ClientboundUpdateMobEffectPacket} 重发实例（与 changeDimension
     * 的同步手段一致），挂 {@code PlayerChangedDimensionEvent}（两条路径均 fire，已验证），
     * 同 tick 恢复。
     * <p>
     * <b>审查修 P2（原"借 addEffect 替换实例触发发包"不可靠）</b>：字节码实证
     * {@code LivingEntity.addEffect} 在已存在同效果实例时只调
     * {@code MobEffectInstance.update}，其返回 false 则 addEffect 直接返回 false、
     * <b>不调 onEffectUpdated（=不发包）</b>；而 update 的时长判据是
     * {@code isShorterDurationThan}（{@code !this.isInfinite() && (this.duration < other.duration
     * || other.isInfinite())}）——现存剩余时长 ≥ 配置时长时不成立，外部模组给的
     * <b>无限时长夜视（duration=-1）更是该判据恒 false</b>。此时客户端 LocalPlayer 重建后
     * 夜视永久丢失——旧实现依赖 onTick 的刷新条件来补发，而该条件对无限时长恒真、只会每 tick
     * 空转重试 addEffect 且永远发不出去（onTick 侧已另行补 `duration >= 0` 守卫止血；
     * 重发本身则改由本方法直发，不依赖任何更新语义）。
     */
    public static void resendNightVision(Player player) {
        if (!(player instanceof net.minecraft.server.level.ServerPlayer sp)) return;
        int duration = ModConfig.ALL_SEEING_NIGHT_VISION_DURATION.get();
        MobEffectInstance existing = player.getEffect(MobEffects.NIGHT_VISION);
        if (existing == null) {
            // 服务端本无夜视（能力刚开启/已被清）：正常添加——新建实例路径必然发包
            player.addEffect(new MobEffectInstance(MobEffects.NIGHT_VISION, duration,
                0, false, false, false));
            // 本路径新建了本模组实例：持久化登记来源供 cleanupIfInactive 移除
            markApplied(player);
            return;
        }
        if (isHiddenNightVision(existing)) {
            // 二次审验 AUDx-02：维度切换只重发实例，不凭“隐藏形态”把外部隐藏夜视认领为
            // 本模组来源（标记只在本模组新建/实际写入实例时登记）。
        }
        sp.connection.send(new net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket(
            sp.getId(), existing));
    }
}
