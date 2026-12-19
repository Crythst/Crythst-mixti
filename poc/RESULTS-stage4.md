# Stage 4 RESULTS — 已加载类 Mixti schema / klass 换血接入

- 环境：Arch Linux x86_64；JDK25 `25.0.5.1`、JDK27 `27.0.1.1`。
- 构建工具：已切换为 **glasew 0.1.0**（`./glasew migrate --bundle --replace-gradlew`，`gradlew` 现为 glasew 启动包装；已移除迁移备份）。
- 测试入口：`poc/run-stage4.sh`（`./glasew clean test --info`，JDK25 与 JDK27 各跑一遍）。
- 结果：**JDK25 16/16 tests successful，JDK27 16/16 tests successful**；其中既有 13 个回归测试全部通过，新增 Stage 4 测试 3 个全部通过；无崩溃、字段错乱、大小变化或幂等性破坏。
- **默认关闭 / 显式 API**：未修改既有 `MixtiRuntime.register` 的“目标类已加载”拒绝行为，也未改动“目标类未加载”的加载期合并路径。新机制通过 `LoadedSchemaRuntime.prepare(...)` 显式开启，批量换血通过 `LoadedSchemaSession.swapInstances(...)` 由调用方显式触发；不会在类加载事件或 prepare 中自动换血。

## 1. 实现摘要

新增生产代码全部位于 `io.mikaple.mixti.shadow` 子包（`io.mikaple.mixti.shadow.loaded`）：

| 类 | 作用 |
| --- | --- |
| `LoadedSchemaRuntime` | 显式 opt-in API：`prepare(Class<?>...)` / `prepare(ClassLoader, String...)`；按目标类分组所有 Mixin，先合并再生成一次影子类；拒绝 final/带 finalizer/未加载目标；已有影子再次 prepare 明确报错。 |
| `LoadedSchemaSession` | 持有 prepared targets 与影子类；显式 `swapInstances(target[, source])`；显式/可重入 `rewriteNewPoints()`；`getClassWarnings()`、`lastNewPointReport()`。 |
| `ShadowSchemaGenerator` | 复用 `TargetTransformer.SchemaOps`（暴露 `applyToShadow`）：生成独立类文件 **`T$$Mixti extends T`**；无任何实例字段；生成转发到 T 对应构造器的 `<init>`；合并接口/Accessor/Invoker/非私有方法。 |
| `LoadedSchemaTransformer` | 一次性安装的 retransform transformer；仅对 opt-in 目标重写方法体，并在 retransform 已加载类时改写 NEW 点；不自动换血。 |
| `NewPointRewriter` | 用 ASM tree + `asm-analysis` `Analyzer` 精确匹配 `NEW T` 与其 `INVOKESPECIAL T.<init>`；只有 Shadow 存在对应构造器时才替换为 `T$$Mixti`；解析失败的方法保持原样。 |
| `GetClassUsageScanner` | 扫描已加载类字节码中的 `getClass()==T.class` / `T.class==getClass()` 比较，输出 `WARN` 日志并返回报告；不强制修复。 |
| `KlassSwapEngine` | 用 `sun.misc.Unsafe` 动态推导 compact/noncompact mask（无需 `--add-exports`）；通过 volatile 引用屏障后用普通 Java 引用 CAS klass；非 JVMTI。 |
| `InstrumentationLiveInstanceSource` | 真实 `LiveInstanceSource`：`Instrumentation.getAllLoadedClasses()` 扫描目标类同 loader 的静态字段/容器根，再经共享 `ContainerLiveInstanceSource` 扫描嵌套/分块/弱引用容器；普通 Java 引用，无 JVMTI。 |

配套改动（保持既有行为）：

- `TargetTransformer`：`SchemaOps` 公开化并新增 `applyToShadow(shadow, targetType, baseTarget)`；`SchemaOps.apply` 对 baseTarget/target 同时检查已有方法；新增 `transformMethodsOnly(...)` 只给已加载目标打方法体补丁（保留原 `transform` 加载期路径不变）。
- `HelperGenerator`：新增 `generate(..., boolean fastSideTable)` 重载；Stage 4 路径传 `true`，Mixin 私有实例字段（`@Unique` 等）统一走 `FastSideTableMode.getSide/setSide`，不使用 `IdMode`；`@Shadow` 字段仍走 `ShadowSupport.getAuto/setAuto`，`@Accessor/@Invoker` 仍走 `getAuto/setAuto/invokeAuto`。
- `FastSideTableMode`：增加静态 `getSide/setSide` 别名供生成的 helper 调用（委托同一 `FastSideTable`）。
- `ContainerLiveInstanceSource`：暴露 `snapshotRoots(Iterable, Class)` 供 instrumentation 源复用。
- `build.gradle`：新增 `org.ow2.asm:asm-analysis:9.10.1`（供 NEW 点分析）。
- glasew：新增 `glasew`、`glasew.bat`、`glasew.toml`、`gradle/glasew/glasew`；`gradlew/gradlew.bat` 替换为 glasew 启动包装。

## 2. 负面测试矩阵（全部 PASS）

| 项 | 测试方法 | 结果与证据 |
| --- | --- | --- |
| final 目标类 | `finalTargetIsRejectedWithClearReasonAndUsesFastSideTableMode` | **PASS**：`ModeSelector.select(FinalLoadedTarget.class, null, inst)` 选中 `fast-side-table`；`FastSideTableMode.INSTANCE.set/get` 正常返回 123；`LoadedSchemaRuntime.prepare(FinalLoadedMixin.class)` 抛出 `MixtiException`，消息同时包含 `final` 与 `FastSideTableMode`；目标类/字段保持不变。 |
| 带 finalizer 的目标类 | `finalizerTargetIsRejectedBeforeAnyShadowCreation` | **PASS**：`FinalizerLoadedTarget` 继承 `FinalizerBase` 的 `finalize()V`；prepare 在生成任何 Shadow 前抛出 `MixtiException`，消息包含 `finalizer`、`finalize`、`FinalizerBase`；目标类/字段不变。 |
| getClass()==T.class 路径检测 | `loadedSchemaMergesMixinsAccessorsInvokersNewPointsAndExplicitSwap`（内嵌） | **PASS**：`GetClassCheckUser.isExactTarget` 含 `getClass()==LoadedSchemaTarget.class`；prepare 发出并捕获：`[Mixti][loaded-schema] WARN getClass()==Target.class comparison in io.mikaple.mixti.shadow.loaded.fixtures.GetClassCheckUser.isExactTarget(Ljava/lang/Object;)Z`；`session.getClassWarnings()` 返回 1 条报告；不强制修复。 |
| 已 Shadow 重复换血幂等 | 同上（集成回归） | **PASS**：显式换血完成后再次 `swapInstances`：`observed=5 swapped=0 skippedAlreadyShadow=5`；样例对象 class、identityHashCode、字段值、`sideCounter` 均不变；`api.added` 等接口方法仍正常。 |

## 3. 集成测试（全部 PASS）

测试：`src/test/java/io/mikaple/mixti/shadow/loaded/Stage4LoadedSchemaTest.java`；fixtures 在
`src/test/java/io/mikaple/mixti/shadow/loaded/fixtures/`。

### 3.1 已加载目标类 + 多 Mixin 合并 + 影子类 + 显式换血 + NEW 点 + 幂等

测试方法：`loadedSchemaMergesMixinsAccessorsInvokersNewPointsAndExplicitSwap` — **PASS**（JDK25、JDK27）。

- 目标类 `LoadedSchemaTarget` 先正常加载并使用（旧 `compute/greet/getValue` 断言）后才 prepare；
  `LoadedSchemaNewPointCaller`、`GetClassCheckUser`、`Stage4InstanceHolder` 均已加载。
- 两个 Mixin `LoadedSchemaMixin`、`LoadedSchemaSecondMixin` 命中同一目标，**一次 prepare 合并生成一个 Shadow**：
  - 日志：`STAGE4_SESSION shadow=io.mikaple.mixti.shadow.loaded.fixtures.LoadedSchemaTarget$$Mixti newPointReport=NewPointRewriteReport[candidateClasses=6, rewrittenSites=6, targets=[...LoadedSchemaTarget]] warnings=1`
  - Shadow 类名 `...LoadedSchemaTarget$$Mixti`，superclass 为目标类，`getDeclaredFields().length==0`，`Instrumentation.getObjectSize` 与目标相同；`countLoadedClasses(...$$Mixti)==1`。
  - 再次 `prepare(LoadedSchemaSecondMixin.class)` 抛出明确 `MixtiException`（`already generated`）。
- prepare 后、显式换血前原实例仍为 `LoadedSchemaTarget` 类（未自动换血）。
- 显式 `session.swapInstances(LoadedSchemaTarget.class)`（默认 `InstrumentationLiveInstanceSource`）：
  - `batchSwap ... observed=3 swapped=3 skippedAlreadyShadow=0 skippedFinal=0 skippedClassMismatch=0 swapFailed=0`
  - 换血后 class/size/hash/字段保持不变。
- 接口/方法/覆盖/Shadow/Accessor/Invoker 专项：
  - `original instanceof LoadedSchemaApi`、`LoadedSchemaSecondApi` 均为 true；`added`、`twice` 合并方法工作；
  - `@Shadow` 字段 `value/secret` 正确读写；`@Shadow` 私有方法 `hiddenShadowMethod` 通过桥接调用正确（`api.viaShadow(4)==13`）；
  - `@Accessor("secret")` get/set 正确（初始 50，set 后 77）；`@Invoker("hidden")` 正确（`api.callHidden(4)==17`）；
  - `@Overwrite compute` 返回 `x*10+value`（`compute(4)==45`）；`@Inject` 修改 `greet` 追加 `!`、`bump` 更新 sideCounter；
  - Mixin 私有实例字段 `@Unique sideCounter` 通过 `FastSideTableMode` 存储：`bump(3)` 后 `api.sideCounter()==3`，直接 `FastSideTable.getSide(original, "...LoadedSchemaMixin", "sideCounter")==3`；两个实例 sideCounter 相互独立；`IdMode.liveSlotCount()==0`。
- NEW 点改写（已加载类 retransformClasses）：
  - 日志 `[Mixti][loaded-schema] newPointRewrite candidateClasses=6 rewrittenSites=6 targets=[...]`。
  - `LoadedSchemaTarget.create(4)/createDefault()/copy()` 与 `LoadedSchemaNewPointCaller.make(9)` 返回实例 class 均为 `T$$Mixti`；默认构造器 `this(7)` 调用链经 shadow 转发正确（value=7/secret=70）；新实例接口方法/注入/覆盖均生效。
  - 反射构造 `Constructor.newInstance(11)` **明确不支持改写**：仍返回 `LoadedSchemaTarget`（非 Shadow），无崩溃；加入 holder 后下一次 `swapInstances` 捕获：`observed=4 swapped=1 skippedAlreadyShadow=3`，换血后 class 为 Shadow，hash/字段保留，接口方法生效。
  - prepare 之后才加载的 `LateNewPointCaller` 是遗漏 NEW 点：`make(13)` 返回 `LoadedSchemaTarget`（非 Shadow），无崩溃；加入 holder 后下一次 `swapInstances` 捕获：`observed=5 swapped=1 skippedAlreadyShadow=4`，换血后接口方法生效。
  - 由于 NEW 点分析使用 `asm-analysis` 栈解释器配对具体 `NEW` 与 `<init>`，目标类自身、同包 caller 的 NEW 点均被改写；解析失败或未加载类只会遗漏（保持原类安全），不会崩溃。

### 3.2 既有回归测试

`./glasew clean test`（JDK25 与 JDK27）：原有 13 个测试全部通过，总数 **16/16 successful**；旧的 `schemaChangingMixinRejectsAlreadyLoadedTarget` 仍按既有行为拒绝 `MixtiRuntime.register` 的已加载 schema Mixin（默认关闭未改变），未加载目标类路径的 `MergeMixinsTest`、`ExtrasMixinsTest` 等均通过。

## 4. 失败/未支持/限制

- 测试与运行：**无失败、无崩溃、无 hs_err、无字段错乱/大小变化/幂等性破坏**。
- 反射构造 `Constructor.newInstance` 与 prepare 之后才加载类的 NEW 点：**明确不支持自动改写**，新实例保持原 `T`，需由后续显式 `swapInstances` 补换（已有负面测试覆盖，无崩溃）。
- `@WrapMethod` 在已加载 klass-swap 路径明确拒绝（`MixtiException` 说明不支持），避免添加无法合法 redefine 的方法；加载期既有路径不受影响。
- final 目标类/带 finalizer 目标类：klass-swap 影子生成拒绝；final 目标类的字段存储走 `FastSideTableMode`。
- 未使用 JVMTI；`InstrumentationLiveInstanceSource` 目前只扫描同 loader 的静态容器根（适配本仓库测试目标；未来 Fabric/Forge 来源适配器尚未实现）。
- 未测试真实 Minecraft 目标类、其他自定义 ClassLoader/模块路径、已加载 schema Mixin 与旧 `MixtiRuntime.register` 在同一目标混用的复杂场景。

## 5. 复现命令

```bash
cd /home/mikaple/Projects/Crythst-mixti
poc/run-stage4.sh          # glasew clean test --info on JDK25 + JDK27
# 或
JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./glasew clean test --info
JAVA_HOME=/usr/lib/jvm/java-27-openjdk ./glasew clean test --info
```

日志：`poc/logs/stage4-test-JDK25.log`、`poc/logs/stage4-test-JDK27.log`（`.gitignore` 忽略 `*.log`，测试结果与源码均已提交）。
