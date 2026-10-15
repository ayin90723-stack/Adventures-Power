package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 受击坚韧 — 受击叠层获得减伤。
 * 基准里程碑数：8（用于成长曲线，解锁即用）
 * 最大层数从配置读取，默认：8→5, 9→8, 10→12
 */
public class ResilienceAbility extends AbstractAbility {

    public ResilienceAbility() {
        super(8);
    }

    @Override
    public String id() {
        return "resilience";
    }

    /**
     * 返回最大减伤层数。从配置读取三档值，按 countAtUnlock 偏移计算。
     * 默认 countAtUnlock=8 → 偏移0=8里程碑, 偏移1=9里程碑, 偏移2+=10里程碑。
     */

    @Override
    public float value(int count) {
        int offset = count - countAtUnlock;
        if (offset >= 2) return ModConfig.RESILIENCE_STACKS_10.get();
        if (offset == 1) return ModConfig.RESILIENCE_STACKS_9.get();
        return ModConfig.RESILIENCE_STACKS_8.get();
    }

    /**
     * 觉醒版本：在基础层数上额外增加层数（由配置决定，默认 6 层）。
     * <p>
     * [审查修 v1.4.9.8] 本重载是 {@link Ability} 接口之外的方法（接口只声明
     * {@code value(int)}），调用方<b>不要自己 instanceof 强转</b>——觉醒增量已收口到
     * {@link com.ayin90723.adventure_power.util.AbilityGate#awakenedAwareValue}，
     * 那里是唯一的觉醒感知取值入口（依据 docs/review/v1.4.9.7/13-verify-event.md 原 #10）。
     * 面板「基础数值」行与「【觉醒效果】」行刻意分别显示本方法内外两个值，属设计分工：
     * 展示基础值走 {@code AbilityGate.value}，取实战生效值走 {@code awakenedAwareValue}。
     */
    public float value(int count, boolean awakened) {
        int base = (int) value(count);
        return awakened ? base + ModConfig.AWAKEN_RESILIENCE_BONUS_STACKS.get() : base;
    }
}
