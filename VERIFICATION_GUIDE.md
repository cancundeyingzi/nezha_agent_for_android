# 真机验证操作手册

配套 [真机验证清单](DEVICE_VERIFICATION.md)，本手册提供传统功能的操作步骤。
MCP 命令和读取见 [R1 手测](docs/R1_MANUAL_TEST.md)，工作目录文件操作和配置查询见 [R2 联调步骤](docs/R2_WORKSPACE.md)。

---

## 〇、准备工作

### 需要的东西

| | 用途 |
|:--|:--|
| Android 设备（真机或模拟器） | 被测端 |
| 一个可用的哪吒面板 | 下发任务、观察上报 |
| `adb` | 看日志、查服务状态 |
| 一台内网机器能跑 HTTP 服务 | 只有 NAT 验证需要 |
| Shizuku 或 Root | 只有 P1 需要 |

### 安装

```bash
cd <项目根目录>
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 开一个日志窗口，全程挂着

```bash
adb logcat -c                      # 先清空
adb logcat -s NezhaAgent:V         # 只看本应用的日志
```

> 应用所有日志的 TAG 都是 `NezhaAgent`。日志同时也在**应用内的日志页**可见，
> 手机上不方便接电脑时可以看那里。

### 常用观察命令

```bash
# 服务是否在运行、前台类型是什么
adb shell dumpsys activity services com.nezhahq.agent

# 看通知栏当前文案
adb shell dumpsys notification --noredact | grep -A3 "Nezha Agent"

# 悬浮窗是否还挂着（验证第 6 项用）
adb shell dumpsys window windows | grep -i nezha

# 应用私有目录（debug 包可用 run-as）
adb shell run-as com.nezhahq.agent ls -l cache/
adb shell run-as com.nezhahq.agent ls -l shared_prefs/
```

---

## P0-1 文件管理器（TaskType 11）

### 前置

1. 在「配置 → 高级特性」打开「允许面板远程管理文件」。
2. 验证普通模式的共享存储访问时，按设备系统版本授予相应的存储权限。Android 11 及以上可在「特殊应用权限 → 所有文件访问」查看授权。
3. 在共享存储中准备一个新建的专用测试目录和合成文件。下文使用 `/sdcard/Download/nezha-file-test/` 举例。每次核对返回的实际路径，目录不可读时传统文件管理可能回退到 `/sdcard/`。

### 1.1 目录列表返回文件+目录

**操作**：从面板打开该设备的文件管理，进入包含一个文件和一个子目录的测试目录。

**通过**：返回路径是测试目录，能看到文件和子目录。支持 v2 的面板可再用大目录验证分页结果是否完整。

**失败排查**：缺少条目时，查看返回路径、系统授权和目录可读性。Android 11 及以上可用下面的命令记录授权状态。

**抓取**：
```bash
adb shell appops get com.nezhahq.agent MANAGE_EXTERNAL_STORAGE
```

### 1.2 下载小文件

**操作**：在测试目录里准备已知内容的文件，再从面板下载。
```bash
adb shell mkdir -p /sdcard/Download/nezha-file-test
adb shell "echo hello-nezha > /sdcard/Download/nezha-file-test/test-small.txt"
```

**通过**：面板成功下载，内容为 `hello-nezha` 加换行。支持 v2 的面板再下载一个零字节文件，确认能正常结束且副本大小为零。

### 1.3 下载大文件（120 MiB）

**操作**：
```bash
adb shell "dd if=/dev/zero of=/sdcard/Download/nezha-file-test/test-big.bin bs=1M count=120"
```
从面板下载它。

**通过**：完整下载，大小为 120 MiB，传输过程中探针**不掉线**。此处验证传统下载，100 MiB 上限适用于传统上传及 MCP 的双向传输。

**失败长这样**：传到一半卡死 / 探针掉线重连 / OOM 崩溃

**抓取**：
```bash
adb logcat -s NezhaAgent:V | grep -i "文件管理"
adb shell dumpsys meminfo com.nezhahq.agent | head -20
```

### 1.4 上传文件

**操作**：从支持该大小的面板上传恰好 100 MiB 的文件到测试目录，再尝试上传 100 MiB 加 1 字节的文件。

**通过**：等于上限的上传保存成功，文件内容一致。超过上限的请求返回错误，旧目标保持完整。超限后重新打开文件管理会话再继续。
```bash
adb shell ls -l /sdcard/Download/nezha-file-test/
```

### 1.5 上传中断的残留清理

**操作**：
1. 面板发起一个限额内的大文件上传，覆盖测试目录里内容已知的旧文件。
2. 传到一半时**关闭设备网络**（飞行模式）
3. 等待文件会话结束，检查旧文件和缓存。检查应用私有目录使用 debug 包：
   ```bash
   adb shell run-as com.nezhahq.agent ls -l cache/ | grep nezha_upload_
   ```

**通过**：会话中止后旧文件内容不变，上传缓存消失。若进程被强制终止且留下缓存，下次启动 Runtime 会在接收任务前清理残留。

### 1.6 会话数上限

**操作**：面板上**同时**打开 3 个文件管理会话

**通过**：第 3 个被拒绝，提示中包含
> `The device has reached the limit of 2 active sessions for task type 11.`

`StreamSessionManager` 为传统文件管理分配 2 个并发位。

---

## P0-2 NAT 内网穿透（TaskType 9）

### 前置

1. 「配置 → 高级特性」→ 打开「允许面板内网穿透」。
2. 在**与手机同一内网**的机器上起一个 HTTP 服务：
   ```bash
   # 在内网机器上（假设 IP 是 192.168.1.100）
   python3 -m http.server 8000
   ```
3. 先确认手机能访问它（手机浏览器打开 `http://192.168.1.100:8000`）

### 2.1 双向连通

**操作**：面板 → 该设备 → NAT/内网穿透 → 目标填 `192.168.1.100:8000`
→ 通过面板给出的入口访问

**通过**：能看到该 HTTP 服务的目录列表，页面内容完整

**失败长这样**：连接建立但无数据 / 数据截断 / 立即断开

**抓取**：
```bash
adb logcat -s NezhaAgent:V | grep -i "NatManager"
```

### 2.2 目标不可达时不挂死

**操作**：连接同一测试机上未监听的端口。

**通过**：建连在 10 秒总期限内失败，会话正常关闭并有错误提示。

**失败长这样**：面板一直转圈、会话未释放，或后续 NAT 请求也失败。`StreamSessionManager` 为 NAT 分配 32 个并发位。

**验证会话是否释放**：重复此操作 3 次后，再做一次 2.1 应仍然成功。

### 2.3 传输中关闭开关

**操作**：
1. 建立一个 NAT 会话并保持流量（如浏览器持续加载）
2. 应用内**关闭**「允许面板内网穿透」
3. 面板发起**新的** NAT 请求

**通过**：
- **新**请求被拒绝，提示 `Remote NAT is disabled on Android Agent.`
- **已建立**的会话继续工作（这是设计如此，非缺陷）

---

## P1 传统功能的 Root/Shizuku 授权

传统文件管理和应用进程查询通过 `RootShell.isAuthorized()` 检查有效授权。分别记录 Root、Shizuku 和普通应用模式的结果。

### 前置

打开 Root/Shizuku 模式，按所选后端完成授权并启动探针。使用 Shizuku 时，确认应用内状态显示「Shizuku 已授权」。

也可用应用内「即时测试」确认：
> `▸ Shell 会话: su`（或 `shizuku`）
> `▸ Shell 存活: ✅`

### Root 模式**开启**时逐项确认

| # | 操作 | 通过标准 |
|:--|:--|:--|
| 3.1 | 文件管理打开 `/data/`（普通权限看不到的目录） | 能列出内容（走 `ls` 命令分支） |
| 3.2 | 上传合成文件到本次测试专用且所选后端可写的目录 | 上传成功，内容与本地一致 |
| 3.3 | 从同一目录下载 3.2 上传的文件 | 下载成功，文件内容一致 |
| 3.4 | 面板终端执行 `@agent apps processes` | 返回用户应用进程列表或无运行中、缓存中应用的提示 |
| 3.5 | 面板终端执行 `@agent screenshot` | 无障碍不可用时能通过 `screencap` 兜底成功 |

### Root 模式**关闭**时确认降级

| # | 操作 | 通过标准 |
|:--|:--|:--|
| 3.6 | 重复 3.1 | 优雅降级（列不出 `/data/` 但不崩溃） |
| 3.7 | 重复 3.4 | 返回提示「应用进程查询需要 Root/Shizuku 模式」 |

切换模式后重启探针，记录「即时测试」显示的 Shell 类型和存活状态，再执行对应步骤。

---

## P2-4 连接重试和启动重试

### 4.1 gRPC 连接失败和恢复

**操作**：连接测试面板并确认状态上报。让该面板暂时不可达，观察通知和日志，然后恢复访问。

**通过**：TLS 模式进入「连接断开，正在重连...」，恢复后重新收到状态回执并显示「已连接到面板」。重连等待是从当前上限内随机取值，上限从 5 秒递增到 30 秒。成功收到本轮首次状态回执后，下一次故障从 5 秒上限重新开始。

**日志同步确认**：
```bash
adb logcat -s NezhaAgent:V | grep -E '连接中断|gRPC 通道重建失败'
```

### 4.2 Runtime 启动失败后的重试

Runtime 启动遇到暂时性错误时，通知显示「连接暂不可用，N 秒后重试」。等待依次为 5、10、20、40、60 秒，之后保持 60 秒。此时点「启动探针」会立即重试并重置等待。此路径由 `AgentConfigCommandProcessorTest` 和 `StartRetryPolicyTest` 注入失败来验证。

### 4.3 配置无效时不重试而是停止

**操作**：停止探针后，在配置页清空密钥，点「启动探针」。

**通过**：
- 弹出提示 `请先填写客户端密钥 (Secret)`，**服务根本不启动**

`AgentConfigCommandProcessorTest` 另覆盖存储中的配置无效时停止服务和取消启动重试。

---

## P2-5 能力开关即时生效

### 5.1 关闭远程命令后新请求立即被拒

**操作**：
1. 打开「允许面板远程执行命令」，启动探针，等待通知显示 **`已连接到面板`**
2. 面板下发一条命令（TaskType 4），确认能执行
3. **保持探针运行**，应用内**关闭**该开关
4. 面板**再下发**一条命令

**通过**：
- 第 4 步返回 `Remote shell execution is disabled on Android Agent.`
- **通知栏仍显示 `已连接到面板`**，探针**没有掉线**

**失败长这样**：
- 命令仍然执行 → 开关没生效（这是本次修复的核心缺陷）
- 探针断线重连 → 走成了完整重载，不符合设计

**日志确认**：
```bash
adb logcat -s NezhaAgent:V | grep -i "capabilit\|REFRESH"
```

### 5.2 文件、NAT、工作目录与配置查询

对「允许面板远程管理文件」（拒绝语 `Remote file manager is disabled on Android Agent.`）
和「允许面板内网穿透」（拒绝语 `Remote NAT is disabled on Android Agent.`）重复 5.1。
已建立的传统文件、NAT 和普通终端会话继续至会话结束。MCP 活动任务的撤权、工作目录更换和配置查询复核按 [R2 联调步骤](docs/R2_WORKSPACE.md) 验证。

---

## P2-6 悬浮窗保活

### 6.1 停止探针后悬浮窗被移除

**操作**：
1. 授予悬浮窗权限，「工具」页打开**悬浮窗保活**
2. 启动探针
3. 确认悬浮窗已添加：
   ```bash
   adb shell dumpsys window windows | grep -i nezha
   ```
   应能看到一条窗口记录
4. **停止探针**
5. 再执行一次上面的命令

**通过**：第 5 步**查不到该窗口**

**失败长这样**：停止后窗口仍在
→ 这正是修复前的行为（在 IO 线程调 `removeView` 抛异常被吞掉）

**日志确认**：应出现 `OverlayKeepAlive: 悬浮窗已移除`，
而**不是** `OverlayKeepAlive: 移除悬浮窗失败`。

### 6.2 重载期间短暂消失属正常

**操作**：探针运行中，主页点「启动探针」触发重载

**通过**：悬浮窗短暂消失后重新出现

**说明**：保活资源随运行时生命周期，重载期间不上报也就无需保活。这不是缺陷。

---

## P2-7 停止服务不再 ANR

**操作**：
1. 启动探针并连上面板
2. 建立**多个**流式会话：开 2 个文件管理 + 若干 NAT 会话，保持流量
3. **在会话活跃时**点「停止探针」

**通过**：
- **不出现「应用无响应」弹窗**
- 界面立即响应，能继续操作

**失败长这样**：界面卡住数秒到十几秒，或弹出 ANR 对话框

**抓取（若失败）**：
```bash
adb shell ls -l /data/anr/
adb pull /data/anr/anr_<最新那个> ./anr-trace.txt
```
重点看主线程栈里是否有 `runBlocking` / `cancelAndJoin`。

---

## P3-8 UI 走查

逐屏走查真实系统权限界面、导航与提示。Activity 重建已有仪器覆盖，范围见 [设备回归说明](docs/DEVICE_REGRESSIONS.md)。

### 8.1 逐屏点一遍

**配置页**：连接输入、TLS、粘贴解析、启动/停止、即时测试、重置配置存储。在「高级特性」检查 Root/Shizuku、远程能力开关和 MCP 工作目录的选择、保存与清空。

**工具页**：本地诊断、模拟设备、音频保活、悬浮窗、VPN 兼容、开机自启和权限状态跳转。

**导航**：底部栏切换

### 8.2 提示语都能弹出（重点）

逐一确认操作结果与显示的提示一致：

| 触发 | 期望提示 |
|:--|:--|
| 粘贴板解析配置 | `配置已解析完成` |
| 剪贴板为空时解析 | `剪贴板中没有可解析的安装脚本` |
| 启动探针 | `后台探针服务已启动` |
| 停止探针 | `后台探针服务已停止` |
| 工具页修改音频保活、悬浮窗或 VPN 兼容 | `配置已保存，请在主页停止并重新启动探针以生效` |
| 配置页保存远程能力开关或 MCP 工作目录 | 界面显示已保存状态，运行中的探针按新授权处理请求 |
| 重置配置存储 | `配置已重置，请重新填写连接信息` |
| 开启模拟器 | `娱乐模拟设备已开启` |

**失败长这样**：某个操作**完全没有提示**（事件丢失），或提示**延迟很久**才出现

### 8.3 旋转不丢状态

**操作**：填一半配置 → 旋转屏幕

**通过**：输入内容、开关状态、模拟器计数全部保留

### 8.4 Shizuku 授权竞态（重点）

**操作**：
1. 确保 Shizuku 已运行但**尚未授权**本应用
   （可先在 Shizuku 应用里撤销本应用的授权）
2. 应用内打开 **Root 模式** 开关 → 弹出 Shizuku 授权对话框
3. 点「允许」后**立刻旋转屏幕**（越快越好）

**通过**：界面显示 `✅ Shizuku 已授权`，且弹出 `Shizuku 权限已授予，ADB Shell 模式可用`

**失败长这样**：授权明明点了「允许」，但界面**毫无反应**、状态仍是「等待 Shizuku 授权...」
→ 这正是修复前的行为（结果在 Activity 重建与首次组合之间丢失）

多试几次，这是时序窗口，单次成功不能完全排除问题。

---

## P3-9 Android 15 升级

> 需要一台 **Android 15（API 35）** 设备或模拟器。

### 9.1 edge-to-edge 无遮挡

> 此项**已在 Android 16 上复现过一次故障**：标题跑到了状态栏时间的下面。
> 根因是页面承载在嵌套的 `ComposeView` 里，那是独立的 composition 根，
> window insets 传不进去，`WindowInsets.statusBars` 读到 0 导致 padding 形同虚设。
> 已改为在外层读取 inset 后作为参数传入，请重点复验。

**操作**：在 Android 15/16 设备上逐屏浏览，并旋转屏幕各看一次

**通过**：顶部内容不被状态栏压住，底部导航栏不遮挡按钮

**失败长这样**：标题被状态栏切掉、与系统时间重叠，或底部按钮点不到

### 9.1b 挖孔/刘海设备

**操作**：在有挖孔或刘海的设备上**横屏**浏览

**通过**：内容未被摄像头区域裁切

**说明**：修复后用的是 `safeDrawing` 而非 `statusBars`，因此同时覆盖显示屏缺口。

### 9.1c 中文行距

**操作**：逐屏检查文字排版

**通过**：行距正常、卡片未被撑高、文字未异常换行

**说明**：`elegantTextHeight` 在 targetSdk 35 起默认为 true，会改变行高，
对 CJK 字体的影响比拉丁字体明显。

### 9.2 前台服务长时间运行

**操作**：启动探针后放置**数小时**（可过夜）

**通过**：
- 通知栏常驻，面板持续收到上报
- 服务未被系统终止

**中途检查**：
```bash
adb shell dumpsys activity services com.nezhahq.agent | grep -i "foreground\|isForeground"
```

---

## 附：失败时该抓什么

任何一项失败，请提供以下三样，我可以据此定位：

```bash
# 1. 完整日志（从复现开始）
adb logcat -c && <复现操作> && adb logcat -d -s NezhaAgent:V > nezha-log.txt

# 2. 服务状态
adb shell dumpsys activity services com.nezhahq.agent > service-dump.txt

# 3. 若是崩溃或 ANR
adb logcat -d -b crash > crash-log.txt
adb shell ls /data/anr/
```

外加一句话说明：**做了什么操作 → 期望什么 → 实际看到什么**。

---

## 附：快速回归（改动后重跑）

按本次改动选择对应项目并记录实际结果。

1. **P2-5** 关闭远程能力后拒绝新请求。
2. **P2-7** 多会话下停止探针，界面继续响应。
3. **P0-1** 传统文件列表、上传边界和中断清理。
4. **P3-8.2** 配置生效和操作提示。
5. 按 R2 手测验证工作目录操作、活动任务撤权和只读配置查询。[R2 联调步骤](docs/R2_WORKSPACE.md)
