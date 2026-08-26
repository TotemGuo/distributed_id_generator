**复审发现**

1. **高，条件性：非原子替换 fallback 仍可能在进程崩溃后丢失水位**

   `ClockGuard.java:294` 优先使用 `ATOMIC_MOVE`，但不支持时在 `ClockGuard.java:299` 回退到普通 `Files.move(..., REPLACE_EXISTING)`。

   在非原子文件系统中可能出现：

   1. 已有状态文件保存上界 $T$。
   2. fallback 替换旧文件期间进程崩溃。
   3. 重启时状态文件不存在。
   4. `ClockGuard.java:162` 将缺失文件解释为首次启动，写入 `exclusiveBound=0`。
   5. 生成器从墙钟重新开始，可能复用之前已发出的租约区间。

   这与设计文档“覆盖进程崩溃”的保证不完全一致。建议：

   - `ATOMIC_MOVE` 不可用时启动或续租失败；或
   - 使用主文件、备份文件和 generation，恢复时选择身份合法且上界最大的副本。

   不能将状态文件缺失同时解释为“首次启动”和“替换中崩溃”。

2. **中：状态文件接受超过当前布局寿命的 exclusive bound**

   `ClockGuard.java:264` 只检查上界非负，没有验证：

   $$0 \le bound \le exclusiveCap$$

   我将短寿命布局的状态文件改为：

   ```text
   exclusiveBound=9223372036854775807
   ```

   构造器仍然成功：

   ```text
   overCapAccepted=9223372036854775807
   ```

   随后 `com.learn.idgen.SnowflakeIdGenerator` 会恢复到远超布局寿命的位置并持续抛出 `TimestampOverflowException`，直到人工修复文件。

   应在 `loadUnlocked()` 中拒绝 `bound > exclusiveCap`，并抛出 `InvalidIdGeneratorConfigException`，避免损坏状态进入运行期。

3. **中：v2 状态协议解析过于宽松，部分损坏文件被静默接受**

   `ClockGuard.java:248` 使用 `startsWith(STATE_MAGIC)`，因此下面的错误 magic 也会通过：

   ```text
   learn-idgen.clock-guard.v2-corrupted
   ```

   `ClockGuard.java:335` 还允许：

   - 未知字段；
   - 重复字段；
   - 重复字段由最后一个值覆盖。

   实测包含错误 magic、未知字段和两个 `exclusiveBound` 的文件被成功接受，最终读取后一个值：

   ```text
   malformedAccepted=1
   ```

   建议严格验证：

   - 第一行必须完全等于 `STATE_MAGIC`；
   - 字段集合必须与协议定义完全一致；
   - 拒绝重复字段；
   - 拒绝未知字段；
   - 同时执行上一项的 bound 范围检查。

4. **低：公共 ClockGuard 构造器没有独立校验 worker ID**

   `ClockGuard.java:52` 是公共 API，但会直接接受负 worker ID 或超过布局范围的值，创建类似 `v1.-1.state` 的文件。

   `LearnIdGenerators.Builder` 会提前校验，因此正常工厂路径不受影响。可以在构造器中校验 `0 <= workerId <= layout.maxWorkerId()`，或降低 `ClockGuard` 构造器的可见性。

**第三轮问题状态**

第三轮发现的三条重复 ID 路径均已闭环：

- `epoch + maxDelta == Long.MAX_VALUE` 的布局现在会在 `IdLayout.java:74` 被拒绝。
- v2 状态保存并校验 epoch、全部位宽和 worker ID，布局变化会启动失败。
- 状态目录使用 `toRealPath()` 归一化，junction/symlink 指向同一 JVM 锁。
- `OverlappingFileLockException` 现在传播异常，不再无锁续租。
- JVM 锁表增加引用计数，最后一个 Guard 关闭后会移除条目。
- 构造期读取和首次认领也位于 JVM 锁与 OS 文件锁内。
- 旧版裸数字状态文件按最新设计明确拒绝，没有静默迁移。

终点布局和跨布局复用探针均返回 `InvalidIdGeneratorConfigException`，原来的重复 ID 已无法生成。

**验证**

使用指定的 JDK 25、Maven 3.9.16 和 settings 文件执行完整测试：

```text
Tests run: 33, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

静态错误检查无报错。当前最优先的是处理非原子 move fallback，因为它是剩余问题中唯一仍可能影响崩溃后唯一性的路径；其余主要是状态损坏的启动期防御。