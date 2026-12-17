package com.ayin90723.adventure_power.mixin;

import com.ayin90723.adventure_power.util.AbilityGate;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.util.HealthUtil;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import com.ayin90723.adventure_power.util.RejectHealthManipUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 拒绝篡改 - 拦截 {@link AttributeInstance#setBaseValue(double)}，
 * 阻止外部将玩家属性（尤其是最大血量）设为异常低的值。
 * <p>
 * <b>归属查找</b>：优先 O(1) 查 {@code RejectHealthManipUtil.ATTR_OWNER} 映射
 * （由 {@code RejectHealthManipMixin.trackAttrOwner} 在 getAttribute 时登记）；
 * ATTR_OWNER 未命中时（getAttribute 未被调用的路径）fallback 遍历在线玩家并补登记。
 * <b>仅服务端逻辑线程（v1.4.9.11 审查修 HLT-06）</b>：客户端属性同步包同样会调
 * {@code setBaseValue}，但客户端属性只是显示副本、无需本防线；入口首行即按
 * {@code server == null || !server.isSameThread()} 排除非服务端逻辑线程，fallback 的
 * PlayerList 遍历与服务端玩家 capability/属性访问只在服务端线程发生。
 * <b>两段式读取（审查修 DEF-02）</b>：{@link #checkAndReject} 首读 resolve 为空时做一次
 * {@code reviveCaps()} 后重读，防外部 {@code invalidateCaps()} 窗口内能力门禁失明放行。
 * <p>
 * 阈值 6.0（3 颗心）：低于此值的 maxHealth 设定视为恶意操纵。
 * 终局玩家正常情况下 maxHealth 不会低于 20，装备变动也不会降至 6 以下。
 *
 * @see RejectHealthManipMixin
 */
@Mixin(value = AttributeInstance.class)
public class RejectHealthManipAttributeMixin {

    /** 属性层"可疑 base 值"阈值——审查修（收束）：改引 HealthUtil 唯一来源。
     *  语义与数值不变（6.0）。注意这与 clamp 归位豁免的下界**不是同一个东西**：
     *  后者只排除 0（早期游戏"减少生命上限的诅咒"会让 maxHealth 合法落到 6 以下，
     *  归位豁免若沿用 6.0 会把那段时期的合法归位写入一并拦掉）。 */
    private static final double SUSPICIOUS_THRESHOLD = HealthUtil.SUSPICIOUS_MAX_HEALTH_BASE;

    @Inject(method = "m_22100_", at = @At("HEAD"), cancellable = true)
    private void rejectSetBaseValue(double newValue, CallbackInfo ci) {
        // 仅服务端逻辑线程执行（审查修 HLT-06）：客户端属性同步包会在客户端线程对小型生物/
        // 被减上限实体调 setBaseValue，旧实现会在客户端线程落入 fallback 遍历服务端 PlayerList
        // （ArrayList 并发修改风险）并访问服务端玩家 capability/属性；客户端同步无需本防线。
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null || !server.isSameThread()) return;

        AttributeInstance self = (AttributeInstance) (Object) this;

        // 审查修 v1.4.9.10（D3）：非 MAX_HEALTH 属性直接放行——原序是"先按阈值过滤、再找归属"，
        // 玩家移速/护甲等属性每次 setBaseValue 都要走一遍 O(在线玩家) 的归属扫描空转；
        // 属性身份是 O(1) 判定，提到最前面。原有阈值与 cancel 逻辑保持不变。
        if (self.getAttribute() != Attributes.MAX_HEALTH) return;

        if (newValue >= SUSPICIOUS_THRESHOLD) return;

        // 优先 O(1) 查 ATTR_OWNER 映射（由 RejectHealthManipMixin.trackAttrOwner 在 getAttribute 时登记；
        // 仅服务端玩家入表）
        LivingEntity owner = RejectHealthManipUtil.getOwner(self);
        if (owner instanceof Player player && !owner.level().isClientSide()) {
            checkAndReject(player, ci);
            return;
        }

        // fallback：ATTR_OWNER 未命中（getAttribute 未被调用的路径，如属性加载早期）-> 遍历在线玩家
        // 已在方法首行的服务端逻辑线程门禁内，PlayerList.players（ArrayList）读写均在服务端线程。
        for (Player player : server.getPlayerList().getPlayers()) {
            if (player.level().isClientSide()) continue;
            AttributeInstance playerMaxHealth = player.getAttribute(Attributes.MAX_HEALTH);
            if (playerMaxHealth != self) continue;

            // 补登记 ATTR_OWNER，下次命中 O(1)
            RejectHealthManipUtil.ATTR_OWNER.put(self, player);
            checkAndReject(player, ci);
            return; // 已匹配，无需继续遍历
        }
    }

    private static void checkAndReject(Player player, CallbackInfo ci) {
        // 两段式读取（审查修 DEF-02 / HLT-06）：外部 invalidateCaps() 窗口内首读 resolve 为空时
        // 单段读取会失明放行 MAX_HEALTH.setBaseValue(0/NaN)；做一次受限 reviveCaps 后重读
        // （调用方 rejectSetBaseValue 已限定服务端逻辑线程，走到这里的都是服务端玩家）。
        IAdventureProgress progress = AdventureProgressCapability.getAdventureProgress(player).orElse(null);
        if (progress == null) {
            player.reviveCaps();
            progress = AdventureProgressCapability.getAdventureProgress(player).orElse(null);
        }
        // 审查修（收束）：三连门禁走 AbilityGate 唯一判定源
        if (progress != null && AbilityGate.isActive(progress, AbilityIds.REJECT_MANIP)) {
            ci.cancel();
        }
    }
}
