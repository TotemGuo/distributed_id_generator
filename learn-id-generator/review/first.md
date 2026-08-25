**审查结论**

当前实现不建议以“硬保证唯一”的口径发布。默认路径和现有并发测试表现正常，但异常持久化、生命周期、可配置布局及极端时间边界存在可导致重复 ID、错误 ID 或非预期异常的问题。

**发现**

1. **严重：异步水位持久化无法满足 P0“硬保证唯一”**

   `ClockGuard.java:87` 只在热路径更新内存水位，后台任务按周期刷盘；`ClockGuard.java:102` 又会吞掉刷盘异常并仅记录日志。

   可复现场景：

   ```mermaid
   flowchart LR
       A["Generate ID at logical time T"] -->|"observe: memory only"| B["In-memory watermark T"]
       B -->|"process crashes before flush"| C["Disk watermark remains T-1"]
       C -->|"restart while wall clock is behind T"| D["Restore T-1"]
       D -->|"reuse time T and sequence"| E["Duplicate ID"]
   ```

   每条箭头已经标明状态转换原因。设计文档虽承认约 100ms 崩溃窗口，但这与“硬保证唯一”直接冲突。运行期磁盘故障也不会传播到发号调用方，系统会在未知的降级状态下继续发号。

   建议二选一：

   - 将唯一性契约明确降级为“正常关闭或成功刷盘条件下保证”。
   - 使用持久化的预分配逻辑时间上界：先同步持久化未来安全区间，再从该区间内纯内存发号；区间耗尽前续租。这样不需要逐 ID 写盘。

2. **严重：关闭后仍可发号，重启后已实际复现重复 ID**

   `DefaultIdGeneratorProvider.java:50` 的 `close()` 只关闭 `com.learn.idgen.ClockGuard`；`SnowflakeIdGenerator.java:42` 不检查关闭状态，已获取的 `com.learn.idgen.IdGenerator` 也仍然有效。

   实测链路：

   1. 关闭 provider，完成最后一次 flush。
   2. 关闭后生成 ID，内存水位继续变化，但调度器已停止。
   3. 使用相同 worker、namespace 和时钟重启。
   4. 重启后生成的 ID 与关闭后生成的 ID 完全相同。

   JShell 实测结果：`afterCloseDuplicate=true`。

   修复必须覆盖并发关闭，以及调用方预先保存的 `com.learn.idgen.IdGenerator` 引用；仅在 provider 方法上判断关闭状态不够。

3. **高：合法位布局可因 `long` 到 `int` 截断而失效**

   `IdLayout.java:54` 将字段掩码强制转换为 `int`，但构造函数没有限制 namespace、worker、sequence 位宽。

   ```java
   new IdLayout(1, 1, 1, 60, 0L).maxSequence()
   ```

   实测返回 `-1`。此外，`LearnIdGenerators.java:89` 根据最大 namespace 创建等容量的 `boolean[]`，大位宽可能产生负数组长度、整数溢出或 `java.lang.OutOfMemoryError`。

   应将三个字段限制为 API 能表达的位宽，或将状态/API 改成 `long`；namespace 去重应使用集合而不是按理论容量分配数组。31-bit sequence 还需避免 `sequence + 1` 的整数溢出。

4. **高：epoch 加减没有溢出检查，编码和解码不再对称**

   `SnowflakeIdGenerator.java:66` 使用普通减法计算 delta；`IdLayout.java:100` 使用普通加法恢复时间。

   实测：

   ```java
   IdLayout layout = new IdLayout(41, 4, 8, 10, Long.MAX_VALUE);
   layout.decode(layout.encode(1, 0, 0, 0)).timestamp();
   ```

   返回 `Long.MIN_VALUE`。这会造成错误时间、绕过边界判断，并破坏 `decode(encode(x))`。

   应使用 `java.lang.Math.addExact`/`subtractExact`，并将算术异常转换为 `com.learn.idgen.TimestampOverflowException`；构造时也应校验 epoch 与最大 delta 的可表达范围。

5. **中：亚毫秒刷盘周期通过 Builder，却以错误异常类型失败**

   `ClockGuard.java:39` 接受任意正 `java.time.Duration`，但调度时在 `ClockGuard.java:61` 转为毫秒。

   `Duration.ofNanos(1)` 实测抛出未经转换的 `java.lang.IllegalArgumentException`，不符合启动配置错误统一使用 `com.learn.idgen.InvalidIdGeneratorConfigException` 的契约。超大 Duration 的转换还可能抛出 `java.lang.ArithmeticException`。

6. **中：ID 可能为 0，不满足“正 long”契约**

   `IdLayout.java:79` 接受全部字段为 0：

   ```java
   IdLayout.defaults().encode(0, 0, 0, 0) == 0
   ```

   namespace 0、worker 0、epoch 首毫秒、sequence 0 都是当前允许的配置，因此生成器确实可能返回 0。需要明确契约是“非负”还是“严格大于 0”；若坚持正数，应保留或拒绝全零组合。

7. **中：时间 0/负时间与未初始化哨兵冲突**

   `SnowflakeIdGenerator.java:31` 使用 `0` 表示未恢复状态，`ClockGuard.java:49` 也用 `loaded > 0` 判断是否恢复。

   结果包括：

   - epoch 和时钟均为 0 时，首个 sequence 从 1 开始，而不是设计规定的 0。
   - 负 epoch/负墙钟时，逻辑时间可能被错误推进到 0。
   - 水位 0 无法区分“已持久化”与“没有状态”。

   应使用显式初始化状态；若不支持非正 epoch，则必须在 `com.learn.idgen.IdLayout` 构造阶段拒绝。

8. **低：WorkerIdProvider 非法参数泄漏 JDK 异常**

   `WorkerIdProvider.java:24` 和 `WorkerIdProvider.java:42` 未校验 null/blank 环境变量名。`System.getenv(null)` 会抛出 `java.lang.NullPointerException`，而非库定义的配置异常。

**验证情况**

使用指定的 JDK 25、Maven 3.9.16 和 settings 文件执行了 `clean test`：15 个测试全部通过。另以 JShell 复现了位宽截断、epoch 解码溢出、亚毫秒周期异常、ID 为 0，以及关闭后重启产生重复 ID。

现有测试的主要缺口是：异常刷盘、关闭并发、崩溃窗口、极端 epoch、31 位以上字段、全零 ID、亚毫秒周期和持久化文件边界。吞吐测试当前通过，但直接在单元测试中按墙钟断言 100 万/s，容易受 CI 调度和虚拟化环境影响，正式验收更适合 JMH。