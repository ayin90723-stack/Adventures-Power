package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 坚韧之躯 — 提高最大生命值。
 * 基准里程碑数：7（用于成长曲线，解锁即用；所属里程碑：凋零之陨）
 * 成长公式：base + per_milestone × (count - required)
 * 默认范围：+4 → +10（+2心 → +5心）
 */
public class VitalityAbility extends LinearGrowthAbility {

    public VitalityAbility() {
        super(7);
    }

    @Override
    public String id() {
        return "vitality";
    }

    @Override
    protected float base() {
        return ModConfig.VITALITY_BASE.get().floatValue();
    }

    @Override
    protected float perMilestone() {
        return ModConfig.VITALITY_PER_MILESTONE.get().floatValue();
    }
}
