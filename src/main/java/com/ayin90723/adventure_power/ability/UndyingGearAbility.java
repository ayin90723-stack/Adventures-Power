package com.ayin90723.adventure_power.ability;


/**
 * 不朽装备 — 装备不会消耗耐久。
 * 基准里程碑数：5（用于成长曲线，解锁即用）
 * 无成长，解锁即完整。
 */
public class UndyingGearAbility extends AbstractAbility {

    public UndyingGearAbility() {
        super(5);
    }

    @Override
    public String id() {
        return "undying_gear";
    }

}
