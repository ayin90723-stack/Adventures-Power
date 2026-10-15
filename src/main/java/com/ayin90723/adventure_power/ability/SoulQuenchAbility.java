package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 淬魂之力 — 真实百分比伤害，绕过护甲/抗性。
 * 基准里程碑数：9（用于成长曲线，解锁即用）
 * 固定伤害和百分比从配置读取，默认：9→2+1%, 10→4+2%
 */
public class SoulQuenchAbility extends AbstractAbility {

    public SoulQuenchAbility() {
        super(9);
    }

    @Override
    public String id() {
        return "soul_quench";
    }

    /** 固定伤害，从配置读取。countAtUnlock+1 起为第二档。 */
    public int flatDamage(int count) {
        if (count >= countAtUnlock + 1) return ModConfig.SOUL_QUENCH_FLAT_DAMAGE_10.get();
        return ModConfig.SOUL_QUENCH_FLAT_DAMAGE_9.get();
    }

    /** 生命百分比伤害，从配置读取。countAtUnlock+1 起为第二档。 */
    public float hpRatio(int count) {
        if (count >= countAtUnlock + 1) return ModConfig.SOUL_QUENCH_HP_RATIO_10.get().floatValue();
        return ModConfig.SOUL_QUENCH_HP_RATIO_9.get().floatValue();
    }
}
