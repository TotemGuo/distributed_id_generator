**复审发现**

1. **严重：多个 Provider 共享同一 worker 状态文件时，上界可回退并产生重复 ID**

   `ClockGuard.java:84` 的同步仅限单个 `com.learn.idgen.ClockGuard` 实例。状态文件和临时文件分别固定为 `v1.{workerId}.state` 与 `.tmp`，见 `ClockGuard.java:128`。

   已实测以下链路：

   - Provider A：worker 7、namespace 1，在 `epoch + 1600` 发号，持久化上界 `epoch + 2600`。
   - Provider B：同 worker、namespace 2，启动时读取旧上界 0，随后在 `epoch + 500` 写入 `epoch + 1500`。
   - 状态文件由 2600 回退到 1500。
   - 关闭后重启 namespace 1，在 `epoch + 1600` 生成了与 A 完全相同的 ID。

   实测结果：

   ```text
   shared.duplicate=true
   a=6711155712
   c=6711155712
   ```

   这两个并存 Provider 的 `(namespaceId, workerId)` 不同，没有违反设计文档中的唯一性命题。根因是租约续租没有跨实例文件锁、磁盘上界合并或单调 CAS。

   应选择一种明确方案：

   - 通过进程级注册表和文件锁禁止同一状态文件存在多个 Guard；
   - 或在锁内重新读取磁盘值，以 `max(diskBound, localBound, requestedBound)` 续租，并使用实例唯一临时文件；
   - 或明确规定一个 worker 在整个主机/JVM 中只能有一个 Provider，并在运行时强制执行。

2. **高：时钟早于 epoch 的失败调用会推进状态，最终转为成功发号**

   `SnowflakeIdGenerator.java:55` 先执行 `tick()`，随后才在 `SnowflakeIdGenerator.java:65` 校验时间是否早于 epoch。

   使用 2-bit sequence、epoch 100、固定时钟 99 实测：

   ```text
   call1 TimestampOverflowException
   call2 TimestampOverflowException
   call3 TimestampOverflowException
   call4 TimestampOverflowException
   call5 id=12
   ```

   前四次失败推进了 sequence，第五次序列溢出将逻辑时间推进到 epoch，尽管墙钟始终没有达到 epoch。这破坏了“时间非法则拒绝发号”的异常语义，也说明失败调用不是无状态副作用的。

   应在首次初始化前先验证墙钟，或采用候选状态计算，只有所有校验及租约成功后再提交生成器状态。

3. **中：租约可以越过布局寿命，使一次正常发号后的实例无法重启**

   `ClockGuard.java:91` 只计算 `logicalTime + leaseMillis`，不知道 `com.learn.idgen.IdLayout` 的最大可用时间。

   对最大 delta 为 255ms 的布局，在 delta 200ms 正常发出一个 ID 后，默认 1 秒租约将状态写成 epoch + 1200ms。重启时恢复点已经超出布局寿命：

   ```text
   short.first.timestamp=1200 state=2200
   short.restart=TimestampOverflowException:
     timestamp delta 1200 exceeds max 255
   ```

   应将续租上界限制在布局最大时间内，并处理最后一个可用毫秒无法用 exclusive `long` 表示的情况。`Duration.ofMillis(Long.MAX_VALUE)` 等配置也应在构建阶段拒绝，而不是首次发号时才失败。

4. **高，条件性：原子替换没有提供掉电级持久化保证**

   `ClockGuard.java:130` 写临时文件后通过 `ClockGuard.java:133` 原子移动替换状态文件，但没有对文件执行 `FileChannel.force(true)`，也没有处理目录元数据持久化。

   这足以消除普通 JVM 崩溃前“尚未后台刷盘”的窗口，但不能严格保证机器掉电或文件系统崩溃后一定读到新租约。若“硬保证”包含掉电故障，当前实现仍不足；否则应在设计文档中明确保证边界仅覆盖进程崩溃和正常持久卷语义。

5. **低：公共 ClockGuard 构造器仍泄漏非库异常**

   `ClockGuard.java:27` 对 null directory 使用 `Objects.requireNonNull`。实测抛出 `NullPointerException`，而不是 `com.learn.idgen.InvalidIdGeneratorConfigException`。这与其他 ClockGuard 配置错误的异常模型不一致。

**已确认闭环**

上一轮的以下问题已修复：

- Provider 以及调用方保存的 generator 在关闭后拒绝发号。
- namespace、worker、sequence 位宽被限制到 `int` 可表达范围。
- namespace 去重不再按理论容量分配数组。
- epoch 加减使用精确算术并进行构造期校验。
- 亚毫秒租约被拒绝。
- `nextId()` 跳过全零 ID。
- 非正 epoch 被明确拒绝，不再与初始化哨兵冲突。
- `com.learn.idgen.WorkerIdProvider.Env` 和 `com.learn.idgen.WorkerIdProvider.Hostname` 已校验 null/blank 名称。
- 普通进程崩溃前的异步刷盘窗口已由预租约方案消除。

**验证**

使用指定的 JDK 25、Maven 3.9.16 和 settings 文件执行了完整 `clean test`：

```text
Tests run: 23, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

静态错误检查也无报错。不过当前测试没有覆盖上述跨 Provider 状态回退、epoch 前重复失败、租约越过布局寿命和掉电持久化边界。最优先应修复第 1 项，因为已经能够在不违反 `(namespaceId, workerId)` 互斥前提的情况下复现真实重复 ID。