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
- [x] P0-1 峰值与窗口联算、全局 Watch 准入及超额恢复，Linux ARM64 Release 9 组各 8 轮通过。
- [ ] K-07 实际部署容量仍待验。按部署的峰值 revision 速率和最长回放要求设置保留窗口，长周期复核压缩后堆、FD、Watch 与重同步次数。

- [x] K-07 历史与缓存并行回归，新增联合预算、两次空闲回收断言。

## 跨 SDK 验收

- [x] 对齐 Rust 端 1 MiB 二进制载荷边界和结构化错误。Kotlin 已在响应与推送解码前检查长度。
- [x] 以 /koris/v1/data/test/kv/from-rust 和 from-kotlin 为共享向量，实测 Kotlin 写 Rust 读及反向读写，覆盖缺失与空值。保留现有原始 KV 和命名空间分工。
- [x] macOS ARM64 实机单节点重启换证。回环与非回环各 9 阶段全部通过。Kotlin CA、Rust CA 和 Rust 多 SPKI pin 验证双信任、撤旧、撤旧前后回滚和最终收敛，复查 Watch、租约和配置。三节点故障切换另测通过。
- [x] Kotlin CA + SAN + 多 SPKI，错误 IP SAN（同一公钥）与错误 pin 独立拒绝。回环三节点逐台换证三轮，恢复时间和探针失败计数见 SPEC。
- [ ] 多主机环境持续并发业务流量及在途请求中断分布。复验慢节点、网络分区和移交超时下的恢复时间。

## KP-01～10 二进制迁移

[跨仓契约](https://github.com/privchat/koris-protocol/blob/main/TODO.md) 取代客户端 JSON 线协议。原 v1 实测记录仅作对照。

- [x] 校对 50 个操作码、120 个字段和双向测试向量。真实 TLS 下 Rust 读取 Kotlin 发布的 v4 配置指针。
- [x] 单键 Watch 断线恢复、慢订阅重同步、分页读取、缓存写入和显式换历史。跨节点移交和三节点切主通过本地验收。
- [x] Linux ARM64 原生服务端和双客户端互通，Linux x64 Kotlin 程序在 QEMU 上通过互通。K-07 历史 6 组、缓存 9 组、分配栈 6 组和退出检查 4 组通过。
- [x] CI 固定 Koris 240af1d6、koris-client 74bab279 和协议 9c4ce3be，同时验证 Rust 与 Kotlin 客户端。
- [x] 4 客户端 Watch 压测 15 分钟完成 31700 批。会话超时后租约归零，静置 60 秒后服务端 19 FD。详见 Koris docs/benchmarks/kp09.md。

- [x] P0-2 sdk-contract.py 使用同批源码验证双端路径、空值与缺失、丢应答不重放、跨连接 Watch 名额复用。
- [x] 协调发布后更新 CI 固定提交并接入 sdk-contract.py。

- [x] 计划停机。可选 SIGTERM 请求排空、Leader 主动移交、接任 ID 与持久化退出核验。三个模式各完成三轮三节点换证，见 SPEC。
- [ ] 将计划摘除与真实部署侧流量管理联调，验证长连接在途请求及多主机故障恢复。独占 Linux 物理机 NVMe 继续待验。

- [x] 复用 Status 和 msgtrans OneWay，覆盖计划通知、Kotlin 路由摘除、连接代次隔离、重复成员与跨集群拒绝。
- [x] 四协程连续读写、突然断连、确认结果逐键复查、暂停两名投票节点时的有界降级与恢复后读写。见 SPEC 实测记录。
- [ ] 复验跨主机部署、通知链路拥塞及 Watch 与租约独立恢复。SDK 不自动迁移已有会话或重放业务写入。

- [x] P0-1 三个工作流统一 Koris 496d6dd1e33e4de80753e123761a4c22e63311ef，contract 对齐 Rust d0e7010 和协议 50989f5。删除 protobuf-compiler 安装步骤，保留 Valgrind。
- [ ] 固定引用已更新，在 Linux x64 复跑跨 SDK 合约。
- [x] K-07 逐组即时输出失败与轮次，保留异常起始信息。Linux ARM64 Release 最终历史 6 组与缓存 9 组各 8 轮通过。
- [ ] 前两次历史矩阵在宿主高负载时中断，跨实例超时和流关闭原因待复现。详见 Koris SPEC 的 P0 最终复验。

- [x] K-07 同步采集跨进程单调时钟、Linux 压力和 WAL、checkpoint 时延，保留故障阶段。单独验证会话补探测及拥塞后新业务恢复。
- [x] RP-13 修复版回归通过（Koris 590 通过、2 默认忽略，OpenRaft 192，协议 4，Rust SDK 7，跨 SDK 互通与故障恢复）。Linux Release 两组 15 场景完成 166.4 万次业务写入，详见 SPEC.md。

- [x] RP-14 双 SDK 精确区分提交前拒绝、一般容量错误和未知结果，丢应答不重放。
- [x] RP-15 单 Watch 名额压力下跨租约周期恢复订阅并回读。
- [x] K-07C 采集提案指标，容量估算器位于 Koris tools/capacity.py。
- [x] Maven 本地 staging，根元数据、三端 KLIB、POM、源码和说明文档。隔离共享元数据与 OpenSSL C 绑定。
- [ ] 正式发布后从 Maven Central 独立消费验证。
- [x] 独立 Gradle 项目仅通过本地 staging 坐标引用 KorisClient 与 SpkiPins，共享元数据和三目标编译通过，未执行发布版链接。
- [x] REL-05 本地 0.1.0 四组产物 22 份签名独立验签，三目标独立消费编译通过。Ubuntu 和 OpenPGP 公钥分别验签通过。正式上传与远端解析待验。
- [x] SDK 默认版本对齐 Koris 0.1.0，稳定坐标签名检查覆盖默认构建。
- [x] 默认版本 0.1.0 本地 staging、22 份签名验签和独立消费编译通过。c02e892 的三组 Actions 通过，对应版本重置前的 REL 基线。
- [x] P0-05 本地离线消费脚本、四组坐标和摘要检查，22 份签名独立验真，三端消费编译及 ZIP 生成。
- [ ] com.netonstream 可访问，签名公钥可发现。经授权发布后再验公开仓库独立消费。
