# AGENTS.md

This file provides guidance to ai coding agents when working with code in this repository.


## 知名分布式ID开源项目
以下项目已经clone到了本地：C:\Users\SESA852393\system-design\repos\id-generators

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
- 你无需再git clone这些项目，直接看`C:\Users\SESA852393\system-design\repos\id-generators`即可。
- 你应该避免一次性加载、扫描上述项目的所有代码，而是应该按需搜索。
- 优先使用sub agent模式进行任务执行。

## local development environments

### OS
Windows 11.

### JDK

Version: JDK 25.

Java is in: C:\Users\SESA852393\AppData\Local\jdk-25.0.3

Make sure you always use this version for this project.

### Maven

maven is in: C:\Users\SESA852393\apache-maven-3.9.16

The setting file is: C:\Users\SESA852393\Downloads\settings.xml

Make sure you always use this maven and setting file.

### rg

rg tool is in: C:\Program Files\ripgrep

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

