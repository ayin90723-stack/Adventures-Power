package com.ayin90723.adventure_power.util;

import com.mojang.logging.LogUtils;
import net.minecraft.world.entity.player.Player;
import org.slf4j.Logger;

import java.lang.reflect.Field;

/**
 * 类指针守卫 —— 对抗「类指针替换」型击杀（如终焉秩序维系者的 killPlayer：
 * 把玩家实体的 klass 指针替换为隐藏类，覆写 getHealth/isAlive/isDeadOrDying
 * 返回假值，绕过一切事件层与 Mixin 注入点）。
 * <p>
 * 原理（HotSpot x64 默认布局）：对象头 = mark word 8B（offset 0）+ klass 指针
 * （offset 8，默认压缩类指针 4B）。同一 JVM 内所有 {@code Player} 实例的 klass
 * 槽值相同——首次通过门禁时记录该值并验证（异类对象槽值不同），检测到实体
 * 类被替换后把槽值写回，恢复方法分派。
 * <p>
 * 安全设计：
 * <ul>
 *   <li>探测验证：记录时用「异类对象槽值不同」验证 offset 8 确实是 klass 槽，
 *       验证失败（非标准 JVM 布局）则整体禁用，不做任何写入。</li>
 *   <li>布局检测（v1.4.9.11 审查修 HLT-11）：只支持 HotSpot 压缩类指针布局
 *       （klass 槽为 offset 8 处的 4B narrow klass）。启用前用运行时对象布局探针确认：
 *       单一 int 实例字段在压缩类指针布局下位于 offset 12（对象头 mark 8B + narrow klass 4B），
 *       非压缩 8B klass 布局为 16、更紧的 compact header 布局也非 12；凡不是 12 或探针失败
 *       即整体禁用，不做任何写入、不依赖 VM 参数文本扫描或默认假设。</li>
 *   <li>恢复写入（v1.4.9.11 审查修 HLT-11）：确认压缩布局后直接用 {@code Unsafe.putInt}
 *       只写 offset 8 的 4B narrow klass 槽——不读改写高 4B/相邻字段，不做高低位拼接；
 *       非压缩布局在 record 探测阶段即被禁用（verified 不会为真），不存在把隐藏类高 32 位
 *       与预期类低 32 位拼成混合 64 位指针写坏对象头的路径。</li>
 *   <li>恢复后二次验证：{@code getClass()} 回到预期类才算成功；失败立即禁用
 *       守卫（防重复写入损坏内存），并记录日志。</li>
 *   <li>恢复是最后手段：{@code TrueHealthMixin} 的 remove 拦截负责先保实体，
 *       本类只负责把方法分派恢复原状。</li>
 * </ul>
 * <p>
 * <b>已知边界</b>：expectedClass 取第一个通过门禁的玩家类。若同服出现「合法」
 * 的异类玩家子类（职业/种族类模组且未统一替换所有玩家类），会被误判为被
 * 替换而执行恢复（klass 槽值同 JVM 一致，写入不破坏内存布局，但方法分派
 * 会切回 expectedClass）。此类模组通常统一替换玩家类（record 时即记录子类），
 * 混合场景极罕见，属可接受风险。restore 失败即永久禁用，不会反复写入。</p>
 * <p>
 * 参考实现（思路借鉴，非照搬）：守护线程自检 + Unsafe 恢复模式；本类改为被动检测
 * （仅玩家 tick 自检时调用），无守护线程，且写入前有布局验证与写入后二次验证两道安全闸。
 */
public final class ClassPointerGuard {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** HotSpot x64 对象头：mark word 8B @0，klass 紧随 @8 */
    private static final long KLASS_OFFSET = 8L;

    private static final sun.misc.Unsafe UNSAFE = getUnsafe();

    /** 玩家类的全局唯一 Class 对象（同一 JVM 内所有玩家同类，客户端 ServerPlayer 亦然） */
    private static volatile Class<?> expectedClass;

    /** 正常玩家对象的 narrow klass 槽值（压缩类指针布局下的 4B int） */
    private static volatile int klassValue;

    /** 探测已验证（offset 8 是 klass 槽且已记录槽值）才允许恢复 */
    private static volatile boolean verified = false;

    /** 探测失败已判定（非压缩类指针布局/非标准 JVM 布局/探测异常）——短路标志。
     *  v1.4.0 审查修复：record 由 TrueHealthMixin 每 tick 对每个真血玩家调用，
     *  失败分支原先不置位，非标准 JVM 上会每 tick 重复 synchronized + VM 参数
     *  读取 + warn 写盘（20 TPS × 玩家数 条/秒）。 */
    private static volatile boolean disabled = false;

    private ClassPointerGuard() {}

    /**
     * 记录并验证玩家类（首次通过 true_health 门禁时调用一次，之后空操作）。
     */
    public static void record(Player player) {
        if (expectedClass != null || disabled || UNSAFE == null) return;
        synchronized (ClassPointerGuard.class) {
            if (expectedClass != null || disabled) return;
            if (!isCompressedClassPointerLayout()) {
                LOGGER.warn("[ClassPointerGuard] 未确认压缩类指针布局（klass 槽非 offset 8 的 4B 布局），"
                    + "类指针守卫禁用");
                disabled = true;
                return;
            }
            Class<?> cls = player.getClass();
            try {
                int klassInt = UNSAFE.getInt(player, KLASS_OFFSET);
                // 验证：任意异类对象（world 必与 Player 异类）的同一槽值应不同
                Object other = player.level();
                if (klassInt != 0 && other != null && other.getClass() != cls
                    && UNSAFE.getInt(other, KLASS_OFFSET) != klassInt) {
                    expectedClass = cls;
                    klassValue = klassInt;
                    verified = true;
                } else {
                    LOGGER.warn("[ClassPointerGuard] klass 槽探测失败（非标准 JVM 布局？），类指针守卫禁用");
                    disabled = true;
                }
            } catch (Exception e) {
                LOGGER.warn("[ClassPointerGuard] klass 槽探测异常，类指针守卫禁用", e);
                disabled = true;
            }
        }
    }

    /**
     * 对象布局探针目标：仅一个 int 实例字段，用于从字段偏移判断对象头布局。
     */
    private static final class LayoutProbe {
        @SuppressWarnings("unused")
        int value;
    }

    /**
     * 压缩类指针布局的运行时探针（v1.4.9.11 审查修 HLT-11）：只有 HotSpot 压缩类指针布局
     * （对象头 = mark 8B + narrow klass 4B）下，单一 int 实例字段才位于 offset 12；非压缩
     * 8B klass 布局下在 offset 16，更紧的 compact object header 布局下也非 12。探针失败或
     * 偏移不符一律返回 false（保守禁用守卫，不写任何对象头）。
     * <p>
     * 不再依赖 VM 参数文本扫描（旧实现遇到首个匹配即返回，同时出现 +Use/-Use 时与 JVM
     * 「后者生效」语义不符；ManagementFactory 异常时还默认按压缩布局放行）。
     */
    private static boolean isCompressedClassPointerLayout() {
        if (UNSAFE == null) return false;
        try {
            long intFieldOffset = UNSAFE.objectFieldOffset(LayoutProbe.class.getDeclaredField("value"));
            return intFieldOffset == 12L;
        } catch (Exception e) {
            LOGGER.warn("[ClassPointerGuard] 对象布局探针失败，无法确认压缩类指针布局，类指针守卫禁用", e);
            return false;
        }
    }

    /** 实体类是否被替换（klass 指针被换到隐藏类）。未初始化/禁用时恒 false。 */
    public static boolean isReplaced(Player player) {
        return verified && player.getClass() != expectedClass;
    }

    /** 预期玩家类名（日志用）；未记录时返回 null。 */
    public static String expectedClassName() {
        return expectedClass != null ? expectedClass.getName() : null;
    }

    /** 换回类指针；成功返回 true。失败后永久禁用（防重复写入损坏内存）。 */
    public static boolean restore(Player player) {
        if (!verified || UNSAFE == null) return false;
        try {
            // 压缩类指针布局（verified 为真前已由布局探针确认）：klass 槽只是 offset 8 的 4B
            // narrow klass。直接 putInt 只改这 4 字节，不触碰相邻字段，也不做高低位拼接。
            UNSAFE.putInt(player, KLASS_OFFSET, klassValue);
            if (player.getClass() == expectedClass) {
                return true;
            }
            // 写入后验证失败：布局不符预期等异常，停止尝试防止反复写入
            verified = false;
            LOGGER.error("[ClassPointerGuard] klass 换回失败（class={}），类指针守卫已禁用——"
                + "玩家仍受 setRemoved 拦截与 tick 状态自检保护，但读数可能停留在假死状态",
                player.getClass().getName());
            return false;
        } catch (Exception e) {
            verified = false;
            LOGGER.error("[ClassPointerGuard] klass 换回异常，类指针守卫已禁用", e);
            return false;
        }
    }

    private static sun.misc.Unsafe getUnsafe() {
        try {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (sun.misc.Unsafe) f.get(null);
        } catch (Exception e) {
            LOGGER.error("[ClassPointerGuard] 无法获取 Unsafe，类指针守卫不可用", e);
            return null;
        }
    }
}
