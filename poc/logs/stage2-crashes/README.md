# Stage 2 崩溃/失败证据记录

本目录保留 Stage 2 开发与调查过程中产生的 `hs_err_pid*.log` 以及探针源码快照。它们是**失败/限制证据**，
不属于 Stage 2 正常矩阵（`poc/run-stage2.sh`）的 PASS 结果，也不作为“预期 fallback”忽略。

环境：Arch Linux x86_64；JDK 27 为 `OpenJDK Runtime Environment (build 27.0.1.1)` / `OpenJDK 64-Bit Server VM 27.0.1.1`。

## 1. 故意/误操作的非 slack 大小增长换血（无效探针，仅作警示）

- 日志：`hs_err_pid1248789.log`
- 程序：`poc.shapes.OldSwapExtProbe`（未进入 Stage 2 矩阵；早期手工探针）
- JDK / VM：JDK 27.0.1.1，`mixed mode, sharing, tiered, compressed oops, compact obj headers, g1 gc, linux-amd64`
- 完整命令行（无额外 `-XX` flag，即默认 G1 + compact headers）：
  ```
  -javaagent:/home/mikaple/Projects/Crythst-mixti/poc/build/poc-agent.jar --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED poc.shapes.OldSwapExtProbe
  ```
- 原因：探针绕过了 `FieldLayoutProbe`/`StorageModeSelector`，强行把 `AllIntShape`（compact G1 下
  `Instrumentation.getObjectSize` = 40）换成声明了 `$ext` 的 `AllIntShapeShadow`（大小 48，增加了 8 字节）。
  这是用户约定中明确禁止的“size change”场景，不是 slack 模式的合法测试。
- Problematic frame：
  ```
  # v  ~RuntimeStub::is_instance_of_blob (C1 runtime) 0x00007f0dff780b06
  ```
- 崩溃线程 Java 栈（来自 hs_err 的 native/Java frames）：
  ```
  j  io.mikaple.mixti.shadow.ExtMode.readExt(Ljava/lang/Object;)Ljava/lang/Object;+5
  j  io.mikaple.mixti.shadow.ExtMode.set(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V+2
  j  poc.shapes.OldSwapExtProbe.main([Ljava/lang/String;)V+229
  ```
- 结论：该崩溃说明实例大小/字段布局检查必须在换血前强制生效；Stage 2 的
  `StorageModeSelector` 会在此 shape 上选择 `SideTableMode`，不会再走 `ExtMode`。

## 2. ZGC 下对已晋升 old 对象换血并新增 `$ext` 引用字段后崩溃

这是 Stage 2 调查中发现的重要限制，**尚未完全定位 JVM 内部根因**，因此单独记录，不归入 PASS。

### 2.1 代表性日志与完整 flag

- 代表性日志：
  - `hs_err_pid1249466.log`（`poc.shapes.OldSwapExtProbe2`，30 个 old 对象）
  - `hs_err_1251186.log`（`poc.shapes.ExtCrashProbe swap-bucket`，`+0x27154d`）
  - `hs_err_1251279.log`（`poc.shapes.ExtCrashProbe swap-oldpayload`，`+0xe9da32`）
  - `hs_err_1251373.log`（`poc.shapes.ExtCrashProbe swap-set`，`+0x27154d`）
  - `hs_err_1251707.log`（`poc.shapes.ExtCrashProbe swap-set-alloc`，`+0xe9da32`）
  - 其余 `hs_err_pid125*.log` 为同一模式重复运行
- 程序：`poc.shapes.OldSwapExtProbe2` / `poc.shapes.ExtCrashProbe` / 仓库内最小复现类
  `poc.shapes.Stage2ZgcOldSwapCrash`
- JDK / VM：JDK 27.0.1.1，`mixed mode, tiered, compact obj headers, z gc, linux-amd64`
- 完整命令行（`hs_err_pid1249466.log`）：
  ```
  -javaagent:/home/mikaple/Projects/Crythst-mixti/poc/build/poc-agent.jar --add-exports java.base/jdk.internal.misc=ALL-UNNAMED -XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:ObjectAlignmentInBytes=32 poc.shapes.OldSwapExtProbe2
  ```
  手工 `ExtCrashProbe` 运行使用相同 flags 并额外带 `-XX:ErrorFile=/tmp/opencode/stage1probe/hs_err_%p.log`。
  其中 `-XX:ObjectAlignmentInBytes=32` 是**为研究 slack 槽而人为增大的对齐配置**，不是默认 ZGC 布局
  （默认 alignment=8 时当前 shapes 无 `$ext` slack，会走 fallback）。

### 2.2 Problematic frame、线程与 Java 栈

`hs_err_pid1249466.log`：

```
# SIGSEGV (0xb) at pc=..., pid=1249466, tid=1249471
# Problematic frame:
# V  [libjvm.so+0x27154d]
Current thread (0x...):  WorkerThread "ZWorkerOld#0"
Native frames: (J=compiled Java code, j=interpreted, Vv=VM code, C=native code)
V  [libjvm.so+0x27154d]
V  [libjvm.so+0xe9c8fb]
V  [libjvm.so+0xe9d04c]
V  [libjvm.so+0xe4aea2]
V  [libjvm.so+0xa8f338]
C  [libc.so.6+0x98042]
siginfo: si_signo: 11 (SIGSEGV), si_code: 2 (SEGV_ACCERR), si_addr: 0x000000009b800008
```

- 崩溃线程是 ZGC VM 线程 `ZWorkerOld#0`，因此 hs_err 中没有该线程的 Java frames（只有上述 native/VM frames）。
- hs_err 中 `main` Java 线程状态为 `_thread_blocked`（探针发布 `$ext` 后 `Thread.sleep`，后台分配线程触发 GC）。
- 变体 `+0xe9da32` 同样发生在 `ZWorkerOld#0/#1`。
- 进程入口 Java 栈为 `poc.shapes.OldSwapExtProbe2.main` / `poc.shapes.ExtCrashProbe.main` /
  `poc.shapes.Stage2ZgcOldSwapCrash.main`；崩溃发生在 GC 线程，而不是 Java 业务线程。

### 2.3 触发条件与对照矩阵（手工 `ExtCrashProbe`，JDK27 ZGC padded32）

| 场景（先对对象执行 GC/晋升） | 无后台 allocator（仅后续 `System.gc`） | 后台 allocator 触发 ZGC | 日志/说明 |
| --- | --- | --- | --- |
| old Target 换血为 Shadow，不写 `$ext` | PASS | PASS | `OldSwapOnlyProbe` 5/5 PASS，无 `$ext` 写入 |
| 对象从出生就是 Shadow，晋升 old，再写 `$ext`（direct-old） | PASS | PASS | `probe-direct-old-noalloc/alloc/latealloc` |
| old Target 换血后 `$ext = null` | PASS | PASS | `probe-swap-null(-alloc)` |
| old Target 换血后 `$ext` 指向 old bucket | PASS | PASS | `probe-swap-oldbucket-alloc/latealloc` |
| old Target 换血后 `$ext` 指向 young bucket/payload | PASS（`swap-set-noalloc`） | **CRASH**（`swap-set/swap-bucket`，含 latealloc） | `hs_err_1251186/1251373/1251707` 等；30 对象 + allocator 5/5 崩溃 |
| young Target 先换血 -> GC/晋升 -> 再写 young `$ext` | — | PASS | `probe-swap-young-promote-set-alloc/latealloc`，Stage 2 old-round 采用此路径 |
| 单个 old 对象换血 + 写 `$ext` 的早期探针 | — | 曾通过 1 次 | 说明与对象数量/时序相关，不能据此判定安全 |

补充：
- `OldHeaderProbe` 在 JDK27 ZGC padded32 下观测到 old Target header `0x18080000000001`、Shadow header
  `0x18380000000001`，换血后 old 对象 header 为 `0x18380000000001`，与 fresh Shadow 一致；简单查看头部
  klass 位替换本身没有异常，但随后在 `ZWorkerOld` 中发生 GC 崩溃。
- 崩溃时 `siginfo`/寄存器显示 GC 正在处理 old page（`RDI` 指向 metadata，`RSI` 指向 old zaddress 区域），
  具体是哪条 remembered-set / relocation / scanning 路径尚未最终证实。
- 仓库内最小复现类 `poc.shapes.Stage2ZgcOldSwapCrash` 连续运行 5 次中 4 次崩溃、1 次遇到
  `completed without crash`，说明该问题具有时序/竞态性而非 100% 每次必现；保留的确定性证据来自
  `OldSwapExtProbe2` / `ExtCrashProbe` 的多轮日志。
- 当前结论：**该路径未解决，不能声称 Stage 2 已安全支持“已晋升 old Target 直接换血为新增引用字段 Shadow
  后再写入 young 对象”**。Stage 2 的 old-gen holding young `$ext` 测试采用“young 阶段换血 -> 晋升为 old ->
  写入 young `$ext`”路径，并通过 ZVerify；但这不等价于已修复上述 old 对象直接换血问题。
