package com.ayin90723.adventure_power.util;

import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.mixin.PiercingGazeLivingEntityAccessor;
import net.minecraft.core.particles.ItemParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import com.ayin90723.adventure_power.util.probe.BloodWriteEngine;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 破敌之眼穿透结算公共工具。
 * <p>
 * 将原本散落在 {@link com.ayin90723.adventure_power.mixin.PiercingGazeMixin}、
 * {@link com.ayin90723.adventure_power.mixin.PiercingGazePlayerAttackMixin}、
 * {@link com.ayin90723.adventure_power.mixin.PiercingGazeLivingEntityMixin} 三处的
 * 重复逻辑（攻击者追溯 / 门禁检查 / 发事件 / 直写伤害 / 血量兜底 / 清无敌字段）
 * 统一收口于此，保证各层穿透行为一致。
 *
 * <h3>穿透结算收口</h3>
 * <ul>
 *   <li>{@link #invokeActuallyHurt} - 直写伤害，绕过 hurt() 内的护甲/无敌判定</li>
 *   <li>{@link #afterPierceFallback} - 血量直写兜底（防 Boss 注入 setHealth 恢复血量）
 *       + 死亡结算补完（v1.4.5：穿透绕过 hurt 尾部的 die 调用点，致死时补完原版死亡）
 *       + 清自定义无敌计时器（防下次 hurt 提前 return false 锁死影杀 NBT）</li>
 * </ul>
 * 调用方按场景组合：actuallyHurt 未执行时（Layer 0 / Layer 2 情况 A/C）两段都调；
 * actuallyHurt 已由原版管线执行时（Layer 2 情况 B）只调兜底段，避免重复扣血。
 *
 * @see com.ayin90723.adventure_power.mixin.PiercingGazeMixin
 * @see com.ayin90723.adventure_power.mixin.PiercingGazePlayerAttackMixin
 * @see com.ayin90723.adventure_power.mixin.PiercingGazeLivingEntityMixin
 */
public final class PiercingGazeUtil {

    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();

    /** 注入点顶层异常的一次性告警标记（审查修：本方法在 @Redirect 注入点上高频调用，异常稳定出现会刷屏） */
    private static volatile boolean interceptFaultLogged = false;

    private PiercingGazeUtil() {
    }

    /**
     * 本次 hurt 是否已 post 事件（原版 ForgeHooks.onLivingHurt 或各手动 post 路径）。
     * 由 Layer 0 消费式读取决定是否补发 LivingHurtEvent——正常环境原版已 post，
     * 重复补发会让淬魂/嗜血/禁疗等监听器双倍结算（影杀已有 SHADOW_KILL_TICKED 去重）；
     * 仅当 ASM 跳过 ForgeHooks 的环境（如 fantasy_ending）计数无新增才需要补发。
     * <p>
     * <b>实现：单调递增计数 + 基线比较，而非布尔</b>。全局布尔无法区分"本层/外层"——
     * 嵌套 hurt（Boss 在 hurt 管线内对另一实体 AoE、风暴守卫跳过的递归）清除/恢复布尔
     * 会污染外层判定（外层误判"未 post"→ 补 post + 再次 actuallyHurt 双倍结算）。
     * 计数按"本层开始时的基准"比较增量，天然栈式隔离：本层帧保存压栈时的计数，
     * 本层 posted = 当前计数 > 基准，嵌套层的新增 post 只影响其自身基准，外层不受污染，
     * 且无需压栈恢复（计数单调递增，外层基准始终有效）。
     * <p>
     * 标记来源（v1.3.3 单一来源）：{@code CombatAbilityHandler.onLivingHurt} 监听器入口
     * （任何 post 的 LivingHurtEvent 都触发该监听器，计数 = 事件已发的直接证据）。
     * <p>
     * 放在本工具类而非 Mixin 类：@Mixin 类禁止非 private static 方法
     * （Mixin Applicator 会尝试混入目标类导致 InvalidMixinException）。
     */
    private static final ThreadLocal<Long> VANILLA_HURT_EVENT_POST_COUNT = ThreadLocal.withInitial(() -> 0L);
    /**
     * Layer 0（Player.attack/弹射物侧 interceptAttackHurt）的本次攻击作用域基线
     * （interceptAttackHurt 入口压栈记录、finally 弹栈恢复——v1.4.9.5 栈式化：
     * 嵌套攻击各自持有基线，外层基线不被内层覆盖）。
     * consume 只反映"基线之后的增量"——环境噪声 hurt（怪物互殴等）在两次 attack
     * 之间的 post 计入基线，不会被下一次 attack 误消费
     */
    private static final ThreadLocal<Long> VANILLA_HURT_SCOPE_BASE = ThreadLocal.withInitial(() -> 0L);

    /** 每个实体最近一次 post 事件时的全局计数（WeakHashMap 弱 key：实体 unload/死亡后自动回收）。
     *  用途：嵌套 hurt（Boss 在 hurt 管线内对另一实体 AOE）的 post 也会推高全局计数，
     *  纯计数方案会把嵌套增量误判为本层已 post——按实体隔离后，本层只认"本实体的 post 增量"，
     *  Layer 0 的 consume 与 Layer 2 的 posted 判定不再被嵌套实体的事件污染 */
    private static final ThreadLocal<java.util.Map<Entity, Long>> LAST_POSTED_PER_ENTITY =
        ThreadLocal.withInitial(java.util.WeakHashMap::new);

    /** 风暴守卫（由 PiercingGazeLivingEntityMixin 迁移至此，Layer 0/2 共用）：
     *  手动 post 事件前置 true——post 期间第三方监听器递归 target.hurt() 时，
     *  递归层 HEAD 压栈捕获到本层 IN_PIERCING=true 即可跳过穿透阻断递归 */
    public static final ThreadLocal<Boolean> IN_PIERCING = ThreadLocal.withInitial(() -> false);

    /** Layer 0/0.5（interceptAttackHurt）当前 hurt 调用链深度：入口自增、finally 还原。
     *  只用于判断"当前 hurt 是否处在一层 attack 调用链内"（跨 tick 恒 0，不参与判定） */
    private static final ThreadLocal<Integer> HURT_INTERCEPT_DEPTH = ThreadLocal.withInitial(() -> 0);

    /** 审查修 v1.4.9.11（CMB-05）：interceptAttackHurt 调用链的“已扣血提交”帧：记录本层
     *  目标（只允许该目标的 Layer 2 情况 A 置位，防调用链内第三方直接 hurt 他者污染）与本层
     *  committed 标记（与 doInterceptAttackHurt 共用同一 boolean[1]）。 */
    private record HurtCommitFrame(LivingEntity target, boolean[] committed) {}

    /** interceptAttackHurt 调用链的提交帧栈：每层入口压栈、finally 弹栈，最外层清空——
     *  嵌套攻击互不污染；Layer 2 情况 A 在真正调用 actuallyHurt 之前经
     *  {@link #markHurtDamageCommitted(LivingEntity)} 置位栈顶匹配帧，顶层 catch 据本层
     *  committed 决定是否允许重发 target.hurt。 */
    private static final ThreadLocal<Deque<HurtCommitFrame>> HURT_COMMIT_FRAMES =
        ThreadLocal.withInitial(ArrayDeque::new);

    /** 审查修 v1.4.9.11（CMB-02）：当前正在 post 的穿透三连“预览事件”实例（可嵌套：保存并恢复
     *  外层）。预览事件只用于按 max 合并第三方加伤/限伤；随后同一 source 会由 actuallyHurt 内
     *  ForgeHooks.onLivingHurt 的真实事件统一结算。本模组防御方觉醒禁疗易伤只在真实事件应用
     *  一次——CombatAbilityHandler 用 {@link #isHurtEventPreview(LivingHurtEvent)} 按事件实例
     *  精确匹配，只跳过这一个预览事件（第三方在预览监听器内递归触发的其它事件实例不受影响）；
     *  补偿性补发事件（不跟随 actuallyHurt）不走预览，仍照常应用本模组修正一次。 */
    private static final ThreadLocal<LivingHurtEvent> PREVIEW_HURT_EVENT = new ThreadLocal<>();

    /** 判断给定事件是否为穿透三连当前正在 post 的预览事件（仅该事件不应用本模组禁疗易伤）。 */
    public static boolean isHurtEventPreview(LivingHurtEvent event) {
        return PREVIEW_HURT_EVENT.get() == event;
    }

    /** 审查修 v1.4.9.11（CMB-05）：Layer 2 情况 A 真实扣血提交点调用——置位当前
     *  interceptAttackHurt 调用帧的 committed 标记（真正调用 actuallyHurt 之前置位，
     *  此后即便 afterPierceFallback/pierceFeedback 或后续注入抛异常，顶层 catch 也不重发 hurt）。
     *  不在 interceptAttackHurt 调用链内（直接 hurt 的 Layer 2 情况 A）或栈顶帧目标不是
     *  本次 self（调用链内第三方对别目标的直接 hurt）时不置位，no-op。 */
    public static void markHurtDamageCommitted(LivingEntity target) {
        if (HURT_INTERCEPT_DEPTH.get() <= 0) return;
        HurtCommitFrame frame = HURT_COMMIT_FRAMES.get().peek();
        if (frame != null && frame.target() == target) {
            frame.committed()[0] = true;
        }
    }

    /** 本次 hurt 调用链内 Layer 2 情况 A 已完成穿透三连的目标（Layer 0 见位即跳过重跑，防二次穿透）。
     *  审查修 v1.4.9.10：Layer 2 穿透后血量仍可能被 Boss 恢复，Layer 0 按"血量未降"再跑一轮
     *  会造成同一次攻击二次 post + 二次 actuallyHurt（双倍伤害/双结算）。存目标实体而非布尔：
     *  嵌套攻击的另一目标不会误消费本层标记 */
    private static final ThreadLocal<Entity> PIERCED_IN_CURRENT_HURT = new ThreadLocal<>();

    /**
     * Layer 2 情况 A 穿透三连完成后调用（审查修 v1.4.9.10）。
     * <p>
     * 仅当处在一层 {@code interceptAttackHurt} 调用链内（depth>0）才置位——直接 hurt（怪物互殴、
     * 指令伤害）不置位，避免污染下一次攻击的判定；标记由 Layer 0 消费或由最外层 finally 清理。
     */
    public static void markPiercedInCurrentHurt(LivingEntity self) {
        if (HURT_INTERCEPT_DEPTH.get() > 0) {
            PIERCED_IN_CURRENT_HURT.set(self);
        }
    }

    /**
     * Layer 0 在 {@code target.hurt} 返回后消费：只认本层目标，命中即清除（审查修 v1.4.9.10）。
     *
     * @return true 表示 Layer 2 已在本次 hurt 内对本目标完成穿透三连，本层不应再跑一轮穿透
     */
    public static boolean consumePiercedInCurrentHurt(Entity target) {
        Entity pierced = PIERCED_IN_CURRENT_HURT.get();
        if (pierced == null || pierced != target) {
            // 另一实体的标记不消费（留给其所属链），残留由最外层 finally 清理
            return false;
        }
        PIERCED_IN_CURRENT_HURT.remove();
        return true;
    }

    /** 由 {@code CombatAbilityHandler.onLivingHurt} 入口调用（事件 post 即触发）：
     *  本次 hurt 已 post 事件（全局计数 +1 并按实体记录，供 per-entity 判定） */
    public static void markVanillaHurtEventPosted(LivingEntity target) {
        long next = VANILLA_HURT_EVENT_POST_COUNT.get() + 1;
        VANILLA_HURT_EVENT_POST_COUNT.set(next);
        LAST_POSTED_PER_ENTITY.get().put(target, next);
    }

    /** 读取当前 post 计数（Layer 2 onHurtEnter 压栈时记录本层基准用） */
    public static long getVanillaHurtEventPostCount() {
        return VANILLA_HURT_EVENT_POST_COUNT.get();
    }

    /**
     * Layer 0（Player.attack 重定向）专用：本次攻击作用域内目标是否已 post 事件
     * （该实体的最近 post 计数 > 基线）。未走原版管线时（Boss 完全重写 hurt() 不调 super）
     * 无新增 post，返回 false。
     */
    public static boolean consumeVanillaHurtEventPosted(LivingEntity self) {
        Long last = LAST_POSTED_PER_ENTITY.get().get(self);
        return last != null && last > VANILLA_HURT_SCOPE_BASE.get();
    }

    /**
     * Layer 2（hurt RETURN）专用：本层 hurt 期间是否已 post 事件（当前计数 > 本层基准）。
     * <p>
     * 用于判断原版管线（{@code actuallyHurt -> ForgeHooks.onLivingHurt}）是否已完整结算——
     * 是则 Boss 仅改了返回值（放行不重复结算），否则是 Boss 完全拦截（需补 post + 直写）。
     * <p>
     * 非消费式：计数单调递增，本层基准由调用方（栈帧）持有，读取不影响后续判定。
     *
     * @param base 本层 hurt 开始时的计数（onHurtEnter 压栈时记录）
     * @param self 本层 hurt 的目标实体（只认该实体自身的 post 增量，防嵌套实体事件污染）
     */
    public static boolean peekVanillaHurtEventPosted(long base, LivingEntity self) {
        Long last = LAST_POSTED_PER_ENTITY.get().get(self);
        return last != null && last > base;
    }

    /**
     * 攻击发起侧穿透拦截公共入口（v1.4.8 公共化）：近战 {@code Player.attack} 与弹射物
     * {@code AbstractArrow.onHitEntity} 两条路径的 {@code target.hurt()} 调用点共用。
     * <p>
     * 背景：覆写 {@code hurt()} 不调 super 的 Boss 让 {@code LivingEntity.hurt} 基类上的
     * 一切注入点（Layer 1/2）失明——攻击发起侧调用点是覆写绕不开的唯一可见层。近战
     * （Layer 0）自 v1.4.5 起已是完整触发器；v1.4.8 把主体抽到此处并补弹射物侧
     * （Layer 0.5，{@code onHitEntity} 的 hurt 调用点 @Redirect），行为完全一致。
     * <p>
     * 判定与结算（与原 Layer 0 逐条等价）：
     * <ul>
     *   <li>快照有效血量 + 吸收基线，正常调 {@code target.hurt(source, amount)}</li>
     *   <li>实际生效（扣血或扣吸收）→ 放行；原版管线未 post 事件时补发 LivingHurtEvent
     *       （覆写 hurt 不发事件的 Boss 场景，淬魂/禁疗/嗜血由此结算）</li>
     *   <li>未生效且 shouldPierce → 穿透三连（post + actuallyHurt 原始伤害 + 兜底）</li>
     * </ul>
     *
     * @param attackerSide 攻击发起侧实体（近战传玩家，弹射物侧传弹射物——仅用于
     *                     服务端/客户端判定，伤害归属追溯走 {@code source}）
     * @return 传回给原调用点的 hurt 返回值
     */
    public static boolean interceptAttackHurt(Entity attackerSide, Entity target, DamageSource source, float amount) {
        // 仅在服务端处理，客户端侧走原版管线
        if (attackerSide.level().isClientSide()) {
            return target.hurt(source, amount);
        }
        // 穿透逻辑仅对 LivingEntity 有意义；非 LivingEntity 直接走原版
        if (!(target instanceof LivingEntity living)) {
            return target.hurt(source, amount);
        }

        // 架空参照读数：自定义血条 Boss（亚波伦）原版槽被架空，扣血检测必须用真实血量，
        // 否则普通命中也会被误判"未扣血"而恒走穿透三连（满额直写、数值错位）
        float healthBefore = HealthUtil.getEffectiveHealth(living);
        // 吸收基线：穿透"实际生效"判定含吸收——伤害被吸收心吃掉时血量不动但吸收下降，
        // 算生效不算拦截（吸收是原版减伤行为而非无敌，穿透不越权绕过它）
        float absorptionBefore = living.getAbsorptionAmount();
        // 本次攻击作用域隔离：记录 post 计数基线，consume 只反映"本次 hurt 期间"的新增
        // （环境噪声 hurt（怪物互殴等）在两次 attack 之间的 post 计入基线，不会被下次消费）。
        // v1.4.9.5 栈式化：begin 原实现直接覆盖 ThreadLocal 单槽，嵌套攻击（hurt 管线内
        // 监听器再发起 Player.attack，反伤/连击类模组）会覆盖外层基线，外层返回后 consume
        // 拿内层基线比较 → 外层已 post 被误判未 post → 补发事件双结算。与 IN_PIERCING 的
        // finally 恢复同款弹栈模式，保持外层基线连续
        long prevScopeBase = VANILLA_HURT_SCOPE_BASE.get();
        VANILLA_HURT_SCOPE_BASE.set(VANILLA_HURT_EVENT_POST_COUNT.get());
        // 审查修 v1.4.9.10：hurt 调用链深度标记（Layer 2 情况 A 据此把穿透标记限定在同一 hurt 链内）
        int prevDepth = HURT_INTERCEPT_DEPTH.get();
        HURT_INTERCEPT_DEPTH.set(prevDepth + 1);
        // 审查修 v1.4.9.10：提交标记——首次 target.hurt 返回后置 true，catch 不再二次 hurt。
        // 审查修 v1.4.9.11（CMB-05）：本层帧同时压入 HURT_COMMIT_FRAMES，Layer 2 情况 A 在
        // 真实扣血提交点（invokeActuallyHurt 之前）通过 markHurtDamageCommitted(living) 提前置位，
        // 异常窗口不再二次 hurt。
        boolean[] committed = {false};
        HURT_COMMIT_FRAMES.get().push(new HurtCommitFrame(living, committed));
        try {
            return doInterceptAttackHurt(living, target, source, amount, healthBefore, absorptionBefore, committed);
        } catch (Throwable t) {
            // 审查修（遗漏补，异常安全）：本方法是 Layer 0/0.5 三个 @Redirect 的返回值来源，
            // 且内部 postHurtEvent 会经事件总线调用**第三方模组的 hurt 监听器**——异常面比
            // BloodWriteEngine.execute 更大。原先无顶层 catch，任一 RuntimeException 会沿注入点
            // 穿透到原版攻击链（伤害管线断裂）。兜住并退化为原版 hurt；VirtualMachineError 上抛
            // （与 execute 同口径——带着可能的 JVM 不一致状态继续跑更危险）
            if (t instanceof VirtualMachineError vme) throw vme;
            if (!interceptFaultLogged) {
                interceptFaultLogged = true;
                LOGGER.warn("[破敌] interceptAttackHurt 顶层异常（后续同类异常静默，本次退化为原版 hurt）", t);
            }
            // 审查修 v1.4.9.10：首次 target.hurt 已提交则绝不重发——旧实现无条件重发，hurt 之后
            // 的任何异常（postHurtEvent/actuallyHurt/afterPierceFallback）都会再打一次满额伤害。
            // 已提交按"已消费"返回 true（与穿透三连一致：让原版击退/火焰附加等附魔正常执行）
            if (committed[0]) {
                return true;
            }
            return target.hurt(source, amount);
        } finally {
            HURT_INTERCEPT_DEPTH.set(prevDepth);
            Deque<HurtCommitFrame> frames = HURT_COMMIT_FRAMES.get();
            if (!frames.isEmpty()) {
                frames.pop();
            }
            if (prevDepth <= 0) {
                // 审查修 v1.4.9.10：最外层收尾清穿透标记（异常/未消费路径防跨调用泄漏；
                // hurt 不跨 tick，此处归零即保证标记只在同一 hurt 调用链内生效）
                PIERCED_IN_CURRENT_HURT.remove();
                // 审查修 v1.4.9.11（CMB-05）：最外层清空提交帧栈（异常路径防 ThreadLocal 残留）
                HURT_COMMIT_FRAMES.remove();
            }
            VANILLA_HURT_SCOPE_BASE.set(prevScopeBase);
        }
    }

    /** {@code interceptAttackHurt} 主体（作用域基线已由外层压栈/弹栈管理）。
     *  {@code committed[0]} 在首次 target.hurt 返回后置 true（顶层 catch 据此不再重发 hurt）。 */
    private static boolean doInterceptAttackHurt(LivingEntity living, Entity target, DamageSource source,
                                                 float amount, float healthBefore, float absorptionBefore,
                                                 boolean[] committed) {
        boolean hurtResult = target.hurt(source, amount);
        // 审查修 v1.4.9.10：真伤已提交（含紧随其后的穿透三连），catch 兜底不得再重发 hurt
        committed[0] = true;
        // 审查修 v1.4.9.10：Layer 2 情况 A 已在本次 hurt 内完成穿透三连 -> 消费标记直接放行；
        // 否则 "Boss 结算后恢复血量" 会让本层再跑一轮穿透（同一次攻击二次 post + 二次 actuallyHurt）
        if (consumePiercedInCurrentHurt(target)) {
            return true;
        }

        // 实际生效（扣血或扣吸收）就放行（不管 hurtResult 真假）。用 getEffectiveHealth 直读真实血量，
        // 防 Boss 用 ASM/Mixin 改写 getHealth() 返回假值（Fantasy Ending delta 式）。
        // 覆盖：① 普攻原版怪 ② fdbosses 调 super 扣血但 return false ③ Boss 假成功/拦截 ④ 吸收怪
        // ⑤ 覆写 hurt 不发事件但按自己内部轨结算的 Boss（事件未 post → 补发，淬魂/禁疗由此结算）
        if (HealthUtil.getEffectiveHealth(living) + living.getAbsorptionAmount() < healthBefore + absorptionBefore) {
            // 扣血了，放行。仅当原版管线未 post 事件时补发 LivingHurtEvent——
            // 正常环境 hurt() 内 ForgeHooks.onLivingHurt（或 Layer 2.5 手动 post）已发过，
            // 重复补发会让淬魂/嗜血/禁疗等监听器同 tick 双倍结算（影杀已有 SHADOW_KILL_TICKED 去重）。
            // 消费式读取：标记只反映本次 hurt；ASM 跳过 ForgeHooks 的环境（fantasy_ending 等）标记为 false 仍需补发
            if (!consumeVanillaHurtEventPosted(living)) {
                DebugLog.piercingGaze("[破敌] 命中生效但事件未 post（覆写 hurt 不走 Forge 管线？）→ 补发 LivingHurtEvent：{} amount={}",
                    living.getClass().getSimpleName(), amount);
                postHurtEvent(living, source, amount);
            }
            return true;
        }

        // 否则（返回 false / return true 假成功未扣血）-> 穿透门禁统一入口：
        // 攻击者持破敌之眼 + 非友伤 + 非玩家目标（PVP 禁用）
        if (!shouldPierce(source, living)) {
            // 非破敌之眼/友伤/PVP：穿透不适用。此处的 consume 调用是防御性同步
            // （非消费式读，计数单调递增——历史版本为布尔标记时的"置 false"语义，
            // 计数方案下因单调性该调用对下次判定无实际影响，保留作分层一致性行为）
            consumeVanillaHurtEventPosted(living);
            return hurtResult;
        }

        // 穿透结算三连（与 Layer 2 情况 A 完全一致）：
        // 1. post LivingHurtEvent（取 max 防限伤，让淬魂/影杀 正常追加伤害）
        // 2. actuallyHurt 直写（绕过 hurt 内护甲/无敌判定）
        // 3. 血量直写兜底 + 清自定义无敌字段（防 Boss 注入 setHealth 恢复 / 锁死影杀 NBT）
        // 风暴守卫：post 期间第三方监听器递归 target.hurt() 时，递归层 HEAD 压栈
        // 捕获到本层 IN_PIERCING=true 即可跳过穿透阻断递归（与 Layer 2 情况 A 同款）。
        // finally 恢复旧值而非硬置 false：本层 post 若发生在外层 Layer 2 情况 A 的
        // 监听器链内（监听器调 player.attack），硬置 false 会清掉外层风暴守卫
        // 直到外层弹栈——恢复旧值保持守卫连续
        boolean prevInPiercing = IN_PIERCING.get();
        IN_PIERCING.set(true);
        try {
            // 审查修 v1.4.9.11（CMB-02）：三连首跳走预览事件——保留第三方 max 语义，
            // 本模组防御方禁疗易伤留给紧随其后的 actuallyHurt 真实事件应用一次
            float effective = postPreviewHurtEvent(living, source, amount);
            invokeActuallyHurt(living, source, effective);
            afterPierceFallback(living, source, effective, healthBefore, absorptionBefore);
            // 穿透反馈（穿透三连 = 真穿透；同目标同 tick 节流防三连刷屏）
            pierceFeedback(living);
        } finally {
            IN_PIERCING.set(prevInPiercing);
        }

        return true; // 返回 true 让击退/火焰附加等附魔正常执行
    }

    /**
     * 追溯真正的攻击者：直接实体 -> 间接实体 -> 弹射物发射者。
     * <p>
     * 弹射物（箭/弩箭/火球等）的 {@code getEntity()} 通常是弹射物本身，
     * 需进一步取 {@code getOwner()} 才是持破敌之眼的发射者。
     */
    public static Entity resolveAttacker(DamageSource source) {
        Entity attacker = source.getEntity();
        if (attacker == null) {
            attacker = source.getDirectEntity();
        }
        if (attacker instanceof Projectile projectile) {
            attacker = projectile.getOwner();
        }
        return attacker;
    }

    /**
     * 检查 LivingEntity 是否持有破敌之眼附魔且满足能力门禁。
     * <p>
     * 玩家需同时满足"冒险饰品激活 + piercing_gaze 能力可用"；
     * 非玩家实体（理论上不会持有，但保留兼容）只检查附魔。
     */
    public static boolean hasPiercingGaze(LivingEntity entity) {
        // AdventurePower.hasPiercingGaze 已含 (isAdventurer||isFullyUnlocked) && isAbilityEnabled 检查
        // isAbilityEnabled 内部已蕴含 isAbilityUnlocked（enabledAbilityCache.contains），无需再查 isAbilityAvailable
        return AdventurePower.hasPiercingGaze(entity);
    }

    /**
     * 破敌之眼穿透门禁统一入口：攻击者持有破敌之眼 + 非友伤 + 非玩家目标（PVP 禁用）。
     * <p>
     * Layer 0（Player.attack）/ Layer 1（isInvulnerableTo）/ Layer 2（hurt RETURN）
     * 三个注入点共用此方法，门禁规则单一来源——新增排除条件只改这一处。
     *
     * @param source 伤害源（内部追溯真正的攻击者）
     * @param target 受击目标
     * @return true 表示这是一次应当穿透的破敌之眼攻击
     */
    public static boolean shouldPierce(DamageSource source, LivingEntity target) {
        // PVP 默认禁用（v1.4.9.1 可配置，默认 false）：穿透三连会绕过玩家 hurt 被取消时的保护
        //（PVP 保护类模组），且觉醒禁无敌帧让对手无敌帧失效——对玩家目标一律不穿透；
        // 开启后仅放进"穿透判定 + hurt 管线条目"，觉醒禁无敌帧同步放开。
        // <b>分层界限（本轮定案）</b>：与玩家防御自冲突的<b>引擎写侧</b>——
        // {@code afterPierceFallback} 的兜底直写与清自定义无敌计时——对玩家目标<b>恒短路</b>
        // （见该方法的 Player guard）。即开启本开关不等于"用引擎压穿玩家防御"；但也不等于
        // "完全走原版 hurt 管线"——穿透三连仍直调 actuallyHurt 且觉醒禁无敌帧仍生效，
        // 详见 afterPierceFallback 的注释
        if (target instanceof Player && !ModConfig.PIERCING_GAZE_PVP_ENABLED.get()) {
            return false;
        }
        Entity attacker = resolveAttacker(source);
        if (!(attacker instanceof LivingEntity living)) {
            return false;
        }
        if (!hasPiercingGaze(living)) {
            return false;
        }
        // 友好火力保护：不穿透自己驯服生物
        if (FriendlyFireProtection.isOwnerTarget(living, target)) {
            return false;
        }
        return true;
    }

    /**
     * 手动 post {@link LivingHurtEvent}，返回取 {@code max(原值, 事件值)} 后的有效伤害。
     * <p>
     * 破敌之眼下伤害只能涨不能降--淬魂/影杀 等追加的伤害保留，Boss 限伤被忽略。
     * 即使事件被其他 mod 取消，破敌之眼仍穿透（万能钥匙不受外部取消影响），
     * 故不检查 {@code event.isCanceled()}。
     *
     * @param target 受击目标
     * @param source 伤害源
     * @param amount 原始伤害量
     * @return 经事件处理、取 max 后的有效伤害量
     */
    public static float postHurtEvent(LivingEntity target, DamageSource source, float amount) {
        LivingHurtEvent event = new LivingHurtEvent(target, source, amount);
        MinecraftForge.EVENT_BUS.post(event);
        return Math.max(amount, event.getAmount());
    }

    /**
     * 审查修 v1.4.9.11（CMB-02）：穿透三连使用的“预览事件” post——语义与
     * {@link #postHurtEvent} 相同（取 max 保留第三方加伤/限伤），但 post 期间置位
     * {@link #isHurtEventPreview(LivingHurtEvent)} 匹配该事件实例，使本模组自身防御方觉醒禁疗易伤不在预览事件里乘，
     * 只在其后 actuallyHurt 内的真实事件应用一次（防 1.2× → 1.44× 平方）。可嵌套（保存/恢复外层预览）。
     */
    public static float postPreviewHurtEvent(LivingEntity target, DamageSource source, float amount) {
        LivingHurtEvent event = new LivingHurtEvent(target, source, amount);
        LivingHurtEvent prev = PREVIEW_HURT_EVENT.get();
        PREVIEW_HURT_EVENT.set(event);
        try {
            MinecraftForge.EVENT_BUS.post(event);
            return Math.max(amount, event.getAmount());
        } finally {
            if (prev == null) {
                PREVIEW_HURT_EVENT.remove();
            } else {
                PREVIEW_HURT_EVENT.set(prev);
            }
        }
    }

    /**
     * 直写伤害 - 调用 {@link LivingEntity#actuallyHurt} 绕过 hurt() 内的护甲/无敌判定。
     * <p>
     * 通过 {@link PiercingGazeLivingEntityAccessor} 的 {@code @Invoker} 调用，
     * Java 虚分派会一路走到 {@code LivingEntity.actuallyHurt}（绝大多数 Boss 未重写此方法），
     * 完全绕过 Boss 在 hurt() 中设置的 vulnerable/护盾/角度等防御关卡。
     *
     * @param target 目标实体
     * @param source 伤害源
     * @param amount 伤害量（建议为 {@link #postHurtEvent} 取 max 后的值）
     */
    public static void invokeActuallyHurt(LivingEntity target, DamageSource source, float amount) {
        ((PiercingGazeLivingEntityAccessor) target).invokeActuallyHurt(source, amount);
    }

    /**
     * 穿透后兜底 - 血量直写 + 死亡结算补完 + 清自定义无敌字段。
     * <p>
     * <b>血量直写兜底</b>：部分 Boss（如亚波伦 RevelationFix）通过注入 {@code setHealth()}
     * 在 {@code actuallyHurt()} 后将血量恢复至损伤前水平。若检测到血量未实际扣除，
     * 强制直写 {@code DataItem.value} 字段绕过 {@code SynchedEntityData.set()} 及一切
     * {@code setHealth()} 覆写拦截。
     * <p>
     * <b>吸收感知（v1.4.5）</b>："实际生效"判定此前只看血量--伤害被伤害吸收心吃掉时
     * 血量不动，会被误判"未扣血"：Layer 0 会对吸收怪重跑穿透三连（与 Layer 2 的
     * actuallyHurt 双倍结算），本兜底的"血量未降"检测也会恒成立（每刀额外磨 1%）。
     * 吸收是原版减伤行为而非无敌，穿透不越权绕过它--判据改为"血量与吸收均未下降"
     * 才确认拦截。
     * <p>
     * <b>死亡结算补完（v1.4.5）</b>：穿透三连绕过 hurt()，其尾部的 die() 调用点不会
     * 执行--目标被打到致死时无人调 die（原版 die 服务端唯一调用点是 hurt() 尾部，
     * 直写 0 后只会被 tickDeath 20 tick 静默移除，零掉落零经验零事件）。统一在
     * 三连收口（本方法）补完原版死亡；拦死者由 {@link DeathFinalizer} 内部门禁跳过
     * （处决=影杀）。
     * <p>
     * <b>清自定义无敌字段</b>：部分 Boss（如 Goety Apostle）在 {@code actuallyHurt()} 中设置
     * {@code moddedInvul} 等字段，不清除会导致下次 hurt() 检测到 >0 直接 return false 且不调
     * super.hurt()，锁死影杀 NBT 影子血量更新。
     *
     * @param target 目标实体
     * @param source 击杀伤害源（死亡结算补完的掉落归属来源）
     * @param effectiveAmount 实际生效的伤害量
     * @param healthBefore actuallyHurt 执行前的血量（血量直写的写入参照）
     * @param absorptionBefore 伤害结算前的伤害吸收量（拦截判定基准，与 healthBefore 配对）
     */
    public static void afterPierceFallback(LivingEntity target, DamageSource source, float effectiveAmount,
                                           float healthBefore, float absorptionBefore) {
        // PVP 分层分支（v1.4.9.6+）：对玩家目标本兜底**整体短路**——
        // ①引擎兜底直写（功能主体）：先按层走 L1 setter（此时仍是 data.set），被数据层拦下后才
        //    落到 L2 的 DataItem.value **字段**直写——即"绕过受击方拒绝篡改"只在 L2 之后成立；
        //    而真血侧又会把该值当非法降血修复拉回 → 净效果多为"瞬时数值"，却带着与玩家防御
        //    自冲突的写侧。故对玩家不补刀。
        // ②清自定义无敌计时（InvulClearUtil）——<b>对玩家不是 no-op</b>（复查核实）：其扫描
        //    规则为"int 字段名含 invul/Invul"且只排除 Entity/LivingEntity 两层，而
        //    {@code ServerPlayer} 声明了 {@code private int spawnInvulnerableTime} → 命中并被清零。
        //    即改动前**每一次**玩家目标的 afterPierceFallback（含 Layer 2 情况 B 的普通命中）
        //    都在清玩家的出生/重生无敌计时；本守卫顺带修掉了这个真实副作用
        // ③DeathFinalizer：本身已带 Player guard（恒 no-op），随本分支一并短路
        // <b>分层边界（勿过度理解）</b>：短路只覆盖本兜底的写侧。穿透三连本身仍会
        // {@code invokeActuallyHurt} 直调（绕过 hurt() 的无敌帧/盾牌/睡眠等关卡，这是穿透能力的
        // 既有语义）；觉醒"破无敌一击"对玩家的 invulnerableTime 剥离也仍按
        // piercing_gaze_pvp_enabled 生效（v1.4.9.1 既有设计）。故本分支不等于"玩家完全走
        // 原版 hurt 管线"，与淬魂的差异在于：淬魂对玩家是**连无敌帧都不清**、只留自定义伤害源
        // 走 hurt；破敌对玩家仍是"穿透语义 + 引擎写侧短路"
        if (target instanceof Player) return;
        // 架空参照读数：自定义血条 Boss（亚波伦）原版槽被架空，getHealthDirect 读到不动值，
        // 会导致"血量未下降"检测恒成立而每击触发直写兜底（数值错位）；取真实血量判断。
        // 吸收感知：吸收心吃掉伤害时血量不动但吸收下降，不算拦截（原版行为非无敌）
        if (effectiveAmount > 0.0F && !TrustedRead.isFactuallyDead(target)
            && HealthUtil.getEffectiveHealth(target) + target.getAbsorptionAmount() >= healthBefore + absorptionBefore) {
            // v1.4.4 收紧（UomWither 实测）：effectiveAmount 是穿透补 post 的事件链结算值
            // （饰品加伤可放大），原公式 Math.max(0, healthBefore - effectiveAmount) 在
            // 伤害 ≥ 血量时 clamp 0——磨血语义意外变成处决写 0（Boss 血量 0 直接触发其终式，
            // 满搭配饰下"秒杀"观感）。兜底只补"未造成的那部分伤害"，上限 =
            // 目标最大生命 × piercing_gaze_fallback_cap_percent（默认 1%）：
            // 最大生命基准每刀恒定（等差，约 100 刀磨完归零→正规终式收尾）；当前生命基准会
            // 等比收敛（血 1.0 时每刀 0.01）配合保活 Boss（血量>0 不死）=磨血僵局，实测打不死。
            // 基准用 getMaxHealth()（与淬魂 hpRatio 同源——UomWither 该类覆写返回血条满值
            // 49360；初版用 getAttribute(MAX_HEALTH).getValue() 读到 32400 低估约 34%）。
            // 注意：getMaxHealth() 覆写在 Boss 终式期返回 0.3999 显示值（cap 塌陷无碍——终式
            // 归零由淬魂磨血收尾/影杀处决接管）；null 属性 fallback 已不需要（getMaxHealth 恒有）
            float maxHp = target.getMaxHealth();
            float fallbackCap = maxHp * ModConfig.PIERCING_GAZE_FALLBACK_CAP_PERCENT.get().floatValue();
            float fallbackDamage = Math.min(effectiveAmount, fallbackCap);
            DebugLog.piercingGaze("[破敌] 穿透后血量未降（{} >= {}）-> 兜底补刀（上限 {}，实际 {}）",
                HealthUtil.getEffectiveHealth(target), healthBefore, fallbackCap, fallbackDamage);
            // v1.4.6 修复（亚波伦实测）：写入基准取 max(当前读数, healthBefore)——healthBefore
            // 失真低值时（亚波伦 getHealth ASM 覆写伪装值 33.0 经 Layer 2 的 ThreadLocal
            // fallback 裸读路径泄入），原公式 execute(healthBefore - fallback) 会把高血目标
            // 一击跳崖写到伪装值附近（实测 620 血被写到 31.62 = 33.0 - 1.38，"空手一击秒残血"）。
            // max 取高者：正常穿透（before 正确、actuallyHurt 已扣血）当前 < before → 基准 =
            // before（原逻辑不变）；before 失真低值 → 基准 = 当前读数（磨血语义 = 从当前再扣
            // 一截），对 UomWither 终式显示值污染（当前 0.3999 < before 真血）同样取 before 不变
            float baseline = Math.max(HealthUtil.getEffectiveHealth(target), healthBefore);
            // v1.4.2：五层引擎（磨血语义）--L3/L4 覆盖静态 Map/加密存储型高级 Boss；
            // 全层失败退 raw（与原 setAllHealthLikeRaw 行为等价）。
            // v1.4.3 二十轮：清盾前置已下沉引擎 execute 磨血分支统一处理（调用点零纪律）
            BloodWriteEngine.execute(target, Math.max(baseline - fallbackDamage, 0.0F),
                DebugLog.EngineCaller.PIERCING_GAZE);
        }
        InvulClearUtil.clearCustomInvulTimers(target);
        // 死亡结算补完：穿透绕过 hurt() 尾部的 die 调用点，致死一刀在此补完原版死亡
        // （同时覆盖 actuallyHurt 直调致死与上方兜底直写致死两种情况）
        DeathFinalizer.completeVanillaDeath(target, source, DebugLog.EngineCaller.PIERCING_GAZE);
    }

    /**
     * 穿透反馈：屏障破碎音效 + 玻璃碎片粒子（服务端广播）。
     * <p>
     * <b>只由穿透分支显式调用</b>（Layer 0 穿透三连 / Layer 2 情况 A 与 posted+blocked）——
     * 三个结算收口（postHurtEvent / invokeActuallyHurt / afterPierceFallback）同时被
     * Layer 2 情况 B（原版管线正常结算的普通命中）调用，不能作为反馈挂载点，
     * 否则破敌之眼持有者的每次普通命中都会误触发"屏障破碎"。
     * <p>
     * 节流：{@link WeakHashMap} 按"同目标同 tick"只反馈一次（一次穿透三连
     * 多次调用不刷屏），实体 GC/卸载后条目自动释放，不持久化不泄漏。
     */
    private static final Map<Entity, Long> LAST_PIERCE_FEEDBACK_TICK =
        java.util.Collections.synchronizedMap(new WeakHashMap<>());

    /** 穿透反馈（服务端广播，仅穿透分支调用） */
    public static void pierceFeedback(LivingEntity target) {
        if (!ModConfig.PIERCING_GAZE_FEEDBACK_ENABLED.get()) return;
        if (!(target.level() instanceof ServerLevel serverLevel)) return;

        // 同目标同 tick 只反馈一次（穿透三连不刷屏）
        long now = serverLevel.getGameTime();
        Long last = LAST_PIERCE_FEEDBACK_TICK.get(target);
        if (last != null && last == now) return;
        LAST_PIERCE_FEEDBACK_TICK.put(target, now);

        // "屏障碎了"：玻璃破碎音效 + 玻璃碎片粒子
        serverLevel.playSound(null, target.getX(), target.getY() + target.getBbHeight() * 0.5, target.getZ(),
            SoundEvents.GLASS_BREAK, SoundSource.BLOCKS, 1.0F, 1.1F);
        int count = ModConfig.PIERCING_GAZE_FEEDBACK_PARTICLE_COUNT.get();
        if (count > 0) {
            serverLevel.sendParticles(new ItemParticleOption(ParticleTypes.ITEM, new ItemStack(Items.GLASS_PANE)),
                target.getX(), target.getY() + target.getBbHeight() * 0.5, target.getZ(),
                count, 0.4, 0.4, 0.4, 0.1);
        }
    }
}
