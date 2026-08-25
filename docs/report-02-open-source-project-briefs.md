# 报告 2：开源分布式 ID 项目简要技术报告

本文对九个本地仓库做源码级摘要。Java 类型一律使用全限定名。类图与流程图中的文字为英文。未在源码中出现的行为标为 **源码未实现**。

配套方法论见 [报告 1](./report-01-distributed-id-methodology.md)。

---

## 1. Meituan Leaf

**仓库：** `Leaf-master`  
**坐标：** `com.sankuai.inf.leaf:leaf-parent:1.0.1`，Java 1.7  
**形态：** CS 服务（`leaf-server` Spring Boot 1.5.18）+ 可嵌入内核（`leaf-core`）  
**算法：** Segment + Snowflake（开关默认均 `false`；关闭时 `com.sankuai.inf.leaf.common.ZeroIDGen` 恒返回 `id=0`）

### 1.1 Segment

不是位布局。MySQL 表 `leaf_alloc` 以 `biz_tag` 为主键，对 `max_id` 做 `UPDATE ... SET max_id = max_id + step`。`com.sankuai.inf.leaf.segment.dao.impl.IDAllocDaoImpl` 在同一 `SqlSession` 中先 UPDATE 再 SELECT 再 commit。进程内 `com.sankuai.inf.leaf.segment.model.SegmentBuffer` 持有两个 `Segment`，对 `[maxId-step, maxId)` 做 `AtomicLong.getAndIncrement()`。

动态步长：距上次更新 `< 15min` 则 step ×2，上限 `MAX_STEP=1_000_000`；过慢则 /2，不低于 DB 中的 `minStep`。空闲不足 `0.9 * step` 时 CAS `threadRunning` 异步预加载。双段都不可用时返回 `id=-3`。

### 1.2 Snowflake

```
[1 unused][41 ms][10 workerId][12 sequence]
id = ((timestamp - twepoch) << 22) | (workerId << 12) | sequence
twepoch = 1288834974657L
```

核心类：`com.sankuai.inf.leaf.snowflake.SnowflakeIDGenImpl`（`synchronized get`）、`com.sankuai.inf.leaf.snowflake.SnowflakeZookeeperHolder`。  
ZK 路径：`/snowflake/{leaf.name}/forever/{ip}:{port}-{seq}`，`PERSISTENT_SEQUENTIAL`。Worker 合法范围 `0..1023`。ZK 失败则读 `{tmpdir}/{leaf.name}/leafconf/{port}/workerID.properties`。

时钟：回拨 ≤5ms 则 `wait(offset<<1)`，仍落后返回 `-1`；>5ms 立即 `-3`。新毫秒 `sequence = RANDOM.nextInt(100)`。`get(String key)` **忽略 key**。  
`ClockGoBackException` 已定义但 **源码未 throw**。集群首次 `PATH_FOREVER` 不存在时 `workerID` 默认 0，并发启动可能冲突。

### 1.3 HTTP

`com.sankuai.inf.leaf.server.controller.LeafController`：

- `GET /api/segment/get/{key}`
- `GET /api/snowflake/get/{key}`

无客户端批量拉号段 API。

```mermaid
flowchart TB
    Client -->|"GET /api/segment/get/{key} or /api/snowflake/get/{key}"| LC["LeafController"]
    LC -->|"segment path"| SS["SegmentService"]
    LC -->|"snowflake path"| SF["SnowflakeService"]
    SS -->|"get(key)"| SEG["SegmentIDGenImpl"]
    SF -->|"get(key), key unused"| SN["SnowflakeIDGenImpl"]
    SEG -->|"UPDATE then SELECT"| MySQL["leaf_alloc"]
    SN -->|"init workerId"| ZK["ZooKeeper /snowflake/{name}/forever"]
```

箭头：HTTP 按路径选择生成器；Segment 向 MySQL 申请号段；Snowflake 向 ZK 申请 workerId（key 不参与 Snowflake 计算）。

---

## 2. Didi TinyID

**仓库：** `tinyid-master`  
**坐标：** `com.xiaoju.uemc.tinyid` `0.1.0-SNAPSHOT`，Java 1.7  
**形态：** CS。模块：`tinyid-base`（零第三方内核）、`tinyid-server`（Spring Boot 1.5.9）、`tinyid-client`（`HttpURLConnection`）  
**算法：** 仅号段。**源码无** Snowflake / workerId。

### 2.1 号段语义

`com.xiaoju.uemc.tinyid.base.entity.SegmentId` 注释：`nextId` 区间为 `(currentId, maxId]`。  
DB CAS（`com.xiaoju.uemc.tinyid.server.dao.impl.TinyIdInfoDAOImpl`）：

```sql
update tiny_id_info
set max_id= ?, update_time=now(), version=version+1
where id=? and max_id=? and version=? and biz_type=?
```

`com.xiaoju.uemc.tinyid.server.service.impl.DbSegmentIdServiceImpl`：`@Transactional(isolation = READ_COMMITTED)`，最多 `RETRY=3`。类注释写明：默认 `REPEATABLE_READ` 会导致重试读不到已提交 version。  
`delta` / `remainder` 支持等差序列（样例 `test_odd` 发奇数）。`LOADING_PERCENT=20`。

### 2.2 双缓冲

`com.xiaoju.uemc.tinyid.base.generator.impl.CachedIdGenerator`：`current` / `next`。`OVER` 丢弃该 id 并换段；`LOADING` 返回 id 并异步预加载。进程内发号无锁，靠 `AtomicLong.addAndGet(delta)`。

### 2.3 协议与鉴权

Context `/tinyid`，控制器 `com.xiaoju.uemc.tinyid.server.controller.IdContronller`（类名即此拼写）：

| 路径 | 作用 |
|------|------|
| `/id/nextId` | Server 进程内发号，JSON |
| `/id/nextIdSimple` | 纯文本 id 列表 |
| `/id/nextSegmentId` | JSON 号段 |
| `/id/nextSegmentIdSimple` | CSV：`currentId,loadingId,maxId,delta,remainder` |

Client 只调用 `nextSegmentIdSimple`。Token 表 `tiny_id_token`，内存 `token → Set<bizType>`，cron 每分钟全表刷新。`batch.size.max=100000` 仅约束 Server 的 `nextId`。多 server 时 `Random.nextInt` **只选一次，失败不换节点**。`DynamicDataSource` **随机**选库。

```mermaid
flowchart LR
    TinyId["TinyId.nextId"] -->|"get generator"| Cache["CachedIdGenerator"]
    Cache -->|"increment"| Seg["SegmentId"]
    Cache -->|"preload or empty"| Http["HttpSegmentIdServiceImpl"]
    Http -->|"POST nextSegmentIdSimple"| Ctrl["IdContronller"]
    Ctrl -->|"canVisit"| Token["TinyIdTokenServiceImpl"]
    Ctrl -->|"allocate"| Db["DbSegmentIdServiceImpl"]
    Db -->|"query plus version CAS"| Tbl["tiny_id_info"]
```

箭头：Client 本地发号，仅在缓冲不足时 POST 拉号段；Server 先鉴权再 CAS 更新 `tiny_id_info`。

---

## 3. Baidu uid-generator

**仓库：** `uid-generator-master`  
**坐标：** `com.baidu.fsg:uid-generator:1.0.0-SNAPSHOT`，Java 1.8 JAR  
**形态：** 嵌入式类库，无 HTTP Server。Worker 分配依赖 DB。  
**算法：** 秒级 Snowflake 变体 + 可选 RingBuffer 预生成。

### 3.1 位布局

`com.baidu.fsg.uid.BitsAllocator`：`sign(1) | timeBits | workerBits | seqBits`，总和必须为 64。  
`com.baidu.fsg.uid.impl.DefaultUidGenerator` 默认：`timeBits=28`，`workerBits=22`，`seqBits=13`，`epochStr=2016-05-20`。  
编码：`(deltaSeconds << (worker+seq)) | (workerId << seq) | sequence`。  
默认寿命约 8.7 年（类注释至 `2024-11-20 21:24:16`）；worker 上限 `2^22-1`；同一秒最多 8192 个号。

### 3.2 两种生成器

| 类 | 行为 |
|----|------|
| `com.baidu.fsg.uid.impl.DefaultUidGenerator` | `synchronized nextId()`；墙钟秒；回拨拒绝；sequence 用尽忙等下一秒；新秒 sequence=0 |
| `com.baidu.fsg.uid.impl.CachedUidGenerator` | `ringBuffer.take()`；`lastSecond.incrementAndGet()` **向未来借秒**；不走回拨与时间位耗尽检查 |

RingBuffer：`bufferSize = (maxSequence+1) << boostPower`，默认 `8192<<3=65536`，`DEFAULT_PADDING_PERCENT=50`。put 满默认丢弃打日志；take 空抛 `RuntimeException`，由 `getUID()` 包成 `UidGenerateException`。`CachedUidGenerator` **无** `setPaddingFactor` setter。

### 3.3 Worker

`com.baidu.fsg.uid.worker.DisposableWorkerIdAssigner.assignWorkerId()`：每次启动 `INSERT WORKER_NODE`，返回 AUTO_INCREMENT。Docker 用 `JPAAS_*` 环境变量。`getWorkerNodeByHostPort` 在 Mapper 中存在但 **Java 从未调用**。不回收 workerId。

```mermaid
flowchart TD
    App -->|"getUID()"| UG["UidGenerator"]
    UG --> DUG["DefaultUidGenerator.nextId synchronized"]
    UG --> CUG["CachedUidGenerator.take RingBuffer"]
    DUG -->|"allocate bits"| BA["BitsAllocator"]
    DUG -->|"assignWorkerId once"| DW["DisposableWorkerIdAssigner"]
    DW -->|"INSERT"| WN["WORKER_NODE"]
    CUG -->|"asyncPadding when below threshold"| BPE["BufferPaddingExecutor"]
    BPE -->|"provide maxSequence+1 UIDs per logical second"| CUG
```

箭头：业务调用 `getUID`；Default 路径同步拼装并在启动时 INSERT worker；Cached 路径从环中取号，水位不足时填充线程按逻辑秒批量 `allocate`。

---

## 4. Ahoo-Wang CosId

**仓库：** `CosId-main`，版本 `3.2.1`，Java 17  
**形态：** 嵌入式多模块库；算法全在 `cosid-core`；Redis/JDBC/ZK/Mongo/Proxy 只做 MachineId 与号段协调。可选 `cosid-proxy-server`。

### 4.1 算法矩阵

| 算法 | 输出 | 核心类型 |
|------|------|----------|
| 毫秒 Snowflake | `long` | `me.ahoo.cosid.snowflake.MillisecondSnowflakeId`（41/10/12，epoch `1577203200000L`） |
| 秒 Snowflake | `long` | `me.ahoo.cosid.snowflake.SecondSnowflakeId`（31/10/22） |
| JS 安全 Snowflake | `long` ≤53 bit | `me.ahoo.cosid.snowflake.SafeJavaScriptSnowflakeId` |
| 单号段 | `long` | `me.ahoo.cosid.segment.DefaultSegmentId` |
| 号段链预取 | `long` | `me.ahoo.cosid.segment.SegmentChainId`（默认 `safeDistance=2`） |
| CosId Radix62/36 | **仅 String** | `me.ahoo.cosid.cosid.Radix62CosIdGenerator` 等；状态 44+20+16=80 bit；`generate()` 抛 `UnsupportedOperationException` |
| Friendly | String | `yyyyMMddHHmmssSSS-machineId-sequence` |
| Uncertainty（`@Beta`） | `long` | 原 ID 左移后 OR 随机低位，**可能碰撞** |

`SnowflakeId.TOTAL_BIT = 63`。装配：`(timestamp-epoch) << (seq+machine) | machineId << seq | sequence`。时间前进且 `sequence >= sequenceResetThreshold` 时置 0 再 +1，用于打散。

### 4.2 MachineId

`me.ahoo.cosid.machine.AbstractMachineIdDistributor.distribute`：本地 `~/.cosid-machine-state` → 未命中则 `distributeRemote` → 远程 lastTimestamp 超前则时钟对齐。  
类型：`MANUAL`（默认）、`STATEFUL_SET`（解析 `HOSTNAME`）、`JDBC`（表 `cosid_machine`）、`REDIS`（Lua）、`ZOOKEEPER`、`MONGO`、`PROXY`。  
`DefaultMachineIdGuarder` 每 1 分钟 `guard()`，默认 `safeGuardDuration=5min`。`MachineIdLostException` **只在 guard 时抛出，生成路径不检查 lease**。

### 4.3 时钟

`me.ahoo.cosid.snowflake.ClockSyncSnowflakeId` 捕获 `ClockBackwardsException` 后，`DefaultClockBackwardsSynchronizer`：≤1ms spin，≤500ms sleep，>500ms `ClockTooManyBackwardsException`，然后 **再 generate 一次**。

### 4.4 号段协调

| 后端 | 原子操作 |
|------|----------|
| Redis | `INCRBY cosid:{ns.name}.adder step` |
| JDBC | 同事务 `update cosid set last_max_id=last_max_id+?` 再 select（表 `cosid`） |
| ZK | `DistributedAtomicLong.add(step)` |
| Mongo | `findOneAndUpdate` `$inc` |

`SegmentChainId` 后台 `PrefetchWorkerExecutorService` 默认 1s 预取；饥饿 5s 内 `prefetchDistance` ×2，上限 `100_000_000`。

```mermaid
flowchart TB
    subgraph Core["cosid-core"]
        CSS["ClockSyncSnowflakeId"] -->|"wraps"| SF["AbstractSnowflakeId"]
        CSC["ClockSyncCosIdGenerator"] -->|"wraps"| CG["RadixCosIdGenerator"]
        SC["SegmentChainId"] -->|"allocates"| DIST["IdSegmentDistributor"]
        GDR["GuardDistribute"] -->|"uses"| MID["MachineIdDistributor"]
        GDR -->|"heartbeats via"| GRD["DefaultMachineIdGuarder"]
    end
    CSS -->|"uses"| CBS["ClockBackwardsSynchronizer"]
    SF -->|"machineId from"| GDR
    CG -->|"machineId from"| GDR
    MID -->|"local file then remote"| Back["Redis / JDBC / ZK / Mongo / Proxy / K8s / Manual"]
    DIST -->|"nextMaxId"| Back
```

箭头：`wraps` 为装饰器；`uses` / `machineId from` 为依赖；`allocates` / `nextMaxId` 为向协调器申请；`heartbeats via` 为定时 guard；`local file then remote` 为 MachineId 分配顺序。

---

## 5. yitter IdGenerator

**仓库：** `IdGenerator-master`  
**Java 坐标：** `com.github.yitter:yitter-idgenerator` `1.0.7-SNAPSHOT`  
**形态：** 零依赖客户端。多语言实现同一套漂移算法；本文以 Java 为准。

### 5.1 布局

ID **不含** Method 位。`Method` 只选算法。默认 `WorkerIdBitLength=6`、`SeqBitLength=6`，`BaseTime=1582136402000L`：

```
id = (useTimeTick << (workerBits+seqBits)) + (WorkerId << seqBits) + sequence
```

`MinSeqNumber=5`：每毫秒序列 0–4 为保留位（1–4 给回拨，0 给手工）。Java **不生成** sequence=0。

### 5.2 两种算法

| Method | 类 | 溢出 | 回拨 |
|--------|----|------|------|
| 1（默认） | `com.github.yitter.core.SnowWorkerM1` | 逻辑 `_LastTimeTick++` 漂移，累计达 `TopOverCostCount=2000` 才 `sleep(1)` 等墙钟 | 用 `_TurnBackIndex` 循环 1–4，且 `_TurnBackTimeTick--`；不抛异常 |
| 2 | `com.github.yitter.core.SnowWorkerM2` | 等下一毫秒 | `throw IdGeneratorException` |

入口：`com.github.yitter.idgen.YitIdHelper.nextId()` → `DefaultIdGenerator.newLong()`。Method=1 构造时 `Thread.sleep(500)`（Go 同源实现是 500µs）。`_SnowWorker` 与 `_SyncLock` 均为 **static**。

### 5.3 WorkerId

Java：**仅外部传入** `IdGeneratorOptions.WorkerId`。  
AutoRegister 在 Go `Go/regworkerid`：Redis `INCR IdGen:WorkerId:Index`，键 `IdGen:WorkerId:Value:{id}="Y"`，TTL 默认 15s，后台续租。Java 包 **不包含** 该逻辑。

```mermaid
flowchart TD
    Y["YitIdHelper.nextId"] -->|"delegates"| D["DefaultIdGenerator.newLong"]
    D -->|"delegates"| M["SnowWorkerM1.nextId static lock"]
    M -->|"over-cost state"| OC["NextOverCostId: drift LastTimeTick"]
    M -->|"normal"| N["NextNormalId"]
    N -->|"wall < last"| TB["CalcTurnBackId seq=TurnBackIndex 1..4"]
    N -->|"same tick seq overflow"| DR["LastTimeTick++; MinSeqNumber; over-cost"]
    N -->|"new tick"| AL["align wall; CalcId"]
    OC --> CALC["id = tick<<shift + worker<<seqBits + seq"]
    TB --> CALC
    DR --> CALC
    AL --> CALC
```

箭头：`delegates` 为直接调用；其余为状态分支。漂移把逻辑时间向前推；回拨走保留序列并使 tick 递减。

---

## 6. f4b6a3 tsid-creator

**仓库：** `tsid-creator-master`  
**坐标：** `com.github.f4b6a3:tsid-creator:5.2.7-SNAPSHOT`，Java 8，运行时零依赖  
**ID：** 64-bit TSID，Crockford Base32 **13** 字符

### 布局与生成

`com.github.f4b6a3.tsid.Tsid`：`RANDOM_BITS=22`，`TSID_BYTES=8`，`TSID_EPOCH=2020-01-01T00:00:00Z`。时间 42 bit。  
`com.github.f4b6a3.tsid.TsidFactory` 把 22 位切成 node + counter。默认 `NODE_BITS_1024=10`（每毫秒 4096 ID）。`nodeBits` 范围 `[0,20]`。

工厂路径**始终单调**：同 ms 则 `counter++`；溢出进位到时间（允许超前墙钟）；新 ms 用 `SecureRandom` 重置 counter。Node 来自系统属性 `tsidcreator.node` / 环境变量 `TSIDCREATOR_NODE`；未配置则随机 node（可能碰撞）。  
`Tsid.fast()`：22 位全当 `AtomicInteger` 计数器，忽略 node，多进程会撞号。

```mermaid
flowchart TD
    C["TsidCreator.getTsid"] -->|"singleton factory"| F["TsidFactory.create ReentrantLock"]
    F --> T["getTime"]
    T -->|"time <= lastTime"| INC["counter++; carry into time"]
    T -->|"time > lastTime"| RND["counter = SecureRandom"]
    INC --> P["Tsid(time<<22 | node<<counterBits | counter)"]
    RND --> P
```

箭头：门面委托单例工厂；加锁读时钟后，未前进则递增（溢出进时间），前进则随机重置计数；最后按 42+node+counter 打包。

---

## 7. f4b6a3 ulid-creator

**仓库：** `ulid-creator-master`  
**坐标：** `com.github.f4b6a3:ulid-creator:5.2.5-SNAPSHOT`，Java 8，零依赖  
**ID：** 128-bit ULID（16 字节 / Crockford **26** 字符）

`com.github.f4b6a3.ulid.Ulid`：`TIME_BYTES=6`（48-bit Unix ms）+ `RANDOM_BYTES=10`（80 bit）。无自定义 epoch，无 node。

| API | 语义 |
|-----|------|
| `UlidCreator.getUlid()` | 非单调：每次重抽 80-bit（默认 `SecureRandom`） |
| `UlidCreator.getMonotonicUlid()` | 同 ms 或回拨 ≤ `CLOCK_DRIFT_TOLERANCE=10_000` ms 时 `increment()` |
| `UlidCreator.getHashUlid(time, bytes)` | 随机区 = SHA-256 前 10 字节 |
| `Ulid.fast()` | `ThreadLocalRandom`，非 CSPRNG |

80-bit 递增溢出时推进时间分量，不按部分 ULID 规范抛错。非单调模式在时钟回拨时会产出更小 ID，仅靠 80-bit 随机防撞。

```mermaid
flowchart TD
    U["UlidCreator.getUlid / getMonotonicUlid"] -->|"lock"| F["UlidFactory"]
    F -->|"non-monotonic"| NR["new 80-bit random at current ms"]
    F -->|"monotonic"| M{"in 10s drift window?"}
    M -->|"yes"| INC["lastUlid.increment"]
    M -->|"no"| RR["new random at current time"]
```

箭头：工厂加锁后按模式分支；单调模式在 10 秒窗内对上次 ID 加一，窗外重新采样。

---

## 8. oklog/ulid

**仓库：** `ulid-main`  
**模块：** `github.com/oklog/ulid/v2`，Go。库包仅标准库（`pborman/getopt` 只用于 `cmd/ulid`）。

`type ULID [16]byte`：字节 0–5 为 48-bit Unix **毫秒**（无自定义 epoch），字节 6–15 为 80-bit 熵。文本 `Encoding = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"`，26 字符（源码称 non-standard base 32，字母表即 Crockford，但未出现该词）。首字符 `> '7'` → `ErrOverflow`。

`DefaultEntropy()`：`math/rand`（**非** `crypto/rand`）+ `Monotonic` + `LockedMonotonicReader`。同毫秒对 80-bit `uint80` 加上 `[1, inc)` 的随机增量；溢出 `ErrMonotonicOverflow`。`Make()` 走该默认熵。无 NTP/回拨处理；时钟回跳会重置单调状态，字典序可能倒退。源码 **无** 碰撞概率公式。

```mermaid
flowchart TD
    A["Make / New"] --> B["SetTime: 48-bit Unix ms into bytes 0-5"]
    B --> C{"entropy"}
    C -->|"io.Reader"| D["ReadFull 10 bytes"]
    C -->|"MonotonicReader"| E["same ms: uint80.Add random inc; else ReadFull"]
    D --> U["ULID 16 bytes"]
    E --> U
    U --> T["26-char Encoding alphabet"]
```

箭头：先写时间再填熵；单调读取器在同一毫秒递增 80-bit，否则重新采样；最后编成 26 字符。

---

## 9. segmentio/ksuid

**仓库：** `ksuid-master`  
**模块：** `github.com/segmentio/ksuid`，Go，`go.mod` 无第三方 require。

20 字节：`00-03` 为 `uint32` BE 秒时间戳，相对 `epochStamp = 1400000000`；`04-19` 为 16 字节 payload。文本 Base62，**27** 字符，字母表 `0-9A-Za-z`。注释称从 2017 年 3 月起约 136 年。

`NewRandomWithTime`：全局 `rander = crypto/rand.Reader`，`randMutex` 下读 16 字节。 **没有** ULID 式同秒单调熵。可选 `Sequence`：保留 seed 前 18 字节，末 2 字节写 `uint16`，每 seed 最多 65536 个。`Next`/`Prev` 把 payload 当 `uint128` ±1，是字典序邻居而非生成器。无回拨处理。源码 **无** 碰撞概率公式。

```mermaid
flowchart TD
    N["NewRandom"] --> T["NewRandomWithTime(time.Now)"]
    T --> L["Lock; ReadAtLeast 16 bytes from crypto/rand"]
    L --> P["ts = uint32(unix - 1400000000); bytes 0-3 BE plus payload"]
    P --> E["fastEncodeBase62 27 chars"]
```

箭头：加锁读取加密随机 payload，写入自定义纪元秒，再编码为 27 字符 Base62。

---

## 10. 总结：技术共同点与特色差异

### 10.1 共同点

九个项目目标同为“在分布式环境下给出标识”，但实现分叉很大。仍然稳定复现的结构如下。

**1. 热路径必须是进程内递增。**  
Leaf/TinyID/CosId 的号段、所有 Snowflake、TSID 工厂、单调 ULID，都把“下一个 ID”做成内存操作。网络只出现在：申请号段、分配 worker、或根本不出现（零依赖库）。

**2. 唯一性都能还原成三种构造之一。**

| 构造 | 项目 |
|------|------|
| 互斥区间 | Leaf Segment、TinyID、CosId Segment |
| 互斥分区 + 本地 `(time, seq)` | Leaf Snowflake、uid-generator、CosId Snowflake/CosId 字符串、yitter、tsid-creator（配置了互斥 node） |
| 大熵 | ulid-creator、oklog/ulid、ksuid、未配置 node 的 TSID |

**3. 协调器原语高度同构。**  
号段都是“原子加 step，返回新上界”。差别只在原语：InnoDB 行锁 UPDATE（Leaf、CosId JDBC）、version CAS（TinyID）、`INCRBY`（CosId Redis）、`DistributedAtomicLong`（CosId ZK）。Worker 分配同样是“在有限整数集合里取出互斥元”。

**4. 预取是号段家族的标配。**  
双槽（Leaf、TinyID）或链表（CosId Chain）都在消耗到阈值后异步加载，用 CAS/flag 保证同一缓冲只有一个加载者。没有预取的号段实现（CosId `DefaultSegmentId`）会在换段时 `synchronized` 打到协调器。

**5. 时间类 ID 都把最高有效位当时间，低位当机器/序列或熵，并保持字典序/数值序与时间正相关。**  
Crockford-32 与 Base62 的选择不同，但编码都是为了**可排序字符串**。64-bit 实现都避免把符号位置 1，以便当正 `long` 主键。

**6. 进程崩溃一律选择浪费，不回收。**  
号段剩余、RingBuffer 里未 take 的 UID、漂移借走的未来毫秒，都不会还回全局空间。这是用空洞换唯一性证明。

**7. 业务隔离是号段的一等概念，不是 Snowflake 的。**  
`biz_tag` / `biz_type` / CosId `name` 各占一行（或一个 Redis key）。Leaf Snowflake 与多数 Snowflake 库是全局一个时间线。

**8. 时钟回拨被当作必须分支的故障，而不是“NTP 保证不会发生”。**  
即使策略不同（拒绝、等待、漂移、保留序列、10s 窗），源码里都有显式分支。纯熵类库（非单调 ULID、KSUID）则把回拨后果交给碰撞概率。

```mermaid
flowchart TB
    subgraph Shared["Shared structure across all nine"]
        HP["In-process increment on the hot path"]
        UQ["Uniqueness = range XOR partition XOR entropy"]
        CL["Clock policy is explicit if time bits exist"]
        WASTE["Crash implies holes, never reclaim"]
    end
    HP -->|"enables"| QPS["High QPS without per-ID RPC"]
    UQ -->|"requires"| COORD["Coordinator or WorkerId contract or wide random"]
    CL -->|"protects"| UQ
    WASTE -->|"protects"| UQ
```

箭头：`enables` 表示热路径设计带来的能力；`requires` 表示唯一性模型对外部契约的要求；`protects` 表示时钟策略与“不回收”都是在保护唯一性命题。

---

### 10.2 特色差异

下面按设计轴对比，而不是重复各节细节。

#### A. 交付形态

| | CS 中心服务 | 嵌入式 + 基础设施 | 零依赖库 |
|--|-------------|-------------------|----------|
| 项目 | Leaf、TinyID | uid-generator、CosId | yitter、TSID、两个 ULID、KSUID |
| 多语言 | HTTP 即可 | 基本绑 Java | yitter 多语言；ULID/KSUID 有语言生态 |
| 运维 | 要保 ID 服务 | 每个应用连 DB/Redis | 无中间件；Worker 变部署问题 |

TinyID 把号段下放到 client，Leaf Segment 的双缓冲留在 server：同为 CS 号段，**缓存放哪** 决定中心 QPS。CosId 用同一套核心算法同时提供嵌入式与 Proxy，是三种形态里覆盖面最宽的。

#### B. 算法覆盖

| 项目 | 号段 | Snowflake 系 | 字符串/128-bit |
|------|------|--------------|----------------|
| Leaf | 有 | 毫秒 41+10+12 | 无 |
| TinyID | 有（含 delta/remainder） | 无 | 无 |
| uid-generator | 无 | 秒级 28+22+13 + RingBuffer | 无 |
| CosId | 有（含 Chain/分组） | 毫秒/秒/JS-safe | Radix62/36/Friendly |
| yitter | 无 | 可配 bit + 漂移 Method=1 | 无 |
| tsid-creator | 无 | 42+22（node+counter） | Crockford 13 字符视图 |
| ulid-creator | 无 | 无 | 128-bit ULID + Hash |
| oklog/ulid | 无 | 无 | 128-bit ULID |
| ksuid | 无 | 无 | 160-bit KSUID |

CosId 是唯一在同一产品里同时做号段、Snowflake、自定义长字符串、多种 MachineId 后端的项目。TinyID 是唯一把“奇数序列”做成一等配置的号段实现。yitter 是唯一把**逻辑时间漂移**和**回拨保留序列**写成默认算法的 Snowflake。

#### C. Worker / Node 互斥的强度

从强到弱（就源码能证明的程度）：

1. **CosId 租约 + 心跳 + 可回收**（仍有 generate 不检查 lease 的缺口）
2. **TinyID / Leaf 号段行锁或 CAS**（不分配 worker，互斥在 `max_id`）
3. **uid-generator 一次性 AUTO_INCREMENT**（互斥强，但不回收，位数会被发布次数耗尽）
4. **Leaf ZK 顺序节点 + 本地文件**（有首次并发 worker=0、ZK 宕重启跳过时钟校验等缺口）
5. **yitter Go Redis 租约**（Java 无）；**TSID 配置 node**（正确配置则强）
6. **yitter Java / CosId Manual / TSID 随机 node**（库不证明互斥）
7. **ULID / KSUID**（不证明，靠位宽）

#### D. 时钟策略光谱

| 策略 | 项目 |
|------|------|
| 拒绝 | uid-generator Default；yitter M2；CosId 未包装 ClockSync 时 |
| 短等长拒 | Leaf ≤5ms 等、>5ms 拒；CosId ClockSync 1ms/500ms |
| 逻辑时间只增（借未来） | yitter M1 漂移；tsid-creator carry；uid-generator Cached |
| 回拨仍发更小 ID | yitter M1 TurnBack 1–4 |
| 小窗内保持单调 | ulid-creator 10s |
| 无策略 | 非单调 ULID；KSUID；号段（不靠时钟唯一） |

同一“Snowflake”标签下，Baidu Default 与 yitter M1 的可用性/单调性契约几乎相反：前者回拨即停，后者回拨仍发号且 ID 变小。

#### E. 性能结构

| 结构 | 项目 | 特点 |
|------|------|------|
| 双槽 Segment | Leaf、TinyID | 实现简单；Leaf 还有动态 step |
| 号段链表 + 自适应距离 | CosId `SegmentChainId` | 饥饿加倍、空闲减半 |
| RingBuffer 预生成 | uid-generator Cached | 吞吐最高之一；借未来秒；满则丢 |
| `synchronized` / 静态锁 | Leaf Snowflake、yitter、CosId AbstractSnowflake | 实现直接；yitter 静态锁跨实例有隐患 |
| 无锁 take | Baidu RingBuffer cursor CAS | 与填充线程的 put synchronized 配对 |
| 工厂 ReentrantLock | TSID / ulid-creator | 每节点一个工厂 |

#### F. ID 形态与生态约束

| 约束 | 谁认真对待了 |
|------|----------------|
| 正 `long` 主键 | 所有 64-bit 实现 |
| JS 53-bit | **仅 CosId** `SafeJavaScriptSnowflakeId` |
| 突破 64-bit 仍带机器号 | CosId 80-bit Radix 字符串 |
| 与 UUID 同存储宽 | 两个 ULID |
| 更宽随机、更粗时间 | KSUID 秒 + 128-bit |
| 可读时间 | CosId Friendly / Snowflake Friendly 字符串 |
| 短数字 ID | yitter 默认 6+6，强调“短” |

#### G. 安全与多租户

只有 TinyID 在 CS API 上做了 token↔bizType 授权。Leaf 的 HTTP 取号 **源码无鉴权**。零依赖库把安全完全交给调用方（谁能调用谁就能发号）。号段连续 ID 可枚举；ULID/KSUID 的熵使枚举成本上升；Snowflake 可反解析出时间和机器（Leaf 还提供 `/decodeSnowflakeId`）。

#### H. 源码可见的实现缺口（差异的一部分）

这些不是“文档没写”，而是代码路径已经存在或缺失：

| 缺口 | 项目 |
|------|------|
| 功能关闭返回 `id=0` | Leaf `ZeroIDGen` |
| ZK 首次并发可能共用 worker 0 | Leaf |
| ZK 宕机重启不做 lastTime 校验 | Leaf |
| `ClockGoBackException` 从未抛出 | Leaf |
| 多数据源随机选库 | TinyID |
| Client 无 failover | TinyID |
| `getWorkerNodeByHostPort` 无调用方 | uid-generator |
| Cached 不检查时间位耗尽 | uid-generator |
| 无 `setPaddingFactor` | uid-generator Cached |
| MachineId 丢失不阻断 generate | CosId |
| Java WorkerId 无自动注册；static 全局 worker | yitter |
| M1 第 5 次回拨循环使用 index 1 | yitter |
| 默认随机 node | tsid-creator |
| 默认熵为 `math/rand` | oklog/ulid |
| 无同秒单调生成器 | ksuid（仅有 16-bit `Sequence`） |

---

### 10.3 对照总表

| 项目 | 语言 | 形态 | 唯一性模型 | 默认 ID | 协调存储 | 时钟 | 预取 |
|------|------|------|------------|---------|----------|------|------|
| Leaf | Java | CS | 号段行锁 / ZK worker | `long` | MySQL、ZK | 5ms 阈值 | 双槽 90% |
| TinyID | Java | CS+Client | version CAS 号段 | `long` | MySQL | 不用于唯一 | 双槽 20% |
| uid-generator | Java | 嵌入 | DB 自增 worker | `long` 秒级 | MySQL | Default 拒绝；Cached 借未来 | RingBuffer |
| CosId | Java | 嵌入(+Proxy) | 多种 Distributor | `long` 或 String | Redis/JDBC/ZK/Mongo | ClockSync 1/500ms | SegmentChain |
| yitter | 多语言 | 零依赖 | 外部 WorkerId | `long` | Java 无；Go Redis | M1 漂移+回拨；M2 拒绝 | 无 |
| tsid-creator | Java | 零依赖 | 互斥 node（若配置） | 64-bit TSID | 无 | 不回退，进位 | 无（工厂内 counter） |
| ulid-creator | Java | 零依赖 | 80-bit 熵 | 128-bit | 无 | 单调模式 10s 窗 | 无 |
| oklog/ulid | Go | 零依赖 | 80-bit 熵 | 128-bit | 无 | 无回拨逻辑 | 进程内单调熵 |
| ksuid | Go | 零依赖 | 128-bit payload | 160-bit | 无 | 无回拨逻辑 | 无 |

---

### 10.4 一句话画像

- **Leaf**：中心服务同时给号段和经典毫秒雪花；号段工程完整（动态 step、双缓冲），雪花的 worker 与首次启动有源码级缺口。
- **TinyID**：把号段协议做到可下放到 client，并用乐观锁+`READ_COMMITTED` 写清了 MySQL 重试陷阱；没有时间类算法。
- **uid-generator**：把雪花改成“短寿命、海量 worker、秒级”，再用 RingBuffer 把秒内 8192 个号预生成出来。
- **CosId**：同一套接口覆盖号段链、多种雪花、80-bit 字符串和多种 MachineId 后端，是完整度最高的嵌入式方案。
- **yitter**：零依赖雪花，用漂移换回拨可用性，把 WorkerId 彻底推给部署（Java）或 Redis 租约（Go）。
- **tsid-creator**：把雪花压进 64-bit 并默认单调，用可配 node bits 在“机器数”和“每毫秒容量”之间滑动。
- **ulid-creator / oklog/ulid**：同一 48+80 布局的两种实现；Java 库区分非单调/单调/Hash，Go 库默认单调且默认 RNG 更弱。
- **ksuid**：用更粗的秒时间戳换 128-bit `crypto/rand` payload，编码走 Base62 而不是 Crockford。

若只记住差异中的一条： **号段用数据库线性化换业务隔离与无时钟依赖；雪花用 worker 互斥换时间序 long；ULID/KSUID 用位宽换零运维。** 其余特色都是在这三条主轴上叠加预取、租约、漂移和编码。
