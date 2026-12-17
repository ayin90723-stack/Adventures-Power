package com.ayin90723.adventure_power.capability;

import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.ability.AbilityRegistry;
import com.ayin90723.adventure_power.milestone.Milestone;
import com.ayin90723.adventure_power.util.AdventureItemNbtUtil;
import com.ayin90723.adventure_power.util.MilestoneRegistry;
import com.ayin90723.adventure_power.util.ScoreboardUtil;
import com.ayin90723.adventure_power.util.SyncUtil;
import com.ayin90723.adventure_power.network.NetworkHandler;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import net.minecraft.ChatFormatting;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.CapabilityManager;
import net.minecraftforge.common.capabilities.CapabilityToken;
import net.minecraftforge.common.capabilities.ICapabilitySerializable;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.event.entity.living.MobEffectEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;
import org.jetbrains.annotations.Nullable;

/**
 * 冒险进度 Capability - 注册/附加/查询/里程碑解锁入口。
 * <p>
 * 原 945 行 GOD 类已拆分，本类现仅保留 Capability 核心：
 * <ul>
 *   <li>Capability 注册与附加（{@link #onAttachCapabilities}）</li>
 *   <li>进度查询（{@link #getAdventureProgress}/{@link #isAdventurer}/{@link #isFullyUnlocked}/{@link #isAbilityAvailable}/{@link #toggleAbility}）</li>
 *   <li>KNOWN_ABILITIES 能力注册表（有序，面板显示顺序）</li>
 *   <li>{@link #grantMilestone} 里程碑解锁唯一入口</li>
 *   <li>pendingScreen 按键面板打开机制</li>
 *   <li>恩赐永驻觉醒（正面效果不可驱散）</li>
 * </ul>
 * 已拆出职责：物品 NBT（{@link AdventureItemNbtUtil}）、同步（{@link SyncUtil}）、
 * 计分板（{@link ScoreboardUtil}）、死亡抗拒（{@link com.ayin90723.adventure_power.handler.DeathDefyHandler}）、
 * 每 tick 处理（{@link com.ayin90723.adventure_power.handler.PlayerTickHandler}）、
 * 生命周期（{@link com.ayin90723.adventure_power.handler.CapabilityLifecycleHandler}）。
 */
@EventBusSubscriber(modid = AdventurePower.MODID, bus = Bus.FORGE)
public class AdventureProgressCapability {

    /** Capability 声明 - Forge 自动注册 */
    public static final Capability<IAdventureProgress> CAPABILITY =
        CapabilityManager.get(new CapabilityToken<>(){});

    /** 等待同步完成后打开的屏幕类型（客户端用） */
    public static final int PENDING_NONE = 0;
    public static final int PENDING_BUFF = 1;
    public static final int PENDING_ABILITY = 2;
    public static final int PENDING_MILESTONE = 3;
    private static int pendingScreen = PENDING_NONE;
    // 审查修 v1.4.9.10：pendingScreen 记录时刻（单调时钟 System.nanoTime()）——同步包迟到时超时作废，
    // 防无关场景突然开屏；审查修 CLI-06：由 wall clock 改为单调时钟，避免 NTP/手动校时跳变扭曲超时语义
    private static long pendingScreenAt = 0L;
    /** 待开屏请求有效期：2 秒（纳秒，与 {@link System#nanoTime()} 同量纲；审查修 CLI-06） */
    private static final long PENDING_SCREEN_TIMEOUT_NANOS = 2_000_000_000L;

    /** 客户端请求同步并计划打开屏幕 */
    public static void requestSyncAndOpenScreen(int screenType) {
        pendingScreen = screenType;
        // 审查修 v1.4.9.10：登记请求时刻（重复请求刷新时刻，取最新一次）
        pendingScreenAt = System.nanoTime();
        NetworkHandler.sendAdventureSyncRequest();
    }

    /**
     * 清除待开屏请求（审查修 CLI-06）。
     * <p>
     * 供客户端登出清理（Forge 客户端登出事件监听器）调用：避免在 A 服/世界按 P 登记的 pending
     * 残留到 B 服/世界，被新会话的登录同步包消费而误开面板。
     * <p>
     * 本类是双端 {@code @EventBusSubscriber} 类，只维护静态 pending 状态、零客户端类引用（Dist 安全）；
     * 调用方监听器位于客户端专用类。
     */
    public static void clearPendingScreen() {
        pendingScreen = PENDING_NONE;
        pendingScreenAt = 0L;
    }

    /** 消费待开屏请求，返回待打开的屏幕类型（{@link #PENDING_NONE} = 无请求或已超时作废）。
     * <p>
     * 审查修 v1.4.9.10（C3）：开屏动作从双端 capability 类收回客户端类（原先经
     * {@code ui.ClientPanelOpener} 直调）——本类是双端 {@code @EventBusSubscriber} 注解类，
     * 专用服务器上 AutomaticEventSubscriber 以 initialize=true 强制加载，常量池里的客户端类
     * 引用在类链接期即触发加载被 RuntimeDistCleaner 拒绝（v1.4.9.4 服务端崩溃修复）。
     * 本方法只做「消费 + 超时裁决」，零客户端类引用；开屏调用方改为
     * {@code ClientPanelOpener.tryOpenPending()}（客户端代码路径，服务端永不加载）。
     */
    public static int consumePendingScreen() {
        if (pendingScreen == PENDING_NONE) return PENDING_NONE;
        int type = pendingScreen;
        pendingScreen = PENDING_NONE;
        // 审查修 v1.4.9.10：超过 2 秒的待开屏请求作废——同步包迟到/重试到达时
        // 不再在无关场景（战斗中、别的界面刚关）突然弹出面板
        // 审查修 CLI-06：单调时钟纳秒差（2 秒 = 2_000_000_000ns；nanoTime 可为负但差值语义不受影响）
        long requestedAt = pendingScreenAt;
        pendingScreenAt = 0L;
        if (System.nanoTime() - requestedAt > PENDING_SCREEN_TIMEOUT_NANOS) {
            return PENDING_NONE;
        }
        return type;
    }

    /** 能力注册表（有序，面板按此顺序显示）。从 AbilityRegistry 注册顺序生成，避免重复维护。 */
    public static final Map<String, Component> KNOWN_ABILITIES = new LinkedHashMap<>();
    static {
        for (var ability : com.ayin90723.adventure_power.ability.AbilityRegistry.ALL.values()) {
            KNOWN_ABILITIES.put(ability.id(), ability.name());
        }
    }

    /** 检查指定能力在当前玩家进度下是否可用（基于里程碑数） */
    public static boolean isAbilityAvailable(Player player, String id) {
        if (!KNOWN_ABILITIES.containsKey(id)) return false;
        if (AbilityRegistry.get(id) == null) return false;
        return getAdventureProgress(player).map(p -> p.isAbilityUnlocked(id)).orElse(false);
    }

    /** Capability 附加资源 ID */
    private static final ResourceLocation ID =
        new ResourceLocation(AdventurePower.MODID, "adventure_progress");

    // ===== 辅助：获取 Capability =====

    public static Optional<IAdventureProgress> getAdventureProgress(Player player) {
        return player.getCapability(CAPABILITY).resolve();
    }

    public static boolean isAdventurer(Player player) {
        return getAdventureProgress(player).map(IAdventureProgress::isAdventurer).orElse(false);
    }

    public static boolean isFullyUnlocked(Player player) {
        return getAdventureProgress(player).map(IAdventureProgress::isFullyUnlocked).orElse(false);
    }

    /** 服务端切换能力开关，返回新状态（true=启用）。仅允许注册表中的能力 ID，且必须是已解锁能力 */
    public static boolean toggleAbility(Player player, String id) {
        if (!KNOWN_ABILITIES.containsKey(id)) return false;
        return getAdventureProgress(player).map(p -> {
            // 门禁：未解锁的能力不允许切换（恶意客户端可写入任意 ID，否则解锁后默认禁用）
            if (!p.isAbilityUnlocked(id)) return false;
            boolean enabled = p.toggleAbility(id);
            // true_health 关闭时重置备份血量，防止重新激活时过时备份
            // 被误判为"非法降血"导致血量恢复（如关闭期间玩家受伤，备份冻结在旧值）
            if (AbilityIds.TRUE_HEALTH.equals(id) && !enabled) {
                p.setBackupHealth(0.0F);
            }
            return enabled;
        }).orElse(false);
    }

    // ===== Attach =====

    @SubscribeEvent
    public static void onAttachCapabilities(AttachCapabilitiesEvent<Entity> event) {
        if (!(event.getObject() instanceof Player)) return;

        AdventureProgress backend = new AdventureProgress();
        LazyOptional<IAdventureProgress> lazy = LazyOptional.of(() -> backend);

        event.addCapability(ID, new ICapabilitySerializable<CompoundTag>() {
            @Override
            public <T> LazyOptional<T> getCapability(Capability<T> cap, @Nullable Direction side) {
                if (cap == CAPABILITY) {
                    return lazy.cast();
                }
                return LazyOptional.empty();
            }

            @Override
            public CompoundTag serializeNBT() {
                return backend.serializeNBT();
            }

            @Override
            public void deserializeNBT(CompoundTag nbt) {
                backend.deserializeNBT(nbt);
            }
        });
    }

    // ===== 里程碑解锁（统一入口，由 AdvancementEventHandler 调用） =====

    /**
     * 授予里程碑并同步所有数据。幂等--已解锁的里程碑不会重复处理。
     * <p>
     * 此方法是里程碑解锁的<b>唯一入口</b>。无论触发源是 Forge 事件、原版成就
     * 还是网络同步，最终都通过此方法完成 Capability 更新 + NBT 同步 + 客户端通知。
     */
    public static void grantMilestone(ServerPlayer player, String milestoneId) {
        grantMilestone(player, milestoneId, false);
    }

    /**
     * 授予里程碑（静默开关版，审查修 v1.4.9.10：C4）。
     * <p>
     * 补回遗漏路径（{@code AdvancementEventHandler.catchUpMissedMilestones}）此前直接调
     * {@link IAdventureProgress#unlockMilestone}，绕过本唯一入口——翱翔同步/觉醒级联/持久化
     * 全靠调用方自补，易漂移。silent=true 静默玩家可感知的反馈（升级音效 / END_ROD 粒子 /
     * 动作栏文案 / 审查修 PRG-07：终点替换时的聊天栏「饰品进化」消息），其余副作用（解锁、
     * 持久化与客户端同步、翱翔飞行、觉醒级联）与正常授予完全一致；补回可能一次命中多个
     * 里程碑，逐条播放反馈会刷屏。
     */
    public static void grantMilestone(ServerPlayer player, String milestoneId, boolean silent) {
        getAdventureProgress(player).ifPresent(progress -> {
            if (!progress.isAdventurer()) return;
            if (progress.isMilestoneUnlocked(milestoneId)) return;

            progress.unlockMilestone(milestoneId);
            // 翱翔飞行立即同步：不等 PlayerStateHandler 下一 tick，
            // 避免两处 TickEvent.Phase.END handler 执行顺序不确定导致的竞态
            if (progress.isAbilityEnabled(AbilityIds.SOAR) && !player.getAbilities().mayfly
                && !player.getAbilities().instabuild && !player.isSpectator()) {
                player.getAbilities().mayfly = true;
                player.onUpdateAbilities();
            }
            SyncUtil.syncCapabilityToPersistent(player, progress);
            AdventureItemNbtUtil.syncAllAdventureItemNbt(player, progress);
            SyncUtil.syncToClient(player);

            // 审查修 v1.4.9.10（C4）：玩家可感知反馈统一挂 silent 开关（音效/粒子/动作栏）
            if (!silent) {
                ServerLevel level = player.serverLevel();
                level.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.PLAYER_LEVELUP, SoundSource.PLAYERS, 1.0F, 1.0F);
                level.sendParticles(ParticleTypes.END_ROD,
                    player.getX(), player.getY() + 1.5, player.getZ(),
                    30, 0.5, 0.5, 0.5, 0.1);
                // 内置里程碑走 lang 键（zh/en 翻译），数据包自定义里程碑用 JSON name 兜底，
                // 避免显示原始 key 或把中文 name 硬塞给英文玩家（统一走 Milestone.displayName()）
                Milestone m = MilestoneRegistry.getById(milestoneId);
                net.minecraft.network.chat.MutableComponent milestoneName = m != null
                    ? m.displayName()
                    : Component.translatable("milestone.adventure_power." + milestoneId);
                player.displayClientMessage(milestoneName.withStyle(ChatFormatting.GREEN), true);
            }

            // ★ 全部里程碑达成 -> 冒险的开始 自动替换为 冒险的终点 + 觉醒级联
            // 不限制最后一个里程碑必须是 ELYTRA，适应任意解锁顺序
            // 审查修 PRG-07：silent 贯穿到终点替换（静默补回不弹「饰品进化」聊天栏消息）
            activateFinalStageIfReady(player, progress, silent);
        });
    }

    /**
     * 全部里程碑达成时的第 11 阶段「冒险者的觉醒」级联（幂等）。
     * <p>
     * 所有解锁路径（grantMilestone / catchUpMissedMilestones / reload 广播）必须走此方法，
     * 否则 10/10 里程碑但觉醒永不激活、终点饰品永不替换，且无自愈路径。
     * <p>本重载等价于 {@code activateFinalStageIfReady(player, progress, false)}（保留终点替换提示）。
     */
    public static void activateFinalStageIfReady(ServerPlayer player, IAdventureProgress progress) {
        activateFinalStageIfReady(player, progress, false);
    }

    /**
     * 带静默开关的第 11 阶段觉醒级联（审查修 PRG-07）。
     *
     * @param silent true 时终点替换不向玩家发送聊天栏「饰品进化」消息（由
     *               {@link #grantMilestone(ServerPlayer, String, boolean)} 的 silent 参数传递，
     *               供成就/触发器补回等静默路径使用）；false 保持普通解锁/恢复路径原有提示
     */
    public static void activateFinalStageIfReady(ServerPlayer player, IAdventureProgress progress, boolean silent) {
        // /reload 后注册表列表已替换，但 validUnlockedCount 是惰性缓存（仅在能力检查时重建）：
        // 先触发重建（isAbilityUnlocked 检测 registryHash 变更），否则陈旧计数会把
        // "数据包删除了玩家已解锁的里程碑"（真实 8/9）误判为全解锁——误激活不可撤销
        progress.isAbilityUnlocked(AbilityIds.AGILITY);
        if (progress.areAllMilestonesUnlocked() && !progress.isFullyUnlocked()) {
            AdventureItemNbtUtil.replaceBeginWithEnd(player, silent);
            progress.activateFullyUnlocked();
            ScoreboardUtil.updateScoreboard(player, true);
            SyncUtil.syncCapabilityToPersistent(player, progress);
            SyncUtil.syncToClient(player);
        }
    }

    // ===== 恩赐永驻觉醒：正面效果无法被驱散 =====

    /**
     * 觉醒后正面效果无法被驱散。监听 MobEffectEvent.Remove，覆盖 removeEffect / removeAllEffects /
     * cureEffects(牛奶桶) 三条主动移除路径；自然过期走独立的 MobEffectEvent.Expired，不受影响。
     * 仅对 BENEFICIAL（正面）效果取消移除，负面/中性照常可清。
     */
    @SubscribeEvent
    public static void onBeneficialEffectRemove(MobEffectEvent.Remove event) {
        LivingEntity entity = event.getEntity();
        if (entity.level().isClientSide()) return;
        if (!(entity instanceof Player player)) return;
        getAdventureProgress(player).ifPresent(progress -> {
            if (!progress.isFullyUnlocked()) return;
            if (!progress.isAbilityEnabled(AbilityIds.PERPETUAL_BLESSING)) return;
            MobEffect effect = event.getEffect();
            if (effect != null && effect.getCategory() == MobEffectCategory.BENEFICIAL) {
                // 二次审验 AUDx-03：本模组全视之眼关闭/门禁失败后清理自身隐藏夜视时，
                // 允许 Remove 事件放行——否则恩赐永驻取消移除，隐藏夜视永久残留且每 tick 重试。
                if (effect == MobEffects.NIGHT_VISION
                    && com.ayin90723.adventure_power.handler.AllSeeingHandler
                        .allowsOwnCleanup(player, progress)) {
                    return;
                }
                event.setCanceled(true);
            }
        });
    }
}
