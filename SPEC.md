# Koris Kotlin/Native SDK

独立的 macOS ARM64 和 Linux x64、ARM64 客户端。对外提供协程作用域、KV、CAS、配置发布、服务地址、会话和 Watch，传输层复用 msgtrans、io、tls 与 openssl。禁止依赖 Neton Framework 或在公开 API 中暴露其类型。数据前缀固定为 `/koris/v1/data/{namespace}`。Koris 租约标记由服务端维护。应用自行将地址和配置映射到业务所需类型。只允许回环明文连接。远程使用 withKorisTls。超时写入不自动重放。

## 运行契约

- KV 使用 UTF-8。缺键返回 null，空字符串是有效值。compareAndSet 的 expected 为 null 表示仅在键不存在时创建。发布配置同时检查旧指针和新版本唯一性。
- watch 和 changes 提供初次及合并刷新信号。收到通知后重新读取权威值。审计与逐条可靠投递须使用独立的持久化记录。
- 普通会话在原进程认领，可迁移会话在同一集群剩余 TTL 内显式认领。并发认领只能有一个成功，成功后替换凭据。断线不能视为已撤销。
- 地址以数字 IP 字符串返回。由调用方选择端口、转换地址和验证配置。读取错误向上传播，不能将错误视作空路由。
