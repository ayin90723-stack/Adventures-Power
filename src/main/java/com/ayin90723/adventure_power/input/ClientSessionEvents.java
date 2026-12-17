package com.ayin90723.adventure_power.input;

import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;

/**
 * 客户端会话生命周期清理（P2-41 / P3 CLI-06）。
 * <p>
 * 断线、退出世界时清掉客户端输入类与同步配置的静态状态，并作废待开屏请求：
 * 避免旧 {@code LocalPlayer -> ClientLevel} 对象图被静态字段滞留，也防上一会话的
 * pendingScreen 在新会话首次进度同步到达时误开面板。Forge 47.4.10 提供
 * {@link ClientPlayerNetworkEvent.LoggingOut}；本类仅注册于物理客户端（Dist.CLIENT），
 * 专用服务器不会加载。
 */
@EventBusSubscriber(value = Dist.CLIENT, bus = Bus.FORGE)
public final class ClientSessionEvents {

    private ClientSessionEvents() {}

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        InputHandler.resetClientSession();
        JumpInputHandler.resetClientSession();
        VoidStepMovement.resetServerConfig();
        // 由 capability 修复（P3 CLI-06）提供：清零 pendingScreen / pendingScreenAt，防跨会话误开屏
        AdventureProgressCapability.clearPendingScreen();
    }
}
