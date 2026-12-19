# 任务 1：ZGC old 对象换血 + 新增引用字段崩溃最小复现记录

本目录只记录**事实**与原始日志；未验证的推测明确标注为“假设”。

## 1. 最小复现条件

- 源码：
  - `poc/src/poc/shapes/CrashMin.java`
  - `poc/src/poc/shapes/AllIntShapeIntShadow.java`（int 字段对照）
  - 引用字段 Shadow 复用 `poc.shapes.AllIntShapeShadow`（声明 `public Object $ext;`）
- 单一类、单一对象：仅 `poc.shapes.AllIntShape` 一个实例，无其他被测对象/数组。
- 环境与完整 flags（JDK 27.0.1.1）：
  ```
  --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
  -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 \
  -XX:ObjectAlignmentInBytes=32 \
  -XX:ErrorFile=poc/logs/adjust-crashes/hs_err_%p.log \
  -cp <classes> poc.shapes.CrashMin <mode>
  ```
  `-XX:ObjectAlignmentInBytes=32` 为与原崩溃一致的 padded32 配置。
- 每个 mode 的执行顺序（marker 均 `System.out.flush()`）：
  1. 创建 1 个 `AllIntShape` 实例并持有；
  2. 先 4 轮 `forceGc`（含 `System.gc()`），再后台分配短时间直到观察到 4 次 minor GC，停止分配线程；
  3. 打印 `promoted-before-swap class=poc.shapes.AllIntShape`；
  4. 打印 `before-swap`，通过 `KlassSwap` 将该 old 实例换血为 Shadow，打印 `after-swap ok=true class=...`；
  5. 写入（引用模式用 `VarHandle.set` 写 `$ext = new Object()`；int 模式写 `$id = 42`；`swap-only` 不写；`ext-null` 写 null），打印 `after-write ...`；
  6. 启动后台分配线程，打印 `before-alloc-minor`，分配 1500ms 后打印 `after-alloc-minor`；
  7. 停止分配，停止 marker，再 4 轮 `forceGc`，打印 `after-major-gc` 与 `CRASHMIN_DONE`。

## 2. 结果（JDK27 ZGC padded32，已实测）

| mode | 记录 | 结果 | 最后打印的 marker |
| --- | --- | --- | --- |
| `ext-young`：old Target -> 带 Object `$ext` Shadow，写入 young `new Object()` | 3 次运行（1 次初跑 + 2 次复跑） | **3/3 崩溃**（rc=134） | `MARK before-alloc-minor` |
| `int`：old Target -> 带 int `$id` Shadow，写入 42 | 3 次运行 | 3/3 完成（rc=0，`CRASHMIN_DONE`） | 通过 `after-major-gc` |
| `swap-only`：old Target -> 带 Object `$ext` Shadow，不写字段 | 3 次运行 | 3/3 完成（rc=0） | 通过 `after-major-gc` |
| `ext-null`：old Target -> 带 Object `$ext` Shadow，写入 null | 1 次运行 | 1/1 完成（rc=0） | 通过 `after-major-gc` |

结论（仅事实）：

- **换血时没有崩溃**：`before-swap`、`after-swap ok=true` 都已打印。
- **写入时没有崩溃**：`after-write young=... raw=...` 已打印，值可读回。
- **崩溃发生在写入之后的后续 GC 阶段**：最后 marker 为 `MARK before-alloc-minor`，随后后台分配线程运行期间进程崩溃，未打印 `MARK after-alloc-minor` / `after-major-gc`。
- 对照组 `int`、`swap-only`、`ext-null` 均通过后续分配与 4 轮 `forceGc`，没有崩溃。

## 3. 代表 hs_err 摘要

代表日志：`hs_err_ext-young_1274512.log`（另两份复跑日志同模式）：

- JRE/VM：`OpenJDK Runtime Environment (build 27.0.1.1)` / `OpenJDK 64-Bit Server VM 27.0.1.1, mixed mode, tiered, compact obj headers, z gc, linux-amd64`
- Signal：`SIGSEGV (0xb)`，`pc=0x...`，pid=1274512，tid=1274515
- 崩溃线程：`WorkerThread "ZWorkerOld#0"`（GC VM 线程；该线程无 Java frames）
- Problematic frame：
  ```
  V  [libjvm.so+0xe9da32]
  ```
- Native frames：
  ```
  V  [libjvm.so+0xe9da32]
  V  [libjvm.so+0xe9bc85]
  V  [libjvm.so+0xe9c8fb]
  V  [libjvm.so+0xe9d04c]
  V  [libjvm.so+0xe4aea2]
  V  [libjvm.so+0xa8f338]
  C  [libc.so.6+0x98042]
  ```
- `siginfo`：`si_signo: 11 (SIGSEGV), si_code: 1 (SEGV_MAPERR), si_addr: 0x0000000000000001`
- 关键寄存器/内存映射事实：
  - `RBX=0x02000192c0604910` 被 hs_err 标为 `bad zpointer: decoded 0x00000400032580c0`
  - `R13=0x00000400032580c0` 被 hs_err 标为 `zaddress: not in heap`
  - `R12/R14` 指向位于 old page 的 `poc.shapes.AllIntShapeShadow` 对象 `0x0000040002224780`；
    其字段 dump 显示 `public 'a0'..'a7' = 0`，`public '$ext' 'Ljava/lang/Object;' @40 null klass (0x00800064b0181930)`。
  - ZGC page table 中 `0x0000000002200000..0x2400000` 为 `O/9 Relocatable`，`R12` 对象位于其中。
- 另一条早期 30-object 探针日志（`stage2-crashes/`）的 problematic frame 为 `V [libjvm.so+0x27154d]`；本最小单对象复现稳定落在 `+0xe9da32`。

**假设（未验证）**：崩溃可能与 ZGC 在 old 对象持有 young 引用时的 remembered-set/引用更新或对象移动后访问失效 zpointer 有关；仅凭现有日志不能确定具体 JVM 内部根因，也不能把它归因为某一条确定的 ZGC 代码路径。

## 4. 原始文件

- `ext-young.log`、`int.log`、`swap-only.log`、`ext-null.log`
- `hs_err_ext-young_1274512.log`、`hs_err_ext-young_r1_1274733.log`、`hs_err_ext-young_r2_1274868.log`
