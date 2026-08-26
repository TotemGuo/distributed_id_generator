# 报告 1：分布式 ID 生成器设计的通用方法论

本文从九个开源实现的**源码**抽象出一套可落地的设计方法，而不是从论文或博客倒推。候选实现与仓库对应关系见下表。

| 分类 | 项目 | 本地仓库 |
|------|------|----------|
| CS 服务 | Meituan Leaf | `Leaf-master` |
| CS 服务 | Didi TinyID | `tinyid-master` |
| 嵌入式类库 | Baidu uid-generator | `uid-generator-master` |
| 嵌入式类库 | Ahoo-Wang CosId 3.2.1 | `CosId-main` |
| 零依赖客户端 | yitter IdGenerator（Java 为主） | `IdGenerator-master` |
| 零依赖客户端 | f4b6a3 tsid-creator | `tsid-creator-master` |
| 零依赖客户端 | f4b6a3 ulid-creator | `ulid-creator-master` |
| 零依赖客户端 | oklog/ulid | `ulid-main` |
| 零依赖客户端 | segmentio/ksuid | `ksuid-master` |

源码级细节（类名、常量、SQL、ZK 路径）见 [报告 2](./report-02-open-source-project-briefs.md)。本报告只保留**跨项目可复用的设计决策**。

---

## 1. 先定义问题，再选算法

分布式 ID 不是“生成一个不重复的数字”，而是在一组约束下构造一个**可证明不重复**（或碰撞概率可接受）的标识。九个项目共同面对的约束可以写成一张需求表。设计的第一步是把业务需求填进这张表，而不是先选 Snowflake 或号段。

| 约束 | 含义 | 源码中的典型取舍 |
|------|------|------------------|
| 唯一性强度 | 硬保证 vs 概率保证 | 号段 / Snowflake 的 worker 互斥是硬保证；ULID/KSUID 靠熵空间 |
| 排序 | 全局数值序 / 趋势时间序 / 不要求 | 号段跨实例不保证发出顺序；时间类 ID 大致按时间排序 |
| 长度 | `long` / 128-bit / 字符串 | 64-bit 便于主键；128-bit 便于无 worker 去重；字符串便于可读 |
| 吞吐与延迟 | 热路径能否零网络 | 所有高吞吐实现都把发号做成进程内递增 |
| 可用性 | 中心协调器宕机是否还能发号 | CS 号段依赖 DB；已缓存号段可继续发；纯客户端不依赖中心 |
| 运维依赖 | MySQL / ZK / Redis / 无 | 依赖越少，worker 互斥越难做 |
| 信息泄露 | ID 是否暴露时间、机器、业务量 | 号段连续可被枚举；时间类可还原时间；随机熵更难预测 |
| 业务隔离 | 多 `bizType` / 单全局空间 | 号段按 key 分行；多数 Snowflake **忽略**业务 key |

没有一张表能同时最优。方法论的核心是：**把约束排序，再映射到唯一性构造方式**。

```mermaid
flowchart TD
    R["Write requirement table:\nuniq, sort, length, QPS, deps"] -->|"priority order"| F{"Uniqueness model?"}
    F -->|"exclusive range from coordinator"| S["Segment / ticket family"]
    F -->|"exclusive partition plus local clock"| W["Snowflake / TSID-with-node family"]
    F -->|"large entropy, no coordinator"| E["ULID / KSUID family"]
    S -->|"then choose"| S2["CS server vs embed distributor"]
    W -->|"then choose"| W2["WorkerId allocator plus clock policy"]
    E -->|"then choose"| E2["Bit width, encoding, monotonic mode"]
```

图中箭头：`priority order` 表示先完成需求排序再分支；其余箭头表示选定唯一性模型之后进入该家族的下一层设计。

---

## 2. 唯一性只有三种构造方法

把九个项目的发号公式剥开后，全局唯一都来自下面三种之一（或它们的组合）。设计 ID 生成器，本质是选择并实现其中一种。

### 2.1 互斥区间（Exclusive Range）

协调器对共享计数器做原子加，每次返回一个互斥半开/左开右闭区间，进程内再递增。

| 项目 | 原子操作（源码） | 本地发号 |
|------|------------------|----------|
| Leaf Segment | `UPDATE leaf_alloc SET max_id = max_id + step WHERE biz_tag = ?` | `AtomicLong.getAndIncrement()` 于 `[maxId-step, maxId)` |
| TinyID | `update tiny_id_info set max_id=?, version=version+1 where id=? and max_id=? and version=?` | `AtomicLong.addAndGet(delta)` 于 `(oldMaxId, newMaxId]` |
| CosId Segment | Redis `INCRBY` / JDBC `last_max_id + step` / ZK `DistributedAtomicLong.add` / Mongo `$inc` | `DefaultIdSegment` 的 `AtomicLongFieldUpdater` |

**可证明命题：** 若协调器对同一业务行的 `max_id` 更新是线性化的，且实例只用自己领到的区间，则跨进程不重复。

**代价：** 进程崩溃会浪费未用完的号（空洞）；跨实例发出顺序不等于数值顺序；热路径之外必须能访问协调器。

### 2.2 互斥分区 + 本地单调（Exclusive Partition）

把 ID 空间切成互不相交的分区（worker / machine / node），分区内再用 `(timestamp, sequence)` 或计数器保证不重复。

| 项目 | 分区字段 | 本地单调单元 |
|------|----------|--------------|
| Leaf Snowflake | 10-bit `workerId`（ZK 顺序节点） | `(ms, 12-bit sequence)` |
| uid-generator | 默认 22-bit `workerId`（`WORKER_NODE` 自增 ID） | `(second, 13-bit sequence)` |
| CosId Snowflake | 默认 10-bit `machineId`（多种 Distributor） | `(ms or s, sequence)` |
| yitter | 默认 6-bit `WorkerId`（外部传入） | 逻辑毫秒 tick + 序列（可漂移） |
| tsid-creator | 0–20 bit `node`（默认 10） | 同 ms 的 counter，溢出进位到时间 |

**可证明命题：** 分区 ID 全局互斥 ∧ 分区内 `(time, seq)` 不回绕冲突 ⇒ 全局唯一。

**代价：** 分区分配成为分布式问题；时钟回拨会破坏“分区内单调”；分区位数决定集群规模上限。

### 2.3 大熵空间（Probabilistic Entropy）

时间戳只负责排序，唯一性主要靠随机位。不做中心协调。

| 项目 | 时间 | 熵 |
|------|------|----|
| ulid-creator / oklog/ulid | 48-bit Unix ms | 80-bit |
| ksuid | 32-bit 自定义纪元秒 | 128-bit payload |
| ulid-creator Hash 模式 | 48-bit | SHA-256 前 10 字节（确定性，非随机） |

**可证明命题：** 在给定时间窗内，碰撞概率由 birthday bound 决定；源码**都不计算**该概率，只提供熵宽度。

**代价：** 无法在协议层“证明不重复”；多机同毫秒高并发时，80-bit 仍极低碰撞，22-bit TSID 的随机 node 则不够，必须改用互斥 node（于是退化为 2.2）。

三种方法不是互斥的。tsid-creator 是 **2.2 + 少量随机**（新毫秒随机重置 counter）。CosId 的 `UncertaintyIdGenerator` 在原 ID 上 OR 随机低位，**主动引入碰撞可能**，用于打散而非唯一。

---

## 3. 架构选型：CS、嵌入式、零依赖

九个项目落在三条部署轴上。这是第二层决策，决定故障域和运维模型。

```mermaid
flowchart LR
    subgraph CS["Client-Server"]
        C1["App"] -->|"HTTP get one ID or a segment"| Srv["ID Service"]
        Srv -->|"CAS or row lock"| DB["MySQL"]
        Srv -->|"optional sequential node"| ZK["ZooKeeper"]
    end
    subgraph Emb["Embedded library"]
        C2["App in-process generator"] -->|"allocate worker or segment"| Infra["DB / Redis / ZK / Mongo"]
    end
    subgraph Zero["Zero-dependency library"]
        C3["App in-process generator"] -->|"no remote call on generate"| Local["Clock plus RNG or configured WorkerId"]
    end
```

图中箭头：CS 路径由应用请求 ID 服务，服务再访问协调存储；嵌入式路径把生成器放进应用进程，只在分配 worker/号段时访问基础设施；零依赖路径生成时不发起远程调用。

| 形态 | 代表 | 何时选 | 源码体现出的代价 |
|------|------|--------|------------------|
| CS 服务 | Leaf `leaf-server`、TinyID `tinyid-server` | 多语言客户端、集中管控、按业务 key 发号 | 服务本身要高可用；Leaf HTTP **一次一个 ID**，TinyID 才把号段下放到 client |
| 嵌入式 + 协调后端 | uid-generator、CosId | Java 应用、希望零 RPC 热路径 | 每个应用进程都要能连 DB/Redis；worker 泄漏/回收要自己运维 |
| 零依赖 | yitter、TSID、ULID、KSUID | 不想引入中间件；或多语言 SDK | WorkerId 必须外部保证，或接受概率唯一 |

**实践规则（从 TinyID / Leaf 对比得出）：**

- 若选号段，**不要在热路径上 RPC 取单个 ID**。TinyID 的推荐路径是 client 拉号段后本地 `CachedIdGenerator`；Leaf 的 Segment HTTP API 仍是一次一个，双缓冲只发生在 server JVM 内。
- 若选 Snowflake 且走 CS，Leaf 的 `SnowflakeIDGenImpl.get(String key)` **忽略 key**，全服务共享一个 ID 空间。需要按业务隔离时，号段比 Snowflake 更自然。
- CosId 同时提供嵌入式 Distributor 与可选 `cosid-proxy-server`，说明 **CS 与嵌入式可以是同一算法的两种交付形态**，不必先绑定架构。

---

## 4. ID 空间设计：先算容量，再切比特

时间类 64-bit ID 的设计顺序应当是：**先定寿命和峰值 QPS，再切 bit**，而不是复制 Twitter 的 41+10+12。

### 4.1 64-bit 时间类的容量公式

对 `(sign, timestamp, worker, sequence)`：

\[
QPS_{peak} \le 2^{seqBits} \times 10^{3}/\Delta t_{ms}
\]

\[
Life \approx 2^{timeBits} \times \Delta t
\]

\[
Workers \le 2^{workerBits}
\]

源码中的几组真实切分：

| 实现 | 时间单位 | 默认 time / worker / seq | 寿命与规模（按源码默认值） |
|------|----------|--------------------------|------------------------------|
| Leaf Snowflake | ms | 41 / 10 / 12 | 与 Twitter 相同；1024 worker；4096/ms |
| CosId `MillisecondSnowflakeId` | ms | 41 / 10 / 12 | epoch `1577203200000`（2019-12-24） |
| CosId `SecondSnowflakeId` | s | 31 / 10 / 22 | 秒级时间换更大每秒吞吐 |
| uid-generator `DefaultUidGenerator` | s | **28 / 22 / 13** | 约 8.7 年（类注释到期 `2024-11-20`）；约 420 万 worker；8192/s |
| yitter 默认 | ms | 高位时间 / 6 / 6 | 强调短 ID；每毫秒仅 2^6 个有效序列（还预留 0–4） |
| CosId JS-safe | — | 总位数 ≤ 53 | `JAVA_SCRIPT_MAX_SAFE_NUMBER = 9007199254740991` |
| tsid-creator | ms | 42 / node 0–20 / 其余 counter | 纪元 2020-01-01；默认 10-bit node、4096/ms |

**方法论要点：**

1. **时间单位是一等参数。** 秒级（Baidu、CosId Second）用更少 time bit 换更大 sequence，适合 worker 极多、单机 QPS 高、可接受秒级排序粒度的场景。
2. **符号位要显式处理。** Leaf/Baidu/CosId 都把最高位保持为 0，得到正 `long`，避免数据库把 ID 当有符号数排序出错。
3. **epoch 必须可配置且写入运维文档。** 解析 ID、多机必须使用同一 epoch。Leaf 监控解码把 `twepoch` 写死为 `1288834974657L`；Baidu 默认 `2016-05-20`；CosId 默认 `2019-12-24`；yitter `BaseTime = 1582136402000L`。换 epoch 等于换 ID 空间。
4. **时间位会耗尽。** Baidu `DefaultUidGenerator.getCurrentSecond()` 和 CosId `TimestampOverflowException` 会拒绝发号。Cached 路径若只递增逻辑秒而不检查上限（Baidu `CachedUidGenerator`），溢出后会侵入符号位。设计时必须有“到期策略”：扩 time bit、换 epoch（破坏排序连续性）或迁移新生成器。
5. **不要把 JavaScript 安全当成事后补丁。** CosId 直接提供 `SafeJavaScriptSnowflakeId`（总位数 ≤ 53）。若前端会拿到数值 ID，一开始就按 53-bit 预算切。

### 4.2 非 64-bit 空间

| 形态 | 代表 | 设计意图 |
|------|------|----------|
| 80-bit 状态 → 字符串 | CosId `Radix62CosIdGenerator`（44+20+16） | 突破 64-bit；`generate()` 对 long **直接抛** `UnsupportedOperationException` |
| 128-bit ULID | ulid-creator / oklog/ulid | 与 UUID 同宽；48-bit 时间 + 80-bit 熵 |
| 160-bit KSUID | ksuid | 4 字节秒 + 16 字节 payload，Base62 27 字符 |
| 号段 long | Leaf / TinyID / CosId Segment | 无 bit 布局；空间由 `max_id` 增长决定，受 `Long.MAX_VALUE` 限制（TinyID **未**处理溢出） |

字符串 ID 的方法论：先定状态元组 `(timestamp, machine, sequence)`，再定编码（Radix62 / Radix36 / Crockford-32 / Base62 / Friendly 十进制）。编码决定长度、大小写、字典序是否保持。Crockford-32 会丢掉 I/L/O/U；KSUID Base62 用 `0-9A-Za-z`，字典序与二进制大端一致。

### 4.3 业务命名空间

| 策略 | 源码事实 | 适用 |
|------|----------|------|
| 按 key 分行 | `leaf_alloc.biz_tag` PK；`tiny_id_info.biz_type` UNIQUE；CosId `cosid.name` | 订单号、用户号需要独立序列 |
| 全局一个空间 | Leaf Snowflake 忽略 HTTP `{key}` | 不需要按业务拆 |
| 分组号段 | CosId `YearGroupBySupplier` 等，名称 `name@groupKey` | 按日/月换号，控制单表 ID 量级 |
| 等差子序列 | TinyID `delta` / `remainder` | 奇偶分库等 |

规则：**Snowflake 用 worker 分区，不擅长业务分区；号段用行分区，不擅长时间排序。** 需要两者时，CosId 的做法是同一套 `IdGenerator` 接口下注册多个命名生成器（`DefaultIdGeneratorProvider`）。

---

## 5. 协调器设计：号段与 WorkerId 是同一类问题

号段的 `max_id` 和 Snowflake 的 `workerId` 都是**需要线性化的稀缺资源**。九个项目给出了一套可复用的协调器模式。

### 5.1 号段协调

```mermaid
sequenceDiagram
    participant G as InProcessGenerator
    participant C as Coordinator
    participant Store as SharedCounter
    G->>G: Atomic increment inside cached range
    Note over G: Hot path never waits on network
    G->>C: nextMaxId(step) when range exhausted or prefetch
    Note over G,C: Cold path: allocate exclusive range
    C->>Store: linearized add step
    Note over C,Store: row lock, optimistic CAS, INCRBY, or DistAtomicLong
    Store-->>C: new exclusive upper bound
    C-->>G: range (oldMax, newMax]
```

图中箭头：热路径只在本地递增；号段将尽时向协调器申请；协调器对共享计数器做线性化加法并返回互斥上界。

必须在代码里写死的语义：

1. **区间开闭。** Leaf 用 `[maxId-step, maxId)`；TinyID 注释为 `(currentId, maxId]`。开闭不一致会导致边界重复或跳号，文档和实现必须同一套。
2. **线性化原语。** 行锁 UPDATE（Leaf、CosId JDBC）或 version CAS（TinyID）。TinyID 明确把事务隔离设为 `READ_COMMITTED`，因为 MySQL 默认 `REPEATABLE_READ` 会让重试循环读不到已提交的 `version`，CAS 永久失败。这是号段协调器的必测用例。
3. **冲突重试。** TinyID `RETRY=3`；CosId JDBC `affected==0` 视为名称不存在而非单纯冲突。重试耗尽必须失败，不能“读到什么就发什么”。
4. **多数据源。** TinyID `DynamicDataSource` **随机**选库。若多个库不是同一行的副本，唯一性立刻破产。方法论：协调器要么单主，要么用共识，禁止把独立计数器当负载均衡。

### 5.2 Worker / Machine / Node 分配

分区 ID 的分配策略按“是否可回收”分成两代。

| 策略 | 代表 | 源码行为 | 上限耗尽后 |
|------|------|----------|------------|
| 一次性自增，用后即弃 | `com.baidu.fsg.uid.worker.DisposableWorkerIdAssigner` | 每次启动 `INSERT WORKER_NODE`，返回 AUTO_INCREMENT | `workerId > maxWorkerId` 初始化失败 |
| 顺序节点，本地文件兜底 | Leaf `SnowflakeZookeeperHolder` | ZK `PERSISTENT_SEQUENTIAL`；失败读 `workerID.properties` | 顺序号 > 1023 构造失败 |
| 租约 + 心跳 + 回收 | CosId `AbstractMachineIdDistributor` + `DefaultMachineIdGuarder` | 1 分钟 `guard()`；过期可回收；`stable=true` 不释放 | `MachineIdOverflowException` |
| Redis TTL 租约 | yitter Go `regworkerid` | `SET` flag `"Y"`，默认 15s，后台续租 | 超过 `MaxWorkerId` 尝试 reset index |
| 编排序号 | CosId `StatefulSetMachineIdDistributor` | 解析 `HOSTNAME` 最后一个 `-` 后的序号 | 序号必须落在 machineBit 内 |
| 外部手工 | yitter Java、CosId `ManualMachineIdDistributor`、TSID 配置/环境变量 | 库不保证互斥 | 配置冲突即重复 ID |
| 随机 node | tsid-creator 未配置时 `random.nextInt() & max` | 可能碰撞 | 不适用于硬唯一 |

**推荐设计顺序：**

1. 能从编排拿到稳定序号（K8s StatefulSet）→ 直接用，零协调存储。
2. 需要弹性扩缩容 → **带心跳的租约**（CosId），不要用一次性自增（Baidu 的 `WORKER_NODE` 会线性涨，且 22-bit 仍会在频繁发布后耗尽）。
3. 只能容忍弱依赖 → ZK/文件兜底（Leaf）时，必须接受源码已暴露的缺口：ZK 全失败重启**不做** `checkInitTimeStamp`；集群首次 `PATH_FOREVER` 不存在时并发启动可能都拿到 `workerID=0`。
4. 纯库、无中间件 → WorkerId **必须**成为部署契约（yitter Java 注释：“必须由外部设定”），随机 node 只能用于 TSID 这类可接受碰撞或节点数很小的场景。

**租约有一个生成路径与心跳路径分离的陷阱：** CosId 的 `MachineIdLostException` 只在 `guard()` 时抛出，**发号路径不检查 lease**。旧实例心跳停止后 ID 被回收，若旧实例仍在 `generate()`，会与新实例重复。方法论上，要么发号前校验租约版本，要么回收宽限期远大于最大 STW/GC/断网时间。

---

## 6. 时钟策略：时间类 ID 的第一故障源

号段几乎不依赖时钟保证唯一（时钟只用于 Leaf 动态 step、CosId 号段 TTL/预取饥饿）。时间类 ID 必须显式选择一种回拨策略。九个项目覆盖了完整光谱。

```mermaid
flowchart TD
    CB["Clock goes backwards"] --> P{"Policy chosen at design time"}
    P -->|"refuse"| R["Throw / return error\nBaidu Default, yitter M2, CosId without ClockSync"]
    P -->|"wait then retry"| W["Sleep or spin then generate once more\nLeaf offset<=5ms, CosId ClockSync"]
    P -->|"logical time never decreases"| D["Drift lastTick forward or carry into timestamp\nyitter M1, tsid-creator, Baidu Cached"]
    P -->|"reserved sequence in the past"| T["Use reserved seq 1-4 and decrement tick\nyitter M1 turn-back"]
    P -->|"ignore and hope entropy"| E["Non-monotonic ULID / KSUID"]
    P -->|"tolerate small NTP step"| N["Monotonic ULID 10s window\nulid-creator CLOCK_DRIFT_TOLERANCE"]
```

图中箭头：发生回拨后进入预先选定的策略节点；每个节点标注对应的开源实现。

| 策略 | 唯一性 | 可用性 | 单调性 | 适用 |
|------|--------|--------|--------|------|
| 拒绝发号 | 最好（不产出可能重复的 ID） | 最差 | 保持 | 金融单号、对重复零容忍 |
| 短回拨等待，长回拨拒绝 | 好 | 中 | 保持 | Leaf：≤5ms 等 `2*offset`；CosId：≤1ms spin，≤500ms sleep，>500ms 抛 `ClockTooManyBackwardsException` |
| 逻辑时间只增 | 好（本 worker） | 最好 | 保持或超前墙钟 | 高可用优先；ID 时间分量可能“借未来” |
| 回拨预留序列 | 有限次好 | 好 | **破坏**（ID 变小） | yitter M1；超过 4 次会循环使用 index，源码未证明不重叠 |
| 仅靠熵 | 概率 | 最好 | 可能倒退 | ULID 非单调、KSUID |

**必须写成测试的时钟用例：**

1. 同毫秒（或同秒）打满 sequence → 等待下一时间单元，或漂移。
2. 回拨 1ms、回拨超过阈值、回拨后仍落后。
3. **进程重启**：内存 `lastTimestamp` 丢失。Leaf Snowflake 启动时用 ZK 节点 JSON 的 `timestamp` 做 `checkInitTimeStamp`；CosId 用 `MachineStateStorage`（默认 `~/.cosid-machine-state`）保存 `lastTimestamp`。没有持久化 lastTime 的实现（纯 yitter Java、TSID 的 `lastTime=0` 仅防进程内回拨）在重启+NTP 回拨时可能重复。
4. 多实例时钟不同步：分区模型**不能**靠“集群选主时钟”，九个项目都没有做。唯一性永远绑在 worker 互斥上。

**Cached / 预生成特别警告：** Baidu `CachedUidGenerator` 用 `lastSecond.incrementAndGet()` **向未来借秒**，`getUID()` 不再走 `DefaultUidGenerator.nextId()` 的回拨检测与时间位耗尽检测。预生成提高了吞吐，也把时钟语义从“墙钟”改成了“逻辑时钟”。这是合法设计，但必须在容量规划里按逻辑秒耗尽来算寿命。

---

## 7. 热路径：把网络挡在 10% 水位之外

所有高吞吐实现遵守同一条规则：**下一个 ID 的指令序列里不能有 IO。**

### 7.1 本地递增

| 原语 | 代表 |
|------|------|
| `synchronized` 整段 `nextId` | Leaf Snowflake、Baidu Default、yitter `static _SyncLock`、CosId `AbstractSnowflakeId` |
| `AtomicLong.getAndIncrement` / `addAndGet` | Leaf Segment、TinyID `SegmentId` |
| `AtomicLongFieldUpdater` | CosId `DefaultIdSegment` |
| 无锁 CAS cursor | Baidu `RingBuffer.take()` |
| `ReentrantLock` | tsid-creator / ulid-creator 工厂 |

单机百万 QPS 时，`synchronized` 通常足够（瓶颈在 sequence 用尽后的等下一毫秒）。真正需要无锁的是“多线程同时消费预生成队列”（RingBuffer）。

### 7.2 预取与双缓冲（号段家族的标配）

```mermaid
flowchart LR
    Cur["current segment"] -->|"consume below threshold"| Pre["async load next"]
    Pre -->|"nextReady / next != null"| Nxt["next segment"]
    Cur -->|"exhausted"| Sw["switch to next"]
    Sw --> Nxt
```

图中箭头：消耗到阈值后异步加载下一段；当前段耗尽后切换到已就绪的下一段。

| 项目 | 阈值 | 结构 | 并发控制 |
|------|------|------|----------|
| Leaf | idle < 0.9 × step | `Segment[2]` | `threadRunning` CAS + RWLock |
| TinyID | 消耗约 20%（`LOADING_PERCENT=20`） | `current` / `next` | `isLoadingNext` + `synchronized(lock)` |
| CosId Chain | `DEFAULT_SAFE_DISTANCE=2` 段；饥饿时距离 ×2 上限 `1e8` | 链表 + 后台 `PrefetchWorker` | `trySetNext` 无锁衔接 |

**动态步长**（Leaf）：15 分钟内耗尽则 step ×2，上限 `MAX_STEP=1_000_000`；过慢则 /2，不低于 DB `minStep`。这是把预取失败率和号段浪费当成反馈控制，而不是固定 step。

设计号段时要同时规定：

- 预加载失败时能否继续用当前段（可以）；
- 当前段也耗尽且 next 未就绪时是失败还是同步阻塞（Leaf 返回 `-3`；TinyID `loadCurrent` 会**同步**再要一段；CosId Chain `while(true)` 可能忙等）。

### 7.3 预生成队列（Snowflake 家族的加速器）

Baidu `RingBuffer`：容量 `(maxSequence+1) << boostPower`（默认 8192×8=65536），50% 水位异步填充，put 满则**丢弃并打日志**，take 空则抛异常。这是用内存换掉“等下一秒”。

代价：启动即占用一整环未来 ID；进程杀死后这些 ID 全部浪费；填充线程与消费线程的拒绝策略必须可配置。

### 7.4 序列打散

连续 sequence 会让分库分表热点集中。源码里的两种打散都发生在**新时间单元**，不破坏唯一性：

- Leaf Snowflake：新毫秒 `sequence = RANDOM.nextInt(100)`，而不是从 0 开始。
- CosId：`sequence >= sequenceResetThreshold`（默认序列空间一半）时置 0 再 +1。

不要在同一时间单元内随机打乱 sequence，那会与“用尽则进下一毫秒”的溢出检测冲突。

---

## 8. 失败模式目录（设计评审清单）

把源码里真实出现过的失败写成清单。新实现应逐条给出对策，而不是只写 happy path。

| ID | 失败 | 已在源码中出现 | 设计对策 |
|----|------|----------------|----------|
| F1 | 协调器不可用 | 号段无法扩段 | 双缓冲应能撑过 RTO；超时失败而非返回 0（Leaf 关闭功能时 `ZeroIDGen` 返回 0 是占位，不能当降级） |
| F2 | 预取失败且当前段耗尽 | Leaf `-3` | 同步补一次；限制阻塞时间；监控 `nextReady` |
| F3 | CAS 活锁 | TinyID 3 次后抛 conflict | 有界重试 + 隔离级别 |
| F4 | Worker 冲突 | Leaf 首次并发 worker=0；同 ip:port 双进程；Manual 配重 | 启动互斥；租约 fencing token |
| F5 | Worker 耗尽 | Baidu 自增不回收；Leaf >1023 | 回收或扩大 workerBits |
| F6 | 租约回收后旧实例仍发号 | CosId guard 与 generate 分离 | 发号校验 epoch；拉长 safeGuard |
| F7 | 时钟回拨 | 各 Snowflake | 见第 6 节；重启要对齐 lastTimestamp |
| F8 | 时间位耗尽 | Baidu Default 拒绝；Cached 未检查 | 报警 + 拒绝；禁止静默溢出 |
| F9 | 号段浪费 | 所有号段在进程崩溃后 | 可接受；不要回收（回收=重复） |
| F10 | 多库随机 | TinyID `DynamicDataSource` | 禁止；或保证是同一逻辑行 |
| F11 | 客户端只选一次 server | TinyID `Random.nextInt` 无 failover | 重试换节点 |
| F12 | 鉴权仅内存映射 | TinyID token 每分钟刷新 | 变更有最多 1 分钟窗口 |
| F13 | ID=0 / 负错误码混在值空间 | Leaf 失败时 `Result.id` 为 -1/-2/-3 | 错误走异常/HTTP，不要占用 ID 空间 |
| F14 | 概率碰撞 | ULID/KSUID/随机 TSID node | 写明 SLA；硬唯一场景禁用 |
| F15 | `delta==0` | TinyID `id % delta` | 配置校验 |

---

## 9. 通用设计流程（把上面收成步骤）

按下面 8 步走完，可以得到一份与开源实现同构、但针对自身约束定制的方案。每一步的输出都应对应到可审查的源码模块。

### 步骤 1 — 约束排序

产出一张表：唯一性（硬/概率）、是否趋势递增、是否必须 `long`、峰值 QPS、最大进程数、可接受的中间件、是否多业务序列、是否 JS 安全、时钟同步质量（NTP 最大回拨）。

### 步骤 2 — 选择唯一性家族

- 需要**按业务的独立连续号**、可接受空洞 → **号段**。
- 需要**时间可排序的 long**、进程数可估 → **Snowflake / TSID-with-node**。
- 拒绝任何协调存储、可接受 128-bit 与概率唯一 → **ULID / KSUID**。
- 同时要几种 → 以 CosId 为原型做 **多生成器注册**，而不是一个类打天下。

### 步骤 3 — 切分 ID 空间

写出 bit 图或号段区间语义、epoch、编码、溢出行为。用步骤 1 的寿命和 QPS 反推 bit。把 Java 类做成可配置的 `BitsAllocator`（Baidu 模式）或构造器参数（CosId / yitter），不要把 41+10+12 写死在位移魔法数里。

### 步骤 4 — 设计协调器（若需要）

- 号段：一张 `(name, max_id, step, version)` 表或一个 Redis key；明确隔离级别与 CAS 条件；禁止多独立主库。
- Worker：优先编排序号或带心跳租约；持久化 `(instanceId, machineId, lastTimestamp)`。
- 鉴权：TinyID 的 token↔bizType 映射是 CS 号段的最小可行安全模型。

### 步骤 5 — 设计热路径

默认：“本地原子递增 + 阈值预取”。需要更高吞吐再加 RingBuffer。明确锁粒度（每 bizType 一把，不要全局一把）。yitter Java 的 `_SnowWorker` 与 `_SyncLock` 都是 **static**，多实例会互相覆盖——这是反模式。

### 步骤 6 — 写时钟与重启协议

选择第 6 节中的一种策略，实现：

- 进程内 `lastTimestamp`；
- 重启加载的持久化 lastTime（文件 / ZK / machine 表）；
- 阈值（几毫秒等、几毫秒拒绝）；
- 时间位耗尽的拒绝路径。

### 步骤 7 — 定义失败与观测

错误码不要污染 ID；提供 decode API（Leaf `decodeSnowflakeId`、Baidu `parseUID`、CosId parser）。监控：号段剩余、预取失败、时钟回拨次数、worker 分配失败、RingBuffer 空/满。

### 步骤 8 — 用唯一性命题做验收

针对选定家族，用第 2 节的命题写测试：

- 单线程 / 多线程无重复；
- 多进程共享协调器无交叉；
- 故意回拨；
- 协调器冲突重试；
- worker 上限；
- 时间位耗尽。

Baidu 测试用 `Set` 断言 10 万 / 700 万无重复——这是**必要但不充分**的验收（测不到租约回收和 ZK 首次并发）。

```mermaid
flowchart TB
    S1["1 Constraint table"] -->|"feeds"| S2["2 Choose uniqueness family"]
    S2 -->|"feeds"| S3["3 Layout bits or segment interval"]
    S3 -->|"feeds"| S4["4 Coordinator or WorkerId contract"]
    S4 -->|"feeds"| S5["5 In-process hot path"]
    S5 -->|"feeds"| S6["6 Clock and restart protocol"]
    S6 -->|"feeds"| S7["7 Failure codes and metrics"]
    S7 -->|"feeds"| S8["8 Tests from uniqueness propositions"]
    S8 -->|"may loop back"| S1
```

图中箭头：`feeds` 表示上一步的产出是下一步的输入；验收失败时回到步骤 1 重新排序约束。

---

## 10. 决策检查清单

实施前用此表自检。每一行都能在九个项目里找到正例或反例。

| # | 问题 | 若未回答则风险 |
|---|------|----------------|
| 1 | 唯一性是硬保证还是概率保证？ | 用 ULID 当订单主键却按“绝对不重复”宣传 |
| 2 | ID 是否必须是正 `long`？ | 128-bit 进不了 `bigint`；53-bit 以上 JS 丢精度 |
| 3 | 多业务是独立序列还是共享空间？ | Snowflake 忽略 key 会把所有业务混在一个时间线 |
| 4 | 热路径是否保证零 IO？ | CS 同步取单个号会把 DB QPS 变成业务 QPS |
| 5 | 号段开闭区间与 step 动态规则？ | 边界重复或浪费 |
| 6 | Worker 互斥如何证明？回收后 fencing？ | 重复 ID 的最常见原因 |
| 7 | 回拨 1ms / 1s / 重启 + NTP 各做什么？ | 时间类 ID 重复 |
| 8 | 时间位 / worker 位何时耗尽、如何报警？ | 某天突然全部发号失败 |
| 9 | 预取失败是错误返回还是忙等？ | 线程打满或静默 500 |
| 10 | 错误值是否占用 ID 空间？ | 业务把 -1 写入主键 |
| 11 | 多副本协调器是否同一逻辑计数器？ | 随机选库导致重复 |
| 12 | 进程崩溃造成的空洞是否可接受？ | 若不可接受，不要用号段，也不要预生成 RingBuffer |

---

## 11. 从开源实现抽象出的几条“应当写成默认值”的规则

这些不是风格偏好，而是九份源码反复出现的稳定结构。

1. **生成器接口与协调器接口分离。** `IDGen` / `UidGenerator` / `IdGenerator` 只负责 `next()`；DAO、Redis、ZK 藏在 Distributor / Assigner 后面。这样同一套 Snowflake 可以换 Manual / JDBC / Redis。
2. **每个业务 key 一个缓冲，不要全局一个号段。** Leaf 的 `ConcurrentHashMap<String, SegmentBuffer>`、TinyID / CosId 按 name 注册。
3. **双缓冲的 CAS 只保护“是否已有加载线程”，不保护发号。** 发号走 AtomicLong。
4. **时钟回拨要分层阈值**，不要单一分支。Leaf 的 5ms、CosId 的 1ms/500ms 是可直接抄的默认值，再按 NTP 质量调整。
5. **正数 ID：** 总位数按 63 而不是 64 宣传（CosId `TOTAL_BIT = 63`；Baidu 显式 1-bit sign）。
6. **本地状态兜底：** workerId 与 lastTimestamp 写磁盘（Leaf `workerID.properties`、CosId `LocalMachineStateStorage`），否则协调器短暂失败会变成无法启动或重启重复。
7. **不要回收未发出的号。** 九个项目都选择浪费。回收等于把唯一性证明作废。
8. **把 decode 当作一等 API。** 否则线上无法从 ID 反查是哪台机器、哪个毫秒出的问题。

---

## 12. 方法论小结

设计分布式 ID 生成器，是在 **互斥区间、互斥分区、大熵** 三种唯一性构造中选一种，再决定 **CS / 嵌入式 / 零依赖** 的交付形态，最后把 **bit（或号段语义）、协调器、热路径、时钟与重启、失败码** 写成可测试的协议。

九个开源项目没有超出这张地图。差异只在：把哪些约束设为默认、把哪些失败变成异常而不是静默、以及把预取做成双槽、链表还是环形队列。按第 9 节的八步走，可以在不发明新理论的前提下，得到一个行为可证明、运维可观测的生成器。
