package com.ayin90723.adventure_power.input;

import com.ayin90723.adventure_power.util.AbilityIds;
import com.ayin90723.adventure_power.capability.AdventureProgressCapability;
import com.ayin90723.adventure_power.network.NetworkHandler;
import com.ayin90723.adventure_power.ui.AdventureMainScreen;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.InputEvent.Key;
import net.minecraftforge.client.event.InputEvent.MouseButton.Pre;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber;
import net.minecraftforge.fml.common.Mod.EventBusSubscriber.Bus;

@EventBusSubscriber(value = Dist.CLIENT, bus = Bus.FORGE)
public class InputHandler {
   // 按键状态追踪器（封装玩家引用变化重置 + 上升沿检测）
   private static final KeyButton skillSwitch = new KeyButton();
   private static final KeyButton skillActivate = new KeyButton();

   // 玩家引用追踪（按重置分组）
   private static Player lastActiveSkillPlayer = null;

   /** 鼠标绑定开屏键同步打开的面板实例与按键；由 AdventureMainScreen.mouseClicked 首行一次性消费（P2-38）。 */
   private static AdventureMainScreen pendingOpenScreen = null;
   private static int pendingOpenButton = -1;
   private static long pendingOpenAtNanos = 0L;
   /** 开屏点击消费窗口：同一次 MouseHandler.onPress 内同步派发（远小于此值）；超时即作废，防异常路径下误吞后续正常点击 */
   private static final long OPENING_CLICK_CONSUME_WINDOW_NANOS = 100_000_000L;

   @SubscribeEvent
   public static void onKeyInput(Key event) {
      Minecraft mc = Minecraft.getInstance();
      if (mc.player == null || mc.level == null) return;
      // P 键：冒险统一面板（开关式：已打开则关闭，避免重建面板跳回能力 tab）
      // 注意：屏幕打开期间 KeyMapping.isDown() 恒 false（按键状态冻结 + setScreen 时
      // releaseAll 清空），原 consumePress 的"已打开则关闭"分支不可达——
      // 改用输入事件 key/action 直接匹配（action==1 = GLFW_PRESS，过滤长按 REPEAT）。
      // 仅匹配键盘类型绑定：InputEvent.Key 只由键盘触发，鼠标绑定走 onMouseButton
      InputConstants.Key bound = ClientModEvents.ABILITY_MANAGEMENT.getKey();
      if (bound.getType() == InputConstants.Type.KEYSYM
          && event.getKey() == bound.getValue() && event.getAction() == 1) {
         handleAbilityScreenKey(mc);
      }

      // 玩家引用变化 -> 重置技能按键状态（移到门禁块外：持饰品按住 Y 卸下饰品时
      // 门禁块外松开 lastPressed 不更新，重新戴上后按下会丢上升沿——极边缘 UX 修复）
      if (mc.player != lastActiveSkillPlayer) {
         lastActiveSkillPlayer = mc.player;
         skillSwitch.reset();
         skillActivate.reset();
      }

      // 主动技能 - 门禁检查（体验预检，服务端另有校验）
      // 屏幕打开（聊天/物品栏/面板等）时忽略技能键：InputEvent.Key 不受 screen 门控，
      // 聊天框打字输入 g/y 会真实触发技能释放/切换（服务端无屏幕概念，照常执行）
      if (mc.screen != null) {
         // 屏幕打开时 setScreen 触发 KeyMapping.releaseAll（isDown 恒 false），期间
         // 松开按键不会更新 KeyButton.lastPressed——残留 true 会让关屏后首次按下
         // 判定为"仍按住"而丢失上升沿。屏幕期间直接重置边沿状态（v1.4.0 审查修复）
         skillSwitch.reset();
         skillActivate.reset();
         return;
      }
      if (!isSkillUser(mc.player)) return;
      if (skillSwitch.consumePress(ClientModEvents.SKILL_SWITCH.isDown())) {
         requestSkillSwitch(mc);
      }
      if (skillActivate.consumePress(ClientModEvents.SKILL_ACTIVATE.isDown())) {
         requestSkillActivate(mc);
      }
   }

   /** 主动技能客户端体验预检门禁（服务端另有校验）。 */
   private static boolean isSkillUser(Player player) {
      return AdventureProgressCapability.isAdventurer(player)
          || AdventureProgressCapability.isFullyUnlocked(player);
   }

    /**
     * Y 键：请求切换主动技能。
     * <p>v1.4.9.11 二次审验 AUDx-01：恢复本地乐观改写 activeSkillIndex——
     * 若等 S2C 权威同步回来才改本地索引，高延迟/单机跨 tick 窗口内 Y→G 连按时 G 的
     * 预检与发包仍携带旧索引，服务端按包内索引释放切换前的旧技能；快速双击 Y 也会
     * 因两次都从同一旧值计算 next 而丢失回切。服务端仍是权威：受理/限频纠正/拒绝
     * 路径通过同步包回发真实索引，{@code ClientPacketActions.applyAdventureSync} 落地
     * 覆盖乐观值并触发 HUD 切换提示。
     */
    private static void requestSkillSwitch(Minecraft mc) {
       mc.player.getCapability(AdventureProgressCapability.CAPABILITY).ifPresent(progress -> {
          if (progress.isAbilityEnabled(AbilityIds.ACTIVE_SKILL)) {
             int next = progress.getActiveSkillIndex() == 0 ? 1 : 0;
             progress.setActiveSkillIndex(next); // 乐观更新：G 预检/发包立即看到新索引
             NetworkHandler.sendSkillSwitch(next); // 服务端校验/持久化 + 回同步
          }
       });
   }

   /** G 键：客户端 GCD/冷却预检后请求释放当前选中的主动技能（服务端权威校验）。 */
   private static void requestSkillActivate(Minecraft mc) {
      mc.player.getCapability(AdventureProgressCapability.CAPABILITY).ifPresent(progress -> {
         if (!progress.isAbilityEnabled(AbilityIds.ACTIVE_SKILL)) return;
         long currentTime = mc.level.getGameTime();
         // 客户端预检：GCD
         long gcdEnd = progress.getActiveSkillGcdEnd();
         if (gcdEnd > 0 && currentTime < gcdEnd) return;
         int idx = progress.getActiveSkillIndex();
         // 客户端预检：对应技能冷却
         if (idx == 0) {
            long cd = progress.getJudgmentCooldownEnd();
            if (cd > 0 && currentTime < cd) return;
         } else {
            long cd = progress.getSanctuaryCooldownEnd();
            if (cd > 0 && currentTime < cd) return;
         }
         NetworkHandler.sendActiveSkill(idx);
      });
   }

   /**
    * P 键打开/关闭冒险统一面板（键盘与鼠标绑定共用）。
    * 其他屏幕（聊天/物品栏等）打开时忽略，避免误触面板。
    */
   private static void handleAbilityScreenKey(Minecraft mc) {
      if (mc.screen instanceof AdventureMainScreen) {
         mc.setScreen(null);
      } else if (mc.screen == null) {
         if (isSkillUser(mc.player)) {
            mc.setScreen(new AdventureMainScreen());
         } else {
            AdventureProgressCapability
               .requestSyncAndOpenScreen(AdventureProgressCapability.PENDING_ABILITY);
         }
      }
   }

   /**
    * 鼠标键输入路径（P2-38 / CLI-07）：
    * <ul>
    *   <li>P 键（鼠标绑定）：InputEvent.Key 仅由键盘触发，这里补鼠标路径；该事件在
    *       MouseHandler.onPress 最开头触发（先于新屏幕的 mouseClicked）——只处理无屏幕时
    *       打开、不处理面板打开时的鼠标按键，并登记本次开屏点击供新面板首行消费，
    *       避免同一次按下穿透到标签/能力行/Buff 行。</li>
    *   <li>Y/G 键（鼠标绑定）：按下时直接触发与键盘轮询相同的请求方法，并同步
    *       KeyButton 边沿状态避免随后键盘事件重复触发；松开时复位边沿。</li>
    * </ul>
    */
    @SubscribeEvent
    public static void onMouseButton(Pre event) {
       // 二次审验 AUDx-04：Forge 对监听抽象基类 MouseButton 的处理器在 Pre/Post 各派发一次，
       // 鼠标绑定 Y/G 会重复请求/发包；订阅具体子类 Pre 后每次按下只处理一次。
       Minecraft mc = Minecraft.getInstance();
      if (mc.player == null || mc.level == null) return;
      int button = event.getButton();
      int action = event.getAction();

      if (action == 0) {
         // 松开：复位绑定到该鼠标键的技能边沿状态
         InputConstants.Key switchBound = ClientModEvents.SKILL_SWITCH.getKey();
         if (switchBound.getType() == InputConstants.Type.MOUSE && switchBound.getValue() == button) {
            skillSwitch.reset();
         }
         InputConstants.Key activateBound = ClientModEvents.SKILL_ACTIVATE.getKey();
         if (activateBound.getType() == InputConstants.Type.MOUSE && activateBound.getValue() == button) {
            skillActivate.reset();
         }
         return;
      }
      if (action != 1 || mc.screen != null) return;

      InputConstants.Key screenBound = ClientModEvents.ABILITY_MANAGEMENT.getKey();
      if (screenBound.getType() == InputConstants.Type.MOUSE && button == screenBound.getValue()) {
         handleAbilityScreenKey(mc);
         if (mc.screen instanceof AdventureMainScreen opened) {
            // Forge 在本事件返回后仍会把同一次按下派发给新屏幕 -> 登记待消费（P2-38）
            pendingOpenScreen = opened;
            pendingOpenButton = button;
            pendingOpenAtNanos = System.nanoTime();
         }
      }
      if (mc.screen != null) return;

      if (!isSkillUser(mc.player)) return;
      InputConstants.Key switchBound = ClientModEvents.SKILL_SWITCH.getKey();
      if (switchBound.getType() == InputConstants.Type.MOUSE && button == switchBound.getValue()) {
         skillSwitch.consumePress(true); // 标记已按下，防后续键盘事件轮询 isDown 再触发一次
         requestSkillSwitch(mc);
      }
      InputConstants.Key activateBound = ClientModEvents.SKILL_ACTIVATE.getKey();
      if (activateBound.getType() == InputConstants.Type.MOUSE && button == activateBound.getValue()) {
         skillActivate.consumePress(true);
         requestSkillActivate(mc);
      }
   }

   /**
    * 消费「鼠标绑定开屏键按下」与随后派发到新面板的同一次点击（P2-38）。
    * 仅当调用方就是本次开屏创建的屏幕实例且按键一致时返回 true；标记一次性清除，
    * 不会影响之后正常的面板点击。
    */
   public static boolean consumeOpeningClick(Object screen, int button) {
      AdventureMainScreen pending = pendingOpenScreen;
      if (pending == null) return false;
      int pendingButton = pendingOpenButton;
      long pendingAt = pendingOpenAtNanos;
      pendingOpenScreen = null;
      pendingOpenButton = -1;
      pendingOpenAtNanos = 0L;
      if (System.nanoTime() - pendingAt > OPENING_CLICK_CONSUME_WINDOW_NANOS) return false;
      return pending == screen && pendingButton == button;
   }

   /** 断线/退出世界：清静态玩家引用与按键/开屏状态（由 ClientSessionEvents 调用，P2-41）。 */
   static void resetClientSession() {
      lastActiveSkillPlayer = null;
      skillSwitch.reset();
      skillActivate.reset();
      pendingOpenScreen = null;
      pendingOpenButton = -1;
      pendingOpenAtNanos = 0L;
   }
}
