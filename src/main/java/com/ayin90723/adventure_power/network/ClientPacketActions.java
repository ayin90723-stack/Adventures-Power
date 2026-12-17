package com.ayin90723.adventure_power.network;

import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.input.VoidStepMovement;
import com.ayin90723.adventure_power.ui.ActiveSkillHudOverlay;
import com.ayin90723.adventure_power.ui.AdventureMainScreen;
import com.ayin90723.adventure_power.ui.ClientPanelOpener;
import com.ayin90723.adventure_power.util.MilestoneRegistry;
import com.ayin90723.adventure_power.util.SyncUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;

import java.util.Set;

/**
 * 网络包客户端应用动作（v1.4.9.4 dist 隔离拆出）。
 * <p>
 * 两个 S2C 包（Buff 黑名单同步 / 冒险进度同步）的 handler lambda 原直接引用
 * Minecraft/AdventureMainScreen/LocalPlayer——包类在服务端注册网络时即被加载，
 * 字节码里的客户端类引用与 {@code AdventureProgressCapability} 同属一类 dist 隐患
 * （专用服务器类链接期可能被触发解析）。拆出本类后：NetworkHandler 字节码零客户端
 * 引用，本类只在客户端方向的 handler 执行路径被触达，服务端永不加载。
 */
public final class ClientPacketActions {

    private ClientPacketActions() {
    }

    /** Buff 黑名单同步包（S2C）：面板已打开时刷新其黑名单页 */
    public static void applyBuffBlacklist(Set<String> blacklist) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof AdventureMainScreen screen) {
            screen.onSyncReceived(blacklist);
        }
    }

    /** 冒险进度同步包（S2C）：里程碑注册表元数据初始化 + 进度反序列化 + 待开面板兜底 */
    public static void applyAdventureSync(CompoundTag data) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        // 先提取里程碑注册表元数据初始化客户端 MilestoneRegistry（直接 NBT 构建，不经 JSON 中转）
        if (data.contains("_milestone_registry")) {
            MilestoneRegistry.clientInitFromNbt(data.getCompound("_milestone_registry"));
        }
        // P2-40：应用服务端随同步下发的权威预测配置（缺省键/非有限值 -> 回退本地配置，兼容旧服务端）
        VoidStepMovement.applyServerConfig(
            data.contains(SyncUtil.SYNC_KEY_VOID_STEP_POWER)
                ? (float) data.getDouble(SyncUtil.SYNC_KEY_VOID_STEP_POWER) : Float.NaN,
            data.contains(SyncUtil.SYNC_KEY_AWAKEN_VOID_STEP_DASH)
                ? data.getDouble(SyncUtil.SYNC_KEY_AWAKEN_VOID_STEP_DASH) : Double.NaN);
        int previousSkillIndex = mc.player.getCapability(AdventureProgressCapability.CAPABILITY)
            .map(p -> p.getActiveSkillIndex()).orElse(-1);
        mc.player.getCapability(AdventureProgressCapability.CAPABILITY).ifPresent(
            progress -> progress.deserializeNBT(data));
        int currentSkillIndex = mc.player.getCapability(AdventureProgressCapability.CAPABILITY)
            .map(p -> p.getActiveSkillIndex()).orElse(-1);
        // P2-39：Y 切换不再本地乐观改写 index，服务端受理后由本同步落地；真实变化时触发 HUD 切换提示
        if (previousSkillIndex >= 0 && currentSkillIndex >= 0
            && previousSkillIndex != currentSkillIndex && mc.level != null) {
            ActiveSkillHudOverlay.onSkillSwitched(mc.level.getGameTime());
        }
        // P2-39：权威进度落地后若冒险主面板正开着，立即刷新其能力开关/Buff 视图（确认/回滚）
        if (mc.screen instanceof AdventureMainScreen screen) {
            screen.onProgressSync();
        }
        // 如果有等待同步后打开的屏幕，现在打开
        // 审查修 v1.4.9.10（C3）：开屏入口从双端 capability 收回客户端类——本类是客户端应用动作
        // （可以引 ui），capability 侧只留 consumePendingScreen()（零客户端类引用）
        ClientPanelOpener.tryOpenPending();
    }
}
