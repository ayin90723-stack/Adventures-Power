package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 灵巧 - 概率完全闪避伤害。
 * 基准里程碑数：1（用于成长曲线，解锁即用）
 * 成长公式：base + per_milestone × (count - required)
 * 默认范围：10% -> 73%
 */
public class AgilityAbility extends LinearGrowthAbility {

    public AgilityAbility() {
        super(1);
    }

    @Override
    public String id() {
        return "agility";
    }

    @Override
    protected float base() {
        return ModConfig.AGILITY_BASE.get();
    }

    @Override
    protected float perMilestone() {
        return ModConfig.AGILITY_PER_MILESTONE.get();
    }
}
