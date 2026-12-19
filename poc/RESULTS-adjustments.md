# Stage 2 调整结果 — 崩溃定位、IdMode、旁路表优化、加载期预留与 Add-Exports

> 后续策略更新（已实测）：IdMode 暂列为实验项，不进入默认 `ModeSelector`；默认顺序现为
> `direct-field -> fast-side-table`，日志输出 `id=experimental-disabled`。已加载类只换 klass、不加字段；
> 加载期预留 `$mixti_ext` 为主路径。hash/slack 补测见 `poc/RESULTS-hash-slack.md`。

- **环境（已实测）**：Arch Linux x86_64；JDK 25 `25.0.5.1` / JDK 27 `27.0.1.1`。
- **主运行入口**：`poc/run-adjustments.sh`（本次完整运行 exit 0）。
- **产物**：
  - 任务 1 崩溃证据：`poc/logs/adjust-crashes/README.md` 与 hs_err/日志
  - IdMode probe：`poc/logs/adjust-idprobe.tsv`（56 行）及 `adjust-idprobe-*.log`
  - IdMode hash / stress / verify / cleaner：`poc/logs/adjust-idhash-*.log`、`adjust-idstress-*.log`、`adjust-idverify-*.log`、`adjust-idcleaner-*.log`
  - 旁路表微基准：`poc/logs/adjust-sidebench.tsv` 及 `adjust-sidebench-*.log`
  - 模式选择：`poc/logs/adjust-mode-*.log`
  - 加载期预留：`poc/logs/adjust-reserve-*.log`
  - Add-Exports：`poc/logs/adjust-addexports-*.log`
- 标注：**已实测** / **未验证**；任务 1 只列事实，假设单独标注。

## 1. 任务 1：ZGC old 对象换血 + 新增引用字段崩溃定位（已实测）

完整事实记录见 `poc/logs/adjust-crashes/README.md`；源码 `poc/src/poc/shapes/CrashMin.java` 与
`poc/src/poc/shapes/AllIntShapeIntShadow.java`。

- **最小复现**：JDK27.0.1.1，`--add-exports java.base/jdk.internal.misc=ALL-UNNAMED -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:ObjectAlignmentInBytes=32`，单一类 `AllIntShape`、单一对象。
- **步骤事实**：
  - `ext-young`：对象先晋升 old -> 换血为 `AllIntShapeShadow`（新增 `Object $ext`）-> 写入 young `new Object()`。
    - `before-swap`、`after-swap ok=true`、`after-write ... raw=...` 均已打印，换血/写入本身未崩溃；
    - 随后启动后台分配线程，打印 `MARK before-alloc-minor` 后进程崩溃（未打印 `after-alloc-minor` / `after-major-gc`）；
    - 3/3 次运行均崩溃（rc=134），最后 marker 均为 `before-alloc-minor`。
  - 对照 `int`（新增 int `$id` 并写入 42）：3/3 完成（经过 alloc-minor 与 4 轮 `forceGc`）。
  - 对照 `swap-only`（old 换血为带 `$ext` Shadow，不写 `$ext`）：3/3 完成。
  - 对照 `ext-null`（old 换血后 `$ext=null`）：1/1 完成。
- **代表 hs_err（`hs_err_ext-young_1274512.log`）**：
  - JDK27 27.0.1.1，`compact obj headers, z gc, linux-amd64`
  - `SIGSEGV (0xb)`，`si_code=1 (SEGV_MAPERR)`，`si_addr=0x1`
  - 当前线程 `WorkerThread "ZWorkerOld#0"`（GC VM 线程，无 Java frames）
  - Problematic frame：`V  [libjvm.so+0xe9da32]`
  - Native frames：`libjvm.so+0xe9da32, +0xe9bc85, +0xe9c8fb, +0xe9d04c, +0xe4aea2, +0xa8f338`，`libc+0x98042`
  - hs_err 事实：`RBX` 被标为 `bad zpointer: decoded 0x00000400032580c0`，`R13=0x00000400032580c0` 标为 `not in heap`；
    old 对象 `0x0000040002224780` 的 dump 为 `AllIntShapeShadow`，`$ext @40 null klass (0x00800064b0181930)`。
- **假设（未验证）**：可能与 old 对象持有 young 引用时 ZGC remembered-set/引用更新或移动后访问失效 zpointer 有关；现有日志不足以确定 JVM 内部根因。

## 2. 任务 2：IdMode（int `$id` 句柄模式，已实测）

### 2.1 实现

- 新增 `src/main/java/io/mikaple/mixti/shadow/IdMode.java`；影子类只声明 `int $id`。
- `FieldLayoutProbe.probeIntHandle` 沿用 Stage 2 探测：要求 `$id` 为 int、实例大小不变、原有字段 offset 一致、无重叠、在对象内、`tailSlack >= 4`；
  实际也检测到并使用 interior padding（padded32 compact 下的 `multi-level`/`mc-like-24`，`placement=interiorPadding`）。
- slots 数组：`AtomicReferenceArray<Slot>` 按 id 索引，正常 `get/set` 使用 VarHandle `$id` `getAcquire`/`compareAndSet` 与 `AtomicReferenceArray`/`ConcurrentHashMap`，无锁读写；仅数组扩容加一次锁。
- slot 分配：`ConcurrentLinkedQueue` 复用 id + `AtomicInteger` 新 id；CAS 成功发布 id 后才注册 `Cleaner`，Cleaner 回收时清 slot 并把 id 放回 free 队列；实际测试 `before=0 during=1 after=0`。
- 换血前 `$id` 区域为 0：`IdModeMain` 在 basic、stress 每个对象及 hash 场景换血前都断言 `Unsafe.getInt(obj, handleOffset) == 0`；
  全部日志 `idZeroBeforeFail=0`、`idZeroAfterFail=0`。
- 新增 7 个 IdMode Shadow 类（`*IdShadow.java`），均只增加 `public int $id;`。

### 2.2 4 字节 slack 命中率与 slack 字节数（已实测）

表中每格为 `tailSlack 字节数 ✓/✗`（✓ = 4 字节 `$id` 可放、实例大小不变；✗ = 不可用）。
命中率按 7 个 Stage 2 shape 统计：

| JDK / header | GC | all-int | with-long | with-byte | multi-level | mc-like-24 | mc-like-40 | mc-like-56 | 命中率 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| JDK25 default | G1 | 4 ✓ | 7 ✓ | 1 ✗ | 4 ✓ | 4 ✓ | 6 ✓ | 7 ✓ | **6/7** |
| JDK25 default | ZGC | 4 ✓ | 7 ✓ | 1 ✗ | 0 ✗ | 0 ✗ | 2 ✗ | 3 ✗ | **2/7** |
| JDK25 compact | G1 | 0 ✗ | 3 ✗ | 5 ✓ | 0 ✗ | 0 ✗ | 2 ✗ | 3 ✗ | **1/7** |
| JDK25 compact | ZGC | 0 ✗ | 3 ✗ | 5 ✓ | 0 ✗ | 0 ✗ | 6 ✓ | 7 ✓ | **3/7** |
| JDK27 default-compact | G1 | 0 ✗ | 3 ✗ | 5 ✓ | 0 ✗ | 0 ✗ | 2 ✗ | 3 ✗ | **1/7** |
| JDK27 default-compact | ZGC | 0 ✗ | 3 ✗ | 5 ✓ | 0 ✗ | 0 ✗ | 6 ✓ | 7 ✓ | **3/7** |
| JDK27 noncompact | G1 | 4 ✓ | 7 ✓ | 1 ✗ | 4 ✓ | 4 ✓ | 6 ✓ | 7 ✓ | **6/7** |
| JDK27 noncompact | ZGC | 4 ✓ | 7 ✓ | 1 ✗ | 0 ✗ | 0 ✗ | 2 ✗ | 3 ✗ | **2/7** |

完整每行含 target/shadow size、maxFieldEnd、handleOffset、reason 的 TSV 在 `poc/logs/adjust-idprobe.tsv`。
JDK25 与 JDK27 在相同 header 模式下结果一致；ZGC 默认对齐下命中率不再像 `$ext` 那样全灭（2/7 或 3/7）。

### 2.3 ZGC / VVerify stress 与 old-age 直接换血（已实测）

- **stress 矩阵**：4 种 JDK/header ×（G1 默认 alignment 80 对象、ZGC 默认 alignment 80 对象、ZGC padded32 50 对象）= 12 组；
  每组含 young 轮和 **old-direct 轮**：先晋升 old -> 直接换血为 IdShadow -> 断言 `$id` 为 0 -> 写入 IdMode payload -> 触发 minor GC + 4 轮 major GC 后复核。
  共 **100 个 stress round**（50 个 old-direct），50/50 old-direct 在写 payload 后 `minorGc` 增长，所有计数器均为 0：
  `swapFail=0 immediateClassFail=0 idZeroBeforeFail=0 idZeroAfterFail=0 revertedToTarget=0 notShadow=0 sizeBad=0 fieldBad=0 helloBad=0 hashBad=0 idRawBad=0 idValueBad=0 weakBad=0 workerBad=0`。
- **ZVerify**：4 种 JDK/header ×（ZGC 默认 alignment + ZGC padded32，各 5 对象）共 8 组，全部启用
  `-XX:+UnlockDiagnosticVMOptions -XX:+ZVerifyForwarding -XX:+ZVerifyMarking -XX:+ZVerifyObjects -XX:+ZVerifyRemembered -XX:+ZVerifyRoots -XX:+ZStressRelocateInPlace -XX:+ZStressFastMediumPageAllocation`；
  共 **72 个 stress round**（36 old-direct，36/36 `minorGc` 增长），全部通过、所有计数器 0。
- 全部 172 个 IdMode stress round 累计 `allocatedMb` 约 267,127 MB（日志值相加）；无 `SEVERE_DEFECT`、无 `hs_err`、无 GC 线程崩溃。
- **Cleaner**：JDK25 compact G1、JDK27 compact ZGC 均 `before=0 during=1 after=0`（slot 被回收）。

### 2.4 compact headers + identityHashCode + GC 移动专项（已实测，未发现冲突）

`IdModeMain hash` 场景（`WithByteShape` / `WithByteShapeIdShadow`，compact target 16 / shadow 16，`$id` offset 12）：
- 场景 A：先取 `identityHashCode` -> 强制分配/GC 移动 -> 换血 -> 写 `$id`/IdMode -> 再强制分配/GC 移动；
- 场景 B：先换血 -> 换血后取 `identityHashCode` -> 写 `$id`/IdMode -> 强制分配/GC 移动；
- 断言 hash 不变、`$id` raw int 不被覆盖、原有字段不变、IdMode payload 存活且可读写。

结果（已实测）：

| JDK / GC | 场景 A hash (id) | 场景 B hash (id) | 结果 |
| --- | --- | --- | --- |
| JDK25 compact G1 | `521645586` (id=1), gc 0->3 | `87285178` (id=2), gc 13->26 | `ID_HASH_PASS` |
| JDK25 compact ZGC（ZVerify flags） | `1174361318` (id=1), gc 9->31 | `1323468230` (id=2), gc 66->117 | `ID_HASH_PASS` |
| JDK27 compact G1 | `2052001577` (id=1), gc 0->13 | `355629945` (id=2), gc 21->30 | `ID_HASH_PASS` |
| JDK27 compact ZGC（ZVerify flags） | `2052001577` (id=1), gc 9->25 | `355629945` (id=2), gc 48->71 | `ID_HASH_PASS` |

**结论（已实测）**：本次 compact headers 专项没有暴露 hash 与 `$id` 冲突；`$id`、hash、字段均未被覆盖。
说明：未直接读取对象地址来证明物理移动；通过多轮分配驱动 GC（ZGC 运行附加 ZVerify flags）并确认 GC 计数增长。

## 3. 任务 3：旁路表优化与微基准（已实测）

- 新增 `FastSideTable.java`（64 个 stripe，每 stripe 独立 `ConcurrentHashMap<WeakKey, ...>` 与 `ReferenceQueue`，无全局 `synchronized`；
  每线程复用 `LookupKey` 与 `StorageKeys` 字符串缓存），静态方法 `getSide/setSide` 与 `ShadowSupport` 签名/语义一致；
  `FastSideTableMode.java` 提供 `StorageMode` 适配；未修改既有 `ShadowSupport` 任何语义。
- `FastSideTableParityMain` 在 JDK25 与 JDK27 均通过：absent/null/多 mixin/多 field/identity（equals 相等对象隔离）/null target NPE/8 线程并发均与 `ShadowSupport` 对齐。
- 微基准 `SideBenchMain`：64 boxes/线程，单线程 2,000,064 ops/轮，8 线程总计 4,000,256 ops/轮，300k 预热 + 3 轮取中位数；
  `old-shadow-support`=`ShadowSupport.getSide/setSide`，`fast-side-table`=`FastSideTable.getSide/setSide`，
  `id`=`IdMode.get/set`（BoxId 继承 BoxIdBase 后 `$id` offset=12），`direct`=直接 `$ext` 字段。

| JDK / GC | 策略 | 1 线程 median ns/op（3 rounds） | 8 线程 median ns/op（3 rounds） |
| --- | --- | ---: | ---: |
| JDK25 G1 | old-shadow-support | 85.176 (85.18,85.04,85.67) | 257.938 (250.73,257.94,262.17) |
| JDK25 G1 | fast-side-table | 35.967 (39.51,35.97,32.29) | 8.966 (13.19,8.97,7.34) |
| JDK25 G1 | id | 25.452 (26.70,25.45,25.32) | 8.091 (10.17,8.09,7.99) |
| JDK25 G1 | direct | 1.546 (1.20,1.55,1.55) | 0.383 (0.47,0.35,0.38) |
| JDK27 G1 | old-shadow-support | 80.448 (80.45,81.12,76.64) | 263.472 (257.67,263.47,264.25) |
| JDK27 G1 | fast-side-table | 33.689 (39.95,33.69,32.25) | 7.607 (15.01,7.22,7.61) |
| JDK27 G1 | id | 25.138 (26.44,25.13,25.14) | 7.942 (13.89,7.94,6.21) |
| JDK27 G1 | direct | 1.208 (1.15,1.21,1.25) | 0.450 (0.58,0.45,0.29) |
| JDK25 ZGC | old-shadow-support | 93.367 (101.43,93.37,82.47) | 261.885 (260.81,269.18,261.89) |
| JDK25 ZGC | fast-side-table | 42.272 (42.27,45.05,40.24) | 14.646 (26.55,14.65,9.19) |
| JDK25 ZGC | id | 38.168 (38.17,39.48,35.13) | 12.109 (12.11,9.37,12.66) |
| JDK25 ZGC | direct | 1.055 (1.11,1.06,1.03) | 0.305 (0.43,0.31,0.26) |
| JDK27 ZGC | old-shadow-support | 90.950 (112.35,90.95,82.85) | 291.020 (268.05,291.02,306.05) |
| JDK27 ZGC | fast-side-table | 42.391 (42.39,49.33,38.56) | 20.715 (30.25,20.72,18.66) |
| JDK27 ZGC | id | 35.255 (35.66,34.47,35.25) | 17.255 (24.08,9.80,17.25) |
| JDK27 ZGC | direct | 1.103 (1.10,1.02,1.25) | 0.383 (0.33,0.38,0.42) |

观察（已实测，手写短基准非 JMH）：
- `fast-side-table` 单线程约为旧 `ShadowSupport` 的 2.2–2.4 倍快（33–42 vs 80–93 ns/op）；8 线程从 258–291 降到 7.6–20.7 ns/op（约 14–34 倍）。
- `id` 单线程 25–38 ns/op、8 线程 7.9–17.3 ns/op，是间接模式中最快；`direct` 约 1.1–1.5 ns/op 单线程、0.3–0.45 ns/op 8 线程。

## 4. 任务 4：模式选择顺序与日志（已实测）

- 新增 `DirectFieldMode`、`ModeSelector`；本节为调整前实测记录（当时顺序 `direct-field` -> `id` -> `fast-side-table`）。后续已按新策略将 IdMode 移出默认选择，当前默认顺序为 `direct-field` -> `fast-side-table`，日志见更新后的 `poc/logs/adjust-mode-*.log`。
  每次选择都会通过 `System.Logger` 输出选中模式、顺序、每个候选的可用/不可用原因（无 `$mixti_ext`、`$id` 增长、tailSlack 不足等），并返回 `Selection`。
- 实际日志：
  - `adjust-mode-direct.log`（JDK27 + ReserveAgent）：`selected direct-field`；`id=not-selected: higher-priority direct-field is available`；`fast-side-table=available(not-selected)`。
  - `adjust-mode-id.log`（JDK25 compact G1）：`direct-field=unavailable: target has no load-time reserved $mixti_ext field`；`id=available(selected): $id range [12,16)...`；`fast-side-table=available(not-selected)`。
  - `adjust-mode-fallback.log`（JDK27 G1 compact）：`direct-field=unavailable: ...`；`id=unavailable: adding $id grows instance size from 40 to 48`；`fast-side-table=available(selected): only remaining mode`。

## 5. 任务 5：加载期预留 `$mixti_ext`（premain，ZGC，已实测）

- `poc/src/poc/ReserveAgent.java` 是 premain agent，用 ASM 在目标类首次加载时插入 `public Object $mixti_ext`；
  `ReserveTarget` 被实际转换（`RESERVE_AGENT transformed=poc.shapes.ReserveTarget`），字段检查：
  `declared=public java.lang.Object poc.shapes.ReserveTarget.$mixti_ext fieldOffset=40 targetSize=48 shadowSize=48`。
- `ReserveMain` 在 ZGC 下测试：目标类有加载期预留字段；Shadow subclass 不再声明字段（`shadow.getDeclaredFields().length == 0`）；
  basic/young/old-direct 轮均通过；old-direct 轮在对象为 Target 时先晋升，再换血为 Shadow 写入 young payload；
  `ModeSelector` 自动选择 `direct-field`。
- 运行矩阵：4 种 JDK/header ×（stress 50 对象 + ZVerify 5 对象），共 8 组、**16 个 stress round**（8 old-direct，全部 `minorGc` 增长）；
  `sizeBad=0 fieldBad=0 hashBad=0 weakBad=0 valueBad=0 workerBad=0 fieldNullBeforeFail=0`，全部 `RESERVE_PASS`；
  ZVerify 组使用全部 5 个 `ZVerify*` + 2 个 `ZStress*` flags。**无崩溃**（覆盖 JDK25/JDK27、compact/noncompact 的 ZGC 配置），符合合法加载期改动预期。
- `$mixti_ext` 在 basic/stress 写入前均为 null；所有轮 `getObjectSize` 前后一致（target/shadow 均 48 字节）。

## 6. 任务 6：Add-Exports 去掉运行时 `--add-exports`（已实测）

- `poc/src/poc/AddExportsAgent.java` 在 premain 调用：
  ```
  instrumentation.redefineModule(java.base,
      Set.of(), Map.of("jdk.internal.misc", Set.of(unnamedModule)),
      Map.of(), Set.of(), Map.of());
  ```
- JDK25 与 JDK27 均实测成功（无启动参数 `--add-exports`）：
  - `poc.AddExportsProbe`：`ADDEXPORTS_AGENT_OK ...` + `ADDEXPORTS_PROBE_OK value=0x12345678 offset=12`（JDK25）/`offset=8`（JDK27），exit 0。
  - 真实 PoC `IdModeMain probe`（双 agent：AddExportsAgent + PocAgent，无 `--add-exports`）：JDK25/JDK27 均输出 7 条 `IDPROBE`，exit 0。
- 说明：PoC 的 `javac` 编译仍使用 `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`（编译期参数）；运行时启动参数已成功去掉。

## 7. 严重缺陷判据检查（已实测）

本次调整的正常/验证运行中没有出现 `getObjectSize` 变化、字段值错乱、hash 被覆盖、GC 线程崩溃或 `SEVERE_DEFECT`；
因此没有触发“立即停止”条件，后续用例按计划完成。任务 1 的 old `$ext` 崩溃是已单独记录并隔离的已知问题，
不属于本次新特性通过路径；任务 2 的 hash 专项失败条件也未发生（4/4 PASS）。

## 8. 未验证 / 未解决

- 任务 1 的 old Target -> 新增引用字段 Shadow + young 引用的 ZGC 崩溃根因**未解决**；仅完成单对象最小复现与事实记录。
- IdMode / FastSideTable / DirectFieldMode 尚未接入真实 Mixti 运行时与 Minecraft 类，真实端到端行为**未验证**。
- IdMode 仅测试 7 个 shapes 和上述 JDK/header/GC 配置；其他对齐、多 int handle、并发多线程同时首次分配 slot/Cleaner 竞争等**未验证**。
- 微基准为手写短基准（非 JMH），长期吞吐与真实 Mixin 调用路径**未验证**。
- Add-Exports 仅验证 `jdk.internal.misc` 到未命名模块；其他内部包/其他模块、以及无 `javac --add-exports` 的编译流程**未验证**。
