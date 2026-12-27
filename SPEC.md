# Koris Kotlin/Native SDK

独立的 macOS ARM64 和 Linux x64、ARM64 客户端。对外提供协程作用域、KV、CAS、配置发布、服务地址、会话和 Watch，传输层复用 msgtrans、io、tls 与 openssl。禁止依赖 Neton Framework 或在公开 API 中暴露其类型。数据前缀固定为 `/koris/v1/data/{namespace}`。Koris 租约标记由服务端维护。应用自行将地址和配置映射到业务所需类型。只允许回环明文连接。远程使用 withKorisTls。超时写入不自动重放。

## 运行契约

- KV 使用 UTF-8。缺键返回 null，空字符串是有效值。compareAndSet 的 expected 为 null 表示仅在键不存在时创建。发布配置同时检查旧指针和新版本唯一性。
- watch 和 changes 提供初次及合并刷新信号。收到通知后重新读取权威值。审计与逐条可靠投递须使用独立的持久化记录。
- 普通会话在原进程认领，可迁移会话在同一集群剩余 TTL 内显式认领。并发认领只能有一个成功，成功后替换凭据。断线不能视为已撤销。
- 地址以数字 IP 字符串返回。由调用方选择端口、转换地址和验证配置。读取错误向上传播，不能将错误视作空路由。

## K-07 内存实验

在 Linux x64 的 GitHub Actions 运行 `K-07 Linux Release memory`。用固定提交构建 Rust Release 服务端，额外链接 `tools/k07-heap.c`，仅设置 K07_OBSERVE 时启动诊断线程。Kotlin/Native 驱动使用 Debug 测试二进制，采集对象仅限服务端。原始样本为 `k07-linux-release` 工件中的 JSONL，内存单位 KiB，时间为启动后的单调秒数。

- `KORIS_PROFILE=put` 保持连接重复覆盖同一键。`session` 每百次写入重连认领并验证旧凭据拒绝。`watch` 额外每十次写入订阅、逐次确认刷新，再取消。固定 `KORIS_ROUNDS` 时覆盖按秒计时的停止条件。
- `K07_CACHE_PAIR=1` 对仅写、Watch、Watch 加压缩分别用 256 MiB 和 8 MiB 页缓存。取消该变量可运行空闲、仅写、仅写加压缩、会话加压缩、Watch、Watch 加压缩。压缩每 15 秒执行，保留最近 1000 个 revision。
- 六个输出点依次是就绪、第一段结束、静置 90 秒、第二段结束、静置 90 秒和请求 trim 后 15 秒。allocated 为 uordblks 与 hblkhd 之和。不要用 RSS 减 allocated 估算泄漏。
- 退出检测单独运行 `tools/k07-leaks.sh`，不启用堆采样。Valgrind 的额外耗时与内存不计入长稳曲线。

手动触发时，history 每组每段 100 轮，cache 每组每段 60 轮，memcheck 只跑退出检查。变更诊断脚本的 main 推送默认只跑退出检查。三种模式均保留 Memcheck 日志，退出检测在两个 worker 下分别跑仅写一轮、Watch 一轮、三轮和十轮。每个案例以独立服务端进程启动，比较 possible 记录的栈和数量，禁用未初始化值检查，结果不能替代完整的内存安全审计。

[修复后 Linux Memcheck](https://github.com/privchat/koris-kotlin/actions/runs/51777889152) 检查了仅写 200 次和 Watch 200、600、2,000 次的独立进程。确定、间接、可能丢失的分配均为 0。该结果验证监控线程退出路径。长稳曲线来自修复前的 ec2fe54，生产容量仍需按部署负载验收。

## K-07 Linux Release

固定 Koris 2845f076fabc207c1ed10ad37f0023540e1651d7。Kotlin/Native SDK 保持独立，以 msgtrans v1 请求、响应、Watch 和探测互操作。历史窗口与缓存矩阵并行，缓存组增加 40 MiB 联合预算，核验值缓存 8 MiB。两轮负载各静置 90 秒，检查 Watch 清零、FD 不超过启动值 + 2、周期压缩追平至保留窗口加 1 以内。诊断 trim 在验收采样后执行。

[Linux Release 51804468542](https://github.com/privchat/koris-kotlin/actions/runs/51804468542)（Koris 2845f07，SDK 881d710）共 147.2 万次写入，分两轮、各静置 90 秒。历史组每个负载 16 万次，Watch 第二次静置 RSS 不压缩 243.8 MiB，保留 1000 revision 为 54.4 MiB。缓存组每个负载 9.6 万次，压缩后默认 59.6 MiB，40 MiB 联合预算下 50.7 MiB。两次静置 FD 均为 19，活跃 Watch 均为 0。四组 Memcheck 丢失和错误均为 0。仍需按生产速率、键基数与离线窗口验证长期平台值。

## K-07A～D 八轮验收

Koris 38e8883（对照 fcc4c0d），单节点 Linux Release，每组独立目录。8 个客户端每轮各执行 25（历史）或 15（缓存）批，每批 100 次写入，轮间静置 60 秒。同一进程跨轮保留数据，末轮回收检查后再执行 trim。每轮检查 revision 增量、压缩滞后、FD 与 Watch，记录重同步、滞后取消、WAL 段数。缓存实验单独变动页缓存或 WAL，避免把总预算误认作 RSS。
过期的订阅游标只使用一次。取消后重新读快照并订阅 revision + 1，验证后续发布到达；提示允许合并。重复提前结束收集不得耗尽单连接订阅上限。Watch 组另外验证断线超过宽限期、旧凭据失效及无剩余租约。仅在独占测试节点断言全局租约为空。

[对照 fcc4c0d](https://github.com/privchat/koris-kotlin/actions/runs/51815086038) 和 [修复 38e8883](https://github.com/privchat/koris-kotlin/actions/runs/51816320429) 各跑 8 轮 Linux Release，每版历史组 80 万次、缓存组 86.4 万次写入。两版 240 次静置检查均为 0 活跃 Watch，FD 19～20。短程 Memcheck 各四组未报丢失。修复版 16 万次 Watch 写入后，关闭周期压缩与保留 1000 revision 的静置 RSS 分别为 281.0 和 51.4 MiB。该差异来自同版不同策略。容量用例证明单热键压缩后只保留 16 个槽位。压缩组跨轮堆增长仍待归因，不能据此保证生产内存上限。

## K-07B Linux Release 分配归因

- 常规矩阵仍使用 glibc mallinfo2 与末轮 trim。每次读取同一进程的已应用索引、快照索引、OpenRaft 逻辑清理水位、WAL 已同步清理标记、持久化检查点、当前和压缩 revision。记录最后成功值；无同步清理证据的活动组失败。
- 独立工作流 k07-stacks 仅在临时服务端检出中加入 System 分配器探针。所有 Rust 请求字节按大小统计，至少 1024 字节逐块记录存活分配栈，更小的按地址哈希约采 1/32 栈并单独累计全量小块字节。分配器自身使用 C 静态表。表溢出、移除不匹配、栈快照缺失均使验收失败。采样不含第三方 C 库直接分配、线程栈和 Rust 以外的映射。
- 负载中约每 4 秒、静置时约每 15 秒采样。按分配路径中首个已识别模块汇总大块存活字节，保留前 40 个栈和观测到的水位变化。数值是存活字节而非累计分配流量。小块样本不按倍数外推。采样表、回溯与输出有开销，不能用诊断 RSS 作为容量基线。
- 对照为 5000 个提案触发快照、保留 1000 个 revision。分别改变快照频率至 2000 或 20000 个提案、保留窗口至 10000、页缓存至 8 MiB，另有仅写组。索引进度以实际完成为准；采样间隔内多次推进可能合并。相邻采样不证明单个事件造成内存变化。

[736fc10](https://github.com/privchat/Koris/commit/736fc10) 修复单节点 LeaderFlush 已完成时间戳随提交次数增长的问题。单节点不发送 Replicate，追加日志时也必须按完成序号回收，保留未刷盘项，队列上限 16。[常规 Release](https://github.com/privchat/koris-kotlin/actions/runs/51841097562) 与 [分配栈诊断](https://github.com/privchat/koris-kotlin/actions/runs/51841097423) 均通过。六组末轮 OpenRaft 大块存活分配均从 6814 降至 670 KiB。保留 1000 revision 的 Watch 组末轮 glibc 在用堆从 13217 降至 7314 KiB，RSS 从 47760 变为 50620 KiB。已验证队列有界，未承诺进程 RSS 上限。

## KP-01～10 二进制迁移

[跨仓契约](https://github.com/privchat/koris-protocol/blob/main/SPEC.md) 取代客户端 JSON 线协议。原 v1 实测记录仅作对照。

Hello 在每次新连接上执行，重连后的集群 ID 必须一致。请求使用 msgtrans 的超时和关联，断线不重放写请求。Watch 先注册有界通道，核对响应 ID，按连接对象和订阅 ID 隔离推送。单连接至多 16 个订阅。

readSnapshot(pageSize) 在当前命名空间的 KV 区间固定第一次读取的 R。后页仅接受相同集群、按键前进且修改版本不超过 R 的记录。单帧超长时页宽减半，发生压缩则丢弃中间结果，最多尝试三次。总计最多 65536 项及 4 MiB 键值内容。缺失和空串不同。

configSnapshot(service) 在活动指针的版本读取不可变发布文档。configUpdates 先校验本地缓存，再订阅指针并重读，网络错误采用有界退避，鉴权拒绝结束收集。调用方收到拒绝后应停止使用旧视图。缓存仅允许显式列出的非敏感文件，私有目录由应用管理。写入按作用域串行并校验摘要，拒绝迟到或同版冲突。resetHistory 只接受另一历史标识和在线基线，调用方必须在回调中完成授权、独立核验与审计，失败时抛出异常。成功后使用返回的新缓存实例。

### 双端写入与证书轮换验收

在独立回环实例运行 `python3 tools/sdk-contract.py <koris> <Rust interop> <Native test.kexe>`。使用同一组键与命名空间边界值读写，丢失 Put 应答后必须报告失败，重连读取该键仅有一个版本。测试使用同批源码构建的三份产物。

CA 轮换按旧根、新旧双根、新根三个阶段执行。每个阶段都强制重连，检查主机名、认证、配置快照、Watch 恢复与租约。双根期切换服务端证书，撤旧后确认旧证书和错误主机名被拒绝。不得回退明文。Rust 的 SPKI 轮换独立验收，不能替代 Kotlin CA 验收。完整标准见 Koris SPEC 的 P0-2。

设置 `KORIS_ROTATION=1` 和 `KORIS_RUST_INTEROP`（支持 KORIS_PIN_OK 的 Rust interop 绝对路径），运行 `python3 -Bu tools/koris-interop.py <koris> <test.kexe>`。默认回环，另用 `KORIS_TLS_HOST` 指定本机非回环 IP。按 Koris SPEC P0-2 的九个阶段检查，缺少 Rust pin 验收标记直接失败。Kotlin 使用 PEM 双根，并独立检查叠加 SPKI 后的配置读取与错误 pin 拒绝。撤旧后回滚先恢复双根，再切回旧证书。重新认证后读取 v4 内容、重建订阅、验证变更和租约清理。每阶段均检查相反单根拒绝，禁止把旧连接存活当成换证成功。

### 三节点客户端 TLS 滚动换证

在 koris-kotlin 运行 `python3 -Bu tools/koris-interop.py <koris> <test.kexe> --rolling`。使用三个独立进程和持久化目录，测试客户端连接。Raft 节点间链路不在此测试范围内。先用同一 CSR、同一 CA 签发错误 IP SAN，要求握手返回 X509 验证码 64，再换回正确证书建立正向基线。

先分发双根双 pin，依次停止两台跟随节点和一台领导节点。每次发出 SIGTERM 后持续新建 TLS 连接，向当前领导节点写入唯一值并读回。失败后重新查询存活节点的领导共识，下一探针使用新值，禁止重放未确认写入。存活节点完成读写后以新证书重启目标节点，验证新信任、拒绝旧 pin、三节点领导一致和再次读写。最后所有节点仅使用新根和新 pin 验证。

macOS ARM64 回环 Debug 三轮。恢复时间从发出 SIGTERM 到存活节点首次成功写入并读回，包含进程启动、握手和查找领导的耗时。每次探针结束后等待 100 ms，失败时还需重新发现领导。探针统计不代表生产流量失败率。

| 停止角色 | 恢复时间 | 全组复验完成 | 失败探针/总数 |
| --- | --- | --- | --- |
| 跟随节点 | 0.207～0.535 s | 1.956～2.458 s | 0/30 |
| 领导节点 | 4.175～5.522 s | 6.574～7.599 s | 3/22 |

领导节点每轮均出现一次失败。单机重启测试不承诺零中断，不用于推算业务 P99 或独占 NVMe 性能。

### Kotlin SPKI 约束

原有 CA 入口保持不变。传入 `SpkiPins` 后每次连接必须通过 CA 链验证、目标 SAN 匹配及叶证书 SubjectPublicKeyInfo DER 的 SHA-256 匹配。使用 OpenSSL 获取公钥结构，接受至少一个规范 Base64 编码的 32 字节摘要。集合内任一命中即可。校验失败关闭流，不发送 Koris 认证信息，不回退到仅 CA 或明文。撤旧须重建连接。
