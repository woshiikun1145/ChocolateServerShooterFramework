# Chocolate Server Shooter Framework（CSSF）调试与技术文档

面向调试人员与维护者，说明模组的运行原理、架构与网络协议细节。

> 玩家操作说明请查阅 [README.md](README.md)（玩家手册），地图/商店/全局参数的配置方法请查阅 [CONFIG.md](CONFIG.md)（配置手册）。
> 网络层的完全展开（线路格式、线程模型、分片管道、防护机制、调试方法）请查阅 [NETWORK.md](NETWORK.md)。
> 对外 API（MatchApi/QueueApi/VoteApi）的调用方法与语义请查阅 [API.md](API.md)（面向二次开发）。

---

## 目录

1. [基本信息](#1-基本信息)
2. [运行架构](#2-运行架构)
3. [网络协议（详细）](#3-网络协议详细)
4. [配置同步与分片机制](#4-配置同步与分片机制)
5. [对局生命周期](#5-对局生命周期)
6. [数据持久化与保护](#6-数据持久化与保护)
7. [管理员与调试命令](#7-管理员与调试命令)
8. [配置文件字段参考](#8-配置文件字段参考)
9. [日志规范](#9-日志规范)
10. [常见问题排查](#10-常见问题排查)
11. [第三方依赖与合规（JLayer / CSG）](#11-第三方依赖与合规jlayer--csg)

---

## 1. 基本信息

- **模组 ID**：`chocolateservershooterframework`（网络通道命名空间 `cssf`）
- **MC 版本**：1.21.1 ｜ **Fabric Loader**：0.16.0+（`gradle.properties` 构建目标即最低要求，fabric.mod.json 自动展开 `>=0.16.0`）｜ **Fabric API**：0.114.0+1.21.1
- **形态**：服务端 + 客户端双端模组，**必须同版本同步部署**
- **版本号来源**：`gradle.properties` 的 `mod_version` → Gradle processResources 展开到 `fabric.mod.json` → 运行时 FabricLoader 元数据读取（无硬编码版本常量），改版本只需改 `mod_version` 重新构建

## 2. 运行架构

### 2.1 服务端模块

| 模块 | 职责 |
|---|---|
| `Cssf` | 主入口，注册网络包、命令、事件 |
| `NetworkHandler` | 服务端网络分发，C2S 包处理与限频 |
| `MatchManager` | 统一对局引擎：开局、记分、边界检测、结束、补位注册（`registerAndSetupPlayer`） |
| `QueueManager` | 匹配队列（按 `mapId@mode` 复合键），开局条件判定、跨队列合并、补位流程；战队偏好多队分配；快速匹配引擎已提取为 `QuickMatchEngine`（持有快速队列与等待计时，经包私有回引用访问 QueueManager，公共 API 零变化）：每秒 `tryQuickMatch` 优先直接开局 → 人数不足时并入目标地图的开局投票流程（随机候选图，可与其他队列合并发起，`MatchStartFlow.joinOrStartForMap`）→ 仍不足且超过 `quickTimeout` 进入 `tryReinforcement` 补位；单人快速匹配不发起投票直接开局；各模式开局投票未通过有 10 秒冷却（`modeVoteFailTime`，防每秒重发刷屏） |
| `MatchStartFlow` | 匹配成功三步确认流程（地图队列与快速匹配共用）：①开局投票（10 秒，同意 > 资格人数/2 且 ≥2 通过；全员投完按多数；超时按反对；未通过广播 DONE 关闭客户端确认界面、记录 10 秒冷却）→ ②队伍偏好（T/CT/无偏好，10 秒超时无偏好，分队时预放置）→ ③名牌显示投票（显示/隐藏，10 秒超时弃票，显示票多则跳过开局后名牌投票）→ `startMatchFromQueue` 开局；实时票数随 `match_ready` 广播；流程中的玩家会阻塞快速匹配本秒的发起/合并尝试 |
| `ClanManager` | 战队系统（config/cssf/data/clans.json 原子写盘）：创建/加入/退出/解散/转让/踢人/编辑；只影响分队偏好（同战队尽量同队），不影响 KD/击杀；徽标 base64 内容寻址 id（SHA-256 前 8 字节 hex，`getBadgeId`） |
| `VoteManager` | 踢人投票、加时投票（含冷却与超时静默清理） |
| `ConfigManager` | 配置加载/校验/落盘（原子写盘）、保存后全服广播 |
| `InventoryManager` | 竞技模式存包/清包/恢复快照 |
| `EquipmentManager` | 竞技模式默认装备发放、购买物品发放（双校验）；物品字符串解析统一委托 `util.ItemStrings`（主格式 **/give 格式** `id[minecraft:组件={...}] 数量`，兼容旧完整 SNBT/"id 数量"/纯 ID，**旧版 1.20 tag NBT 自动迁移为 1.21 components**：附魔→levels 映射、Unbreakable、display→custom_name/lore）；`parseAndBuild` 供 EconomyManager 扣费购买复用 |
| `BombRoundManager` | 爆破模式回合状态机（gameType=BOMB）：多回合赛制（休闲先到 8 分/竞技 MR12+加时 BO6）、攻防转换（第 13 回合/加时第 4 回合）、回合重置（复活/装备/传送/C4 指派/拆弹器发放）、**第 1 回合全员清空进服背包/护甲/副手并发放默认装备（休闲、竞技一致）**、胜负判定（全歼/爆炸/拆除/超时，安放后 T 全灭不结束）、3 分钟重连宽限与整队离线挂起、加时继续投票回调 |
| `EconomyManager` | 爆破图经济系统（价格=匹配内货币非服务器货币，全局可配 `GlobalConfig.BombEconomy`）：起始金 $800/上限 $16000/击杀 $300（休闲按倍率减半）/胜利金 3250·3500/败金 1400+连败×500 封顶 3400/安放·拆除个人 $300/T 存活未下包战败 0 败金；购买窗口判定（冻结+开局 20 秒、安放后禁买）与扣费购买（拆弹器 CT 专属、C4 禁购）；补位玩家懒初始化起始金；`addMoney` 入账时向在线玩家聊天提示实际到账金额（`gain_*` lang 键）；**退款**：`purchases` 按商品平铺索引为每人各保留一条记录（同一种商品重复购买覆盖旧记录 → **每种商品仅可退款一次**，不同商品可同时退款），`REFUND_ITEM`（mapName 携带商品平铺索引，-1=拆弹装备）撤回时按配置物品串重新解析快照（与购买同一条解析路径）→ 精确组件匹配收回（背包/副手/盔甲顺序）→ 返款（不封顶）→ 清除该商品记录，购买窗口关闭或结算后清空全部记录 |
| `BombInteractionManager` | 爆破交互（每服务器 tick 推进）：安放（T 手持 c4 站包点内**长按右键/使用键**，plantTimeSeconds）与拆除（CT 2.5 格内长按右键，**持拆弹装备 tag `cssf_defuse_kit` 用 defuseKitSeconds / 裸拆 defuseSeconds**）；条件校验/中断/进度 action bar；C4 实体生成与按 matchId 清理；`/cssf debug allow_c4 to_be_planted_freely` 开启后跳过全部安放情境限制（任意位置/任意阵营/任意阶段/可重复安放，仅保留存活+手持 C4）；对局结束统一回收拆弹装备 tag |
| `C4DamageCalculator`（bomb） | C4 爆炸伤害（《C4爆炸计算.md》模型，参数已 ÷5 到 MC 口径，全部在 `MapConfig.BombSettings` 可配）：双段线性距离衰减（dMax 51→dKill 20 @L1，→0 @L2）、脚/胸/头三采样点取最大、实心遮挡 0 伤/开口方块按 a0 泄漏穿透、背对减伤 dBack、向下取整；伤害以 `genericKill` 源**直接扣除（无视原版盔甲/爆炸保护/抗性/吸收）**；无破坏爆炸视觉 |
| `item.ModItems` / `entity.ModEntities` | 自定义注册表（命名空间 `cssf`，非 MOD_ID）：`cssf:c4` 物品+实体（BombEntity：静止不可推、携带 matchId 隔离清理，挂在创造栏"战斗"；**对局内**由会话驱动倒计时，**对局外自由炸弹**归零先播 `c4_detonation` 引信音、播完 DETONATION_LEAD_MILLIS 后自爆——与对局内同口径，NBT 重载 fuseTicks=0 重置 1 tick 防卡死）。**拆弹装备不是物品**——持有状态 = 玩家 tag `cssf_defuse_kit`（`BombInteractionManager.DEFUSE_KIT_TAG`） |
| `grenade.entity` / `grenade.item`（投掷物） | **投掷物系统移植自 CSG（CounterStrikeGrenades）1.5.2**（原始实现为 Forge 1.20.1 / Kotlin，已改写为 Fabric 1.21.1 / Java）：`GrenadeType` 枚举、`CounterStrikeGrenadeEntity` 基类与 HE/闪光/烟雾/燃烧/莫洛托夫/诱饵六类实体，`CounterStrikeGrenadeItem` 与六个物品（`cssf:hegrenade` / `flashbang` / `smokegrenade` / `incendiary` / `molotov` / `decoy`）；与 C4 共用 `ModItems` / `ModEntities` 注册（命名空间 `cssf`） |
| `grenade.util.GrenadeSettings` / `GrenadeMath` / `GrenadeHooks` / `GrenadeDamageTypes` / `api.grenade.CSGrenadesAPI` | 投掷物参数与工具（全部为内置静态参数，不暴露配置界面）：`GrenadeSettings` 集中存放数值（投掷冷却 1000ms、强投 1.3 / 中投 1.0 / 弱投 0.4、烟雾半径 6 / 寿命 20s 等）；`GrenadeMath` 视线/距离/背对判定；`GrenadeDamageTypes` 自定义伤害类型；`CSGrenadesAPI` 供外部模组查询与触发投掷物 |
| `PlayerDataManager` | 战绩记录（仅对局结束时记录一次）与档案持久化；`recordMatchHistory` 对局结算为全体成员各写一条近局战绩（`MatchHistoryEntry`：时间/地图/模式/爆破/队伍/胜者/击杀/死亡/时长/比分/成员名单含头像绑定，上限 10 条随档案 Gson 持久化）；`setMvpMusic` 校验并写入玩家 `mvpMusicName` 档案字段 |
| `MvpMusicManager` | MVP 判定与下发：死亡竞赛模式在 `MatchManager.endMatch` 后按"击杀最多→死亡少→随机"选 MVP（0 杀不播）；爆破模式在 `BombRoundManager.endRound` 后按胜负原因判定——CT 胜：拆除=拆弹者，歼灭/超时=回合击杀→伤害→随机；T 胜：C4 爆炸=回合击杀（并列取安放者）→伤害→随机，歼灭=击杀→伤害→随机。MVP 未选音乐或 `mvpMusicUrl` 为空时静默跳过；下发 `cssf:mvp_music`（含延迟：目标类 2500ms/歼灭类 1000ms/普通 0ms 与 bombMode 标记） |
| `MatchScheduler` | 全局调度 tick，各 manager tick 用独立 try-catch 隔离异常 |
| `EventListener` | 玩家加入（握手触发）、死亡重生（回出生点）、伤害（友伤判定）、断线清理 |
| `BandwidthTracker`（util） | `/cssf debug bandwidth` 服务器带宽统计：玩家 JOIN 时向连接 Netty 管线最外侧注入出/入站字节计数器（`mixin` 包两个 Accessor 打通 protected/private 字段），1Hz 守护线程采样速率与逐秒记录 |
| `mixin` 包 | Mixin 访问器（`ClientConnectionAccessor`/`ServerCommonNetworkHandlerAccessor`，带宽统计读取连接管线）与注入型 Mixin：`KeyBindingMixin`（键位冲突修复）、`SoundSystemMixin`（按客户端配置倍率缩放 cssf 命名空间音效的最终播放音量，模组音效音量控制的实现点） |
| 命令参数说明 | 战队名参数用原生 `StringArgumentType.string()`（引号包裹空格名由 Brigadier 原生解析）——**不使用自定义 ArgumentType**（服务器环境限制）；战队名建议数据源为 `clan_hints` 同步缓存（服务端执行时用 ClanManager） |

### 2.2 客户端模块

| 模块 | 职责 |
|---|---|
| `CssfClient` | 客户端入口，快捷键注册（; 菜单 / ' 商店 / F7 F8 投票）；爆破交互按键检测（每 tick：手持 c4+右键=安放、3 格内有 C4 实体+右键=拆除，状态翻转发 start/stop）；C4 实体渲染器注册 |
| `ClientNetworkHandler` | S2C 包解码与分发 |
| `ClientHandshakeState` | 握手状态机，全部功能的门禁 |
| `ConfigDataCache` | 配置同步结果的客户端缓存（供界面渲染） |
| `ConfigDiskCache` | 配置磁盘持久缓存（按服务器标识隔离；重连哈希一致免收全量配置） |
| `MatchMenuScreen` | 匹配主菜单（现代深色 UI：居中悬浮 16:9 圆角面板 + 毛玻璃 + 打开/关闭缩放动画；顶部纯文字导航 **设置｜个性化｜队列｜匹配｜战队｜履历｜战绩** 7 项 + 滑动主题色下划线，未选标签时为欢迎页；切页/子页滑入渐显动画；窄面板导航间距五级阶梯自适应）：各页由 MatchTabPanel / QueueTabPanel / ClanTabPanel / ProfileTabPanel / HistoryTabPanel / PersonalizeTabPanel / SettingsTabPanel 渲染；自绘浮层输入框（`ModernTextField`）、模态弹窗（`PopupNotice`，毛玻璃+遮罩）、Toast 均由宿主按层级渲染（防文字穿透的批处理提交时序见 `CssfUi`）；removed() 停止 MVP 试听 |
| `ui` 包（`CssfUi` / `ModernUi` / `UiAnimation` / `ModernTextField`） | 现代化 UI 基础设施：`CssfUi` 注册 `cssf:ui_blur` / `cssf:ui_box` 两个 core shader（毛玻璃=帧缓冲拷贝+13 采样模糊，输出 alpha=1；圆角矩形=SDF 抗锯齿）并提供 `drawConfiguredBlur`（按客户端 blurMode 分派：毛玻璃/高斯/均值/半透明遮罩/不模糊）与 `drawTextImmediate` 立即写屏工具；`ModernUi` 深/浅两套主题调色板（`applyTheme` 按界面模式切换）与控件绘制助手；`UiAnimation` 0~1 进度计时；`ModernTextField` 完全自绘输入框（立即管线渲染、静态唯一焦点、选区/剪贴板/IME、长文本可见窗口按字符测宽推进、字符级输入过滤器） |
| `MatchTabPanel` | 匹配页：一级模式（休闲/竞技）+ 二级筛选（全部/爆破/死斗）双级导航（滑动下划线）；地图卡片多选（快速匹配互斥卡）+ 预设组合（ClientConfig 持久化）；右下大按钮空闲时为"开始匹配"、已在队列时替换为红色"取消匹配" |
| `QueueTabPanel` / `ClanTabPanel` / `ProfileTabPanel` / `HistoryTabPanel` / `SettingsTabPanel` / `PersonalizeTabPanel` | 队列页（own/clan/快速匹配/每图状态 + 渐变地图图，整页滚动，滚动上限=内容高-可视高）、战队页（列表/搜索/创建/详情/成员管理）、履历页（自己履历 + 全服排行下拉排序）、**战绩页**（最近 10 场对局卡片，展开看队友/对手名单与头像，`HistoryCache` 缓存）、**设置页**（控制=音量/下载线程即时生效；显示=模糊模式下拉（5 种）+ 界面模式下拉（深/浅）；关于=仓库/问题反馈链接与"千万别点"彩蛋）、个性化页（主题色 HEX 过滤+补零校验 + QQ/B站头像绑定 + MVP 音乐卡片选择：翻页/试听/选择/清除，曲名 marquee，图标后台解码防切页卡顿） |
| `MatchReadyScreen` | 匹配成功确认界面（覆盖式：可叠在任意界面之上，渲染 behind 界面+毛玻璃）：阶段①开局投票（立刻开局/稍后，实时票数与倒计时，投票后/未通过可关闭）、②队伍偏好（T/CT/无偏好）、③名牌投票（显示/隐藏）；收到 STEP_DONE 或流程结束时关闭；`userClosed` 标记防界面被重复弹开 |
| `ClanCache` / `QueueStatusCache` / `LeaderboardCache` | 战队/队列状态/全服排行 JSON 缓存（clan_data / queue_status / leaderboard 包） |
| `FaceCache` / `FaceImageCache` | 自己的头像绑定缓存（档案同步携带 avatarType/avatarId）与头像图片异步获取（QQ 拼接 qlogo 直链 / B站经 uapis 解析 face 直链，内存缓存 + 失败冷却；断线清空） |
| `ClientConfig` | 客户端个性化配置 `config/cssf/client/config.json`（界面主题色 `themeColor` + 界面模式 `uiMode`（dark 默认/light）+ 模糊模式 `blurMode`（frosted_glass 默认/gaussian/box/mask/none）+ MVP 音乐开关 `mvpMusicEnabled`（默认开）与音量 `mvpMusicVolume`（0~4，默认 0.7，100%=1）+ 模组音效音量 `soundEffectsVolume`（0~4，默认 1，经 `SoundSystemMixin` 缩放全部 cssf 命名空间 MC 音效）+ MVP 资源下载线程数 `downloadThreads`（1~512，默认 3，实时调整 `MvpMusicCache` 下载池并发）+ 地图预设组合 `mapPresets`，懒加载 + 原子落盘） |
| `BadgeCache` | 战队徽标两级缓存（badge 包按 badgeId 重组，落盘 `config/cssf/client/cache/badges/<id>.b64`；进服上报磁盘已有 id 服务端免重发；内存+磁盘均缺失时自动发 request_badge 补发；断线仅清内存，磁盘保留跨重连复用） |
| `Base64ImageDecoder` | base64 图片 → GPU 纹理的健壮解码工具（data URI 前缀剥离/空白清理/MIME 降级/非 PNG 经 ImageIO 转换；地图卡片背景与战队徽标共用，`CardTexture` record 在此类中） |
| `ToastManager` | 提示栏（NVIDIA 风格：深色横条 + 左侧主题色图标块白"！"，从右侧滑入 250ms ease-out → 停留 → 向右滑出 250ms ease-out；单条总宽 ≤ 窗口 1/3，超长自动换行；最多 5 条堆叠）：独立静态方法 `show(message[, durationMs])` 任意线程可调（同文案 3s 去重防刷屏），`dismiss(message)` 移除进行中提示；渲染两路——游戏内经 `HudRenderCallback`（CssfClient 注册，屏幕右上）、主菜单打开时由 MatchMenuScreen 在内容区右上渲染（二者互斥防重复）；已接管握手成功/失败/超时、正在握手/同步配置/配置同步成功/正在下载MVP音乐/MVP音乐下载完成/打开配置界面/配置已发送/刷新曲目清单/曲目清单加载失败/头像与MVP音乐保存清除反馈/已在队列或游戏中（原弹窗）、你已离开**队列（服务端 `deliverMessage` 支持 `TOAST:` 前缀路由，前缀由客户端 PopupPayload 接收器剥离）等提示；个性化页内联状态文字（setStatus/setMusicStatus）5 秒自动消失 |
| `client/core/ClientModGuardian` + `ClientProtectionScreen` + `ScreenGuardianMixin` | **客户端保护模式**（镜像服务端 ModGuardian）：`ClientModGuardian.run/exec` 包装全部 S2C 接收器（~20 个）与客户端 tick/渲染/输入回调，任一入口抛出未捕获 Throwable → 控制台完整堆栈 + 写 `client_fatalerr.log`（客户端配置目录）+ 弹出 `ClientProtectionScreen`（错误摘要/堆栈/日志路径 + "快速重启 CSSF"按钮 + 关闭保持保护）；`ScreenGuardianMixin` 重定向 `Screen.wrapScreenError`（覆盖全部界面输入事件），CSSF 来源异常转保护模式、非 CSSF 原样重抛走原版崩溃；保护期间 `CssfClient` 按键仅提示不发包；"快速重启"清空客户端缓存、复位握手与同步状态、发 `request_config_sync("")` 全量同步后恢复功能（已知未覆盖：界面 render 循环异常非 wrapScreenError 路径仍会崩溃） |
| `PopupScreen` / `PopupNotice` | 全局模态弹窗界面（无宿主界面时兜底，确定后返回原界面）与主菜单内嵌弹窗组件（打开缩放渐显/关闭渐隐动画、毛玻璃背景、输入拦截；MatchMenuScreen/ConfigScreen 以委托方式使用） |
| `LastWordsScreen` + `WhyYouClickThis` | "千万别点"的遗言流程（不可取消：发送/算了/回车/ESC 均发送遗言；崩溃挂起为静态状态，由 CssfClient 每 tick 抛出；屏幕被其他模组顶号/断线顶掉时 `removed()` 兜底同样触发；被反崩溃模组吞掉异常则改用 `scheduleStop()` 强制退出） |
| `ConfigScreen` | OP 配置界面（未保存修改时阻断被动同步刷新）：右侧分 **地图配置 / 全局配置** 两个标签页（各自独立滚动偏移，切换不丢失位置；全局页内再分装备/参数子标签），地图类型切换（DEATHMATCH/BOMB）、爆破包点编辑（名称/角点1/角点2 两点式长方体 + "在脚下添加包点"与逐行"取点2"可视化取点，仅 BOMB 图显示）、商店分类列编辑器（死亡竞赛图 5 列通用；爆破图 T 方与 CT 方两套独立配置各 4 列，共用 `addShopColumnEditor`，死亡竞赛图额外含限购列；旧单套配置打开时自动复制为两队初始值）、爆破图第 1 列附加商品编辑器（`addBombFirstColumnEditor`：首项拆弹装备固定不可编辑，仅编辑其后商品；边界惩罚字段仅在非爆破图显示）+ 购买页实时预览（`ShopPreviewWidget`，爆破图 CT/T 视角各一）、手持添加导出 **/give 格式**（`ItemStrings.fromStack`，含数据组件）、背景图（Base64 ≤327680 字符 / http(s) 图片 URL 无限制，保存时校验 + 物品ID 解析预警告）；`init()` 保留滚动偏移仅钳制（增删行不再跳回顶部），切换地图/重载时显式归零 |
| `ShopScreen` + `ShopDataCache` | 商店界面与商品数据缓存：死亡竞赛图与爆破图统一 **5 列一页式网格**（列头编号+名称；商品格=图标/名称/价格；列内超出鼠标滚轮逐列滚动）。爆破图第 1 列固定"装备"列（首项拆弹装备仅 CT；其后为地图 `shopColumn1Items` 附加商品，服务端按队伍过滤后下发，未配置时 T 方为空列；第 2~5 列分类列按玩家队伍下发 T/CT 独立配置），顶部余额+购买窗口信息栏，余额不足/窗口关闭置灰；死亡竞赛图 5 列分类网格免费发放 |
| `ShopPreviewWidget` | 配置界面的购买页实时预览（5 列网格，随编辑刷新；列内商品超出可视行时**鼠标滚轮逐列滚动**，滚动偏移由 ConfigScreen 持有、跨 rebuild 保持；爆破图按 tTeam 参数分别渲染 CT 视角（含拆弹装备列）与 T 视角（第 1 列附加商品按队伍过滤；无商品时显示空列）），拆弹装备价格取编辑中的全局经济参数 |
| `ItemStrings` | 物品串统一解析/导出工具（服务端发放与客户端预览共用）：主格式 **/give 格式** `id[minecraft:组件={...}] 数量`（组件键不带引号，与 /give 输出一致；括号匹配同时感知 [] 与 {} 嵌套，组件值内含列表如 SpawnPotentials:[] 不会截断；**组件值任意类型**经 `{"v":值}` 包装解析——`NbtHelper.fromNbtProviderString` 只接受复合根），兼容旧完整 SNBT（含 1.20 tag 迁移）与 `id 数量`；`fromStack` 把 ItemStack 导出为 /give 格式（手持添加用）；`isPlausible` 供保存前校验；解码失败记录 `ItemStrings` WARN 日志 |
| `HudOverlay` | CS2 风格对局 HUD 渲染（顶部队伍栏：己方/敌方玩家卡片 + 中央计分板；淡入淡出动画，断线重置）。爆破对局：回合比分（T x : y CT）、C4 红色爆炸倒计时、计分板下方状态行（安放地点/拆弹警告/重连等待/购买窗口，`drawBombStatusLine`）、CT 拆弹装备卡片标记（roster `kit` 字段）；计分板下方另显示爆破 MVP 音乐金色提示（`drawMvpHint`，5 秒自动消失） |
| `client.grenade`（投掷物渲染/音效/输入） | **CSG 投掷物的客户端移植**（来源同服务端）：`GrenadeEntityRenderer` 手雷实体渲染、`HEExplosionEffects` 高爆特效、`FlashbangBlindEffectRenderer` + `FlashbangParticleEffectRenderer` + `FlashbangRingSound` 闪光致盲与耳鸣、`SmokeGrenadeParticle` + `SmokeRenderManager` 烟雾云、`FireGrenadeClientRenderer` 燃烧区域、`DecoySoundController` 诱饵枪声；`ThrowActionHandler` 左键强投/右键弱投/双键中投与投掷冷却条，`TaczApiHandler` 反射接入 TACZ（子弹打散烟雾、诱饵模拟枪声，无编译期依赖），`GrenadeClientPayloads` / `GrenadeClientHooksImpl` 处理投掷与爆炸 S2C 包 |
| `MvpMusicIndex` / `MvpMusicCache` / `MvpMusicPlayer` / `MvpMusicClientHandler` | MVP 音乐客户端链路：`MvpMusicIndex` 拉取并解析 `<mvpMusicUrl>/index_file.json`（`updated_at` + `musics[]`，支持曲目对象内嵌 `path`/`hash` 子对象或平铺字段；拼装出的曲目/图标 URL 会自动把中文等非 ASCII 字符百分号编码，已编码的 `%XX` 不重复编码），失败回退磁盘缓存 `mvp_music/index_<murmur3(url)>.json`；`MvpMusicCache` 按 MurmurHash3_x86_32 下载校验音乐/图标到 `config/cssf/client/cache/mvp_music/<host_port>/music/` 与 `.../cover/`（按服务器隔离，JOIN 时 `onServer` 切换；临时文件 + ATOMIC_MOVE，失败 60s 冷却；图标经 `iconTexture` 读盘解码并缓存纹理，未提供图标哈希时退回 URL 直连）；`MvpMusicPlayer` 用 JLayer 解码 MP3 → 16-bit LE PCM → `SourceDataLine` 输出（`FloatControl.MASTER_GAIN` 控制音量，守护线程 `cssf-mvp-music`，支持 stop/当前曲名查询）；`MvpMusicClientHandler` 收到 S2C 包后按 `delayMs` 延迟，先展示提示文案再异步确保缓存并播放，断线停止 |

### 2.3 关键设计约束

- **握手门禁**：客户端未握手成功时禁用全部功能（快捷键点击仅提示，不发包）。
- **匹配模式**：竞技/休闲由玩家入队时选择（`MatchActionPayload` 的 `target` 字段），不在 MapConfig 中配置。
- **队伍开局时才分配**：地图队列是单一无队伍名单（入队仅做容量检查 = maxRed + maxBlue 之和，超出发"该地图匹配人数已满"）；人数达到两队最低之和、准备开局时才由 `QuickMatchEngine.splitIntoTeams`（与快速匹配共用）一次性分队。`joinQueue` 的 `preferredTeam`/API `team` 参数已废弃。
- **状态推送事件驱动**：队列/战队状态不轮询——客户端打开匹配主菜单时发 `request_queue_status{subscribe:true}` 订阅（关闭菜单在 `removed()` 发 false 退订），队列变化（加入/退出/开局/解散/补位）时服务端向订阅者推送 `queue_status` 快照（"匹配"页取消匹配按钮与"队列"页共用同一份快照）；战队任何变更（创建/加入/退出/解散/转让/踢人/编辑）时向全体在线成员推送 MINE 快照，**并重推队列快照**（队列快照的 clan 行依赖战队数据，否则"先匹配后入队"会显示旧状态）。
- **战队成员字段**：clan_data 的成员含 `online`（在线状态）、`matchState`（"空闲"/"地图显示名-模式名"）与 `avatarType`/`avatarId`（头像绑定，服务端只存/发绑定，图片由各客户端自行获取），由服务端实时计算下发。
- **原子写盘**：所有 JSON 保存均为临时文件 + `Files.move(ATOMIC_MOVE)`；加载失败（`JsonParseException`）绝不回写默认值覆盖用户文件。
- **全模组文本 lang 化**：玩家可见文本统一经 `LangUtil`（`tr`=Text.translatable 场景；`trs`=String 管道场景）从 `assets/cssf/lang/zh_cn.json` 加载（ConfigScreen 例外，保持硬编码中文）；`trs` 优先查原版 Language 表（用 `hasTranslation` 判断命中——专用服务端默认语言表只有 en_us，键缺失时 `get(key)` 会返回键本身，不能用作判空），未命中回退自加载的 zh_cn.json 兜底；String 管道（deliverMessage/弹窗/JSON 快照）在服务端构建时即填充为最终文本，客户端解析零改动。逻辑比较串（模式名匹配、Toast 去重、回合原因 contains）两侧同键或保留字面量，详见 lang 化设计记录。
- **消息提示四通道**：Toast=非模态瞬时提示（4 秒/3 秒去重/最多 5 条堆叠，主菜单/商店/配置界面打开时由宿主界面自绘防遮挡）、弹窗=模态强制告知（PopupPayload + PopupScreen/PopupNotice）、聊天栏=留痕可回看、ActionBar=瞬时进度（安放/拆除）；服务端 `deliverMessage` 支持 `TOAST:`/`POPUP:` 前缀路由。
- **活跃对局保护**：活跃对局的地图禁止删除/修改（服务端 `handleConfigUpdate` 与 `/cssf data delete map` 校验 + 客户端弹窗提示）。
- **快照保护**：`InventoryManager.saveInventory` 绝不覆盖未恢复的旧快照；恢复流程为"清背包 → 恢复 → 成功才删快照"。

## 3. 网络协议（详细）

所有自定义包基于 Fabric Networking v1 的 `CustomPayload`，命名空间 `cssf`。

**字符串长度限制均为 UTF-8 字节数**（`PacketByteBuf.writeString` 的校验口径），发送端在编码前按字节截断且不切断多字节字符（中文安全）。

### 3.1 包一览

| ID | 方向 | 用途 |
|---|---|---|
| `cssf:handshake_s2c` | S2C | 握手请求（携带服务端版本） |
| `cssf:handshake_c2s` | C2S | 握手应答（携带客户端版本） |
| `cssf:config_sync` | S2C | 配置同步（核心配置 JSON 分片，含哈希） |
| `cssf:config_meta` | S2C | 配置元数据（核心配置 SHA-256 + inUseMaps，哈希握手省带宽） |
| `cssf:config_update` | C2S | 配置保存（JSON 分片） |
| `cssf:request_config_sync` | C2S | 请求配置同步（携带客户端缓存哈希，限频 2 次/秒/人） |
| `cssf:match_action` | C2S | 匹配/投票/购买等动作 |
| `cssf:match_status` | S2C | 对局状态消息广播 |
| `cssf:hud_data` | S2C | HUD 数据（每秒推送） |
| `cssf:player_profile` | S2C | 玩家履历（JSON） |
| `cssf:leaderboard` | S2C | 全服履历排行（紧凑 JSON 分片；履历页打开时请求，K/D/胜率/总击杀排序由客户端本地完成） |
| `cssf:open_config_screen` | S2C | 服务端请求打开 OP 配置界面（空包） |
| `cssf:shop_data` | S2C | 商店数据（购买资格 + 商品列表） |
| `cssf:clan_action` | C2S | 战队操作（创建/加入/退出/解散/转让/踢人/编辑/查询；大徽标自动分片上传） |
| `cssf:clan_data` | S2C | 战队数据（MINE/LIST/DETAIL JSON 快照；badge 字段 = 内容寻址 id） |
| `cssf:badge` | S2C | 战队徽标分片下发（badgeId 内容寻址，每片 ≤30000 字符） |
| `cssf:request_badge` | C2S | 徽标缓存缺失请求（客户端内存+磁盘均无该 badgeId 时请求补发） |
| `cssf:badge_known` | C2S | 客户端进服上报磁盘缓存已有的徽标 id（服务端跳过重发） |
| `cssf:queue_status` | S2C | 队列状态快照（订阅制，变化时推送） |
| `cssf:request_queue_status` | C2S | 队列状态订阅开关（打开匹配主菜单订阅、关闭菜单退订） |
| `cssf:popup` | S2C | 弹窗通知（匹配菜单/配置界面内嵌弹窗，其他情况用全局弹窗界面 PopupScreen 承载、确定后返回原界面） |
| `cssf:match_ready` | S2C | 匹配成功三步确认流程载荷（START_VOTE/TEAM/NAMETAGS/DONE + 实时票数；覆盖式弹窗 MatchReadyScreen） |
| `cssf:match_history` | S2C | 自己的近 10 场对局战绩 JSON（战绩页打开时请求） |
| `cssf:vote_hud` | S2C | 投票 HUD 面板（踢人/加时投票：START/UPDATE/END 事件 + 标题/发起人/实时票数/倒计时） |
| `cssf:log_download` | S2C | 错误日志下发（`/cssf debug get_logs` 时把日志文件分片发送到执行者客户端落盘） |
| `cssf:client_exception_test` | S2C | 客户端保护模式触发测试（空负载信号包，`/cssf debug exception_protect_test_client` 发送） |
| `cssf:set_face` | C2S | 设置/清除自己的头像绑定（avatarType + avatarId；服务端校验后写入玩家档案并同步档案/战队/队列三处下发） |
| `cssf:clan_hints` | S2C | 战队名+成员名提示快照（`cssf data get\|edit\|delete clan` 的 Tab 补全数据源；JOIN 与战队变更时推送） |

> 逐包字段定义与分片防护参数详见 NETWORK.md §5.2（单包上限：C2S 32768B / S2C JSON 65536B；徽标分片上传 totalParts ∈ [1,64]、累计 ≤1.92M 字符；下发 totalParts ∈ [1,3]）。

### 3.2 握手流程

```
玩家加入 ──► 服务端 JOIN 事件：发 handshake_s2c{serverVersion}，登记待应答
客户端收到 ──► 本地比对版本 ──► 回发 handshake_c2s{clientVersion}（无论匹配与否都回发）
              └─► 首次结果提示聊天消息（handshakeMessageShown 去重，服务端重试不会重复提示）
服务端收到应答 ──► 移除待应答记录；版本不一致仅 WARN（功能在客户端侧禁用）
未收到应答 ──► 服务端每秒重试，最多 2 次（防丢包）；客户端 8 秒未握手成功显示超时提示
```

- 版本号双方各自从 FabricLoader mod 元数据读取（与握手同源，也用于界面右下角版本显示）。
- **版本不一致时客户端禁用全部功能**，因此两端版本必须一致，服务端与客户端需同步更新部署。

### 3.3 各包字段与编码

**match_action**（C2S）：`enum action` + `string mapName(64B)` + `int team` + `string target(64B)`

- `ActionType` 枚举（ordinal 序列化，**只能在末尾追加**）：
  `JOIN_QUEUE, LEAVE_QUEUE, VOTE_YES, VOTE_NO, VOTE_OVERTIME, SELECT_TEAM, BUY_ITEM, REQUEST_PROFILE, REQUEST_SHOP, JOIN_QUICK, REQUEST_LEADERBOARD, PLANT_BOMB, DEFUSE_BOMB, REFUND_ITEM, MATCH_READY_TEAM, MATCH_READY_VOTE, MATCH_READY_START_VOTE, REQUEST_HISTORY`
- `JOIN_QUEUE`：mapName=地图 ID（**不再接受 `quick` 伪地图 ID**，与真实地图名冲突已修复）；team=队伍偏好（1 红 / 2 蓝 / 其他=自动）；**target=模式**（`COMPETITIVE`/`CASUAL`，空或非法按竞技兜底）
- `JOIN_QUICK`：快速匹配专用动作，mapName/team 空闲，**target=模式**（同上规则）；进入按模式独立的快速匹配队列
- `BUY_ITEM`：mapName 空闲，team=商品下标
- `REFUND_ITEM`：撤销本人最近一次购买（购买窗口内；服务端按 NBT 快照精确组件匹配收回物品并返款）
- `MATCH_READY_TEAM` / `MATCH_READY_VOTE` / `MATCH_READY_START_VOTE`：匹配成功三步确认流程应答（target 见 `MatchReadyPayload` 步骤说明；超时由服务端按默认值推进）
- `REQUEST_SHOP`：请求当前可购买的商品数据
- `REQUEST_LEADERBOARD`：请求全服履历排行（履历页打开时发送；服务端以 `cssf:leaderboard` 分片回发）
- `REQUEST_HISTORY`：请求自己的近 10 场对局战绩（战绩页打开时发送；服务端以 `cssf:match_history` 回发）

**hud_data**（S2C）：`string mapName(64B)` + `int redKills` + `int blueKills` + `int remainingSeconds` + `bool inGame` + `varInt phase`（GamePhase ordinal）+ `string rosterJson(65536B)`。对局期间每秒广播（订阅式去重：内容不变跳过），结束时发 `inGame=false` 清除包。`remainingSeconds` 准备阶段=准备倒计时、战斗阶段=对局剩余秒数。`rosterJson` 为花名册 JSON（字段 u/n/t/k/d/lk/c/b/at/ai，详见 NETWORK.md），血量/存活由客户端本地读取。相关服务端新增：MatchSession 个人击杀/死亡/本条命击杀/上一条命击杀统计（EventListener 击杀与死亡事件写入）与玩家名缓存（setupPlayer 写入）。

**match_status**（S2C）：`enum type（MATCH_STARTING / MATCH_ENDED / VOTE_STARTED / VOTE_RESULT / COUNTDOWN）` + `string message(128B)` + `int redKills` + `int blueKills`。

**player_profile**（S2C）：履历 JSON 字符串；**UTF-8 字节数 ≥ 65536 时跳过发送**并 WARN（按字节校验，不是字符数）。

**leaderboard**（S2C）：分片包（`varInt partIndex` + `varInt totalParts` + `string data(32767B)`，每片 ≤30000 字节），拼接后为 `{"players":[{"name","kills","deaths","matches","wins"},...]}`——全服档案的排行字段快照。排序（K/D、胜率、总击杀）由客户端本地完成；履历页打开时经 `REQUEST_LEADERBOARD` 触发，重新切页即更新。详见 NETWORK.md §5.2。

**shop_data**（S2C）：`bool eligible` + `bool bombMode` + `bool hasDefuser` + `varInt money` + `bool buyWindowOpen` + `varInt defuserPrice` + `varInt colCount` + 循环列 `{string name(64B) + string icon(32000B) + varInt itemCount + 循环商品 {itemId(256B)/price/maxPurchase/team(8B)/displayName(256B)/icon(32000B)}}`——每列自带商品列表（列内商品即购买页网格一列）。数据流：客户端打开 ShopScreen 时在**构造器**发送 `REQUEST_SHOP`（放 init 会因界面刷新循环重复请求）→ 服务端 `sendShopData` 组装列（爆破图 1+4 列含空装备列 + 按阵营的 hasDefuser；死亡竞赛图 5 列；未配置分类列回退平铺 shopItems 单列）→ `ShopDataCache` 缓存并刷新界面；购买窗口翻转/结算/购买成功按订阅制重推。完整逐字节格式见 NETWORK.md §5.2。

**open_config_screen**（S2C）：空包。**request_config_sync**（C2S）：`string clientHash`（客户端本地缓存的核心配置哈希，空载荷防御解码兼容旧版客户端）。服务端限频 **2 次/秒/玩家**，超限拒绝并提示；哈希一致仅回 `config_meta` 小包，不一致下发全量。

**config_meta**（S2C）：`string configHash` + `string inUseMapsJson`。详见第 4 节哈希握手。

**config_sync / config_update**：分片机制详见第 4 节。

### 3.4 限频与防护汇总

| 位置 | 规则 |
|---|---|
| `request_config_sync`（C2S） | 服务端限频 2 次/秒/玩家，超限拒绝并提示 |
| `config_update`（C2S） | 重组防护：`totalParts ∈ [1,64]`、`partIndex` 越界丢弃、重复分片（位图去重）丢弃、单玩家累积 > 2MB 清空重组状态并 WARN、断线清理缓冲 |
| 客户端自身发包 | 客户端自超 50 次/秒抛 `ConfigSyncRateLimitException` 崩溃（自检） |

### 3.5 兼容性注意

- 枚举字段使用 **ordinal 序列化**：`ActionType`、`MatchStatusPayload.StatusType` 只能在枚举**末尾**追加新值，中间插入/删除会导致两端语义错位。
- 服务端与客户端模组版本必须一致；Fabric API 使用锁定的 0.115.6+1.21.1（`fabric.mod.json` 声明 `"fabric-api": "*"`，可按需收紧为 `>=0.115.6+1.21.1`）。
- 新增 S2C/C2S 包时两端必须同步注册，否则解码不一致会被原版断开连接。
- **不使用自定义命令参数类型**（服务器环境限制）：战队名参数用原生 `StringArgumentType.string()`，引号包裹空格名由 Brigadier 原生解析；命令树同步无自定义类型依赖。
- 原版限制：S2C 单包 64KB、C2S 单包 32768 字节——配置同步因此引入分片（下节）。

## 4. 配置同步与分片机制

配置 JSON（含 Base64 背景图）可能远超原版单包限制，两端均分片：

- **分片单位**：按 **UTF-8 字节**切分，每片 ≤ 30000 字节，且不切断多字节字符（中文安全）。
- **S2C `config_sync`**：`varInt partIndex` + `varInt totalParts` + `string data(≤32767B)`，data 拼接为核心配置 JSON `{"hash","maps","global"}`。触发时机：玩家 JOIN 哈希不匹配/超时兜底、任意 OP 保存配置后全服广播、玩家请求且哈希不匹配。
- **C2S `config_update`**：字段同上，客户端同样按 30000 字节/片发送（绕过原版 C2S 32768 字节硬限制）。
- **哈希握手省带宽**：JOIN 时服务端先发 `config_meta` 小包（核心配置 SHA-256 + inUseMaps）；客户端与本机磁盘缓存（`ConfigDiskCache`，按服务器标识隔离存 `config/cssf_client_cache/<serverKey>.json`）比对哈希，一致则回报哈希、服务端跳过全量下发（重连/重复进服从数 MB 降至约 200 字节）。哈希不匹配/无缓存/3 秒未回应 → 兜底全量下发。`request_config_sync` 携带客户端缓存哈希（空载荷防御解码兼容旧版）。
- **`config_meta` 的 inUseMaps**：当前活跃对局的地图列表（独立于哈希之外随小包同步——若计入哈希，对局开始/结束会令全员缓存频繁失效），客户端据此在配置界面阻止删除活跃地图并弹窗。
- **服务端重组防护**（防 OOM/DoS）：
  - `totalParts` 必须 ∈ [1, 64]，否则丢弃并 WARN；
  - `partIndex` 必须在范围内，重复分片（位图去重）直接丢弃；
  - 单玩家累积数据 > **2 MB** 时清空其重组状态并 WARN（合法上限 64 片 × 30KB ≈ 1.92MB，不会误伤）；
  - 断线自动清理重组缓冲。
- **重组完成后校验流程**：出生点非空、地图 ID 去重（新 ID 查重复）、活跃对局的地图禁删改 → 落盘（原子写）→ 全服广播新配置（客户端落盘新哈希，之后重连免全量）。
- **命令侧配置编辑**：`/cssf data edit map|global`、`delete map` 走同一 ConfigManager 写盘入口（`updateMap`/`updateGlobalConfig`/`removeMap`，含出生点非空与 ID 查重校验），成功后经 `NetworkHandler.broadcastConfigUpdate()` 全服广播（在线客户端免重连拿到新配置）。
- **开局时序**：`MatchManager.startMatch` 仅在初始化成功后才将玩家移出队列。

### 4.1 客户端同步保护

- 配置界面有未保存修改时，**阻断被动配置同步刷新**（防覆盖编辑内容）。
- 保存前校验失败（出生点为空 / ID 重复）的地图拒绝落盘。
- 旧 `maps.json` 的 `minPlayers` 自动迁移为 `minRedPlayers = minBluePlayers = minPlayers/2`（至少 1）；旧 `matchMode` 字段由 Gson 自动忽略。

## 5. 对局生命周期

```
入队（mapId@mode 复合键；单一无队伍名单，仅做容量检查 = maxRed + maxBlue 之和）
  ──► 开局条件：该模式队列总人数 ≥ minRedPlayers + minBluePlayers
  ──► 匹配成功三步确认流程（MatchStartFlow，地图队列与快速匹配共用）：
        ①开局投票（10s，同意 > 资格人数/2 且 ≥2；未通过 → 播报+10s 冷却后自动重发）
        ②队伍偏好（T/CT/无偏好，10s 超时无偏好）
        ③名牌显示投票（显示/隐藏，10s 超时弃票；显示票多则跳过开局后名牌投票）
        任一步骤玩家可关闭弹窗（按默认值推进）；流程中的玩家阻塞快速匹配发起
  ──► 流程结束 startMatchFromQueue → 开局时才分配队伍（QuickMatchEngine.splitIntoTeams）：
        随机打乱 → 战队聚组 → 战队优先 + 人数平衡分队（遵守 maxRed/maxBlue，尊重队伍偏好预放置）→ fixMinPlayers 修正两队最低人数
  ──► 同图竞技/休闲队列先到先得；开局成功后 dissolveQueuesForMap 解散该图全部剩余队列并提示玩家
  ──► startMatch（session.setCompetitive(queueMode)）
        竞技：InventoryManager 存包清包 + 发 defaultGear + 商店可用 + 友伤启用
        休闲：不动背包 + 不发装备 + 商店禁用 + 友伤禁用（同队伤害取消）
  ──► 准备阶段（prepareTime）→ 计分/计时 → 结束
        胜负：KILLS 先达 targetKills / TIMER 到 maxDuration 击杀多者
        平局：tieRule = DRAW 直接结束 / OVERTIME 发起加时投票（全票通过延长）
        结束：竞技恢复背包 + 传送原点；休闲仅传送原点；记录战绩（含近局 MatchHistoryEntry，仅此时一次）
  ──► 地图进入 cooldownSeconds 冷却
```

**快速匹配**：每秒尝试 → 优先搜未占用且不在冷却的地图直接开局 → 人数不足时并入目标地图的开局投票流程（`MatchStartFlow.joinOrStartForMap`：该图已有流程则并入可参与当期投票，无流程则合并发起，候选含同模式地图队列成员；单人快速匹配不发起投票直接开局）→ 仍不足且超过 `quickTimeout` 秒进入补位。

**补位**：加入同模式进行中对局（需 `reinforceable: true`），遵守队伍平衡，统一走 `MatchManager.registerAndSetupPlayer()`；CONDITIONAL 补到该队最低人数，ALWAYS 补到该队满员（`maxRedPlayers`/`maxBluePlayers`；为 0 = 无上限的队把所有等待玩家全部补入）。冷却中的地图被快速匹配过滤。

**边界系统**：对局内玩家离开其队伍生效的边界矩形开始警告计时 → 超过 `boundaryWarningTime` 秒处决，对方队 + `boundaryPenaltyKills`，本人记惩罚死亡，计时重置。**红蓝两队分别判定**：红队（team=1）优先用 `redBoundary`，蓝队（team=2）优先用 `blueBoundary`，队伍专属边界全 0（未配置）时回退公共 `boundary`（`MapConfig.getBoundaryForTeam`）；三边界全 0 时整体跳过检测。判定细节：坐标 floor 到方块后判定（站在边界方块上算界内）；某维 Min > Max 时自动交换。

**重生**：对局未结束自动传回本队出生点（`dimension` 维度正确传送）。

**计时器**：对局结束（含超时）需等待投票结果再终局，禁止重复调用 `handleTimerEnd`；投票超时/对局已结束时静默清理。踢人发起者有 `kickCooldownSeconds` 冷却。

## 6. 数据持久化与保护

| 文件 | 内容 | 说明 |
|---|---|---|
| `config/cssf/configs/maps.json` | 地图配置 | 原子写盘；单条坏数据仅跳过该条 |
| `config/cssf/configs/global.json` | 全局配置 | 原子写盘 |
| `config/cssf/data/players/<player_uuid>.json` | 玩家档案（战绩 + 近局战绩 recentMatches（上限 10 条 MatchHistoryEntry）+ 头像绑定 avatarType/avatarId + MVP 音乐名 mvpMusicName，逐玩家一文件，**进服即创建**） | 原子写盘；**损坏档案不加载、不覆盖**，玩家进服收到聊天警告，管理员修复后重启生效 |
| `config/cssf/data/bags/<player_uuid>.json` | 对局背包快照（逐玩家一文件） | 原子写盘；已有未恢复快照绝不被覆盖；损坏文件不加载、不覆盖、不删除；恢复 = 清背包 → 恢复 → 成功才删快照（null 字段保护），失败保留可重试；旧版单文件 `bags.json` 启动时自动迁移并重命名为 `bags.json.migrated` |
| `config/cssf/data/clans.json` | 战队数据（名称/缩写/徽标 base64/队长/成员/上限） | 原子写盘；损坏时 `loadFailed` 拒绝一切战队变更（创建/加入/退出等全部返回错误提示）且绝不覆盖用户文件，管理员修复后重启生效 |
| `config/cssf/debug/logs/fatalerr.log` | 保护模式错误日志（`ModGuardian.engage` 触发时追加写入；保护已启用后再次到达的未包装异常同样追加） | 每条记录含时间、入口位置、异常 `toString` 与完整堆栈；目录不存在自动创建；写盘失败仅记录控制台 WARN，不影响保护流程 |
| `config/cssf/download/<服务器名>/<yyyyMMdd-HHmmss>/` | `/cssf debug get_logs` 的落盘副本目录 | 服务器名取存档关卡名（非法文件名字符替换为下划线，取不到时回退 `server`）；按 `fatalerr` / `latest` / `all` 复制 `fatalerr.log` 与 `logs/latest.log`；保护模式下仍可执行 |
| **客户端** `config/cssf/client/config.json` | 客户端个性化配置（界面主题色 themeColor + 界面模式 uiMode（dark/light）+ 模糊模式 blurMode（frosted_glass/gaussian/box/mask/none）+ MVP 音乐开关 mvpMusicEnabled / 音量 mvpMusicVolume（0~4）+ 模组音效音量 soundEffectsVolume（0~4）+ 下载线程数 downloadThreads（1~512）+ 地图预设 mapPresets） | 懒加载 + 变更即原子落盘；损坏按默认值兜底 |
| **客户端** `config/cssf/download/<服务器地址>/<批次时间戳>/<文件名>` | `/cssf debug get_logs` 下发到执行者客户端的错误日志落盘（`cssf:log_download` 分片重组后写入；单机/局域网回退 `local`） | 分片越界/重复防御同配置同步口径；集齐才写盘 |
| **客户端** `config/cssf/client/cache/mvp_music/<host_port>/music/<murmur3>.<ext>` 与 `.../<host_port>/cover/<murmur3>.<ext>` | MVP 音乐与图标磁盘缓存（按服务器隔离，音乐与图标分子目录，按内容 MurmurHash3_x86_32 命名） | `MvpMusicCache` 下载后校验哈希再 ATOMIC_MOVE 落盘；**配置同步完成即**拉取索引并 `prefetchAll` 后台预下载全部资源（不等界面打开/玩家点击；下载池并发=客户端配置 downloadThreads 1~32 默认 3，可实时调整；同资源等待者回调去重；失败弹 ToastManager 提示栏）；失败 60s 冷却；索引回退文件 `mvp_music/index_<murmur3(url)>.json` 存于 mvp_music 根目录 |
| **客户端** `config/cssf/client/cache/config_files/<host_port>.json` | 配置磁盘缓存（核心配置 JSON + 哈希，按服务器隔离；标识中冒号等非法字符替换为下划线） | 哈希一致时重连免收全量配置；损坏/缺失静默降级为全量重拉 |
| **客户端** `config/cssf/client/cache/badges/<host_port>/<badgeId>.b64` | 徽标磁盘缓存（内容寻址，按服务器隔离，逐徽标一文件） | 分片收齐即落盘；进服上报已知 id 服务端免重发；文件名经 hex16 白名单校验，损坏静默忽略 |

战绩只在**对局结束时**记录一次（防双重计分）；停服时统一保存（单点注册，不重复）。`getGlobalConfig()` 返回共享只读实例以减少开销。

## 7. 管理员与调试命令

| 命令 | 权限 | 说明 |
|---|---|---|
| `/cssf match forceend <sessionId>` | OP≥2 | 强制结束指定对局；支持完整 UUID 或 `match list` 显示的 8 位短 ID（Tab 可补全，前缀歧义时会列出候选） |
| `/cssf config` | OP≥2 | 打开配置界面（唯一入口，匹配菜单不提供配置入口） |
| `/cssf reload` | OP≥2 | 从磁盘重新加载配置 |
| `/cssf data restore bags <玩家>` | OP≥2 | 恢复玩家全部已保存背包 |
| `/cssf data restore bags <玩家> <槽位>` | OP≥2 | 恢复指定槽位（0-40） |
| `/cssf data create player <玩家名\|UUID>` | OP≥2 | 强制创建玩家档案（支持离线玩家，名字经 UserCache 解析 UUID）；档案已存在（内存/损坏标记/磁盘文件任一）时提示已存在且**不覆盖**，需要重置请用 `cover` |
| `/cssf data create clan "<战队名>" [缩写] [队长]` | OP≥2 | 强制创建战队（跳过入队限制）：名称必填，缩写缺省自动推导，队长可指定在线/离线玩家（缺省为执行者）；名称或缩写已存在时拒绝并提示，需要重建请用 `cover`。名称含空格须加引号 |
| `/cssf data cover player <玩家名\|UUID>` | OP≥2 | 强制覆盖玩家档案：存在则丢弃旧档案（含损坏标记）重置为全新默认档案，不存在则直接创建；写盘并同步在线客户端 |
| `/cssf data cover clan "<战队名>" [缩写] [队长]` | OP≥2 | 强制覆盖战队：已存在则清除名称/缩写/成员索引后以全新档案重建（成员、徽标、创建时间等全部重置），不存在则直接创建；落盘并推送成员客户端。名称含空格须加引号 |
| `/cssf data get player <玩家名\|UUID> [字段]` | OP≥2 | 查看玩家战绩档案（支持离线玩家，全量输出含头像绑定行）；可选字段输出单值：kills / deaths / matches / wins / penaltydeaths / kd / name / uuid / avatar（未绑定时显示"未绑定"）/ mvpmusic（MVP 音乐名，未选时显示"未选择"）/ bags（背包快照概要：保存时间+非空物品数） |
| `/cssf data get clan "<战队名>" [字段]` | OP≥2 | 查看战队信息；可选字段输出单值：name / abbr / limit / leader / members / badge（超长 base64 只回长度与文件位置）/ createdat。**战队名含空格必须加引号**（string() 参数由 Brigadier 原生读引号并剥引号；无引号输入读到空格即停 → 解析失败）；**引号内名字首尾不得有空白**（`" Team Kun"` 不合法，执行器拒绝并提示正确写法 `"Team Kun"`）。Tab 补全：引号输入（`"Te`）→ 建议 `"Team Kun"` 完整引号名；无引号输入 → 裸词候选。字段为独立参数，Tab 裸字段词 |
| `/cssf data get map <地图ID> [字段]` | OP≥2 | 查看单张地图配置：省略字段输出全字段摘要；指定字段输出单值（id / displayname / enabled / wincondition / targetkills / maxduration / tierule / boundary / redboundary / blueboundary / redspawns / bluespawns / minplayers / cooldownseconds / minredplayers / minblueplayers / preparetime / boundarywarningtime / boundarypenaltykills / kickcooldownseconds / reinforcementmode / maxredplayers / maxblueplayers / reinforceable / dimension / background / shopitems） |
| `/cssf data get global <字段>` | OP≥2 | 指定字段输出单值：quicktimeout / gear（默认装备列表）/ mvpmusicurl（MVP 音乐索引根 URL）；global.json 原文查看已迁移至 `/cssf data get raw_file global` |
| `/cssf data delete player <玩家名\|UUID> [profile\|bags\|avatar\|all]` | OP≥2 | 删除玩家数据：省略类型默认 all（战绩档案 players/<uuid>.json + 背包快照 bags/<uuid>.json）；avatar=清除头像绑定（写盘并同步在线客户端三处展示点，原本无绑定时提示无可删数据）；档案删除同时解除损坏标记，玩家重进服后从零建档 |
| `/cssf data delete clan "<战队名>"` | OP≥2 | 删除战队（等同队长解散：清除三索引并落盘，在线成员收到通知与最新 MINE）。**战队名含空格必须加引号**（string() 原生引号解析）；引号内名字首尾不得有空白（同 get） |
| `/cssf data delete map <地图ID>` | OP≥2 | 删除地图配置（写盘并广播全服；正在对局中使用的地图拒绝删除，防对局僵死） |
| `/cssf data get raw_file maps\|global\|clans` | OP≥2 | 读取对应 JSON 文件原文（原 `get maps\|clans` 与 `get global` 不带字段的行为迁移至此）；≤1500 字符直接聊天输出，超出则回文件路径 + 开头预览 |
| `/cssf data edit player <玩家名\|UUID> <字段> <值>` | OP≥2 | 修改档案字段：kills / deaths / matches / wins / penaltyDeaths（支持离线玩家，改后写盘并同步在线客户端） |
| `/cssf data edit player <玩家名\|UUID> avatar <qq\|bili> <账号ID>` / `avatar clear` | OP≥2 | 设置/清除玩家头像绑定（支持离线玩家；账号 ID 纯数字，校验规则与客户端个性化页一致；改后写盘，在线玩家同步履历页/战队成员列表/队列页三处头像展示） |
| `/cssf data edit player <玩家名\|UUID> name <新名字>` | OP≥2 | 修改玩家档案显示名（仅影响履历/查询展示，不改 UUID；改后写盘并同步在线客户端） |
| `/cssf data edit player <玩家名\|UUID> mvpmusic <音乐名\|clear>` | OP≥2 | 设置/清除玩家 MVP 音乐（音乐名须存在于服务端 `mvpMusicUrl` 索引中；`clear` 或空串清除；改后写盘并同步在线客户端）。未配置 `mvpMusicUrl` 时拒绝设置 |
| `/cssf data edit map <地图ID> <字段> <值>` | OP≥2 | 命令侧修改地图配置任意字段（改后经 ConfigManager 写盘并广播全服在线客户端）：标量与整数字段直接赋值（targetkills/maxduration/boundarywarningtime/minredplayers/minblueplayers ≥1，其余整数 ≥0）；enabled/reinforceable 接受 true/false/1/0；wincondition=KILLS\|TIMER、tierule=OVERTIME\|DRAW、reinforcementmode=CONDITIONAL\|ALWAYS；boundary/redboundary/blueboundary 用 6 整数 `<minX> <minY> <minZ> <maxX> <maxY> <maxZ>` 或 clear 清空（全 0=未配置回退公共）；redspawns/bluespawns 用 `add <x> <y> <z>` / `remove <序号>`（至少保留 1 个）/ 不可 clear；shopitems 用 `add <物品ID> [价格] [限购]`（末尾两个纯数字解析为价格与限购，支持 "xxx 64" 数量后缀但此时需同时给价格限购）/ `remove <序号>` / `clear`；id 改名（非 ENDED 对局占用时拒绝，与删除同一保护）查重；displayname/background 接受任意文本（background 支持 clear） |
| `/cssf data edit global <字段> <值>` | OP≥2 | 命令侧修改全局配置（改后写盘并广播全服）：quicktimeout <秒≥1>；mvpmusicurl <http(s)://URL\|空>（MVP 音乐索引根 URL，空值清除，须 http/https 前缀）；gear set <槽位> <物品ID>（槽位与配置界面同口径：armor.head/chest/legs/feet、weapon.mainhand/offhand、armor.body、container.0~35，兼容简写 head/chest/legs/feet/mainhand/offhand 并统一落盘为全称（head 自动改写为 armor.head）；物品ID 可含数量后缀或 SNBT）；gear remove <槽位>（跨写法等价匹配，`head` 可删 `armor.head` 条目）/ gear clear。gear set 按槽位等价键覆盖同槽旧配置（head 与 armor.head 视为同一槽，不产生重复条目） |
| `/cssf data edit clan "<战队名>" <字段> <值>` | OP≥2 | 修改战队字段：name / abbr / limit（人数上限）/ leader（转让队长，支持离线成员）/ badge（URL、base64 ≤48KiB 或 clear 清空；游戏内命令 256 字符上限，超长 base64 经服务器控制台输入；改后写盘并推送成员客户端）。**战队名含空格必须加引号**（string() 原生引号解析）；**引号内名字首尾不得有空白**（`" Team Kun"` 不合法）。Tab 补全：引号输入 → `"完整名"`；字段（裸词）→ 值（leader=成员名、badge=clear、limit=常用数字） |
| `/cssf debug hud_test match_info_hud <t\|f>` | OP≥2 | 调试：强制显示/关闭比赛信息栏（屏幕顶部中央，淡入约 1 秒）。**仅作用于执行者自己的客户端**（信息栏为客户端显示，仅限游戏内玩家执行，不影响其他玩家）。开启后立即向执行者推送一次，此后每秒向其推送首个活跃对局的 HUD；无活跃对局时向执行者发调试预览计分板（地图名"HUD 调试预览"+ 0:0 + 90 秒倒计时，仅中央计分板无队伍卡片，验证显示链路）；关闭时立即向执行者发清空包（inGame=false）复位其 HUD |
| `/cssf debug hud_test <mvp_banner\|victory_banner> <t\|f>` | OP≥2 | 调试：非对局时显示/关闭 HUD 横幅（演示数据：胜利横幅"T 胜利/回合结束"，MVP 横幅 Steve + 演示曲目；经 PopupPayload 的 HUDTEST: 前缀通道下发执行者） |
| `/cssf debug hud_test match_succeeded` | OP≥2 | 调试：对执行者单人模拟匹配成功后的确认界面（跳过开局投票，从队伍偏好到名牌投票到加入对局播报；结算只播报不真正开局），用于预览 MatchReadyScreen 各阶段界面 |
| `/cssf debug hud_test vote` | OP≥2 | 调试：向执行者客户端发送一个模拟投票 HUD 面板（30 秒本地倒计时，到时自动按未通过滑出，无需服务端清理） |
| `/cssf debug item_parse_test <物品串>` | OP≥2 | 调试：物品字符串解析校验（等价 /give 格式），解析成功直接发放到执行者背包 |
| `/cssf debug audio_test <c4_defuse\|c4_explosion\|t_win\|ct_win>` | OP≥2 | 调试：模拟战局对应情形下的完整播报序列（非定位试听给执行者） |
| `/cssf debug bandwidth start\|stop\|get\|view` | OP≥2 | 调试：服务器带宽记录（Netty 管线最外侧字节计数器，统计每个连接加密压缩后的线路字节，含原版与模组全部流量；玩家 JOIN 时注入）。start=清零并开始逐秒采样；stop=停止并返回时长/总量/峰值汇总；get=当前最近 1 秒出/入站速率；view=总量/均值/峰值摘要 + 最近 15 条逐秒样本。采样线程为常驻 1Hz 守护线程 |
| `/cssf debug exception_protect_test_client` | OP≥2 | 调试：向执行者客户端发送测试异常触发包，走**客户端保护模式**完整流程（控制台堆栈 + `client_fatalerr.log` + 保护弹窗 + 快速重启选项），不崩溃游戏。仅限游戏内玩家执行 |
| `/cssf debug restart_cssf` | OP≥2 | 调试：**仅保护模式可用**——强制重启模组服务（解除保护、重载配置与数据），服务器本体无需重启 |
| `/cssf debug exception_protect_test [confirm]` | OP≥2 | 调试：全局异常保护链路测试（**危险操作，两步确认**）。不带参数=发起（发出警告并开启 30 秒确认窗口）；`confirm`=窗口内确认后从执行器抛出人为测试异常，经本命令的 guard 包装走与生产完全相同的保护链路（ModGuardian.engage → 控制台完整堆栈 → 写入 `config/cssf/debug/logs/fatalerr.log` → 全服公屏错误摘要 → 活跃对局强制结算 → 模组停用，服务器不崩）。保护已启用时被 guard 拦截并提示；重启服务器恢复（或用 `/cssf debug restart_cssf`） |
| `/cssf debug allow_c4 to_be_planted_freely <t\|f>` | OP≥2 | 调试：允许/不允许**任何情况下安放 C4**——对局内跳过全部情境限制（任意位置/任意阵营/任意阶段/可重复安放）；**对局外也可安放**（生成自由炸弹实体：matchId 为空、fuseTicks 自行倒计时、归零先播 c4_detonation 引信音、播完 DETONATION_LEAD_MILLIS 后自爆对附近全员结算伤害，可由任意玩家长按右键拆除，引信窗口内被拆则不爆）。仅内存态开关，重启恢复默认（关闭）；对局外安放/拆除进度存 BombInteractionManager 独立内存表，拆除时间同样按拆弹装备 tag 判定 |
| `/cssf debug read_errs` | OP≥2 | 调试：读取服务端日志 `logs/latest.log` **末尾 256KB**（尾部截读，不整读超大日志），解析最近 **3 条 ERROR** 条目按"最新在前"输出——时间 + 线程 + 消息（超长截 256 字符）；堆栈/续行只提示行数不逐行输出。支持控制台执行；文件缺失/不可读/无 ERROR 均有明确提示。行格式按 latest.log 的 `[HH:mm:ss] [线程/级别]: 消息` 识别，堆栈行（非该格式）归入上一条目计数 |
| `/cssf debug get_logs <fatalerr\|latest\|all>` | OP≥2 | 调试：把错误日志复制到服务端 `config/cssf/download/<服务器名>/<yyyyMMdd-HHmmss>/`（fatalerr=`config/cssf/debug/logs/fatalerr.log`，latest=`logs/latest.log`，all=两者），**并经 `cssf:log_download` 分片下发到执行者客户端落盘**（`config/cssf/download/<服务器地址>/<批次时间戳>/<文件名>`，仅限游戏内玩家）。**保护模式启用后仍可用**（仅复制/发送文件，不受功能停用拦截）；无匹配文件时提示"保护模式可能尚未触发"；Tab 补全三种目标 |

玩家可用命令见 [README.md](README.md) §五。

## 8. 配置文件字段参考

`maps.json`（数组，每项一张地图）：

| 字段 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `id` | string | 必填 | 地图唯一 ID（不可重复） |
| `displayName` | string | "" | 显示名 |
| `enabled` | bool | true | 是否启用 |
| `winCondition` | string | KILLS | `KILLS` / `TIMER` |
| `targetKills` | int | 10 | 击杀目标 |
| `maxDuration` | int | 1800 | 时限（秒，TIMER 用） |
| `tieRule` | string | OVERTIME | `OVERTIME` / `DRAW` |
| `minRedPlayers` / `minBluePlayers` | int | 1 / 1 | 两队各自最低人数（开局门槛 + CONDITIONAL 补位阈值） |
| `maxRedPlayers` / `maxBluePlayers` | int | 0 | 最高人数，0 = 无上限 |
| `cooldownSeconds` | int | 0 | 对局结束后的地图冷却 |
| `reinforceable` | bool | false | 是否允许补位 |
| `reinforcementMode` | string | CONDITIONAL | `CONDITIONAL` / `ALWAYS` |
| `prepareTime` | int | 5 | 准备阶段秒数 |
| `boundaryWarningTime` | int | 10 | 边界警告秒数 |
| `boundaryPenaltyKills` | int | 5 | 越界处决惩罚击杀（**仅死亡竞赛图生效**；爆破图不结算该分数，`setGameType` 切换为 BOMB 时自动清零，配置界面隐藏该项） |
| `kickCooldownSeconds` | int | 60 | 踢人投票发起冷却 |
| `dimension` | string | minecraft:overworld | 对局维度 ID（非法值回退主世界） |
| `boundary` | object | 全 0 | 公共边界 `minX..maxZ` 六个 int |
| `redBoundary` / `blueBoundary` | object | 全 0 | 红/蓝队专属边界，全 0 时该队回退 `boundary` |
| `redSpawns` / `blueSpawns` | 数组 | [] | 出生点 `{"x","y","z"}`（保存校验非空） |
| `shopItems` | 数组 | [] | 旧版平铺本图商品 `{"itemId","price","maxPurchase"}`（未配置 shopColumns 时回退；ShopItem 类保留在 GlobalConfig） |
| `shopColumns` | 数组 | [] | 死亡竞赛图商店分类列 `{"name","items":[ShopItem]}`（购买页网格 5 列生效；爆破图未配置队伍列时回退；旧键 `bombShopColumns` 自动迁移） |
| `shopColumnsT` / `shopColumnsCT` | 数组 | [] | 爆破图 T 方 / CT 方购买页分类列，各最多 4 列生效；按玩家队伍下发与购买（未配置回退 shopColumns） |
| `shopColumn1Items` | 数组 | [] | 爆破图购买页第 1 列（装备列）附加商品 `[ShopItem]`，排在固定首项拆弹装备之后；服务端按商品 `team`（T/CT/BOTH）过滤后下发，未配置时 T 方为空列 |
| `bombsites` | 数组 | [] | 包点 `{"name","x1","y1","z1","x2","y2","z2"}`：两角点定义的**长方体**（三轴取 Min/Max 含边判定，填反自动交换；旧版 `{"name","x","y","z","radius"}` 中心+半径格式由 ConfigManager.loadMaps 自动迁移为两点式，下次保存落盘新格式） |
| `backgroundBase64` | string | "" | 卡片背景图（PNG 的 Base64） |

`global.json`：`quickTimeout`（快速匹配超时秒数）、`defaultGear`（竞技默认装备 `{"slot","itemId"}`）、`mvpMusicUrl`（MVP 音乐云端索引根 URL，`http://` 或 `https://`，留空禁用）、`bombEconomy`（爆破图经济参数对象，CS 标准默认值，配置界面"经济"子标签与 Gson 均可编辑）：`startMoney`(800)/`maxMoney`(16000)/`killReward`(300)/`plantReward`(300)/`defuseReward`(300)/`winBonusElimination`(3250)/`winBonusObjective`(3500)/`loseBonusBase`(1400)/`loseBonusStep`(500)/`loseBonusMax`(3400)/`buyWindowSeconds`(20)/`defuserPrice`(400)/`casualMoneyMultiplier`(0.5，0~1 休闲奖励倍率，非法值回退 0.5)。slot 规范写法为 `armor.head/chest/legs/feet`、`weapon.mainhand/offhand`、`armor.body` 或 `container.0~container.35`（`/item replace entity` 语法，加载/提交统一由 GearSlots 归一为全称，旧简写 `head/chest/legs/feet/mainhand/offhand` 输入兼容并自动迁移落盘；与配置界面校验器同口径）。`InventoryManager.applyToSlot` 全部识别：armor.* 映射对应盔甲槽、weapon.* 映射主手/副手、container.N 替换主背包 N 号槽、armor.body 玩家无该槽位进背包/掉落、未知槽位塞背包或掉落；slot 为 null/空串的条目跳过。

## 9. 日志规范

所有 LOGGER 消息统一 `[CSSF - 模块名]` 前缀，例如：

```
[CSSF - MatchManager] Started match on town with 8 players
[CSSF - ClientNetwork] Failed to parse config sync
```

模块名与类/职责对应（与代码实际一致）：`Main`、`Network`、`ClientNetwork`、`Client`、`ConfigManager`、`MatchManager`、`QueueManager`、`VoteManager`、`ClanManager`、`InventoryManager`、`PlayerDataManager`、`EquipmentManager`、`EventListener`、`MatchScheduler`、`BlockPosAdapter`、`Commands`、`MatchMenuScreen`、`ClanCache`、`QueueStatusCache`、`BadgeCache`、`Base64ImageDecoder`。保护模式相关日志使用 `[CSSF - 保护模式]` 前缀（`ModGuardian`）。

## 10. 常见问题排查

| 现象 | 原因与处理 |
|---|---|
| 进服提示"未与服务端握手成功" | 服务端未装本模组或两端版本不一致；核对 `gradle.properties` 的 `mod_version`（构建后部署两端）与 Fabric API 版本 |
| 配置界面空白/地图列表空 | 配置同步未完成（等几秒）或分片失败，查看客户端 `[CSSF - ClientNetwork]` 日志 |
| 保存配置后部分地图消失 | 保存校验拒绝（出生点为空或 ID 重复），看服务端 `[CSSF - ConfigManager]` WARN |
| 保存配置时提示地图正在使用 | 该地图处于活跃对局中（`inUseMaps` 保护），先结束对局再改 |
| 匹配一直不开局 | 检查地图 `minRedPlayers/minBluePlayers`、是否已有对局占用、`cooldownSeconds` 冷却 |
| 商店显示"无法购买" | 仅竞技模式对局内可购买（BUY_ITEM 预检 + 发放双校验）；确认对局未 ENDED |
| 玩家战绩丢失且提示档案损坏 | `data/players/` 下 JSON 损坏；按日志中的玩家 UUID 修复或删除该文件（删除后从零开始） |
| 对局中玩家卡在边界外被反复处决 | 检查 `boundary` 是否配置正确；死亡重生会自动送回出生点 |
| HUD 一直显示旧对局数据 | 客户端未收到 `inGame=false` 清除包或断线未重置；查看 `[CSSF - ClientNetwork]` 日志 |
| 客户端商店数据不刷新 | `shop_data` 缓存问题；ShopScreen 构造器会发 REQUEST_SHOP，检查服务端限频与 isCompetitive 校验 |

## 全局异常保护（保护模式）

模组全部服务端入口（每秒调度、五个事件监听器、全部 C2S 网络接收器与 JOIN/DISCONNECT 回调、全部 43 个命令执行器、初始化注册与生命周期回调）均经 manager/ModGuardian 包装：

- 任一入口抛出未捕获 Throwable（含 Error）→ **进入保护模式**：完整异常堆栈打印到服务器控制台、**追加写入 `config/cssf/debug/logs/fatalerr.log`**、**向全体在线玩家公屏广播错误摘要**（发生位置 + 异常信息 + 前 8 行堆栈，超长截断，完整内容见日志文件）、尽力强制结算所有活跃对局（恢复玩家原点/背包/游戏模式），此后模组全部功能停用（各入口直接跳过，命令提示"模组已进入保护模式"），服务器本体继续运行，保护持续到重启；
- 保护模式启用后 admin 仍可用 `/cssf debug get_logs <fatalerr|latest|all>` 取出错误日志，或 `/cssf debug read_errs` 查看 latest.log 最近的 ERROR；
- 秒级调度不再逐任务吞异常——任一子系统异常即进入保护模式，避免带病运行；
- 停服保存（SERVER_STOPPING）为独立 try/catch：单项保存失败不跳过另一项（停服阶段保护模式无意义）。

**客户端保护模式**（`client/core/ClientModGuardian`，与服务端对等的镜像实现）：

- 全部 S2C 网络接收器（统一经 `exec` 入口）、客户端 tick、HUD 渲染回调、投掷物 tick/输入/渲染等入口均经 `run` 包装；界面输入事件经 `ScreenGuardianMixin` 重定向 `Screen.wrapScreenError`（CSSF 来源异常转保护、非 CSSF 原样重抛）；
- 任一入口抛出未捕获 Throwable → 控制台完整堆栈 + 追加写客户端配置目录的 `client_fatalerr.log`（与服务端 `fatalerr.log` 分开）+ 弹出 `ClientProtectionScreen`（错误位置/摘要/堆栈前 5 行/日志路径，"快速重启 CSSF"主题色按钮 + "关闭"保持保护）；
- 保护期间模组功能停用（按键仅提示不发包、接收器直接跳过）；"快速重启"清空客户端缓存（HUD/各 Cache/徽标/头像/MVP 音乐）→ 复位哈希握手与分片缓冲 → 本会话已验证版本直接恢复开关 → 发 `request_config_sync("")` 全量同步 → 关闭保护界面，无需重进服务器；
- 可用 `/cssf debug exception_protect_test_client` 触发一次真实链路测试（不崩溃游戏）。已知未覆盖：界面 render 循环异常（不经 `wrapScreenError` 的路径）仍会崩溃。

---

## 11. 第三方依赖与合规（JLayer / CSG）

客户端 MVP 音乐需要解码 MP3，而 Minecraft 原版音效系统只支持资源包内的 `.ogg`，因此引入纯 Java MP3 解码器 **JLayer**。投掷物系统则为 **CSG（CounterStrikeGrenades）的源代码移植**（见 11.3）。

### 11.1 JLayer 依赖明细

| 项目 | 内容 |
|---|---|
| 依赖 | `javazoom:jlayer:1.0.1`（本地文件 `libs/jlayer-1.0.1.jar`） |
| 构建声明 | [build.gradle](build.gradle)：`implementation name: 'jlayer-1.0.1'` + `include name: 'jlayer-1.0.1'` |
| 打包形态 | **jar-in-jar 独立嵌套 JAR**：`META-INF/jars/jlayer-1.0.1.jar`（Loom 自动写入 `fabric.mod.json` 的 `jars` 列表） |
| 许可证 | GNU Lesser General Public License（LGPL）2.1 |
| 许可证全文 | 仓库 `libs/LGPL-2.1.txt`；构建时复制为模组内 `LICENSE-JLAYER-LGPL-2.1.txt` |
| 版权与声明 | `THIRD_PARTY_NOTICES.md`（同时打进模组 jar 根目录），完整保留原始版权声明 |
| 完整源代码 | 仓库 `libs/jlayer-1.0.1-sources.jar`（与二进制同版本）；上游 <https://github.com/javazoom/jlayer> |
| 是否修改 | 未修改 JLayer 源码或二进制 |

代码引用 JLayer 时必须保持 `javazoom.jl.decoder.*` 包名不变，否则替换库后模组无法链接。

### 11.2 替换 JLayer（LGPL 允许的“可替换库”操作）

1. 解压模组 jar：`unzip chocolate-server-tacz-match-mod-<版本>.jar -d cssf-unpacked`；
2. 用自编译的、API 兼容的 JLayer 1.0.1 替换
   `cssf-unpacked/META-INF/jars/jlayer-1.0.1.jar`（保持文件名不变最简单）；
   若文件名不同，同步修改 `cssf-unpacked/fabric.mod.json` 中 `jars[].file`；
3. 重新打包（保持原结构）：`cd cssf-unpacked && zip -r ../chocolate-server-tacz-match-mod-<版本>-jlayer-replaced.jar .`；
4. 服务端与客户端部署同一份修改后的 jar（本模组两端必须同版本）。

> 若修改了 JLayer 源码，按 LGPL 要求必须公开修改后的完整源码；替换后的库仍需保留许可证与版权声明。
> 离线构建：以上 jar 与源码均已放入 `libs/`，`gradle build --offline` 不依赖外部 Maven 源。

### 11.3 CSG 投掷物（源代码移植，非二进制依赖）

本模组的投掷物系统（高爆手雷 / 闪光弹 / 烟雾弹 / 燃烧弹 / 莫洛托夫 / 诱饵弹）**移植自 CSG（CounterStrikeGrenades）1.5.2**，属于**源代码改写移植**而非二进制依赖：构建产物中不含任何 CSG jar，`libs/` 也不包含 CSG 文件。

| 项目 | 内容 |
|---|---|
| 上游项目 | CSG（CounterStrikeGrenades）1.5.2 |
| 原始形态 | Minecraft Forge 1.20.1 / Kotlin |
| 本模组形态 | Minecraft Fabric 1.21.1 / Java：服务端 `grenade.entity`、`grenade.item`、`grenade.util.GrenadeSettings` / `GrenadeMath` / `GrenadeHooks` / `GrenadeDamageTypes`、`api.grenade.CSGrenadesAPI` 与投掷物网络包；客户端 `client.grenade`（渲染 / 粒子 / 音效 / 输入） |
| 移植范围 | 六类投掷物的投掷弹道、引信、爆炸 / 燃烧 / 烟雾 / 致盲 / 诱饵行为与客户端表现；玩法数值集中在 `grenade.util.GrenadeSettings`（内置静态参数，不暴露配置界面） |
| 修改说明 | 为适配 Fabric 1.21.1 API、本模组网络层（`GrenadeThrownPayload` / `FlashBangExplodedPayload` / `SmokeSpreadPayload` / `FireGrenadePayload` / `DecoyShotPayload` 等）与 TACZ（反射接入）做了改写，不保证与原 mod 逐行一致 |
| 版权归属 | 原始创意、代码与美术 / 音效资源版权归 CSG 原作者（TheDarkColour）所有 |
| 许可证 | **MIT License**（Copyright (c) 2020 TheDarkColour）；全文见仓库根目录 `LICENSE_CSG`，构建时随模组打进 jar 根目录 `LICENSE-CSG-MIT.txt` |
| 玩家可见声明 | [README.md](README.md) §4.7、[CONFIG.md](CONFIG.md) §8 与 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 均注明"投掷物移植自 CSG" |
