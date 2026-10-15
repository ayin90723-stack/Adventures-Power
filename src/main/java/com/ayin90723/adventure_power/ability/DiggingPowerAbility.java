package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 大地之力 — 提升挖掘速度。
 * 基准里程碑数：1（用于成长曲线，解锁即用）
 * 成长公式：base + per_milestone × (count - required)
 * 默认范围：1.3x → 1.75x
 */
public class DiggingPowerAbility extends LinearGrowthAbility {

    public DiggingPowerAbility() {
        super(1);
    }

    @Override
    public String id() {
        return "digging_power";
    }

    @Override
    protected float base() {
        return ModConfig.DIGGING_POWER_BASE.get().floatValue();
    }

    @Override
    protected float perMilestone() {
        return ModConfig.DIGGING_POWER_PER_MILESTONE.get().floatValue();
    }
}
