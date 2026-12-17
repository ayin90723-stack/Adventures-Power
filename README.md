<!-- 语言切换 -->
<div align="right">

[**简体中文**](README.md) · [English](README_EN.md)

</div>

# 冒险的力量 (Adventure's Power)

> **力量属于冒险者自身，而非装备上的附魔。**
>
> 经历 10 个里程碑，解锁 30 种内在能力。当旅程走到尽头，觉醒之力将让你超越凡人之躯。

[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1-80BA15?logo=data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAYAAAAf8/9hAAAABHNCSVQICAgIfAhkiAAAAAlwSFlzAAAAbwAAAG8B8aLcQwAAABl0RVh0U29mdHdhcmUAd3d3Lmlua3NjYXBlLm9yZ5vuPBoAAAEESURBVDiNpZMxTsNAEEX/rNeOAwUlHVdA4gJcAokLUNDRcAQkLkCBaOgouQIVHReIxCRKApGd2Zn1UsTJIln8p5H+/Pk7OyuEEN5zzjkiss4555xzLggE3vuu67rneZ6P67qeOOc657TWJEmSYNu253meX/M8v5JS3gkhMGstAEBEFCEEcs65n6ZpehzH6+8FSimkaZq/OeeUUgpJkpytta9pmuZRFP1+HMcRIYQQEWGMQSmFaZqO4zi+CiEAAM/zAOccY4xBCOH3fd99338CwO/3ZVm+cM6vtdY/a61vhmH4TJJk4b0H5xze+/8T3G63T8653vt+v2/bdtd13UfTNK88SX13XfcqhPiQUt5LKXe73e6DbNv253k+v91u/xbzPB8ZY5i1Fv8AY60cDO1A9iUAAAAASUVORK5CYII=)](https://www.minecraft.net/)
[![Forge](https://img.shields.io/badge/Forge-47.4.10-F16436)](https://files.minecraftforge.net/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

---

## ⚠️ AI 生成内容免责声明

**本项目（包括所有源代码、文档、美术资源和设计方案）完全由 AI（Claude, Anthropic）生成，无人类编程干预。** 此声明既为透明告知，亦为使用免责：

- 代码已通过编译验证，结构遵循 Minecraft Forge / Mixin 最佳实践。
- 然而，AI 生成的代码可能存在未经实际游戏测试发现的潜在问题、边界情况或设计不一致。
- **使用风险自负。** 作者不对本软件的正确性、安全性或适用性作任何保证。
- 本项目是 AI 辅助游戏模组开发的一次实验。欢迎反馈、Bug 报告和贡献。

---

## 概述

**冒险的力量** 是一个 Minecraft Forge 1.20.1 模组，以 **冒险旅程驱动能力成长**。力量不来自装备附魔，不来自等级数值——力量源于你走过的路、击败的敌人、征服的维度。

- 🎯 **10 个里程碑** — 从度过第一夜到获得鞘翅
- ⚡ **30 种内在能力** — 闪避、飞行、吸血、免死、真实伤害……全部可自由开关
- 🌟 **第 11 阶段「冒险者的觉醒」** — 全部 30 种能力获得觉醒强化（机制质变或数值强化）
- 🎛️ **全能力自由开关** — 按 P 键打开统一面板，想用什么自己决定
- 📦 **数据驱动里程碑** — 里程碑与解锁条件由数据包 JSON 定义，可自由定制
- ⚙️ **高度可配置** — 所有倍率、概率、持续时间均可在 TOML 配置文件中调整

---

## 冒险旅程

### 冒险饰品：旅程的见证者

首次登录时自动获得 **「冒险的开始」**，直接放入背包（背包满时掉落在脚下）；可装备到 Curios 身体栏位。只要饰品位于背包、盔甲、副手或 Curios 栏位中即视为持有并自动激活冒险者身份，通过 P 键统一面板（冒险进度标签）或饰品 tooltip 查看里程碑进度与已解锁能力。

```
玩家首次登录
  ↓
自动获得「冒险的开始」→ 放入背包并持有即激活冒险者身份（可装备到 Curios 身体栏位）
  ↓
逐步完成 10 个里程碑（任意顺序，P 键面板查看进度）
  ↓
全部里程碑达成 →「冒险的开始」自动进化为「冒险的终点」
  ↓
激活「冒险者的觉醒」—— 全部 30 种能力 + 觉醒强化
```

### 10 个里程碑

| 阶段 | ID | 名称 | 解锁条件 | 解锁能力 |
|:-----:|-----|------|---------|---------|
| 1 | `first_night` | 🌙 初次夜冕 | 在夜晚中存活到天明 | 灵巧、大地之力 |
| 2 | `first_death` | 💀 初尝败绩 | 第一次死亡 | 虚空踏步、休养生息 |
| 3 | `first_trade` | 🤝 初次交易 | 与村民完成一次交易 | 灵魂绑定、不动如山、加速 |
| 4 | `first_deep` | ⛏️ 初探地底 | 到达 Y<0 的深层世界 | 全视之眼、无形之手、磁吸 |
| 5 | `first_enchant` | ✨ 初次附魔 | 完成原版成就「附魔师」 | 不朽装备、鸿运当头、经验加成 |
| 6 | `nether` | 🔥 炽热之门 | 完成原版成就「进入下界」 | 环境免疫、嗜血、伤害抗性 |
| 7 | `wither` | 💀 凋零之陨 | 击杀凋零 | 禁疗之触、坚韧之躯、死亡抗拒 |
| 8 | `warden` | 👁️ 幽匿之惧 | 击杀监守者 | 受击坚韧、净魂、满载而归 |
| 9 | `dragon` | 🐉 终末之翼 | 完成原版成就「解放末地」 | 翱翔、淬魂之力、破敌之眼、恩赐永驻 |
| 10 | `elytra` | 🪶 苍穹之证 | 完成原版成就「天空是极限」 | 影杀、真实血量、拒绝篡改、旅者之力 |

> 里程碑解锁条件由数据包 `milestones.json` 驱动（原版成就或自定义触发器），支持 `/reload` 热更新与数据包自定义（`merge` 合并 / `enabled:false` 禁用 / `disabled_abilities` 能力黑名单），详见 `docs/datapack-guide.md`。

---

## 30 种能力

| 能力 | 效果 | 觉醒强化 |
|------|------|---------|
| **灵巧** | 概率完全闪避伤害 | 闪避率 95% |
| **大地之力** | 提升挖掘速度 | 挖掘速度 2.625×，无视水中/空中挖掘惩罚 |
| **恩赐永驻** | 正面效果低于阈值时自动续期 | 正面效果无法被驱散 |
| **虚空踏步** | 空中二段跳 | 御风：疾跑时朝视角冲刺 |
| **休养生息** | 脱战后直写回血 + 恢复饱食度 | 脱战直写回血 +5HP/周期 |
| **灵魂绑定** | 死亡时保留正面效果 | 死亡不掉落经验 |
| **不动如山** | 减少击退距离 | 100% 击退抗性 |
| **加速** | 疾跑加速 + 降低疾跑饱食消耗 | 疾跑推开敌对生物 |
| **伤害抗性** | 减少所有受到的伤害 | 减伤 45% |
| **无形之手** | 增加方块交互距离 | 触及距离 +3.3 格 |
| **磁吸** | 自动吸取附近掉落物 | 吸取范围 +50%，经验球也吸入 |
| **全视之眼** | 夜视 + 去雾 + 免疫失明 | 威胁雷达显示周围敌对生物方位 |
| **不朽装备** | 装备耐久永不消耗 | 每件护甲 +2 护甲值，武器 +25% 伤害 |
| **鸿运当头** | 提升时运和抢夺等级（与工具自带叠加） | 时运/抢夺 +5 |
| **经验加成** | 拾取经验球经验倍率提升 | 经验倍率 ×1.5 |
| **环境免疫** | 免疫火焰、岩浆等环境伤害 | 免疫所有无源伤害 |
| **嗜血** | 攻击吸血，过量治疗转护盾 | 过量治疗转吸收护盾 |
| **禁疗之触** | 攻击禁止目标回血与复活 | 禁疗 + 易伤 20% |
| **坚韧之躯** | 提高最大生命值 | 最大生命 +15 |
| **受击坚韧** | 受击叠层获得减伤 | 最大 18 层减伤 |
| **净魂** | 免疫所有负面效果 | 周围敌对生物虚弱 II |
| **满载而归** | 击杀生物额外掉落每样一份 | 每样取最大数量 |
| **翱翔** | 获得创造飞行能力 | 飞行速度 +50% |
| **淬魂之力** | 附加目标生命百分比伤害（绕护甲/无敌） | 目标低于 20% HP 伤害翻倍 |
| **破敌之眼** | 攻击穿透一切无敌（含 Boss 自定义无敌） | 破无敌 + 禁无敌帧 3 秒 |
| **死亡抗拒** | 冷却时间内免除一次死亡，回血 + 短暂无敌 | 触发时释放免费旅者审判 |
| **影杀** | 影子血量归零时斩杀 | 斩杀时 8 格 AOE |
| **真实血量** | 备份并保护血量不被外部篡改 | 被秒杀时保留 1HP |
| **拒绝篡改** | 拦截非法血量修改 | 反弹 30% 被拦截伤害 |
| **旅者之力** | 可使用主动技能（审判/庇护） | 审判范围 +50%，庇护可移动 |

> 全部能力可自由开关（P 键面板）。所有数值可在 `config/adventure_power.toml` 调整。

---

## 第 11 阶段：冒险者的觉醒

10 个里程碑全部达成且持有「冒险的终点」时自动激活。**全部 30 种能力**获得觉醒强化（机制质变或数值强化，见上表觉醒列），觉醒玩家的显示名会带金色称号前缀。

---

## 操作指南

| 按键 | 功能 |
|------|------|
| **P** | 冒险统一面板（Buff 永驻 / 能力配置 / 冒险进度，默认能力配置） |
| **空格（空中）** | 虚空踏步 — 二段跳（觉醒·御风：疾跑时朝视角冲刺） |
| **Y** | 切换主动技能（旅者审判 ⇄ 旅者庇护） |
| **G** | 释放当前选中的主动技能 |

所有按键可在原版「控制」设置中自定义。

### 主动技能

<!-- 审查修 v1.4.9.10：补「当前生命」基准，并注明排除玩家与自己的驯服生物（与 docs/能力详解.md 公式一致） -->
- **旅者审判**：对周围 6 格（觉醒 9 格）生物造成范围伤害（基础 10 点 + 每里程碑 3% 目标最大生命 + 每里程碑 3% 目标当前生命），排除玩家与自己的驯服生物，冷却 30 秒
- **旅者庇护**：短暂无敌 5 秒 + 清除所有负面效果，冷却 90 秒。觉醒后可缓慢移动（0.3× 速度）

---

## 依赖

| 依赖 | 版本 |
|------|------|
| Minecraft Forge | 47.4.10+ |
| [Curios API](https://www.curseforge.com/minecraft/mc-mods/curios) | 5.14.1+（body 槽位） |

## 安装

1. 安装 Minecraft Forge 1.20.1
2. 下载并安装 [Curios API](https://www.curseforge.com/minecraft/mc-mods/curios)（5.14.1+）
3. 将 `adventure_power-1.4.9.11.jar` 放入 `mods` 文件夹
4. 启动游戏，进入世界后自动获得「冒险的开始」

## 从源码构建

```bash
git clone https://github.com/ayin90723-stack/Adventures-Power.git
cd Adventures-Power
./gradlew build -x test
# 构件：build/libs/adventure_power-1.4.9.11.jar
```

**要求**：JDK 17，Curios API（通过 CurseMaven 自动拉取，见 `build.gradle`）。

**代理提示**：仓库默认**不配置代理**，无代理环境的机器可直接按上方命令构建。如需经代理访问 Maven/CurseMaven，请显式传入 JVM 系统属性（不要在本仓库的 `gradle.properties` 中写死本机代理）：

```bash
./gradlew build -x test \
  -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7897 \
  -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897
```

也可设置环境变量 `GRADLE_OPTS`（如 PowerShell：`$env:GRADLE_OPTS="-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7897 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897"`），或写入本机 `~/.gradle/gradle.properties`（`systemProp.http.proxyHost` / `systemProp.http.proxyPort` 及对应 `https` 键）。示例中的主机与端口请按实际代理替换。

## 配置文件

所有数值均可通过 `config/adventure_power.toml` 调整：

- 各能力的倍率、概率、持续时间
- 觉醒全局倍率（`awaken_multiplier`，默认 1.5）
- 各能力的觉醒独立配置项

修改配置后需重启游戏（或重启服务器）生效；里程碑数据包修改用 `/reload` 热更新。

## 常见问题

**Q: 能力太多了，可以关掉一部分吗？**
A: 可以。按 P 打开面板，每个能力旁边都有开关。

**Q: 死了 Buff 和经验会丢吗？**
A: 开启「灵魂绑定」后，死亡时保留全部正面 Buff；觉醒后经验也完全不掉落。

**Q: 里程碑进度存在哪里？**
A: 数据三层备份（Capability → 实体 NBT → 冒险饰品物品 NBT），死亡、换维度、登录都会自动恢复，不怕丢。

**Q: 和其他模组兼容吗？**
A: 核心机制通过 Mixin 在底层拦截，设计上考虑了模组环境兼容性（Boss 自定义无敌、战斗模组等）。遇到冲突欢迎反馈。

**Q: 可以在服务器使用吗？**
A: 可以。能力逻辑全部在服务端执行并校验，客户端仅用于 UI 显示和按键输入。

**Q: 想自定义里程碑或能力解锁条件？**
A: 通过数据包覆盖 `data/adventure_power/adventure_power/milestones.json` 即可，支持 `merge` 按 id 合并、`enabled:false` 整体禁用、`disabled_abilities` 能力黑名单，详见 `docs/datapack-guide.md`。

## 开源协议

本项目使用 **MIT License** 开源 — 详见 [LICENSE](LICENSE)。

---

> *"十道试炼皆已征服，三十种力量尽数觉醒。你已超越凡人之躯——你就是冒险的化身。"*
>
> — 冒险的终点

**作者**：[ayin90723-stack](https://github.com/ayin90723-stack)  
**版本**：v1.4.9.11
**游戏版本**：Minecraft 1.20.1  
**开源协议**：MIT
