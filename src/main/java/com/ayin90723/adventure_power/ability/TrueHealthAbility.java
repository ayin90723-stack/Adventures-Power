package com.ayin90723.adventure_power.ability;


/**
 * 真实血量 — 生命值受独立备份系统保护，无法被外部篡改。
 * 基准里程碑数：10（用于成长曲线，解锁即用）
 * 无成长，解锁即完整。
 */
public class TrueHealthAbility extends AbstractAbility {

    public TrueHealthAbility() {
        super(10);
    }

    @Override
    public String id() {
        return "true_health";
    }

}
