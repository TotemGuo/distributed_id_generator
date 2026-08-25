# learn-id-generator 设计文档

本文按 [报告 1：分布式 ID 生成器设计的通用方法论](../../docs/report-01-distributed-id-methodology.md) 的八步流程设计。算法与失败模式对照均来自本地开源仓库源码（见 [报告 2](../../docs/report-02-open-source-project-briefs.md)），不引入未在源码中出现的行为。

**状态：** 已确认，进入实现。

**已拍板（2026-08-24）：** Q1 单进程 100 万/s；Q2–Q5、Q7–Q10 按推荐默认；Q3 选方案 A（namespace 进 ID）；Q6 ClockGuard **默认开启**；纯 Java 库，无 Spring / HTTP。

---

## 0. 已确认问题

| # | 问题 | 决议 |
|---|------|------|
| Q1 | 100 万 QPS 是单进程还是集群合计？ | **单进程 100 万/s** |
| Q2 | 同时在线的最大进程数 | **256（8 bit worker）** |
| Q3 | 业务隔离语义 | **A：`namespaceId` 编码进 ID** |
| Q4 | 业务种类上限 | **16（4 bit）** |
| Q5 | ID 寿命与纪元 | **纪元 `2024-01-01T00:00:00Z`，41-bit 毫秒** |
| Q6 | 本地文件记录逻辑水位 | **默认开启**；可显式关闭；热路径不写盘 |
| Q7 | WorkerId 如何注入 | **显式配置 / `LEARN_IDGEN_WORKER_ID` / `HOSTNAME` 序号**；禁止随机 |
| Q8 | 趋势递增 / 正 `long` / JS | **正 `long`、趋势时间序；不做 JS 53-bit** |
| Q9 | 交付形态 | **纯 Java 库**，无 Spring、无 HTTP |
| Q10 | Maven 坐标与包名 | `com.learn:learn-id-generator`，包名 `com.learn.idgen` |

**业务隔离选项说明（对应 Q3）：**

- **A（推荐）：** ID 内含 `namespaceId`。同一 worker 为不同业务发号也不会撞。业务序列在数值上交错，但空间互斥。
- **B：** 仅 API 按名字取号，全进程一个 Snowflake 空间（Leaf Snowflake `get(String key)` 忽略 key 的模式）。**没有真正的业务隔离。**
- **C：** 每业务独占一段 workerId。无协调器时运维成本高，且浪费 worker 容量。

下文按上表决议展开。位宽仍由 `IdLayout` 可配置，不把 41/4/8/10 写死在位移魔法数里。

---

## 1. 约束排序（方法论步骤 1）

| 约束 | 优先级 | 取值 | 说明 |
|------|--------|------|------|
| 唯一性强度 | P0 | **硬保证** | 禁止 ULID/KSUID/随机 node 的概率模型（方法论 2.3、F14） |
| 长度 | P0 | **64-bit 正 `long`** | 符号位恒 0，避免有符号主键排序问题 |
| 运维依赖 | P0 | **纯客户端，无 DB/Redis/ZK** | 排除号段家族（互斥区间需要线性化协调器） |
| 可用性 | P1 | **热路径零 IO；时钟回拨仍尽量发号** | 不引入中心故障域 |
| 吞吐 | P1 | **单进程 ≥ 100 万/s** | 热路径进程内递增 |
| 业务隔离 | P1 | **命名空间互斥** | 不能只靠「多个生成器对象」 |
| 排序 | P2 | **趋势时间序** | 逻辑时钟可能短暂超前墙钟 |
| 信息泄露 | P3 | 可接受 | ID 可反解时间、worker、业务；提供 decode API |
| JS 安全 | 不做 | — | 与 64-bit 冲突 |

```mermaid
flowchart TD
    R["Constraint table"] -->|"priority order"| F{"Uniqueness model"}
    F -->|"exclusive range: needs coordinator"| X["Rejected: Leaf/TinyID/CosId Segment"]
    F -->|"large entropy: probabilistic"| Y["Rejected: ULID/KSUID/random TSID node"]
    F -->|"exclusive partition plus local clock"| W["Chosen: Snowflake/TSID-with-node family"]
    W -->|"then choose"| W2["WorkerId as deploy contract plus logical clock"]
```

图中箭头：`priority order` 表示先完成约束排序再分支；其余箭头表示选定或排除某一唯一性家族。

---

## 2. 唯一性家族与架构（步骤 2）

### 2.1 家族选择

选定 **互斥分区 + 本地单调**（方法论 2.2）。

**可证明命题：**

> 若并发存活的生成器之间 `(namespaceId, workerId)` 全局互斥，且每个生成器内部 `(logicalTime, sequence)` 不回绕冲突，则发出的 64-bit ID 全局唯一。

这与下列源码模型同构：

| 项目 | 分区字段 | 本地单调 | 本设计是否采用 |
|------|----------|----------|----------------|
| yitter `com.github.yitter.core.SnowWorkerM1` | 外部 `WorkerId` | 逻辑 tick 漂移 | **采用漂移（借未来），禁止 TurnBack 1–4** |
| tsid-creator `com.github.f4b6a3.tsid.TsidFactory` | 配置/环境 `node` | counter 溢出进位到时间，发出时间不回退 | **采用进位；禁止新毫秒随机重置 counter** |
| CosId `me.ahoo.cosid.snowflake.AbstractSnowflakeId` | `machineId` | `synchronized generate` | 采用实例级锁，不采用全局 static 锁 |
| Baidu `com.baidu.fsg.uid.impl.DefaultUidGenerator` | DB 自增 worker | 回拨拒绝 | **不采用拒绝**（可用性优先） |
| Leaf Snowflake | ZK worker | 回拨 ≤5ms 等待 | 不采用等待（可用性优先） |

**明确不采用：**

- 号段：与「无 DB/Redis/ZK」冲突。
- ULID/KSUID：128/160-bit，且为概率唯一。
- tsid-creator 默认随机 node：`TsidFactory.Builder#getNode` 未配置时 `random.nextInt() & max`，不满足硬唯一。
- yitter M1 TurnBack：回拨时 `sequence` 在 1–4 循环且 tick 递减，源码未证明不重叠，且破坏单调性。
- yitter `YitIdHelper` / `_SyncLock` 的 **static 单例**：多实例互相覆盖（方法论步骤 5 反模式）。
- Baidu `CachedUidGenerator` RingBuffer：秒级 13-bit 序列才需要借未来秒；毫秒 + `seqBits≥10` 时 `synchronized nextId` 即可达到 100 万/s。Cached 路径还跳过时间位耗尽检查。

### 2.2 架构：零依赖进程内库

```mermaid
flowchart LR
    App["Application"] -->|"nextId(namespace)"| API["IdGenerator"]
    API -->|"per-namespace lock"| Core["SnowflakeIdGenerator"]
    Core -->|"read"| Clock["java.time.Clock"]
    Core -->|"no IO"| Bits["IdLayout.encode"]
    Boot["Startup"] -->|"resolve"| Wid["WorkerIdProvider"]
    Boot -->|"load lastLogicalTime"| Guard["ClockGuard file default on"]
    Boot -->|"bind names to namespaceId"| Reg["NamespaceRegistry"]
    Wid -->|"manual / env / hostname"| Core
    Guard -->|"restore watermark"| Core
    Reg -->|"lookup or fail"| API
```

图中箭头：`nextId(namespace)` 为业务热路径；`read` 表示读取可注入时钟；`no IO` 表示编码纯内存；启动路径解析 WorkerId、默认加载水位、绑定业务名；热路径不访问 ClockGuard 文件。

交付物：一个 Maven 模块，运行时 **零第三方依赖**（日志用 JDK `System.Logger`）。测试允许 JUnit 5；可选 JMH 做 100 万/s 验收。

---

## 3. ID 空间（步骤 3）

### 3.1 默认位布局

有效位按 CosId `SnowflakeId.TOTAL_BIT = 63`、Baidu `BitsAllocator`「1-bit sign + 其余 = 64」处理：最高位恒 0，得到正 `long`。

```
 63        62 .................... 22  21 .... 18  17 ........ 10  9 ......... 0
[0 sign][        41-bit timestamp        ][ 4-bit ns ][  8-bit worker ][ 10-bit seq ]
```

装配公式（与 Baidu / CosId 相同的移位结构）：

```
id = ((logicalTime - epoch) << (nsBits + workerBits + seqBits))
   | (namespaceId << (workerBits + seqBits))
   | (workerId << seqBits)
   | sequence
```

| 字段 | 默认 bit | 容量 | 来源 |
|------|----------|------|------|
| sign | 1（恒 0） | 正 `long` | Leaf / Baidu / CosId |
| timestamp | 41 | `2^41` ms ≈ 69.7 年 | Twitter / Leaf / CosId 毫秒雪花 |
| namespaceId | 4 | 16 个业务 | 本设计为隔离引入（开源雪花普遍**没有**此字段） |
| workerId | 8 | 256 个进程 | 介于 yitter 默认 6 与 CosId 默认 10 之间 |
| sequence | 10 | 1024 / ms ≈ **104.86 万/s** | 由 Q1 反推：`2^10 × 1000 = 1_024_000` |

`com.learn.idgen.IdLayout` 必须可配置（抄 Baidu `com.baidu.fsg.uid.BitsAllocator`）：构造时断言 `1 + time + ns + worker + seq == 64`。`namespace`/`worker`/`sequence` 位宽 ≤ 31，以便 API 使用 `int` 且 `sequence + 1` 不溢出。epoch 必须为正，且 `epoch + maxDelta` 不得溢出 `long`（`Math.addExact`）。`encode(0,0,0,0)` 的位型是 `0`；`nextId()` 跳过该值，保证返回严格正 `long`。不要把 41/4/8/10 写死在位移魔法数里。

### 3.2 容量与备选切分

| 方案 | time / ns / worker / seq | 寿命 | 业务数 | 进程数 | 单进程峰值 |
|------|--------------------------|------|--------|--------|------------|
| **默认** | 41 / 4 / 8 / 10 | ~69.7 年 | 16 | 256 | 1.024M/s |
| 更多业务 | 41 / 6 / 6 / 10 | ~69.7 年 | 64 | 64 | 1.024M/s |
| 更多进程 | 41 / 2 / 10 / 10 | ~69.7 年 | 4 | 1024 | 1.024M/s |
| 更高突发 | 39 / 4 / 8 / 12 | ~17.4 年 | 16 | 256 | 4.096M/s |
| 秒级（不推荐） | 31 / 4 / 8 / 20 | ~68 年 | 16 | 256 | 1.049M/s |

默认选毫秒而非 Baidu 秒级：100 万/s 用 10-bit 序列即可，不必上 RingBuffer，排序粒度也更细。

**纪元：** `2024-01-01T00:00:00Z`（`1_704_067_200_000L`）。多机必须相同；换纪元等于换空间。decode 与文档必须写出该常量。

**时间位耗尽：** `logicalTime - epoch ≥ 2^timeBits` 时抛异常，禁止静默溢出侵入符号位（反例：Baidu `CachedUidGenerator` 不检查上限）。

### 3.3 业务命名空间

业务名（字符串）**不进入 ID**。进入 ID 的是启动时绑定的 `namespaceId ∈ [0, 2^namespaceBits)`。

```
order -> namespaceId=1
user  -> namespaceId=2
```

未知名字：**失败**（异常），禁止回落到共享空间。同一 `namespaceId` 绑定两个名字：启动失败。

这避免 CosId 的缺口：两个 named generator 共享 epoch+machineId+布局时数值域重叠。

---

## 4. 协调器 / WorkerId 契约（步骤 4）

本库**没有**运行时协调器。Worker 互斥是**部署契约**，与 yitter Java `IdGeneratorOptions.WorkerId`、CosId `ManualMachineIdDistributor` 相同。

### 4.1 WorkerId 解析（启动期）

```mermaid
flowchart TD
    S["IdGeneratorBootstrap"] --> P{"WorkerIdProvider"}
    P -->|"explicit config"| M["ManualWorkerIdProvider"]
    P -->|"LEARN_IDGEN_WORKER_ID"| E["EnvWorkerIdProvider"]
    P -->|"HOSTNAME suffix after last dash"| H["HostnameWorkerIdProvider"]
    M --> V{"workerId in 0..maxWorkerId?"}
    E --> V
    H --> V
    V -->|"no"| Fail["throw on startup"]
    V -->|"yes"| Bind["bind to all namespace generators"]
```

图中箭头：启动时选择一种 Provider；校验范围后绑定到该进程内所有业务生成器；越界则启动失败。

| 实现 | 行为 | 适用 |
|------|------|------|
| `ManualWorkerIdProvider` | 构造参数 | 单元测试、明确配置 |
| `EnvWorkerIdProvider` | 读 `LEARN_IDGEN_WORKER_ID` | VM / 容器 |
| `HostnameWorkerIdProvider` | 解析 `HOSTNAME` 最后一个 `-` 后的十进制（CosId `StatefulSetMachineIdDistributor.resolveMachineId`） | K8s StatefulSet |

**禁止：** 随机 worker（tsid-creator 未配置时的行为）。库无法在运行时检测「两个进程配了同一个 workerId」——这是 F4，只能写进运维文档与启动校验（范围、必填）。

同一进程内，所有业务共享同一个 `workerId`，靠 `namespaceId` 分区。不要为每个业务再分配 worker。

### 4.2 本地水位文件（Q6：默认开启）

不是协调器，只补 **重启 + 时钟回拨 / 借未来后立刻重启**（方法论 F7、步骤 6）。

采用审核建议的 **预租约（lease-ahead）**，而不是“先发号、后台再刷最后水位”：

- **默认开启**，构建时 `clockGuardEnabled(false)` 可关闭。
- 路径：`{user.home}/.learn-id-generator/v1.{workerId}.state`，并同时维护 `v1.{workerId}.state.bak`（测试可注入目录）。文件名仍按 worker 区分；**内容绑定布局**，不能只存裸上界。**目录必须由该应用独占写入**；不可信用户可写时，预置 `.state` / `.bak` / `.lock` 符号链接可能把读盘或文件锁指到目录外。已存在的上述路径若不是普通文件（含符号链接）则**启动失败**，不用 `Files.exists` 跟随链接、也不把链接当成缺失副本去自愈。
- 内容（v2 文本协议）：**第一行必须整行等于** magic `learn-idgen.clock-guard.v2`（禁止 `startsWith`，**不剥离 UTF-8 BOM**；带 `\uFEFF` 的首行视为不兼容）。随后字段集合必须恰好为 `epochMillis`、`timeBits`、`namespaceBits`、`workerBits`、`sequenceBits`、`workerId`、`exclusiveBound`。拒绝未知字段、重复字段。`exclusiveBound` 必须满足 `0 <= bound <= epoch + maxDelta + 1`。打开时若 **两个副本都不存在** 才视为首次启动并写入 identity（bound=0）。**至少一个副本可解析且身份匹配、上界在范围内** 则取最大合法上界恢复。若另一副本**缺失**、损坏、越界、落后或身份不匹配：记录日志（损坏为 `WARNING`，缺失/不一致为 `INFO`），并把两个副本重写成该上界（容灾模式，不得以单副本状态继续运行）。**存在副本但没有任何合法匹配记录** 才启动失败。不会把“替换中崩溃导致主文件缺失”当成首次启动。旧版单行 long 视为不兼容。
- 发号前若 `logicalTime >= bound`，必须 **同步** 把上界推进到 `logicalTime + lease` 并写盘成功，才允许发出该 ID。默认 `lease = 1s`（`clockGuardLease`，至少 1ms）。
- **热路径在租约未耗尽时仍无 IO。** 租约耗尽时的一次同步写盘发生在发号之前；写盘失败则抛异常，不发号、不静默降级。
- 启动恢复：从 `.state` 与 `.state.bak` 中取身份合法且上界最大的副本；`lastLogicalTime = bound - 1` 且 `sequence = maxSequence`，因此下一个 ID 的逻辑时间 ≥ 已持久化上界。崩溃只会浪费租约内未用完的时间，**不会**与已发出的 ID 重叠。
- **跨实例单调：** JVM 锁键为状态锁文件的真实路径（目录先 `createDirectories` 再 `Path.toRealPath()`），避免 junction/symlink 别名绕过进程内锁。再对 `v1.{workerId}.state.lock` 加 OS 文件锁，重新读取磁盘上界，写入 `max(disk, local, requested)`，临时文件带唯一后缀。`OverlappingFileLockException` **不得**降级为无锁写入，只能失败。同一 worker 的多个 Provider 不能把上界回退。
- 持久化顺序：先把**新**上界写入 `.bak` 并 `force`，再替换 `.state`。非原子 `Files.move` fallback 若在替换主文件时崩溃，重启从 `.bak` 恢复**并补齐** `.state`，而不是认领 bound=0 或以单副本继续。
- 持有该 worker 的 OS 文件锁后，删除匹配 `v1.{workerId}.state.<uuid>.tmp` 与 `v1.{workerId}.state.bak.<uuid>.tmp` 的残留临时文件（进程在 `force` 之后、`move` 之前崩溃留下的）。临时文件不参与恢复，也不当作水位。扫描或删除失败记录 `WARNING` 后继续启动（best-effort，不阻断）。
- JVM 锁表按路径引用计数：最后一个 `ClockGuard.close()` 移除条目，避免临时目录/动态 worker 泄漏。
- `com.learn.idgen.ClockGuard` 公共构造器校验 `0 <= workerId <= layout.maxWorkerId()`，避免写出 `v1.-1.state`。
- `com.learn.idgen.IdLayout` 要求 `epochMillis + maxDelta < Long.MAX_VALUE`，从而 exclusive bound 总能写成 `lastIssuable + 1`，避免「终点毫秒已用尽」与 `Long.MAX_VALUE` 无法区分、重启重复发终点 ID。
- 若 `logicalTime + lease` 会超过布局最大时间，只租约当前毫秒（`logicalTime + 1`），且不超过 `epoch + maxDelta + 1`，避免把水位写成布局寿命之外导致无法重启。
- **持久化边界：** 写临时文件后 `FileChannel.force(true)`，并尽量 fsync 目录。双副本覆盖进程崩溃（含非原子替换中断）；机器掉电仍取决于 OS/卷是否真正落盘，不声称掉电级硬保证。
- `nextId` 在校验或租约失败时**不提交**生成器状态；墙钟早于 epoch 的重复调用必须持续失败。
- **K8s emptyDir / 无持久盘：** Pod 重建后文件丢失，Guard 无效；需挂 volume 或接受与 yitter 相同的残差。关闭 Guard 时文档必须写明：重启 + 回拨不保证。
- `close()` 后 `nextId`（含调用方事先拿到的 `IdGenerator`）必须失败，避免“关闭后仍发号、重启撞号”。

目录为 null 或不可写则**启动失败**（库异常，不泄漏 NPE）。

```mermaid
flowchart TD
    Open["ClockGuard construct"] -->|"resolve directory"| Real["Path.toRealPath"]
    Real -->|"JVM lock key"| JvmLock["refcounted ReentrantLock"]
    JvmLock -->|"then"| OsLock["OS FileLock on lock file"]
    OsLock -->|"existing lock, state, or bak is not a regular file"| Fail["throw InvalidIdGeneratorConfigException"]
    OsLock -->|"sweep stale tmp; both replicas missing"| Claim["persist v2 identity to bak then state, exclusiveBound=0"]
    OsLock -->|"sweep stale tmp; any replica present"| Recover["load max valid bound from state and bak"]
    Recover -->|"no valid replica"| Fail["throw InvalidIdGeneratorConfigException"]
    Recover -->|"at least one valid replica"| Load["exclusiveUpperBound = max bound"]
    Load -->|"other replica missing, corrupt, behind, out of range, or identity mismatch"| Heal["log and rewrite both replicas"]
    Load -->|"both replicas valid and equal"| Ready["generator may nextId"]
    Heal --> Ready
    Claim --> Ready
    Persist["lease renew"] -->|"write new bound to bak first"| Primary["then replace state"]
    Primary -->|"crash before state replace"| Bak["restart recovers bak, not first start"]
    Overlap["OverlappingFileLockException"] -->|"never unlocked write"| Abort["throw IdGeneratorException"]
```

图中箭头：`resolve directory` 把 junction/symlink 归一到真实路径；`JVM lock key` 保证同 JVM 别名不会各拿一把锁；`then` 表示 JVM 锁之后才抢 OS 文件锁；`existing lock, state, or bak is not a regular file` 拒绝预置符号链接，避免读写或加锁逃出独占目录；`sweep stale tmp` 删除该 worker 在 force 之后、move 之前崩溃留下的 UUID 临时文件；`both replicas missing` 才是首次认领；`any replica present` 从主文件与 bak 取最大合法上界；`no valid replica` 表示存在文件但没有身份匹配且上界合法的副本则启动失败；`at least one valid replica` 用合法上界恢复；`other replica missing, corrupt, behind, out of range, or identity mismatch` 记录日志并重写双副本，不得以单副本或落后副本继续；`write new bound to bak first` 保证非原子替换主文件中断后仍能恢复；`never unlocked write` 表示重叠锁只能失败，不能回退上界。

---

## 5. 热路径（步骤 5）

### 5.1 规则

- `nextId` 指令序列内 **无 IO、无网络**。
- **每个 namespace 一把锁**，不是 yitter 那种 JVM 级 static 锁，也不是全业务一把锁。
- 原语：实例上的 `synchronized` 或 `ReentrantLock`。100 万/s 时锁开销远小于「等下一毫秒」；v1 不上 RingBuffer。
- 序列溢出：不 sleep 等墙钟，**逻辑时间 +1**（对齐 tsid-creator carry 与 yitter M1 drift，去掉 TurnBack）。

### 5.2 生成流程

```mermaid
flowchart TD
    Call["nextId(name)"] -->|"lookup"| Reg["NamespaceRegistry"]
    Reg -->|"unknown name"| Ex1["throw UnknownNamespaceException"]
    Reg -->|"hit"| G["SnowflakeIdGenerator.nextId"]
    G -->|"lock"| T["now = max(wallClock, lastLogicalTime)"]
    T -->|"now > last"| N["last = now; seq = 0"]
    T -->|"now == last"| S["seq++"]
    S -->|"seq <= maxSeq"| Enc["encode"]
    S -->|"seq overflow"| D["last++; seq = 0"]
    N --> Cap{"last - epoch < 2^timeBits"}
    D --> Cap
    Cap -->|"no"| Ex2["throw TimestampOverflowException"]
    Cap -->|"yes"| Enc
    Enc -->|"unlock"| Ret["return positive long"]
```

图中箭头：先按名字解析生成器；未知则失败；加锁后取 `max(墙钟, 上次逻辑时间)`；时间前进则序列归零，否则递增；溢出则逻辑时间进位；时间位耗尽拒绝；最后编码并返回。

新时间单元默认 `sequence = 0`。Leaf 新毫秒 `RANDOM.nextInt(100)` 用于打散分库热点，**不破坏唯一性**，v1 做成可选配置 `sequenceJitter`（默认 0，证明更简单）。

### 5.3 多业务并发

不同 namespace 的生成器并行发号。数值会交错，但因 `namespaceId` 位不同而不重复。单业务打满 100 万/s 时走该业务自己的锁与 10-bit 序列。

---

## 6. 时钟与重启协议（步骤 6）

可用性优先，但**发出的逻辑时间单调不减**（禁止 yitter TurnBack 那种变小的 ID）。

| 场景 | 行为 | 唯一性 | 可用性 |
|------|------|--------|--------|
| 同毫秒未满序列 | `seq++` | 是 | 是 |
| 同毫秒序列用尽 | `lastLogicalTime++`（借未来 1ms） | 是（本 worker） | 是，不阻塞 |
| 墙钟落后于逻辑时间（回拨或借未来未追上） | 继续用逻辑时间 | 是 | 是，不 sleep、不抛错 |
| 墙钟超前 | 跳到墙钟，`seq=0` | 是 | 是 |
| 进程重启，ClockGuard 有租约（默认） | 从已持久化 exclusive bound 继续 | 是（崩溃只浪费未用租约） | 若墙钟落后则继续借未来 |
| 进程重启，显式关闭 Guard | `lastLogicalTime = wall` | **回拨或借未来后立刻重启时不能证明** | 最高 |
| 时间位耗尽 | 抛 `TimestampOverflowException` | 是（不发号） | 发号停止，需换纪元或扩 timeBits |

**不采用的策略及原因：**

- 回拨拒绝（Baidu Default、yitter M2）：可用性差。
- 回拨 sleep（Leaf 5ms、CosId ClockSync 1ms/500ms）：把 STW/NTP 变成延迟尖刺；与「尽可能可用」不一致。短回拨在本设计中被逻辑时钟直接吞掉。
- TurnBack 预留序列（yitter M1）：ID 变小，且 1–4 循环未证明不重叠。

可注入 `java.time.Clock`，测试可人为回拨、跳跃、耗尽。

---

## 7. API、失败与观测（步骤 7）

### 7.1 对外 API（规划）

| 类型 | 职责 |
|------|------|
| `com.learn.idgen.IdGenerator` | `long nextId()`；绑定单一 namespace |
| `com.learn.idgen.IdGeneratorProvider` | `IdGenerator get(String name)`；`long nextId(String name)` |
| `com.learn.idgen.IdLayout` | 可配置位宽、epoch、encode/decode |
| `com.learn.idgen.IdComponents` | record：`timestamp`, `namespaceId`, `workerId`, `sequence` |
| `com.learn.idgen.LearnIdGenerators` | 工厂：校验配置、创建 provider |
| `com.learn.idgen.WorkerIdProvider` | sealed：Manual / Env / Hostname |
| `com.learn.idgen.ClockGuard` | 逻辑时间租约持久化（默认开启，同步续租） |

错误**全部走异常**，不占用 ID 空间（反例：Leaf 失败返回 `-1/-2/-3`，关闭功能时 `ZeroIDGen` 返回 `0`）。

### 7.2 失败模式对策（方法论第 8 节清单）

| ID | 本设计对策 |
|----|------------|
| F1 协调器不可用 | 无协调器，不适用 |
| F2 预取耗尽 | 无号段，不适用 |
| F3 CAS 活锁 | 不适用 |
| F4 Worker 冲突 | 禁止随机；启动范围校验；文档要求部署互斥；库内无法检测双进程同 ID |
| F5 Worker 耗尽 | 启动时 `workerId > max` 失败；不回收、不自增（无 Baidu `WORKER_NODE`） |
| F6 租约回收双发 | 无租约，不适用 |
| F7 时钟回拨 | 逻辑时间不回退；ClockGuard 默认开启（预租约） |
| F8 时间位耗尽 | 拒绝发号 + 可观测 |
| F9 号段浪费 | 崩溃会浪费未用完的租约区间；不回收 |
| F10–F12 CS/多库/鉴权 | 不适用（纯库） |
| F13 负错误码 | 禁止；只用异常 |
| F14 概率碰撞 | 不使用熵模型 |
| F15 `delta==0` | 不适用 |

### 7.3 观测

- `System.Logger` 记录：启动时的 layout/epoch/workerId/namespace 绑定、ClockGuard 恢复、时间位耗尽、刷盘失败。
- 计数（`LongAdder`，只读 API）：`generated`, `logicalStepForward`（借未来次数）, `clockBehind`（墙钟落后次数）。
- `parse(long)` / `IdLayout.decode` 为一等 API。

---

## 8. 验收（步骤 8）

针对第 2.1 节命题，而不是只测「10 万个 ID 放进 Set」。

| 用例 | 期望 |
|------|------|
| 单线程 / 多线程同 namespace | 无重复、全为正 `long` |
| 两 namespace 并行 | 无交叉重复；decode 的 namespaceId 正确 |
| 同毫秒打满 1024 | 下一 ID 的时间分量 +1（逻辑进位） |
| 注入 Clock 回拨 1ms / 5s | 仍发号；ID 不减小 |
| 注入 Clock 超过时间位 | 抛 `TimestampOverflowException` |
| workerId / namespaceId 越界 | 启动或绑定时失败 |
| 未知业务名 | `nextId` 抛错 |
| ClockGuard：持久化水位后把 Clock 拨回 | 从 `max(wall, persisted)` 继续，不与水位之前的序列空间重叠（在刷盘语义内） |
| 禁用 Guard + 回拨重启 | 文档标明不保证；测试只锁定「会发出可能冲突的时间分量」作为已知限制 |
| JMH 或吞吐测试 | 单 namespace、多线程，本机 ≥ 100 万/s（JDK 25） |

无法在单进程单测中证明「两个 JVM 配了同一 workerId 会重复」——会提供一个**故意同 worker** 的测试，断言**会**撞号，作为契约反例。

---

## 9. 模块与工程约定

```
learn-id-generator/
  pom.xml
  docs/design.md          (本文)
  src/main/java/com/learn/idgen/
  src/test/java/com/learn/idgen/
```

| 项 | 约定 |
|----|------|
| JDK | `C:\Users\SESA852393\AppData\Local\jdk-25.0.3`（release 25） |
| Maven | `C:\Users\SESA852393\apache-maven-3.9.16` + `C:\Users\SESA852393\Downloads\settings.xml` |
| 运行时依赖 | 无（原生 JDK：`Clock`、`ReentrantLock`/`synchronized`、`ConcurrentHashMap`、`System.Logger`、record、sealed） |
| 测试依赖 | JUnit 5；可选 JMH |
| 编码 | 源码与注释英文；本文档中文；Mermaid 英文 |

不实现：HTTP Server、Spring Boot Starter、Redis/ZK/DB、字符串 Crockford 编码、号段、RingBuffer。

---

## 10. 与开源实现的差异摘要

| 点 | 开源事实 | 本设计 |
|----|----------|--------|
| 业务隔离 | Leaf Snowflake 忽略 key；CosId 注册表不进 bit | `namespaceId` 进入 ID |
| Worker | yitter 外部传入；CosId 多种 Distributor；tsid 可随机 | 仅 Manual/Env/Hostname，禁止随机 |
| 时钟 | 拒绝 / 等待 / 漂移+TurnBack / 进位 | **只进位、不回退、不 sleep、不 TurnBack** |
| 重启水位 | CosId 文件存墙钟且 generate 不恢复；yitter/TSID 不持久化 | **默认**同步预租约逻辑时间上界；崩溃浪费未用租约，不回收 |
| 热路径锁 | yitter static；CosId/Baidu 实例 `synchronized` | **每 namespace 实例锁** |
| 加速器 | Baidu RingBuffer 借未来秒 | 毫秒序列已够 100 万/s，不上 RingBuffer |

---

## 11. 审核清单（对应方法论第 10 节）

| # | 问题 | 本设计回答 |
|---|------|------------|
| 1 | 硬保证还是概率？ | 硬保证，前提是 worker 部署互斥 |
| 2 | 正 `long`？ | 是，63 位有效 |
| 3 | 多业务独立还是共享？ | ID 内 namespace 分区，互斥而非独立连续号 |
| 4 | 热路径零 IO？ | 是 |
| 5 | 号段开闭？ | 无号段 |
| 6 | Worker 互斥如何证明？ | 部署契约 + 启动校验；无 fencing |
| 7 | 回拨 / 重启 + NTP？ | 逻辑不回退；ClockGuard 预租约 |
| 8 | 时间位耗尽？ | 拒绝 |
| 9 | 预取失败？ | 无 |
| 10 | 错误值占用 ID？ | 否 |
| 11 | 多副本协调器？ | 无 |
| 12 | 崩溃空洞？ | 接受（未用完的租约区间） |

---

决议已锁定。实现必须与本文第 3–8 节一致；若再改约束，先改本文再改代码。
