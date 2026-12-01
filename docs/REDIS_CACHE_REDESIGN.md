# 商品详情 Redis 缓存重构与验证（2026-11-23）

## 范围与结论

本轮只调整公开商品详情的 cache-aside 读写路径；商品编辑、图片、昵称和订单状态的原有 API 保持不变。交易资格仍由 `OrderService` 的 MySQL 事务、商品行锁、状态条件更新、请求键幂等和数据库约束决定。缓存只影响公开展示。

在本机隔离数据集的三轮热读中，新方案的平均 p95 为 10 VU 2.56 ms、50 VU 4.88 ms，原方案分别为 4.72 ms、9.57 ms。优化版热读的 MySQL `Com_select` 平均为每轮 1.7、21.7 次，而原方案为 35,909、87,309 次。**保留热点商品详情缓存有证据；冷读不是收益场景。** 这些是合成负载结果，不代表真实用户规模；吞吐量受主机波动影响较大，不单独作为性能承诺。

## 原实现的收益与问题

`ProductService.findById()` 的无缓存公开详情需要两次 SQL：`ProductMapper.findOnSaleById()` 关联卖家/分类，随后 `ProductImageMapper.listByProductId()` 读取图片。旧版 `ProductDetailCache` 在热命中时仍调用 `ProductMapper.findOnSaleStamp()` 一次，检查在售状态、版本和卖家昵称。因此旧版只省掉详情 JOIN 与图片查询，未消除数据库请求；冷填充还可能执行商品、图片和两次 stamp 共四次 SQL。旧源码保存在 `perf/baselines/ProductDetailCacheV1.java.txt`，SHA-256 为 `7F45300EC8E197741F88D2E48AA8B1F46A4DFB49AC13CE2D7908BB37EE3EBACE`。本地旧版可执行 JAR 在忽略目录 `target/cache-v1.jar`，SHA-256 为 `46E7A03AD50B53AD1B2C0725E98B915CAFC961FA9EDE50D216145C189DFEF3CC`；重新构建可在独立副本中用快照替换同名类，切勿覆盖当前工作区。

每次查 stamp 的好处是立即拒绝已下架/预订商品的旧缓存，且昵称和版本变化可在下次命中发现。但它并不能原子化“查 stamp → 写 Redis”：若数据库提交和 Redis 删除发生在两者之间，旧值仍有机会回填。以 DB 校验换取这种强可见性还让热读继续依赖 MySQL。

## 新读写路径与一致性边界

1. 默认命中只解析 Redis `campus:product:detail:v2:{id}`，检查缓存对象的 ID 和 `ON_SALE`；**不执行 SQL**。`CAMPUS_PRODUCT_DETAIL_CACHE_VALIDATE_ON_HIT=true` 可临时恢复每次命中查 stamp 的旧行为以做对照，但不应把它当成新方案的性能数字。
2. 未命中后用 5 秒 Redis `SET NX` 锁控制热点重建。未获锁的读取做有界退避，仍无结果时直接回源 MySQL 且不回填。锁持有者异常退出时 TTL 自动释放，解锁 Lua 核对 token，避免误删后继锁。成功回填的公开详情随机 TTL 30–60 秒；不存在/不可公开商品用短空值 10–20 秒。TTL 可用 `CAMPUS_PRODUCT_DETAIL_CACHE_TTL_MIN/MAX` 与 `...EMPTY_TTL_MIN/MAX` 调整。
3. Redis 读取、写入或脚本失败时直接由 MySQL 加载，并进入本实例 5 秒冷却期。高并发故障时仍可能有请求在 Redis 超时前等待；故障注入结果见下文。
4. 正处于数据库事务中的详情读取总是旁路 Redis。MySQL REPEATABLE READ 事务可能持有旧快照，或者看到本事务未提交修改；这类结果绝不能发布到全局缓存。
5. 所有正常业务写入在事务提交后执行 Lua `INCR generation + DEL detail`。若读线程 A 已拿到旧值，写线程 B 提交并增加代数，A 的 Lua `compare generation + SET EX` 会失败；A 再加载一次，无限竞争则直接返回数据库结果、不回填。比较与写入在 Redis 内原子执行。代数键不设置 TTL，避免长时间读请求遇到代数过期的 ABA 问题；代价是每个曾变更商品留一个小键，需要监控 Redis 键数量。

普通失效场景仍存在“数据库提交 → Redis 删除”短窗口。若 Redis 故障导致删除失败，旧详情可能保持到 TTL 到期；此方案**不提供强一致公开展示**，也不能单靠 generation 解决 Redis 故障。业务若要求下架后立即不可公开展示，应对该接口恢复 MySQL 校验或绕过缓存。当前项目允许公开详情短暂陈旧；下单等写操作从不读取 Redis 来决定合法性。

### 写入路径审计

| 变化 | 路径 | 失效动作 |
| --- | --- | --- |
| 新建、编辑、下架、重新上架 | `ProductService` → `ProductMapper` | 各事务的 `evictAfterCommit()` |
| 预订、取消、拒绝、超时、协商取消、售出 | `OrderService` → `ProductMapper.reserveForOrder/releaseAfterCancellation/markSold` | 创建、完成和共用 `releaseProduct()` 均在提交后失效 |
| 图片新增、删除 | `ProductImageService` → `ProductImageMapper`，同时增加商品版本 | `evictAfterCommit()` |
| 卖家昵称 | `AuthService.updateNickname()` → `UserMapper` | 新增事务后按卖家商品 ID 分页批量失效 |

卖家昵称仍嵌入详情响应。独立昵称缓存会让每次商品详情命中再访问一个键，且增加双缓存协调；当前用按卖家分页失效更直接。卖家商品数极大时回调会产生较多查询与 Redis 命令，应再考虑异步失效或改响应组装。直接绕开业务 Service 修改数据库的脚本不会触发失效，应限于迁移/维护流程并单独处理。

## 可复现实测方法

- 主机：Intel Core i7-13650HX，14 核/20 线程，内存约 23.7 GiB；Docker Engine 报告 20 CPU、约 11.5 GiB 可用内存。Windows + Docker Desktop/Linux 容器，Java 17，MySQL 8.4，Redis 7.4，k6 1.8.3。MySQL 和 Redis 为隔离性能容器；没有访问业务数据库。
- 数据：`perf/seed-search-10000.sql` 在隔离库产生 10,000 条合成在售商品；`perf/seed-detail-cache-300.sql` 选择 ID 1001–1300，分属 3 个合成卖家，每件 2 张图片记录，并在忽略目录 `target/perf-uploads` 中提供对应微型 PNG。每次请求返回标题、价格、卖家与图片信息。
- A：旧版 JAR，`CAMPUS_PRODUCT_DETAIL_CACHE_ENABLED=false`；B：同一旧版 JAR，缓存开启且命中查 stamp；C：本轮优化版 JAR，缓存开启、`validate-on-hit=false`。三组使用同一数据和主机，依次运行；同一机器存在 JIT、GC 和系统负载的顺序效应，不能视为严格隔离的性能实验。
- 每组 10/50 VU，各 3 轮。每轮先清空**隔离 Redis**，冷读对 300 个不同 ID 各一次；随后在计时区间外逐个请求全部 300 个 ID 并核验缓存键数，再运行 20 秒随机 ID 热读。请求超时 10 秒。原始 k6 JSON/文本、每轮 MySQL `Com_select` 差值、Redis keyspace 计数和应用 CPU/工作集记录于 `perf/results/2026-11-23-validated/`。`perf/run-detail-cache-comparison.ps1` 和 `perf/summarize-detail-cache-comparison.ps1` 可重跑；指定新的 `-ResultTag`，避免覆盖原始结果。
- `Com_select` 是隔离 MySQL 的全局计数差，含极少量计数查询/后台查询；Redis keyspace 命中率也含锁和 generation 键，**不等于**商品详情业务命中率。p50/p95/p99 是 HTTP 请求延迟，不是 SQL 时间。应用 CPU 秒和工作集见 `comparison-runs.csv`；由于 JVM 预热与 GC、运行顺序影响，不据此声称内存优化。

### 三轮均值（同一组合的三次 k6 summary 算术平均）

| 方案 | 状态 | VU | p50/p95/p99 ms | RPS | HTTP 错误率 | MySQL `Com_select` /轮 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| A 关闭缓存 | 冷 | 10 | 7.47 / 12.43 / 137.30 | 1301.1 | 0.00% | 601.3 |
| B 原版缓存 | 冷 | 10 | 14.87 / 22.12 / 406.41 | 608.5 | 0.00% | 1201.0 |
| C 优化缓存 | 冷 | 10 | 14.82 / 21.82 / 416.82 | 544.7 | 0.00% | 601.0 |
| A 关闭缓存 | 冷 | 50 | 13.26 / 33.41 / 42.98 | 1497.3 | 1.33% | 593.0 |
| B 原版缓存 | 冷 | 50 | 30.12 / 55.18 / 72.44 | 902.1 | 0.89% | 1190.7 |
| C 优化缓存 | 冷 | 50 | 27.63 / 38.91 / 44.59 | 1609.5 | 0.00% | 601.0 |
| A 关闭缓存 | 热 | 10 | 3.49 / 5.21 / 6.44 | 1734.7 | 0.02% | 81,760.7 |
| B 原版缓存 | 热 | 10 | 3.36 / 4.72 / 5.85 | 1655.7 | 0.05% | 35,909.0 |
| C 优化缓存 | 热 | 10 | 1.67 / 2.56 / 3.33 | 3144.4 | 0.03% | 1.7 |
| A 关闭缓存 | 热 | 50 | 10.08 / 28.18 / 41.79 | 2585.5 | 0.04% | 123,939.0 |
| B 原版缓存 | 热 | 50 | 4.49 / 9.57 / 14.21 | 3821.5 | 0.08% | 87,309.3 |
| C 优化缓存 | 热 | 50 | 2.89 / 4.88 / 6.27 | 3962.8 | 0.07% | 21.7 |

热读 C 的 Redis keyspace 平均命中率约为 10 VU 100%、50 VU 99.96%；少量 MySQL 查询来自运行期间 TTL 到期/重建及计数噪声。50 VU 冷读的 A/B 有超时，不能把有失败的 p95 当成全体请求的真实尾延迟；k6 的超时请求会在 `http_req_duration` 中表现为 0，需同时看错误率和 `iteration_duration`。10 VU 热读各轮 RPS 波动明显，且三组按固定顺序运行，**不宣称确定的吞吐量提升百分比**。p95 与数据库查询量的方向在三轮中更稳定。

并发读取与商品提交修改的旧值回填顺序有真实 MySQL/Redis 集成测试，但本轮没有单独测量读写混合负载的 p95；不能从纯读取表格推断混合负载性能。也没有生产流量分布、跨地域 Redis 网络或多应用实例的性能测量。

Redis 暂停故障注入另有 `detail-v2-redis-paused.json/.txt`：10 VU、20 秒、27,099 次请求中 8 次 10 秒 HTTP 超时，错误率 0.0295%。应用内 Redis 超时为 2 秒、冷却期为 5 秒。故障期原日志反复打印完整异常堆栈，遂改为只记录异常类型；同配置复测 `detail-v2-redis-paused-postlog.json/.txt` 为 30,822 次请求、0 HTTP 错误、p95 7.32 ms，但最大单次延迟仍达 2.02 秒。两次故障注入均在解除暂停后返回 200；两次样本不足以证明日志改动单独导致错误率下降，也不能承诺所有 Redis 故障都零错误。

## 测试与决策

- Java 17 `mvnw.cmd test`：138 个测试条目，0 失败、0 错误、43 跳过（其中真实容器测试按项目标志单独执行）。
- `mvnw.cmd -Dtest=ProductDetailCacheTests,MySqlRedisProductCacheIntegrationTests -Dcampus.cache.tests=true test`：真实 MySQL + Redis 与单元测试 21 项，0 失败、0 错误、0 跳过。覆盖命中/未命中、TTL、并发重建、旧值回填、编辑/下架、图片/昵称、订单预订/取消/完成/拒绝/超时、回滚、事务内未提交详情旁路、Redis 暂停恢复、损坏 JSON 与过期锁。
- `mvnw.cmd -Dcampus.mysql.tests=true -Dtest=MySqlOrderConcurrencyIntegrationTests,MySqlOrderIdempotencyRaceTests test`：真实 MySQL 订单并发/幂等 7 项，0 失败、0 错误、0 跳过。Surefire 在测试完成后的 fork JVM 关闭超过 30 秒时打印了强制结束提示，但 Maven 总结果为成功；该关闭问题仍需单独排查。
- 测试验证旧缓存无法让第二买家重复预订：把旧 `ON_SALE` 值人为放回 Redis 后，`OrderService` 仍以 MySQL 行锁、状态条件更新与事务返回冲突。缓存不参与订单状态迁移。

建议：有可用 Redis、商品热读明显时保持默认开启；低访问量、Redis 运维成本高或公开详情必须强实时可见时设置 `CAMPUS_PRODUCT_DETAIL_CACHE_ENABLED=false`。多实例滚动发布时统一配置：当前关闭缓存的实例不会执行失效回调，混合开关部署可能使其他实例短暂读到旧值；即使全部开启，Redis 失效失败仍只由 TTL 兜底。若将来要求严格可见性，考虑读取 MySQL stamp 或在公开详情外增加明确的实时状态端点，不应误称现方案强一致。

后续可改进：记录业务级详情命中率、失效失败计数和 Redis 故障期尾延迟；对大量商品的卖家昵称变更做有界异步失效；在有生产流量与真实热点分布后调整 TTL/锁等待；若跨实例失效必须强可靠，可用已有 Outbox 扩展失效事件，但本轮没有增加该复杂度。
