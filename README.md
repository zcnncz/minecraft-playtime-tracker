# 我的世界时间统计工具 · Minecraft Playtime Tracker

把「总游玩时间 / 每个实例 / 每个存档 / 每天」统计出来，写进 PCL 的自定义主页。

纯静态分析：点一下按钮，扫一遍本地日志，**1 秒内跑完自己退出**。没有常驻进程、不开端口、不联网、不写注册表。

---

## 特点

- **零常驻**：只有一个短命进程，算完就走，完成后台干净
- **只用系统 Java**：要求 Java 11+，不需要 Node、Python 或任何额外运行时
- **数据全在本地**：读的是 `versions/<实例>/logs/*.log.gz` 和 `saves/<存档>/stats/*.json`
- **删掉的实例仍留史**：会话索引留了底，实例删了总榜上还在（标注已移除）
- **换电脑能跑**：目录靠自动识别，不写死盘符和用户名

## 会显示什么

PCL 主页上三张卡：

| 卡片 | 内容 |
|---|---|
| 游戏时长 | 总时长、启动次数、今天 / 昨天 / 近 7 天 / 近 30 天 |
| 各整合包 | 每个实例的时长排行 |
| 各存档 | 每个存档的累计时长 |

另外生成一个自包含的 `panel.html`（双击即可打开，不联网、不需要服务）：90 天热力图、每实例明细、每存档明细、最近 60 天逐日记录。

## 环境要求

- Windows
- **Java 11 或更高**（玩 MC 的电脑基本都有；`javaw` 在 PATH 里就行）
- PCL2（需要支持 XAML 自定义主页的版本）

## 用法

1. 把本目录下载 / 克隆到任意位置
2. 双击 `refresh.vbs` —— 第一次会全量扫日志（约 3~5 秒），生成 `PCL主页.xaml`、`panel.html`、`sessions.json`
3. 打开 PCL → 设置 → 个性化 → 自定义主页 → 类型选「读取本地文件」→ 选本目录的 `PCL主页.xaml`
4. 切回主页，左上角就是「游戏时长」卡片
5. 以后想更新：主页上点【更新统计】→ 等 1~2 秒 → 点【刷新主页】

> 为什么要两步：PCL 的「打开文件」事件不等程序跑完，所以「算完」和「让 PCL 重读」只能分开点。

## 文件说明

| 文件 | 作用 |
|---|---|
| `refresh.vbs` | 静默启动器（UTF-16LE 编码，别用 UTF-8 另存） |
| `refresh.jar` | 分析程序，扫日志 → 算数字 → 写主页和面板 |
| `Refresh.java` | 源码，想改逻辑时用 |
| `PCL主页.tpl.xaml` | 主页模板（不会被修改；首次运行会据此生成 `PCL主页.xaml`） |
| `panel.tpl.html` | 面板模板 |
| `说明.txt` | 更详细的中文说明 |
| `PCL主页.xaml` | 生成物，每次更新都会重写（已在 `.gitignore` 里） |
| `panel.html` | 生成物，完整面板 |
| `sessions.json` | 会话索引，约 25KB，记录每次游戏的起止；删了会重新扫日志 |
| `pcl-path.txt` | 自动生成，记住上次找到的 PCL 目录；删了会自动重新找 |

## 它是怎么找到 PCL 和 Minecraft 的

第一步找 PCL 数据目录（含 `Setup.ini` 的那个），依次尝试：

1. 读本目录的 `pcl-path.txt`（上次成功的记录），失效就静默跳过
2. **扫快捷方式**：桌面、公共桌面、开始菜单程序、任务栏固定项（递归进子文件夹），
   读 `.lnk` 的目标 exe，只认名字带 PCL / Plain Craft 的，再按
   「exe 同目录有 Setup.ini → 下级子目录有 → 上一级有」推出数据目录
3. 从本目录往上数三级，逐个子目录找 `Setup.ini`
4. 常见位置：桌面 `PCL` / `PCL2`、`AppData\Roaming\PCL`

第二步从 `Setup.ini` 推 `.minecraft`：读 `LaunchFolderSelect`，例如 `$.minecraft\`，
`$` 表示「PCL 数据目录的上一层」，展开成真实路径；写绝对路径就直接用。

## 数字是怎么算的

| 指标 | 来源 | 说明 |
|---|---|---|
| 每天 / 每实例 | `logs/*.log.gz`，一个文件一次游戏，取首尾时间戳相减 | 含加载和挂机时间，比「真在玩」略高 |
| 每存档 | `stats/<uuid>.json` 里的 `play_time` | 游戏自己记的，精确；但只有累计，没有「哪天玩了多久」 |

日志里没有存档标识，所以**存档级的每日分布拿不到**，这是数据源的硬限制。

主页和面板都是「上次点更新时的快照」，不会自动跳数字。XAML 是静态文本，PCL 只负责渲染，
不会自己读日志算时间。

## 已知限制

- **需要 Java 11+**。用 PCL 内置下载的 Java 8 跑不起来（class 版本不兼容），这是当前最大的兼容性缺口
- **暂不支持 PCL 社区版（PCLCE）**，它的配置格式是 JSON 而不是 `Setup.ini`
- 只支持 Windows
- 失败时（找不到 PCL 目录）目前是静默退出，需要看控制台或手动排查

## 重新编译

```bat
javac -encoding UTF-8 --release 11 -d . Refresh.java
jar --create --file refresh.jar --main-class Refresh Refresh.class "Refresh$InstRow.class" "Refresh$InstStat.class" "Refresh$Json.class" "Refresh$Save.class" "Refresh$SaveRow.class" "Refresh$Sess.class" "Refresh$Stat.class"
del *.class
```

带 `$` 的类名必须加引号，否则命令行会把它当变量。

## 许可

[MIT](LICENSE)。

随便用：改、删、闭源、商用、打包进自己的东西里都行，唯一的要求是保留版权声明和许可声明。不提供任何担保。
