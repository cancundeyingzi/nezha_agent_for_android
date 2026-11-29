# R1 MCP 运行时

Runtime 现已安装 Task15 Exec、Task16 FsList、Task17 FsRead。Task12–14、18–20 继续返回 `successful=false` 的明确 unsupported。旧 Task4、Task8/9/11 的执行和会话协议继续沿用原入口。

## 组件与作用域

| 组件 | 拥有的状态与职责 |
| --- | --- |
| `AgentRuntime` | 不可变配置快照、根 `SupervisorJob`、start/stop 状态、keepalive、helper owner、上传残留清理和 shutdown coordinator；负责装配平台采集器、gRPC 与执行器 |
| `ConnectionSupervisor` | 完整连接尝试、状态发布、认证/TLS 错误识别及退避；仅本次尝试首次有效状态回执重置退避 |
| `MetricReporter` | 初始主机上报、状态流；GeoIP 借用根 scope 异步获取和补报，原子替换最新 Job，旧 completion 只清自己的引用 |
| `TaskDispatcher` | 读取应用级已发布授权并管理当前 MCP 引用；外层 task scope、8 个探测 worker/64 条队列、2 个传统命令 worker/16 条队列、legacy 结果通道、MCP 注册和路由 |
| `StreamSessionManager` | 每个外层 task scope 一份，显式借用该 scope；传统 terminal/NAT/file 解析、配额、启动与 lease 释放，不自建后台 scope |

```mermaid
flowchart TD
    runtime[Runtime SupervisorJob] --> network[网络 GeoIP]
    runtime --> connection[完整 connection attempt]
    connection --> metrics[状态上报流]
    connection --> tasks[外层 task scope]
    tasks --> workers[探测与传统命令各自的 workers / 队列 / legacy 结果]
    tasks --> legacy[传统 terminal / NAT / file 会话]
    tasks --> producer[可替换 RequestTask producer]
    producer --> mcp[本次 MCP registration / 后端任务 / 结果预留]
```

传统流配额仍为总计 36，terminal 2、NAT 32、file 2，StreamID 不超过 256 UTF-8 字节，NAT Host 不超过 1024 字节。配额 acquire、会话 launch 和 completion 释放登记之间没有挂起点。取消到达时即使会话体未运行，也由 Job completion 归还 lease。

主机信息握手 5 秒、状态回执 10 秒、状态上报间隔 2 秒；完整重连使用 5–30 秒上限的 full jitter 退避。TLS 错误继续使用 TLS 重试，不自动降级。

GPU 采集由 Runtime 独立协程执行，状态上报读取最多 10 秒内、同权限模式的最近有效样本。两条 `dumpsys` 降级命令共用 2 秒预算，首次查询最多占 1 秒。分网卡流量来源在各网卡连续可见期间计算增量，网卡加入或计数回退时重建对应基线。

GPU 型号由进程内唯一的后台 EGL 查询取得。首次上报和界面即采即看可以先使用空值。查询成功后缓存型号，活动连接补报一次主机信息。查询失败后至少等待 30 秒再重试。驱动卡住期间不再启动并行查询，断开连接或停止 Runtime 时会取消该会话的等待。

GeoIP 是可失败的附加信息，主机信息上报完成后异步获取，不阻塞状态流和任务流，也不因查询或补报失败重建连接。IPv4/IPv6 各有 4 秒查询期限、60 秒缓存和连续失败 3 次后的 30 秒退避；成功结果立即按地址族保存，不被另一族的超时或调用取消丢弃。两族均不可用或补报失败时，根作用域内的任务等待 30 秒再试；网络回调或下次连接会替换该任务。获取结束后读取当前可用 stub，GeoIP RPC 仍有 5 秒期限，整个获取另有 10 秒兜底期限。停止 Runtime 会取消查询及重试等待。

传统 Task4 命令最多同时执行 2 条，另有 16 条等待；HTTP/ICMP/TCP 等短任务保留 8 个 worker 和 64 条等待。两类队列独立准入，满载时返回明确失败；任务执行前再次检查当前授权，结果仍由原有有界通道传输。任务流空闲替换保留两组 worker，完整连接失败和 Runtime 停止则取消并等待两组任务。

Task4 用单调时钟计时，以秒填写 `TaskResult.delay`。每条命令使用应用 UID 下的独立进程组。Shell 结束后，组长先回传退出码并等待父进程清理。父进程核验组长身份，确认进程组退出后按 Shell 退出码报告结果，同组中已重定向输出的后台进程也随之回收。超时或取消同样触发清理，超时结果保留输出上限内已读取的内容。

HTTP 探测使用可取消的 OkHttp 异步请求，协程取消会调用 `Call.cancel()`，响应在回调内消费并关闭。网络请求及外层协程均受 15 秒总期限约束，后者也覆盖 OkHttp 排队和平台 DNS 等待；到期返回任务失败，外部取消继续传播。连接/读取超时仍为 10 秒，证书链和主机名验证保持启用。

TCP 探测与 NAT 使用共享 `TcpConnector`，总建连期限分别为 5 秒和 10 秒，覆盖排队、系统 DNS 解析及 Socket 连接。单调时钟计算每阶段剩余预算，Socket 不会因余量取整为 0 而进入无限等待。DNS 和连接各用独立的进程级有界线程池，Runtime 重建不增加线程池；队列满时返回失败。取消移除排队工作、立即结束调用方等待，并关闭已创建的 Socket；取消时尚未交付的连接也会回收。

平台 DNS 不保证能中断。已经开始的原生解析继续占用有限线程直到实际返回，迟到结果直接丢弃，不为已退出的任务创建连接。Runtime 停止等待自身协程和 Socket 释放，不等待这些没有持有 Socket 的平台解析返回。

HTTPS 探测的证书到期时间以 UTC 编码为面板兼容的 `yyyy-MM-dd HH:mm:ss +0000 UTC`。ICMP 优先读取系统 `ping` 回包行的 RTT，无法解析时使用原耗时回退。

传统文件管理按会话协商协议。旧面板使用 v1，下载以声明长度结束，除末块外每块恰好 1 MiB。新面板发送问候并收到 `NZHI 2` 后启用 v2，支持目录分页、空文件下载和带字节计数的结束帧。每个 v2 帧连同帧头最多 1 MiB。[上游协议定义](https://github.com/nezhahq/agent/blob/v2.5.0/pkg/fm/framed_protocol.go)

高权限目录枚举共用 Shell 的 4 MiB 输出预算。超过预算时会尝试用应用权限读取该目录，读取失败再回退到默认目录。分页响应中的路径标明实际列出的目录。

普通和高权限下载均在已打开的普通文件描述符上取得长度和正文。空文件在发送零长度头之前确认 EOF 和读取后端退出状态，非空文件在最终确认后发送末块。v1 已发下载头后读取失败，发送可区分的 `NERR` 并结束文件流；v2 可以在错误帧后继续下一条命令。

两代协议的上传正文均按声明字节数接收，上限为 100 MiB。收到超限或缺少长度的上传头时立即发送 `NERR` 并关闭请求方向，在途的正文不会被当作操作码。正文越过声明边界时同样结束文件流。对端持续占用流时，最多等待 5 秒释放该会话。限额内的缓存或写入失败会先丢弃剩余正文，再报告错误并接受下一条命令。已经收齐正文但保存失败可以立即报告。

上传写入目标目录的独占临时文件，长度确认并保留已有文件的属主、属组、普通权限位（0777）和 SELinux 标签后原子替换。新内容不继承 setuid、setgid 或 sticky 位，新文件采用 0600。普通路径复制可响应协程取消，高权限路径通过 stdin 接收应用缓存内容，返回退出码、超时及输入/输出完整性。目录无写入权限、挂载点不可替换或属性不能保留时返回失败，旧文件不被截断。目录枚举继续以 Java 非 null 或 Shell 完整成功为准，成功的空列表保留请求路径。

每次 Runtime 启动先在 IO 上下文等待残留 `nezha_upload_*.tmp` 清理完成，再连接 gRPC、注册网络回调及接收任务。旧 Runtime 退出由 Controller 串行确认，因此该清理阶段没有活动上传；新上传开始后也不会再被后台残留扫描删除。清理逐项检查取消，只有实际删除成功才记录成功，枚举或删除失败记录错误。

传统终端由 `TerminalManager` 承担有界输入、IOStream 和虚拟指令，`TerminalShell` 承担进程及信号。每个终端建立独立进程会话，以 PID、进程组、会话 ID 和启动时间验证身份；随机完成标记确定命令结束，替代输出静默推断。Ctrl+C 发送 SIGINT，请求以完整复合语句块装载，避免中断后残余文本污染后续请求。保留描述符 4/8 分别承担控制输入和完成帧，普通 stdout/stderr 重定向不影响协议。命令按行执行并保留位置参数、目录和退出码，stdin 为 `/dev/null`；需要 PTY 或持续交互输入的程序不受支持。行输入支持 UTF-8、码点退格及 Tab 空格转换，输出换行转换保留跨块状态。

终端生命周期由 Runtime 的 `TerminalSessionOwner` 持有。中断和终止信号各有 5 秒总期限，包含 Android 辅助进程冷启动。终止时还需确认进程组已退出。关闭失败保留实例、进程组长、管道与配额，并可在后续准入或停机时重试。启动取消不丢失已创建资源。关闭准入后先取消协程并尝试资源清理，成功后才等待协程退出，防止阻塞读让清理重试不可达。原始流仅获取一次，退出证明和管道释放成功后才完成关闭。Root/Shizuku 当前不可用导致退出无法确认时，运行时维持停机待重试状态。

高权限终端在独立登记表中持有 `TerminalPrivilege`，捕获创建时的 su 路径或 Shizuku Binder，并一次性绑定后端 UID 与终端身份。关闭本地 Root 模式立即拒绝新命令及 SIGINT，并通知 owner 清理；其固定 SIGKILL 清理能力仅针对已绑定会话，不经过当前通用 Shell 执行授权，也不会重新开启全局权限或选择其他后端。撤权时不直接销毁组长，以保留后续清理核验条件。

`TerminalSignalRunner` 在启动信号助手前预留独立的回收名额，最多保留 2 个助手。执行与回收分别使用有界工作线程；超时只取消调用方等待，并异步销毁已取得的助手来解除管道读取阻塞。启动迟到的进程仍交给同一所有者。只有执行线程结束且进程回收得到确认，才释放名额；原生调用永久阻塞时保留有限名额并报告清理未确认，不在计时器线程执行原生 I/O。

固定 `LegacyProcessMain` 入口继承当前 UID，以系统调用完成会话隔离、精确原子改名和终端信号操作，终端启动模式随后替换为原生 Shell。清理核对启动时 UID 和内核身份，通过 `Os.kill` 检查组是否存在；权限错误或存活组的身份无法确认时返回失败，不将不可读当作退出。它不新增 Android 服务或 Dashboard 能力，也不依赖低版本 Toybox 的扩展选项。高权限上传提交时目标变成目录将失败，原文件或目录保持，不会把临时文件移入目录。

API 23 的普通本地终端在 bootstrap 前捕获原始 Java Process 退出证明，READY 后重新核对内核 UID、PID、进程组、会话与启动时间，再复用 `Api23ChildReaper` 移交回收权。KILL helper 等待进程组消失期间，父进程并发确认并回收原始子进程，避免 Android 6 `ProcessManager` 仅等待原进程组而留下僵尸组长。API 24+、su 与 Shizuku wrapper 保持各自退出路径；没有降低退出证明要求。

普通写入与固定入口的 `canonical` 操作共用目标解析器：先验证未经折叠的直接父目录，再读取原始末级 `lstat/readlink`；链接按原始目标进入下一轮验证，只有非链接才交给 Java canonical 处理私有路径别名，并在其后复查末级。这样既兼容 Android 6 私有路径，也防止旧 libcore 提前展开链接后隐藏无效目录。相对和绝对链接均按目标保存，检测循环并限制跟随次数；缺失或不可访问的中间目录不能被 `..` 折叠后误报成功。普通写入保留新建多级目录能力。脚本仅在规范化成功后附加并移除末尾标记，既保留路径尾随换行，也保留非零退出状态，继续执行原类型、属性、长度及原子替换检查。

无障碍截图保留 API 30 守卫及 10 秒请求等待期限。框架回调使用长期存在的直接 Executor，只交接或释放帧，不执行编码；超时与取消不会关闭该回调入口。保存使用进程级单槽、无排队执行器，HardwareBuffer、硬件 Bitmap、软件 Bitmap 分别由嵌套所有者释放，目录创建、转换、编码及写入失败也覆盖在内。重复交付同一已接管帧不会提前释放它，额外帧直接释放。

截图先在目标目录编码临时 PNG，取消在提交认领前发生时丢弃临时文件。提交状态仅在短内存锁内切换，实际重命名在锁外运行，因此存储提交阻塞不会拖住取消回调。已经认领的原生提交可在后台完成，资源与保存槽保留到工作真正结束；提交未确认时，超时结果和繁忙结果禁止立即进入 Root 兜底。文件提交与 Root `screencap` 全程使用同一个进程级提交租约，避免路径别名或超时后的后继写入与旧提交重叠。旧目标在编码或提交失败时保持完整。

## MCP 与能力更新

每次 `RequestTask` 注册都有独立 `McpSession`：最多 2 个 Exec，FsList/FsRead 合计最多 2 个；收到请求时立即准入，容量已满便回传同族 `busy`，不进入旧 8 个短任务 worker。请求以原 JSON 的实际 UTF-8 字节计费，单条上限 1 MiB、会话合计 4 MiB，准入 lease 保留到协调任务完成结果交接或丢弃。

结果的最终 protobuf 上限为 3 MiB，会话预算为 6 MiB。helper transport 在分配 RESULT payload 前预留预算；解析错误、内部错误、撤权和忙响应也先预留 1024 字节再编码。预算等待器按代次广播释放通知，关闭会话唤醒全部等待者。容量为 4 的 Owned 队列持有预算，出站通过单个 flow 直接公平选择旧结果或本会话结果；直到 gRPC 的真正 collector 完成发送或丢弃才归还预算。

准入登记、永久撤权标记和正常结果发布由同一把锁决定。后端 child 在登记后才启动，执行前再查最新授权；关闭 Shell 或 File 权限会取消对应的活动 MCP 后端，并等待其清理/交接，然后在会话仍有效时只回一次同族 `permission_denied`。重新开启权限不会复活旧任务。授权更新不等待网络或结果预算；已经发布的正常结果保留。helper lease 的关闭可能只完成异步清理票交接，不代表所有原生进程已退出。

应用级配置仓库在持久化成功后同步发布授权和撤权标记，再由任务作用域取消并等待 MCP 后端退出。更新与 ViewModel 生命周期分离，也无需向 Service 重新发送启动指令。传统请求在路由时检查最新能力，已排队短任务在执行时再次读取；已建立的传统长会话按原协议继续。异步 outgoing 和任务处理捕获所属 registration，禁止通过当前 MCP 指针将旧结果或回调路由到后继注册。

MCP Launcher 按 Runtime 的 `config.rootMode` 选择一次。普通模式不发现高权限后端；Root 失败不降级。Root 模式变更经配置保存及运行时重载生效，Controller 在旧运行时退出确认后才创建替代实例。MCP helper 沿用其权限与清理策略；传统终端使用上述绑定身份的专用清理入口。

任务流空闲期限为 360 秒，给最长 300 秒的 Exec 留出传输和收尾时间。同一份最后收包期限同时覆盖 handler 背压和下一次接收。只有内部 idle 到期才重建任务流，其他异常和外部取消正常传播。旧 producer 与全部流内任务取消并 join 后，才关闭旧 MCP 的预算和 Owned 队列、登记新会话；旧终端、NAT 和文件管理长会话仍属于外层 scope。

空闲替换不会取消状态上报、短 worker 或 legacy 结果通道；已从旧结果通道取出但尚未发送完成的 legacy 结果仍可能在替换时丢失，不增加隐式重放。真实流错误会传播到完整连接尝试，等待其所有子任务结束，再由 supervisor 关闭并重建 gRPC 通道。

## 停止完成的含义

显式启动携带进程内序号，停止同步拒绝此前已发送的指令和迟到的粘性恢复。尚未创建的 Service 不占用清理登记；已经创建的实例仍需在 `onDestroy` 后完成实际资源清理。配置重置期间继续拒绝新启动。

前台通知归属单个 `AgentService` 实例。状态更新统一排入主线程，在真正发布前再次检查该实例的通知准入；`onDestroy` 首次同步关闭准入，分别尝试 `stopForeground(REMOVE)` 和取消本包通知 1001，然后提交 Runtime 异步清理。API 23 使用等价的 `stopForeground(true)`。显式取消同时清掉系统已撤销前台关联后留下的普通通知；两个移除动作独立，任一失败不跳过另一个。旧实例排队或晚到的更新被丢弃，重复关闭和异步清理都不再取消共享 ID，避免删除后继实例通知；通知与日志异常不会阻断核心清理。

请求取消或调用单个 helper lease 的 `close()` 不等于原生资源已经退出。Runtime 的挂起 `stop()` 先关闭终端与 MCP helper 准入、取消根任务，确认终端和 `HelperLifecycleOwner` 的原生资源清理后，再等待根任务退出，然后尝试注销网络、关闭 keepalive 和 gRPC。核心清理失败时仍尝试辅助资源释放，但 `stop()` 会报告失败，不能宣称完全停止。

`RuntimeShutdownCoordinator` 记住已经完成的阶段；失败阶段保留所有权供下次重试。Controller 的 pending teardown 与跨 Service gate 在完整清理确认前阻止后继 Runtime，不能用 fire-and-forget 清理取代等待。

UI 模拟器由 `AppContainer` 中独立的 `SimulatorSessionStore` 管理。`requestStop(id)` 同步关准入并请求异步清理，`stopAndAwaitTermination(id)` 才等待会话 Job 和全部已登记原生连接；失败时保留相同对象与 STOPPING 槽。ViewModel 销毁只请求清理，槽的释放不依赖旧 UI scope 存活，也不使用 Service 的 gate。

仅上报真实节点 `Host.version` 的边界使用 `2.1.0+android.<实际 App 版本>`，用于 Dashboard v2.6.1 的 MCP 入口判断。APK 版本、界面版本和模拟节点不随之改变；这个标识只承诺上述 15–17，不能代表 Go Agent 的完整能力。

## 验证边界

机制用例覆盖准入与 UTF-8 计费、预算释放和关闭时多等待者唤醒、最终 collector 阻塞、排队与发送取消、旧会话晚完成、启动前/运行中撤权及同族拒绝语义。组件装配用例进一步观察真实 `TaskDispatcher`/`McpSession`/`StreamSessionManager` 的空闲替换和完整重连、legacy 与短 worker 存活、撤权不重连、配额回收、网络 Job 替换及首回执退避；不会以通用 idle helper 的测试代替装配边界。

JVM 用例在传统解析/执行边界注入合成请求；Android 仪器用例使用默认 `JSONObject` parser、真实准入和替代会话执行器，另验有效 terminal/NAT/file、UTF-8 长度/非法 NAT/重复与超限拒绝及取消释放。Service 的真实 TCP、网络回调、停止与同进程重建仍由 `DeviceRuntimeFixture` 覆盖。具体通过状态以对应提交的实际结果为准，本说明不将新增用例写成已执行结果。

普通模拟器不证明真实 Dashboard MCP 全流程、SukiSU/Shizuku 管理器授权链、厂商后台限制或原发行签名覆盖安装。当前自动化环境、R8 ABI 边界和剩余手工项目见 [设备回归说明](DEVICE_REGRESSIONS.md)；历史面板/手机记录只对当时版本和环境有效。
