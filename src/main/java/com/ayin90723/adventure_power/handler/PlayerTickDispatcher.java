package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.input.DoubleJumpHandler;
import com.ayin90723.adventure_power.util.MilestoneTriggerManager;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;

import java.util.HashMap;
import java.util.Map;

/**
 * 玩家 tick 统一分发器 - 一次取 Capability + 门禁，按固定顺序调用各能力 handler。
 * <p>
 * 替代原本 5 个 handler 各自订阅 PlayerTickEvent 的模式（每玩家每 tick 5 次
 * Capability 解析 + 5 次门禁），减少到 1 次。
 * <p>
 * 执行顺序（门禁后）：PlayerTickHandler -> PlayerStateHandler -> ExplorationAbilityHandler
 * -> RecoveryHandler -> KnockbackResistHandler -> FortuneFavorHandler -> MagnetHandler
 * -> AllSeeingHandler -> SwiftHandler -> MilestoneTriggerManager(surviveNight/yBelow/reachY)
 * -> DoubleJumpHandler.onTick。各 handler 的
 * onTick 不再做门禁检查（由本分发器统一做），仅保留业务逻辑。
 * <p>
 * 开局安全网（补发饰品 + 自动激活冒险者）与庇护速度维护需对非冒险者执行，在门禁前调用。
 * tickSafetyNet 修改的是同一 progress 实例，激活结果对下方门禁立即可见（同 tick 分发）。
 */
@EventBusSubscriber(modid = AdventurePower.MODID, bus = Bus.FORGE)
public class PlayerTickDispatcher {

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    /** 异常日志限频间隔（tick）：首次立即记，此后每 1200 tick 最多一条（防刷屏） */
    private static final long ERROR_LOG_BACKOFF_TICKS = 1200;

    /** 各 handler 最近一次异常日志的 gameTime（审查修 v1.4.9.10；服务端主线程单线程访问） */
    private static final Map<String, Long> LAST_ERROR_TICK = new HashMap<>();

    /** 本次分发的 gameTime（runSafely 限频基准；服务端主线程写读） */
    private static long currentGameTime;

    @SubscribeEvent
    public static void onPlayerTick(TickEvent.PlayerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Player player = event.player;
        if (player.level().isClientSide()) return;

        // 死亡态短路（v1.4.9.7，防御纵深）：已死/已移除玩家的 per-tick 能力处理整体无意义，
        // 且是"内部写入复活尸体"这类事故的唯一入口面——实测事故为休养生息把尸体血量抬到 >0，
        // 触发原版重生门禁（ServerGamePacketListenerImpl.handleClientCommand 的
        // `getHealth() > 0 → return`）静默吞掉重生请求，玩家停在"服务端实体已移除、血量 >0"
        // 的幽灵态（挖不了方块/区块与实体跟踪停摆）。此处整体短路后，30 个能力都不会再对
        // 死亡态玩家做任何写入。
        // 判据用 isDeadOrDying()：原版语义即 `!(getHealth() > 0)`，取方法读——真血备份 >0 的
        // 假死态返回备份值（>0）不受影响，假死救场仍由真血链路独立完成。
        if (player.isRemoved() || player.isDeadOrDying()) return;

        // 审查修 v1.4.9.10：runSafely 的异常日志限频基准（服务端主线程写读，无需同步）
        currentGameTime = player.level().getGameTime();

        var progress = AdventureProgressCapability.getAdventureProgress(player).orElse(null);
        // 门禁前：开局安全网（需对非冒险者执行：补发饰品 + 自动激活冒险者）
        runSafely("PlayerTickHandler.tickSafetyNet", () -> PlayerTickHandler.tickSafetyNet(player));

        if (progress == null) return;

        // 门禁前：庇护移动速度维护——else 恢复分支不能受 adventurer 门禁限制
        // （卸下饰品后门禁失效，若只在门禁后执行，庇护写入的 base=0 将永久锁死移动）
        runSafely("PlayerStateHandler.tickSanctuarySpeed",
            () -> PlayerStateHandler.tickSanctuarySpeed(player, progress));

        if (!progress.isAdventurer() && !progress.isFullyUnlocked()) {
            // 审查修 v1.4.9.10：门禁失败（能力关闭/失去冒险者身份）时移除本模组施加的隐藏夜视
            // ——门禁失败后 AllSeeingHandler.onTick 不再被调用，原实现无任何移除路径
            runSafely("AllSeeingHandler.cleanupIfInactive",
                () -> AllSeeingHandler.cleanupIfInactive(player));
            return;
        }

        // 门禁后：按固定顺序分发（顺序不变）
        // 审查修 v1.4.9.10：每个 handler / 触发器独立异常隔离——原直调下任一 handler 抛异常会
        // 中断本 tick 剩余全部分发（一个能力的 bug 静默吞掉后面所有能力）；日志按 name 限频
        runSafely("PlayerTickHandler.onTick", () -> PlayerTickHandler.onTick(player, progress));
        runSafely("PlayerStateHandler.onTick", () -> PlayerStateHandler.onTick(player, progress));
        runSafely("ExplorationAbilityHandler.onTick", () -> ExplorationAbilityHandler.onTick(player, progress));
        runSafely("RecoveryHandler.onTick", () -> RecoveryHandler.onTick(player, progress));
        runSafely("KnockbackResistHandler.onTick", () -> KnockbackResistHandler.onTick(player, progress));
        runSafely("FortuneFavorHandler.onTick", () -> FortuneFavorHandler.onTick(player, progress));
        runSafely("MagnetHandler.onTick", () -> MagnetHandler.onTick(player, progress));
        runSafely("AllSeeingHandler.onTick", () -> AllSeeingHandler.onTick(player, progress));
        runSafely("SwiftHandler.onTick", () -> SwiftHandler.onTick(player, progress));
        // 里程碑触发器检测（原独立 PlayerTickEvent 订阅并入，消除每 tick 重复 resolve）
        runSafely("MilestoneTriggerManager.onTickSurviveNight",
            () -> MilestoneTriggerManager.onTickSurviveNight(player, progress));
        runSafely("MilestoneTriggerManager.onTickYBelow",
            () -> MilestoneTriggerManager.onTickYBelow(player, progress));
        runSafely("MilestoneTriggerManager.onTickReachY",
            () -> MilestoneTriggerManager.onTickReachY(player, progress));
        // 二段跳落地清零（无 capability 依赖，仅需 END phase 每 tick 一次）
        runSafely("DoubleJumpHandler.onTick", () -> DoubleJumpHandler.onTick(player));
    }

    /**
     * 单个 handler / 触发器的异常隔离（审查修 v1.4.9.10）。
     * <p>
     * 逐项 try/catch(Throwable)：任一项抛错只丢失该项本 tick 的处理，后续 handler 照常执行，
     * 调用顺序不变。日志按 name 限频——首次立即记，此后每 {@link #ERROR_LOG_BACKOFF_TICKS}
     * tick 最多一条，防持续性异常刷屏（LOGGER.error 自带栈）。
     */
    private static void runSafely(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            Long last = LAST_ERROR_TICK.get(name);
            if (last == null || currentGameTime - last >= ERROR_LOG_BACKOFF_TICKS) {
                LAST_ERROR_TICK.put(name, currentGameTime);
                LOGGER.error("[PlayerTickDispatcher] {} 执行异常（本 tick 后续 handler 继续执行）", name, t);
            }
        }
    }
}
