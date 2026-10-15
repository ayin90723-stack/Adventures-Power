package com.ayin90723.adventure_power.ability;

import com.ayin90723.adventure_power.config.ModConfig;

/**
 * 影杀 — 影子血量系统，归零时饱和式斩杀。
 * 基准里程碑数：10（用于成长曲线，解锁即用）
 * 数值从配置读取，默认：固伤 4，HP 比例 4%
 */
public class ShadowKillAbility extends AbstractAbility {

    public ShadowKillAbility() {
        super(10);
    }

    @Override
    public String id() {
        return "shadow_kill";
    }

    /**
     * 影杀是双参数能力（固伤 + 比例），handler 直接调用 {@link #flatDamage()} 和
     * {@link #hpRatio()} 获取两个配置值。{@code value()} 返回固伤，供 P 面板
     * 当前数值展示（AbilityGate.value 经 lang 键 ability...shadow_kill.value）。
     */

    @Override
    public float value(int count) {
        return flatDamage();
    }

    /** 每次攻击削减影子血量的固定值，从配置读取 */
    public int flatDamage() {
        return ModConfig.SHADOW_KILL_FLAT_DAMAGE.get();
    }

    /** 每次攻击额外削减目标最大生命值的比例，从配置读取 */
    public float hpRatio() {
        return ModConfig.SHADOW_KILL_HP_RATIO.get().floatValue();
    }
}
