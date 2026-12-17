package com.ayin90723.adventure_power.util;

/**
 * 集中管理所有自定义 persistentData / 物品 NBT key 常量。
 * <p>
 * 保留原有 key 字符串值不变（存档兼容），只将散落的字面量集中定义。
 * 所有字符串字面量替换为 {@code PersistentDataKeys.XXX} 引用后，
 * key 值仍与旧版存档/物品 NBT 完全一致。
 * <p>
 * 注意：本类仅包含<b>自定义</b> key（MME_ 前缀、AP_ 前缀等），
 * 不包含原版 NBT key（如 "Damage", "Enchantments", "display" 等）。
 */
public final class PersistentDataKeys {

    // ==================== 冒险进度系统 — 玩家 persistentData ====================

    /** Capability 持久数据根键，存储完整的冒险进度快照（CompoundTag） */
    public static final String ADVENTURE_PROGRESS = "MME_AdventureProgress";

    /** 首次发放冒险的开始标记，防止重复发放（boolean） */
    public static final String GOT_BEGIN_KEY = "MME_GotAdventureBegin";

    /** 开局安全网已执行标记（boolean）：PlayerTickHandler 首次 tick 补发+激活后置 true */
    public static final String VERIFIED_BEGIN_ITEM_KEY = "MME_VerifiedBeginItem";

    /** 冒险饰品已自动发放/补发过一次标记（boolean，v1.4.9.10）：自动补发链只放行一次，
     *  防止饰品放箱子/丢地后重新登录被重复发放（复制漏洞）；老存档无标记时仍放行一次并置位。
     *  仅约束自动补发：显式补发（/ap activate）会同时清除本标记与 GOT_BEGIN_KEY /
     *  VERIFIED_BEGIN_ITEM_KEY 后重走发放链，对已激活/已全解锁玩家同样生效（真丢失可恢复） */
    public static final String ADVENTURE_ITEM_GRANTED = "MME_ItemGranted";

    /** survive_night 里程碑「本夜已度过」标记（boolean，v1.4.0 落盘）：
     *  夜间写入、白天消费解锁；持久化后登出/死亡不丢标记 */
    public static final String SURVIVE_NIGHT_KEY = "AP_SurviveNight_Passed";

    /** 旧版永久解锁标记（v1.0 遗留），登录时迁移后清除（boolean） */
    public static final String OLD_UNLOCKED_KEY = "MME_AdventureUnlocked";

    /** Buff 排除列表（CompoundTag，key=效果ID, value=true） */
    public static final String BUFF_BLACKLIST_KEY = "MME_BuffBlacklist";

    /** 死亡掉落拦截暂存的冒险饰品栈（ListTag of ItemStack，存于 persistentData 的
     *  PlayerPersisted 子 tag——Forge Clone 自动复制到新实体，重生时消费写回背包） */
    public static final String KEEP_CURIO_STACK_KEY = "MME_KeptCurioStacks";

    // ==================== 里程碑 NBT — 物品 NBT（冒险饰品） ====================

    /** 旧版阶段标记（v1.0 遗留），用于迁移旧物品 NBT（int） */
    public static final String OLD_STAGE_KEY = "AdventureStage";

    /** 物品 NBT 里程碑键前缀（"MME_Milestone_" + 首字母大写 id）：扫描/回灌注册表外死 ID 进度时
     *  按此前缀识别全部里程碑键（审查修 P2-34 / PRG-02） */
    public static final String MILESTONE_KEY_PREFIX = "MME_Milestone_";

    /**
     * 构造里程碑在物品 NBT 中使用的键名（与旧版兼容）。
     * <p>
     * 旧版 getNbtKey() 返回 "MME_Milestone_Nether" 等 PascalCase 格式，
     * 新版 Milestone.getId() 返回小写，此处还原为旧格式以保持存档兼容。
     *
     * @param id 里程碑 ID（小写，如 "nether"）
     * @return NBT 键名，如 "MME_Milestone_Nether"
     */
    public static String milestoneNbtKey(String id) {
        // 审查修 P2#2：数据包里程碑 id 为空字符串时 charAt(0) 抛 StringIndexOutOfBounds——
        // 位于服务端主线程 grant/sync 链上会崩服（MilestoneRegistry 已在加载侧拦截空 id，
        // 此处兜底防御）
        if (id == null || id.isEmpty()) return MILESTONE_KEY_PREFIX;
        return MILESTONE_KEY_PREFIX + Character.toUpperCase(id.charAt(0)) + id.substring(1);
    }

    /** 指令后门解锁的被禁用能力（物品 NBT 子键：CompoundTag，key=能力ID, value=解锁时刻里程碑数）。
     *  第三层备份（物品 NBT）的一部分，capability/persistentData 丢失时兜底恢复 */
    public static final String COMMAND_GRANTED_KEY = "MME_CommandGranted";

    // ==================== 禁疗之触 — 实体 persistentData ====================

    /** 禁疗之触到期时间（long, gameTime） */
    public static final String HEALING_BLOCK_END_TIME = "MME_UndyingSlashEndTime";

    /** 强制击杀标记（boolean），用于跨事件优先级传递 */
    public static final String HEALING_BLOCK_FORCE_KILL = "MME_UndyingSlash_ForceKill";

    // ==================== 影杀 — 攻击者（玩家）persistentData ====================

    /** 影杀影子血量数据根键（CompoundTag，key=目标UUID） */
    public static final String SHADOW_HP_DATA = "AP_ShadowHP_Data";

    /** 影杀影子血量 — 目标最大血量快照（float，子键） */
    public static final String SHADOW_HP_TOTAL = "totalHP";

    /** 影杀影子血量 — 当前影子血量（float，子键） */
    public static final String SHADOW_HP_CURRENT = "shadowHP";

    /** 影杀影子血量 — 数据过期时间（long, gameTime，子键） */
    public static final String SHADOW_HP_END_TIME = "endTime";

    // ==================== 禁疗之触觉醒 — 目标 persistentData ====================

    /** 禁疗之触觉醒易伤到期时间（long, gameTime） */
    public static final String HEALING_BLOCK_VULN_END = "AP_HealingBlock_Vuln_End";

    // ==================== 灵魂绑定 — 玩家 persistentData ====================

    /** 灵魂绑定保存的 Buff 列表（CompoundTag） */
    public static final String SOUL_BIND_BUFFS = "AP_SoulBind_Buffs";

    /** 灵魂绑定保存的经验数据（CompoundTag，含 level/progress/total） */
    public static final String SOUL_BIND_EXP = "AP_SoulBind_Exp";

    /** 灵魂绑定 Buff 列表子键（ListTag of MobEffectInstance） */
    public static final String SOUL_BIND_EFFECTS = "effects";

    /** 灵魂绑定经验 — 等级（int，子键） */
    public static final String SOUL_BIND_EXP_LEVEL = "level";

    /** 灵魂绑定经验 — 进度（float，子键） */
    public static final String SOUL_BIND_EXP_PROGRESS = "progress";

    /** 灵魂绑定经验 — 总经验（int，子键） */
    public static final String SOUL_BIND_EXP_TOTAL = "total";

    private PersistentDataKeys() {
        // 工具类，禁止实例化
    }
}
