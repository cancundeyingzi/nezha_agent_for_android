# Android Agent 远程配置查询

在设备的「高级特性」中开启「允许面板查询配置」后，已验证 TLS 的面板任务流可发送 Task 12。初装、从旧版本升级及重置配置后，该授权默认关闭。查询使用当前运行配置和实时授权，保存在界面但尚未生效的连接草稿不参与响应。

## 返回字段

成功使用普通 TaskResult，`successful=true`，`data` 为 JSON 字符串。发送时整条 Protobuf 结果上限为 16 KiB。

| 字段 | 值 |
| --- | --- |
| `server` | 当前面板主机和端口，如 `panel.example:443` 或 `[2001:db8::7]:443` |
| `uuid` | 当前连接使用的 Agent UUID |
| `tls` | 当前连接的 TLS 设置，允许查询时为 `true` |
| `insecure_tls` | `false`，Android gRPC 使用平台信任库与默认主机名校验 |
| `disable_command_execute` | 本地远程执行命令授权关闭时为 `true` |
| `disable_nat` | 本地 NAT 授权关闭时为 `true` |

字段由专用编码器逐项写入。密钥、其掩码或摘要、Root/Shizuku 信息和本地工作目录均不进入结果。撤销授权、当前配置失效、TLS 未验证、地址无效或输出过大时，Agent 返回 `successful=false` 及固定错误文案。

## Dashboard v2.6.1

面板的 `GET /api/v1/server/config/{id}` 发送 Task 12，然后等待服务端配置缓存。gRPC 接收端在任务成功时放入原始字符串，失败时放入错误。GET 路径直接返回缓存结果，未要求字符串中包含 `client_secret`。[查询控制器](https://github.com/nezhahq/nezha/blob/v2.6.1/cmd/dashboard/controller/server.go#L209-L263) · [TaskResult 接收逻辑](https://github.com/nezhahq/nezha/blob/v2.6.1/service/rpc/nezha.go#L180-L187)

面板的保存入口 `POST /api/v1/server/config` 独立发送 Task 13。Android Agent 拒绝 Task 13 和迁移任务 14。上述兼容结论来自 v2.6.1 服务端源码。实际部署的前端表单、已登录面板的只读展示，以及不同版本的行为仍需联调确认。[保存控制器](https://github.com/nezhahq/nezha/blob/v2.6.1/cmd/dashboard/controller/server.go#L264-L336)
