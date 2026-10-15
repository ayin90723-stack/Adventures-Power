package com.ayin90723.adventure_power.ability;


/**
 * 破敌之眼 — 攻击无视目标护甲和抗性。
 * 基准里程碑数：9（用于成长曲线，解锁即用）
 * 无成长，解锁即完整。
 */
public class PiercingGazeAbility extends AbstractAbility {

    public PiercingGazeAbility() {
        super(9);
    }

    @Override
    public String id() {
        return "piercing_gaze";
    }

}
