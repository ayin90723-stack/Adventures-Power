package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 不动如山 — 百分比减少受到的击退距离。
 * 基准里程碑数：3（用于成长曲线，解锁即用）
 * 成长公式：base + per_milestone × (count - required)
 * 默认范围：30% → 79%
 */
public class KnockbackResistAbility extends LinearGrowthAbility {

    public KnockbackResistAbility() {
        super(3);
    }

    @Override
    public String id() {
        return "knockback_resist";
    }

    @Override
    protected float base() {
        return ModConfig.KNOCKBACK_RESIST_BASE.get();
    }

    @Override
    protected float perMilestone() {
        return ModConfig.KNOCKBACK_RESIST_PER_MILESTONE.get();
    }
}
