package com.ayin90723.adventure_power.network;

import com.ayin90723.adventure_power.util.AbilityGate;
import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.handler.PlayerStateHandler;
import com.ayin90723.adventure_power.util.BuffExclusionManager;
import com.ayin90723.adventure_power.util.SyncUtil;
import com.ayin90723.adventure_power.input.DoubleJumpHandler;
import com.ayin90723.adventure_power.skill.ActiveSkillHandler;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 网络包处理器。
 * 处理二段跳、Buff 管理、能力切换、冒险进度同步、主动技能等所有客户端↔服务端通信。
 */
public class NetworkHandler {
    private static final String PROTOCOL_VERSION = "1";
    public static final SimpleChannel INSTANCE = NetworkRegistry.newSimpleChannel(
        new ResourceLocation("adventure_power", "main"),
        () -> PROTOCOL_VERSION,
        PROTOCOL_VERSION::equals,
        PROTOCOL_VERSION::equals
    );

    private static int packetId = 0;

    /** 效果 ID 的协议上限（UTF-8 字节）：与 readUtf/writeUtf(64) 及 BuffExclusionManager 过滤口径一致 */
    public static final int MAX_EFFECT_ID_UTF8_BYTES = 64;

    /** 合法请求被限频丢弃时权威回发的节流间隔（tick，P2-39）：在正常限频之外防刷包放大 */
    private static final long CORRECTION_SYNC_INTERVAL_TICKS = 20;

    /**
     * 限频丢弃回发的节流闸：每个玩家每个限频表至少间隔 CORRECTION_SYNC_INTERVAL_TICKS
     * 才获准回发一次权威状态，超时条目借机清理。
     * @return true 表示本次可以回发权威状态
     */
    private static boolean tryAcquireCorrectionSync(java.util.Map<java.util.UUID, Long> throttle,
                                                    java.util.UUID uuid, long now) {
        Long last = throttle.get(uuid);
        if (last != null && now - last < CORRECTION_SYNC_INTERVAL_TICKS) return false;
        if (throttle.size() > 2048) {
            throttle.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
        }
        throttle.put(uuid, now);
        return true;
    }

    /**
     * effectId 是否可安全编码进 64 字节上限的字符串字段（P3 CLI-08）：
     * null/空串/UTF-8 超过 64 字节均不可发送。
     */
    public static boolean isEncodableBuffId(String effectId) {
        return effectId != null && !effectId.isEmpty()
            && effectId.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MAX_EFFECT_ID_UTF8_BYTES;
    }

    public static void register() {
        // 0: AdventureSync — 服务端→客户端：冒险进度 Capability 同步
        INSTANCE.registerMessage(packetId++, AdventureSyncPacket.class,
            AdventureSyncPacket::encode, AdventureSyncPacket::decode,
            AdventureSyncPacket::handle);
        // 1: DoubleJump — 客户端→服务端：二段跳请求
        INSTANCE.registerMessage(packetId++, DoubleJumpPacket.class,
            DoubleJumpPacket::encode, DoubleJumpPacket::decode,
            DoubleJumpPacket::handle);
        // 2: BuffToggle — 客户端→服务端：切换 Buff 排除状态
        INSTANCE.registerMessage(packetId++, BuffTogglePacket.class,
            BuffTogglePacket::encode, BuffTogglePacket::decode,
            BuffTogglePacket::handle);
        // 3: BuffBlacklistSync — 双向：请求/同步 Buff 排除列表
        INSTANCE.registerMessage(packetId++, BuffBlacklistSyncPacket.class,
            BuffBlacklistSyncPacket::encode, BuffBlacklistSyncPacket::decode,
            BuffBlacklistSyncPacket::handle);
        // 4: AbilityToggle — 客户端→服务端：切换能力开关
        INSTANCE.registerMessage(packetId++, AbilityTogglePacket.class,
            AbilityTogglePacket::encode, AbilityTogglePacket::decode,
            AbilityTogglePacket::handle);
        // 5: AdventureSyncRequest — 客户端→服务端：请求重新同步 Capability
        INSTANCE.registerMessage(packetId++, AdventureSyncRequestPacket.class,
            AdventureSyncRequestPacket::encode, AdventureSyncRequestPacket::decode,
            AdventureSyncRequestPacket::handle);
        // 6: ActiveSkill — 客户端→服务端：释放主动技能
        INSTANCE.registerMessage(packetId++, ActiveSkillPacket.class,
            ActiveSkillPacket::encode, ActiveSkillPacket::decode,
            ActiveSkillPacket::handle);
        // 8 (id 7): SkillSwitch — 客户端→服务端：切换主动技能索引
        INSTANCE.registerMessage(packetId++, SkillSwitchPacket.class,
            SkillSwitchPacket::encode, SkillSwitchPacket::decode,
            SkillSwitchPacket::handle);
    }

    // ===== 发送方法 =====

    /** 客户端发送二段跳请求 */
    public static void sendDoubleJumpRequest() {
        INSTANCE.sendToServer(new DoubleJumpPacket());
    }

    /** 客户端请求同步排除列表 */
    public static void sendBuffBlacklistRequest() {
        INSTANCE.sendToServer(new BuffBlacklistSyncPacket(true));
    }

    /** 客户端发送 Buff 排除切换请求（P3 CLI-08：不可编码的 effectId 直接跳过，不发必炸的包） */
    public static void sendBuffToggle(String effectId) {
        if (!isEncodableBuffId(effectId)) return;
        INSTANCE.sendToServer(new BuffTogglePacket(effectId));
    }

    /** 客户端发送能力切换请求 */
    public static void sendAbilityToggle(String id) {
        INSTANCE.sendToServer(new AbilityTogglePacket(id));
    }

    /** 客户端请求服务端重新同步冒险进度 Capability */
    public static void sendAdventureSyncRequest() {
        INSTANCE.sendToServer(new AdventureSyncRequestPacket());
    }

    /** 客户端请求释放主动技能（0=审判，1=庇护） */
    public static void sendActiveSkill(int skillIndex) {
        INSTANCE.sendToServer(new ActiveSkillPacket(skillIndex));
    }

    /** 客户端发送技能切换请求（0=审判，1=庇护），由服务端持久化后回同步 */
    public static void sendSkillSwitch(int skillIndex) {
        INSTANCE.sendToServer(new SkillSwitchPacket(skillIndex));
    }

    // ===== 辅助方法 =====

    /** 在服务端主线程执行，自动取发送者 ServerPlayer，为空则跳过 */
    private static void runOnServer(Supplier<NetworkEvent.Context> ctx, Consumer<ServerPlayer> action) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer player = ctx.get().getSender();
            if (player != null) {
                action.accept(player);
            }
        });
        ctx.get().setPacketHandled(true);
    }

    /** 玩家登出时清理全部限频表（v1.4.0：防长期服务器 UUID 累积；由 PlayerTickHandler.onPlayerLogout 调用） */
    public static void clearCooldowns(java.util.UUID uuid) {
        AbilityTogglePacket.TOGGLE_COOLDOWN.remove(uuid);
        AdventureSyncRequestPacket.SYNC_REQUEST_COOLDOWN.remove(uuid);
        SkillSwitchPacket.SWITCH_COOLDOWN.remove(uuid);
        ActiveSkillPacket.SKILL_COOLDOWN.remove(uuid);
        // 审查修 P3#2/P3#3：新增限频表同步清理
        BuffTogglePacket.BUFF_TOGGLE_COOLDOWN.remove(uuid);
        DoubleJumpPacket.JUMP_COOLDOWN.remove(uuid);
        // 审查修 v1.4.9.10：限频丢弃纠正回发表同步清理
        DoubleJumpPacket.JUMP_CORRECTION_THROTTLE.remove(uuid);
        // P2-39：合法请求被限频丢弃时的权威状态回发节流表同步清理
        AbilityTogglePacket.TOGGLE_RESYNC_THROTTLE.remove(uuid);
        BuffTogglePacket.BUFF_RESYNC_THROTTLE.remove(uuid);
        SkillSwitchPacket.SWITCH_RESYNC_THROTTLE.remove(uuid);
    }

    // ===== 包定义 =====

    /** 客户端→服务端：二段跳请求 */
    public static class DoubleJumpPacket {
        public DoubleJumpPacket() {}
        public DoubleJumpPacket(FriendlyByteBuf buf) {}

        public static void encode(DoubleJumpPacket msg, FriendlyByteBuf buf) {}

        public static DoubleJumpPacket decode(FriendlyByteBuf buf) { return new DoubleJumpPacket(); }

        public static void handle(DoubleJumpPacket msg, Supplier<NetworkEvent.Context> ctx) {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                ctx.get().setPacketHandled(true);
                return;
            }
            // 审查修 P3#3：补 5 tick 限频——恶意客户端在地面刷空包时每 tick 落地清零
            // AIR_JUMPED 标记，每包都付全价 resolve + 校验 + 施力 + 粒子（无任何节流）
            runOnServer(ctx, player -> {
                var server = player.getServer();
                if (server == null) return;
                long now = server.getTickCount();
                java.util.UUID uuid = player.getUUID();
                Long last = JUMP_COOLDOWN.get(uuid);
                if (last != null && now - last < 5) {
                    // 审查修 v1.4.9.10：命中限频不再静默丢弃——客户端发包前已消费本空中
                    // 周期的跳数并做了本地 Y 预测（JumpInputHandler 先 applyJump 再 send），
                    // 服务端既不施力也不纠正时两端轨迹分叉（玩家以为跳了、服务端没跳），
                    // 且该次跳数已消耗、本周期不重发。限频本身保留（防刷包），但按「拒绝」
                    // 语义补拉回包，见 correctDroppedJump
                    correctDroppedJump(player, now);
                    return;
                }
                // [审查修 v1.4.9.8] 容量兜底（依据 docs/review/v1.4.9.7/13-verify-event.md
                // 原 #8：本表与 BUFF_TOGGLE_COOLDOWN 缺同文件其余四表都有的 size 兜底）——
                // 补登出清理之外的第二道防线，六表口径一致
                if (JUMP_COOLDOWN.size() > 2048) {
                    JUMP_COOLDOWN.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
                }
                JUMP_COOLDOWN.put(uuid, now);
                DoubleJumpHandler.handleDoubleJump(player);
            });
        }

        /** 二段跳请求限频表（审查修 P3#3；登出清理走 clearCooldowns） */
        static final java.util.Map<java.util.UUID, Long> JUMP_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();

        /** 限频丢弃纠正回发节流表（审查修 v1.4.9.10；登出清理走 clearCooldowns）——
         *  与 DoubleJumpHandler.REJECT_THROTTLE 同基准 10 tick，防刷包时回包放大。 */
        static final java.util.Map<java.util.UUID, Long> JUMP_CORRECTION_THROTTLE =
            new java.util.concurrent.ConcurrentHashMap<>();

        /**
         * 限频丢弃时的纠正回发（审查修 v1.4.9.10）。
         * <p>
         * 复用 {@link DoubleJumpHandler} 拒绝路径的同一手段与同一豁免：把客户端速度重置为
         * 服务端当前速度（防"客户端已消费跳数"的独飞/两端轨迹分叉）；落地瞬间跳过（客户端
         * 位置已随落地自然收敛，拉回只会产生顿挫）；10 tick 节流防恶意刷包时回包放大。
         * <p>
         * 为什么不直接调 {@code DoubleJumpHandler}：其纠正段在私有方法体内（且会先走完整
         * 校验/施力流程，等于废掉本处限频），故在此按同语义就地实现。
         */
        static void correctDroppedJump(ServerPlayer player, long now) {
            if (player.onGround()) return;
            java.util.UUID uuid = player.getUUID();
            Long last = JUMP_CORRECTION_THROTTLE.get(uuid);
            if (last != null && now - last < 10) return;
            if (JUMP_CORRECTION_THROTTLE.size() > 2048) {
                JUMP_CORRECTION_THROTTLE.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
            }
            JUMP_CORRECTION_THROTTLE.put(uuid, now);
            player.connection.send(new ClientboundSetEntityMotionPacket(player));
        }
    }

    /** 客户端→服务端：切换某个效果的排除状态 */
    public static class BuffTogglePacket {
        /** Buff 切换限频表（审查修 P3#2：本包带 persistentData 写 + 回包放大，与其他
         *  C2S 包同基准 5 tick 限频；登出清理走 clearCooldowns） */
        static final java.util.Map<java.util.UUID, Long> BUFF_TOGGLE_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();
        /** 合法请求被 5 tick 限频丢弃时的权威黑名单回发节流表（P2-39；登出清理走 clearCooldowns） */
        static final java.util.Map<java.util.UUID, Long> BUFF_RESYNC_THROTTLE =
            new java.util.concurrent.ConcurrentHashMap<>();

        public final String effectId;

        public BuffTogglePacket(String effectId) { this.effectId = effectId; }

        public BuffTogglePacket(FriendlyByteBuf buf) { this.effectId = buf.readUtf(MAX_EFFECT_ID_UTF8_BYTES); }

        public static void encode(BuffTogglePacket msg, FriendlyByteBuf buf) {
            // P3 CLI-08：与 decode 的 readUtf(64) 对称。超长/非法 ID 编码为空串（服务端校验直接丢弃），
            // 不让 writeUtf 在客户端编码期抛异常断连；正常发送路径已由 sendBuffToggle/UI 前置拦截
            buf.writeUtf(isEncodableBuffId(msg.effectId) ? msg.effectId : "", MAX_EFFECT_ID_UTF8_BYTES);
        }

        public static BuffTogglePacket decode(FriendlyByteBuf buf) {
            return new BuffTogglePacket(buf);
        }

        public static void handle(BuffTogglePacket msg, Supplier<NetworkEvent.Context> ctx) {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                ctx.get().setPacketHandled(true);
                return;
            }
            runOnServer(ctx, player -> {
                // 门禁补全：黑名单只对恩赐永驻有意义，需能力启用；effectId 必须是已注册效果，
                // 否则任意字符串会永久写入 persistentData 撑大 NBT
                if (!AdventureProgressCapability.isAdventurer(player)
                    && !AdventureProgressCapability.isFullyUnlocked(player)) return;
                var progressOpt = AdventureProgressCapability.getAdventureProgress(player);
                if (progressOpt.isEmpty()) return;
                if (!AbilityGate.isActive(progressOpt.get(), AbilityIds.PERPETUAL_BLESSING)) return;
                // P3 CLI-08：编码/解码统一 64 字节上限；空串/超长/未注册效果直接丢弃，
                // 在限频与落库之前早退，不占窗口也不回包
                if (!isEncodableBuffId(msg.effectId)) return;
                ResourceLocation effectKey = ResourceLocation.tryParse(msg.effectId);
                if (effectKey == null
                    || !net.minecraftforge.registries.ForgeRegistries.MOB_EFFECTS.containsKey(effectKey)) return;
                // [审查修 v1.4.9.8] 限频检查/写入下移到门禁之后（依据
                // docs/review/v1.4.9.7/13-verify-event.md 原 #8）：原实现 put 位于冒险者/能力
                // 门禁之前，任何玩家（含从未佩戴饰品的新号）每 5 tick 发一次本包即可在表里
                // 留下一条记录。移到门禁后，只有真正会执行落库+回包路径的玩家才进表。
                var server = player.getServer();
                if (server != null) {
                    // 审查修 P3#2：5 tick 限频（每包 persistentData 读写 + 回包放大）
                    long now = server.getTickCount();
                    java.util.UUID uuid = player.getUUID();
                    Long last = BUFF_TOGGLE_COOLDOWN.get(uuid);
                    if (last != null && now - last < 5) {
                        // P2-39：请求合法但命中限频——按 20 tick 节流回发权威黑名单，
                        // 避免客户端点击无反馈/与持久状态脱节，同时不给恶意刷包放大回包量
                        if (tryAcquireCorrectionSync(BUFF_RESYNC_THROTTLE, uuid, now)) {
                            sendBlacklist(player);
                        }
                        return;
                    }
                    // 容量兜底：与同文件 TOGGLE_COOLDOWN / SYNC_REQUEST_COOLDOWN /
                    // SKILL_COOLDOWN / SWITCH_COOLDOWN 四表口径一致（登出清理之外的第二道防线，
                    // 防会话异常结束导致登出事件未触发时条目累积）
                    if (BUFF_TOGGLE_COOLDOWN.size() > 2048) {
                        BUFF_TOGGLE_COOLDOWN.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
                    }
                    BUFF_TOGGLE_COOLDOWN.put(uuid, now);
                }
                BuffExclusionManager.toggleBuffExclusion(player, msg.effectId);
                sendBlacklist(player);
            });
        }

        /** 向该玩家回发完整 Buff 排除列表（S2C 权威状态） */
        private static void sendBlacklist(ServerPlayer player) {
            Set<String> updated = BuffExclusionManager.getBuffExclusionSet(player);
            INSTANCE.send(PacketDistributor.PLAYER.with(() -> player),
                new BuffBlacklistSyncPacket(updated));
        }
    }

    /** 双向：request=true 客户端请求同步；request=false 服务端响应完整排除列表 */
    public static class BuffBlacklistSyncPacket {
        public final boolean request;
        public final Set<String> blacklist;

        /** 客户端请求同步 */
        public BuffBlacklistSyncPacket(boolean request) {
            this.request = request;
            this.blacklist = Set.of();
        }

        /** 服务端响应 */
        public BuffBlacklistSyncPacket(Set<String> blacklist) {
            this.request = false;
            this.blacklist = blacklist;
        }

        public BuffBlacklistSyncPacket(FriendlyByteBuf buf) {
            this.request = buf.readBoolean();
            int size = buf.readVarInt();
            // 解码钳制（按方向区分）：
            //  C2S 请求（request=true）：黑名单应为空，钳 128 防伪造包把 size 撑到 VarInt 上限
            //    （2.68 亿）OOM 服务端——decode 在网络线程先于 handle 的方向防御执行，必须钳制；
            //  S2C 响应（request=false）：服务端发的完整排除列表，大型整合包效果数可能超 128，
            //    钳 2048 仅防异常包，不截断合法数据
            int cap = this.request ? 128 : 2048;
            if (size > cap) size = cap;
            Set<String> set = new HashSet<>();
            for (int i = 0; i < size; i++) set.add(buf.readUtf(64));
            this.blacklist = set;
        }

        public static void encode(BuffBlacklistSyncPacket msg, FriendlyByteBuf buf) {
            buf.writeBoolean(msg.request);
            // 对称限长（v1.4.0 审查修复；v1.4.9.5 语义对齐）：与 decode 的 readUtf(64)
            // 对齐——readUtf/writeUtf 的 64 是 UTF-8 字节数（超限抛异常），过滤判据
            // 必须同按字节数：原按 UTF-16 字符数过滤，22 个非 ASCII 字符（66 字节）
            // 即通过过滤后在 writeUtf 编码期炸包。纵深口径与
            // BuffExclusionManager.parseFromNbt 的字节侧过滤三点对齐
            int count = 0;
            for (String s : msg.blacklist) {
                if (isEncodableKey(s)) count++;
            }
            buf.writeVarInt(count);
            for (String s : msg.blacklist) {
                if (isEncodableKey(s)) buf.writeUtf(s, 64);
            }
        }

        /** encode 过滤判据：非 null 且 UTF-8 字节数 ≤ 64（与 readUtf(64) 同量纲）。 */
        private static boolean isEncodableKey(String s) {
            return s != null && s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 64;
        }

        public static BuffBlacklistSyncPacket decode(FriendlyByteBuf buf) {
            return new BuffBlacklistSyncPacket(buf);
        }

        public static void handle(BuffBlacklistSyncPacket msg, Supplier<NetworkEvent.Context> ctx) {
            // 方向防御：request=true 只能由服务端处理（C2S），request=false 只能由客户端处理（S2C）
            // 语义与方向矛盾说明是伪造包，直接丢弃
            boolean toClient = ctx.get().getDirection() == NetworkDirection.PLAY_TO_CLIENT;
            if (msg.request == toClient) {
                ctx.get().setPacketHandled(true);
                return;
            }
            if (msg.request) {
                // 客户端→服务端：请求同步（v1.4.0 审查修复补限频：每次处理都读
                // persistentData + 回发全量列表，与 AdventureSyncRequestPacket 的
                // 放大场景相同——复用其 20 tick 冷却表，语义一致且登出清理已覆盖）
                runOnServer(ctx, player -> {
                    // 审查修 v1.4.9.10：切 player.getServer() 并显式判空（与 DoubleJumpPacket
                    // 同款）——getCurrentServer() 在服务端关停/切换窗口可能返回 null，
                    // NPE 落在 enqueueWork 任务里会整包静默失败
                    var server = player.getServer();
                    if (server == null) return;
                    long now = server.getTickCount();
                    Long last = AdventureSyncRequestPacket.SYNC_REQUEST_COOLDOWN.get(player.getUUID());
                    if (last != null && now - last < 20) return; // 1s 限频，静默丢弃
                    AdventureSyncRequestPacket.SYNC_REQUEST_COOLDOWN.put(player.getUUID(), now);
                    Set<String> blacklist = BuffExclusionManager.getBuffExclusionSet(player);
                    INSTANCE.send(PacketDistributor.PLAYER.with(() -> player),
                        new BuffBlacklistSyncPacket(blacklist));
                });
            } else {
                // 服务端→客户端：接收完整排除列表（客户端动作在 ClientPacketActions——
                // 本类在服务端注册网络时即被加载，字节码不得直引客户端类，v1.4.9.4 dist 隔离）
                ctx.get().enqueueWork(() -> ClientPacketActions.applyBuffBlacklist(msg.blacklist));
                ctx.get().setPacketHandled(true);
            }
        }
    }

    /** 服务端→客户端：冒险进度 Capability 同步 */
    public static class AdventureSyncPacket {
        private final CompoundTag data;

        public AdventureSyncPacket(CompoundTag data) {
            this.data = data;
        }

        public static void encode(AdventureSyncPacket msg, FriendlyByteBuf buf) {
            buf.writeNbt(msg.data);
        }

        public static AdventureSyncPacket decode(FriendlyByteBuf buf) {
            return new AdventureSyncPacket(buf.readNbt());
        }

        public static void handle(AdventureSyncPacket msg, Supplier<NetworkEvent.Context> ctx) {
            // 方向防御：本包只能由客户端处理（S2C），专用服务器上执行会 NPE 崩溃
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_CLIENT || msg.data == null) {
                ctx.get().setPacketHandled(true);
                return;
            }
            ctx.get().enqueueWork(() -> ClientPacketActions.applyAdventureSync(msg.data));
            ctx.get().setPacketHandled(true);
        }
    }

    /** 客户端→服务端：切换能力开关 */
    public static class AbilityTogglePacket {
        public final String id;

        public AbilityTogglePacket(String id) { this.id = id; }

        public AbilityTogglePacket(FriendlyByteBuf buf) { this.id = buf.readUtf(64); }

        public static void encode(AbilityTogglePacket msg, FriendlyByteBuf buf) {
            buf.writeUtf(msg.id);
        }

        public static AbilityTogglePacket decode(FriendlyByteBuf buf) {
            return new AbilityTogglePacket(buf);
        }

        /** 限频表：玩家 UUID -> 上次处理请求的服务端全局 tick。
         *  每次 toggle 服务端都会回发全量 Capability NBT（含里程碑元数据，KB 级），
         *  恶意客户端快速来回 toggle 会放大服务器→客户端流量——限 5 tick（0.25s）一次
         *  （间隔不影响正常 UI 点击节奏）。用全局 tick 而非维度 gameTime：跨维度基准错位。 */
        static final java.util.Map<java.util.UUID, Long> TOGGLE_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();
        /** 合法 toggle 被 5 tick 限频丢弃时的权威同步回发节流表（P2-39；登出清理走 clearCooldowns） */
        static final java.util.Map<java.util.UUID, Long> TOGGLE_RESYNC_THROTTLE =
            new java.util.concurrent.ConcurrentHashMap<>();

        public static void handle(AbilityTogglePacket msg, Supplier<NetworkEvent.Context> ctx) {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                ctx.get().setPacketHandled(true);
                return;
            }
            runOnServer(ctx, player -> {
                if (AdventureProgressCapability.isAdventurer(player)
                    || AdventureProgressCapability.isFullyUnlocked(player)) {
                    // 审查修 P3（放大面）：未知 id / 未解锁 id 直接丢弃，不再触发下方
                    // 全量 syncToClient（含里程碑元数据的 KB 级 Capability NBT）——恶意
                    // 客户端按限频下限每 5 tick 刷无效包即可稳定换取约 4 次/秒的 KB 级回包。
                    // 注意不能用 toggleAbility 的返回值收口：它返回的是"新启用态"，
                    // 关闭能力时同样返回 false，会被误判为无变更而吞掉同步
                    var toggleProgress = AdventureProgressCapability.getAdventureProgress(player);
                    if (toggleProgress.isEmpty() || !toggleProgress.get().isAbilityUnlocked(msg.id)) return;
                    // [审查修 v1.4.9.10] 限频检查/写入整体下移到本门禁之后（与 v1.4.9.8 已修的
                    // BuffToggle 同口径）：原实现 put 位于冒险者/解锁门禁之前，未佩戴饰品的新号
                    // 或未解锁该能力的玩家每 5 tick 发一包即可在表里留记录、占掉限频窗口，使
                    // 紧接着的真实 toggle 被静默丢弃。此处是该表唯一写入点，勿再补第二处 put
                    var server = player.getServer();
                    if (server == null) return;
                    long now = server.getTickCount();
                    Long last = TOGGLE_COOLDOWN.get(player.getUUID());
                    if (last != null && now - last < 5) {
                        // P2-39：请求已通过冒险者/已解锁门禁，仅因 5 tick 限频被丢弃——
                        // 按 20 tick 节流回发权威 Capability（KB 级全量 NBT），客户端据此回滚/确认，
                        // 恶意刷包最多每 20 tick 多换一次回包（正常受理本身仍限 5 tick）
                        if (tryAcquireCorrectionSync(TOGGLE_RESYNC_THROTTLE, player.getUUID(), now)) {
                            SyncUtil.syncToClient(player);
                        }
                        return;
                    }
                    if (TOGGLE_COOLDOWN.size() > 2048) {
                        TOGGLE_COOLDOWN.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
                    }
                    TOGGLE_COOLDOWN.put(player.getUUID(), now);
                    AdventureProgressCapability.toggleAbility(player, msg.id);
                    SyncUtil.syncToClient(player);
                    // persistentData 第二层同步（约定 7 三层备份，v1.4.0 补；P2-42 补齐 SkillSwitch 后
                    // 本路径不再是唯一补点）：若 toggle 后服务器崩溃且 ForgeCaps 恰未落盘，登录恢复
                    // 会读过期快照，手动关闭的能力被"复活"
                    AdventureProgressCapability.getAdventureProgress(player)
                        .ifPresent(p -> SyncUtil.syncCapabilityToPersistent(player, p));

                    // 翱翔 toggle 后立即同步 mayfly，不等下一 tick handler
                    if (AbilityIds.SOAR.equals(msg.id)) {
                        boolean enabled = AdventureProgressCapability.getAdventureProgress(player)
                            .map(p -> p.isAbilityEnabled(AbilityIds.SOAR)).orElse(false);
                        PlayerStateHandler.applySoarState(player, enabled);
                    }
                }
            });
        }
    }

    /** 客户端→服务端：冒险进度同步请求（服务端限频 1s 一次后回发全量 Capability） */
    public static class AdventureSyncRequestPacket {
        public AdventureSyncRequestPacket() {}

        public AdventureSyncRequestPacket(FriendlyByteBuf buf) {}

        public static void encode(AdventureSyncRequestPacket msg, FriendlyByteBuf buf) {}

        public static AdventureSyncRequestPacket decode(FriendlyByteBuf buf) {
            return new AdventureSyncRequestPacket(buf);
        }

        /** 限频表：玩家 UUID -> 上次处理请求的服务端全局 tick（ServerLifecycleHooks）。
         *  每次处理都会回发全量 Capability NBT（含里程碑元数据，KB 级），
         *  恶意客户端刷请求会放大服务器→客户端流量——限 1s（20 tick）一次。
         *  用全局 tick 而非维度 gameTime：1.20.1 每维度计时独立，跨维度会基准错位。
         *  put 时顺带清理超时条目（防长期服务器 UUID 累积） */
        static final java.util.Map<java.util.UUID, Long> SYNC_REQUEST_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();

        public static void handle(AdventureSyncRequestPacket msg, Supplier<NetworkEvent.Context> ctx) {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                ctx.get().setPacketHandled(true);
                return;
            }
            runOnServer(ctx, player -> {
                // 审查修 v1.4.9.10：切 player.getServer() 并显式判空（与 DoubleJumpPacket 同款）
                var server = player.getServer();
                if (server == null) return;
                long now = server.getTickCount();
                Long last = SYNC_REQUEST_COOLDOWN.get(player.getUUID());
                if (last != null && now - last < 20) return; // 1s 限频，静默丢弃
                if (SYNC_REQUEST_COOLDOWN.size() > 2048) {
                    SYNC_REQUEST_COOLDOWN.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
                }
                SYNC_REQUEST_COOLDOWN.put(player.getUUID(), now);
                SyncUtil.syncToClient(player);
            });
        }
    }

    /** 客户端→服务端：释放主动技能 */
    public static class ActiveSkillPacket {
        public final int skillIndex;

        public ActiveSkillPacket(int skillIndex) { this.skillIndex = skillIndex; }

        public ActiveSkillPacket(FriendlyByteBuf buf) { this.skillIndex = buf.readVarInt(); }

        public static void encode(ActiveSkillPacket msg, FriendlyByteBuf buf) {
            buf.writeVarInt(msg.skillIndex);
        }

        public static ActiveSkillPacket decode(FriendlyByteBuf buf) {
            return new ActiveSkillPacket(buf);
        }

        /** 限频表：与 AbilityTogglePacket 同理——每次释放都会执行服务端 AABB 实体查询
         *  （collectJudgmentTargets），恶意刷包放大查询开销（效果本身有 CD/GCD 强校验，
         *  伪造包无法绕过冷却，这里只防查询放大）。
         *  P2-39：窗口由 5 tick 降为 1 tick——原 5 tick 会静默丢弃“审判空放后立即重按”的
         *  合法请求（空放不设 CD/GCD，客户端预检也放行）；本包每次请求不回发网络包，最坏
         *  放大 = 每玩家每 tick 一次 AABB 查询，与正常 tick 级操作同量级。 */
        static final int SKILL_COOLDOWN_TICKS = 1;
        static final java.util.Map<java.util.UUID, Long> SKILL_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();

        public static void handle(ActiveSkillPacket msg, Supplier<NetworkEvent.Context> ctx) {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                ctx.get().setPacketHandled(true);
                return;
            }
            runOnServer(ctx, player -> {
                // [审查修 v1.4.9.10] 能力门禁前移（与 v1.4.9.8 的 BuffToggle 同口径）：
                // ActiveSkillHandler.handleSkillRelease 首行就是同一门禁（isActive），原实现
                // 却在门禁之前检查+写入限频表——非冒险者/未解锁 active_skill 的请求同样占掉
                // 5 tick 窗口，使紧随其后的真实释放被静默丢弃。判据复用 AbilityGate 同一断言
                if (!AbilityGate.isAbilityActive(player, AbilityIds.ACTIVE_SKILL)) return;
                // 审查修 v1.4.9.10：显式判空，与 DoubleJumpPacket 同款（getCurrentServer 可返回 null）
                var server = player.getServer();
                if (server == null) return;
                long now = server.getTickCount();
                Long last = SKILL_COOLDOWN.get(player.getUUID());
                if (last != null && now - last < SKILL_COOLDOWN_TICKS) return; // 同 tick 重复包丢弃（空放不占 5 tick 窗口）
                if (SKILL_COOLDOWN.size() > 2048) {
                    SKILL_COOLDOWN.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
                }
                SKILL_COOLDOWN.put(player.getUUID(), now);
                ActiveSkillHandler.handleSkillRelease(player, msg.skillIndex);
            });
        }
    }

    /** 客户端→服务端：切换主动技能索引（0=审判，1=庇护）——服务端持久化后回同步，解决切换被任意 sync 覆盖的问题 */
    public static class SkillSwitchPacket {
        public final int skillIndex;

        public SkillSwitchPacket(int skillIndex) { this.skillIndex = skillIndex; }

        public SkillSwitchPacket(FriendlyByteBuf buf) { this.skillIndex = buf.readVarInt(); }

        public static void encode(SkillSwitchPacket msg, FriendlyByteBuf buf) {
            buf.writeVarInt(msg.skillIndex);
        }

        public static SkillSwitchPacket decode(FriendlyByteBuf buf) {
            return new SkillSwitchPacket(buf);
        }

        /** 限频表：与 AbilityTogglePacket 同理——每次切换都会回发全量同步，限 5 tick 一次 */
        static final java.util.Map<java.util.UUID, Long> SWITCH_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();
        /** 合法切换被 5 tick 限频丢弃时的权威同步回发节流表（P2-39；登出清理走 clearCooldowns） */
        static final java.util.Map<java.util.UUID, Long> SWITCH_RESYNC_THROTTLE =
            new java.util.concurrent.ConcurrentHashMap<>();

        public static void handle(SkillSwitchPacket msg, Supplier<NetworkEvent.Context> ctx) {
            if (ctx.get().getDirection() != NetworkDirection.PLAY_TO_SERVER) {
                ctx.get().setPacketHandled(true);
                return;
            }
            runOnServer(ctx, player -> {
                if (AdventureProgressCapability.isAdventurer(player)
                    || AdventureProgressCapability.isFullyUnlocked(player)) {
                    AdventureProgressCapability.getAdventureProgress(player).ifPresent(progress -> {
                        if (progress.isAbilityEnabled(AbilityIds.ACTIVE_SKILL)) {
                            // 审查修（遗漏补，与 AbilityTogglePacket 同款放大面）：非法索引丢弃、
                            // 索引未变化直接 return——原实现把任意值强转为 0/1 后无条件落库并回发
                            // KB 级全量 NBT，恶意客户端每 5 tick（限频下限）刷同值即可稳定换取
                            // 约 4 次/秒的 KB 级回包。有效技能槽为 0..1（HUD 同为两槽）
                            if (msg.skillIndex < 0 || msg.skillIndex > 1) return;
                            if (progress.getActiveSkillIndex() == msg.skillIndex) return;
                            // [审查修 v1.4.9.10] 限频检查/写入下移到门禁与「无变更早退」之后
                            // （与 v1.4.9.8 已修的 BuffToggle 同口径）：原实现位于门禁之前，
                            // 未激活玩家、非法索引、同值请求都会占掉 5 tick 窗口。移到此处后
                            // 只有真正会落库 + 回发 KB 级 NBT 的请求才进表；本处 put 为该表
                            // 唯一写入点，勿再补第二处
                            var server = player.getServer();
                            if (server == null) return;
                            long now = server.getTickCount();
                            Long last = SWITCH_COOLDOWN.get(player.getUUID());
                            if (last != null && now - last < 5) {
                                // P2-39：合法切换被 5 tick 限频丢弃 -> 按 20 tick 节流回发权威 Capability
                                // （客户端 Y 切换已不再乐观改写本地 index，回包用于确认/纠正显示）
                                if (tryAcquireCorrectionSync(SWITCH_RESYNC_THROTTLE, player.getUUID(), now)) {
                                    SyncUtil.syncToClient(player);
                                }
                                return;
                            }
                            if (SWITCH_COOLDOWN.size() > 2048) {
                                SWITCH_COOLDOWN.values().removeIf(t -> now - t > 6000); // 5 分钟超时清理
                            }
                            SWITCH_COOLDOWN.put(player.getUUID(), now);
                            progress.setActiveSkillIndex(msg.skillIndex);
                            // P2-42：技能索引写入后同步第二层 persistentData 备份（约定 7 三层备份），
                            // 与 toggle / 技能释放同口径——否则崩溃后走 persistentData 兜底恢复时
                            // activeSkillIndex 回退到上次备份的旧值
                            SyncUtil.syncCapabilityToPersistent(player, progress);
                            // 回发权威同步（v1.4.0 审查修复：移入门禁内）——客户端 Y 切换不再乐观
                            // 改写本地 index，受理后由本同步落地并刷新 HUD；限频拒绝路径见上方
                            // 节流回发。回发 KB 级 NBT 仅对已通过门禁/索引变化/限频的请求执行
                            SyncUtil.syncToClient(player);
                        }
                    });
                }
            });
        }
    }
}
