**复审发现**

1. **严重：布局终点为 `Long.MAX_VALUE` 时，重启会重复生成终点 ID**

   `ClockGuard.java:57` 在 `lastIssuable + 1` 溢出时，将 `exclusiveCap` 设置为 `Long.MAX_VALUE`；`ClockGuard.java:164` 又特殊认为该上界覆盖 `logicalTime == Long.MAX_VALUE`。

   但状态文件无法区分：

   - `Long.MAX_VALUE` 尚未使用；
   - `Long.MAX_VALUE` 已经使用完毕。

   重启时，`SnowflakeIdGenerator.java:36` 恢复到 `bound - 1`，下一次又生成 `Long.MAX_VALUE` 对应的 sequence 0。

   已实测：

   ```text
   terminalDuplicate=true
   id1=9223372036854775800
   id2=9223372036854775800
   state=9223372036854775807
   ```

   复现布局是合法的：

   ```java
   long maxDelta = (1L << 60) - 1;
   long epoch = Long.MAX_VALUE - maxDelta;
   new IdLayout(60, 1, 1, 1, epoch);
   ```

   建议在 `com.learn.idgen.IdLayout` 构造阶段要求：

   ```java
   epochMillis + maxDelta < Long.MAX_VALUE
   ```

   或升级状态协议，使其能表示“终点毫秒已经耗尽”。前者更简单可靠。

2. **严重：ClockGuard 状态未绑定 epoch/layout，合法配置变更可直接产生重复 ID**

   `ClockGuard.java:74` 的文件名只有 worker ID，内容也只有裸上界，见 `ClockGuard.java:219`。

   已实测以下顺序：

   - 布局 A：`41/4/8/10`，在 `epochA + 2` 生成 ID。
   - 状态文件保存上界 `epochA + 1002`。
   - 布局 B：`40/5/8/10`，epoch 改为 `bound - 1`。
   - 使用相同 worker、namespace 和状态目录重启。
   - 新旧布局生成完全相同的 ID。

   ```text
   layoutChangeDuplicate=true
   old=8388608
   new=8388608
   ```

   整个过程中只有一个 Provider 存活，不涉及 worker 并发冲突。

   状态文件至少应包含并校验：

   - schema version；
   - epoch；
   - time/namespace/worker/sequence 位宽；
   - worker ID；
   - exclusive bound。

   不兼容配置必须启动失败。另一种方案是将稳定的 layout 指纹加入状态文件名，但仍建议在文件内容中校验。

3. **高：路径别名可绕过 JVM 锁，`OverlappingFileLockException` 后无锁写入导致上界回退**

   `ClockGuard.java:125` 使用规范化的路径字符串作为 JVM 锁键。不同路径可以指向同一个物理目录，例如 Windows junction、符号链接或其他文件系统别名。

   当两个 JVM 锁键对应同一个物理锁文件时，其中一个文件锁操作会抛出 `OverlappingFileLockException`。当前代码在 `ClockGuard.java:145` 捕获后直接调用 `applyRenewal()`，即无锁继续读写。

   使用 Windows junction 并发压测已确定性观察到：

   ```text
   sameFile=true
   keysDiffer=true
   unsafeAt=3 disk=4007 expected=5007
   bothSucceededRollback=1
   ```

   即两个续租调用都成功返回，但较小上界覆盖了较大上界。这会重新打开第二轮已经修复的“重启重复 ID”链路。

   `OverlappingFileLockException` 不能降级为无锁写入。建议：

   - 使用 `Path#toRealPath()` 作为 JVM 锁键；
   - 构造与续租均使用同一真实路径；
   - 即使如此，遇到 `OverlappingFileLockException` 也应失败或在正确的 JVM 锁下重试，不能继续无锁操作。

4. **低：静态 JVM 锁表没有生命周期回收**

   `ClockGuard.java:33` 的 `JVM_LOCKS` 会为每个状态路径永久保留一个 `ReentrantLock`；`ClockGuard.java:283` 没有回收。

   普通固定 worker 场景影响很小，但大量创建临时目录、动态 worker 或重复集成测试时会持续增长。若修复，需使用引用计数，不能在单个 Guard 关闭时直接删除仍被其他实例使用的锁。

**第二轮问题状态**

以下问题已经正确闭环：

- 时钟早于 epoch 的失败调用不再提交 sequence 或 logical time。
- 普通短寿命布局的租约不会超过最大时间。
- `Duration.ofMillis(Long.MAX_VALUE)` 在构建阶段被拒绝。
- 多 Provider 使用完全相同目录路径时，会在文件锁内重新读取并合并磁盘上界。
- 临时文件使用唯一名称并执行 `FileChannel.force(true)`。
- 目录 fsync 采用尽力而为，设计文档也已明确不承诺机器掉电级保证。
- null ClockGuard 目录转换为 `InvalidIdGeneratorConfigException`。
- close 后发号、位宽截断、零 ID、epoch 算术和 WorkerIdProvider 参数问题继续保持修复状态。

**验证**

使用指定的 JDK 25、Maven 3.9.16 和 settings 文件执行：

```text
Tests run: 28, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

静态错误检查无报错。当前最优先需要修复前两项，它们都已经在合法公开配置下复现了真实重复 ID；文件锁别名问题紧随其后，因为它会破坏新租约协议的单调性。