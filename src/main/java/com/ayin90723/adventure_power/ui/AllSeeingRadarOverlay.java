package com.ayin90723.adventure_power.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;

/**
 * 全视之眼觉醒 - 威胁雷达 HUD。
 * <p>
 * 右下角紧贴边角，仅显示「方位 距离m」（如「右上 8m」），半透明不抢视野。
 * 读 {@link ClientHudDataCache#radarTargets}（客户端限频扫描缓存）。
 * 仅觉醒（fullyUnlocked）且全视之眼启用时渲染。
 * <p>
 * 审查修 P2#1：改订阅 {@link RenderGuiEvent.Post}（每帧一次）——原
 * RenderGuiOverlayEvent.Post 对 26 个原版 overlay 各发一次，半透明行色被叠加成近纯白。
 */
@EventBusSubscriber(value = Dist.CLIENT, bus = Bus.FORGE)
public class AllSeeingRadarOverlay {

    /** 半透明行色，不抢视野 */
    private static final int ROW_COLOR = 0x55FFFFFF;
    private static final int ROW_HEIGHT = 9;
    private static final int RIGHT_MARGIN = 2;
    private static final int BOTTOM_MARGIN = 4;

    // 审查修 v1.4.9.10（C2）：整行文本 + 宽度改为「雷达数据刷新时预计算」，render 直接取用。
    // 数据代次判据 = 数量 + 首/尾 RadarTarget 实例引用——scanRadar 每轮都 new 出全新实例
    //（列表整重建），故引用变化即代表数据已刷新；代次不变时零字符串拼接、零宽度测量。
    /** 缓存时的目标数量（-1 = 尚无缓存） */
    private static int cachedTargetCount = -1;
    /** 缓存时的首个/末个 RadarTarget 实例（代次标记，见上方注释） */
    private static ClientHudDataCache.RadarTarget cachedFirstTarget;
    private static ClientHudDataCache.RadarTarget cachedLastTarget;
    /** 预计算行文本与宽度（下标与 radarTargets 对齐） */
    private static String[] cachedRowTexts = new String[0];
    private static int[] cachedRowWidths = new int[0];

    /** 按当前 radarTargets 重建行文本/宽度缓存（仅在数据刷新时调用） */
    private static void rebuildRowCache(Minecraft mc) {
        var targets = ClientHudDataCache.radarTargets;
        int count = targets.size();
        cachedFirstTarget = count > 0 ? targets.get(0) : null;
        cachedLastTarget = count > 0 ? targets.get(count - 1) : null;
        cachedTargetCount = count;
        if (cachedRowTexts.length != count) {
            cachedRowTexts = new String[count];
            cachedRowWidths = new int[count];
        }
        for (int i = 0; i < count; i++) {
            ClientHudDataCache.RadarTarget t = targets.get(i);
            String text = t.arrow + " " + t.name + " " + t.distance + "m";
            cachedRowTexts[i] = text;
            cachedRowWidths[i] = mc.font.width(text);
        }
    }

    @SubscribeEvent
    public static void onRenderOverlay(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        if (!ClientHudDataCache.allSeeingEnabled || !ClientHudDataCache.fullyUnlocked) return;
        if (ClientHudDataCache.radarTargets.isEmpty()) return;

        GuiGraphics g = event.getGuiGraphics();
        int screenW = g.guiWidth();
        int screenH = g.guiHeight();
        int count = ClientHudDataCache.radarTargets.size();
        // 审查修 v1.4.9.10：P3-4 行文本宽度上限——过长名称（Boss 长名/翻译膨胀）会把行推到屏幕
        // 左缘外；先按可用宽度截断，起始 X 也不低于左边界
        int maxTextWidth = Math.max(1, screenW - RIGHT_MARGIN - 2);

        // 审查修 v1.4.9.10（C2）：数据代次变化（或缓存缺失）才重建一次整行文本/宽度；
        // 每帧只做取值 +（罕见）超宽截断，行为与显示结果不变
        // 审查修 v1.4.9.10：count==0 时不得 get(0)/get(-1)（空列表会抛 IndexOutOfBounds，
        // 无敌人时每帧崩溃）——引用代次只在 count>0 时比较
        if (count != cachedTargetCount
            || cachedRowTexts.length < count
            || (count > 0 && (ClientHudDataCache.radarTargets.get(0) != cachedFirstTarget
                || ClientHudDataCache.radarTargets.get(count - 1) != cachedLastTarget))) {
            rebuildRowCache(mc);
        }

        // 右下角紧贴边角向上排
        int y = screenH - BOTTOM_MARGIN - count * ROW_HEIGHT;
        for (int i = 0; i < count; i++) {
            String text = cachedRowTexts[i];
            int textW = cachedRowWidths[i];
            // 超宽兜底仍走原生测量（罕见分支，结果与旧实现一致）
            if (textW > maxTextWidth) {
                text = mc.font.plainSubstrByWidth(text, maxTextWidth);
                textW = mc.font.width(text);
            }
            int rowX = Math.max(2, screenW - RIGHT_MARGIN - textW);
            g.drawString(mc.font, text, rowX, y + i * ROW_HEIGHT, ROW_COLOR);
        }
    }
}
