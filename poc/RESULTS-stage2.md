# Stage 2 RESULTS — 字段空隙探测、`$ext`/SideTable 选择与 ZGC safety

- **环境（已实测）**：Arch Linux x86_64；JDK 25 `25.0.5.1`（`/usr/lib/jvm/java-25-openjdk`）；
  JDK 27 `27.0.1.1`（`/usr/lib/jvm/java-27-openjdk`）。
- **运行入口**：`poc/run-stage2.sh`（本次完整运行 exit 0）。
- **产物**：
  - `poc/logs/stage2-probe.tsv`（56 条 shape 探测行 + 表头）
  - `poc/logs/stage2-probe-padded32.tsv`（28 条 padded32 探测行 + 表头）
  - `poc/logs/stage2-safety-*.log` / `*.command`（16 组 safety 运行）
  - `poc/logs/stage2-bench.tsv`、`poc/logs/stage2-bench-*.log`（含 `-XX:+PrintInlining` 日志）
  - `poc/logs/stage2-crashes/`（失败/崩溃证据，见该目录 `README.md`）
- 本文每条结论标注 **已实测** / **未验证** / **未解决**。

## 1. 实现摘要（已实测可编译、运行）

新增主代码全部位于新包 `io.mikaple.mixti.shadow`，未修改任何既有 `src/main/java` 源文件：

| 文件 | 作用 |
| --- | --- |
| `FieldLayoutProbe.java` | 用 `sun.misc.Unsafe` 读取目标/Shadow 字段 offset、引用大小 `arrayIndexScale(Object[].class)`，用 `Instrumentation.getObjectSize` 读取实例大小；推导 compact/noncompact header；计算 `maxFieldEnd`、`tailSlack = targetSize - maxFieldEnd`、`$ext` offset/大小、是否与目标字段重叠、原有字段 offset 是否一致、`extInSlack` 与原因（含 `placement=tailSlack` / `interiorPadding`）。 |
| `StorageMode.java` | 统一接口：`name()`、`get(target, mixin, field)`、`set(target, mixin, field, value)`。 |
| `ExtMode.java` | 通过 `MethodHandles.privateLookupIn(shadowClass, ...).findVarHandle(shadowClass, "$ext", Object.class)` 读写 `$ext`，`VarHandle.set` 触发 GC store barrier；`$ext` 中存 `ConcurrentHashMap` bucket；首次创建 bucket 时在 `synchronized(target)` 内 double-check。 |
| `SideTableMode.java` | 直接委托既有 `ShadowSupport.getSide` / `ShadowSupport.setSide`（未复制实现）。 |
| `StorageModeSelector.java` | `FieldLayoutProbe.probe` 后按 `extUsable` 自动选择 `ExtMode` 或 `SideTableMode`；通过 `System.Logger` 输出选择、原因与 layout，并返回 `Selection`。 |

Stage 2 harness 的关键安全细节（已实测）：

- 在把 Target 实例换血为声明了引用字段 `$ext` 的 Shadow **之前**，`Stage2Main` 先在 Target 状态下用 raw null 写入清零 slack 槽位，
  防止换血与首次 `ExtMode.set` 之间发生 GC 时把 padding 中的残留字节当成 oop 扫描。
- 所有 `$ext` 读写通过 `VarHandle`（`ExtMode`）完成；GC/weak-reference 断言验证 bucket 与 payload 存活、identity 不变、reads/writes 正确。
- `old` 轮流程：保持对象存活并先清零槽位 -> **young 阶段**换血 -> 4 轮强制 GC + 后台分配（`promoteGc`/`minorGc` 增长）使其晋升 -> 再写入 young `$ext` bucket/payload -> 后台分配触发 minor GC + 3 次 `System.gc()` -> 弱引用与字段复核。
  该流程专门覆盖 **old-gen 对象持有 young `$ext` 对象** 的 remembered-set/store-barrier 场景。
- `StorageModeSelector` 的选择日志在 safety 日志中实际出现（`信息: [Mixti][shadow] selected ...`），`Stage2Main` 同时打印 `SELECT\t...` 行。

## 2. 字段空隙探测结果（已实测）

模式说明：
- `JDK25 default`：noncompact + compressed klass，`refSize=4`；`JDK25 compact`：`-XX:+UseCompactObjectHeaders`，`refSize=4`。
- `JDK27 default-compact`：默认 compact header，`refSize=4`；`JDK27 noncompact`：`-XX:-UseCompactObjectHeaders`，`refSize=4`。
- ZGC（两 JDK）：`UseCompressedOops=false` -> `refSize=8`；默认 `ObjectAlignmentInBytes=8`。
- `ZGC-padded32`：仅作为 slack 安全测试 harness 的**特殊配置** `-XX:ObjectAlignmentInBytes=32`（不是默认 ZGC 布局）。

所有探测行均满足 `overlaps=false`、`other_fields_same=true`；所有可放入的 shape 的 placement 均为 `tailSlack`（本次 shapes 未出现 `interiorPadding`）。

### 2.1 G1 / 默认 alignment（`-XX:+UseG1GC -Xmx256m`）

| JDK / header 模式 | shape | target / shadow (B) | maxFieldEnd | tailSlack (B) | refSize | $ext offset (size) | inSlack | 说明 / placement |
| --- | --- | --- | ---: | ---: | ---: | --- | --- | --- |
| JDK25 default | all-int | 48 / 48 | 44 | 4 | 4 | 44 (4) | true | `placement=tailSlack [44,48)` |
| JDK25 default | with-long | 40 / 40 | 33 | 7 | 4 | 36 (4) | true | `placement=tailSlack [36,40)` |
| JDK25 default | with-byte | 16 / 24 | 15 | 1 | 4 | 16 (4) | false | grows `16->24` |
| JDK25 default | multi-level | 64 / 64 | 60 | 4 | 4 | 60 (4) | true | `placement=tailSlack [60,64)` |
| JDK25 default | mc-like-24 | 112 / 112 | 108 | 4 | 4 | 108 (4) | true | `placement=tailSlack [108,112)` |
| JDK25 default | mc-like-40 | 192 / 192 | 186 | 6 | 4 | 188 (4) | true | `placement=tailSlack [188,192)` |
| JDK25 default | mc-like-56 | 264 / 264 | 257 | 7 | 4 | 260 (4) | true | `placement=tailSlack [260,264)` |
| JDK25 compact | all-int | 40 / 48 | 40 | 0 | 4 | 40 (4) | false | grows `40->48` |
| JDK25 compact | with-long | 32 / 40 | 29 | 3 | 4 | 32 (4) | false | grows `32->40` |
| JDK25 compact | with-byte | 16 / 16 | 11 | 5 | 4 | 12 (4) | true | `placement=tailSlack [12,16)` |
| JDK25 compact | multi-level | 56 / 64 | 56 | 0 | 4 | 56 (4) | false | grows `56->64` |
| JDK25 compact | mc-like-24 | 104 / 112 | 104 | 0 | 4 | 104 (4) | false | grows `104->112` |
| JDK25 compact | mc-like-40 | 184 / 192 | 182 | 2 | 4 | 184 (4) | false | grows `184->192` |
| JDK25 compact | mc-like-56 | 256 / 264 | 253 | 3 | 4 | 256 (4) | false | grows `256->264` |
| JDK27 default-compact | all-int | 40 / 48 | 40 | 0 | 4 | 40 (4) | false | grows `40->48` |
| JDK27 default-compact | with-long | 32 / 40 | 29 | 3 | 4 | 32 (4) | false | grows `32->40` |
| JDK27 default-compact | with-byte | 16 / 16 | 11 | 5 | 4 | 12 (4) | true | `placement=tailSlack [12,16)` |
| JDK27 default-compact | multi-level | 56 / 64 | 56 | 0 | 4 | 56 (4) | false | grows `56->64` |
| JDK27 default-compact | mc-like-24 | 104 / 112 | 104 | 0 | 4 | 104 (4) | false | grows `104->112` |
| JDK27 default-compact | mc-like-40 | 184 / 192 | 182 | 2 | 4 | 184 (4) | false | grows `184->192` |
| JDK27 default-compact | mc-like-56 | 256 / 264 | 253 | 3 | 4 | 256 (4) | false | grows `256->264` |
| JDK27 noncompact | all-int | 48 / 48 | 44 | 4 | 4 | 44 (4) | true | `placement=tailSlack [44,48)` |
| JDK27 noncompact | with-long | 40 / 40 | 33 | 7 | 4 | 36 (4) | true | `placement=tailSlack [36,40)` |
| JDK27 noncompact | with-byte | 16 / 24 | 15 | 1 | 4 | 16 (4) | false | grows `16->24` |
| JDK27 noncompact | multi-level | 64 / 64 | 60 | 4 | 4 | 60 (4) | true | `placement=tailSlack [60,64)` |
| JDK27 noncompact | mc-like-24 | 112 / 112 | 108 | 4 | 4 | 108 (4) | true | `placement=tailSlack [108,112)` |
| JDK27 noncompact | mc-like-40 | 192 / 192 | 186 | 6 | 4 | 188 (4) | true | `placement=tailSlack [188,192)` |
| JDK27 noncompact | mc-like-56 | 264 / 264 | 257 | 7 | 4 | 260 (4) | true | `placement=tailSlack [260,264)` |

### 2.2 ZGC / 默认 alignment（`-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:ZCollectionIntervalMinor=0.05`）

| JDK / header 模式 | shape | target / shadow (B) | maxFieldEnd | tailSlack (B) | refSize | $ext offset (size) | inSlack | 说明 / placement |
| --- | --- | --- | ---: | ---: | ---: | --- | --- | --- |
| JDK25 default | all-int | 48 / 56 | 44 | 4 | 8 | 48 (8) | false | grows `48->56` |
| JDK25 default | with-long | 40 / 48 | 33 | 7 | 8 | 40 (8) | false | grows `40->48` |
| JDK25 default | with-byte | 16 / 24 | 15 | 1 | 8 | 16 (8) | false | grows `16->24` |
| JDK25 default | multi-level | 72 / 80 | 72 | 0 | 8 | 72 (8) | false | grows `72->80` |
| JDK25 default | mc-like-24 | 144 / 152 | 144 | 0 | 8 | 144 (8) | false | grows `144->152` |
| JDK25 default | mc-like-40 | 240 / 248 | 238 | 2 | 8 | 240 (8) | false | grows `240->248` |
| JDK25 default | mc-like-56 | 344 / 352 | 341 | 3 | 8 | 344 (8) | false | grows `344->352` |
| JDK25 compact | all-int | 40 / 48 | 40 | 0 | 8 | 40 (8) | false | grows `40->48` |
| JDK25 compact | with-long | 32 / 40 | 29 | 3 | 8 | 32 (8) | false | grows `32->40` |
| JDK25 compact | with-byte | 16 / 24 | 11 | 5 | 8 | 16 (8) | false | grows `16->24` |
| JDK25 compact | multi-level | 72 / 80 | 72 | 0 | 8 | 72 (8) | false | grows `72->80` |
| JDK25 compact | mc-like-24 | 144 / 152 | 144 | 0 | 8 | 144 (8) | false | grows `144->152` |
| JDK25 compact | mc-like-40 | 240 / 248 | 234 | 6 | 8 | 240 (8) | false | grows `240->248` |
| JDK25 compact | mc-like-56 | 344 / 352 | 337 | 7 | 8 | 344 (8) | false | grows `344->352` |
| JDK27 default-compact | all-int | 40 / 48 | 40 | 0 | 8 | 40 (8) | false | grows `40->48` |
| JDK27 default-compact | with-long | 32 / 40 | 29 | 3 | 8 | 32 (8) | false | grows `32->40` |
| JDK27 default-compact | with-byte | 16 / 24 | 11 | 5 | 8 | 16 (8) | false | grows `16->24` |
| JDK27 default-compact | multi-level | 72 / 80 | 72 | 0 | 8 | 72 (8) | false | grows `72->80` |
| JDK27 default-compact | mc-like-24 | 144 / 152 | 144 | 0 | 8 | 144 (8) | false | grows `144->152` |
| JDK27 default-compact | mc-like-40 | 240 / 248 | 234 | 6 | 8 | 240 (8) | false | grows `240->248` |
| JDK27 default-compact | mc-like-56 | 344 / 352 | 337 | 7 | 8 | 344 (8) | false | grows `344->352` |
| JDK27 noncompact | all-int | 48 / 56 | 44 | 4 | 8 | 48 (8) | false | grows `48->56` |
| JDK27 noncompact | with-long | 40 / 48 | 33 | 7 | 8 | 40 (8) | false | grows `40->48` |
| JDK27 noncompact | with-byte | 16 / 24 | 15 | 1 | 8 | 16 (8) | false | grows `16->24` |
| JDK27 noncompact | multi-level | 72 / 80 | 72 | 0 | 8 | 72 (8) | false | grows `72->80` |
| JDK27 noncompact | mc-like-24 | 144 / 152 | 144 | 0 | 8 | 144 (8) | false | grows `144->152` |
| JDK27 noncompact | mc-like-40 | 240 / 248 | 238 | 2 | 8 | 240 (8) | false | grows `240->248` |
| JDK27 noncompact | mc-like-56 | 344 / 352 | 341 | 3 | 8 | 344 (8) | false | grows `344->352` |

ZGC 默认 alignment 下这些 shapes 全部 fallback（`inSlack=false`）：因为 `refSize=8`，而 tail slack 最大为 7 字节（非 compact 多数为 0–7），加 `$ext` 必然使实例增大 8 字节。这是**预期 fallback**，不是失败。

### 2.3 ZGC 特殊 padded32（`-XX:ObjectAlignmentInBytes=32`，仅用于 slack/ZVerify 测试）

| JDK / header 模式 | shape | target / shadow (B) | maxFieldEnd | tailSlack (B) | refSize | $ext offset (size) | inSlack | 说明 / placement |
| --- | --- | --- | ---: | ---: | ---: | --- | --- | --- |
| JDK25 default | all-int | 64 / 64 | 44 | 20 | 8 | 48 (8) | true | `placement=tailSlack [48,56)` |
| JDK25 default | with-long | 64 / 64 | 33 | 31 | 8 | 40 (8) | true | `placement=tailSlack [40,48)` |
| JDK25 default | with-byte | 32 / 32 | 15 | 17 | 8 | 16 (8) | true | `placement=tailSlack [16,24)` |
| JDK25 default | multi-level | 96 / 96 | 72 | 24 | 8 | 72 (8) | true | `placement=tailSlack [72,80)` |
| JDK25 default | mc-like-24 | 160 / 160 | 144 | 16 | 8 | 144 (8) | true | `placement=tailSlack [144,152)` |
| JDK25 default | mc-like-40 | 256 / 256 | 238 | 18 | 8 | 240 (8) | true | `placement=tailSlack [240,248)` |
| JDK25 default | mc-like-56 | 352 / 352 | 341 | 11 | 8 | 344 (8) | true | `placement=tailSlack [344,352)` |
| JDK25 compact | all-int | 64 / 64 | 40 | 24 | 8 | 40 (8) | true | `placement=tailSlack [40,48)` |
| JDK25 compact | with-long | 32 / 64 | 29 | 3 | 8 | 32 (8) | false | grows `32->64` |
| JDK25 compact | with-byte | 32 / 32 | 11 | 21 | 8 | 16 (8) | true | `placement=tailSlack [16,24)` |
| JDK25 compact | multi-level | 96 / 96 | 72 | 24 | 8 | 72 (8) | true | `placement=tailSlack [72,80)` |
| JDK25 compact | mc-like-24 | 160 / 160 | 144 | 16 | 8 | 144 (8) | true | `placement=tailSlack [144,152)` |
| JDK25 compact | mc-like-40 | 256 / 256 | 234 | 22 | 8 | 240 (8) | true | `placement=tailSlack [240,248)` |
| JDK25 compact | mc-like-56 | 352 / 352 | 337 | 15 | 8 | 344 (8) | true | `placement=tailSlack [344,352)` |
| JDK27 default-compact | all-int | 64 / 64 | 40 | 24 | 8 | 40 (8) | true | `placement=tailSlack [40,48)` |
| JDK27 default-compact | with-long | 32 / 64 | 29 | 3 | 8 | 32 (8) | false | grows `32->64` |
| JDK27 default-compact | with-byte | 32 / 32 | 11 | 21 | 8 | 16 (8) | true | `placement=tailSlack [16,24)` |
| JDK27 default-compact | multi-level | 96 / 96 | 72 | 24 | 8 | 72 (8) | true | `placement=tailSlack [72,80)` |
| JDK27 default-compact | mc-like-24 | 160 / 160 | 144 | 16 | 8 | 144 (8) | true | `placement=tailSlack [144,152)` |
| JDK27 default-compact | mc-like-40 | 256 / 256 | 234 | 22 | 8 | 240 (8) | true | `placement=tailSlack [240,248)` |
| JDK27 default-compact | mc-like-56 | 352 / 352 | 337 | 15 | 8 | 344 (8) | true | `placement=tailSlack [344,352)` |
| JDK27 noncompact | all-int | 64 / 64 | 44 | 20 | 8 | 48 (8) | true | `placement=tailSlack [48,56)` |
| JDK27 noncompact | with-long | 64 / 64 | 33 | 31 | 8 | 40 (8) | true | `placement=tailSlack [40,48)` |
| JDK27 noncompact | with-byte | 32 / 32 | 15 | 17 | 8 | 16 (8) | true | `placement=tailSlack [16,24)` |
| JDK27 noncompact | multi-level | 96 / 96 | 72 | 24 | 8 | 72 (8) | true | `placement=tailSlack [72,80)` |
| JDK27 noncompact | mc-like-24 | 160 / 160 | 144 | 16 | 8 | 144 (8) | true | `placement=tailSlack [144,152)` |
| JDK27 noncompact | mc-like-40 | 256 / 256 | 238 | 18 | 8 | 240 (8) | true | `placement=tailSlack [240,248)` |
| JDK27 noncompact | mc-like-56 | 352 / 352 | 341 | 11 | 8 | 344 (8) | true | `placement=tailSlack [344,352)` |

### 2.4 compact / noncompact 差异摘要（已实测）

- **非 compact（JDK25 default / JDK27 noncompact）**，G1 默认 alignment：7 个 shapes 中 6 个可放（`all-int`、`with-long`、`multi-level`、3 个 `mc-like`），仅 `with-byte` 从 16 增至 24 字节，fallback。
- **compact（JDK25 compact / JDK27 default-compact）**，G1 默认 alignment：只有 `with-byte` 可放（16/16，`$ext` offset 12，tailSlack 5）；其余 6 个均增加 8 字节，fallback。
- 同一 JDK 上 compact/noncompact 会改变 tailSlack 和 `$ext` 可用性；JDK25 与 JDK27 在相同 header 模式下探测结果一致。
- ZGC padded32 下：noncompact 头 7/7 可放（包括 `with-long` 64/64，offset 40）；compact 头只有 6/7 可放，`with-long` 从 32 增至 64，fallback。

## 3. Safety / ZGC stress + ZVerify 结果（已实测）

16 组 safety 运行全部 PASS；共 **132 个 stress round**（66 young + 66 old），所有行均为：

```
swapFail=0 immediateClassFail=0 revertedToTarget=0 notShadow=0
sizeBad=0 fieldBad=0 helloBad=0 hashBad=0 weakBad=0 extBad=0 workerBad=0
```

并且每个 slack shape 的 `SAFETY_BASIC` 都打印 `getObjectSizeBefore == getObjectSizeAfter`；未出现 `SEVERE_DEFECT`、
未捕获异常或 `hs_err`。全部 66 个 old round 中，发布 young `$ext` 后 `minorGc` 均观察到增长（`minorGc=<promoteMinor>-><minorAfter>` 且后者更大）；
各轮 `allocatedMb` 累加约 309,693 MB（各轮日志值相加）。

### 3.1 运行汇总表

| JDK / header 模式 | 配置 | objects | ExtMode shapes | fallback shapes | stress rounds | 结果 |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| JDK25-default | G1 | 80 | 6 | 1 | 12 | PASS |
| JDK25-default | ZGC-defaultalign | 5（全 fallback） | 0 | 7 | 0 | PASS |
| JDK25-default | ZGC-padded32 | 100 | 7 | 0 | 14 | PASS |
| JDK25-default | ZGC-verify | 10 | 7 | 0 | 14 | PASS |
| JDK25-compact | G1 | 80 | 1 | 6 | 2 | PASS |
| JDK25-compact | ZGC-defaultalign | 5（全 fallback） | 0 | 7 | 0 | PASS |
| JDK25-compact | ZGC-padded32 | 100 | 6 | 1 | 12 | PASS |
| JDK25-compact | ZGC-verify | 10 | 6 | 1 | 12 | PASS |
| JDK27-default-compact | G1 | 80 | 1 | 6 | 2 | PASS |
| JDK27-default-compact | ZGC-defaultalign | 5（全 fallback） | 0 | 7 | 0 | PASS |
| JDK27-default-compact | ZGC-padded32 | 100 | 6 | 1 | 12 | PASS |
| JDK27-default-compact | ZGC-verify | 10 | 6 | 1 | 12 | PASS |
| JDK27-noncompact | G1 | 80 | 6 | 1 | 12 | PASS |
| JDK27-noncompact | ZGC-defaultalign | 5（全 fallback） | 0 | 7 | 0 | PASS |
| JDK27-noncompact | ZGC-padded32 | 100 | 7 | 0 | 14 | PASS |
| JDK27-noncompact | ZGC-verify | 10 | 7 | 0 | 14 | PASS |

### 3.2 断言覆盖明细

- **实例大小不变**：`basic` 的 `getObjectSizeBefore/After` 相等；stress 每对象 `inst.getObjectSize(ref) == layout.targetSize()`，`sizeBad=0`。
- **原有字段逐字段保持**：`setAndSnapshot` 对每个继承层次的所有非静态字段写入唯一初始值，换血前后及 GC 后逐字段用 `Unsafe` 读回比较；`fieldBad=0`（引用按 identity 比较，primitive 按值比较）。
- **接口/覆盖方法/identityHash**：basic 断言 `getClass()==Shadow`、`instanceof Extra`、`extra()`/`extraValue()`、`hello()=="patched"`、`identityHashCode` 不变；stress 复核 `hello()` 与 hash，`helloBad=0`、`hashBad=0`、`revertedToTarget=0`、`notShadow=0`。
- **`$ext` GC 存活与读写**：bucket 与 young payload 使用 `WeakReference`（payload 仅由 old/young 对象的 `$ext` bucket 强引用），GC 后断言弱引用非空、`ext.get` identity 相等、payload tag 正确，并再次 `ext.set/get` 改写；`weakBad=0`、`extBad=0`。
- **并发压力**：2 个 worker 持续读取所有目标字段、调用 `hello()`、`synchronized(obj)`；后台分配线程持续分配 `byte[32K]` 并触发 GC；`workerBad=0`。
- **ZVerify 行**（4 个 JDK/header 组合各 1 行，`objects=10`）实际 flags：
  `-XX:+UnlockDiagnosticVMOptions -XX:ObjectAlignmentInBytes=32 -XX:+ZVerifyForwarding -XX:+ZVerifyMarking -XX:+ZVerifyObjects -XX:+ZVerifyRemembered -XX:+ZVerifyRoots -XX:+ZStressRelocateInPlace -XX:+ZStressFastMediumPageAllocation`；
  4/4 PASS，bad counters 全 0。
- **fallback 行**：`StorageModeSelector` 选择 `SideTableMode`，`SAFETY_FALLBACK` 用 `ShadowSupport` 直接 set/get 成功；ZGC 默认 alignment 全 7 个 shapes fallback（`anyExt=false`），按约定记录为 PASS。

## 4. Microbenchmark 结果（已实测）

`poc.shapes.Stage2Bench`：64 个 `BenchBox` / 线程，每个 box 初始 `$ext=A`，循环读后写 A↔B；单线程共 2,000,064 ops（64×31,251），8 线程每线程 500,032 ops（64×7,813），总计 4,000,256 ops。先各策略 400,000 ops 预热，再 3 轮计时取中位数；`direct` = 直接 Java 字段 `$ext`，`unsafe` = `jdk.internal.misc.Unsafe.getReference/putReference`，`side` = `SideTableMode.INSTANCE`（内部直接调用 `ShadowSupport.getSide/setSide`）。

| JDK / GC | 策略 | 1 线程 median ns/op（3 rounds） | 8 线程 median ns/op（3 rounds） |
| --- | --- | ---: | ---: |
| JDK25-G1 | direct | 2.003 (2.38,1.77,2.00) | 0.456 (0.42,0.46,0.52) |
| JDK25-G1 | unsafe | 2.078 (2.36,1.82,2.08) | 0.437 (0.42,0.44,0.50) |
| JDK25-G1 | side | 130.580 (149.70,112.47,130.58) | 338.878 (342.77,338.88,326.00) |
| JDK27-G1 | direct | 1.455 (3.12,1.34,1.45) | 0.622 (0.62,0.63,0.53) |
| JDK27-G1 | unsafe | 1.666 (4.48,1.67,1.53) | 0.773 (1.21,0.53,0.77) |
| JDK27-G1 | side | 119.874 (127.83,102.00,119.87) | 351.897 (361.43,342.10,351.90) |
| JDK25-ZGC | direct | 1.410 (1.41,1.25,1.97) | 0.368 (0.36,0.48,0.37) |
| JDK25-ZGC | unsafe | 1.476 (1.48,1.27,1.79) | 0.412 (0.41,0.53,0.41) |
| JDK25-ZGC | side | 127.254 (162.58,125.31,127.25) | 376.100 (388.02,376.10,372.72) |
| JDK27-ZGC | direct | 1.298 (1.30,1.16,1.87) | 0.426 (0.34,0.43,0.45) |
| JDK27-ZGC | unsafe | 1.590 (1.60,1.23,1.59) | 0.437 (0.61,0.40,0.44) |
| JDK27-ZGC | side | 132.573 (149.57,132.57,132.42) | 377.146 (390.55,377.15,367.57) |

（括号内为 3 轮各自的 ns/op；`JDK27-G1-inlining` 是额外的 inlining 取证运行，其计时受日志干扰，不用于上表主结论。）

观察（已实测，特定机器/短基准）：
- 单线程 direct/unsafe 约 **1.3–2.1 ns/op**，8 线程按总 ops 折算约 **0.37–0.77 ns/op**；direct 与 Unsafe 在噪声范围内接近。
- side table 单线程约 **120–133 ns/op**，约比 direct/unsafe 慢 **75–100 倍**；8 线程约 **339–377 ns/op**（全局 `synchronized (SIDE)` + `WeakKey`/HashMap/ConcurrentHashMap 查找导致竞争，吞吐反而更差）。
- 注意这是存储访问微基准，不是完整 Mixin 端到端性能；人工 `BenchBox` 不执行换血循环。

### 4.1 JIT inlining 证据（`-XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:+PrintInlining`）

日志：`poc/logs/stage2-bench-JDK27-G1-inlining.log`（JDK27，G1，compact；行号来自该日志）：

- `benchDirect` 被 C2（tier 4）编译：
  ```
  237  296       4       poc.shapes.Stage2Bench::benchDirect (64 bytes)
  ```
  方法内只有直接字段访问，`PrintInlining` 没有 call-site 内联条目。
- `benchUnsafe` 被 C2（tier 4）编译，两个 Unsafe 访问均作为 intrinsic：
  ```
  242  299       4       poc.shapes.Stage2Bench::benchUnsafe (77 bytes)
  @ 33   jdk.internal.misc.Unsafe::getReference (0 bytes)   (intrinsic)
  @ 61   jdk.internal.misc.Unsafe::putReference (0 bytes)   (intrinsic)
  ```
- `benchSide` 的 tier3/tier4 编译显示：
  ```
  177  290 %     3       poc.shapes.Stage2Bench::benchSide @ 11 (81 bytes)
  @ 32   io.mikaple.mixti.shadow.SideTableMode::get (7 bytes)   inline
  !m @ 3  io.mikaple.mixti.internal.ShadowSupport::getSide (86 bytes)   failed to inline: callee is too large
  @ 63   io.mikaple.mixti.shadow.SideTableMode::set (9 bytes)   inline
  !m @ 5  io.mikaple.mixti.internal.ShadowSupport::setSide (144 bytes)   failed to inline: callee is too large
  ...
  267  303 %     4       poc.shapes.Stage2Bench::benchSide @ 11 (81 bytes)
  ... TypeProfile (104201/104201 counts) = io/mikaple/mixti/shadow/SideTableMode
  271  304       4       poc.shapes.Stage2Bench::benchSide (81 bytes)
  ...
  310  312       4       io.mikaple.mixti.shadow.SideTableMode::get (7 bytes)
  @ 3   io.mikaple.mixti.internal.ShadowSupport::getSide (86 bytes)   failed to inline: already compiled into a big method
  ```
  结论（已实测）：`benchSide` 的接口调用是单态 profile（`SideTableMode`），薄包装 `SideTableMode.get/set` 被内联/编译，但真正做 `synchronized(SIDE)`、弱键查找的 `ShadowSupport.getSide/setSide` 因方法过大/已是大方法未内联；这解释了 side table 的 ns/op 显著高于 direct/unsafe。
- 说明：`-XX:+PrintInlining` 的输出会与 stdout 交错在同一物理行；`run-stage2.sh` 已改为从行内任意位置提取 `BENCH|...` 记录，`stage2-bench.tsv` 也已按实际日志重新提取（其中 inlining 运行缺失的 `side` 单线程行已补回，值 132.133 ns/op）。

## 5. 失败 / 崩溃 / 未解决限制

完整证据与 hs_err 摘录保存在 `poc/logs/stage2-crashes/`（见该目录 `README.md`）：

1. **无效非 slack 换血探针崩溃（无效测试，非矩阵）**：`hs_err_pid1248789.log`（JDK27.0.1.1，默认 G1 + compact headers，无额外 GC/header flags）。
   探针绕过 selector 把 40 字节 `AllIntShape` 换成 48 字节 `AllIntShapeShadow`；problematic frame 为
   `~RuntimeStub::is_instance_of_blob (C1 runtime)`，Java 栈为
   `ExtMode.readExt -> ExtMode.set -> OldSwapExtProbe.main`。说明大小增长检查必须强制生效。
2. **ZGC old 对象直接换血 + 新增 `$ext` 引用字段崩溃（未解决）**：`hs_err_pid1249466.log` 等（JDK27.0.1.1 ZGC，
   `-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:ObjectAlignmentInBytes=32`）。30 个已晋升 old Target
   换血为带 `$ext` 的 Shadow 并持有 young bucket/payload 后，在 `ZWorkerOld#0/#1` 崩溃：
   `Problematic frame: V [libjvm.so+0x27154d]`（变体 `+0xe9da32`），`SIGSEGV`，崩溃线程为 VM GC worker（无 Java frames）。
   对照：old Target 换血但不写 `$ext` PASS；对象生来为 Shadow 再晋升写 `$ext` PASS；old 换血写 `$ext=null` PASS；
   old 换血写 old bucket PASS；young 阶段换血 -> 晋升 -> 写 young `$ext` PASS（Stage 2 old round 采用此路径）。
   **当前结论：已 old 对象直接换血为新增引用字段 Shadow 再写 young 对象的 ZGC 路径未解决，不能声称安全；**
   这不影响本次通过 young->promote 路径验证的 old-gen holding young `$ext` 场景，但后续 Stage 3/4 枚举已加载旧实例时必须区分/规避。
   根因尚未完全定位（怀疑与 ZGC remembered set / relocation / 换血后类布局扫描交互有关，尚未证实）。
3. 正常 Stage 2 矩阵（16 组 safety + probe + bench）**未产生新的 hs_err 或 SEVERE_DEFECT**；上述崩溃均来自单独的手工对照/复现探针，已单独归档。

## 6. 既有测试回归（已实测）

- `JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew test`：**13/13 PASSED**，`BUILD SUCCESSFUL`。
- `JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew compileJava`：成功（包含新增 `shadow` 包）。
- 未改写/重命名/重排既有源代码；新增 runtime 代码仅在 `io.mikaple.mixti.shadow`。

## 7. 未验证项

- ZGC 下“已晋升 old 对象直接换血为新增 `$ext` 引用字段 Shadow”路径：**未解决/崩溃**（不是未验证）；本次 old-round 采用 young 阶段换血后晋升的替代路径通过。
- `interiorPadding` 放置：`FieldLayoutProbe` 已实现判断，但当前 7 个 shapes 在全部测试配置中均只出现 `tailSlack`，interior padding 的运行期安全未单独测试（**未验证**）。
- ZGC 默认 alignment=8 下当前 shapes 全部无 slack（预期 fallback）；只有 padded32 特殊配置验证了 ZGC slack 槽，默认对齐下具有更大 tail slack 的其他真实类布局**未验证**。
- Parallel GC / Serial GC 下的 slack `ExtMode` safety（Stage 2 只覆盖 G1 与 ZGC；Stage 1 的 51 行矩阵覆盖这些 GC 但当时无 `$ext` 字段）**未验证**。
- 真实 Minecraft 类的字段布局、多 `$ext`/复杂泛型 Mixin、类卸载/重定义、并发首次 `ExtMode` bucket 创建竞争、JVMTI 旧实例枚举等：**未验证**。
- 微基准为手写短基准（非 JMH），真实 Mixin 端到端性能与长期吞吐：**未验证**。
