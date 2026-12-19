# Stage 3 RESULTS — LiveInstanceSource、并发换血、in-flight 行为与 30 分钟 soak

- 环境：Arch Linux x86_64；JDK25 `25.0.5.1` / JDK27 `27.0.1.1`。
- 运行入口：`poc/run-stage3.sh`（完整运行 **exit 0**，含 1800 秒 soak）。
- 约束遵守：未使用 JVMTI；换血目标均来自普通 Java 引用；已加载类 schema 模式只换 klass、不新增实例字段；
  `IdMode` 保持 experimental-disabled，不进入默认选择；需要实例字段时走 `FastSideTableMode`。
- 原始日志：`poc/logs/stage3-control-*.log`、`stage3-sources-*.log`、`stage3-concurrency-*.log`、
  `stage3-inflight-*.log`、`stage3-soak.log`（完整日志；`*.log` 被 `.gitignore` 忽略，仓库中保留可重现脚本与结果文档）。
- 本文件结论均来自实际运行；未出现崩溃、字段错乱或大小变化。

## 0. 对照项：compact 下 tailSlack=0 无新增字段换血（已实测）

源码：`poc/src/poc/stage3/ControlTailZeroMain.java`，无字段 Shadow：`AllIntShapeNoFieldShadow`、
`MultiLevelShapeNoFieldShadow`、`McLikeANoFieldShadow`；这 3 个 shape 在 compact 下均为 `tailSlack=0`。

流程：创建对象（多字段非零初值）→ 取 `identityHashCode` → 分配驱动 GC 并用 `Unsafe` 读取 `Object[1]`
引用槽位原始值确认对象**确实移动** → 换血（无新增字段 Shadow）→ 再次 GC 并确认再次移动 → 校验
`getObjectSize`、hash、全字段逐字段对比、`hello()=="patched"`、`Extra`。

| 配置 | shape | target/shadow size（全步骤不变） | tailSlack | hash（全步骤不变） | 换血前 raw 地址 key 变化 | 换血后 raw 地址 key 变化 | 全部校验 |
| --- | --- | ---: | ---: | ---: | --- | --- | --- |
| JDK25 compact G1 | all-int | 40 / 40 | 0 | 1896277646 | `0xfe466110->0xfb829b90` | `0xfb829b90->0xf7e00200` | size/fields/hash PASS |
| JDK25 compact G1 | multi-level | 56 / 56 | 0 | 1109371569 | `0xfe7495f8->0xf5c00220` | `0xf5c00220->0xf5d090a0` | PASS |
| JDK25 compact G1 | mc-like-24 | 104 / 104 | 0 | 1051754451 | `0xfe7fc6e0->0xf5c048a8` | `0xf5c048a8->0xf5d04b00` | PASS |
| JDK25 compact ZGC | all-int | 40 / 40 | 0 | 1512981843 | `0x43461510->0x43461a20` | `0x48f08a30->0x48f08510` | PASS |
| JDK25 compact ZGC | multi-level | 72 / 72 | 0 | 1586270964 | `0x49a71510->0x49a71a20` | `0x190e2a30->0x64388910` | PASS |
| JDK25 compact ZGC | mc-like-24 | 144 / 144 | 0 | 1364335809 | `0x3f504910->0x3f504620` | `0x21e08630->0x8782510` | PASS |
| JDK27 compact G1 | all-int | 40 / 40 | 0 | 1834188994 | `0xf0469460->0xf0334238` | `0xf0334238->0xf0418a30` | PASS |
| JDK27 compact G1 | multi-level | 56 / 56 | 0 | 693632176 | `0xf07bace0->0xf03185b8` | `0xf03185b8->0xf0a00238` | PASS |
| JDK27 compact G1 | mc-like-24 | 104 / 104 | 0 | 683287027 | `0xf174d710->0xf0918ec8` | `0xf0918ec8->0xf0b00238` | PASS |
| JDK27 compact ZGC | all-int | 40 / 40 | 0 | 1834188994 | `0xc9308a20->0xc9308910` | `0x5af08630->0x16bc2910` | PASS |
| JDK27 compact ZGC | multi-level | 72 / 72 | 0 | 693632176 | `0x83504910->0x83504620` | `0x63f08630->0x18fc2910` | PASS |
| JDK27 compact ZGC | mc-like-24 | 144 / 144 | 0 | 683287027 | `0x30ce1910->0xc3384a20` | `0x20d88a30->0x20d88510` | PASS |

- 4 个配置 × 3 个 shape 共 12 个场景全部 `CONTROL_PASS`；
  `CONTROL_LAYOUT` 显示 `targetSize==shadowSize`、`tailSlack=0`、`compact=true`、`shadowDeclaredFields=0`。
- 每一步日志中 `sizeUnchanged=true`、`hashUnchanged=true`、`fieldsEqual=true`（所有字段逐字段比较），
  换血后 `hello=patched`、`extra=true`；G1 使用
  `-XX:InitialTenuringThreshold=15 -XX:MaxTenuringThreshold=15 -XX:TargetSurvivorRatio=100` 以确保两次 GC 都观察到移动。

## 1. LiveInstanceSource 与 Java 侧容器（已实测）

运行时新增（`src/main/java/io/mikaple/mixti/shadow/`）：

- `LiveInstanceSource.java`：接口 `name()` + `snapshot(Class<?> targetClass)`，返回普通 Java 引用列表。
- `ContainerLiveInstanceSource.java`：Java 侧容器实现，递归扫描 `Map`（key/value）、`Iterable`、数组、
  `WeakReference`；使用 `IdentityHashMap` 去重/防循环，不调用目标对象的 `equals/hashCode`。

自建容器与三类来源（`poc/src/poc/stage3/`）：

- `LevelLiveInstanceSource` + `NestedContainer`：`ConcurrentHashMap<String, List<Object>>` 嵌套 map→list 容器。
- `EntityLiveInstanceSource` + `ChunkedContainer`：`ConcurrentHashMap<Long, Object[]>` 分块数组容器。
- `BlockEntityLiveInstanceSource` + `WeakReferenceContainer`：map→`WeakReference` + `ReferenceQueue` 弱引用容器。
- 换血 `LiveInstanceSwapper` 只处理 `LiveInstanceSource.snapshot` 返回的引用，并通过 `KlassSwap` 的
  `throughBarrier` 普通引用路径完成（无 JVMTI/裸地址）。

三配置（JDK27 compact+ZGC、JDK27 noncompact+G1、JDK25 default+ZGC）实测结果一致：

- `STAGE3_SOURCE_COUNT`：Level=3、Entity=3、BlockEntity=3（每个来源 2 个普通 Target + 1 个特殊对象）。
- 跳过统计与日志（`SWAP_SKIP` 逐条 + `SWAP_SOURCE` 汇总）：
  ```
  SWAP_TOTAL observed=9 swapped=6 skippedFinal=1 skippedAlreadyShadow=1 skippedClassMismatch=1 swapFailed=0
  ```
  - `final`：`Stage3FinalTarget`（final 类）被跳过；
  - `class_mismatch`：`Stage3OtherTarget`（非 final 但非目标类）被跳过；
  - `already_shadow`：预换血对象被跳过。
- 幂等性：第二遍全来源扫描 `swapped=0`；`SWAP_TOTAL_AFTER_SECOND_PASS` 中 `skippedAlreadyShadow` 增加 7（6 个已换血目标 + 预换血对象），
  额外 6 次对 Shadow 直接调用再次跳过；期间每个对象 class/size/hash/全字段完全不变，`STAGE3_IDEMPOTENCE_PASS swapped=6 skippedAlreadyShadow=14`。
- 弱引用容器清理：`SOURCE_WEAK_CLEANUP sizeBefore=3 sizeWithTemp=4 sizeAfter=3 expungedBefore=0 expungedAfter=1`，
  临时对象被 GC 后弱引用条目被 `ReferenceQueue` 清除；3/3 配置 `STAGE3_SOURCES_PASS`。

## 2. 并发验证（已实测）

源码：`poc/src/poc/stage3/Stage3ConcurrencyMain.java`。
每配置：8 个 worker，600 个对象（分布到 Level/Entity/BlockEntity 三类来源），12 秒；
worker 在目标对象上持续执行 `synchronized(obj)`、读写字段（x/y/b/s/f/d/flag）、调用 `hello()`/`syncHello()`、
并在持有 monitor 时调用 `wait(1)`/`notify()`；`LiveInstanceSource` 在 worker 运行期间缓慢换血全部 600 个对象。

| 配置 | worker iterations | sync entries | wait / notify | hello old/new/other | syncHello old/new/other | 最终校验 |
| --- | ---: | ---: | ---: | --- | --- | --- |
| JDK27 compact + ZGC | 5,750,656 | 5,750,656 | 89,854 / 359,416 | 29,283 / 5,721,373 / 0 | 29,283 / 5,721,373 / 0 | `classBad=sizeBad=hashBad=fieldBad=methodBad=syncBad=idemBad=0` |
| JDK27 noncompact + G1 | 5,747,584 | 5,747,584 | 89,806 / 359,224 | 28,533 / 5,719,051 / 0 | 28,533 / 5,719,051 / 0 | 全部 0 |
| JDK25 default + ZGC | 5,766,400 | 5,766,400 | 90,100 / 360,400 | 29,233 / 5,737,167 / 0 | 29,233 / 5,737,167 / 0 | 全部 0 |

- 每个配置 `CONCURRENCY_SWAP_TOTAL observed=600 swapped=600 skipped...=0 swapFailed=0`；第二遍全部 `skippedAlreadyShadow=600`。
- 并发期间观察到少量 `hello old` / `syncHello old`（约 2.8–2.9 万次），其余为新实现，`helloOther=0`、`syncOther=0`；
  这是与换血瞬间并发进行的调用有关，未见错乱。
- 最终逐对象验证：全部 `getClass()==Stage3TargetShadow`、`getObjectSize` 不变、`identityHashCode` 不变、
  `x/y/b/s/f/d/flag` 内部一致且 `y==x`、`token` identity 与 `tag` 不变、`hello()=="new"`、
  `syncHello()=="new-sync"`、`instanceof Extra`；monitor 再次 synchronized 正常；`CONCURRENCY_PASS` 3/3。
- 换血前后移动证据：worker 在换血前已产生约 8,600–9,080 次同步调用，换血后总迭代约 575 万次；无异常/崩溃。

## 3. in-flight 方法行为（已实测）

源码：`poc/src/poc/stage3/Stage3InflightMain.java` + `Stage3Gate`。
目标方法 `Stage3Target.inFlightBehavior()` 进入后通过 gate 阻塞；确认线程已在旧方法栈帧内后，换血为
`Stage3TargetShadow`（不声明字段），再释放 gate；随后再次调用目标方法。

| 配置 | attempts | 换血瞬间已进入的调用 first=old/new/other | 换血后再次调用 second=old/new/other | 其他校验 |
| --- | ---: | --- | --- | --- |
| JDK27 compact + ZGC | 50 | 50 / 0 / 0 | 0 / 50 / 0 | fieldBad=sizeBad=hashBad=classBad=threadBad=0 |
| JDK27 noncompact + G1 | 50 | 50 / 0 / 0 | 0 / 50 / 0 | 全部 0 |
| JDK25 default + ZGC | 50 | 50 / 0 / 0 | 0 / 50 / 0 | 全部 0 |

每个样本日志同时记录 hash、first=old、second=new、当前 class；结论与预期一致：**换血瞬间正在执行的旧栈帧返回旧实现**，
之后新调用一致返回覆盖后的新实现；无错乱、无异常。`INFLIGHT_PASS` 3/3。

## 4. 30 分钟 soak（JDK27 默认 compact + ZGC，已实测）

源码：`poc/src/poc/stage3/Stage3SoakMain.java`；日志：`poc/logs/stage3-soak.log`。
参数：`durationSec=1800`、`batchSize=100`、`activeBatches=5`（500 活跃对象滑窗）、`cycleSleepMs=500`；
flags：`-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:ZCollectionIntervalMinor=0.05`；默认 compact header。

过程：每周期创建 100 个新 Target 对象，按三种自建容器分发（Level 嵌套 / Entity 分块 / BlockEntity 弱引用），
通过 `LiveInstanceSource` 快照 + 普通引用换血为无字段 Shadow，给每个对象设置 `FastSideTableMode` side 字段，
周期性全量断言所有活跃对象（`getClass`、`getObjectSize`、`identityHashCode`、全字段逐字段对比、
`hello`/`syncHello`/`Extra`、FastSideTable 值），每 30 周期验证所有活跃对象仍能通过三个来源枚举到；
超出 5 个 batch 的旧对象从强引用容器移除并丢弃，后台分配线程持续分配触发 ZGC，周期性 `System.gc()`。

最终（`SOAK_FINAL` / `SOAK_PASS`，`elapsedSec=1800`）：

| 指标 | 结果 |
| --- | --- |
| 运行时长 | **1800 秒（30 分钟）**，循环 3558 次 |
| created / swapped / discarded | **355,800 / 355,800 / 355,300**（活跃窗口 500） |
| 全量断言次数 | **2,133,300**（每周期对所有活跃对象） |
| silentLoss / fieldBad / hashBad / sizeBad / methodBad | **全部 0** |
| 来源覆盖检查 / sourceMissing | 118 次 / **0** |
| skippedFinal / skippedClassMismatch / swapFailed | 0 / 0 / 0 |
| 丢弃弱引用回收 | `weakDiscardCleared=355,800`，`weakDiscardPending=0` |
| GC 周期数 | `gcStart=6 -> gcEnd=406,490`（最后进度 `minorGc=230,052`, `majorGc=171,536`） |
| RSS（`/proc/self/status VmRSS`） | start `70,876 KB`，peak `387,092 KB`，end `385,100 KB`；首次 30s 采样约 333MB，之后长期平台约 374–387MB（ZGC `-Xmx256m` 堆页+运行时开销，非持续增长） |
| 泄漏检查（Cleaner/IdMode） | IdMode 未启用，`idSlots=0` 全程；结束仍 0 |
| 泄漏检查（弱引用表） | 过程中 `fastKeys` 与活跃对象匹配（500–600），结束 `fastKeys=0`；BlockEntity `weakBlockSize` 活跃 167–200，`weakBlockExpunged=118,600`，结束 `weakBlockSize=0` |
| Shadow 类数量 | 通过 `Instrumentation.getAllLoadedClasses` 过滤 `poc.stage3.Stage3TargetShadow`：开始 1、周期日志 1、结束 **1** |
| 结束结果 | `SOAK_PASS elapsedSec=1800 created=355800 swapped=355800 silentLoss=0 assertions=2133300 weakDiscardCleared=355800` |

soak 期间 `SOAK_PROGRESS` 共 59 条（每约 30 秒），无 `SEVERE_DEFECT`、无异常、无 hs_err。

## 5. 回归与异常检查（已实测）

- `JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew test`：**13/13 PASSED**，`BUILD SUCCESSFUL`。
- Stage 3 全部日志无 `SEVERE_DEFECT`、无 `Exception in thread`、无 `hs_err` 文件；未观察到 `getObjectSize` 变化、
  字段错乱、hash 覆盖或 GC 线程崩溃。
- 已知历史限制仍保持：old `$ext` 引用字段换血崩溃单独归档在 `poc/logs/adjust-crashes/` 与 `stage2-crashes/`；
  Stage 3 已加载类 schema 路径只换 klass、不新增字段，未复现该崩溃。

## 6. 未验证项

- 未使用 JVMTI（按阶段约束）；真实 Minecraft `Level`/`Entity`/`BlockEntity` 类与真实世界容器集成**未验证**。
- 未测试 Parallel / Serial GC 下的并发换血与 soak；其他 header 组合仅在对照/并发矩阵覆盖（见上）。
- 未测试超过 30 分钟的更长 soak、其他 `-Xmx`/GC 调参、崩溃注入或强制 OOM 场景。
- `FastSideTable` 的弱引用表泄漏检查基于 `liveKeyCount()`（扫描时 expunge）与 `BlockEntity` 容器计数；
  非 `FastSideTable` 的外部弱引用表/第三方缓存**未验证**。
- 阶段 4 接入现有 Mixin 流程尚未开始。
