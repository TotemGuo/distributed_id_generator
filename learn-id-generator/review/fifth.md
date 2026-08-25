**复审发现**

1. **中：一个合法副本会掩盖另一个损坏或越界副本**

   `ClockGuard.java:263` 的 `recoverBound()` 捕获副本解析异常后继续检查另一个副本；只要找到一个合法副本，`ClockGuard.java:303` 就直接返回最大合法上界，忽略已经记录的 `firstCorrupt`。

   实测：

   ```text
   primary: 合法 v2，exclusiveBound=0
   backup:  "corrupt"

   corruptBackupAccepted=0
   ```

   这与 `design.md:238` 中 `corrupt -> InvalidIdGeneratorConfigException` 的恢复流程不一致。

   当前场景下未发现直接重复 ID：合法副本仍提供保守水位，双副本写入顺序也保证已成功发号的上界至少存在于一个完整副本中。但它会：

   - 隐藏持久化损坏；
   - 继续运行并可能在下一次续租时覆盖损坏证据；
   - 让运维无法及时发现持久卷或文件系统异常。

   需要明确选择一种契约：

   - 严格模式：任一存在副本损坏、越界或身份不匹配都启动失败；
   - 容灾模式：只要至少一个副本合法就恢复，同时记录高优先级告警并修复损坏副本。

   双副本的通常目标更偏向第二种，但必须同步修改设计文档和增加日志，不能静默忽略。

2. **低：UTF-8 BOM 绕过“首行严格等于 magic”的约束**

   `ClockGuard.java:322` 会主动删除文件开头的 `\uFEFF`，之后才在 `ClockGuard.java:337` 比较 magic。

   因此下面的非规范首行会被接受：

   ```text
   \uFEFFlearn-idgen.clock-guard.v2
   ```

   实测结果：

   ```text
   bomAccepted=0
   ```

   但 `design.md:214` 明确规定第一行必须整行等于 magic。应删除 BOM 兼容逻辑，或者在协议文档中明确允许 UTF-8 BOM 并增加对应测试。

**第四轮问题状态**

第四轮的四项问题已实质闭环：

- 双副本按 backup 后 primary 的顺序持久化，可以从非原子替换中断恢复。
- 只有两个副本都不存在才执行首次 claim。
- `exclusiveBound` 已校验在 `0..exclusiveCap` 内。
- magic 后缀、未知字段和重复字段均被拒绝。
- 公共 `com.learn.idgen.ClockGuard` 已独立校验 worker ID。
- 临时文件完整写入后执行 `FileChannel.force(true)`。
- 布局身份、真实路径锁、OS 文件锁及 JVM 锁引用计数继续保持正确。
- 写盘成功后才更新内存上界，生成器也只在租约成功后提交状态。

我还验证了最后可发毫秒的精确边界：第一次可以正常发号，关闭并重启后抛出 `TimestampOverflowException`，没有重复终点 ID。

**验证**

使用指定的 JDK 25、Maven 3.9.16 和 settings 文件执行完整测试：

```text
Tests run: 38, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

静态错误检查无报错。本轮没有发现新的高严重度唯一性缺陷。剩余重要测试缺口是：可控模拟非原子替换中断、两个独立 JVM 并发续租，以及写盘失败后内存状态和双副本上界保持不变。