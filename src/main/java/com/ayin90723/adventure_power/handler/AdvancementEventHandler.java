package com.ayin90723.adventure_power.handler;

import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.util.AdventureItemNbtUtil;
import com.ayin90723.adventure_power.util.PersistentDataKeys;
import com.ayin90723.adventure_power.util.SyncUtil;
import com.ayin90723.adventure_power.milestone.Milestone;
import com.ayin90723.adventure_power.util.MilestoneRegistry;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.EntityType;
import net.minecraftforge.event.entity.player.AdvancementEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * 成就事件处理器 —— 监听原版成就，匹配里程碑后直接解锁。
 * <p>
 * 不再创建任何模组成就，不依赖 achievement JSON 文件。
 * 玩家进度通过饰品 tooltip 和右键查看。
 */
@EventBusSubscriber(modid = AdventurePower.MODID, bus = Bus.FORGE)
public class AdvancementEventHandler {

    @SubscribeEvent
    public static void onAdvancementEarned(AdvancementEvent.AdvancementEarnEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) return;

        ResourceLocation earnedId = event.getAdvancement().getId();

        // 原版成就 → 匹配里程碑 → 直接解锁
        Milestone linked = MilestoneRegistry.getByAdvancement(earnedId);
        if (linked != null && AdventureProgressCapability.isAdventurer(player)) {
            AdventureProgressCapability.grantMilestone(player, linked.id());
        }
    }

    /**
     * 补回遗漏的里程碑——玩家成为冒险者时，扫描所有已完成的原版成就，
     * 将 Capability 中缺失的里程碑同步回来。静默同步：不播放音效/粒子/动作栏，
     * 也不弹终点替换的聊天栏「饰品进化」消息（silent=true 贯穿 grantMilestone 与终点替换）。
     */
    public static void catchUpMissedMilestones(ServerPlayer player) {
        var progressOpt = AdventureProgressCapability.getAdventureProgress(player);
        if (progressOpt.isEmpty()) return;
        var progress = progressOpt.get();

        boolean anyChanged = false;
        // 审查修 P2-35（PRG-03）：本轮是否应消费夜间标记（循环结束后统一移除，见下）
        boolean consumeNightMarker = false;
        for (Milestone m : MilestoneRegistry.getAll()) {
            if (progress.isMilestoneUnlocked(m.id())) continue;
            // 先检查 advancement
            if (m.advancement() != null) {
                Advancement adv = player.server.getAdvancements().getAdvancement(m.advancement());
                if (adv != null && isAdvancementDone(player, adv)) {
                    // 审查修 v1.4.9.10（C4）：改走 grantMilestone 唯一入口（silent=true——
                    // 补回可能一次命中多个里程碑，逐条播放音效/粒子/动作栏会刷屏；解锁、同步、
                    // 翱翔飞行、觉醒级联等副作用与正常授予一致）
                    AdventureProgressCapability.grantMilestone(player, m.id(), true);
                    anyChanged = true;
                    continue;
                }
            }
            // 再检查 trigger 是否已可触发（8 种类型追赶：survive_night/y_below/first_death/
            // first_trade/first_kill/enter_dimension 支持；reach_y 每 tick 检测天然覆盖，
            // obtain_item 无统计可查——原版无"曾拾取过物品"记录，无法追赶，文档注明）
            if (m.trigger() != null) {
                boolean met = switch (m.trigger().type()) {
                    // 度过首夜判定（v1.4.9.5 修正）：与 MilestoneTriggerManager 的夜间标记
                    // 方案同源——读 persistentData 的过夜标记（isNight 时打、白天消费）。
                    // 旧判定 getDayTime() >= 23000 缺 % 24000：getDayTime 是跨天累计值，
                    // 世界存活 ~19 分钟后恒真，条件退化为 isDay()——从未过夜的玩家白天
                    // 即被补发 first_night；且即便补上取模，23000~24000 日内段与 isDay()
                    //（%24000 < 12000）组合恒 false，原"黎明段"语义本就不可达
                    // 审查修 P2-35（PRG-03）：固定时间维度（下界/末地 hasFixedTime=true）
                    // isNight() 恒 false，必须与 MilestoneTriggerManager.onTickSurviveNight 同口径
                    // 显式排除，否则残留标记在登录 / /reload 补跑时无条件"过夜"解锁；
                    // SLEEP_IN_BED 统计支路不依赖当前维度，保留。
                    case "survive_night" -> {
                        boolean fixedTime = player.level().dimensionType().hasFixedTime();
                        boolean passedNightByMarker = !fixedTime && !player.level().isNight()
                            && player.getPersistentData().getBoolean(PersistentDataKeys.SURVIVE_NIGHT_KEY);
                        yield passedNightByMarker
                            || player.getStats().getValue(Stats.CUSTOM.get(Stats.SLEEP_IN_BED)) > 0;
                    }
                    case "y_below" -> player.getY() < (m.trigger().y() != null ? m.trigger().y() : 0);
                    case "first_death" -> player.getStats().getValue(Stats.CUSTOM.get(Stats.DEATHS)) > 0;
                    case "first_trade" -> player.getStats().getValue(Stats.CUSTOM.get(Stats.TALKED_TO_VILLAGER)) > 0;
                    case "first_kill" -> {
                        if (m.trigger().entity() == null) yield false;
                        EntityType<?> type = ForgeRegistries.ENTITY_TYPES.getValue(m.trigger().entity());
                        yield type != null && player.getStats().getValue(Stats.ENTITY_KILLED.get(type)) > 0;
                    }
                    // 当前所在维度 == 目标维度 -> 已进入过（追赶用现查即可）
                    case "enter_dimension" -> m.trigger().dimension() != null
                        && player.level().dimension().location().equals(m.trigger().dimension());
                    // obtain_item 无统计可查（原版无"曾拾取过物品"记录），无法追赶——文档注明
                    default -> false;
                };
                if (met) {
                    // 审查修 v1.4.9.10（C4）：改走 grantMilestone 唯一入口（silent=true——
                    // 补回可能一次命中多个里程碑，逐条播放音效/粒子/动作栏会刷屏；解锁、同步、
                    // 翱翔飞行、觉醒级联等副作用与正常授予一致）
                    AdventureProgressCapability.grantMilestone(player, m.id(), true);
                    // 审查修 P2-35（PRG-03）：标记消费不在循环内立即执行（同轮可能命中多个
                    // survive_night 里程碑，先消费会让后续条目读不到标记）——这里只登记：
                    // 本条确实已解锁（grantMilestone 对非冒险者门禁早退时不计入）、非固定时间
                    // 维度且当前为白天/非夜晚（与 MilestoneTriggerManager 白天消费分支同口径）。
                    if (progress.isMilestoneUnlocked(m.id())
                            && "survive_night".equals(m.trigger().type())
                            && !player.level().dimensionType().hasFixedTime()
                            && !player.level().isNight()) {
                        consumeNightMarker = true;
                    }
                    anyChanged = true;
                }
            }
        }

        // 审查修 P2-35（PRG-03）：凭夜间标记补回成功后统一消费移除标记，避免残留期间
        // 每次登录 / /reload 对新增 survive_night 里程碑反复立即补发；固定时间维度不动标记
        // （保留到回主世界白天由 tick 路径消费）。
        if (consumeNightMarker) {
            player.getPersistentData().remove(PersistentDataKeys.SURVIVE_NIGHT_KEY);
        }

        if (anyChanged) {
            // 审查修 v1.4.9.10（C4）：grantMilestone 已在每次授予内做持久化/客户端同步/翱翔同步/
            // 觉醒级联；此处保留整批收尾（幂等）作为无变化判定之外的统一兜底，不做删减
            SyncUtil.syncCapabilityToPersistent(player, progress);
            AdventureItemNbtUtil.syncAllAdventureItemNbt(player, progress);
            SyncUtil.syncToClient(player);
            // 补解锁可能一次凑满 10/10 里程碑：必须走统一的觉醒级联，否则第 11 阶段永久失效
            AdventureProgressCapability.activateFinalStageIfReady(player, progress);
            // 翱翔飞行立即同步（v1.4.0，与 grantMilestone 同款）：补解锁可能包含 elytra 里程碑
            // 解锁 soar，不等下一 tick handler，避免两处 END handler 顺序竞态
            if (progress.isAbilityEnabled(AbilityIds.SOAR) && !player.getAbilities().mayfly
                && !player.getAbilities().instabuild && !player.isSpectator()) {
                player.getAbilities().mayfly = true;
                player.onUpdateAbilities();
            }
        }
    }

    private static boolean isAdvancementDone(ServerPlayer player, Advancement adv) {
        AdvancementProgress advProgress = player.getAdvancements().getOrStartProgress(adv);
        return advProgress.isDone();
    }
}
