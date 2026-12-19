# Stage 1 RESULTS — klass pointer swap PoC

- **JDK 25**: `openjdk version "25.0.5.1" 2026-11-17` / `OpenJDK Runtime Environment (build 25.0.5.1)` / `OpenJDK 64-Bit Server VM 25.0.5.1`
- **JDK 27**: `openjdk version "27.0.1.1" 2026-11-17` / `OpenJDK Runtime Environment (build 27.0.1.1)` / `OpenJDK 64-Bit Server VM 27.0.1.1`
- **OS**: `Linux archlinux 7.3.6-zen1-1-zen #1 ZEN SMP PREEMPT_DYNAMIC x86_64 GNU/Linux` (Arch Linux)
- 运行产物：`poc/logs/matrix-results.tsv`、`poc/logs/<run_id>/stdout.log`、`stderr.log`、`command.txt`（失败/崩溃时还包含 `hs_err*`/`hs_err_excerpt.txt`）。
- 本文件每条结论标注 **已实测** 或 **未验证**。

## 1. 预检：JDK flags、Unsafe、ZGC

### 1.1 `-XX:+PrintFlagsFinal`（已实测）

| JDK | UseCompressedClassPointers | UseCompactObjectHeaders | UseCompressedOops |
| --- | --- | --- | --- |
| JDK 25 | `true`（default） | `false`（default） | `true`（ergonomic） |
| JDK 27 | **flag 不存在**（PrintFlagsFinal 无该项；传 `-XX:+/-UseCompressedClassPointers` 输出 `Ignoring option UseCompressedClassPointers; support was removed in 27.0`） | `true`（default） | `true`（ergonomic） |

- JDK 25 `-XX:+UseCompactObjectHeaders` / `-XX:-UseCompactObjectHeaders` 均接受（exit 0）。
- JDK 27 `-XX:-UseCompactObjectHeaders` 被接受（`poc/logs/JDK27-noncompact-accepted.log` exit 0），因此 JDK 27 non-compact 分支已加入矩阵并实测。
- JDK 25 `-XX:-UseCompressedClassPointers` 被接受（deprecated warning），按“只测一次”在 ZGC + 默认执行模式中实测 1 轮通过。

### 1.2 `sun.misc.Unsafe` 内存访问默认行为（已实测）

在**不传** `--sun-misc-unsafe-memory-access=allow` 的情况下运行 `poc.UnsafeAccessProbe`（对字段执行 `objectFieldOffset` + `putInt/getInt/putLong/getLong`）：

```text
JDK25:
WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
WARNING: sun.misc.Unsafe::objectFieldOffset has been called by poc.UnsafeAccessProbe (...)
SUN_MISC_UNSAFE_OK valueOffset=12 wideOffset=16 value=1234 wide=1122334455667788
(exit 0)

JDK27:
WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
WARNING: sun.misc.Unsafe::objectFieldOffset has been called by poc.UnsafeAccessProbe (...)
SUN_MISC_UNSAFE_OK valueOffset=16 wideOffset=8 value=1234 wide=1122334455667788
(exit 0)
```

结论（**已实测**）：JDK 27 默认是 **warn**，不是 deny；exit 0，读写成功。本次 PoC 本身使用 `jdk.internal.misc.Unsafe`（编译和运行均带 `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`），全程没有使用 `--sun-misc-unsafe-memory-access=allow`（该 flag 未使用）。

### 1.3 ZGC 模式与 flag（已实测）

- `-XX:+UseZGC` 在 JDK 25 / JDK 27 上启用的是**分代 ZGC**：
  - `-XX:+PrintFlagsFinal` 实际存在 `ZCollectionIntervalMinor`、`ZCollectionIntervalMajor`、`ZYoungGCThreads`、`ZOldGCThreads`、`ZYoungCompactionLimit` 等分代相关 flag；
  - `-XX:+ZGenerational` 在 JDK 25 输出 `Ignoring option ZGenerational; support was removed in 24.0`，在 JDK 27 输出 `Unrecognized VM option 'ZGenerational'`，说明不存在非分代 ZGC 选项。
- compact headers + ZGC：JDK 25 `-XX:+UseZGC -XX:+UseCompactObjectHeaders -version` exit 0；JDK 27 默认 compact + `-XX:+UseZGC -version` exit 0；两 JDK 的 `-XX:+UseZGC -XX:-UseCompactObjectHeaders -version` 也 exit 0（已实测）。
- ZGC 压力参数（矩阵所有 ZGC 行使用）：`-Xmx256m -XX:ZCollectionInterval=0.05`。
- ZGC 诊断/校验 flag 实际查询（`-XX:+UnlockDiagnosticVMOptions -XX:+UseZGC -XX:+PrintFlagsFinal`，两 JDK 均存在并已实测接受）：
  - `ZVerifyForwarding`, `ZVerifyMarking`, `ZVerifyObjects`, `ZVerifyRemembered`, `ZVerifyRoots`
  - `ZStressRelocateInPlace`, `ZStressFastMediumPageAllocation`
  - verify 轮启用了上述全部 flag + `-XX:+UnlockDiagnosticVMOptions`，两 JDK 均 PASS。

## 2. Header 布局、mask/shift 与实例大小（已实测）

Header 布局和 compact klass mask **不是硬编码**：`PocMain.probeLayout` 对 23 个干净样本（Target、Shadow、Object、数组、16 个 Probe 类）读取 header，按不同类 xor 得到变化位，再通过 `System.identityHashCode` 与 `synchronized` 操作验证非 klass 位不会落入 mask；mask 取从最低变化位到最高位的连续高位字段。

| JDK / 模式 | 实例字节数 Target/Shadow | 字段 offset（x/touch，header） | klass 位置/宽度 | shift / mask | 样本输出 |
| --- | --- | --- | --- | --- | --- |
| JDK25 default（noncompact，compressed klass） | 24 / 24 | x=12, touch=16, header=12 | offset 8，4 字节 | shift=0, mask=`0xffffffff` | `targetBits=0x1040c20 shadowBits=0x1043a08` |
| JDK25 compact（`-XX:+UseCompactObjectHeaders`） | 16 / 16 | x=8, touch=12, header=8 | mark word offset 0，8 字节 | shift=42, width=22, mask=`0xfffffc0000000000` | `varyingBits=[42,43,44,45,46,47,48,49,52,56]`, `hashDelta=0x1eb2361b800`, `lockDelta=0x1` |
| JDK25 no-compressed-class-ptrs（一次性） | 24 / 24 | x=16, touch=20, header=16 | offset 8，8 字节 | shift=0, mask=`0xffffffffffffffff` | `targetBits=0x7efdf0607ca0 shadowBits=0x7efdf0615910` |
| JDK27 default（compact） | 16 / 16 | x=8, touch=12, header=8 | mark word offset 0，8 字节 | shift=42, width=22, mask=`0xfffffc0000000000` | `varyingBits=[42,43,44,45,46,47,48,49,52,56]`, `hashDelta=0x1778f27d000`, `lockDelta=0x1` |
| JDK27 noncompact（`-XX:-UseCompactObjectHeaders`） | 24 / 24 | x=12, touch=16, header=12 | offset 8，4 字节 | shift=0, mask=`0xffffffff` | `targetBits=0x1040c20 shadowBits=0x1044000` |

实现细节验证（全部 **已实测**）：
- Shadow 使用 `MethodHandles.privateLookupIn(Target.class, MethodHandles.lookup()).defineClass(shadowBytes)` 定义，日志输出 `SHADOW_DEFINED via=privateLookupIn loader=...AppClassLoader`。
- 每次运行都执行 `SIZE_CHECK`：`Target` 与 `Shadow` 的 `Instrumentation.getObjectSize` 相等（compact 16/16，noncompact 24/24）、Shadow 声明字段数为 0、继承字段 `x`/`touch` 的 offset 与读写正常。
- compact 路径使用 `jdk.internal.misc.Unsafe.compareAndSetLong(obj, 0L, expected, desired)`，desired 仅替换 `header & mask` 为 Shadow 的 klass bits；CAS 后读回头部验证 klass 位，匹配才成功，否则重试（最多 64 次）。
- 基础用例断言 `getClass()==Shadow`、`instanceof Extra`、`hello()=="patched"`、`x` 保留、1,000,000 次调用；且静态场景断言换血前后非 klass 位（低 42 位，包含 hash/lock/age 所在位域）逐位相等。
- monitor 场景（light/heavy）换血前后非 klass 头部位保持不变；heavy 场景实测 `blockedObserved=true`（第二线程进入 BLOCKED 制造竞争并膨胀），light 场景 `blockedObserved=false`。
- hash 场景实测 swap 前 `System.identityHashCode` 写入后换血，identity hash 不变；日志如 `HASH_CASE hash=0x2328c243 headerBefore=0x104311946121801 headerAfter=0x104511946121801`（JDK27 compact）。
- GC、HashMap、wait/notify 场景每轮均输出 `GC_CASE`、`WAIT_NOTIFY_CASE ok`、`HASHMAP_CASE`，全部通过。
- 压力用例每轮 1500 个对象 × 2 轮（young、old/pre-promoted），每轮中途有 2 个并发 worker 线程持续读写 `x`/`touch`、调用 `hello()`、对对象 `synchronized`，并有后台分配线程持续制造垃圾；5 次 `System.gc()` 后全量复核。102 个 stress round 合计统计：`swapFail=0, immediateClassFail=0, revertedToTarget=0, notShadow=0, xBad=0, helloBad=0, extraBad=0, hashBad=0, workerErrors=0`；观测到 GC 计数均增长（每轮至少 +5），单轮最大分配约 2249 MB。**已实测，无静默丢失**。

## 3. ZGC 专项结果与引用来源约束

### 3.1 ZGC 专项用例（已实测）

每个矩阵运行（含所有 JDK/模式/执行/GC 组合）都执行以下 ZGC 专项用例，ZGC 行首先全部运行通过，再运行 G1/Parallel/Serial 对照：

| 专项 | 实现/断言 | 结果 |
| --- | --- | --- |
| ZGC 连续分配垃圾 + 重定位压力 | 后台线程持续分配 `byte[32K]`，`-Xmx256m -XX:ZCollectionInterval=0.05`，GC 计数持续增长 | 所有 ZGC 行 PASS |
| 数千存活对象并发换血 | 每轮 1500 个对象，2 轮共 3000 个/运行；换血后立即断言 `getClass()==Shadow` | 全部 PASS，`swapFail=0`, `immediateClassFail=0` |
| 换血后多个完整 GC 周期复核 | 5 次 `System.gc()` + 后台分配，检查 `getClass()` / `x` / `identityHashCode` / `Extra` / `hello` | 全部 PASS |
| 静默丢失检测 | 统计换血后变回 `Target` 的对象数 `revertedToTarget` 及 `notShadow` | 全部为 **0**（102/102 stress rounds） |
| 并发读写字段/方法/synchronized | 2 个 worker 线程持续读取 `x`、检查并发一致性、调用 `hello()`、操作 `touch`、`synchronized(o)` | `workerErrors=0`，全部 PASS |
| young / old（预先晋升） | `young` 轮直接换血；`old` 轮保持对象存活并先执行多轮 GC/分配后再换血 | 两轮均 PASS（日志含 `round=young` / `round=old`） |
| 全部 ZVerify + ZStress flag | 上述 5 个 `ZVerify*` + `ZStressRelocateInPlace` + `ZStressFastMediumPageAllocation` | JDK25、JDK27 verify 行均 PASS |

### 3.2 ZGC 引用来源约束与验证结果（已实测）

- 约束：换血目标必须通过**普通 Java 引用**取得（经过 ZGC load barrier），禁止使用 JVMTI 返回的 raw address 直接写。
- 本次 PoC **未使用任何 JVMTI 或 native 代码**；所有目标对象都是普通 Java 字段/数组/局部引用。换血前通过 `throughBarrier(obj)` 将引用写入并读回 `static volatile Object RefHolder.ref`，强制经过一次 Java volatile/load-barrier 引用读取；之后把同一个 Java 引用传给 `jdk.internal.misc.Unsafe.compareAndSetLong`（compact）或 klass word CAS（noncompact），CAS 后读回校验，不一致则重试。
- 验证结果：**ZGC 相关 15/15 行 PASS**（JDK25 default/compact/no-compressed + ZGC verify；JDK27 default-compact/noncompact + ZGC verify），无 crash、无 hs_err、无静默丢失（`revertedToTarget=0`、`notShadow=0`）、identityHashCode / 字段 / `getClass()` 在多次 GC 后保持不变。
- JVMTI 枚举/tag 路线：**未使用，未验证**（阶段 3 可选路线；按约束未来若使用 JVMTI，只能用于枚举/tag，换血仍回到 Java 引用）。

## 4. 矩阵结果汇总

总结果：**51/51 PASS，0 FAIL，0 CRASH，0 TIMEOUT，无 hs_err 文件**（`poc/logs/matrix-results.tsv`，52 行含表头）。

按 GC 汇总（**已实测**）：

| GC 维度 | 行数 | PASS | FAIL/CRASH | 说明 |
| --- | --- | --- | --- | --- |
| **ZGC（主路径）** | 15 | **15** | 0 | 含 12 行常规 ZGC + 1 行 JDK25 no-compressed-class-ptrs + 2 行全 ZVerify/ZStress verify |
| G1 | 12 | 12 | 0 | 对照 |
| Parallel | 12 | 12 | 0 | 对照 |
| Serial | 12 | 12 | 0 | 对照 |

矩阵覆盖：
- JDK25：`default`（noncompact/compressed）、`compact`、`no-compressed-class-ptrs`（once）× `-Xint` / default / `-Xcomp` × ZGC / G1 / Parallel / Serial；另加 1 条 no-compressed-class-ptrs ZGC 一次性行与 1 条 ZGC verify 行。
- JDK27：`default-compact`、`noncompact`（`-XX:-UseCompactObjectHeaders` 实测接受）× `-Xint` / default / `-Xcomp` × ZGC / G1 / Parallel / Serial；另加 1 条 ZGC verify 行。
- 所有运行均带 `-javaagent:poc/build/poc-agent.jar`（仅用于 `getObjectSize` 尺寸验证）、`--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`、`-XX:ErrorFile=<run_dir>/hs_err_pid%p.log`。

### 4.1 完整矩阵表（来自 `poc/logs/matrix-results.tsv`）

| JDK | 模式 | 执行 | GC | 结果 | rc | 完整 JVM 参数 |
| --- | --- | --- | --- | --- | --- | --- |
| JDK25 | default | interpreted | ZGC | PASS | 0 | `-Xint -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | default | default | ZGC | PASS | 0 | `-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | default | compiled | ZGC | PASS | 0 | `-Xcomp -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | compact | interpreted | ZGC | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xint -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | compact | default | ZGC | PASS | 0 | `-XX:+UseCompactObjectHeaders -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | compact | compiled | ZGC | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xcomp -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK27 | default-compact | interpreted | ZGC | PASS | 0 | `-Xint -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK27 | default-compact | default | ZGC | PASS | 0 | `-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK27 | default-compact | compiled | ZGC | PASS | 0 | `-Xcomp -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK27 | noncompact | interpreted | ZGC | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xint -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK27 | noncompact | default | ZGC | PASS | 0 | `-XX:-UseCompactObjectHeaders -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK27 | noncompact | compiled | ZGC | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xcomp -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | no-compressed-class-ptrs | default | ZGC | PASS | 0 | `-XX:-UseCompressedClassPointers -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05` |
| JDK25 | default | default | ZGC_verify | PASS | 0 | `-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:+UnlockDiagnosticVMOptions -XX:+ZVerifyForwarding -XX:+ZVerifyMarking -XX:+ZVerifyObjects -XX:+ZVerifyRemembered -XX:+ZVerifyRoots -XX:+ZStressRelocateInPlace -XX:+ZStressFastMediumPageAllocation` |
| JDK27 | default-compact | default | ZGC_verify | PASS | 0 | `-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:+UnlockDiagnosticVMOptions -XX:+ZVerifyForwarding -XX:+ZVerifyMarking -XX:+ZVerifyObjects -XX:+ZVerifyRemembered -XX:+ZVerifyRoots -XX:+ZStressRelocateInPlace -XX:+ZStressFastMediumPageAllocation` |
| JDK25 | default | interpreted | G1 | PASS | 0 | `-Xint -XX:+UseG1GC -Xmx256m` |
| JDK25 | default | default | G1 | PASS | 0 | `-XX:+UseG1GC -Xmx256m` |
| JDK25 | default | compiled | G1 | PASS | 0 | `-Xcomp -XX:+UseG1GC -Xmx256m` |
| JDK25 | compact | interpreted | G1 | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xint -XX:+UseG1GC -Xmx256m` |
| JDK25 | compact | default | G1 | PASS | 0 | `-XX:+UseCompactObjectHeaders -XX:+UseG1GC -Xmx256m` |
| JDK25 | compact | compiled | G1 | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xcomp -XX:+UseG1GC -Xmx256m` |
| JDK27 | default-compact | interpreted | G1 | PASS | 0 | `-Xint -XX:+UseG1GC -Xmx256m` |
| JDK27 | default-compact | default | G1 | PASS | 0 | `-XX:+UseG1GC -Xmx256m` |
| JDK27 | default-compact | compiled | G1 | PASS | 0 | `-Xcomp -XX:+UseG1GC -Xmx256m` |
| JDK27 | noncompact | interpreted | G1 | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xint -XX:+UseG1GC -Xmx256m` |
| JDK27 | noncompact | default | G1 | PASS | 0 | `-XX:-UseCompactObjectHeaders -XX:+UseG1GC -Xmx256m` |
| JDK27 | noncompact | compiled | G1 | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xcomp -XX:+UseG1GC -Xmx256m` |
| JDK25 | default | interpreted | Parallel | PASS | 0 | `-Xint -XX:+UseParallelGC -Xmx256m` |
| JDK25 | default | default | Parallel | PASS | 0 | `-XX:+UseParallelGC -Xmx256m` |
| JDK25 | default | compiled | Parallel | PASS | 0 | `-Xcomp -XX:+UseParallelGC -Xmx256m` |
| JDK25 | compact | interpreted | Parallel | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xint -XX:+UseParallelGC -Xmx256m` |
| JDK25 | compact | default | Parallel | PASS | 0 | `-XX:+UseCompactObjectHeaders -XX:+UseParallelGC -Xmx256m` |
| JDK25 | compact | compiled | Parallel | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xcomp -XX:+UseParallelGC -Xmx256m` |
| JDK27 | default-compact | interpreted | Parallel | PASS | 0 | `-Xint -XX:+UseParallelGC -Xmx256m` |
| JDK27 | default-compact | default | Parallel | PASS | 0 | `-XX:+UseParallelGC -Xmx256m` |
| JDK27 | default-compact | compiled | Parallel | PASS | 0 | `-Xcomp -XX:+UseParallelGC -Xmx256m` |
| JDK27 | noncompact | interpreted | Parallel | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xint -XX:+UseParallelGC -Xmx256m` |
| JDK27 | noncompact | default | Parallel | PASS | 0 | `-XX:-UseCompactObjectHeaders -XX:+UseParallelGC -Xmx256m` |
| JDK27 | noncompact | compiled | Parallel | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xcomp -XX:+UseParallelGC -Xmx256m` |
| JDK25 | default | interpreted | Serial | PASS | 0 | `-Xint -XX:+UseSerialGC -Xmx256m` |
| JDK25 | default | default | Serial | PASS | 0 | `-XX:+UseSerialGC -Xmx256m` |
| JDK25 | default | compiled | Serial | PASS | 0 | `-Xcomp -XX:+UseSerialGC -Xmx256m` |
| JDK25 | compact | interpreted | Serial | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xint -XX:+UseSerialGC -Xmx256m` |
| JDK25 | compact | default | Serial | PASS | 0 | `-XX:+UseCompactObjectHeaders -XX:+UseSerialGC -Xmx256m` |
| JDK25 | compact | compiled | Serial | PASS | 0 | `-XX:+UseCompactObjectHeaders -Xcomp -XX:+UseSerialGC -Xmx256m` |
| JDK27 | default-compact | interpreted | Serial | PASS | 0 | `-Xint -XX:+UseSerialGC -Xmx256m` |
| JDK27 | default-compact | default | Serial | PASS | 0 | `-XX:+UseSerialGC -Xmx256m` |
| JDK27 | default-compact | compiled | Serial | PASS | 0 | `-Xcomp -XX:+UseSerialGC -Xmx256m` |
| JDK27 | noncompact | interpreted | Serial | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xint -XX:+UseSerialGC -Xmx256m` |
| JDK27 | noncompact | default | Serial | PASS | 0 | `-XX:-UseCompactObjectHeaders -XX:+UseSerialGC -Xmx256m` |
| JDK27 | noncompact | compiled | Serial | PASS | 0 | `-XX:-UseCompactObjectHeaders -Xcomp -XX:+UseSerialGC -Xmx256m` |

## 5. 失败/崩溃记录

- 矩阵运行：**无失败、无崩溃、无超时**；`find poc/logs -name 'hs_err_pid*.log'` 结果为空，所有 51 行 `result=PASS`、`rc=0`。
- 因此没有可贴出的 hs_err problematic frame / Java 栈。

## 6. 未验证项

- JVMTI 实例枚举/GetObjectsWithTags 路线：本次未实现、**未验证**（阶段 1 不依赖；遵守 Java 引用换血约束）。
- `--sun-misc-unsafe-memory-access=allow`：本次未传、**未验证**（实测默认 warn 足够，PoC 使用 `jdk.internal.misc.Unsafe`）。
- 阶段 2 字段空隙探测、阶段 3 存活实例枚举、阶段 4 接入现有 Mixin 流程：本阶段尚未开始（避免越界修改现有代码）。
