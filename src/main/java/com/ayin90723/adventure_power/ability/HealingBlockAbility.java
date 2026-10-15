package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 禁疗之触 — 攻击禁止目标回血。
 * 基准里程碑数：7（用于成长曲线，解锁即用）
 * 成长公式：base + per_milestone × (count - required)（秒）
 * 默认范围：3s → 6s
 */
public class HealingBlockAbility extends LinearGrowthAbility {

    public HealingBlockAbility() {
        super(7);
    }

    @Override
    public String id() {
        return "healing_block";
    }

    @Override
    protected float base() {
        return ModConfig.HEALING_BLOCK_BASE.get();
    }

    @Override
    protected float perMilestone() {
        return ModConfig.HEALING_BLOCK_PER_MILESTONE.get();
    }
}
