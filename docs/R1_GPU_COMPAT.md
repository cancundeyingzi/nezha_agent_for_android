# R1 GPU 协议兼容

协议固定于 Go Agent `c2b65ab6fa8926f3c7ed4ef3a0065fe003410237`：保留 `State.gpu=17`（`repeated double`），新增 `State.gpus=18`（`repeated State_GPU`）。`State_GPU` 内的 `utilization=1` 为百分比，`memory_used=2` 和 `memory_total=3` 为 `uint64`，单位均为 MiB。

Runtime 在独立协程采样 GPU 使用率，每次状态上报读取一份最近的有效同模式样本。系统与模拟器使用 `addGpuSample` 将同一份样本按原顺序填入两个字段。

应用进程共用的后台 EGL 查询把型号 `GL_RENDERER` 和厂商 `GL_VENDOR` 一起缓存。型号用于主机信息，厂商用于优先探测对应的 GPU 使用率采集路径。首次主机上报可先省略型号，连接仍有效时再补报。失败后等待至少 30 秒重试，同一时刻最多一项查询。普通和高权限模式各自保留使用率采样策略。EGL 查询结束时释放临时资源和线程状态。[运行时说明](R1_RUNTIME.md)

手机没有可靠显存来源，因此两个显存字段保留 0，表示未知，不读取或换算 RAM 来代替。无样本、采样异常或样本含 NaN/Infinity 时，两个 GPU 列表都为空，其他 State 字段仍可上报；不逐项过滤而移动索引，也不填充虚假的 0% 使用率。真实采到的 0% 保留，取消异常继续向上传播。

JVM 回归覆盖同采样/顺序、真实 0%、未知显存、空样本、异常隔离、非有限样本及取消；固定字节 fixture 验证旧字段 17 的 packed/unpacked 编码和新字段 18/内层字段的往返。只识别旧字段的最小 wire reader 使用 protobuf 标准 unknown-field 路径跳过 18，仍读出旧 GPU 及基础字段。模拟器测试同时检查双字段一致及未知显存。

真实 Android 17 Root 设备上的 GPU 双字段结果见 [2026-10-31 实测记录](R1_PHONE_TEST_ANDROID17_2026-10-31.md)。新版本的硬件采集和面板展示可按 [手动验收](R1_MANUAL_TEST.md) 复验。

2026-10-31 的 R1 候选 `A0.11.0-r1 / 386` 在 API 36、16 KiB 页、4 GiB 隔离设备上完成冷应用 EGL 查询和 100 次 Runtime 重建及 MCP 取消。连接时 FD 为 94–95，停止后为 93。PSS 从首轮 94591 KiB 到第 100 轮 96253 KiB，停止后为 96173 KiB。各轮清理票均为 0，旧命令组均退出。完整条件见 [R1 本地验收记录](R1_VALIDATION.md)。
