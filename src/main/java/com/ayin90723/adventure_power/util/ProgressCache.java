package com.ayin90723.adventure_power.util;

import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.capability.IAdventureProgress;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;

/**
 * 高频注入点的 per-tick 门禁缓存。
 * <p>
 * 背景：TrueHealthMixin.getHealth() / RejectHealthManipMixin.getAttribute() /
 * DeathDefyMixin.setHealth() 等注入点位于 MC 极高频调用路径（getHealth 每 tick
 * 每玩家数十次），每次调用都做 LazyOptional.resolve()（内部带锁 + Optional 分配），
 * 且对未解锁相关能力的玩家也付全价。
 * <p>
 * 方案：以实体为弱 key 缓存「本 tick 已解析的 progress 引用」，tick 变化即失效重算。
 * 每玩家每 tick 至多 resolve 一次，命中后直接复用引用（门禁位图查询远便宜于 resolve）。
 * <p>
 * <b>身份与逻辑端隔离（v1.4.9.11 审查修 F-05 / HLT-01）</b>：旧实现是
 * {@code WeakHashMap<Entity, Entry>}，而 {@code Entity.equals/hashCode} 按实体 id——整合服里
 * 客户端 {@code LocalPlayer} 与服务端 {@code ServerPlayer} 的 id 相同且两端 gameTime 多数 tick
 * 相等，客户端 tooltip 写入的缓存会被服务端同 tick 命中，服务端把合法扣血后的 backup 写进
 * 客户端副本、随后真血自愈把伤害回滚。现改为两重隔离：
 * <ul>
 *   <li><b>线程隔离</b>：缓存是 {@link ThreadLocal} 私有表，客户端主线程与服务端主线程各持一份，
 *       永不互相读写（同一逻辑端单线程独占，也免去锁）；</li>
 *   <li><b>对象身份弱键</b>：每份表内部按 {@code ==}/{@code System.identityHashCode} 比较实体对象，
 *       不用 {@code equals/hashCode}；即便同一线程先后接触两端同 id 实体也不会命中彼此。</li>
 * </ul>
 * 弱 key 保证玩家实体被 GC 后缓存条目自动释放（{@link ReferenceQueue} 在后续访问时清尸）。
 * 非玩家实体不附着 capability，直接返回 null 且不建条目（避免无意义的条目增长）。
 * <p>
 * <b>服务端两段式读取（v1.4.9.11 审查修 DEF-02）</b>：服务端逻辑线程上首读 resolve 为空时
 * （外部 {@code invalidateCaps()} 窗口），做一次有界 {@code reviveCaps()} 后重读；原 provider
 * 与数据保留，重读直接拿回原 progress。该恢复只在服务端逻辑线程（{@link ServerLevel} 所属
 * server 的 {@code isSameThread()}）且仅在读空时触发，客户端不做 revive。重读结果（含仍为 null）
 * 写入本 tick 缓存，故每实体每 tick 至多一次 revive。
 * <p>
 * 一致性：能力开关/里程碑变更最迟 1 tick 内生效，与事件层同步节奏一致。
 * 线程安全：ThreadLocal 表单线程独占，无需同步；条目只在所属线程访问。
 */
public final class ProgressCache {

    /** 每线程独占缓存（客户端/服务端主线程天然分离）；弱引用表按对象身份索引。 */
    private static final ThreadLocal<Cache> CACHE = ThreadLocal.withInitial(Cache::new);

    private ProgressCache() {}

    /**
     * 获取实体本 tick 的 progress 引用。非玩家 / 未附加 capability / level 未初始化 时返回 null。
     * 服务端逻辑线程读空时做一次 reviveCaps 后重读（两段式，DEF-02）。
     */
    public static IAdventureProgress get(Entity entity) {
        if (!(entity instanceof Player player)) return null;
        if (player.level() == null) return null;
        long tick = player.level().getGameTime();

        Cache cache = CACHE.get();
        Entry entry = cache.find(player);
        if (entry != null && entry.tick == tick) {
            return entry.progress;
        }

        IAdventureProgress progress = AdventureProgressCapability.getAdventureProgress(player).orElse(null);
        if (progress == null && isServerLogicThread(player)) {
            // 两段式（DEF-02）：外部 invalidateCaps() 后单段 resolve 为空会让全部门禁失明放行；
            // reviveCaps 只恢复 valid 标志、原 provider/数据原样保留，重读即拿回权威 progress。
            // 仅在服务端逻辑线程、仅在首读为空时触发；结果本 tick 缓存（null 亦缓存），有界一次。
            player.reviveCaps();
            progress = AdventureProgressCapability.getAdventureProgress(player).orElse(null);
        }
        cache.put(player, tick, progress);
        return progress;
    }

    /** 是否服务端逻辑线程：逻辑服务端（非客户端 Level）+ 当前线程即该 ServerLevel 所属服务端线程。 */
    private static boolean isServerLogicThread(Player player) {
        if (player.level().isClientSide()) return false;
        if (!(player.level() instanceof ServerLevel serverLevel)) return false;
        return serverLevel.getServer().isSameThread();
    }

    /** 缓存条目：弱引用实体 + 身份哈希；tick/progress 是缓存数据，不参与身份比较。 */
    private static final class Entry extends WeakReference<Entity> {
        final int hash;
        long tick;
        IAdventureProgress progress;
        Entry next;

        Entry(Entity entity, int hash, long tick, IAdventureProgress progress, ReferenceQueue<Entity> queue) {
            super(entity, queue);
            this.hash = hash;
            this.tick = tick;
            this.progress = progress;
        }
    }

    /**
     * 单线程独占的弱身份表：数组桶 + 拉链，按 identityHashCode 选桶、按 == 命中；
     * GC 回收的 key 经 ReferenceQueue 摘除（find/put 入口 expunge）。
     */
    private static final class Cache {
        private final ReferenceQueue<Entity> queue = new ReferenceQueue<>();
        private Entry[] table = new Entry[16];
        private int size; // 表内条目数（含尚未 expunge 的已回收 key）

        Entry find(Entity entity) {
            expunge();
            int idx = index(System.identityHashCode(entity), table.length);
            for (Entry e = table[idx]; e != null; e = e.next) {
                if (e.get() == entity) return e;
            }
            return null;
        }

        void put(Entity entity, long tick, IAdventureProgress progress) {
            expunge();
            int hash = System.identityHashCode(entity);
            int idx = index(hash, table.length);
            for (Entry e = table[idx]; e != null; e = e.next) {
                if (e.get() == entity) {
                    e.tick = tick;
                    e.progress = progress;
                    return;
                }
            }
            if (size >= table.length) {
                resize();
                idx = index(hash, table.length);
            }
            Entry e = new Entry(entity, hash, tick, progress, queue);
            e.next = table[idx];
            table[idx] = e;
            size++;
        }

        private void expunge() {
            Entry dead;
            while ((dead = (Entry) queue.poll()) != null) {
                int idx = index(dead.hash, table.length);
                Entry prev = null;
                for (Entry e = table[idx]; e != null; prev = e, e = e.next) {
                    if (e == dead) {
                        if (prev == null) table[idx] = e.next;
                        else prev.next = e.next;
                        dead.next = null;
                        size--;
                        break;
                    }
                }
            }
        }

        private void resize() {
            Entry[] old = table;
            Entry[] next = new Entry[old.length << 1];
            for (Entry head : old) {
                for (Entry e = head; e != null; ) {
                    Entry following = e.next;
                    int idx = index(e.hash, next.length);
                    e.next = next[idx];
                    next[idx] = e;
                    e = following;
                }
            }
            table = next;
        }

        private static int index(int hash, int length) {
            return (hash ^ (hash >>> 16)) & (length - 1);
        }
    }
}
