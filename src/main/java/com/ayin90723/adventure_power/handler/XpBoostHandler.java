package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.ability.Ability;
import com.ayin90723.adventure_power.ability.AbilityRegistry;
import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.util.AbilityGate;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.entity.player.PlayerXpEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;

import java.util.UUID;

/**
 * 经验加成·智识加冕 - 拾取经验球获得的经验×倍率。
 * <p>
 * v1.4.9.11 修 HND-07：原实现在 {@link PlayerXpEvent.PickupXp} 事件内按整球面值立即
 * {@code giveExperiencePoints(补差)}——经验修补已消耗的球值仍补差、后序监听器取消事件时
 * 额外经验已发且不可撤回。现改为两步且不改经验球面值/不直接发经验：
 * <ol>
 *   <li>{@link #onPickupXp}（LOWEST）：仅登记本次拾取的倍率（ThreadLocal，UUID+gameTime）；</li>
 *   <li>{@link #onXpChange}：原版在经验修补之后把<b>真实剩余值</b>交给
 *       {@code Player.giveExperiencePoints}，其内部触发 {@code XpChange} 事件——在此按登记
 *       倍率放大该次真实发放额（{@code setAmount}，不再调用 giveExperiencePoints）。</li>
 * </ol>
 * 被取消的 PickupXp 不会走到 giveExperiencePoints，登记项不被消费；被取消的 XpChange
 * 由原版直接 return（不发放），完全尊重取消语义；经验修补仍按未加成的球值修复耐久。
 * <p>
 * 觉醒：倍率再×倍率。
 */
@EventBusSubscriber(modid = AdventurePower.MODID, bus = Bus.FORGE)
public class XpBoostHandler {

    /** 一次经验球拾取待生效的倍率：只存 UUID + gameTime + 倍率，不持有 Player 引用。
     *  仅由服务端逻辑线程在拾取调用栈内登记，并在同一 tick 的 XpChange 中消费。 */
    private record PendingOrbBoost(UUID playerId, long gameTime, float multiplier) {}

    private static final ThreadLocal<PendingOrbBoost> PENDING_ORB_BOOST = new ThreadLocal<>();

    /**
     * PickupXp（LOWEST）：只登记本次球拾取的倍率，不发放经验、不改经验球 value。
     * 经验修补之后实际剩余值才进入 giveExperiencePoints；若拾取被取消（含后续监听器）
     * 则不会触发 XpChange，登记项因 gameTime 不符在下次 XpChange 被丢弃。
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onPickupXp(PlayerXpEvent.PickupXp event) {
        Player player = event.getEntity();
        if (player.level().isClientSide()) return;
        if (event.isCanceled()) return;
        PENDING_ORB_BOOST.remove();
        AbilityGate.getActiveProgress(player, AbilityIds.XP_BOOST).ifPresent(progress -> {
            Ability ability = AbilityRegistry.get(AbilityIds.XP_BOOST);
            if (ability == null) return;
            float mult = ability.value(AbilityGate.effectiveCount(progress, AbilityIds.XP_BOOST));
            if (progress.isFullyUnlocked()) {
                mult *= ModConfig.AWAKEN_XP_BOOST_MULT.get().floatValue();
            }
            if (mult > 1.0F) {
                PENDING_ORB_BOOST.set(new PendingOrbBoost(player.getUUID(),
                    player.level().getGameTime(), mult));
            }
        });
    }

    /**
     * XpChange：Player.giveExperiencePoints 内的事件（可取消；原版在事件被取消时直接 return）。
     * 只在「同一玩家 + 同一 gameTime」的登记下放大本次真实发放额；其他来源的经验不登记、
     * 不消费、不放大。仅 setAmount，无递归发放；后序监听器取消/改额均照常生效。
     */
    @SubscribeEvent
    public static void onXpChange(PlayerXpEvent.XpChange event) {
        Player player = event.getEntity();
        if (player.level().isClientSide()) return;
        if (event.isCanceled()) return;
        PendingOrbBoost pending = PENDING_ORB_BOOST.get();
        if (pending == null) return;
        if (!pending.playerId().equals(player.getUUID())) return;
        PENDING_ORB_BOOST.remove();
        if (pending.gameTime() != player.level().getGameTime()) return;
        int amount = event.getAmount();
        if (amount <= 0) return;
        // 与原实现同口径的取整：额外额 = round(真实发放额 × (mult-1))，合计 amount + extra
        long extra = Math.round(amount * (pending.multiplier() - 1.0F));
        if (extra > 0) {
            long boosted = (long) amount + extra;
            event.setAmount((int) Math.min(Integer.MAX_VALUE, boosted));
        }
    }

    /**
     * 二次审验 AUDx-07 收窄：登记项只在登记当 tick 有效——经验修补全额消耗经验球、
     * PickupXp 被后序监听器取消等情形不触发 XpChange，登记项若跨 tick 残留，可能在下一次
     * 同 tick 的非经验球来源 XpChange 被误用。tick 末/登出清空，把残留窗口压到同 tick 内
     * 紧邻的下一次 XpChange（极窄边界，无法在不改原版调用栈的前提下彻底消除）。
     */
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            PENDING_ORB_BOOST.remove();
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        PENDING_ORB_BOOST.remove();
    }
}
