package com.ayin90723.adventure_power.util.probe.gate;

import com.ayin90723.adventure_power.AdventurePower;
import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.util.DebugLog;
import com.ayin90723.adventure_power.util.HealthUtil;
import com.ayin90723.adventure_power.util.probe.PendingVerifyRegistry;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.TickEvent.Phase;
import net.minecraftforge.event.TickEvent.ServerTickEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GateOracle 阶段四+五（docs/gate-oracle-proposal.md §6/§6.1/§6.2；当前实现口径见下，
 * 设计文档由 infra 同步）：数值探针全败（engine-exhausted）后改用 liveness 语义定位并
 * 打开存活许可，让目标走正规死亡链（战利品/BossBar/簿记对方自清），失败退影杀善后段
 * （开门优先、抹除兜底，零退化）。
 * <p>
 * <b>当前实际梯级</b>（每个 Boss 类首杀走梯；只有通过硬证据验证的路线才写入
 * {@code GatePlan.resolved} 缓存，回放仍验证照常、失败作废重走梯）：
 * <ol>
 *   <li><b>resolved 快路径</b>：仅 KILL_TOOL / DEATH_KEY / INLINE_DIE 三种已证明路线会固化；
 *       EXEC_COMBO 候选与 deathSequence 触发成功都不再写入 resolved。</li>
 *   <li><b>DEATH_KEY</b>（v1.4.9 钥匙层，默认开）：静态识别 codec，写钥匙 + 读回验证 +
 *       pending 窗口等 Boss 自身死亡序列；窗口末硬证据（isRemoved||deathTime&gt;0）成立才
 *       成功，否则回滚钥匙并落 {@code runLadderTail}。纯 liveness-codec 类无普通候选
 *       也能进入本层（适用性判断把钥匙可用性纳入入口条件）。</li>
 *   <li><b>runLadderTail</b>（钥匙失败/超时回滚后重入）：
 *     <ol type="a">
 *       <li><b>KILL_TOOL</b>：反射调用目标自己的静态击杀工具。签名闸要求恰一个 Entity 参、
 *           UUID 参取 target，其余实参按调用点操作数栈逐参数精确回放（任一位不确定即弃用）；
 *           名字含 despawn/remove 的移除型候选降级不调用。成功门槛 = 死亡事件已发且
 *           死亡流程状态落地（dead 字段/移除）或 deathTime&gt;0——纯 isRemoved 不认。</li>
 *       <li><b>deathSequence 触发</b>：写 TRUE 挂 pending 等对面自己的 tick 启动演出（不调 die）。
 *           窗口末仅认 isRemoved||deathTime&gt;0 硬证据；无证据（含仅名义 !isAlive）按
 *           onFail 语义还原候选、置 skipDeathSequence、异常安全地落 {@code runLadderTail}。</li>
 *       <li><b>裸 die() 基线</b>：不写任何候选直接 {@code target.die(source)}——同步硬证据
 *           成立即成功（记 INLINE_DIE）；事件已发但硬证据未出挂 pending 等窗口；基线失败
 *           才逐个试探 EXEC_COMBO 候选。</li>
 *       <li><b>EXEC_COMBO 因果验证</b>：一次只写一个死亡门候选（仅 isAlive/isDeadOrDying/die
 *           覆写及其 this 委托读到的字段/槽），写后读回确认生效且值确有变化，再调 die；
 *           基线已失败的前提下，该候选使 die 出现硬证据（同步或异步窗口）才保留该候选；
 *           否则还原继续下一候选。成功后不缓存 EXEC_COMBO 候选（显著降低 per-class 固化面）。</li>
 *       <li><b>同栈 die 兜底</b>：候选全败后 {@code target.die(source)} 再确认一次，成功记
 *           INLINE_DIE；仍失败补跑 {@code finalizeFallback}。</li>
 *     </ol>
 *   </li>
 * </ol>
 * 旧的静默写/响写/可逆探针轮询梯（POLL_SILENT/LOUD_SET/probeReversible/flipAndObserve）
 * 自 EXEC_COMBO 取代后无入口，v1.4.9.11 已删除；勿按历史文档理解本类梯级。
 * <p>
 * <b>硬证据口径</b>：{@code confirmDead} 只认容器/流程硬证据（isRemoved || deathTime&gt;0）；
 * {@code LivingDeathEvent} 仅当 tick 观测记录（DEATH_SEEN），在 KILL_TOOL 成功判据中与
 * dead 字段/移除状态合用（单独 isRemoved 不足以通过）。
 * <p>
 * 接入点：影杀 saturationKill 归零段 {@code BloodWriteEngine.execute(target, 0)} 返回
 * exhausted 或目标仍未移除时；禁疗 FORCE_KILL 终局复验。淬魂磨血不触发——伤害语义与
 * 开门语义冲突。
 */
@Mod.EventBusSubscriber(modid = AdventurePower.MODID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class GateOracle {

    private GateOracle() {
    }

    /**
     * tryOpen 结果：SYNC_DEAD=同步确认死亡（正规链自清）；PENDING=轮询等待（善后段已挂兜底）；
     * FAILED=升级梯全败（<b>善后已由 finalizeFallback 跑过</b>，调用方须直接 return，勿双跑）；
     * NOT_APPLICABLE=目标不适用（无覆写/开关关/异常——未做任何事，调用方继续原流程）。
     */
    public enum OpenResult { SYNC_DEAD, PENDING, FAILED, NOT_APPLICABLE }

    // ==================== LivingDeathEvent 观测（KILL_TOOL despawn 区分） ====================

    /** 当 tick 观测到 LivingDeathEvent 的实体（ServerTick END 清空防泄漏；正规 kill 自然发事件，despawn 不发）。 */
    private static final Set<UUID> DEATH_SEEN = ConcurrentHashMap.newKeySet();

    /** 开门尝试中的目标（防重入：等待窗口内影杀再次触发不重复堆任务/重复写）。 */
    private static final Set<UUID> OPENING = ConcurrentHashMap.newKeySet();

    @SubscribeEvent
    public static void onLivingDeath(LivingDeathEvent event) {
        // 二次审验 AUDx-01：仅记录未被取消的死亡事件——被取消的事件不代表死亡流程已启动，
        // 若计入 DEATH_SEEN 会让基线/候选 die 误挂等待窗口并在失败续跑时重复调用 die。
        if (!event.getEntity().level().isClientSide() && !event.isCanceled()) {
            DEATH_SEEN.add(event.getEntity().getUUID());
            // 审查修 P1：清 OPENING 必须带容器/字段硬证据——die() 在方法体**第一条指令**就
            // post LivingDeathEvent（字节码实证：ForgeHooks.onLivingDeath 在偏移 0，dead=true
            // 在偏移 107，死亡移除更后），事件随后可能被第三方 cancel（复活型/禁疗对手）或被
            // die 覆写中途 return。原实现无条件清，等价于"只要尝试过 die 就解除开门去重"：
            // COMBO ASYNC 挂窗口期间再次 tryOpen（影子血量再次归零 / 禁疗二次 cancel）即可
            // 再挂一个 pending，两个窗口末各自 onFail → 两次 finalizeFallback →
            // 双 LivingDeathEvent + 双 dropAllDeathLoot（ExecutionFinalizer 各段不幂等）。
            // <b>口径说明（复查修正）</b>：因事件时点恒早于 dead/deathTime 置位，本处的
            // hardDead 判定在真实 die 路径下**几乎恒为 false**——即本处理器实际不再承担清除
            // 职责，只覆盖"重复 post / die 覆写先递增 deathTime 再 post"等边角。窗口内的正常
            // 清理由各 pending 任务的四路回调（onVerify/onDead/onCancel/onFail）与 tryOpen
            // 自身的非 PENDING 出口承担；唯一"不清"的出口是各 onDead/onFail 里
            // `runLadderTail() == PENDING`，而返回 PENDING 的两个来源都必然新挂一个 pending
            // 任务（后者自清），归纳闭合、无遗漏路径（复查已逐条枚举验证）
            Entity died = event.getEntity();
            // 死期字段经 @Accessor 直读（与 TrueHealthMixin 同通道；GateAttempt.deathTimeOf
            // 是内层类私有，外层事件处理器不复用）
            boolean hardDead = died.isRemoved();
            if (!hardDead && died instanceof LivingEntity le) {
                hardDead = ((com.ayin90723.adventure_power.mixin.LivingEntityFieldsAccessor) (Object) le)
                    .adventure_power$getDeathTime() > 0;
            }
            if (hardDead) {
                OPENING.remove(died.getUUID());
            }
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent event) {
        if (event.phase == Phase.END) DEATH_SEEN.clear();
    }

    // ==================== 主入口 ====================

    /**
     * GateOpen 主入口（影杀 saturationKill 在 engine-exhausted 后调用）。
     *
     * @param finalizeFallback 全败兜底（影杀善后段：战利品+事件+移除链+容器抹除）——
     *                         轮询型等待超时的降级链末端执行
     */
    public static OpenResult tryOpen(LivingEntity target, DamageSource source, Runnable finalizeFallback) {
        if (!ModConfig.GATE_ORACLE_ENABLED.get()) {
            DebugLog.probe("[GateOracle] 引擎 exhausted 且开关关闭（gate_oracle_enabled=false），跳过语义开门");
            return OpenResult.NOT_APPLICABLE;
        }
        if (target instanceof Player) return OpenResult.NOT_APPLICABLE; // 审查修 P3#10：FAILED=善后已跑过，此处未做任何事
        if (!OPENING.add(target.getUUID())) return OpenResult.PENDING; // 已有开门尝试在等待——不重入
        // [审查修 v1.4.9.8] 依据 docs/review/v1.4.9.7/11-verify-engine.md 原 #2（复核终裁：降级 P3，
        // 但确认成立为硬化项）：本行原位于 try 之外，是 OPENING.add（:131）之后**唯一未被 Throwable
        // 安全网覆盖**的语句——clearShieldComponents 内的 GateAnalyzer.analyzeComposite/scanComposite
        // 只 catch (Exception)（GateAnalyzer.java:932-935），Error 可穿透而不清 OPENING；与 v1.4.9.6
        // 已修的同型缺陷同形状。移入 try 使 :146 的 Throwable 安全网完整覆盖 add 之后的全部代码。
        // 复核已证伪"永久 PENDING 不可击杀"的后果（Error 经 EventBus 重抛 → 崩服；OPENING 是静态集合
        // 重启即重建），故本次只做位置硬化，不改任何逻辑。
        try {
            // 处决语境破盾（2026-08-21 四轮实测驱动）：合成血 Boss 的真血探针（写真血 0 →
            // 合成读数须归 0 才翻 liveness）在盾 >0 时恒失败（读数 = 0+盾 > 0）——先清盾
            // 给 DERIVED_BLOOD/PROGRESS 真血候选铺路（影杀处决语境清盾语义天然合理）
            com.ayin90723.adventure_power.util.probe.MultiStoreWriter.clearShieldComponents(target);
            GateAnalyzer.GatePlan plan = GateAnalyzer.analyze(target);
            // 审查修 F-26/GATE-06：适用性不能只看普通候选/killTool——纯 liveness-codec 类
            // 的候选字段是引用类型（codec 字段不入 candidates），必须把死亡钥匙可用性纳入入口
            // 条件，否则 plan.isEmpty() 会在 DEATH_KEY 尝试前把该类挡回 NOT_APPLICABLE。
            GateAnalyzer.DeathKeyRecord deathKey = ModConfig.GATE_ORACLE_DEATH_KEY_ENABLED.get()
                ? GateAnalyzer.analyzeDeathGate(target.getClass()) : null;
            boolean hasKillRoute = false;
            for (GateAnalyzer.KillToolCandidate kt : plan.killTools) {
                if (!kt.removalLike) {
                    hasKillRoute = true;
                    break;
                }
            }
            boolean hasRoute = !plan.execCandidates.isEmpty() || hasKillRoute || deathKey != null;
            if (!hasRoute) {
                if (plan.overrides.isEmpty()) {
                    DebugLog.probe("[GateOracle] {} 无模组层 liveness 覆写，不适用", target.getClass().getSimpleName());
                } else {
                    DebugLog.probe("[GateOracle] {} 无可尝试的死亡门候选/击杀工具/死亡钥匙（仅非死亡门覆写或仅有 despawn/remove 降级工具），不适用",
                        target.getClass().getSimpleName());
                }
                OPENING.remove(target.getUUID());
                return OpenResult.NOT_APPLICABLE;
            }
            OpenResult r = new GateAttempt(target, source, plan, finalizeFallback).run();
            if (r != OpenResult.PENDING) OPENING.remove(target.getUUID());
            return r;
        } catch (Throwable t) {
            // 审查修（复查补，安全网）：原为 catch (Exception)——Error（典型即 GateAnalyzer
            // 反射段抛 NoClassDefFoundError）会穿透而不清 OPENING，该 UUID 永久留在集合里 →
            // 之后每次 tryOpen 恒 PENDING（影杀善后死锁）。此处收宽到 Throwable，
            // 与 BloodWriteEngine.execute / PiercingGazeUtil.interceptAttackHurt 同口径：
            // VirtualMachineError 清完状态后仍上抛（不带着 JVM 不一致状态继续）
            DebugLog.probe("[GateOracle] tryOpen 异常（零退化退影杀）: {}", t.toString());
            OPENING.remove(target.getUUID());
            if (t instanceof VirtualMachineError vme) throw vme;
            return OpenResult.NOT_APPLICABLE;
        }
    }

    /** 级联失效：击杀方案缓存清空（分析结论随类终身有效，仅 resolved 作废）。 */
    public static void invalidate() {
        GateAnalyzer.invalidate();
    }

    /** 击杀方案缓存：mode + 句柄（StateCandidate / KillToolCandidate）。 */
    private record ResolvedPlan(String mode, Object handle) {
    }

    // ==================== per-kill 状态机 ====================

    private static final class GateAttempt {
        final LivingEntity target;
        final DamageSource source;
        final GateAnalyzer.GatePlan plan;
        final Runnable finalizeFallback;
        /** 审查修 P2：deathSequence 触发模式失败过一次后置位——runLadderTail 复入时跳过
         *  deathSequence 循环，避免"onFail → 复入 → 同候选再触发 → 再失败"的往返，同时
         *  兑现本节注释与方案 §6.1 承诺的"窗口末未启动演出 → 退回 EXEC_COMBO 常规梯"。
         *  per-attempt 生命周期（GateAttempt 每次 tryOpen 新建），不跨击杀残留。 */
        boolean skipDeathSequence;
        /** 本次开门已尝试过的 KILL_TOOL（owner#name+desc）：工具调用不可撤销，deathSequence/
         *  钥匙失败重入 runLadderTail 或 resolved 快路径回放时不得重复调用同一工具
         *  （v1.4.9.11 二次审验 AUDx-04）。per-attempt 生命周期。 */
        final Set<String> killToolsTried = new HashSet<>();
        /** 本次开门的调用方归属（审查修：tryOpen 入口取一次 ThreadLocal 快照——pending 回调
         *  在 tryOpen 返回后才执行，那时上下文已还原，必须靠这里存的值恢复，否则窗口内
         *  onVerify/onDead/onFail 的全部诊断日志静默。调用方未包裹上下文时为 null → 与既有一致静默）。 */
        final DebugLog.EngineCaller caller;

        GateAttempt(LivingEntity target, DamageSource source, GateAnalyzer.GatePlan plan, Runnable finalizeFallback) {
            this.target = target;
            this.source = source;
            this.plan = plan;
            this.finalizeFallback = finalizeFallback;
            this.caller = DebugLog.currentCaller();
        }

        /**
         * 带调用方归属的 pending 注册（审查修，可观测性）：窗口末的异步回调在 tryOpen 返回后
         * 才被 PendingVerifyRegistry 驱动，那时 ENGINE_CALLER 已还原 → 任务体内的
         * onVerify/onDead/onCancel/onFail 日志全部静默（现场排障拿不到窗口内证据）。
         * 本包装在每次回调前后恢复本次开门的调用方归属，使日志按触发能力（影杀/禁疗）落开关。
         */
        private void registerPending(int ticks, PendingVerifyRegistry.PendingTask delegate) {
            PendingVerifyRegistry.register(target, ticks, PendingVerifyRegistry.TaskKind.GATE,
                new PendingVerifyRegistry.PendingTask() {
                    @Override
                    public boolean onVerify(LivingEntity t) {
                        return DebugLog.callWithCaller(caller, () -> delegate.onVerify(t));
                    }

                    @Override
                    public void onDead(LivingEntity t) {
                        DebugLog.runWithCaller(caller, () -> delegate.onDead(t));
                    }

                    @Override
                    public void onCancel() {
                        DebugLog.runWithCaller(caller, delegate::onCancel);
                    }

                    @Override
                    public void onFail(LivingEntity t) {
                        DebugLog.runWithCaller(caller, () -> delegate.onFail(t));
                    }
                });
        }

        OpenResult run() {
            // resolved 快路径（首杀升级梯裁决产物）：同模式直用，验证照常，失败作废重走梯
            Object resolved = plan.resolved;
            if (resolved instanceof ResolvedPlan rp) {
                OpenResult r = applyResolved(rp);
                if (r != null) return r;
                plan.resolved = null;
            }
            // v1.4.9 钥匙层（第三部分，七轮评审定序：resolved 判定后、KILL_TOOL 前——
            // 钥匙可验证可回滚[codec 读回验证 + 超时回滚零残留]，KILL_TOOL 为不可撤销的
            // 签名猜测调用，低激进性先行；钥匙超时回滚后经 runLadderTail 落入完整原梯[含 KILL_TOOL]）
            if (ModConfig.GATE_ORACLE_DEATH_KEY_ENABLED.get()) {
                if (unlockDeathGate()) {
                    return OpenResult.PENDING;
                }
            }
            return runLadderTail();
        }

        /**
         * 剩余梯（可重入——钥匙失败/超时回滚、deathSequence 窗口失败后重入）：
         * KILL_TOOL → deathSequence 触发 → 因果验证组合梯（裸 die 基线 → 单候选试探）→
         * 同栈 die 兜底。
         */
        private OpenResult runLadderTail() {
            // 梯级0：KILL_TOOL（不可撤销的静态工具调用——签名闸 + 逐参数常量 + 死亡硬证据）
            if (ModConfig.GATE_ORACLE_KILL_TOOL_ENABLED.get()) {
                for (GateAnalyzer.KillToolCandidate kt : plan.killTools) {
                    if (kt.removalLike) {
                        DebugLog.probe("[GateOracle] KILL_TOOL 降级跳过 {}（despawn/remove 型只移除不保证正规死亡）", kt);
                        continue;
                    }
                    if (!killToolsTried.add(killToolKey(kt))) {
                        DebugLog.probe("[GateOracle] KILL_TOOL 已尝试过，重入跳过 {}", kt);
                        continue;
                    }
                    UUID uuid = target.getUUID();
                    DEATH_SEEN.clear();
                    boolean invoked = invokeKillTool(kt);
                    if (invoked && killToolConfirmed(uuid)) {
                        plan.resolved = new ResolvedPlan("KILL_TOOL", kt);
                        DebugLog.probe("[GateOracle] KILL_TOOL 命中 {} → 正规死亡链自清", kt);
                        return OpenResult.SYNC_DEAD;
                    }
                    if (invoked) {
                        DebugLog.probe("[GateOracle] KILL_TOOL 已调用但无正规死亡硬证据（无死亡事件/死亡流程未启动），不采用 {}", kt);
                    }
                }
            }
            // 梯级1：deathSequence 触发模式（写 true + 等对面自己的 tick 启动死亡序列演出，不调 die）——
            // removalAuthorized 等快进通道实测被 Integrity 恢复（移除成功 0.5s 后 restored：对面管理系统
            // 的注销钩子挂在死亡序列流程里，快进死亡它看不到）；只对死亡门候选（isAlive/isDeadOrDying/die
            // 覆写来源）尝试，不再扫描 hurt/kill/remove 覆写里的同名普通数据字段。
            if (!skipDeathSequence) {
                for (GateAnalyzer.StateCandidate sc : plan.execCandidates) {
                    if (isDeathSequenceGate(sc) && triggerDeathSequence(sc)) {
                        return OpenResult.PENDING; // 演出期间等待，pending 裁决终态
                    }
                }
            }
            // 梯级2：因果验证组合梯——先裸 die() 基线，基线失败才逐个写单个死亡门候选试探。
            // （旧实现对所有候选无条件"写死态→die"且成功后保留+固化 per-class resolved——
            // 无关字段被持久改写并被同类目标反复重放；审查修 F-07/GATE-02）
            return runCausalCombo(0, true);
        }

        /**
         * 因果验证组合梯：
         * <ol>
         *   <li>tryBaseline=true 时先不写任何候选直接 die()（基线）：同步硬证据成立 → SYNC_DEAD
         *       并记 INLINE_DIE；die 事件已发但硬证据未出 → 挂窗口等异步确认，失败后从 index 起
         *       继续候选；die 未产生硬证据/事件 → 直接进入候选循环。</li>
         *   <li>候选循环：每次只写一个候选（execComboVerify），同步成功返回 SYNC_DEAD、
         *       事件已发挂窗口返回 PENDING；失败由 execComboVerify 还原候选后继续下一个。</li>
         *   <li>全部失败 → finishWithInlineDie（同栈 die 再确认 + 失败补跑 finalizeFallback）。</li>
         * </ol>
         * 所有 pending 失败后的续跑都通过 {@link #resumeTail} 包裹：除非新挂了 pending 任务
         * （返回 PENDING），否则清除 OPENING；异常同样清 OPENING，防永久 PENDING 死锁。
         */
        private OpenResult runCausalCombo(int startIndex, boolean tryBaseline) {
            if (confirmDeadSafe()) {
                // 进入组合梯/某候选失败后已存在死亡硬证据（延迟生效等）：不再写任何候选或调 die
                plan.resolved = null;
                DebugLog.probe("[GateOracle] 死亡硬证据已成立（无需候选写入），终结开门尝试");
                return OpenResult.SYNC_DEAD;
            }
            if (tryBaseline) {
                OpenResult base = tryBaselineDie(startIndex);
                if (base != null) return base;
            }
            java.util.List<GateAnalyzer.StateCandidate> candidates = plan.execCandidates;
            for (int i = Math.max(0, startIndex); i < candidates.size(); i++) {
                if (confirmDeadSafe()) {
                    plan.resolved = null;
                    DebugLog.probe("[GateOracle] 候选试探前死亡硬证据已成立（延迟生效），不再写入后续候选");
                    return OpenResult.SYNC_DEAD;
                }
                GateAnalyzer.StateCandidate sc = candidates.get(i);
                ComboOutcome co = execComboVerify(sc, i);
                if (co == ComboOutcome.SYNC) {
                    DebugLog.probe("[GateOracle] EXEC_COMBO 因果验证成功（基线 die 失败→仅候选 {} 写后 die 成功；不固化 resolved）", sc);
                    return OpenResult.SYNC_DEAD;
                }
                if (co == ComboOutcome.ASYNC) {
                    return OpenResult.PENDING; // 候选保留至 pending 窗口裁决，由回调续跑/收尾
                }
            }
            DebugLog.probe("[GateOracle] 基线 die 与全部死亡门候选均未启动正规死亡，补纯 die() 终结尝试");
            return finishWithInlineDie();
        }

        /**
         * 不写任何候选的裸 die() 基线。返回 null = 基线失败（调用方继续候选循环）；
         * 返回 SYNC_DEAD = 同步硬证据成功（固化 INLINE_DIE：下一同类直接裸 die 即可）；
         * 返回 PENDING = die 事件已发但硬证据未出，已挂窗口等待（失败后从 nextIndex 续跑候选）。
         */
        private OpenResult tryBaselineDie(int nextIndex) {
            DEATH_SEEN.clear();
            if (isDeadField(target)) {
                // 二次审验 AUDx-01：LivingEntity.die 先 post LivingDeathEvent 再检查 dead 字段，
                // 已 dead=true 的目标再次 die 会重复广播事件（击杀回馈可双结算）；跳过调用。
                DebugLog.probe("[GateOracle] 基线 die() 跳过：dead 字段已为 true（避免重复派发 LivingDeathEvent）");
            } else {
                try {
                    target.die(source);
                } catch (Exception e) {
                    DebugLog.probe("[GateOracle] 基线 die() 异常（按失败继续候选试探）: {}", e.toString());
                }
            }
            boolean diePosted = DEATH_SEEN.contains(target.getUUID());
            if (confirmDeadSafe()) {
                plan.resolved = new ResolvedPlan("INLINE_DIE", null);
                DebugLog.probe("[GateOracle] 基线 die() 同步确认正规死亡（不写任何候选）");
                return OpenResult.SYNC_DEAD;
            }
            if (diePosted) {
                DebugLog.probe("[GateOracle] 基线 die() 已发事件但硬证据未出，挂窗口等异步确认（不写任何候选）");
                scheduleBaselineConfirm(nextIndex);
                return OpenResult.PENDING;
            }
            return null;
        }

        /** 基线裸 die 的异步确认窗口：硬证据成立 → 成功（不写候选、不固化异步结果）；否则续跑候选。 */
        private void scheduleBaselineConfirm(int nextIndex) {
            registerPending(ModConfig.GATE_ORACLE_WAIT_TICKS.get(),
                new PendingVerifyRegistry.PendingTask() {
                    @Override
                    public boolean onVerify(LivingEntity t) {
                        if (confirmDead()) {
                            OPENING.remove(t.getUUID());
                            plan.resolved = null;
                            DebugLog.probe("[GateOracle] 基线 die() 异步确认成功（死亡硬证据成立，未写任何候选）");
                            return true;
                        }
                        return false; // → onFail
                    }

                    @Override
                    public void onDead(LivingEntity t) {
                        boolean hard = false;
                        try {
                            hard = t.isRemoved() || deathTimeOf(t) > 0;
                        } catch (Throwable ex) {
                            DebugLog.probe("[GateOracle] 基线 die 异步 onDead 硬证据读取异常: {}", ex.toString());
                        }
                        if (hard) {
                            OPENING.remove(t.getUUID());
                            plan.resolved = null;
                            DebugLog.probe("[GateOracle] 基线 die() 异步确认成功（onDead 硬证据成立）");
                            return;
                        }
                        onFail(t);
                    }

                    @Override
                    public void onCancel() {
                        OPENING.remove(target.getUUID());
                    }

                    @Override
                    public void onFail(LivingEntity t) {
                        DebugLog.probe("[GateOracle] 基线 die() 异步窗口无硬证据，继续死亡门候选试探");
                        plan.resolved = null;
                        resumeTail(() -> runCausalCombo(nextIndex, false), t);
                    }
                });
        }

        /**
         * pending 失败后续跑梯的统一异常安全包裹：回调返回 OpenResult.PENDING 表示已挂上
         * 新 pending（交由该任务收尾，保留 OPENING）；其余结果或任何 Throwable 都清 OPENING，
         * 防永久 PENDING 死锁（与 DEATH_KEY onFail 的 try/catch(Throwable) 同口径）。
         */
        private void resumeTail(java.util.function.Supplier<OpenResult> body, LivingEntity t) {
            try {
                OpenResult rr = body.get();
                if (rr != OpenResult.PENDING) {
                    OPENING.remove(t.getUUID());
                }
            } catch (Throwable ex) {
                OPENING.remove(t.getUUID());
                DebugLog.probe("[GateOracle] 续跑梯异常（已清 OPENING）: {}", ex.toString());
            }
        }

        /** deathSequence 类候选判定（名字含 deathsequence/deathsequenceActive 词根的 PERMIT）。 */
        private static boolean isDeathSequenceGate(GateAnalyzer.StateCandidate sc) {
            String n = sc.name.toLowerCase();
            return n.contains("deathsequence") || n.contains("death_sequence");
        }

        // ==================== v1.4.9 第三部分：死亡判据钥匙 ====================

        /**
         * 钥匙层主入口：静态反推死亡判据的编解码函数并直接写钥匙（NO_GATE 直通原梯）。
         * <p>
         * 钥匙只翻判据<b>不执行击杀</b>（四轮评审 pending 窗口语义）：翻死后挂窗口等
         * Boss 自身逻辑接管——判据型 Boss 的 tick/aiStep 轮询 isDeadOrDying 启动自己的
         * 死亡序列（比代写死态更"原生"）；confirmDead 硬证据（isRemoved/deathTime）验证
         * 不变，窗口末无证据<b>回滚钥匙</b>退原梯——顺带消灭"钥匙成功后续全败、字段残留
         * 死亡态"的残留问题。
         * <p>
         * 不与 EXEC_COMBO 顺流（四轮评审）：die 覆写若带 {@code if (isDeadOrDying()) return}
         * 防重入守卫，翻死后同栈 die 会早退（比不翻更糟）；超时回滚后原梯的 die 调用此刻
         * 判据已还原，行为与现状一致。
         *
         * @return true = UNLOCKED_PENDING（已挂窗口）；false = SKIPPED/FAILED（零退化走原梯）
         */
        private boolean unlockDeathGate() {
            GateAnalyzer.DeathKeyRecord key = GateAnalyzer.analyzeDeathGate(target.getClass());
            return key != null && unlockDeathGateWith(key);
        }

        /** 钥匙执行（resolved 回放共用）：写钥匙 + 读回验证 + pending 窗口。 */
        private boolean unlockDeathGateWith(GateAnalyzer.DeathKeyRecord key) {
            Object snapshot = null;
            // v1.4.9.5 审查修：snapshot==null 是引用型 codec 字段的合法初值——以
            // snapshot!=null 判定是否回滚会漏"已读到初值 null"的场景，encoder/decoder
            // 抛异常时字段残留 encoded 死亡态（正是下方注释点名的"比不翻更糟"）
            boolean snapshotRead = false;
            try {
                snapshot = key.field.get(target);
                snapshotRead = true;
                Object encoded = key.encoder.invoke(null, key.deathValue);
                key.field.set(target, encoded);
                // 读回验证是硬门槛：decoder 读回不等于 deathValue 即回滚——防 encoder/decoder
                // 配对误判写坏字段。写后任何异常同样回滚（复查修 P2-3：decoder.invoke 对
                // 误配 encoder 产出抛异常时字段已翻死且无人还原——残留死亡态会让 run()
                // 原梯的 die 守卫早退，比不翻更糟）
                if (!(key.decoder.invoke(null, key.field.get(target)) instanceof Boolean b) || b != key.deathValue) {
                    key.field.set(target, snapshot);
                    DebugLog.probe("[GateOracle] 死亡钥匙读回验证失败（codec 配对误判？），已回滚，退原梯: {}", key);
                    return false;
                }
                DebugLog.probe("[GateOracle] 死亡钥匙翻死判据 {} → 挂窗口等 Boss 自身死亡序列接管", key);
                scheduleDeathKeyPending(key, snapshot);
                return true;
            } catch (Exception e) {
                // 异常路径回滚（快照在手）：读到快照即还原（null 初值照 set(null)），
                // 写未发生时还原也无害（写回原值）
                if (snapshotRead) {
                    try {
                        key.field.set(target, snapshot);
                    } catch (Exception ignored) {
                    }
                }
                DebugLog.probe("[GateOracle] 死亡钥匙执行异常（已回滚，零退化退原梯）: {}", e.toString());
                return false;
            }
        }

        /**
         * 钥匙 pending 窗口（挂接照抄 deathSequence 既有挂法——增量评审）：TaskKind.GATE
         * 归属（防 MultiStoreWriter 复验级联 cancelAll 误删）+ OPENING 清理齐备
         * （onVerify/onDead/onCancel 直清 + onDead 无硬证据与 onFail 经 {@code runLadderTail} 间接清
         * [仅在返回非 PENDING 时清；返回 PENDING 的两种来源都必然新挂一个自清 pending] +
         * onLivingDeath 硬证据兜底）。
         */
        private void scheduleDeathKeyPending(GateAnalyzer.DeathKeyRecord key, Object snapshot) {
            registerPending(ModConfig.GATE_ORACLE_WAIT_TICKS.get(),
                new PendingVerifyRegistry.PendingTask() {
                    @Override
                    public boolean onVerify(LivingEntity t) {
                        if (confirmDead()) {
                            OPENING.remove(t.getUUID());
                            plan.resolved = new ResolvedPlan("DEATH_KEY", key);
                            DebugLog.probe("[GateOracle] 死亡钥匙成功：判据翻死后 Boss 自身死亡序列完成（{} → 正规链自清）", key);
                            return true;
                        }
                        return false; // → onFail
                    }

                    @Override
                    public void onDead(LivingEntity t) {
                        // 审查修 P1-2：onDead 必须同样走硬证据——PendingVerifyRegistry 裁决
                        // 到点先查 isRemoved()||!isAlive()，成立即 onDead 短路（onVerify/
                        // onFail 不执行）；钥匙型 Boss 判据翻死后 isAlive 必然 false
                        //（1.20.1 isAlive 委托 isDeadOrDying 或 Boss 覆写同源）→ 单凭
                        // !isAlive() 会"假成功"+resolved 永久缓存 → 目标未死但等待已终、
                        // 再战走 resolved 假循环=不可击杀（设计"confirmDead 硬证据验证
                        // 不变"被破坏）。硬证据不满足时视同 onFail（回滚钥匙+落完整原梯）。
                        // onDead 的死亡事实（isRemoved/deathTime>0）在窗口内出现——成功收尾
                        if (hardDeadEvidence(t)) {
                            OPENING.remove(t.getUUID());
                            plan.resolved = new ResolvedPlan("DEATH_KEY", key);
                        } else {
                            DebugLog.probe("[GateOracle] 死亡钥匙 onDead 无硬证据（判据名义翻死但死亡流程未启动），回滚判据落原梯: {}", key);
                            try {
                                key.field.set(t, snapshot);
                            } catch (Exception ignored) {
                            }
                            plan.resolved = null;
                            try {
                                OpenResult rr = runLadderTail();
                                // 审查修 P2-3：runLadderTail 同步成功（KILL_TOOL/EXEC_COMBO
                                // SYNC_DEAD）时清 OPENING——despawn 型成功不发 LivingDeathEvent，
                                // onLivingDeath 兜底覆盖不到，残留会导致复活/再战 tryOpen 恒
                                // PENDING（影杀善后死锁）
                                if (rr != OpenResult.PENDING) {
                                    OPENING.remove(t.getUUID());
                                }
                            } catch (Throwable ex) {
                                // 审查修 v1.4.9.10：异步回调内跑梯子异常必须清 OPENING，
                                // 否则该 UUID 永久 PENDING、影杀不再善后
                                OPENING.remove(t.getUUID());
                                DebugLog.probe("[GateOracle] 死亡钥匙回滚梯异常: {}", ex.toString());
                            }
                        }
                    }

                    @Override
                    public void onCancel() {
                        // 弱引用死亡收尾（防御性：目标 GC/卸载——判据字段随对象不可达，回滚无意义）
                        OPENING.remove(target.getUUID());
                    }

                    @Override
                    public void onFail(LivingEntity t) {
                        DebugLog.probe("[GateOracle] 死亡钥匙超时（窗口内无死亡硬证据），回滚判据落完整原梯: {}", key);
                        try {
                            key.field.set(t, snapshot);
                        } catch (Exception ignored) {
                        }
                        plan.resolved = null;
                        // 复查修 P2-1：落完整原梯（含 KILL_TOOL）而非只走梯尾——七轮评审
                        // 定序承诺"钥匙超时回滚后自然落入完整原梯"；此刻判据已还原，
                        // KILL_TOOL/deathSequence/EXEC_COMBO 各级行为与现状一致。
                        // runLadderTail 同步成功时清 OPENING（KILL_TOOL SYNC_DEAD 成功
                        // 路径不发 LivingDeathEvent，onLivingDeath 兜底覆盖不到——残留
                        // 会导致复活/再战 tryOpen 恒 PENDING）
                        try {
                            OpenResult rr = runLadderTail();
                            if (rr != OpenResult.PENDING) {
                                OPENING.remove(t.getUUID());
                            }
                        } catch (Throwable ex) {
                            // 审查修 v1.4.9.10：onFail 内梯子异常必须清 OPENING（同 onDead）
                            OPENING.remove(t.getUUID());
                            DebugLog.probe("[GateOracle] onFail 梯子异常: {}", ex.toString());
                        }
                    }
                });
        }

        /**
         * 死亡序列触发模式（十六轮）：写候选为 true（激活对面自己的死亡序列）+ 挂 pending
         * 等待演出启动（deathTime&gt;0 / removed）——**不调 die**（die 覆写对已激活序列可能
         * 忽略重复调用）。成功 = 对面完整演出死亡（管理系统注销遭遇，Integrity 不恢复）
         * 且存在死亡硬证据（isRemoved || deathTime&gt;0）；窗口末未启动/仅名义 !isAlive
         * 而无硬证据 → 还原候选、置 skipDeathSequence、异常安全地落 runLadderTail。
         * <p>
         * 审查修 F-06/GATE-01：PendingVerifyRegistry 到点先判 isRemoved()||!isAlive() 走
         * onDead——对本模式写 TRUE 即翻死 isAlive 的目标，到期必走 onDead。原 onDead 只清
         * OPENING：不还原、不落梯、不兜底，Boss 自身 tick 未启动演出时目标永远停在
         * deathTime==0/未移除/名义已死，影杀入口 !isAlive() 早退后再也不可达。现 onDead
         * 与 onVerify 同口径只认硬证据，无证据转 onFail 语义。
         */
        private boolean triggerDeathSequence(GateAnalyzer.StateCandidate sc) {
            // 审查修 P2（复查补，写后必还原）：orig 提到 try 外，使 catch 路径也能还原——
            // 异常可能发生在 writeCandidateValue(sc, TRUE) 之后（如 registerPending 抛），
            // 原先直接 false 返回会让候选永久停在"序列已激活"且无 pending 事后还原
            Object restoreTo = null; // 仅供 catch 还原；orig 保持 effectively final 供匿名任务捕获
            try {
                Object orig = snapshotCandidate(sc);
                if (!(orig instanceof Boolean b) || b) return false; // 非 false 布尔（已激活/非布尔）→ 不适用
                restoreTo = orig;
                writeCandidateValue(sc, Boolean.TRUE);
                if (!java.util.Objects.equals(snapshotCandidate(sc), Boolean.TRUE)) {
                    // 写未生效（介质不可写/被拒）→ 还原并跳过，不白等窗口
                    writeCandidateValue(sc, orig);
                    DebugLog.probe("[GateOracle] 死亡序列触发写未生效，跳过候选: {}", sc);
                    return false;
                }
                DebugLog.probe("[GateOracle] 死亡序列触发模式：激活 {} → 等待对面演出启动", sc);
                registerPending(ModConfig.GATE_ORACLE_WAIT_TICKS.get(),
                    new PendingVerifyRegistry.PendingTask() {
                        @Override
                        public boolean onVerify(LivingEntity t) {
                            if (confirmDead()) {
                                OPENING.remove(t.getUUID());  // 审查修 P1#1：异步成功终结开门尝试
                                plan.resolved = null; // 审查修 F-07：触发成功不再固化候选
                                DebugLog.probe("[GateOracle] 死亡序列演出已启动并完成（候选={} → 正规链自清；不固化 resolved）", sc);
                                return true;
                            }
                            return false;
                        }

                        @Override
                        public void onDead(LivingEntity t) {
                            // 审查修 F-06/GATE-01：写 TRUE 本身可能让覆写 isAlive() 翻假，
                            // 到期路由到 onDead 并非死亡证据。只认容器/流程硬证据；无证据按
                            // onFail 语义还原候选+skipDeathSequence+落 runLadderTail（异常安全）。
                            boolean hard = false;
                            try {
                                hard = t.isRemoved() || deathTimeOf(t) > 0;
                            } catch (Throwable ex) {
                                DebugLog.probe("[GateOracle] 死亡序列触发 onDead 硬证据读取异常: {}", ex.toString());
                            }
                            if (hard) {
                                OPENING.remove(t.getUUID());
                                plan.resolved = null; // 不固化；成功保留已写 TRUE（演出已实际完成）
                                DebugLog.probe("[GateOracle] 死亡序列演出已启动并完成（候选={} 硬证据成立 → 正规链自清）", sc);
                                return;
                            }
                            DebugLog.probe("[GateOracle] 死亡序列触发 onDead 无硬证据（仅名义翻死，未移除且 deathTime=0），按 onFail 语义还原候选退常规梯: {}", sc);
                            onFail(t);
                        }

                        @Override
                        public void onCancel() {
                            // 弱引用死亡收尾（防御性：匿名任务捕获 GateAttempt.this 强引用
                            // target，弱引用在 entry 存续期间实际不会为 null，本分支当前
                            // 不可达——OPENING 残留的真实兜底是 onLivingDeath + onDead/onFail
                            // 裁决路径。保留以防任务结构将来改为不捕获外部 this）
                            OPENING.remove(target.getUUID());
                        }

                        @Override
                        public void onFail(LivingEntity t) {
                            DebugLog.probe("[GateOracle] 死亡序列触发失败（窗口内未启动演出），还原候选退常规梯", sc);
                            try {
                                writeCandidateValue(sc, orig);
                                plan.resolved = null;
                                // 置 skip 位后复入剩余梯，避免同候选再触发再失败的往返
                                skipDeathSequence = true;
                                // 审查修 F-25/GATE-05：与 DEATH_KEY 两处同口径——runLadderTail
                                // 异常（覆写 isAlive/isRemoved 抛异常、反射 Error 等）必须清 OPENING，
                                // 否则该 UUID 永久 PENDING、影杀不再善后；返回非 PENDING 也清。
                                resumeTail(GateAttempt.this::runLadderTail, t);
                            } catch (Throwable ex) {
                                OPENING.remove(t.getUUID());
                                DebugLog.probe("[GateOracle] 死亡序列触发回滚异常（已清 OPENING）: {}", ex.toString());
                            }
                        }
                    });
                return true; // 触发已提交，等待裁决
            } catch (Exception e) {
                if (restoreTo != null) {
                    try {
                        writeCandidateValue(sc, restoreTo);
                    } catch (Exception ignored) {
                    }
                }
                return false;
            }
        }

        /**
         * EXEC_COMBO 单候选因果试探（审查修 F-07/GATE-02）：快照候选现值 → 写死态 →
         * <b>读回确认写入生效且值确有变化</b> → 同栈 die() → confirmDead。
         * <p>
         * 调用前提：调用方 {@link #runCausalCombo} 已先做过不写候选的裸 die() 基线且失败——
         * 因此本候选是“唯一被写入的死亡门字段 + 写入确认生效 + die 出现硬证据”的因果链，
         * 而不是旧实现“任意候选写后 die 只要成功就保留并固化”。一次调用只写这一个候选，
         * 失败/未生效/值无变化一律还原；成功不写 {@code plan.resolved}（不固化）。
         * <p>
         * 保留十五轮异步语义：die() 已发 LivingDeathEvent 但硬证据（removed/deathTime）未出时
         * 不立即还原（半开门会被对面遭遇系统当成中断恢复），挂 pending 窗口等硬证据；
         * 窗口末成功则保留该候选（已死亡，不缓存），失败则还原并继续下一个候选。
         */
        private ComboOutcome execComboVerify(GateAnalyzer.StateCandidate sc, int index) {
            // 审查修 P2（复查补，写后必还原）：orig 提到 try 外，使 catch 路径也能还原——
            // 异常可能发生在 writeCandidateValue(sc, deadVal) 之后、还原之前（如目标覆写
            // isAlive/isRemoved 在 confirmDead 内抛异常），原先直接 FAIL 返回会把候选死态
            // 永久留在目标上（无 pending 事后收尾）。
            Object orig = null;
            try {
                Object deadVal = deadValueOf(sc);
                if (deadVal == null) return ComboOutcome.FAIL;
                orig = snapshotCandidate(sc);
                if (orig == null) return ComboOutcome.FAIL; // 介质不可读——该候选不可行
                if (java.util.Objects.equals(orig, deadVal)) {
                    DebugLog.probe("[GateOracle] EXEC_COMBO 候选死态值与原值相同，无因果意义，跳过: {}", sc);
                    return ComboOutcome.FAIL;
                }
                writeCandidateValue(sc, deadVal);
                if (!java.util.Objects.equals(snapshotCandidate(sc), deadVal)) {
                    // 写未生效（如 I/J 字段 setFloat 收窄被吞）：不调 die（避免无谓副作用），还原并弃用
                    writeCandidateValue(sc, orig);
                    DebugLog.probe("[GateOracle] EXEC_COMBO 候选写入未生效（介质拒写/类型失配），已还原并跳过: {}", sc);
                    return ComboOutcome.FAIL;
                }
                DEATH_SEEN.clear();
                if (isDeadField(target)) {
                    DebugLog.probe("[GateOracle] EXEC_COMBO 候选 {} 的 die() 跳过：dead 字段已为 true", sc);
                } else {
                    try {
                        target.die(source);
                    } catch (Exception e) {
                        DebugLog.probe("[GateOracle] EXEC_COMBO 候选 die() 异常（按后续硬证据判定）: {}", e.toString());
                    }
                }
                boolean diePosted = DEATH_SEEN.contains(target.getUUID());
                if (confirmDead()) {
                    return ComboOutcome.SYNC;
                }
                if (diePosted) {
                    // die 事件已发但死亡流程异步启动中——挂窗口等硬证据（十五轮：异步确认）
                    scheduleComboConfirm(sc, orig, index);
                    return ComboOutcome.ASYNC; // 视为开门中——由 pending 裁决终态
                }
                writeCandidateValue(sc, orig);
                return ComboOutcome.FAIL;
            } catch (Exception e) {
                if (orig != null) {
                    try {
                        writeCandidateValue(sc, orig);
                    } catch (Exception restoreEx) {
                        DebugLog.probe("[GateOracle] EXEC_COMBO 失败候选还原异常 {}: {}", sc, restoreEx.toString());
                    }
                }
                return ComboOutcome.FAIL;
            }
        }

        /** EXEC_COMBO 验证结果：SYNC=同栈硬证据确认死亡；ASYNC=die 事件已发挂窗口等裁决；FAIL=还原候选。 */
        private enum ComboOutcome { SYNC, ASYNC, FAIL }

        /**
         * EXEC_COMBO 异步确认（十五轮 + F-07）：窗口末硬证据成立 → 保留该候选并成功自清
         * （不写 plan.resolved）；无硬证据/超时 → 还原该候选并从下一个死亡门候选续跑
         * （异常安全，最终仍失败才走 finishWithInlineDie/finalizeFallback）。
         */
        private void scheduleComboConfirm(GateAnalyzer.StateCandidate sc, Object orig, int index) {
            DebugLog.probe("[GateOracle] die 已发事件但死亡流程异步启动中，挂窗口等待硬证据（候选={}）", sc);
            registerPending(ModConfig.GATE_ORACLE_WAIT_TICKS.get(),
                new PendingVerifyRegistry.PendingTask() {
                    @Override
                    public boolean onVerify(LivingEntity t) {
                        if (confirmDead()) {
                            OPENING.remove(t.getUUID());  // 审查修 P1#1：异步成功终结开门尝试
                            plan.resolved = null; // 审查修 F-07：EXEC_COMBO 候选成功不固化
                            DebugLog.probe("[GateOracle] EXEC_COMBO 异步因果确认成功（基线失败→仅候选 {} 生效；保留该候选，不固化 resolved）", sc);
                            return true;
                        }
                        return false; // → onFail
                    }

                    @Override
                    public void onDead(LivingEntity t) {
                        // 审查修 P1（与 DEATH_KEY 的 onDead 对齐）：PendingVerifyRegistry 到点
                        // 先判 isRemoved()||!isAlive()，成立即 onDead 短路（onVerify/onFail 都
                        // 不执行）。而 EXEC_COMBO 刚写下去的就是"死态值"——对 isAlive 覆写型
                        // 目标（本层的主目标类），写入本身就让 isAlive() 返回 false → 单凭
                        // !isAlive() 是假成功：候选死态永久残留（无还原）、plan.resolved 不写、
                        // finalizeFallback 一次不跑 → 实体 isAlive=false 却不移除、影杀入口
                        // isAlive 早退 → 该 Boss 不可击杀（与"开门优先、抹除兜底、零退化"相反）。
                        // 硬证据成立 = 真死亡（保留死态不还原）；否则按 onFail 语义收尾
                        boolean hard = false;
                        try {
                            hard = t.isRemoved() || deathTimeOf(t) > 0;
                        } catch (Throwable ex) {
                            DebugLog.probe("[GateOracle] EXEC_COMBO onDead 硬证据读取异常: {}", ex.toString());
                        }
                        if (hard) {
                            OPENING.remove(t.getUUID());
                            plan.resolved = null; // 不固化
                            DebugLog.probe("[GateOracle] EXEC_COMBO 异步因果确认成功（onDead 硬证据成立；候选={}，不固化 resolved）", sc);
                            return;
                        }
                        DebugLog.probe("[GateOracle] EXEC_COMBO onDead 无硬证据（判据名义翻死但死亡流程未启动），"
                            + "还原候选并继续后续候选/兜底");
                        onFail(t);
                    }

                    @Override
                    public void onCancel() {
                        // 弱引用死亡收尾（防御性：匿名任务捕获外部 this 强引用 target，
                        // 当前不可达——见 triggerDeathSequence 同款注释）
                        OPENING.remove(target.getUUID());
                    }

                    @Override
                    public void onFail(LivingEntity t) {
                        DebugLog.probe("[GateOracle] EXEC_COMBO 异步确认失败（死亡流程未启动），还原候选并继续后续梯: {}", sc);
                        try {
                            writeCandidateValue(sc, orig);
                            plan.resolved = null;
                            resumeTail(() -> runCausalCombo(index + 1, false), t);
                        } catch (Throwable ex) {
                            OPENING.remove(t.getUUID());
                            DebugLog.probe("[GateOracle] EXEC_COMBO 异步失败回滚异常（已清 OPENING）: {}", ex.toString());
                        }
                    }
                });
        }

        /** 候选现值快照（槽/字段介质；读失败返回 null）。 */
        private Object snapshotCandidate(GateAnalyzer.StateCandidate sc) {
            try {
                switch (sc.kind) {
                    case PERMIT_FIELD, PROGRESS_FIELD, DERIVED_BLOOD_FIELD -> {
                        java.lang.reflect.Field f = resolveInstanceField(sc);
                        return f == null ? null : f.get(target);
                    }
                    case PERMIT_DATA_ITEM, PROGRESS_DATA_ITEM -> {
                        DataItemMedium medium = resolveDataItem(sc);
                        return medium == null ? null : HealthUtil.readDataItemValue(medium.item());
                    }
                    default -> {
                        return null;
                    }
                }
            } catch (Exception e) {
                return null;
            }
        }

        /** 按指定值写候选（字段/槽介质分派；介质不可用静默失败）。 */
        private void writeCandidateValue(GateAnalyzer.StateCandidate sc, Object value) {
            // 审查修 P1：哨兵绝不落盘（见 deadValueOf 同款注释——写进 DataItem 槽会造成
            // 类型污染与主线程 CCE）。防御纵向：调用方即便漏判也在此拦一道
            if (value == NOT_A_CANDIDATE) return;
            try {
                switch (sc.kind) {
                    case PERMIT_FIELD, PROGRESS_FIELD, DERIVED_BLOOD_FIELD -> {
                        java.lang.reflect.Field f = resolveInstanceField(sc);
                        if (f == null) return;
                        if (value instanceof Boolean b) {
                            f.setBoolean(target, b);
                        } else if (value instanceof Float fl) {
                            f.setFloat(target, fl);
                        } else if (value instanceof Integer in) {
                            // v1.4.9.5 审查修按字段实际类型分派 long/double/int。现状说明
                            //（复查 2026-09 修正口径）：classifyFieldRead 把 I/D/J desc 归
                            // PROGRESS_FIELD，三者在取值/写回两侧的失败点并不相同——
                            //  · D（double）：deadValueOf 的 Field.getFloat 抛 IAE → 候选 FAIL；
                            //  · I/J（int/long）：getFloat 按 JDK 宽化语义**成功**，于是会走完
                            //    "写 + die + 可能挂窗口"，却在 writeCandidateValue 的 setFloat
                            //    （收窄恒抛）处被 catch 吞掉 ⇒ 写入静默失效、白耗一个窗口。
                            // 即：本分派（按字段类型 setInt/setLong/setDouble）当前实际不可达，
                            // 要真正启用 I/D/J 候选需同时改 deadValueOf 的读取侧分派
                            // （见 GateAnalyzer.classifyFieldRead 的 javadoc 同款说明）
                            if (f.getType() == long.class) {
                                f.setLong(target, in);
                            } else if (f.getType() == double.class) {
                                f.setDouble(target, in);
                            } else {
                                f.setInt(target, in);
                            }
                        }
                    }
                    case PERMIT_DATA_ITEM, PROGRESS_DATA_ITEM -> {
                        DataItemMedium medium = resolveDataItem(sc);
                        if (medium != null) {
                            HealthUtil.writeDataItemValue(medium.item(), value);
                        }
                    }
                    default -> {
                    }
                }
            } catch (Exception ignored) {
            }
        }

        /**
         * resolved 快路径执行（仅已证明的 KILL_TOOL / DEATH_KEY / INLINE_DIE；验证照常，
         * 失败返回 null 由调用方作废重走梯）。EXEC_COMBO 候选与 deathSequence 触发成功
         * 不再写入 plan.resolved（审查修 F-07），旧 POLL_SILENT/LOUD_SET 轮询梯已删除。
         */
        private OpenResult applyResolved(ResolvedPlan rp) {
            return switch (rp.mode()) {
                case "KILL_TOOL" -> {
                    GateAnalyzer.KillToolCandidate kt = (GateAnalyzer.KillToolCandidate) rp.handle();
                    if (kt.removalLike) yield null; // 降级候选永不调用（F-23/GATE-03）
                    if (!killToolsTried.add(killToolKey(kt))) {
                        DebugLog.probe("[GateOracle] KILL_TOOL resolved 回放跳过（本次开门已调用过）{}", kt);
                        yield null;
                    }
                    UUID uuid = target.getUUID();
                    DEATH_SEEN.clear();
                    yield invokeKillTool(kt) && killToolConfirmed(uuid) ? OpenResult.SYNC_DEAD : null;
                }
                case "INLINE_DIE" -> {
                    if (isDeadField(target)) {
                        DebugLog.probe("[GateOracle] INLINE_DIE resolved 回放跳过：dead 字段已为 true（作废 resolved 走梯）");
                        yield null;
                    }
                    try {
                        target.die(source);
                    } catch (Exception e) {
                        yield null;
                    }
                    yield confirmDeadSafe() ? OpenResult.SYNC_DEAD : null;
                }
                // v1.4.9 第三部分：死亡钥匙回放（首杀裁决产物直用，验证照常）
                case "DEATH_KEY" -> {
                    GateAnalyzer.DeathKeyRecord key = (GateAnalyzer.DeathKeyRecord) rp.handle();
                    yield unlockDeathGateWith(key) ? OpenResult.PENDING : null;
                }
                default -> null;
            };
        }

        /**
         * 同栈 die() 终结尝试（升级梯末端 / 基线+候选全败）：同步硬证据成立记 INLINE_DIE，
         * 失败补跑 finalizeFallback。
         * <p>
         * 与 ExecutionFinalizer（fix-c 后契约）对齐：本方法 confirmDead 仍只认容器/流程硬证据
         * （isRemoved || deathTime&gt;0）。若 die 已置 dead=true 但目标存活/未移除导致此处确认失败，
         * finalizeFallback 仍会被调用并返回 FAILED——ExecutionFinalizer 对 dead=true 但存活/
         * 未移除的目标仍执行移除链，不会出现旧版"dead 早退整段跳过 → FAILED 却无人移除"的空跑；
         * 调用方（ShadowKillHelper/HealingBlockEffect）对 FAILED 直接返回、不双跑。
         */
        private OpenResult finishWithInlineDie() {
            OPENING.remove(target.getUUID());
            // die 与 confirmDead 分开 try：die 已执行而验证异常时不能当作"未死"跳过善后
            boolean died = false;
            if (isDeadField(target)) {
                DebugLog.probe("[GateOracle] 同栈 die 兜底跳过：dead 字段已为 true（避免重复派发 LivingDeathEvent）");
                died = true;
            } else {
                try {
                    target.die(source);
                    died = true;
                } catch (Exception e) {
                    DebugLog.probe("[GateOracle] die() 异常: {}", e.toString());
                }
            }
            boolean dead = false;
            if (died) {
                dead = confirmDeadSafe();
            }
            if (dead) {
                plan.resolved = new ResolvedPlan("INLINE_DIE", null);
                DebugLog.probe("[GateOracle] 同栈 die() 开门成功（正规链自清）");
                return OpenResult.SYNC_DEAD;
            }
            plan.resolved = null;
            DebugLog.probe("[GateOracle] 升级梯全败，退影杀善后段 target={}", target);
            try {
                finalizeFallback.run();
            } catch (Exception ex) {
                DebugLog.probe("[GateOracle] finalizeFallback 异常: {}", ex.toString());
            }
            return OpenResult.FAILED;
        }

        // ==================== KILL_TOOL（签名闸 + 常量回放 + 双条件验证） ====================

        /** KILL_TOOL 同一工具的去重键（类名+方法名+描述符；同名重载视为不同工具）。 */
        private static String killToolKey(GateAnalyzer.KillToolCandidate kt) {
            return kt.owner + "#" + kt.name + kt.desc;
        }

        /**
         * KILL_TOOL 调用（§3 v3 签名闸硬性）：
         * 唯一实体作用域参数（Entity/LivingEntity——多实体参位歧义弃用、零实体参无界排除）；
         * UUID 参传 target.uuid；其余参数从调用点常量回放按类型取，取不到弃用（保守）。
         */
        private boolean invokeKillTool(GateAnalyzer.KillToolCandidate kt) {
            try {
                Class<?> owner = Class.forName(kt.owner.replace('/', '.'), false,
                    target.getClass().getClassLoader());
                Class<?>[] params = descToParams(kt.desc);
                Method m = owner.getDeclaredMethod(kt.name, params);
                m.setAccessible(true);
                if (!Modifier.isStatic(m.getModifiers())) return false;
                Object[] args = buildKillToolArgs(params, kt.constArgs);
                if (args == null) {
                    DebugLog.probe("[GateOracle] KILL_TOOL 签名闸排除 {}（参数位不可推导）", kt);
                    return false;
                }
                m.invoke(null, args);
                return true;
            } catch (Exception e) {
                DebugLog.probe("[GateOracle] KILL_TOOL 调用失败 {}: {}", kt, e.toString());
                return false;
            }
        }

        /**
         * 签名闸实参组装（审查修 F-24/GATE-04）：consts 与参数位一一对齐（长度必须等于参数个数）。
         * Entity 参恰一个传 target；UUID 参传 target.uuid；其余参数位只取<b>该位置</b>的常量
         * 并做严格类型转换——任何一位为 null（未恢复/不等式/分支汇合）或类型不符即整体返回 null
         * （弃用候选），不再按类型在共享列表里线性找第一个匹配（防多位同型参数共用首值/混入前置常量）。
         */
        private Object[] buildKillToolArgs(Class<?>[] params, java.util.List<Object> consts) {
            if (consts == null || consts.size() != params.length) return null;
            Object[] args = new Object[params.length];
            int entitySlots = 0;
            for (int i = 0; i < params.length; i++) {
                Class<?> p = params[i];
                if (Entity.class.isAssignableFrom(p)) {
                    args[i] = target;
                    entitySlots++;
                } else if (p == UUID.class) {
                    args[i] = target.getUUID();
                } else {
                    Object c = convertConst(consts.get(i), p);
                    if (c == null) return null;
                    args[i] = c;
                }
            }
            return entitySlots == 1 ? args : null;
        }

        /** 单个参数位的常量严格转换（JVM 栈型必须与参数类型相容；Integer 布尔转换保留——
         *  boolean 字面量在字节码里编译为 ICONST，JVM 不允许 Boolean 走 LDC）。 */
        private static Object convertConst(Object c, Class<?> type) {
            if (c == null) return null;
            if (type == boolean.class) {
                if (c instanceof Integer bi) return bi != 0;
                if (c instanceof Boolean b) return b;
                return null;
            }
            if (type == int.class) return c instanceof Integer ? c : null;
            if (type == long.class) return c instanceof Long ? c : null;
            if (type == float.class) return c instanceof Float ? c : null;
            if (type == double.class) {
                if (c instanceof Double) return c;
                return c instanceof Float fl ? fl.doubleValue() : null;
            }
            if (type == String.class) return c instanceof String ? c : null;
            if (type == Object.class) return c;
            return null;
        }

        /** 方法 desc → 参数类型数组（基本类型 + L...; 类引用；数组/不支持形态抛异常由调用方兜）。 */
        private static Class<?>[] descToParams(String desc) throws ClassNotFoundException {
            java.util.List<Class<?>> out = new java.util.ArrayList<>();
            int i = 1; // 跳过 '('
            while (desc.charAt(i) != ')') {
                char c = desc.charAt(i);
                switch (c) {
                    case 'Z' -> { out.add(boolean.class); i++; }
                    case 'I' -> { out.add(int.class); i++; }
                    case 'J' -> { out.add(long.class); i++; }
                    case 'F' -> { out.add(float.class); i++; }
                    case 'D' -> { out.add(double.class); i++; }
                    case 'L' -> {
                        int semi = desc.indexOf(';', i);
                        String cn = desc.substring(i + 1, semi).replace('/', '.');
                        out.add(primitiveAwareClass(cn));
                        i = semi + 1;
                    }
                    default -> throw new ClassNotFoundException("不支持的参数形态: " + desc);
                }
            }
            return out.toArray(new Class<?>[0]);
        }

        private static Class<?> primitiveAwareClass(String name) throws ClassNotFoundException {
            return Class.forName(name, false, GateOracle.class.getClassLoader());
        }

        // ==================== 死态值推导 ====================

        /** 不可用哨兵（DataItem 运行时定型/写值防线共用；绝不可写入目标槽）。 */
        private static final Object NOT_A_CANDIDATE = new Object();

        /**
         * 死态写入值推导（resolved 快路径 / DATA_ITEM 运行时定型共用）。
         * PERMIT：当前布尔取反；PROGRESS：阈值另一侧最小过阈（compareConst±ε，无阈值时 0）；
         * 派生血：0。
         */
        private Object deadValueOf(GateAnalyzer.StateCandidate sc) {
            try {
                switch (sc.kind) {
                    case PERMIT_FIELD -> {
                        Field f = resolveInstanceField(sc);
                        return f != null && f.get(target) instanceof Boolean b ? !b : null;
                    }
                    case PERMIT_DATA_ITEM, PROGRESS_DATA_ITEM -> {
                        DataItemMedium medium = resolveDataItem(sc);
                        if (medium == null) return null;
                        // 审查修 P1：NOT_A_CANDIDATE 是"介质不可用"哨兵（语义上等价于
                        // "该候选不可用"，即 null），而本方法原样返回 →
                        // execComboVerify 只判 `deadVal == null` → 哨兵被当"死态值"经
                        // writeCandidateValue → HealthUtil.writeDataItemValue 裸反射
                        // DATA_ITEM_VALUE_FIELD.set 写进任意槽（Object 擦除、无类型校验）。
                        // AS 编解码器的 Byte/String/ItemStack/Optional 槽会被塞入匿名 Object：
                        // 该槽的 get()/packDirty 的 copy() 桥方法强转即 ClassCastException，
                        // 且发生在 ChunkMap 主线程无兜底 → 服务端 tick 崩溃。
                        // 语义与探针路径对齐：不可用 → null（→ 调用方判 FAIL）
                        Object deadVal = dataItemDeadValue(HealthUtil.readDataItemValue(medium.item()), sc);
                        return deadVal == NOT_A_CANDIDATE ? null : deadVal;
                    }
                    case PROGRESS_FIELD -> {
                        Field f = resolveInstanceField(sc);
                        return f != null ? progressDeadValue(f.getFloat(target), sc) : null;
                    }
                    case DERIVED_BLOOD_FIELD -> {
                        return 0.0F;
                    }
                    default -> {
                        return null;
                    }
                }
            } catch (Exception e) {
                return null;
            }
        }

        /** DataItem 槽死态值：Boolean→取反；数值 →progressDeadValue 并**按原值类型回写**；其他形态 NOT_A_CANDIDATE（运行时定型）。 */
        private Object dataItemDeadValue(Object orig, GateAnalyzer.StateCandidate sc) {
            if (orig instanceof Boolean b) return !b;
            Float base = HealthUtil.readDataItemFloatLike(orig);
            if (base != null) {
                Float d = progressDeadValue(base, sc);
                if (d == null) return null;
                // 审查修 P1（类型忠实回写）：DataItem.value 是 Object 擦除槽，
                // HealthUtil.writeDataItemValue 是裸字段 set（无任何类型校验）——回写值必须与
                // 原值同型。原实现只对 Integer 转换、其余一律返回 Float，于是 **Double/Long 槽
                // 会被塞入 Float**：该槽的 get() 或 packDirty 的 serializer.copy() 桥方法强转即
                // ClassCastException（发生在 ChunkMap 主线程、无兜底）——与非数值哨兵污染是同一
                // 崩服类别，只是换了介质。Float/Double/Integer/Long 四种装箱值全按原类型回写
                if (orig instanceof Integer) return (int) (float) d;
                if (orig instanceof Double) return (double) (float) d;
                if (orig instanceof Long) return (long) (float) d;
                return d;
            }
            return NOT_A_CANDIDATE;
        }

        /** 进度死态值：阈值另一侧最小过阈写入（别写巨值——§8 纪律）；无阈值时 0（&lt;0 判死是常见方向）。 */
        private static Float progressDeadValue(float cur, GateAnalyzer.StateCandidate sc) {
            if (sc.compareConst != null) {
                float eps = Math.max(1.0F, Math.abs(sc.compareConst) * 0.01F);
                return cur < sc.compareConst ? sc.compareConst + eps : sc.compareConst - eps;
            }
            return cur <= 0.0F ? cur - 1.0F : 0.0F;
        }

        // ==================== 介质解析 ====================

        /** DataItem 槽介质：accessor 静态字段 → 槽 id → itemsById 条目。 */
        private record DataItemMedium(EntityDataAccessor<?> accessor, Object item) {
        }

        /**
         * DataItem 槽解析（审查修 F-07 owner 校验）：先按候选记录 owner（字节码声明类）在目标
         * 类链上定位静态 accessor，并要求 HealthUtil.resolveDataItem（按名称查找的公共路径）
         * 解析出的 accessor 与 owner 字段是同一实例；不一致（子类同名遮蔽等）即弃用该候选，
         * 防止写错槽。hidden class 剥离口径与 GateAnalyzer 一致。
         */
        private DataItemMedium resolveDataItem(GateAnalyzer.StateCandidate sc) {
            EntityDataAccessor<?> expected = resolveOwnedAccessor(sc);
            if (expected == null) return null;
            HealthUtil.ResolvedDataItem r = HealthUtil.resolveDataItem(target, sc.name);
            if (r == null || r.accessor() != expected) return null;
            return new DataItemMedium(r.accessor(), r.item());
        }

        /** 按候选 owner/name 精确定位 owner 类（或其后代继承链）声明的静态 accessor 值。 */
        private EntityDataAccessor<?> resolveOwnedAccessor(GateAnalyzer.StateCandidate sc) {
            try {
                Class<?> origin = findClassByJvmName(target.getClass(), sc.owner);
                if (origin == null) return null;
                for (Class<?> c = origin; c != null && c != Object.class; c = c.getSuperclass()) {
                    try {
                        Field f = c.getDeclaredField(sc.name);
                        if (!Modifier.isStatic(f.getModifiers())) continue;
                        if (!EntityDataAccessor.class.isAssignableFrom(f.getType())) continue;
                        f.setAccessible(true);
                        if (f.get(null) instanceof EntityDataAccessor<?> acc) return acc;
                    } catch (NoSuchFieldException ignored) {
                    }
                }
                return null;
            } catch (Exception e) {
                return null;
            }
        }

        /**
         * 实例字段介质（审查修 F-07）：按候选 owner（字节码字段持有类）在 target 类链精确定位
         * 声明类并从该处向上解析非静态字段，同时校验字段描述符与候选 desc 一致——不再只按
         * 名字沿链查找（子类同名字段遮蔽时旧实现会写错字段）。hidden class 场景必须：
         * hidden 实例不是原始类的 isInstance，Class.forName(owner)+isInstance 恒 false；
         * target 链第一层即 hidden 类，jvmNameStripHidden 后与字节码 owner 对齐。
         * capability/外部宿主形态 v1 不追——链上找不到即弃。
         */
        private Field resolveInstanceField(GateAnalyzer.StateCandidate sc) {
            if (sc.staticField) return null;
            try {
                Class<?> origin = findClassByJvmName(target.getClass(), sc.owner);
                if (origin == null) return null;
                for (Class<?> c = origin; c != null && c != Object.class; c = c.getSuperclass()) {
                    try {
                        Field f = c.getDeclaredField(sc.name);
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        if (!org.objectweb.asm.Type.getDescriptor(f.getType()).equals(sc.desc)) continue;
                        f.setAccessible(true);
                        return f;
                    } catch (NoSuchFieldException ignored) {
                    }
                }
                return null;
            } catch (Exception e) {
                return null;
            }
        }

        /** 类链内按字节码 JVM 名（hidden 后缀剥离口径同 GateAnalyzer）定位目标链上的类。 */
        private static Class<?> findClassByJvmName(Class<?> start, String ownerJvm) {
            if (ownerJvm == null) return null;
            for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
                if (GateAnalyzer.jvmNameStripHidden(c).equals(ownerJvm)) return c;
            }
            return null;
        }

        // ==================== 死亡确认 ====================

        private static final java.lang.reflect.Field DEATH_TIME_FIELD =
            HealthUtil.reflectField(LivingEntity.class, "f_20919_", "deathTime");

        /**
         * 死亡确认（十轮收紧）：liveness 翻死 且 <b>容器/流程硬证据</b>（isRemoved 或 deathTime&gt;0）。
         * 九轮实测误报教训：LivingDeathEvent 是弱证据——die() 同栈早期就 post 事件（BossBar 清了、
         * 事件簿记都跑了），但 die 覆写可能中途拦截，实体没死（起源·本末终始：EXEC_COMBO 判成功
         * 1 秒后同一实体复活续战）；只认"实体进入移除/死亡流程"的硬证据，事件仅留作 despawn
         * 区分的观测记录不参与判定。KILL_TOOL 的死亡事件/状态双条件另见
         * {@link #killToolConfirmed(UUID)}（仅 isRemoved 不认）。
         */
        private boolean confirmDead() {
            if (!isDeadish(target)) return false;
            return target.isRemoved() || deathTime() > 0;
        }

        /** confirmDead 的异常安全包装：覆写 isAlive/isRemoved 抛异常时按容器/流程硬证据兜底。 */
        private boolean confirmDeadSafe() {
            try {
                return confirmDead();
            } catch (Exception e) {
                DebugLog.probe("[GateOracle] confirmDead 异常（按容器/硬证据兜底）: {}", e.toString());
                return deathTimeOf(target) > 0 || target.isRemoved();
            }
        }

        /**
         * KILL_TOOL 成功判据（审查修 F-23/GATE-03）：不能只凭 isRemoved——despawn/remove 型一次性
         * 移除没有死亡事件/掉落。必须满足其一：
         * <ol>
         *   <li>deathTime&gt;0：死亡动画/流程已启动；</li>
         *   <li>本次调用观测到 target 的 LivingDeathEvent（DEATH_SEEN），且死亡流程状态真正落地
         *       （vanilla dead 字段为真或 target 已被移除）——死亡事件被第三方 cancel 后 dead
         *       仍为假且未移除则不算成功。</li>
         * </ol>
         * 纯 isRemoved（无事件且未置 dead）一律不认；despawn/remove 命名候选在调用前已降级。
         */
        private boolean killToolConfirmed(UUID uuid) {
            if (deathTimeOf(target) > 0) return true;
            if (!DEATH_SEEN.contains(uuid)) return false;
            return isDeadField(target) || target.isRemoved();
        }

        /** 直读 LivingEntity.dead（Mixin accessor；读取异常保守 false）。 */
        private static boolean isDeadField(LivingEntity t) {
            try {
                return ((com.ayin90723.adventure_power.mixin.LivingEntityFieldsAccessor) (Object) t)
                    .adventure_power$isDead();
            } catch (Throwable ex) {
                DebugLog.probe("[GateOracle] dead 字段读取异常: {}", ex.toString());
                return false;
            }
        }

        /**
         * 死亡判定：<b>只认对面自己的死亡证据</b>——isAlive（覆写版）翻死 / removed /
         * deathTime&gt;0（对面 die 流程启动）。不能用 isDeadOrDying：它的 health≤0 分量
         * 会被引擎 exhausted 兜底的 raw 写 0 污染（假血 Boss 原版槽被写 0 但真没死）。
         */
        private static boolean isDeadish(LivingEntity t) {
            return !t.isAlive() || t.isRemoved() || deathTimeOf(t) > 0;
        }

        /** pending 回调侧的硬死亡证据读取（异常按无证据处理，防吞异常致 OPENING 残留）。 */
        private boolean hardDeadEvidence(LivingEntity t) {
            try {
                return t.isRemoved() || deathTimeOf(t) > 0;
            } catch (Throwable ex) {
                DebugLog.probe("[GateOracle] onDead 硬证据读取异常（按无证据处理）: {}", ex.toString());
                return false;
            }
        }

        private static int deathTimeOf(LivingEntity t) {
            if (DEATH_TIME_FIELD == null) return 0;
            try {
                return DEATH_TIME_FIELD.getInt(t);
            } catch (Exception e) {
                return 0;
            }
        }

        private int deathTime() {
            return deathTimeOf(target);
        }
    }
}
