package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 无形之手 — 增加方块交互距离。
 * 基准里程碑数：4（用于成长曲线，解锁即用）
 * 成长公式：base + per_milestone × (count - required)
 * 默认范围：+1.0 → +2.2 格
 */
public class ExtendedReachAbility extends LinearGrowthAbility {

    public ExtendedReachAbility() {
        super(4);
    }

    @Override
    public String id() {
        return "extended_reach";
    }

    @Override
    protected float base() {
        return ModConfig.EXTENDED_REACH_BASE.get().floatValue();
    }

    @Override
    protected float perMilestone() {
        return ModConfig.EXTENDED_REACH_PER_MILESTONE.get().floatValue();
    }
}
