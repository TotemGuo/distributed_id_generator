# AGENTS.md

This file provides guidance to AI coding agents when working with code in this repository.


## 知名分布式ID开源项目

以下为参考的知名分布式 ID 开源项目（GitHub 链接）：

### CS模式
- https://github.com/Meituan-Dianping/Leaf
- https://github.com/didi/tinyid

### 纯客户端、进程内嵌入式类库

#### 完全零依赖
- https://github.com/yitter/idgenerator
- https://github.com/f4b6a3/tsid-creator
- https://github.com/f4b6a3/ulid-creator
- https://github.com/oklog/ulid
- https://github.com/segmentio/ksuid

#### 嵌入式类库
- https://github.com/baidu/uid-generator
- https://github.com/Ahoo-Wang/CosId

## 代码阅读约束
- 这些参考项目不在本仓库内；如需深入阅读源码，按需 clone 单个项目，不要一次性 clone 全部。
- 你应该避免一次性加载、扫描上述项目的所有代码，而是应该按需搜索。
- 优先使用 sub agent 模式进行任务执行。

## Cloud Agent Environment

This repository runs on Cursor Cloud Agents (Linux). Use the following when building or exploring code.

### OS & workspace
- Linux (Ubuntu-based), x86_64
- Repository root: `/workspace`

### JDK
- OpenJDK 21 is available on PATH (`java -version`).
- The `learn-id-generator` module sets `maven.compiler.release` to 25 in `pom.xml`. If compilation fails, install a newer JDK or adjust that property to match the available runtime.

### Maven
- Not pre-installed. Install before building, for example:
  `sudo apt-get update && sudo apt-get install -y maven`
- Run builds from `learn-id-generator/`: `mvn test`

### Search
- `rg` (ripgrep) is available on PATH.
- Prefer built-in search/grep tools when working inside this repository.

### Other tools
- Available: `git`, `curl`, `wget`, `python3`
- Network egress is unrestricted (clone from GitHub, fetch dependencies, etc.).

## Tech Document Writing

When users request technical documentation, ensure the following guidelines are followed.

### Document Content

1. All content must be based on source code analysis rather than speculation or assumptions.

2. If Java classes are mentioned in the documentation, always use their fully qualified class names.

### Mermaid Diagram

1.  When describing code flows, underlying mechanisms, component relationships, *hierarchical relationships*, etc., supplement textual explanations with Mermaid diagrams to provide more intuitive visualization.

2.  Make good use of tables to present information clearly.

3. If fully qualified class names are too long and negatively affect readability in Mermaid diagrams, use different colors to distinguish which JAR package they belong to. Add a legend if necessary.

4. Text in the Mermaid diagram: Chinese is strictly prohibited; use English to ensure accurate meaning.

5. If the Mermaid diagram contains lines with arrows, their specific meanings must be described in the diagram to avoid drawing lines without explanations.
