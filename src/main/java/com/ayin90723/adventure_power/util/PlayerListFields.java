package com.ayin90723.adventure_power.util;

import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PlayerList 双表反射 accessor（v1.4.9 容器审计 A9 / 重建第 7 步配套）。
 * <p>
 * 1.20.1 PlayerList 双表并存（javap 核实）：{@code players}（List，{@code /list}/存档/
 * 广播的枚举源）与 {@code playersByUUID}（Map，{@code getPlayer(UUID)} 的来源表）。
 * 已记载的容器抹除形态只删列表；若对手两表同删，仅重塞列表会留不一致——同审计同重塞。
 * <p>
 * 走 HealthUtil 惯例 SRG+dev 双名反射（不新增 mixin：两字段本就有公共读方法
 * {@code getPlayers()}/{@code getPlayer(UUID)}，但审计需要直拿表本体做 contains/重塞）。
 * 反射不可用时返回 null（审计基建失效按"跳过该半边"处理，不误报）。
 * <p>
 * <b>写侧约定（审查修 CTR-03）</b>：{@link #players(PlayerList)} 只返回真实可写的
 * {@code players} 表本体。{@code PlayerList.getPlayers()} 返回的是构造器创建的
 * {@code Collections.unmodifiableList(players)} 只读视图（javap 核实），对其
 * add/removeIf 必抛 {@code UnsupportedOperationException}——因此写侧绝不再回退
 * {@code getPlayers()}。字段名反射失效时按结构兜底：PlayerList 只有 {@code players}
 * 与 {@code playersView} 两张实例 List 字段，排除 {@code getPlayers()} 返回的视图后
 * 唯一剩下的那张即真实名册；结构兜底也不可用时返回 null，由调用方跳过名册写侧
 * （绝不写只读视图，也不中断其余容器项的重建）。
 */
public final class PlayerListFields {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Field PLAYERS = HealthUtil.reflectField(PlayerList.class, "f_11196_", "players");
    private static final Field PLAYERS_BY_UUID = HealthUtil.reflectField(PlayerList.class, "f_11197_", "playersByUUID");
    /** 结构兜底命中/完全不可用各只告警一次（逐轮刷屏无意义）。 */
    private static final AtomicBoolean PLAYERS_FALLBACK_WARNED = new AtomicBoolean(false);
    private static final AtomicBoolean PLAYERS_UNAVAILABLE_WARNED = new AtomicBoolean(false);

    private PlayerListFields() {
    }

    /**
     * PlayerList.players 真实可写表本体（getPlayers 只读视图的来源字段）；
     * 反射与结构兜底均不可用时返回 null（调用方跳过写侧，不得回退 getPlayers() 写）。
     */
    @SuppressWarnings("unchecked")
    public static List<ServerPlayer> players(PlayerList list) {
        if (list == null) return null;
        if (PLAYERS != null) {
            try {
                Object raw = PLAYERS.get(list);
                if (raw instanceof List<?>) {
                    return (List<ServerPlayer>) raw;
                }
            } catch (Exception ignored) {
                // 字段名反射读取失败：落到结构兜底
            }
        }
        return playersByShape(list);
    }

    /**
     * 字段名反射失效时的结构兜底：扫描 PlayerList 的实例 List 字段，排除
     * {@code getPlayers()} 返回的只读视图；仅当唯一命中时才认作真实名册（不猜多候选）。
     */
    @SuppressWarnings("unchecked")
    private static List<ServerPlayer> playersByShape(PlayerList list) {
        List<ServerPlayer> view;
        try {
            view = list.getPlayers();
        } catch (Exception e) {
            view = null;
        }
        List<ServerPlayer> found = null;
        for (Class<?> c = PlayerList.class; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !List.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    Object value = f.get(list);
                    if (value instanceof List<?> candidate && candidate != view) {
                        if (found != null && found != candidate) {
                            // 多个非视图 List 候选：不猜测，按不可用降级
                            return warnUnavailableOnce();
                        }
                        found = (List<ServerPlayer>) candidate;
                    }
                } catch (Exception ignored) {
                    // 该字段不可读（模块封装/访问受限）：继续找其它候选
                }
            }
        }
        if (found == null) {
            return warnUnavailableOnce();
        }
        if (PLAYERS_FALLBACK_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("[容器审计] PlayerList.players 字段名反射不可用，已按结构兜底定位真实可写名册表");
        }
        return found;
    }

    private static List<ServerPlayer> warnUnavailableOnce() {
        if (PLAYERS_UNAVAILABLE_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("[容器审计] PlayerList.players 反射与结构兜底均不可用：名册写侧降级"
                + "（不写 getPlayers() 只读视图，A9 名册缺失时本轮无法补回，其余容器项继续修复）");
        }
        return null;
    }

    /** PlayerList.playersByUUID 表本体（getPlayer(UUID) 的来源表）；反射不可用返回 null。 */
    @SuppressWarnings("unchecked")
    public static Map<UUID, ServerPlayer> playersByUUID(PlayerList list) {
        if (PLAYERS_BY_UUID == null) return null;
        try {
            return (Map<UUID, ServerPlayer>) PLAYERS_BY_UUID.get(list);
        } catch (Exception e) {
            return null;
        }
    }
}
