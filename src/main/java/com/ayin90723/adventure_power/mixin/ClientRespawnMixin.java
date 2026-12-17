package com.ayin90723.adventure_power.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Pose;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 假死画面重生按钮收尾（2026-09-02，用户实测定案）——原版 DeathScreen「重生」按钮回调
 * （{@code LocalPlayer.m_7583_}）只发 PERFORM_RESPAWN 包、<b>不关画面</b>：画面关闭依赖
 * 服务端 RespawnPacket 到达；重生门禁（{@code PlayerListRespawnGateMixin}，backup&gt;0
 * 拒绝未死之身）拒发该包 → 客户端画面永开（"直接点重生不行，要绕回「回到标题」确认框"——
 * 确认框的「重生」分支是 m_7583_()+setScreen(null)，唯一能关画面的原版路径；用户实测
 * 绕道该路径即原地恢复）。
 * <p>
 * 本 Mixin 把确认框分支的收尾补到 {@code m_7583_} 通用路径：清死态残留字段
 * （dead/deathTime/死亡姿态）+ 关闭画面——直接点「重生」同样原地恢复（服务端门禁
 * 拒绝生效，玩家坐标零偏移）。
 * <p>
 * 判据边界（审查修 v1.4.9.10 措辞纠偏；v1.4.9.11 DEF-09 二次纠偏）：清字段只改 dead/deathTime/pose
 * 三个状态位，<b>不改血量判据</b>——{@code isDeadOrDying()} 只由 {@code getHealth() <= 0}
 * 决定，<b>不包含 dead 字段</b>（1.20.1 字节码核实：该方法仅取血量与 0 比较），真死（血量为 0）
 * 时清完字段它依旧为真；本 Mixin 也<b>不负责关闭真死画面</b>：真死的
 * 画面收尾由服务端 RespawnPacket 经原版 {@code handleRespawn} 完成（重建实体并关屏）。
 * 此处只补「门禁拒发重生包 → 画面永开」这条假死路径的客户端收尾。
 * <p>
 * 收尾条件（防御误伤）：仅在死亡画面开启或客户端死态残留（dead/deathTime/DYING
 * 任一）时执行——正常游戏里任何 mod 调 m_7583_ 均无副作用。
 */
// [审查修 v1.4.9.8] dist 隔离说明（依据 12-verify-mixin.md 原 #P2-4 终裁「成立」）：本类
// 的客户端隔离**由 mixins.adventure_power.json 的 "client" 数组提供**（服务端不会加载该段，
// 已由 mixins.adventure_power.json:47-49 + 全目录 grep 双重确认）。@OnlyIn(Dist.CLIENT) 在此是额外标注、
// 对隔离不起决定作用，保留（成本为零）。请维护者以 "client" 数组为准——新增客户端 Mixin
// 必须同样列进该数组，不要依赖 @OnlyIn。
// 注：@OnlyIn 对 mixin 配置内类是否剥离未经独立证实（12-verify-mixin.md §3.4），故不作断言。
@OnlyIn(Dist.CLIENT)
@Mixin(LocalPlayer.class)
public class ClientRespawnMixin {

    @Inject(method = "m_7583_", at = @At("RETURN"))
    private void adventure_power$finishFakeRespawn(CallbackInfo ci) {
        LocalPlayer self = (LocalPlayer) (Object) this;
        var acc = (LivingEntityFieldsAccessor) self;
        Minecraft mc = Minecraft.getInstance();
        boolean deadState = acc.adventure_power$isDead()
            || acc.adventure_power$getDeathTime() > 0
            || self.getPose() == Pose.DYING;
        if (!(mc.screen instanceof DeathScreen) && !deadState) {
            return; // 非死亡语境（第三方 mod 调用等）：零副作用
        }
        // 审查修 v1.4.9.10：以下字段清零只为去掉客户端死态残留（死亡姿态/清理链输入），
        // 不构成"存活"判据——真死时血量 0 让 isDeadOrDying 保持为真，画面由 RespawnPacket 收尾
        if (acc.adventure_power$isDead()) {
            acc.adventure_power$setDead(false);
        }
        if (acc.adventure_power$getDeathTime() > 0) {
            acc.adventure_power$setDeathTime(0);
        }
        if (self.getPose() == Pose.DYING) {
            self.setPose(Pose.STANDING);
        }
        mc.setScreen(null);
        // 收尾窗口（wall-clock 600ms + 12 tick 双基准，防御各 tick 驱动）——mixin 类内禁止
        // 非 private static 字段，标记放 handler（DeathScreenAutoDismissHandler），此处单向写
        // 审查修 v1.4.9.10（C1）：改调 markRespawnFinisher——原只设 wall-clock，客户端卡顿时
        // 窗口可能在两次 tick 之间整段过期（零 tick 到期，一次收尾都没跑）
        com.ayin90723.adventure_power.handler.DeathScreenAutoDismissHandler.markRespawnFinisher();
    }
}
