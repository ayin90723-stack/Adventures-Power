package com.ayin90723.adventure_power.util.probe;

import com.ayin90723.adventure_power.config.ModConfig;
import com.ayin90723.adventure_power.util.DebugLog;
import com.ayin90723.adventure_power.util.HealthUtil;
import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L4 广义写路径探针（设计文档 {@code docs/quench-upgrade-proposal.md} §2/§5）。
 * <p>
 * 定位：L1 的行为学广义化——不按名字/位置找存储，而是<b>按行为找写路径</b>：
 * 扫描"实体类 ∪ 图可达 holder（限深 3）"上签名吃一个数值参数（可带身份校验
 * 第二参）的方法，调用探针后验证 getHealth 联动。覆盖 L1/L2/L3 摸不到的形态：
 * 加密存血（写入方法即加密入口，选择密文——让它自己加密斩杀值）、双字段校验型
 * （官方写方法同时更新 health+checksum）、不变量维护型、身份校验型
 * （写入口第二参校验写入者，如 bmSetHealth(float, Object)——探针/攻击统一传
 * target 自身过 zhis==this）。
 * <p>
 * 方法探针协议（不变量③⑥，文档 §5）：
 * <ul>
 *   <li><b>探针值规则</b>：名字含 set → setter 假设传 {@code m(reading−ε)}
 *       （若真是 setter 则扰动小）；damage/deal → delta 假设传 {@code m(ε)}；
 *       名字无假设 → 一律 {@code m(ε)} 按 delta 假设（四象限钳位：最坏抬升 ≤ ε，
 *       heal 型残余 +ε 有界无害）。</li>
 *   <li><b>形状分类</b>：调用 m(x) 后 health≈x → setter 语义；health≈reading−x →
 *       delta 语义（攻击=平凡的 {@code m(当前读数)}）；都不匹配 → 拒绝（顺手挡掉
 *       单位歧义型），失败分类不浪费。</li>
 *   <li><b>setter 二次确认</b>：防 setMaxHealth 型误分类（m(ε) 后血量被钳到 ε，
 *       形状恰似 setter；攻击 m(0) 会把 holder 自定义 max 打 0 喂 NaN）——第二探针
 *       验证"血量跟踪新值而非钳位不动"。</li>
 *   <li><b>有界瞬时扰动窗口</b>：setter 型 m(ε) 瞬设为 ε 是与字段探针的本质差异、
 *       非 bug——主线程同调用栈（不变量④），目标 tick 相位检测无观测窗口，
 *       仅写路径方法内部逻辑可能观测（明示接受的残余风险）。</li>
 *   <li><b>探测残余</b>：setter 单向锁还原失败=残血 ε、delta 扣 ε，均朝血量下降
 *       方向，无害。</li>
 * </ul>
 * 签名闸（不变量⑥副作用闸）：单参 float|double 或双参 (float|double, Object/Entity
 * 身份校验型) → 返回 void|boolean|数值；int 参数不进（单位歧义放大器）；getter
 * （get/is 前缀）与语义黑名单（heal/restore/regen/phase/stage/level/tier/mode/state
 * ——攻击无意义或副作用型）跳过。
 * 作用域：实体模组类链（net.minecraft 层级原版单参方法不扫）+ 图可达非
 * net.minecraft holder。
 * <p>
 * <b>已知损失（实体边界剪枝，2026-09 审查补）</b>：{@code probeOwners} 遇到任何
 * {@code Entity != target} 即剪枝（与 {@code NumericInverter.collectCells} 同款纪律），
 * 代价是"目标经**其他实体**间接持有血量存储"的 exotic 组合不再可见（minion/controller/
 * 弹射物持有型）。此为该剪枝换取的作用域安全性的明示取舍——L2（{@code HealthUtil.probeGraph}，
 * 无实体剪枝、以值闸驱动）仍覆盖"关联实体 + 线性镜像"子形态，故实际损失仅"关联实体 +
 * 必须经方法调用写入"这一类。改回不剪枝会在实体图上对非目标实体反射调用其写方法。
 * <p>
 * L4-B 已知明文恢复（加密容器定位+密钥推算）<b>未实施</b>：密文容器定位依赖
 * 真实对手样本指纹，无样本即盲写（误判字段会破坏对方非血量数据）——按
 * 真实对手驱动原则，等第一个加密存血 Boss 再建。
 */
final class L4MethodProbe {

    private L4MethodProbe() {
    }

    // ==================== 缓存 ====================

    /** L4 正缓存（per-entity 弱 key）：命中方法 + owner 路径链 + 语义。 */
    private static final Map<LivingEntity, CachedPath> PATH_CACHE =
        Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** L4 负缓存（per-class）：本类全图无可用写路径，跳过整个扫描；级联失效时清空。 */
    private static final Set<Class<?>> NO_PATH = ConcurrentHashMap.newKeySet();

    /** L4 超预算退避（per-class，子代理审查修）：巨图实体中止后退避封存，级联失效时清空重试（同 L2 GRAPH_OVERWHELMED）。 */
    private static final Set<Class<?>> OVERWHELMED = ConcurrentHashMap.newKeySet();

    private static final class CachedPath {
        /** owner 路径链（Field=对象字段；其余=Map key / Collection index，同 HealthUtil.WritePath 语义）。 */
        final List<Object> steps;
        final Method method;
        /** 1=setter；2=delta；3=反向承伤 setter（见 {@link #probeOne}）。 */
        final int semantics;

        CachedPath(List<Object> steps, Method method, int semantics) {
            this.steps = steps;
            this.method = method;
            this.semantics = semantics;
        }
    }

    /** L4 负缓存级联清空入口（BloodWriteEngine 调用）。 */
    static void invalidateNegativeCache() {
        NO_PATH.clear();
        OVERWHELMED.clear();
    }

    // ==================== 主入口 ====================

    /** strike 三态（审查修 v1.4.9.11 P2-06/ENG-07）：瞬态异常与"确认无路径"必须区分。 */
    static final int STRIKE_NO_PATH = 0;
    static final int STRIKE_HIT = 1;
    /** 扫描期瞬态异常（CME/反射失败/代理类等）：不落 NO_PATH 负缓存，且调用方不得置 exhausted，下次可重试。 */
    static final int STRIKE_TRANSIENT_ERROR = 2;

    /**
     * L4 攻击入口：缓存命中直接按语义攻击；未命中全图扫描候选方法并走探针协议。
     *
     * @param writeValue 攻击目标血量：淬魂传"读数−本次伤害"（磨血）；影杀处决传 0（归零）
     * @return {@link #STRIKE_HIT}=已按确认语义写入攻击值；{@link #STRIKE_NO_PATH}=扫完确认无可用
     *         写路径（或命中缓存后确认失效且本轮无路径）；{@link #STRIKE_TRANSIENT_ERROR}=扫描期
     *         瞬态异常（不写负缓存，调用方不得据本轮后续失败置 exhausted）
     */
    static int strike(LivingEntity target, float writeValue) {
        // 正缓存快路径：解析 owner → 按语义攻击 + 写后联动验证（子代理审查修：方法调用
        // 副作用面大，无验证的缓存命中在目标换存储/方法加守卫后静默空转且无失效信号——
        // 与 L1 写后验证对齐）；解析/调用/验证失败视为漂移作废重扫
        CachedPath cached = PATH_CACHE.get(target);
        if (cached != null) {
            Object owner = resolveOwner(target, cached.steps);
            if (owner != null && attack(target, owner, cached.method, cached.semantics, writeValue)) {
                return STRIKE_HIT;
            }
            PATH_CACHE.remove(target);
            BloodWriteEngine.onPositiveCacheDrift();
        }
        if (NO_PATH.contains(target.getClass())) return STRIKE_NO_PATH;

        // 超预算退避 tombstone（子代理审查修）：巨图实体每次命中重付 20 万对象遍历无封存，
        // 与 L2 GRAPH_OVERWHELMED 同生命周期（级联失效清空重试）
        if (OVERWHELMED.contains(target.getClass())) {
            DebugLog.probe("[L4] {} 对象图超预算退避中，跳过本轮流扫", target.getClass().getSimpleName());
            return STRIKE_NO_PATH;
        }

        try {
            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            List<Object> path = new ArrayList<>();
            int result = probeOwners(target, target, 0, visited, path, writeValue);
            if (result == OWNER_HIT) {
                return STRIKE_HIT;
            }
            if (result == OWNER_ABORTED) {
                OVERWHELMED.add(target.getClass());
                DebugLog.probe("[L4] {} 对象图超预算（{} 对象），退避封存本类（级联失效时清空重试）",
                    target.getClass().getSimpleName(), visited.size());
                return STRIKE_NO_PATH;
            }
        } catch (Exception e) {
            // 审查修 v1.4.9.10/v1.4.9.11：异常是"本轮失败"而非"该类无写路径"——不落负缓存，
            // 并以三态 TRANSIENT 返回让 BloodWriteEngine 本轮不置 exhausted，否则一次瞬态异常
            // （CME/反射失败/代理类）永久跳过 L4
            DebugLog.probe("[L4] 扫描瞬态异常（不封存本类，下次可重试）: {}", e.toString());
            return STRIKE_TRANSIENT_ERROR;
        }
        NO_PATH.add(target.getClass());
        return STRIKE_NO_PATH;
    }

    /**
     * 按语义落攻击值（v1.4.2 三态）：
     * setter（1）→ m(writeValue)；
     * delta（2）→ m(读数 − writeValue)；
     * 反向承伤 setter（3）→ m(maxHealth − writeValue)（累计写满=处决 writeValue 0 → m(maxHealth)；
     * 磨血 writeValue=读数−伤害 → m(maxHealth−读数+伤害)=m(累计+伤害)）。
     * 读数口径与探针一致（裸 getHealth/getMaxHealth）。
     * <p>
     * 写后联动验证（子代理审查修）：调用后按语义校验 getHealth 接近期望值
     * （容差 driftTol，覆盖目标换存储/方法内部守卫的漂移），失败返回 false 触发缓存作废重扫。
     */
    private static boolean attack(LivingEntity target, Object owner, Method method,
                                  int semantics, float writeValue) {
        try {
            float arg;
            float expected;
            switch (semantics) {
                case 1:
                    arg = writeValue;
                    expected = writeValue;
                    break;
                case 3:
                    arg = target.getMaxHealth() - writeValue;
                    expected = writeValue;
                    break;
                default:
                    float damage = target.getHealth() - writeValue;
                    arg = damage;
                    expected = writeValue;
                    break;
            }
            method.invoke(owner, invokerArgs(method, target, arg));
            float after = target.getHealth();
            float eps = ProbeScales.epsilon(Math.max(after, 0.0F));
            return Math.abs(after - expected) <= ProbeScales.driftTolerance(eps);
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== 对象图遍历 + 方法探针 ====================

    /** L4 holder 遍历深度上限（实体→字段→holder 约 2~3 跳，文档 §2 作用域闸）。 */
    private static final int HOLDER_DEPTH_LIMIT = 3;

    /** probeOwners 结果：0=扫完未命中；1=命中；2=超预算中止（不记负缓存）。 */
    private static final int OWNER_HIT = 1;
    private static final int OWNER_ABORTED = 2;

    /**
     * 递归遍历：对每个可达对象（含实体自身）扫描其模组类链上的候选方法并走探针协议；
     * 未命中则递归引用字段（同 HealthUtil.probeGraph 的边界与防环，深度更浅）。
     * 访问对象数超过 {@code quench_graph_budget} 时中止（浅层巨图防卡顿，同 L2 预算）。
     */
    private static int probeOwners(LivingEntity target, Object obj, int depth,
                                   Set<Object> visited, List<Object> path, float writeValue) {
        if (obj == null || depth > HOLDER_DEPTH_LIMIT) return 0;
        if (obj instanceof Class<?> || obj instanceof Thread || obj instanceof ClassLoader) return 0;
        if (obj instanceof net.minecraft.world.level.Level) return 0;
        if (obj instanceof net.minecraft.core.Registry) return 0;
        // 审查修 P1（实体边界剪枝）：与 NumericInverter.collectCells 同款纪律——实体图里
        // 持有其他实体（minion/owner/controller/弹射物）时，L4 会对"非目标实体"反射调用其
        // 写方法，而探针验证只看 target.getHealth()（不联动即拒），被误伤的实体上留下残余写入。
        // 根调用传 target 自身，`e != target` 天然放行
        if (obj instanceof net.minecraft.world.entity.Entity e && e != target) return 0;
        if (!visited.add(obj)) return 0;
        if (visited.size() > ModConfig.QUENCH_GRAPH_BUDGET.get()) return OWNER_ABORTED;
        if (probeMethods(target, obj, path, writeValue)) {
            return OWNER_HIT;
        }
        // 递归引用字段（Map 值 / Collection 元素 / 普通对象字段）
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (ft.isPrimitive() || ft == String.class || ft.isEnum() || ft.isArray()) continue;
                try {
                    f.setAccessible(true);
                    Object child = f.get(obj);
                    if (child == null) continue;
                    if (child instanceof Map<?, ?> m) {
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            path.add(f);
                            // 审查修 P2（弱引用化）：PATH_CACHE 是 WeakHashMap<实体, CachedPath>，
                            // 若 CachedPath.steps 强引用实体 key，条目恒可达、弱引用永不过期 →
                            // 每命中泄漏一份 CachedPath（含整条路径 + 实体）。与 HealthUtil.WritePath
                            // 的既有纪律一致（那里注释明确点出"每命中泄漏一整棵实体对象图"）
                            Object stepKey = e.getKey();
                            path.add(stepKey instanceof net.minecraft.world.entity.Entity
                                ? new java.lang.ref.WeakReference<>(stepKey) : stepKey);
                            int r = probeOwners(target, e.getValue(), depth + 1, visited, path, writeValue);
                            path.remove(path.size() - 1);
                            path.remove(path.size() - 1);
                            if (r != 0) return r;
                        }
                    } else if (child instanceof java.util.Collection<?> col) {
                        int idx = 0;
                        for (Object v : col) {
                            path.add(f);
                            path.add(idx);
                            int r = probeOwners(target, v, depth + 1, visited, path, writeValue);
                            path.remove(path.size() - 1);
                            path.remove(path.size() - 1);
                            if (r != 0) return r;
                            idx++;
                        }
                    } else {
                        path.add(f);
                        int r = probeOwners(target, child, depth + 1, visited, path, writeValue);
                        path.remove(path.size() - 1);
                        if (r != 0) return r;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return 0;
    }

    /** 语义黑名单：攻击无意义（heal 系）或副作用型（phase/stage 等状态机）。 */
    private static final String[] NAME_BLACKLIST = {
        "heal", "restore", "regen", "phase", "stage", "level", "tier", "mode", "state"
    };

    /** 扫描对象模组类链上的候选方法并逐个走探针协议；命中写入攻击值并缓存。 */
    private static boolean probeMethods(LivingEntity target, Object owner, List<Object> path, float writeValue) {
        for (Class<?> c = owner.getClass(); c != null && c != Object.class && isModClass(c); c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!isCandidate(m)) continue;
                int semantics = probeOne(target, owner, m);
                if (semantics != 0) {
                    // 命中：按语义落攻击值并缓存（per-entity 弱 key，路径链克隆）
                    if (attack(target, owner, m, semantics, writeValue)) {
                        PATH_CACHE.put(target, new CachedPath(new ArrayList<>(path), m, semantics));
                        NO_PATH.remove(target.getClass());
                        DebugLog.probe("[L4] 写路径命中 {}#{}（语义={}, 写入={})",
                            c.getSimpleName(), m.getName(),
                            semantics == 1 ? "setter" : semantics == 3 ? "反向setter" : "delta", writeValue);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 签名闸 + 名字闸：单参 float|double 或双参 (float|double, Object/Entity) → void|boolean|数值；getter 与黑名单跳过。 */
    private static boolean isCandidate(Method m) {
        if (Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) return false;
        Class<?>[] p = m.getParameterTypes();
        boolean numeric = p.length > 0 && (p[0] == float.class || p[0] == double.class);
        boolean single = p.length == 1 && numeric;
        // 双参身份校验型（v1.4.3 预先，本末起源 bmSetHealth(float, Object) 实证形态）：
        // 第二参 = Object 或 Entity 子类——探针/攻击统一传 target 自身过 zhis==this 校验；
        // 非身份校验的 (float, Object) 方法由探针协议兜底（不联动即拒绝，黑名单同单参）
        boolean paired = p.length == 2 && numeric
            && (p[1] == Object.class || net.minecraft.world.entity.Entity.class.isAssignableFrom(p[1]));
        if (!single && !paired) return false;
        Class<?> ret = m.getReturnType();
        if (ret != void.class && ret != boolean.class && !Number.class.isAssignableFrom(ret)
            && ret != int.class && ret != long.class && ret != float.class && ret != double.class) {
            return false;
        }
        String name = m.getName().toLowerCase();
        if (name.startsWith("get") || name.startsWith("is")) return false;
        for (String bad : NAME_BLACKLIST) {
            // "heal" 与写血方法名后缀 "health"（setHealth/bmSetHealth 等）子串冲突：
            // 黑名单意图是过滤"治疗"（heal 系攻击无意义），不是过滤写血方法；
            // 含 "health" 的方法名视为写血候选放行（探针协议自会拒绝不联动的）
            if (bad.equals("heal")) {
                if (name.contains("heal") && !name.contains("health")) return false;
            } else if (name.contains(bad)) {
                return false;
            }
        }
        // 审查修 v1.4.9.11（P2-04/ENG-05 + N-01）：上限/极限类方法一律不探——setMaxHealth 型
        // 改的是 MAX_HEALTH 而非当前血量，probe m(ε) 会把上限压成 ε/污染上限；宁可不探也不猜语义
        if (HealthUtil.isHealthLimitMethodName(name)) return false;
        if (name.contains("max") || name.contains("limit") || name.contains("cap")
            || name.contains("clamp") || name.contains("upper") || name.contains("ceiling")
            || name.contains("bound")) {
            return false;
        }
        return true;
    }

    /**
     * 单方法探针协议（文档 §5）：
     * 探针值按名字假设（set→reading−ε；其余→ε）→ 调用 → 形状分类
     * （health≈x→setter / health≈reading−x→delta / 不匹配拒绝）→
     * setter 二次确认（第二探针验证跟踪而非钳位，防 setMaxHealth 型）→
     * 还原尝试（setter 还原 m(reading)，单向锁拒绝则残血 ε 无害；delta 无法还原，扣 ε 无害）。
     *
     * @return true=setter 语义；false=delta 语义；null=拒绝
     */
    /**
     * 单方法探针协议（文档 §5 + v1.4.2 泽林实证补全）：
     * 探针统一传 {@code m(ε)}（小值）→ 调用 → <b>三态形状分类</b>：
     * setter（health≈ε）/ <b>反向承伤 setter（health≈maxHealth−ε，参数=承伤累计值，
     * 如泽林 setExaltedAway）</b> / delta（health≈reading−ε）。setter 与反向 setter
     * 均做二次确认（第二探针验证跟踪而非钳位，防 setMaxHealth/setMax 型误分类）→
     * 还原尝试（setter 还原 m(reading)；反向 setter 还原 m(maxHealth−reading)=累计原值；
     * 单向锁拒绝则残余朝血量下降方向无害；delta 无法还原扣 ε 无害）。
     * <p>
     * <b>[审查修 v1.4.9.8] 还原覆盖面更正（原文与实际不符：实际只有"确认后还原"）</b>——
     * 依据 docs/review/v1.4.9.7/11-verify-engine.md 原 #1（复核终裁 P2）：原实现在 setter/反向
     * setter 的<b>二次确认失败</b>分支也直接 return 0 不还原。现按形状分类的实证结果分两类：
     * <ul>
     *   <li><b>可还原（已补）</b>：setter 与反向 setter 的 tracks==false 分支——形状分类已<b>实证</b>
     *       参数刻度（血量 / 承伤累计），故 m(reading) / m(maxHealth−reading) 的语义与确认路径同形，
     *       还原不引入新的语义猜测；这同时消掉"钳位型首针把读数下拉到 ≈ε"这一唯一未被类注释
     *       「最坏抬升 ≤ ε」承诺覆盖的分支。</li>
     *   <li><b>不可还原（保持现状，已在下文逐条论证）</b>：无联动分支（参数刻度不明，仅补拒绝日志）、
     *       delta 分支（调用即不可撤销的状态转移，无参数值能把已扣的量加回）、单位歧义型
     *       （向未知语义写方法注入巨值的风险 &gt; 残余 ≤ ε）。</li>
     * </ul>
     * <p>
     * 探针统一 m(ε) 的原因（v1.4.2 实测）：set 前缀特例传 m(reading−ε) 对反向承伤 setter
     * 是参数语义错位（血量值被当累计值写入=近乎致死扰动），且无法还原；m(ε) 下最坏抬升
     * 钳死在 ε（不变量③形式化不变），三态均在 ε 小扰动下可判。
     *
     * @return 1=setter；2=delta；3=反向承伤 setter；0=拒绝
     */
    private static int probeOne(LivingEntity target, Object owner, Method m) {
        try {
            m.setAccessible(true);
            // 验证读数统一用裸 getHealth()（实测修复）：getEffectiveHealth 的架空判定阈值 1.0
            // 会吞掉 eps=1.0 的探针扰动。联动验证关心"变化+指向"，与 probeGraph/门禁/L3 同口径。
            float reading = target.getHealth();
            float maxHealth = target.getMaxHealth();
            float eps = ProbeScales.epsilon(reading);
            float before = target.getHealth();
            // 二次审验 AUD-01：上限属性快照（base+modifier）——后续每次 invoke（含二次确认/还原调用）
            // 后都校验，检出改写统一按快照还原，不再依赖 set 前缀/named max 假设。
            HealthUtil.MaxHealthBackup maxBackup = HealthUtil.backupMaxHealth(target);
            m.invoke(owner, invokerArgs(m, target, eps));
            float after = target.getHealth();
            // 审查修 v1.4.9.11（P2-04/ENG-05）：运行时上限守卫——即便有名字过滤漏网，任何探测
            // 把 MAX_HEALTH 改写了都立即拒绝并尽力还原上限与原血量；不得让上限停留探针值 ε，
            // 也不得在"无联动"分支直接 return 留下被污染的上限
            float maxAfter = target.getMaxHealth();
            if (maxHealthChanged(maxHealth, maxAfter)) {
                restoreLimitProbeSideEffect(target, maxBackup, maxHealth, reading);
                DebugLog.probe("[L4] 探针检出上限改写，拒绝并尝试还原 {}#{}（MAX_HEALTH {} → {}）",
                    m.getDeclaringClass().getSimpleName(), m.getName(), maxHealth, maxAfter);
                return 0;
            }
            if (Math.abs(after - before) < ProbeScales.verifyThreshold(eps)) {
                // [审查修 v1.4.9.8] 依据 docs/review/v1.4.9.7/11-verify-engine.md 原 #1 建议动作②
                //（复核原文："真正确定可改进的是可观测性——拒绝路径零日志"）：本分支无可还原因
                //（无联动 = 参数刻度不明，见 delta 分支块内的不可逆性论证），补一条拒绝日志把静默
                // 副作用变为可观测——排查"某字段被写成 1.0"时可直接看到是哪个方法被探针碰过。
                // DebugLog.probe 自带总开关 + 调用方子开关门禁（默认零开销，与库内其他探针日志同口径）。
                DebugLog.probe("[L4] 探针无联动拒绝 {}#{}（入参 ε={}，读数 {} → {}）——副作用已明示接受",
                    m.getDeclaringClass().getSimpleName(), m.getName(), eps, before, after);
                return 0; // 无联动 → 拒绝（黑名单已滤 heal，残余副作用风险明示接受）
            }
            float driftTol = ProbeScales.driftTolerance(eps);
            // 二次确认容差收紧（子代理审查修）：tracks 判别距离恰为 eps 而 driftTol=eps，
            // 钳位型（setMaxHealth）会恒通过——用 verifyThreshold（eps/2）严格区分。
            float confirmTol = ProbeScales.verifyThreshold(eps);
            if (Math.abs(after - eps) <= driftTol) {
                // setter 形状 → 二次确认（跟踪新值而非钳位，防 setMaxHealth 型）
                float secondArg = after + eps;
                m.invoke(owner, invokerArgs(m, target, secondArg));
                if (maxHealthSideEffect(target, maxBackup, maxHealth, reading, m)) return 0;
                float after2 = target.getHealth();
                boolean tracks = Math.abs(after2 - secondArg) <= confirmTol;
                if (tracks) {
                    // 确认路径的还原（子代理审查修：本调用只在 tracks 确认后执行，避免 delta 误入时
                    // "还原=额外扣血"；下方 tracks==false 分支的还原是 [审查修 v1.4.9.8] 新增，
                    // 其可还原性由"形状已实证为血量刻度"支撑，两处语义同形）
                m.invoke(owner, invokerArgs(m, target, reading));
                if (maxHealthSideEffect(target, maxBackup, maxHealth, reading, m)) return 0;
                return 1;
                }
                // [审查修 v1.4.9.8] 依据 docs/review/v1.4.9.7/11-verify-engine.md 原 #1（复核终裁 P2，
                // 建议动作①「tracks==false 分支补一次 m(reading) 还原尝试，与 attack 的写后验证同姿态」）。
                // <b>可逆性论证（本分支可还原，判定依据是实证而非猜测）</b>：能走到这里说明
                // |after − ε| ≤ driftTol 已通过——即 m(ε) 确实把<b>血量</b>写到了 ≈ε，参数语义 = 血量刻度
                // 已被形状分类<b>实证</b>（不是"参数语义不明"）。故 m(reading) 与上方确认路径
                //（tracks==true 分支）的还原调用完全同形：语义正确、不引入新语义猜测。
                // 最坏情况是目标本就把参数钳到自己的自定义上限（这正是 tracks==false 的成因），
                // 那也只是回到"目标自身规则下的 reading 处"，不会比"血量停在 ε"更糟；
                // 且第二针 secondArg=after+ε 的痕迹由本次还原一并覆盖（setter 语义下末次调用决定状态）。
                m.invoke(owner, invokerArgs(m, target, reading));
                if (maxHealthSideEffect(target, maxBackup, maxHealth, reading, m)) return 0;
                return 0;
            }
            // 反向分支前置反向地板闸（子代理审查修）：满血/近满血时 reading≈maxHealth，
            // 首次探针 delta 与反向 setter 不可区分——若误入反向分支，二次确认探针
            // 会把参数语义错位（修复前的 before+eps 形态会写成"累计=maxHealth"→ 血量瞬 0、
            // 磨血变秒杀；现已改为 (maxHealth−after)+eps ≈ 2eps，见下方分支内注释，
            // 故本条闸门现为纯防御纵深）。地板闸保证只有明显低于满血（max−reading≥1.0）才允许
            // 反向判定，近满血 delta 自然落入 delta 分支（其攻击用探针后读数自校正无残差）。
            if (ProbeScales.reverseFloorMet(target, reading)
                && Math.abs(after - (maxHealth - eps)) <= driftTol) {
                // 反向承伤 setter 形状（参数=承伤累计值，血量=maxHealth−累计）→ 二次确认
                // 审查修 P1（实参错位）：二次探针要传"累计 +eps"，累计 = maxHealth − 血量。
                // 原 `after + eps` 把血量当累计传入 → secondArg = maxHealth → 目标被瞬时打到 0 血
                // （不变量③"最坏抬升 ≤ ε"被破坏；对面 setter 内若有 ≤0 分支/相位逻辑会被同栈触发），
                // 且 tracks 判据 |0 − 0| = 0 恒过，把这个错误掩盖成"确认成功"。
                float secondArg = (maxHealth - after) + eps; // 累计 +eps → 血量应降 eps
                m.invoke(owner, invokerArgs(m, target, secondArg));
                if (maxHealthSideEffect(target, maxBackup, maxHealth, reading, m)) return 0;
                float after2 = target.getHealth();
                boolean tracks = Math.abs(after2 - (maxHealth - secondArg)) <= confirmTol;
                if (tracks) {
                    // 还原：累计原值 = maxHealth − reading（确认后执行）
                    m.invoke(owner, invokerArgs(m, target, maxHealth - reading));
                    if (maxHealthSideEffect(target, maxBackup, maxHealth, reading, m)) return 0;
                    return 3;
                }
                // [审查修 v1.4.9.8] 依据 11-verify-engine.md 原 #1 建议动作①（反向分支同款）。
                // <b>可逆性论证</b>：反向地板闸 + |after − (maxHealth − ε)| ≤ driftTol 已通过 =
                // "参数 = 承伤累计值、血量 = maxHealth − 累计"被形状分类<b>实证</b>，故
                // m(maxHealth − reading)（累计原值）与上方确认路径的还原调用完全同形。
                // 覆盖首针 m(ε) 与第二针 (maxHealth−after)+ε 两次写入的痕迹。
                m.invoke(owner, invokerArgs(m, target, maxHealth - reading));
                if (maxHealthSideEffect(target, maxBackup, maxHealth, reading, m)) return 0;
                return 0;
            }
            if (Math.abs(after - (reading - eps)) <= driftTol) {
                // delta 形状：攻击= m(伤害量)；无法还原，残余 -eps 无害
                // [审查修 v1.4.9.8] <b>本分支（及紧随其后的"单位歧义型"return 0 与方法级 catch）保持
                // 不还原——不可逆性论证</b>：
                //  · delta：参数语义是"扣减量"，调用即产生<b>不可撤销的状态转移</b>，无参数值能把
                //    "已扣掉的 ε" 加回去（传 -ε 是另一种语义猜测，可能触发对面的加血/护盾逻辑）；
                //  · 单位歧义型（本块下方 return 0）：连参数刻度都未定（|after−ε| 与 |after−(reading−ε)|
                //    均不匹配），盲目传 reading / maxHealth−reading 等于向未知语义的写方法注入巨值，
                //    风险远大于现状（残余 ≤ ε，朝血量下降方向）；
                //  · 方法级 catch(Exception)：调用本身抛异常，方法未产生可观测的语义状态，无可还原对象。
                // 三者残余上界均为 ε（模组实体类数值 setter 被写 1.0，复核已确认为有界），
                // 属类注释「明示接受的残余风险」，不补还原。
                return 2;
            }
            return 0; // 都不匹配（单位歧义型等）→ 拒绝（残余副作用已明示接受，见上方不可逆性论证）
        } catch (Exception e) {
            return 0;
        }
    }

    /** 探针/攻击参数组装：单参 = [数值]；双参身份校验型 = [数值, target]（第二参传目标自身过身份校验）。 */
    private static Object[] invokerArgs(Method m, LivingEntity target, float value) {
        Class<?>[] p = m.getParameterTypes();
        Object num = p[0] == double.class ? (Object) Double.valueOf(value) : (Object) Float.valueOf(value);
        if (p.length == 2) {
            return new Object[]{num, target};
        }
        return new Object[]{num};
    }

    /** 上限是否被探测改写（相对容差；浮点属性重算的零头不算）。 */
    private static boolean maxHealthChanged(float before, float after) {
        return Math.abs(after - before) > 1.0E-3F * Math.max(1.0F, Math.max(Math.abs(before), Math.abs(after)));
    }

    /**
     * 二次确认/还原调用后的上限守卫（二次审验 AUD-01）：确认调用的参数可能远大于首针，
     * 某些方法只在大参数下改写 MAX_HEALTH——每次 invoke 后都按快照还原上限/属性并恢复血量。
     */
    private static boolean maxHealthSideEffect(LivingEntity target, HealthUtil.MaxHealthBackup backup,
                                               float maxBaseline, float readingBaseline, Method m) {
        float now;
        try {
            now = target.getMaxHealth();
        } catch (Exception e) {
            restoreLimitProbeSideEffect(target, backup, maxBaseline, readingBaseline);
            return true;
        }
        if (!maxHealthChanged(maxBaseline, now)) return false;
        restoreLimitProbeSideEffect(target, backup, maxBaseline, readingBaseline);
        DebugLog.probe("[L4] 二次调用检出上限改写，已还原并拒绝 {}#{}（MAX_HEALTH {} → {}）",
            m.getDeclaringClass().getSimpleName(), m.getName(), maxBaseline, now);
        return true;
    }

    /**
     * 漏网上限类方法的探测副作用还原（审查修 P2-04；二次审验 AUD-01 改为属性快照还原）：
     * 恢复 MAX_HEALTH 的 base/modifier 快照，再尽最大努力把被钳制的血量直写回原读数。
     * 不按名字猜 set 前缀/不再次调用被探针方法（避免未知语义的巨值注入）。
     */
    private static void restoreLimitProbeSideEffect(LivingEntity target, HealthUtil.MaxHealthBackup backup,
                                                    float maxBefore, float readingBefore) {
        HealthUtil.restoreMaxHealth(target, backup);
        try {
            float eps = ProbeScales.epsilon(Math.max(Math.abs(readingBefore), 1.0F));
            if (Math.abs(target.getHealth() - readingBefore) > ProbeScales.verifyThreshold(eps)) {
                HealthUtil.setHealthDirect(target, readingBefore);
            }
        } catch (Exception ignored) {
        }
    }

    /** 沿路径链从实体根解析 owner（Field=对象字段；其余=Map key / Collection index）。
     *  审查修 P2：step 可能是弱引用化的实体 Map key（见 probeOwners），此处先解包；
     *  引用已过期（实体不可达）→ 通路失效返回 null → 缓存作废重探。 */
    private static Object resolveOwner(Object root, List<Object> steps) {
        Object cur = root;
        for (Object step : steps) {
            if (cur == null) return null;
            if (step instanceof java.lang.ref.WeakReference<?> wr) {
                step = wr.get();
                if (step == null) return null;
            }
            if (step instanceof Field f) {
                try {
                    cur = f.get(cur);
                } catch (Exception e) {
                    return null;
                }
            } else if (cur instanceof Map<?, ?> m) {
                cur = m.get(step);
            } else if (cur instanceof java.util.Collection<?> col) {
                int idx = (Integer) step;
                int j = 0;
                Object found = null;
                for (Object o : col) {
                    if (j++ == idx) {
                        found = o;
                        break;
                    }
                }
                cur = found;
            } else {
                return null;
            }
        }
        return cur;
    }

    /** net.minecraft / JDK 层级的类不扫（原版单参方法语义已知且无血量写路径价值）。 */
    private static boolean isModClass(Class<?> c) {
        String name = c.getName();
        return !name.startsWith("net.minecraft") && !name.startsWith("java.") && !name.startsWith("javax.")
            && !name.startsWith("sun.") && !name.startsWith("jdk.") && !name.startsWith("com.mojang.");
    }
}
