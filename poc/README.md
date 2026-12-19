# Stage 1 / Stage 2 PoC — klass pointer swap、字段空隙与 storage mode

Independent of the Mixti runtime.

- **Stage 1**（klass pointer swap 基础矩阵）：`poc/run-matrix.sh`，结果见 `poc/RESULTS.md`。
- **Stage 2**（字段空隙探测、`$ext`/side-table 选择、ZGC safety 与微基准）：`poc/run-stage2.sh`，
  结果见 `poc/RESULTS-stage2.md`，失败/崩溃证据见 `poc/logs/stage2-crashes/README.md`。
- **Stage 2 调整**（崩溃最小复现、`IdMode`、`FastSideTable`、固定模式选择、load-time `$mixti_ext`、Add-Exports）：
  `poc/run-adjustments.sh`，结果见 `poc/RESULTS-adjustments.md`，任务 1 崩溃证据见
  `poc/logs/adjust-crashes/README.md`。
- **Hash/slack 补测**：`poc/run-hash-slack.sh`，结果见 `poc/RESULTS-hash-slack.md`。
- **Stage 3**（LiveInstanceSource/自建容器、并发换血、in-flight 行为、30 分钟 soak）：`poc/run-stage3.sh`，
  结果见 `poc/RESULTS-stage3.md`。
- **Stage 4**（已加载目标类的 klass-swap 影子类生成、new 点重写、显式批量换血与负面/集成测试）：
  `poc/run-stage4.sh`（使用 `./glasew`），结果见 `poc/RESULTS-stage4.md`。

```bash
poc/run-matrix.sh
poc/run-stage2.sh
poc/run-adjustments.sh
```

Stage 2 调整说明：
- 当前产品默认顺序：`DirectFieldMode`（load-time reserved `$mixti_ext`）-> `FastSideTableMode`（striped/lock-free side table）；
  `IdMode`（int `$id` slot handle）暂列为实验项，不进入默认选择，`ModeSelector` 日志明确输出 `id=experimental-disabled`。
- `ExtMode` / old `StorageModeSelector` 仅保留为 Stage 2 历史验证路径，不作为产品路径。
- 任务 1 单对象最小复现：`poc/src/poc/shapes/CrashMin.java`；事实/假设见 `poc/logs/adjust-crashes/README.md`。

Stage 2 说明：
- 新 runtime 类位于 `src/main/java/io/mikaple/mixti/shadow/`（`FieldLayoutProbe`、`StorageMode`、
  `ExtMode`、`SideTableMode`、`StorageModeSelector`），未修改既有源代码。
- Stage 2 的 `run-stage2.sh` 会重新编译 `poc/build/classes`（并重建 `poc/build/poc-agent.jar`），
  生成 `poc/logs/stage2-probe*.tsv`、`stage2-safety-*.log`、`stage2-bench.tsv` 等产物。
- ZGC 下“已晋升 old 对象直接换血并新增 `$ext` 引用字段”路径存在已复现的 ZGC worker 崩溃
  （见 `poc/logs/stage2-crashes/README.md`）；Stage 2 old-round 测试使用
  “young 阶段换血 -> 晋升 -> 写入 young `$ext`”路径，ZVerify 通过。不要把该失败路径当作已解决。

The script compiles the PoC with JDK 25 (class file version 69, runs on both JDK 25 and 27), builds a tiny
`-javaagent` used only for `Instrumentation.getObjectSize` instance-size validation, runs preflight
flag / `sun.misc.Unsafe` probes, then executes the matrix.

Implementation notes:
- Swapping uses `jdk.internal.misc.Unsafe` (`--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`).
- Header layout (compact mark word vs non-compact klass word) and the compact klass mask/shift are derived at
  runtime from clean instances of multiple classes, identity-hash and monitor operations; no 22-bit constant.
- Compact swaps use `compareAndSetLong` on the header word and only replace the derived klass bits.
- All swap targets are ordinary Java references, passed through a volatile field (`throughBarrier`) before use;
  no JVMTI / raw address is used.
- `Shadow` is defined with `MethodHandles.privateLookupIn(Target.class, MethodHandles.lookup()).defineClass`.
- Outputs: `poc/logs/matrix-results.tsv` and per-run `stdout.log` / `stderr.log` / `hs_err_pid*.log` / excerpts.
