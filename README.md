# GrapplingHook

适用于 Paper 1.20.1 的钩爪插件。以钓鱼竿为载体，玩家右键朝准星方向抛出带有重力的钩爪；命中方块或生物后将玩家拉向目标，支持攀爬、移动与撤退。

## 特性

- 抛物线飞行：默认初速 1.9 格/刻、重力 0.035，可配置为直线或自定义弹道。
- 命中实体后可以跟随其移动，可配置关闭。
- 再次右键、潜行、受伤、传送、切换世界或死亡时自动松开。
- 40 格未命中自动回收；命中点过近时只回收不拉拽。
- 拉拽过程中清除摔落距离，到达后附带短暂摔落保护。
- 绳索粒子、音效、ActionBar 状态提示均可单独开关。
- 钩爪物品不可损坏、不可在原版配方中重复合成，纯 Paper API 实现。

## 运行环境与安装

| 项目 | 要求 |
|---|---|
| 服务端 | Paper 1.20.1（`api-version: 1.20`） |
| Java | 17+ |
| 前置插件 | 无 |

将 `GrapplingHook-1.0.0.jar` 放入 `plugins/` 并重启。首次启动生成 `plugins/GrapplingHook/config.yml`。

## 合成配方

```
线     红石    线
钻石   钓鱼竿  钻石
线     红石    线
```

四角为线，上下为红石，左右为钻石，中间为普通钓鱼竿。产物为一把钩爪，外观与钓鱼竿一致并带专属名称与说明。

## 玩法

| 操作 | 效果 |
|---|---|
| 右键 | 朝准星方向抛出钩爪 |
| 命中方块 / 生物 | 钩爪固定，将玩家拉向命中点 |
| 再次右键 | 立即收回 |
| 潜行 | 松开钩爪 |
| 到达目标 | 自动松开并轻微上抛 |
| 飞行满 40 格未命中 | 自动收回 |

## 指令与权限

| 指令 | 说明 | 权限 |
|---|---|---|
| `/gh give [玩家]` | 发放钩爪 | `grapplinghook.admin` |
| `/gh reload` | 重载配置 | `grapplinghook.admin` |
| `/gh info` | 查看当前参数与使用中的玩家数 | `grapplinghook.admin` |
| `/gh check` | 检查手持物品与配方材料 | `grapplinghook.admin` |

别名：`/grapplinghook`、`/grapple`。

| 节点 | 默认 | 说明 |
|---|---|---|
| `grapplinghook.admin` | op | 管理命令 |
| `grapplinghook.use` | true | 使用钩爪；仅当 `require-permission` 开启时检查 |

## 配置

`plugins/GrapplingHook/config.yml` 可调整：

| 配置段 | 内容 |
|---|---|
| `range` | 最大飞行距离 |
| `hook` | 初速、重力、最大飞行时间 |
| `pull` | 拉拽速度、加速度、最小 / 到达距离、最大拉拽刻数、到达上抛 |
| `cooldown` | 松开后的冷却、摔落保护时长 |
| `effects` | 绳索粒子、音效、ActionBar |
| `behaviour` | 实体拉拽、受伤 / 潜行 / 传送松开、权限校验 |

## 构建

```bash
mvn clean package
```

产物为 `target/GrapplingHook-1.0.0.jar`。

## 许可与参考项目

本项目原创代码以 MIT License 发布，详见 [LICENSE](LICENSE)。

- 钩爪玩法与方块 / 实体命中反馈参考 [Minecraft Wiki: Fishing Rod](https://minecraft.wiki/w/Fishing_Rod) 的弹射物机制及服务器抓钩类玩法。
- 弹道与扫掠碰撞基于 Paper API 的射线追踪接口实现。
