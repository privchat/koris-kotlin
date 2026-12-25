# Koris Kotlin/Native

- [x] 独立构建与框架传递依赖检查，macOS ARM64 实连及 Linux x64、ARM64 编译。
- [x] KV、CAS、Watch、TLS、会话恢复与三节点故障切换，Neton Application 支付专项。
- [x] 固定 SDK 远端提交并验证 Linux CI 与应用联调。
- [x] K-07 Linux x64 Release 两轮对照合计 137.6 万次写入。[历史窗口](https://github.com/privchat/koris-kotlin/actions/runs/51772249368)及[页缓存](https://github.com/privchat/koris-kotlin/actions/runs/51772466306)验证通过。仅写可复现 RSS 增长，历史保留、页缓存及分配器空闲页均有贡献。两轮静置后 FD 19、活跃 Watch 0。
- [x] K-07 启动监控资源回收。复现 EarlyServer 释放后重新绑定端口失败，[3f7a00c](https://github.com/privchat/Koris/commit/3f7a00c12ea1004c863d53018b9af87d6e2ee359) 增加安装路由前后端口复用回归。
- [x] K-07 Linux Memcheck 对比。仅写与 Watch 四种负载的 possibly lost 从 [2,180 B / 8 块](https://github.com/privchat/koris-kotlin/actions/runs/51776531007) 降为 [0](https://github.com/privchat/koris-kotlin/actions/runs/51777889152)，确定与间接丢失均为 0。
- [x] K-07 [Linux Release 51804468542](https://github.com/privchat/koris-kotlin/actions/runs/51804468542)（Koris 2845f07，SDK 881d710）共 147.2 万次写入，分两轮、各静置 90 秒。历史组每个负载 16 万次，Watch 第二次静置 RSS 不压缩 243.8 MiB，保留 1000 revision 为 54.4 MiB。缓存组每个负载 9.6 万次，压缩后默认 59.6 MiB，40 MiB 联合预算下 50.7 MiB。两次静置 FD 均为 19，活跃 Watch 均为 0。四组 Memcheck 丢失和错误均为 0。仍需按生产速率、键基数与离线窗口验证长期平台值。
- [x] K-07C 过期游标触发快照重订阅并读到下一次配置，连续 40 次提前结束订阅。[Linux Native 契约](https://github.com/privchat/koris-kotlin/actions/runs/51816320418)
- [x] K-07A 八轮矩阵完成。[对照 fcc4c0d](https://github.com/privchat/koris-kotlin/actions/runs/51815086038) 和 [修复 38e8883](https://github.com/privchat/koris-kotlin/actions/runs/51816320429) 共 332.8 万次写入，长期平台值待验。
- [x] K-07B 热键历史容量回归，65,536 个版本压至 16 后数组容量为 16。页缓存、WAL 单变量对照已完成。
- [x] K-07B 单节点刷盘时间戳无界增长已修复（736fc10）。六组各消除 6 MiB；[常规 Release](https://github.com/privchat/koris-kotlin/actions/runs/51841097562) 与 [分配栈诊断](https://github.com/privchat/koris-kotlin/actions/runs/51841097423)均通过。
- [x] K-07D 静置 Watch 清零，FD 19～20，独占实例无残留租约，旧会话过期，四类 Memcheck 通过。
- [ ] K-07 生产容量边界仍待验。按部署的峰值 revision 速率和最长回放要求设置保留窗口，长周期复核压缩后堆、FD、Watch 与重同步次数。

- [x] K-07 历史与缓存并行回归，新增联合预算、两次空闲回收断言。

## 跨 SDK 验收

- [ ] 对齐 Rust 端 1 MiB JSON 载荷边界和结构化错误。Kotlin 现有发送端 require 不能覆盖响应与推送解码。
- [ ] 以 /koris/v1/data/staging/kv/active-policy 为共享向量，实测 Kotlin 写 Rust 读及反向读写，覆盖缺失与空值。保留现有原始 KV 和命名空间分工。
- [ ] 在底层 transport 具备能力后验证 CA 和 SPKI 轮换；未对齐前按各自已支持的远程信任策略部署。
