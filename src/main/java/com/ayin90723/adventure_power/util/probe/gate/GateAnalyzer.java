package com.ayin90723.adventure_power.util.probe.gate;

import com.ayin90723.adventure_power.util.DebugLog;
import net.minecraft.world.entity.LivingEntity;
import org.objectweb.asm.Type;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GateOracle 阶段一~三（docs/gate-oracle-proposal.md §3/§4/§5）：
 * 覆写者定位（反射，SRG/dev 双名）→ ASM 一跳消费反推（运行时字节码只读分析）→ 状态五分类。
 * <p>
 * 触发语境：五层引擎 engine-exhausted（数值探针全败）后的语义通道——liveness 判定
 * （isAlive/isDeadOrDying）还在消费真实存活状态（许可标志/进度/隐藏血量）的"假血 Boss"。
 * <p>
 * <b>阶段一</b>：目标类链（实体类 → 模组父类，LivingEntity 前）扫描 6 个方法的模组层覆写
 * （getDeclaredMethods 命中即覆写者）。无覆写 → 目标不适用 GateOracle。
 * <b>阶段二</b>：{@code Class.getResourceAsStream} 拿类原始字节码（mod 类不受 reobf 名影响，
 * 方法名与运行时反射同口径——SRG 环境双方都是 SRG 名），ASM tree 只读分析覆写方法体的
 * 一跳消费：字段读（GETFIELD/GETSTATIC）、同步槽读（GETSTATIC EntityDataAccessor）、
 * this 委托调用（ALOAD_0 + INVOKEVIRTUAL，最多 2 层）、静态击杀调用（KILL_TOOL 发现）。
 * 候选按来源分流：{@code candidates} 保留全部监视覆写读到的字段/槽（供 DeathFinalizer 的
 * deathSequence/killTool 分类沿用既有语义），{@code execCandidates} 只保留
 * isAlive/isDeadOrDying/die 覆写（含其 this 委托）读到的“死亡门”字段/槽——
 * hurt/kill/remove 覆写里的普通数据字段不得进入 GateOracle 写候选。
 * KILL_TOOL 实参按调用点操作数栈逐参数对齐还原（非常量/表达式位记 null，由 GateOracle
 * 签名闸弃用），失配即放弃候选。
 * <b>阶段三</b>：消费候选按字节码结构分类——布尔（Z desc / 槽值运行时定型）= GATE_PERMIT、
 * 数值与常量比较（IFxx）= GATE_PROGRESS、float 比零（isDeadOrDying 型）= 派生血。
 * 名字启发只做排序不做定论（全混淆目标结构候选兜底）。
 * <p>
 * <b>字节码下界（§9 P3）</b>：{@code getResourceAsStream} 拿到的是 transformation 之前的（v1.4.8 快照开关开启时 readClassNode 优先运行时真身，下界语义升级为真身）
 * 字节——本模组及其他模组的 Mixin/coremod 注入不在分析视野。分析结果 = 模组原始意图的
 * <b>下界</b>：分析不到 ≠ 不存在（真门可能在被注入的委托方法里）——探针验证不过即退回
 * 影杀兜底，零退化；排查"分析出门但验证不翻"时应先怀疑注入层。
 * <p>
 * 缓存：per-class（类字节码运行时不变，分析结论终身有效；只有 {@link GatePlan#resolved}
 * 击杀方案缓存随级联/验证失败作废）。
 */
public final class GateAnalyzer {

    private GateAnalyzer() {
    }

    // ==================== 阶段一：覆写者定位 ====================

    /** 覆写监视表：SRG 名 + dev 名双匹配（生产 getDeclaredMethods 返回 SRG，dev 返回 Mojmap）。 */
    private static final Map<String, MethodKind> WATCHED = Map.ofEntries(
        Map.entry("m_6084_", MethodKind.IS_ALIVE), Map.entry("isAlive", MethodKind.IS_ALIVE),
        Map.entry("m_21224_", MethodKind.IS_DEAD_OR_DYING), Map.entry("isDeadOrDying", MethodKind.IS_DEAD_OR_DYING),
        Map.entry("m_6667_", MethodKind.DIE), Map.entry("die", MethodKind.DIE),
        Map.entry("m_6074_", MethodKind.KILL), Map.entry("kill", MethodKind.KILL),
        Map.entry("m_142687_", MethodKind.REMOVE), Map.entry("remove", MethodKind.REMOVE),
        Map.entry("m_6469_", MethodKind.HURT), Map.entry("hurt", MethodKind.HURT)
    );

    /**
     * 各监视方法的原版签名 desc（审查修 P3#4：同名异签的业务方法——如 {@code die(int)}、
     * 自定义 {@code kill(...)}——不算 liveness 覆写，否则 hasDeathInterception 误判拦死者
     * 跳过补完 die 造成零掉落。desc 不受混淆影响，SRG/dev 环境一致）。
     */
    private static final Map<MethodKind, String> EXPECTED_DESC = Map.of(
        MethodKind.IS_ALIVE, "()Z",
        MethodKind.IS_DEAD_OR_DYING, "()Z",
        MethodKind.DIE, "(Lnet/minecraft/world/damagesource/DamageSource;)V",
        MethodKind.KILL, "()V",
        MethodKind.REMOVE, "(Lnet/minecraft/world/entity/Entity$RemovalReason;)V",
        MethodKind.HURT, "(Lnet/minecraft/world/damagesource/DamageSource;F)Z"
    );

    enum MethodKind { IS_ALIVE, IS_DEAD_OR_DYING, DIE, KILL, REMOVE, HURT }

    /**
     * 阶段三分类：消费候选状态。
     * <ul>
     *   <li>{@link #PERMIT_FIELD} 布尔字段（许可标志，泽林 SHOULD_EXALTED_AWAY 字段形态）</li>
     *   <li>{@link #PERMIT_DATA_ITEM} 布尔同步槽（许可标志的 SynchedEntityData 形态——
     *       值类型 Boolean/非数值，运行时定型）</li>
     *   <li>{@link #PROGRESS_FIELD} 数值字段与常量比较（进度阈值）</li>
     *   <li>{@link #PROGRESS_DATA_ITEM} 数值同步槽与常量比较（值类型运行时定型）</li>
     *   <li>{@link #DERIVED_BLOOD_FIELD} 委托 float 字段比 0（isDeadOrDying 型——真血在
     *       数值存储但 getHealth 表演化，转交定向直写 + 语义验证）</li>
     * </ul>
     */
    enum CandidateKind { PERMIT_FIELD, PERMIT_DATA_ITEM, PROGRESS_FIELD, PROGRESS_DATA_ITEM, DERIVED_BLOOD_FIELD }

    /** 消费候选：字段或同步槽 + 分类 + 比较常量（PROGRESS 的最小过阈值写入用）。 */
    static final class StateCandidate {
        final CandidateKind kind;
        /** 字段声明类 JVM 名（a/b/C）；DATA_ITEM 形态为 accessor 静态字段的声明类。 */
        final String owner;
        final String name;
        /** 字段 desc（"Z"/"F"/"I"/"D"；DATA_ITEM 为 EntityDataAccessor desc）。 */
        final String desc;
        final boolean staticField;
        /** PROGRESS：isAlive/isDeadOrDying 与该常量比较（阈值）；探针翻转用。PERMIT 为 null。 */
        final Float compareConst;
        /** 是否来自 isAlive/isDeadOrDying/die 覆写（含其 this 委托）——只有这类“死亡门”
         * 字段/槽进入 {@link GatePlan#execCandidates}，供 deathSequence 触发与 EXEC_COMBO 试探。 */
        final boolean deathGateOrigin;

        StateCandidate(CandidateKind kind, String owner, String name, String desc,
                       boolean staticField, Float compareConst, boolean deathGateOrigin) {
            this.kind = kind;
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.staticField = staticField;
            this.compareConst = compareConst;
            this.deathGateOrigin = deathGateOrigin;
        }

        @Override public String toString() {
            return kind + ":" + owner.substring(owner.lastIndexOf('/') + 1) + "#" + name;
        }
    }

    /** KILL_TOOL 候选：覆写方法体内的静态击杀调用 + 调用点逐参数实参回放记录。 */
    static final class KillToolCandidate {
        /** 静态方法声明类 JVM 名。 */
        final String owner;
        final String name;
        final String desc;
        /**
         * 调用点逐参数列对齐的常量实参（长度 == 参数个数，按描述符参数序）：
         * 能由操作数栈静态确定者为对应常量值；Entity/UUID 位或非常量表达式/分支汇合/
         * 局部变量装载位为 null（前者由运行时以 target/target.uuid 填充，后者使签名闸弃用）。
         */
        final List<Object> constArgs;
        /** 名字含 despawn/remove——只移除不去发正规死亡链的语义降级候选：仍计入
         * GatePlan 的自杀能力分类（沿用既有 DeathFinalizer 语义），但 GateOracle 绝不调用。 */
        final boolean removalLike;

        KillToolCandidate(String owner, String name, String desc, List<Object> constArgs, boolean removalLike) {
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.constArgs = constArgs;
            this.removalLike = removalLike;
        }

        @Override public String toString() {
            return owner.substring(owner.lastIndexOf('/') + 1) + "#" + name + constArgs
                + (removalLike ? "[remove/despawn降级]" : "");
        }
    }

    /**
     * 覆写者：方法名 + desc + 语义 + 声明类（审查修 P1#2：基类声明的覆写必须按声明类读
     * 字节码——findMethodNode 不沿父类查找，传最子类会静默 miss，killTools/候选全漏检，
     * hasDeathInterception 误判拦死者 → 补完 die 被跳过 → 零掉落）。
     */
    record Overrider(String name, String desc, MethodKind kind, Class<?> declaring) {
    }

    /** per-class 分析结论 + 击杀方案缓存（resolved 由 GateOracle 首杀走梯后填充）。 */
    public static final class GatePlan {
        final List<Overrider> overrides;
        final List<StateCandidate> candidates;
        /** 可进入 GateOracle deathSequence 触发/EXEC_COMBO 的死亡门候选（candidates 的子集：
         * 仅来自 isAlive/isDeadOrDying/die 覆写及其 this 委托）。 */
        final List<StateCandidate> execCandidates;
        final List<KillToolCandidate> killTools;
        /**
         * die 覆写链全部含 INVOKESPECIAL 父类 die 调用（v1.4.6 细化）：演出型良性覆写
         * （掉落/事件/dead 标志由父类链最终 LivingEntity.die 保证）——补完 die = 完整
         * 正常死亡。无 DIE 覆写时值无意义（hasDeathInterception 不消费）。
         */
        final boolean dieCallsSuper;
        /**
         * die 执行链自足（v1.4.6-fix 第四类豁免）：从最子类 die 覆写沿 super 调用链模拟
         * ——链上任一环节直接调用 dropAllDeathLoot（m_6668_，掉落/经验所在的死亡结算体）
         * 或链通到原版 LivingEntity.die，即"调 die 必有完整死亡结算"。自足重写型
         * （Cataclysm Animation_Monsters 型：不调 super 但把原版 die 全套复制重写，掉落
         * 只存在于覆写体内）的专属判据。无 DIE 覆写时值无意义（不消费）。
         */
        final boolean dieSelfContained;
        /** 首杀升级梯裁决产物（GateOracle 写入；验证失败时作废置 null 走完整梯）。 */
        volatile Object resolved;

        GatePlan(List<Overrider> overrides, List<StateCandidate> candidates, List<StateCandidate> execCandidates,
                 List<KillToolCandidate> killTools, boolean dieCallsSuper, boolean dieSelfContained) {
            this.overrides = overrides;
            this.candidates = candidates;
            this.execCandidates = execCandidates;
            this.killTools = killTools;
            this.dieCallsSuper = dieCallsSuper;
            this.dieSelfContained = dieSelfContained;
        }

        /**
         * 历史分类辅助：原始候选与击杀工具均为空（供外部沿用）。
         * <b>GateOracle 不再用本方法决定适用性</b>——现行入口条件 = execCandidates 非空
         * || 非降级击杀工具非空 || 死亡钥匙可用（否则纯 liveness-codec 类会被本方法在
         * DEATH_KEY 尝试前挡回 NOT_APPLICABLE，审查修 F-26/GATE-06）。
         */
        public boolean isEmpty() {
            return candidates.isEmpty() && killTools.isEmpty();
        }

        /**
         * 类存在 deathSequence 词根候选：die 覆写是自家死亡演出的启动器（写
         * deathSequenceActive=true 后自己跑演出），调 die 与 GateOracle 的死亡序列触发
         * 模式（直接写该字段）殊途同归——十六轮认证的正确死亡路径。
         */
        public boolean hasDeathSequenceGate() {
            for (StateCandidate sc : candidates) {
                String n = sc.name.toLowerCase();
                if (n.contains("deathsequence") || n.contains("death_sequence")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 自杀能力判定（v1.4.9.5 审查修公开）：类有 deathSequence 词根候选或击杀工具
         * 调用——liveness 覆写（isAlive/isDeadOrDying）对这类目标属于自家演出/击杀体系
         * 的一部分而非谎报拦截（{@link #hasDeathInterception()} 对其豁免）。
         * <p>
         * 消费方 {@code DeathFinalizer}：对此类豁免目标补完 die 前需追加读数硬判据
         * （其 isDeadOrDying 可能按演出阶段/无敌相返回 true，不能单独作为"已致死"依据）。
         */
        public boolean isSelfKillCapable() {
            return hasDeathSequenceGate() || hasKillSemanticTool(killTools);
        }

        /**
         * 击杀工具名是否具备“正规死亡/击杀”语义（v1.4.9.11 二次审验 AUDx-03）：
         * removalLike 为宽匹配（含 remove/despawn 子串），removeModifier/removeEffect 类
         * 普通清理方法会误入 killTools。仅当名字含 kill/death/despawn、精确等于 remove、
         * 或以 die 结尾时，才计入自杀能力/死亡拦截豁免；其余降级项仅保留在 GatePlan 供诊断。
         */
        private static boolean hasKillSemanticTool(List<KillToolCandidate> tools) {
            for (KillToolCandidate kt : tools) {
                String n = kt.name.toLowerCase(java.util.Locale.ROOT);
                if (n.contains("kill") || n.contains("death") || n.contains("despawn")
                    || n.equals("remove") || n.endsWith("die")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 死亡拦截判定（{@code util.DeathFinalizer} 补完原版 die 前的门禁）：
         * die / isAlive / isDeadOrDying 存在模组层覆写即视为拦死者--裸调 die() 会触发
         * 对面的中断/复活逻辑（十七轮半开门同款根因），死亡补完只对干净目标执行。
         * <p>
         * hurt / remove / kill 覆写<b>不算</b>：拦伤害不拦死亡（fdbosses 调 super 扣血型）、
         * 死亡表演延迟移除（remove 覆写）都不阻止 die() 完整走完（掉落/事件/dead 标志）。
         * <p>
         * <b>v1.4.6 细化（die 覆写二分 + 二段）</b>：die 覆写满足任一即<b>良性死亡启动器</b>，
         * 不算拦死者（补完 die = 启动对面的正规死亡链）：
         * <ol>
         *   <li><b>调 super</b>（链上全部覆写含 INVOKESPECIAL 父类 die）= 演出型（钢铁守护者
         *       型：死亡动画挂 die 覆写里、掉落由父类链保证）；</li>
         *   <li><b>deathSequence 型</b>：类有 deathsequence 词根候选（太阳神使型：die 覆写
         *       启动自家死亡演出，与 GateOracle 死亡序列触发模式等价）；</li>
         *   <li><b>killTool 型</b>：覆写体内发现自家静态击杀工具调用（本末起源型：die 覆写
         *       调 BMUtil.killEntity 类工具 = 正规击杀）。</li>
         * </ol>
         * <b>v1.4.6-fix 第四类（自足重写型）</b>：die 执行链自足（{@code dieSelfContained}，
         * 灾变 Cataclysm 基类型：不调 super 但把原版 die 全套复制重写，掉落/经验/AfterDefeatBoss
         * 只存在于覆写体内——补完 die = 完整正常死亡，不调反而零掉落）。
         * 二段背景：十六轮淬魂归零刀主动调 die 正是这两类目标的死亡启动器（保命锁锁血量、
         * 锁不住已启动的死亡序列），十七轮防半开门移除后死亡启动器空缺，v1.4.5/v1.4.6 的
         * 门禁未接住——实测太阳神使/本末起源陷入"写 0 被钩回 1.0"死循环。liveness 覆写
         * （isAlive/isDeadOrDying）对上述 ②③ 型同样豁免（其 liveness 覆写是自家演出/击杀
         * 体系的一部分，非谎报拦截）；其余 liveness 覆写维持拦截（谎报型无良性形态）。
         * 字节码读不到按拦截处理（保守，零退化）。
         */
        public boolean hasDeathInterception() {
            boolean selfKillCapable = hasDeathSequenceGate() || hasKillSemanticTool(killTools);
            for (Overrider ov : overrides) {
                MethodKind k = ov.kind();
                if (k == MethodKind.DIE) {
                    if (dieCallsSuper || dieSelfContained || selfKillCapable) {
                        continue;
                    }
                    return true;
                }
                if (k == MethodKind.IS_ALIVE || k == MethodKind.IS_DEAD_OR_DYING) {
                    if (selfKillCapable) {
                        continue;
                    }
                    return true;
                }
            }
            return false;
        }
    }

    private static final Map<Class<?>, GatePlan> PLANS = new ConcurrentHashMap<>();

    /** 阶段一~三主入口（per-class 缓存；分析异常/无字节码返回空 plan，GateOracle 侧 FAILED 零退化）。 */
    public static GatePlan analyze(LivingEntity target) {
        return PLANS.computeIfAbsent(target.getClass(), k -> scan(target.getClass()));
    }

    private static GatePlan scan(Class<?> cls) {
        List<Overrider> overrides = new ArrayList<>();
        // die 覆写链 super 调用累计（链上全部 DIE 覆写均调 super 才算良性演出型；v1.4.6 细化）
        boolean dieCallsSuper = true;
        // DIE 覆写子→父序发现记录 {callsSuper, dropsLoot}（dieSelfContained 执行链模拟用；v1.4.6-fix）
        List<boolean[]> dieChain = new ArrayList<>();
        // 阶段一：实体类 → 模组父类链，LivingEntity 前（原版/Forge 层覆写不算模组层意图）
        for (Class<?> c = cls; c != null && c != Object.class && c != net.minecraft.world.entity.LivingEntity.class;
             c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                MethodKind kind = WATCHED.get(m.getName());
                if (kind == null) continue;
                String desc = methodDesc(m);
                // 审查修 P3#4：desc 校验——同名异签的业务方法不算 liveness 覆写
                if (!EXPECTED_DESC.get(kind).equals(desc)) continue;
                overrides.add(new Overrider(m.getName(), desc, kind, c));
                if (kind == MethodKind.DIE) {
                    boolean callsSuper = dieCallsSuperIn(c, m.getName(), desc);
                    dieCallsSuper &= callsSuper;
                    dieChain.add(new boolean[]{callsSuper, dieDropsLootIn(c, m.getName(), desc)});
                }
            }
        }
        if (overrides.isEmpty()) {
            DebugLog.probe("[GateOracle] {} 类链无 liveness 覆写（isAlive/isDeadOrDying/die/kill/remove/hurt），不适用",
                cls.getSimpleName());
            return new GatePlan(List.of(), List.of(), List.of(), List.of(), false, false);
        }
        // 阶段二+三：对每个覆写方法跑 ASM 一跳消费分析
        List<StateCandidate> candidates = new ArrayList<>();
        List<KillToolCandidate> killTools = new ArrayList<>();
        for (Overrider ov : overrides) {
            analyzeOverrider(cls, ov, candidates, killTools, 0);
        }
        // 名字启发仅排序：alive/permit/flag/gate 词根的许可候选优先（非混淆目标受益，混淆目标退化结构序）
        candidates.sort((a, b) -> Integer.compare(nameScore(b), nameScore(a)));
        List<StateCandidate> execCandidates = new ArrayList<>();
        for (StateCandidate c : candidates) {
            if (c.deathGateOrigin) execCandidates.add(c);
        }
        boolean dieSelfContained = simulateDieSelfContained(dieChain);
        DebugLog.probe("[GateOracle] {} 分析：覆写={} 候选={} killTool={} die调super={} die自足={}",
            cls.getSimpleName(), overrides.size(), candidates, killTools, dieCallsSuper, dieSelfContained);
        return new GatePlan(List.copyOf(overrides), List.copyOf(candidates), List.copyOf(execCandidates),
            List.copyOf(killTools),
            dieCallsSuper, dieSelfContained);
    }

    /**
     * die 覆写的 super 链检测（v1.4.6 拦死者门禁细化）：覆写体含 INVOKESPECIAL 调用
     * <b>父类</b> die（owner = 覆写声明类的 superclass，SRG m_6667_ / dev die 双名）=
     * 演出型良性覆写——掉落/事件/dead 标志由父类链（最终 LivingEntity.die）保证，
     * DeathFinalizer 补完 die 即完整正常死亡。owner 必须精确匹配直接父类（INVOKESPECIAL
     * 的语义就是 super 分派；匹配任意祖先会误放过"绕过中间覆写直调 LivingEntity.die"的
     * 形态——中间层死亡逻辑被跳过）。字节码读不到/无 super 调用返回 false（保守按拦截）。
     */
    private static boolean dieCallsSuperIn(Class<?> declaring, String name, String desc) {
        MethodNode mn = findMethodNode(declaring, name, desc);
        if (mn == null) return false;
        String superName = declaring.getSuperclass().getName().replace('.', '/');
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof MethodInsnNode min
                && insn.getOpcode() == org.objectweb.asm.Opcodes.INVOKESPECIAL
                && min.owner.equals(superName)
                && (min.name.equals("m_6667_") || min.name.equals("die"))
                && min.desc.equals(desc)) {
                return true;
            }
        }
        return false;
    }

    /**
     * die 覆写体的掉落结算调用检测（v1.4.6-fix 第四类豁免判据）：覆写体内直接调用
     * {@code dropAllDeathLoot}（SRG m_6668_ / dev 双名，desc 固定 (DamageSource)V）= 覆写
     * 自带完整死亡结算。自足重写型（灾变 Cataclysm Animation_Monsters 型）的专属标志：
     * 不调 super 但把原版 die 全套复制重写——掉落/经验/战后处理<b>只存在于覆写体内</b>，
     * 不补完 die 就是零掉落零经验（tickDeath 只播演出不调 die）。owner 不校验：方法名 +
     * desc 已特异（protected 方法，仅继承体系内有意义），且编译器对继承方法的 owner 写法
     * （声明类/引用类）不稳定。字节码读不到返回 false（保守，走链模拟的自然结论）。
     */
    private static boolean dieDropsLootIn(Class<?> declaring, String name, String desc) {
        MethodNode mn = findMethodNode(declaring, name, desc);
        if (mn == null) return false;
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof MethodInsnNode min
                && (insn.getOpcode() == org.objectweb.asm.Opcodes.INVOKEVIRTUAL
                    || insn.getOpcode() == org.objectweb.asm.Opcodes.INVOKESPECIAL)
                && (min.name.equals("m_6668_") || min.name.equals("dropAllDeathLoot"))
                && min.desc.equals("(Lnet/minecraft/world/damagesource/DamageSource;)V")) {
                return true;
            }
        }
        return false;
    }

    /**
     * die 执行链自足模拟（v1.4.6-fix）：从最子类 DIE 覆写沿 super 调用链推演实际会执行的
     * 死亡结算——任一环节直接调 dropAllDeathLoot（自足重写型）或链通到无覆写层
     * （= 原版 LivingEntity.die，必含掉落结算）即自足；链中途断裂（环节不调 super 且自身
     * 无掉落调用）则该目标的 die 不保证完整结算。与 {@code dieCallsSuper} 的区别：后者
     * 只认"全链调 super"，覆盖不了"不调 super 但自带全套"的重写型（漏判即零掉落）。
     */
    private static boolean simulateDieSelfContained(List<boolean[]> dieChain) {
        for (boolean[] link : dieChain) {
            if (link[1]) return true;
            if (!link[0]) return false;
        }
        return true;
    }

    // ==================== v1.4.8 攻击面情报：hurt 覆写查询 + 血量存储布局 ====================

    /** 血量存储字段情报：getHealth 覆写读链消费的数值字段（声明类/名/位型/静态位/位打包）。 */
    public record StorageField(Class<?> declaring, String name, String desc, boolean staticField, boolean bitPacked) {
        @Override public String toString() {
            return declaring.getSimpleName() + "#" + name + (bitPacked ? "(位打包)" : "") + (staticField ? "[static]" : "");
        }
    }

    /** 存储情报（空列表 = 无 getHealth 覆写或读链无字段消费）。 */
    public record HealthStorageIntel(List<StorageField> fields) {
        public static final HealthStorageIntel EMPTY = new HealthStorageIntel(List.of());
    }

    private static final Map<Class<?>, HealthStorageIntel> STORAGE_INTEL = new ConcurrentHashMap<>();

    /**
     * 血量存储布局分析（v1.4.8）：getHealth 覆写沿 this 调用链（≤3 层，私有辅助方法族）
     * 收集数值字段消费，识别位打包形态（字段 I/J 位型经 {@code Float.intBitsToFloat} 解码——
     * 直接同体消费，或经 (J)F/(I)F 私有解包辅助方法间接消费）。
     * <p>
     * 情报用途：给引擎探测供靶（宿主=target 的实例字段 / 宿主=null 的静态字段可定向插针，
     * 省全图扫描；容器条目型宿主仍由对象图盲扫覆盖）。失效纪律与 PLANS 一致（级联失效
     * 全表作废重扫）。
     */
    public static HealthStorageIntel analyzeHealthStorage(Class<?> cls) {
        return STORAGE_INTEL.computeIfAbsent(cls, GateAnalyzer::scanHealthStorage);
    }

    private static HealthStorageIntel scanHealthStorage(Class<?> cls) {
        // 找 getHealth 覆写（类链 LivingEntity 前；m_21223_/getHealth 双名，desc 固定 ()F）
        MethodNode getter = null;
        Class<?> getterDeclaring = null;
        for (Class<?> c = cls; c != null && c != Object.class && c != net.minecraft.world.entity.LivingEntity.class;
             c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (("m_21223_".equals(m.getName()) || "getHealth".equals(m.getName()))
                    && "()F".equals(methodDesc(m))) {
                    getter = findMethodNode(c, m.getName(), "()F");
                    getterDeclaring = c;
                    break;
                }
            }
            if (getter != null) break;
        }
        if (getter == null) return HealthStorageIntel.EMPTY;
        // 沿 this 调用链 BFS ≤3 层收集方法体（internalHealth/se_int_unpack 级私有辅助族）
        List<MethodNode> bodies = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        List<MethodNode> frontier = new ArrayList<>(List.of(getter));
        // 复查修（P3）：hidden class 的字节码 owner 写剥离 /0x 后缀的原始类名——owner 比较
        // 同款剥离，否则委托 helper（internalHealth/se_int_unpack 级）在 hidden class 上全漏检。
        // v1.4.9.5：剥离口径收束 jvmNameStripHidden（此前先转内部名再 indexOf('/')
        // 剥到包首段，owner 比较恒失败，BFS 对所有类全灭）
        String ownerJvm = jvmNameStripHidden(getterDeclaring);
        for (int depth = 0; depth < 3 && !frontier.isEmpty(); depth++) {
            List<MethodNode> next = new ArrayList<>();
            for (MethodNode mn : frontier) {
                if (seen.contains(mn.name + mn.desc)) continue;
                seen.add(mn.name + mn.desc);
                bodies.add(mn);
                for (AbstractInsnNode insn : mn.instructions) {
                    if (insn instanceof MethodInsnNode min
                        && (min.getOpcode() == org.objectweb.asm.Opcodes.INVOKEVIRTUAL
                            || min.getOpcode() == org.objectweb.asm.Opcodes.INVOKESPECIAL)
                        && min.owner.equals(ownerJvm)) {
                        MethodNode callee = findMethodNode(getterDeclaring, min.name, min.desc);
                        if (callee != null) next.add(callee);
                    }
                }
            }
            frontier = next;
        }
        if (bodies.isEmpty()) return HealthStorageIntel.EMPTY;
        // 解包辅助方法名集合：体内含 intBitsToFloat 的 (J)F/(I)F 私有方法（间接位打包信号）
        Set<String> unpackHelpers = new java.util.HashSet<>();
        for (MethodNode mn : bodies) {
            if (!"(J)F".equals(mn.desc) && !"(I)F".equals(mn.desc)) continue;
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof MethodInsnNode min
                    && min.owner.equals("java/lang/Float") && "intBitsToFloat".equals(min.name)) {
                    unpackHelpers.add(mn.name + mn.desc);
                    break;
                }
            }
        }
        // 字段消费收集：最近字段读槽线性追踪（与 scanInstructions 同风格）
        Map<String, StorageField> found = new java.util.LinkedHashMap<>();
        for (MethodNode mn : bodies) {
            FieldInsnNode lastField = null;
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof FieldInsnNode f
                    && (f.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD
                        || f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC)
                    && ("F".equals(f.desc) || "I".equals(f.desc) || "J".equals(f.desc))) {
                    lastField = f;
                    continue;
                }
                if (lastField == null) continue;
                boolean bitsChannel = false;
                if (insn instanceof MethodInsnNode min) {
                    if (min.owner.equals("java/lang/Float") && "intBitsToFloat".equals(min.name)) {
                        bitsChannel = true;
                    } else if (unpackHelpers.contains(min.name + min.desc)) {
                        bitsChannel = true;
                    }
                }
                if (bitsChannel && !"F".equals(lastField.desc)) {
                    recordStorageField(found, cls, lastField, true);
                    lastField = null;
                    continue;
                }
                if (insn instanceof org.objectweb.asm.tree.VarInsnNode
                    || insn instanceof org.objectweb.asm.tree.JumpInsnNode
                    || insn instanceof org.objectweb.asm.tree.MethodInsnNode) {
                    // 非 intBitsToFloat 通道的普通消费：float 字段记值语义；I/J 消费不明则保守记值语义
                    recordStorageField(found, cls, lastField, false);
                    lastField = null;
                }
            }
        }
        if (found.isEmpty()) return HealthStorageIntel.EMPTY;
        DebugLog.probe("[GateOracle] {} 存储情报：{}", cls.getSimpleName(), found.values());
        return new HealthStorageIntel(List.copyOf(found.values()));
    }

    /** dotted 名 → JVM 内部名，hidden 后缀在 dotted 名上剥离。
     * <p>
     * 唯一剥离口径（v1.4.9.5 审查修）：{@code getName()} 返回 dotted 名，其中 '/'
     * 只出现在 hidden class 的 /0x 后缀分隔符（包分隔符是 '.'）——必须先剥离再转内部名。
     * 此前 scanHealthStorage/resolveCodec 两处先 {@code replace('.','/')} 再
     * {@code indexOf('/')}，把 "com/example/Boss" 剥成 "com"（hidden 与普通类双双失配：
     * BFS owner 比较全灭、codec 字段闸形同虚设）。新增 owner/类链比较点一律复用本方法，
     * 勿再复制剥离表达式；readClassNode 的类路径读取同口径（dotted 名剥离）。 */
    static String jvmNameStripHidden(Class<?> c) {
        String dotted = c.getName();
        int slash = dotted.indexOf('/');
        if (slash > 0) {
            dotted = dotted.substring(0, slash);
        }
        return dotted.replace('.', '/');
    }

    /** 字段指令 → StorageField（声明类沿目标类链解析；解析失败跳过）。 */
    private static void recordStorageField(Map<String, StorageField> sink, Class<?> rootClass,
                                           FieldInsnNode f, boolean bitPacked) {
        String key = f.owner + "#" + f.name;
        if (sink.containsKey(key)) {
            // 已按位打包记录的字段不降级为值语义（两处消费时优先信位打包通道）
            if (sink.get(key).bitPacked()) return;
            if (bitPacked) sink.remove(key);
            else return;
        }
        String ownerJvm = f.owner;
        for (Class<?> c = rootClass; c != null && c != Object.class; c = c.getSuperclass()) {
            if (jvmNameStripHidden(c).equals(ownerJvm)) {
                sink.put(key, new StorageField(c, f.name, f.desc,
                    f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC, bitPacked));
                return;
            }
        }
    }

    /** 名字启发排序分（PERMIT 词根加分；结构分类不变，只影响尝试顺序）。 */
    private static int nameScore(StateCandidate c) {
        String n = c.name.toLowerCase();
        int s = 0;
        if (n.contains("alive") || n.contains("permit") || n.contains("allow") || n.contains("gate")) s += 2;
        if (n.contains("flag") || n.contains("dead") || n.contains("kill") || n.contains("exalt")) s += 1;
        return s;
    }

    private static String methodDesc(Method m) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : m.getParameterTypes()) sb.append(org.objectweb.asm.Type.getDescriptor(p));
        return sb.append(")").append(org.objectweb.asm.Type.getDescriptor(m.getReturnType())).toString();
    }

    // ==================== 阶段二：ASM 一跳消费反推 ====================

    /** 委托分析深度上限（§4：一跳即止防组合爆炸，委托方法本身再走分析，至多 2 层）。 */
    private static final int DELEGATE_DEPTH_LIMIT = 2;

    /**
     * 单覆写方法的 ASM 一跳分析：按声明类定位字节码 → 找 MethodNode → 扫指令。
     * （审查修 P1#2：按 ov.declaring() 读——基类声明的覆写在最子类字节码里不存在，
     * 传最子类会静默 miss 漏检 killTools/候选。）
     */
    private static void analyzeOverrider(Class<?> targetClass, Overrider ov,
                                         List<StateCandidate> candidates, List<KillToolCandidate> killTools,
                                         int depth) {
        if (depth > DELEGATE_DEPTH_LIMIT) return;
        Class<?> declaring = ov.declaring() != null ? ov.declaring() : targetClass;
        MethodNode mn = findMethodNode(declaring, ov.name(), ov.desc());
        if (mn == null) return;
        // 只有 liveness 判定与 die 覆写里的字段/槽算“死亡门”候选（含其 this 委托）；
        // hurt/kill/remove 覆写仍参与 KILL_TOOL 发现，但读到的普通数据字段不进入 GateOracle 写候选。
        boolean deathGateOrigin = ov.kind() == MethodKind.IS_ALIVE
            || ov.kind() == MethodKind.IS_DEAD_OR_DYING || ov.kind() == MethodKind.DIE;
        scanInstructions(declaring, mn, candidates, killTools, depth, deathGateOrigin);
    }

    /** 读类字节码并定位方法（transform 前原始字节——下界语义见类注释）。 */
    private static MethodNode findMethodNode(Class<?> declaring, String name, String desc) {
        ClassNode cn = readClassNode(declaring);
        if (cn == null) return null;
        for (MethodNode m : cn.methods) {
            if (m.name.equals(name) && m.desc.equals(desc)) return m;
        }
        return null;
    }

    /** 包内复用入口（HealingChannelProbe 静态扫描共用，含 hidden class 剥离与 JVM 快照优先）。 */
    static ClassNode readClassNodeForProbe(Class<?> cls) {
        return readClassNode(cls);
    }

    private static ClassNode readClassNode(Class<?> cls) {
        try {
            // v1.4.8 JVM 只读快照优先：运行时真身字节码（Mixin+对方 agent 全部 transformation
            // 后的最终形态），配置 jvm_snapshot_enabled 默认开；不可用返回 null 走下方类路径读
            byte[] runtimeBytes = com.ayin90723.adventure_power.util.probe.jvm.JvmSnapshotService.getRuntimeBytes(cls);
            if (runtimeBytes != null) {
                ClassNode live = new ClassNode();
                new ClassReader(runtimeBytes).accept(live, 0);
                return live;
            }
            // hidden class（运行时 defineHiddenClass 产物，类名带 /0x... 后缀——本末起源系同构）
            // 没有同名 class 资源，直接读路径非法——剥离后缀读原始类字节码（hidden 从原始字节
            // define 而来，方法体内容一致；十轮实测 BenMoOriginEntity/0x... 因此全盲：候选=[]
            // killTool=[]，而反编译源码 hurt 覆写第 334 行明调 BMUtil.killEntity）
            String name = cls.getName();
            int slash = name.indexOf('/');
            if (slash > 0) {
                name = name.substring(0, slash);
            }
            try (InputStream is = cls.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
                if (is == null) return null;
                ClassNode cn = new ClassNode();
                new ClassReader(is).accept(cn, 0);
                return cn;
            }
        } catch (Exception e) {
            DebugLog.probe("[GateOracle] 字节码读取失败 {}: {}", cls.getName(), e.toString());
            return null;
        }
    }

    /**
     * 指令级消费扫描（一跳语义）：
     * <ul>
     *   <li>GETFIELD/GETSTATIC 字段读 → 分类候选（按 desc：Z=PERMIT、F/I/D=PROGRESS 或派生血）</li>
     *   <li>GETSTATIC EntityDataAccessor → 同步槽候选（值类型运行时定型 PERMIT/PROGRESS）</li>
     *   <li>数值读 + 常量压栈 + IFxx 比较跳转 → PROGRESS 的 compareConst 提取</li>
     *   <li>float 读 + FCONST_0 + FCMP → 派生血（isDeadOrDying 委托 float 比 0）</li>
     *   <li>ALOAD_0 + INVOKEVIRTUAL this 委托 → 委托方法再分析（≤2 层）</li>
     *   <li>INVOKESTATIC + kill 语义名 + 非 MC owner → KILL_TOOL 候选 + 调用点逐参数实参恢复</li>
     * </ul>
     * 字段候选为"最近压栈槽"线性追踪（lastField/lastConst 随压栈指令更新、随消费指令读取）。
     * KILL_TOOL 实参用同一线性循环维护的符号操作数栈恢复：只在当前基本块内追踪常量装载与
     * 加载指令，分支/Label/控制流/复杂指令清栈——调用点顶部按描述符参数个数逐个弹位，
     * 与参数序对齐（多位同型参数各取自己的位置；被清掉的表达式位记 null 由 GateOracle 弃用）。
     */
    private static void scanInstructions(Class<?> targetClass, MethodNode mn,
                                         List<StateCandidate> candidates, List<KillToolCandidate> killTools,
                                         int depth, boolean deathGateOrigin) {
        // 最近字段读 / 最近常量（供 IFxx 比较与 FCMP 模式匹配）
        FieldInsnNode lastField = null;
        Object lastConst = null;
        // 符号操作数栈（只追踪栈顶一段；null = 未知/不可回放，不以 null 作为合法常量）
        List<Object> stack = new ArrayList<>();
        boolean lastWasAload0 = false;
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof LabelNode) {
                // 分支汇合/异常边界：操作数栈内容不再可线性确定
                stack.clear();
                lastWasAload0 = false;
                continue;
            }
            if (insn.getOpcode() == -1) continue; // LineNumber/Frame 伪指令
            if (insn instanceof FieldInsnNode f) {
                if (f.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD
                    || f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC) {
                    lastField = f;
                    // 同步槽读：EntityDataAccessor 静态字段（GETSTATIC accessor 基本为 get 消费）
                    if (f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC
                        && f.desc.equals("Lnet/minecraft/network/syncher/EntityDataAccessor;")) {
                        addCandidate(candidates, new StateCandidate(
                            CandidateKind.PERMIT_DATA_ITEM, f.owner, f.name, f.desc, true, null, deathGateOrigin));
                    } else {
                        classifyFieldRead(candidates, f, deathGateOrigin);
                    }
                }
                stack.clear(); // 字段指令消费 receiver/写入值并产生结果，栈形态不再线性可确定
                lastWasAload0 = false;
            } else if (insn instanceof LdcInsnNode ldc) {
                lastConst = ldc.cst instanceof Number || ldc.cst instanceof Boolean || ldc.cst instanceof String
                    ? ldc.cst : null;
                stack.add(lastConst);
                lastWasAload0 = false;
            } else if (insn instanceof IntInsnNode node
                && (node.getOpcode() == org.objectweb.asm.Opcodes.BIPUSH
                    || node.getOpcode() == org.objectweb.asm.Opcodes.SIPUSH)) {
                lastConst = node.operand;
                stack.add(lastConst);
                lastWasAload0 = false;
            } else if (insn instanceof IntInsnNode) {
                stack.clear();
                lastWasAload0 = false;
            } else if (insn instanceof InsnNode n) {
                int op = n.getOpcode();
                if (op >= org.objectweb.asm.Opcodes.ICONST_M1 && op <= org.objectweb.asm.Opcodes.ICONST_5) {
                    lastConst = op - org.objectweb.asm.Opcodes.ICONST_0;
                    stack.add(lastConst);
                } else if (op == org.objectweb.asm.Opcodes.LCONST_0 || op == org.objectweb.asm.Opcodes.LCONST_1) {
                    lastConst = (long) (op - org.objectweb.asm.Opcodes.LCONST_0);
                    stack.add(lastConst);
                } else if (op == org.objectweb.asm.Opcodes.FCONST_0
                    || op == org.objectweb.asm.Opcodes.FCONST_1
                    || op == org.objectweb.asm.Opcodes.FCONST_2) {
                    lastConst = (float) (op - org.objectweb.asm.Opcodes.FCONST_0);
                    stack.add(lastConst);
                } else if (op == org.objectweb.asm.Opcodes.DCONST_0 || op == org.objectweb.asm.Opcodes.DCONST_1) {
                    lastConst = (double) (op - org.objectweb.asm.Opcodes.DCONST_0);
                    stack.add(lastConst);
                } else if (op == org.objectweb.asm.Opcodes.ACONST_NULL) {
                    stack.add(null);
                } else if (op == org.objectweb.asm.Opcodes.NOP) {
                    // 无栈效应
                } else if (op == org.objectweb.asm.Opcodes.FCMPG || op == org.objectweb.asm.Opcodes.FCMPL) {
                    // float 比较：前序 = 字段读 + FCONST_0 → 派生血（isDeadOrDying 型委托 float 比 0）
                    if (lastField != null && Float.valueOf(0.0F).equals(asFloat(lastConst))
                        && lastField.desc.startsWith("F")) {
                        addCandidate(candidates, new StateCandidate(
                            CandidateKind.DERIVED_BLOOD_FIELD, lastField.owner, lastField.name,
                            lastField.desc, lastField.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC, null,
                            deathGateOrigin));
                    }
                    stack.clear();
                } else {
                    // 算术/DUP/POP/转换等：不尝试精确建模，清栈保守拒绝表达式实参
                    stack.clear();
                }
                lastWasAload0 = false;
            } else if (insn instanceof VarInsnNode v) {
                int op = v.getOpcode();
                if (op == org.objectweb.asm.Opcodes.ALOAD || op == org.objectweb.asm.Opcodes.ILOAD
                    || op == org.objectweb.asm.Opcodes.LLOAD || op == org.objectweb.asm.Opcodes.FLOAD
                    || op == org.objectweb.asm.Opcodes.DLOAD) {
                    lastWasAload0 = op == org.objectweb.asm.Opcodes.ALOAD && v.var == 0;
                    stack.add(null); // 局部变量装载：值不在调用点常量可回放范围（除非运行时忽略的 Entity/UUID 位）
                } else {
                    // 写回局部变量/ret：之后从局部装载的值不可由栈顶常量确定
                    stack.clear();
                    lastWasAload0 = false;
                }
            } else if (insn instanceof JumpInsnNode j) {
                // 数值与常量比较（IFGE/IFGT/IFLT/IFLE 单操作数形式：栈顶常量 vs 已存数值的典型编译产物）
                int op = j.getOpcode();
                boolean isIf = op >= org.objectweb.asm.Opcodes.IFEQ && op <= org.objectweb.asm.Opcodes.IF_ACMPNE;
                if (isIf && lastField != null && lastConst != null && lastField.desc.matches("[FID]")) {
                    Float c = asFloat(lastConst);
                    if (c != null) {
                        addCandidate(candidates, new StateCandidate(
                            CandidateKind.PROGRESS_FIELD, lastField.owner, lastField.name, lastField.desc,
                            lastField.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC, c, deathGateOrigin));
                    }
                }
                stack.clear(); // 控制流边界
                lastWasAload0 = false;
            } else if (insn instanceof MethodInsnNode mi) {
                int op = mi.getOpcode();
                if (op == org.objectweb.asm.Opcodes.INVOKESTATIC) {
                    // KILL_TOOL 发现：kill/death/die 语义名 + 非 net.minecraft owner；
                    // despawn/remove 命名收集为降级候选（removalLike=true）——仍参与 GatePlan
                    // 的自杀能力分类，但 GateOracle 不调用（纯移除不是正规死亡）。
                    String lower = mi.name.toLowerCase();
                    boolean removalLike = lower.contains("despawn") || lower.contains("remove");
                    boolean killish = lower.contains("kill") || lower.contains("death") || lower.endsWith("die");
                    if ((killish || removalLike) && !mi.owner.startsWith("net/minecraft")
                        && !mi.owner.startsWith("java/")) {
                        int argCount = Type.getArgumentTypes(mi.desc).length;
                        List<Object> slotArgs = new ArrayList<>(java.util.Collections.nCopies(argCount, null));
                        // JVM 调用前操作数栈自顶向下是最后一个参数→第一个参数；逐位弹出后
                        // 放回参数序（slotArgs[i] 对应第 i 个参数）。缺失位保持 null。
                        for (int i = argCount - 1; i >= 0; i--) {
                            slotArgs.set(i, stack.isEmpty() ? null : stack.remove(stack.size() - 1));
                        }
                        // AUDx-01：slotArgs 允许 null 占位（Entity/UUID 位、非常量表达式），
                        // List.copyOf 对 null 元素必抛 NPE——必须用可容纳 null 的不可变视图。
                        try {
                            killTools.add(new KillToolCandidate(mi.owner, mi.name, mi.desc,
                                Collections.unmodifiableList(new ArrayList<>(slotArgs)), removalLike));
                        } catch (RuntimeException e) {
                            // 候选采集失败只丢失该工具条目，不得打断整类分析
                            DebugLog.probe("[GateOracle] KILL_TOOL 候选采集跳过 {}#{}: {}", mi.owner, mi.name, e.toString());
                        }
                    }
                } else if (op == org.objectweb.asm.Opcodes.INVOKEVIRTUAL && lastWasAload0
                    && !mi.owner.startsWith("net/minecraft")) {
                    // this 委托调用（ALOAD_0 + INVOKEVIRTUAL）：委托方法再走分析（≤2 层）。
                    // 审查修 P3#5：get/is 前缀 getter 也跟进——INVOKEVIRTUAL 返回值消费不暴露
                    // getter 内部的字段读（isDeathSequenceActive() 型封装漏检即此形态），
                    // 深度限制 + 候选去重兜底噪声，GateOracle 侧探针验证不过零退化
                    analyzeDelegate(targetClass, mi, candidates, killTools, depth, deathGateOrigin);
                }
                stack.clear(); // 方法调用消费参数并可能压入返回值：不追踪返回值来源
                lastField = null;
                lastConst = null;
                lastWasAload0 = false;
            } else if (insn instanceof IincInsnNode) {
                // 只改局部变量，无操作数栈效应
            } else {
                // TypeInsnNode/Switch/InvokeDynamic/MultiANewArray 等：清栈保守处理
                stack.clear();
                lastWasAload0 = false;
            }
        }
    }

    /** this 委托方法分析：owner 类解析 + MethodNode 定位（找不到静默跳过——二跳不可达即下界）。
     *  复查修 P2#1：深度检查在此执行（analyzeDelegate↔scanInstructions 相互递归，
     *  原实现只在入口 analyzeOverrider 检查、链上无人拦——getter 跟进放开后互委托环
     *  可无限递归 readClassNode 致 StackOverflowError，Error 不会被沿途 catch(Exception)
     *  捕获，会打断击杀 tick）。 */
    private static void analyzeDelegate(Class<?> targetClass, MethodInsnNode mi,
                                        List<StateCandidate> candidates, List<KillToolCandidate> killTools,
                                        int depth, boolean deathGateOrigin) {
        if (depth + 1 > DELEGATE_DEPTH_LIMIT) return;
        try {
            Class<?> owner = Class.forName(mi.owner.replace('/', '.'), false, targetClass.getClassLoader());
            MethodNode mn = findMethodNode(owner, mi.name, mi.desc);
            if (mn != null) {
                scanInstructions(owner, mn, candidates, killTools, depth + 1, deathGateOrigin);
            }
        } catch (ClassNotFoundException ignored) {
            // 委托 owner 不可达（隔离 classloader 等）——下界语义，静默
        }
    }

    /** GETFIELD/GETSTATIC 普通（非 accessor）字段读的结构分类：Z=PERMIT、F=派生血候选（无比较常量时）/PROGRESS、I/D/J=PROGRESS。
     * 审查修 P3#9：staticField=true 的候选不再生成——GateOracle.resolveInstanceField 对静态
     * 候选恒 null（不可解死条目，每次击杀空转+日志噪声）。
     * <p>
     * <b>已知限制（审查 2026-09 复核，口径已按实测修正）</b>：字段型"进度阈值"域当前
     * <b>零可用候选</b>——{@code GateOracle.deadValueOf} 的 PROGRESS_FIELD 分支取值恒走
     * {@code Field.getFloat}，而该调用按 JDK 字段宽化语义：<b>int/long 字段成功（宽化）</b>、
     * double/装箱 Integer 抛 IllegalArgumentException。于是 D 型候选在取值即 FAIL，
     * 而 <b>I/J 型候选取值成功、却在 {@code writeCandidateValue} 的 {@code setFloat}</b>
     * （收窄恒抛）处被 catch 吞掉 ⇒ <b>写入静默失效，白耗一个等待窗口且已调过 die()</b>。
     * 另注：float 字段被归类为 DERIVED_BLOOD_FIELD，不进 PROGRESS，故"进度阈值只覆盖 float"
     * 的说法也不成立；DataItem 槽型不受影响（走 dataItemDeadValue→progressDeadValue，
     * 已按原值类型回写）。
     * 要真正启用需同步补齐读写两侧的类型分派（deadValueOf 按 f.getType() 取
     * getInt/getLong/getDouble，writeCandidateValue 按字段类型 setInt/setLong/setDouble），
     * 属行为扩张（新增写入面），需先有加密/阈值型 Boss 实弹验证，故本轮只做口径修正、不放开。 */
    private static void classifyFieldRead(List<StateCandidate> candidates, FieldInsnNode f, boolean deathGateOrigin) {
        boolean isStatic = f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC;
        if (isStatic) return;  // 静态许可字段介质不可解（v1 支持实例字段/槽两形态已覆盖已知形态）
        switch (f.desc) {
            case "Z" -> addCandidate(candidates, new StateCandidate(
                CandidateKind.PERMIT_FIELD, f.owner, f.name, f.desc, isStatic, null, deathGateOrigin));
            case "F" -> addCandidate(candidates, new StateCandidate(
                CandidateKind.DERIVED_BLOOD_FIELD, f.owner, f.name, f.desc, isStatic, null, deathGateOrigin));
            case "I", "D", "J" -> addCandidate(candidates, new StateCandidate(
                CandidateKind.PROGRESS_FIELD, f.owner, f.name, f.desc, isStatic, null, deathGateOrigin));
            default -> { }
        }
    }

    /** 去重添加（同 owner+name+kind 不重复）；后到的死亡门来源候选升级先到条目的
     *  deathGateOrigin（v1.4.9.11 二次审验 AUDx-02：普通 getHealth 等覆写先扫到该字段时
     *  条目以 false 入表，isAlive/die 覆写后扫到同一字段被去重丢弃，execCandidates 漏收）。 */
    private static void addCandidate(List<StateCandidate> list, StateCandidate c) {
        for (int i = 0; i < list.size(); i++) {
            StateCandidate ex = list.get(i);
            if (ex.kind == c.kind && ex.owner.equals(c.owner) && ex.name.equals(c.name)) {
                if (!ex.deathGateOrigin && c.deathGateOrigin) {
                    list.set(i, new StateCandidate(ex.kind, ex.owner, ex.name, ex.desc, ex.staticField,
                        ex.compareConst != null ? ex.compareConst : c.compareConst, true));
                }
                return;
            }
        }
        list.add(c);
    }

    private static Float asFloat(Object o) {
        if (o instanceof Integer i) return (float) i;
        if (o instanceof Float fl) return fl;
        if (o instanceof Long l) return (float) l.longValue();
        if (o instanceof Double d) return (float) d.doubleValue();
        return null;
    }

    // ==================== 合成血结构分析（淬魂破盾，2026-08-21 实测驱动） ====================

    /** 合成血分量成员：getHealth 覆写直接读取的 float 存储。 */
    public static final class CompMember {
        /** 声明类 JVM 名。 */
        public final String owner;
        /** 字段名（slot=false）或 accessor 静态字段名（slot=true）。 */
        public final String name;
        /** true = GETSTATIC EntityDataAccessor（DataItem 槽形态）；false = GETFIELD float 实例字段。 */
        public final boolean slot;

        CompMember(String owner, String name, boolean slot) {
            this.owner = owner;
            this.name = name;
            this.slot = slot;
        }

        @Override public boolean equals(Object o) {
            return o instanceof CompMember m && m.owner.equals(owner) && m.name.equals(name);
        }

        @Override public int hashCode() {
            return owner.hashCode() * 31 + name.hashCode();
        }

        @Override public String toString() {
            return (slot ? "槽:" : "字段:") + owner.substring(owner.lastIndexOf('/') + 1) + "#" + name;
        }
    }

    /**
     * 合成血结构信息：分量集合 + 真血分量。结构识别（零名字依赖，混淆免疫）：
     * <ul>
     *   <li><b>分量集合</b> = getHealth 覆写直接读取的 float 字段/槽（合成读数读了谁是分量）；
     *       宽松收集（不严格配对 FADD——复杂表达式里的回血/衰减因子也会入集，
     *       由清零侧的行为验证[读数下降]兜底剔除）</li>
     *   <li><b>真血分量</b> = die / isDeadOrDying 覆写一跳消费字段与分量集合的交集
     *       （死亡判定读谁谁就是真血——Boss 死不死看真血）；交集恰为 1 才定论</li>
     * </ul>
     * 次分量 = 集合 − 真血（护盾/护甲），由淬魂破盾清零。识别失败（无 getHealth 覆写 /
     * 分量 &lt; 2 / 真血无法定论）返回 null，调用方回落名字词根兜底。
     */
    public static final class CompositeInfo {
        final java.util.List<CompMember> components;
        /** die/isDeadOrDying 消费交集（或名字主次）定论的真血分量；null = 未定论。 */
        public final CompMember primary;
        /** 预计算次分量集合（护盾类）。liveness 定论=集合−真血（实锤可信）；名字定论=盾词根成员
         *  （真血组的其余成员[如真血槽]不进次集合——磨血语境"清盾"不得清真血）。 */
        private final java.util.List<CompMember> secondaries;

        CompositeInfo(java.util.List<CompMember> components, CompMember primary,
                      java.util.List<CompMember> secondaries) {
            this.components = components;
            this.primary = primary;
            this.secondaries = secondaries;
        }

        /** 次分量集合（护盾类）；真血未定论时为空（调用方回落名字级扫描）。 */
        public java.util.List<CompMember> secondaries() {
            return secondaries;
        }
    }

    private static final Map<Class<?>, CompositeInfo> COMPOSITE = new ConcurrentHashMap<>();

    /** 结构分析失败哨兵（computeIfAbsent 不缓存 null——失败结论也要 per-class 终身缓存，防每刀重扫 ASM）。 */
    private static final Set<Class<?>> COMPOSITE_SCANNED = ConcurrentHashMap.newKeySet();

    /**
     * 合成血结构分析入口（per-class 缓存，失败结论同样缓存；识别失败返回 null，
     * 调用方回落名字词根兜底）。
     */
    public static CompositeInfo analyzeComposite(LivingEntity target) {
        Class<?> cls = target.getClass();
        CompositeInfo info = COMPOSITE.get(cls);
        if (info != null) return info;
        if (COMPOSITE_SCANNED.contains(cls)) return null;
        info = scanComposite(cls);
        COMPOSITE_SCANNED.add(cls);
        if (info != null) COMPOSITE.put(cls, info);
        return info;
    }

    private static CompositeInfo scanComposite(Class<?> cls) {
        try {
            // ① getHealth 覆写（m_21223_/getHealth ()F）——类链 LivingEntity 前
            java.lang.reflect.Method getter = findOverriderMethod(cls, "m_21223_", "getHealth", "()F");
            if (getter == null) return null;
            MethodNode mn = findMethodNode(getter.getDeclaringClass(), getter.getName(), methodDesc(getter));
            if (mn == null) return null;
            // 分量集合：覆写体内 GETFIELD float（desc F）+ GETSTATIC EntityDataAccessor
            java.util.List<CompMember> components = new java.util.ArrayList<>();
            for (AbstractInsnNode insn : mn.instructions) {
                if (insn instanceof FieldInsnNode f) {
                    if (f.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD && "F".equals(f.desc)) {
                        addComp(components, new CompMember(f.owner, f.name, false));
                    } else if (f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC
                        && f.desc.equals("Lnet/minecraft/network/syncher/EntityDataAccessor;")) {
                        addComp(components, new CompMember(f.owner, f.name, true));
                    }
                }
            }
            if (components.size() < 2) return null;
            // ② 真血分量：die / isDeadOrDying 覆写一跳消费字段与分量集合的交集（恰 1 定论）
            java.util.Set<CompMember> livenessReads = new java.util.HashSet<>();
            collectLivenessReads(cls, "m_6667_", "die",
                "(Lnet/minecraft/world/damagesource/DamageSource;)V", livenessReads);
            collectLivenessReads(cls, "m_21224_", "isDeadOrDying", "()Z", livenessReads);
            livenessReads.retainAll(components);
            CompMember primary = livenessReads.size() == 1 ? livenessReads.iterator().next() : null;
            String how = primary != null ? "liveness交集" : null;
            // 名字级主次 fallback（2026-08-21 三轮实测：太阳神使 die/isDeadOrDying 与两分量交集非唯一，
            // liveness 判定失灵）——结构集合内用词根分辨主次：结构已保证候选确实是分量
            // （getHealth 覆写亲读，不会误中无关字段），名字只判谁是盾谁是血，低风险
            if (primary == null) {
                primary = resolvePrimaryByName(components);
                how = primary != null ? "名字主次" : null;
            }
            if (primary == null) {
                DebugLog.probe("[合成血分析] {} 分量={} 真血未定论（liveness 交集 {} 个，名字启发未分辨——注入不发生，清盾仍走名字级）",
                    cls.getSimpleName(), components, livenessReads.size());
                return new CompositeInfo(java.util.List.copyOf(components), null, java.util.List.of());
            }
            // 次集合：liveness 定论=集合−真血；名字定论=盾词根成员（真血组其余成员不清——磨血语境保护）
            java.util.List<CompMember> secs = new java.util.ArrayList<>("liveness交集".equals(how)
                ? components
                : components.stream()
                    .filter(c -> com.ayin90723.adventure_power.util.probe.MultiStoreWriter.isShieldName(c.name))
                    .toList());
            secs.remove(primary);
            DebugLog.probe("[合成血分析] {} 分量={} 真血={}（{}）次分量={}",
                cls.getSimpleName(), components, primary, how, secs);
            return new CompositeInfo(java.util.List.copyOf(components), primary, java.util.List.copyOf(secs));
        } catch (Exception e) {
            DebugLog.probe("[合成血分析] {} 结构分析异常: {}", cls.getSimpleName(), e.toString());
            return null;
        }
    }

    /** 健康词根（真血侧判定，与盾词根互补；仅作主次分辨用——集合成员资格由结构保证）。 */
    private static final String[] BLOOD_WORDS = {"health", "true", "hp", "body", "blood", "life"};

    /**
     * 名字级主次判定（liveness 交集失灵的 fallback）：分量集合内分辨真血。
     * ① 恰 2 分量且盾词根恰 1 → 另一个即真血；② 健康词根（非盾）恰 1 → 它是真血；
     * 都不唯一返回 null（保守——注入不发生，清盾侧名字级仍可工作）。
     */
    private static CompMember resolvePrimaryByName(java.util.List<CompMember> components) {
        java.util.List<CompMember> nonShields = components.stream()
            .filter(c -> !com.ayin90723.adventure_power.util.probe.MultiStoreWriter.isShieldName(c.name)).toList();
        if (nonShields.isEmpty()) return null;
        // 非盾组恰 1 → 它是真血（两分量经典形态）
        if (nonShields.size() == 1) return nonShields.get(0);
        // 非盾组多个（槽+字段双轨形态，如 [槽:DATA_CUSTOM_HEALTH, 字段:trueHealth]）：
        // 健康词根命中唯一 → 它；否则组内唯一字段形态成员 → 注入用（槽形态由槽插针天然覆盖）
        java.util.List<CompMember> bloods = nonShields.stream()
            .filter(c -> {
                String n = c.name.toLowerCase();
                for (String w : BLOOD_WORDS) {
                    if (n.contains(w)) return true;
                }
                return false;
            }).toList();
        if (bloods.size() == 1) return bloods.get(0);
        java.util.List<CompMember> fields = nonShields.stream().filter(c -> !c.slot).toList();
        return fields.size() == 1 ? fields.get(0) : null;
    }

    /** 在类链（LivingEntity 前）定位覆写方法的反射 Method（SRG/dev 双名 + desc 匹配；找不到返回 null）。 */
    private static java.lang.reflect.Method findOverriderMethod(Class<?> cls, String srgName,
                                                                String devName, String desc) {
        for (Class<?> c = cls; c != null && c != Object.class
            && c != net.minecraft.world.entity.LivingEntity.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if ((m.getName().equals(srgName) || m.getName().equals(devName))
                    && methodDesc(m).equals(desc)) {
                    return m;
                }
            }
        }
        return null;
    }

    /** 定位 liveness 覆写并把方法体内的 float 字段/槽读收集进 out（一跳内的直接读，v1 不追委托）。 */
    private static void collectLivenessReads(Class<?> cls, String srgName, String devName,
                                             String desc, java.util.Set<CompMember> out) {
        java.lang.reflect.Method m = findOverriderMethod(cls, srgName, devName, desc);
        if (m == null) return;
        MethodNode mn = findMethodNode(m.getDeclaringClass(), m.getName(), methodDesc(m));
        if (mn == null) return;
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn instanceof FieldInsnNode f) {
                if (f.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD && "F".equals(f.desc)) {
                    out.add(new CompMember(f.owner, f.name, false));
                } else if (f.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC
                    && f.desc.equals("Lnet/minecraft/network/syncher/EntityDataAccessor;")) {
                    out.add(new CompMember(f.owner, f.name, true));
                }
            }
        }
    }

    private static void addComp(java.util.List<CompMember> list, CompMember c) {
        if (!list.contains(c)) list.add(c);
    }

    /** 级联失效清空（GateOracle 调用；分析结论随类终身有效，仅击杀方案作废）。 */
    public static void invalidate() {
        PLANS.values().forEach(p -> p.resolved = null);
    }

    /** 测试/调试：清空全部 per-class 分析缓存。 */
    static void clearAll() {
        PLANS.clear();
    }

    // ==================== v1.4.9 第三部分：死亡判据钥匙（静态 codec 识别） ====================

    /**
     * 死亡判据钥匙识别结果：位打包判据字段的 encoder/decoder 配对。
     *
     * @param field      判据字段（this 的实例字段——{@code isDeadOrDying/isAlive} 覆写体内的
     *                   {@code ALOAD_0; GETFIELD} 供给）
     * @param encoder    静态编码方法 {@code (Z)T}（boolean → 打包值）
     * @param decoder    静态解码方法 {@code (T)Z}（打包值 → boolean）
     * @param deathValue 使判据翻死的 boolean 值：isDeadOrDying 覆写 → true、isAlive 覆写 → false
     */
    public static final class DeathKeyRecord {
        public final java.lang.reflect.Field field;
        public final java.lang.reflect.Method encoder;
        public final java.lang.reflect.Method decoder;
        public final boolean deathValue;

        DeathKeyRecord(java.lang.reflect.Field field, java.lang.reflect.Method encoder,
                       java.lang.reflect.Method decoder, boolean deathValue) {
            this.field = field;
            this.encoder = encoder;
            this.decoder = decoder;
            this.deathValue = deathValue;
        }

        @Override public String toString() {
            return "DeathKey[" + field.getDeclaringClass().getSimpleName() + "#" + field.getName()
                + " deathValue=" + deathValue + "]";
        }
    }

    /** 无钥匙哨兵（computeIfAbsent 不缓存 null——失败结论也要 per-class 终身缓存防每刀重扫）。 */
    private static final DeathKeyRecord NO_GATE =
        new DeathKeyRecord(null, null, null, false);

    private static final Map<Class<?>, DeathKeyRecord> DEATH_KEYS = new ConcurrentHashMap<>();

    /**
     * 死亡判据钥匙静态识别（per-class 缓存，无命中缓存 NO_GATE 哨兵）。
     * <p>
     * 对目标类沿父类链（LivingEntity 前）找 {@code isDeadOrDying}/{@code isAlive} 覆写的
     * 实际声明属主，读方法体扫描 codec 模式：
     * <pre>ALOAD_0; GETFIELD this.f → INVOKESTATIC C.decoder(LT;)Z</pre>
     * 字段供给检查：INVOKESTATIC 前 8 条指令内存在 GETFIELD 且其 receiver 为 ALOAD_0
     * （this 的字段，防误配局部变量）；encoder 配对：decoder 所属类 C 中找静态
     * {@code (Z)T}（参数 boolean、返回类型与字段类型一致）——codec 类惯例成对出现。
     * <p>
     * readClassNode 走 JVM 快照真身优先（外部先例从 classloader 读拿不到对方 javaagent
     * redefine 后形态，我方快照可得——本项相对先例的增强）。
     * <p>
     * <b>已知限制（只覆盖静态 codec）</b>：实例方法形态（{@code this.field.isDead()}——
     * INVOKEVIRTUAL 落在字段对象上）与 getter 供给形态（{@code C.decoder(this.getPacked())}
     * ——参数来自方法调用而非 GETFIELD）扫不到，走 NO_GATE 直通原行为学梯。
     * <p>
     * 审查修 P1-1：scanDeathGate 未命中路径返回 null（非异常路径不经过 NO_GATE 分支），
     * put 前必须归一为 NO_GATE 哨兵——ConcurrentHashMap 不允许 null 值，裸 put null 会抛
     * NPE 上抛至 GateOracle.tryOpen 整体短路（整梯被跳过=零退化承诺被打破）与
     * NumericInverter.collectExcluded 每刀 NPE+缓存永不写入（每刀全量重扫）。
     */
    public static DeathKeyRecord analyzeDeathGate(Class<?> cls) {
        DeathKeyRecord cached = DEATH_KEYS.get(cls);
        if (cached != null) return cached == NO_GATE ? null : cached;
        DeathKeyRecord scanned = scanDeathGate(cls);
        DEATH_KEYS.put(cls, scanned == null ? NO_GATE : scanned);
        return scanned == NO_GATE ? null : scanned;
    }

    private static DeathKeyRecord scanDeathGate(Class<?> cls) {
        try {
            DeathKeyRecord r = scanDeathGateFor(cls, "m_21224_", "isDeadOrDying", true);
            if (r != null) return r;
            return scanDeathGateFor(cls, "m_6084_", "isAlive", false);
        } catch (Exception e) {
            DebugLog.probe("[GateOracle] 死亡钥匙扫描异常 {}: {}", cls.getSimpleName(), e.toString());
            return NO_GATE;
        }
    }

    /** 单 liveness 方法的属主定位 + 方法体扫描（属主解析沿用阶段一 Overrider 的声明类记录式遍历）。 */
    private static DeathKeyRecord scanDeathGateFor(Class<?> cls, String srg, String dev, boolean deathValue) {
        for (Class<?> c = cls; c != null && c != Object.class && c != net.minecraft.world.entity.LivingEntity.class;
             c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if ((m.getName().equals(srg) || m.getName().equals(dev)) && "()Z".equals(methodDesc(m))) {
                    MethodNode mn = findMethodNode(c, m.getName(), "()Z");
                    if (mn == null) continue;
                    DeathKeyRecord r = matchCodecPattern(c, mn, deathValue);
                    if (r != null) return r;
                }
            }
        }
        return null;
    }

    /**
     * codec 模式匹配：最近供给槽线性追踪（与 scanInstructions 同风格）——
     * {@code ALOAD_0; GETFIELD}（相邻=GETFIELD 的 receiver 是 this）记为供给，
     * 8 条指令窗口内的 {@code INVOKESTATIC (LT;)Z}（单参引用型、boolean 返回、非
     * java/net.minecraft owner）为 decoder 候选，encoder 配对解析成功即命中。
     * <p>
     * 复查修 P2-2：Label/LineNumber/Frame 伪指令（getOpcode()==-1）跳过——既不重置
     * 供给槽也不计入窗口索引（字段访问跨行/行号节点夹在 ALOAD_0 与 GETFIELD 之间的
     * 常见编译形态不漏配；窗口只数真实指令）。复查修 P3-1：任何方法调用（不只
     * INVOKESTATIC）都消费栈，统一清供给槽。
     * <p>
     * P2-5 已知权衡：仅方法调用清供给槽——ISTORE/FSTORE/ALOAD n≠0/PUTFIELD/算术等
     * 其他栈消费指令不清（GETFIELD 供给值被取走后槽仍存活，8 指令窗口内可误配过期
     * 供给）。三层防线（decoder 名+desc 精确定位 → 字段类型==codec 参数类型一致 →
     * unlockDeathGateWith 读回验证硬门槛）使误配概率低；且 decoder 参数经局部变量
     * 装载（ISTORE 后 ALOAD 1）的编译形态恰依赖"供给槽在 ISTORE 后仍存活"才可命中——
     * 一收紧就漏配该形态，保持现状是两端权衡后的选择。
     */
    private static DeathKeyRecord matchCodecPattern(Class<?> declaring, MethodNode mn, boolean deathValue) {
        boolean prevWasAload0 = false;
        FieldInsnNode suppliedField = null;
        int suppliedFieldIdx = -1;
        int i = 0;
        for (AbstractInsnNode insn : mn.instructions) {
            if (insn.getOpcode() == -1) {
                continue;  // 伪指令（Label/LineNumber/Frame）：不重置供给槽、不计数
            }
            if (insn instanceof VarInsnNode v && v.getOpcode() == org.objectweb.asm.Opcodes.ALOAD && v.var == 0) {
                prevWasAload0 = true;
            } else if (insn instanceof FieldInsnNode f
                && f.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD && prevWasAload0) {
                suppliedField = f;
                suppliedFieldIdx = i;
                prevWasAload0 = false;
            } else if (insn instanceof MethodInsnNode mi) {
                if (mi.getOpcode() == org.objectweb.asm.Opcodes.INVOKESTATIC
                    && suppliedField != null && i - suppliedFieldIdx <= 8
                    && mi.desc.endsWith(")Z") && singleRefParamDesc(mi.desc)
                    && !mi.owner.startsWith("java/") && !mi.owner.startsWith("net/minecraft")) {
                    DeathKeyRecord r = resolveCodec(declaring, mi, suppliedField, deathValue);
                    if (r != null) return r;
                }
                // 一切方法调用都消费栈——供给槽失效
                suppliedField = null;
                prevWasAload0 = false;
            } else {
                prevWasAload0 = false;
            }
            i++;
        }
        return null;
    }

    /** decoder desc 的单参数为引用类型（L...; 形态）判定。 */
    private static boolean singleRefParamDesc(String desc) {
        int paren = desc.indexOf(')');
        if (paren < 0 || !desc.startsWith("(L", 0)) return false;
        int semi = desc.indexOf(';', 1);
        return semi == paren - 1;
    }

    /** decoder/encoder/字段三件反射解析与类型配对（任一失败返回 null——读回验证是运行时硬门槛）。 */
    private static DeathKeyRecord resolveCodec(Class<?> rootClass, MethodInsnNode decoderCall,
                                               FieldInsnNode fieldInsn, boolean deathValue) {
        try {
            Class<?> codecClass = Class.forName(decoderCall.owner.replace('/', '.'), false,
                rootClass.getClassLoader());
            // decoder：静态 (LT;)Z（名字+desc 精确定位）
            Method decoder = null;
            for (java.lang.reflect.Method m : codecClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) && m.getName().equals(decoderCall.name)
                    && methodDesc(m).equals(decoderCall.desc)) {
                    decoder = m;
                    break;
                }
            }
            if (decoder == null) return null;
            Class<?> paramType = decoder.getParameterTypes()[0];
            // encoder：decoder 所属类中的静态 (Z)T——boolean 参数、返回类型与 decoder 参数一致。
            // 审查修 P3-6：同类存在多个同签名静态方法时反射遍历顺序无保证——词根启发
            //（pack/encode/to/write）优先命中惯例命名；全部落选仍取遍历序首个（读回验证
            // 是最终兜底——encode 错方向会在写后立即被 decoder 读回拦截回滚）
            Method encoder = null;
            Method encoderFallback = null;
            for (java.lang.reflect.Method m : codecClass.getDeclaredMethods()) {
                Class<?>[] ps = m.getParameterTypes();
                if (Modifier.isStatic(m.getModifiers()) && ps.length == 1
                    && ps[0] == boolean.class && m.getReturnType() == paramType) {
                    if (encoderFallback == null) encoderFallback = m;
                    String n = m.getName().toLowerCase();
                    if (n.contains("pack") || n.contains("encode") || n.startsWith("to")
                        || n.contains("write")) {
                        encoder = m;
                        break;
                    }
                }
            }
            if (encoder == null) encoder = encoderFallback;
            if (encoder == null) return null;
            // 字段解析：fieldInsn.owner/name 沿目标类链按名匹配（hidden class 场景——
            // 复查修 P3-2：字节码 owner 是剥离 /0x 后缀的原始类名，链比较同款剥离，
            // 与 readClassNode 口径一致，否则 hidden 目标（本末起源系）钥匙字段必解析失败）；
            // 字段类型必须与 codec 参数类型一致（配对约束）。
            // v1.4.9.5：类链侧剥离收束 jvmNameStripHidden（此前双双向内部名 indexOf('/')
            // 剥到包首段，owner 闸形同虚设）；字节码 owner 本就是原始内部名不再剥离；
            // owner 精确命中即 break（防链上同名遮蔽把 field 覆盖为父类声明）
            java.lang.reflect.Field field = null;
            String ownerJvm = fieldInsn.owner;
            for (Class<?> c = rootClass; c != null && c != Object.class; c = c.getSuperclass()) {
                if (!jvmNameStripHidden(c).equals(ownerJvm)) continue;
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(fieldInsn.name);
                    if (f.getType() == paramType && !Modifier.isStatic(f.getModifiers())) {
                        field = f;
                        break;
                    }
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (field == null) return null;
            field.setAccessible(true);
            encoder.setAccessible(true);
            decoder.setAccessible(true);
            DebugLog.probe("[GateOracle] {} 死亡钥匙命中：{}#{} codec={} (deathValue={})",
                rootClass.getSimpleName(), field.getDeclaringClass().getSimpleName(), field.getName(),
                codecClass.getSimpleName(), deathValue);
            return new DeathKeyRecord(field, encoder, decoder, deathValue);
        } catch (Exception e) {
            return null;
        }
    }
}
