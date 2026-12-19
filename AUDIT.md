# AUDIT — Crythst-mixti 阶段 0 摸底

生成时间：2026-12-19（实际命令运行输出见下文）。

## 1. 环境与 JDK 实测

OS（`uname -a` / `/etc/os-release`）：
- Linux archlinux 7.3.6-zen1-1-zen x86_64
- Arch Linux

JDK 实测：

```text
$ /usr/lib/jvm/java-25-openjdk/bin/java -version
openjdk version "25.0.5.1" 2026-11-17
OpenJDK Runtime Environment (build 25.0.5.1)
OpenJDK 64-Bit Server VM (build 25.0.5.1, mixed mode, sharing)

$ /usr/lib/jvm/java-27-openjdk/bin/java -version
openjdk version "27.0.1.1" 2026-11-17
OpenJDK Runtime Environment (build 27.0.1.1)
OpenJDK 64-Bit Server VM (build 27.0.1.1, mixed mode, sharing)

$ which java
/usr/bin/java  -> /usr/lib/jvm/java-27-openjdk/bin/java
```

`-XX:+PrintFlagsFinal -version` 实测值：

| JDK | UseCompressedClassPointers | UseCompactObjectHeaders | UseCompressedOops |
| --- | --- | --- | --- |
| JDK 25.0.5.1 | `true`（default） | `false`（default） | `true`（ergonomic） |
| JDK 27.0.1.1 | **PrintFlagsFinal 中不存在该 flag**；传入 `-XX:+/-UseCompressedClassPointers` 时输出 `warning: Ignoring option UseCompressedClassPointers; support was removed in 27.0` | `true`（default） | `true`（ergonomic） |

补充实测：
- JDK 25 上 `-XX:+UseCompactObjectHeaders` 与 `-XX:-UseCompactObjectHeaders` 均 exit 0；`-XX:+/-UseCompressedClassPointers` 均接受并给出“deprecated in 25.0”警告；`-XX:-UseCompressedOops` 接受。
- JDK 27 上 `-XX:+/-UseCompactObjectHeaders` 均 exit 0；`-XX:+/-UseCompressedOops` 接受；`UseCompressedClassPointers` 已移除（见上）。
- 项目构建工具链是 Java 25（`gradle.properties: java_version=25`，`build.gradle` 用 toolchain 25 + `options.release=25`）。
- 工具链检查：`gcc`、`cc`、`clang`、`javac` 均存在（后续 JVMTI/native 可选路线具备 C 编译环境）。
- 当前仓库中 `poc/`、`shadow/` 目录均不存在。

## 2. 模块结构与入口

源码目录：

```text
src/main/java/io/mikaple/mixti/
  Mixti.java, Inject.java, At.java, Redirect.java, Overwrite.java,
  Shadow.java, Unique.java, Accessor.java, Invoker.java, MixtiException.java
  callback/CallbackInfo.java, CallbackInfoReturnable.java
  agent/MixtiAgent.java, AttachHelper.java
  internal/
    AsmUtil.java, MixinDefinition.java, MixinParser.java, MixinPlan.java,
    HelperGenerator.java, TargetTransformer.java, ShadowSupport.java,
    WrapOperationSupport.java, Refs.java, MixtiArgs.java
  MixtiRuntime.java
```

入口与启动链路：

- **premain**：`io.mikaple.mixti.agent.MixtiAgent.premain(String, Instrumentation)`
  - 实现：`src/main/java/io/mikaple/mixti/agent/MixtiAgent.java:16`
  - 行为：把 `Instrumentation` 写入系统属性 `io.mikaple.mixti.instrumentation`，没有直接调用 `MixtiRuntime`（避免 ClassLoader 隔离下的静态字段不可见）。
- **agentmain**：`MixtiAgent.agentmain(String, Instrumentation)`（同文件 `:20`），动态 attach 时走同一逻辑。
- **preLaunch**：**不存在**。仓库内没有 Fabric `preLaunch` 入口或任何 preLaunch 适配器。
- **bootstrap**：`MixtiRuntime.bootstrap()`（`src/main/java/io/mikaple/mixti/MixtiRuntime.java:98`）
  - 调用 `ensureInstrumentation()`，触发动态 attach / 读取系统属性中的 Instrumentation，并注册 `ClassFileTransformer`。
- **注册入口**：
  - `MixtiRuntime.register(Class<?> mixinClass)`（`:58`）
  - `MixtiRuntime.register(ClassLoader loader, String mixinClassName)`（`:74`）
  - `MixtiRuntime.registerAll(Class<?>...)`（`:91`）
- **动态 Attach**：
  - `MixtiRuntime.ensureInstrumentation()`（`:231` 起）：优先复用系统属性中的 Instrumentation；否则临时生成只含 `MixtiAgent`/`AttachHelper` 的 agent jar，尝试自 attach；失败则启动子 JVM 执行 `AttachHelper` 加载 agent。
  - `AttachHelper`：`src/main/java/io/mikaple/mixti/agent/AttachHelper.java`，通过反射调用 `com.sun.tools.attach.VirtualMachine`。
- **Instrumentation 持有**：
  - `MixtiRuntime.instrumentation` volatile 字段（`MixtiRuntime.java:52`）
  - `MixtiAgent.INSTRUMENTATION_KEY = "io.mikaple.mixti.instrumentation"`（`MixtiAgent.java:10`）跨 ClassLoader 传递
  - `MixtiRuntime.installInstrumentation(Instrumentation)`（`:105`）加锁并 `inst.addTransformer(new Transformer(), true)`。

构建脚本与测试框架：

- `build.gradle`：`java-library`，toolchain 25，`withSourcesJar()`。
- 依赖（`build.gradle`）：
  - `org.ow2.asm:asm:9.10.1`、`asm-tree:9.10.1`、`asm-commons:9.10.1`（`api`）
  - `io.github.llamalad7:mixinextras-common:0.5.3`（`api`）
  - `net.fabricmc:sponge-mixin:0.17.5+mixin.0.8.7`（`compileOnly` + `testImplementation`）
  - JUnit 5.11.4（`junit-jupiter` + `junit-platform-launcher`，test 范围）
- `settings.gradle`：`rootProject.name = 'Crythst-mixti'`。
- `gradle.properties`：`java_version=25`、`project_group=io.mikaple.mixti`、`project_version=0.1.0`。
- Gradle wrapper：9.9.4（`gradle/wrapper/gradle-wrapper.properties`）。
- jar manifest：`Premain-Class`、`Agent-Class`、`Can-Retransform-Classes: true`、`Can-Redefine-Classes: true`（`build.gradle`）。

## 3. 支持能力清单

### 3.1 注解/注入器解析（`internal/MixinParser.java`）

- 核心注解：`@Mixti`（也兼容 Sponge `Lorg/spongepowered/asm/mixin/Mixin;`），字段 `@Shadow`/`@Unique`/`@Final`/`@Mutable`（`@Final`/`@Mutable` 不参与逻辑），方法 `@Accessor`/`@Invoker`（Mixti 与 Sponge 两套）。
- 注入器（Mixti 与/或 Sponge）：
  - `@Inject`：`HEAD` / `RETURN` / `TAIL` / `INVOKE`（`BEFORE`/`AFTER`、`ordinal`），支持 `cancellable`；回调支持 Mixti 与 Sponge 两套 `CallbackInfo` / `CallbackInfoReturnable`。
  - `@Redirect`（`INVOKE`，支持实例/静态调用、receiver、`@Share`/`@Local` 糖参数）。
  - `@Overwrite`。
  - `@ModifyVariable`（HEAD、`argsOnly`、`index`、`ordinal`、`name`）。
  - `@ModifyArg`、`@ModifyArgs`、`@ModifyConstant`。
  - MixinExtras 原版注解：`@WrapOperation`、`@WrapWithCondition`（v1/v2）、`@ModifyExpressionValue`、`@ModifyReturnValue`、`@ModifyReceiver`、`@WrapMethod`。
  - 糖参数：`@Local`、`@Share`（`LocalRef` 与全部原始类型 ref）、`@Cancellable`。

### 3.2 Schema 类 Mixin 当前处理

对应实现：`internal/TargetTransformer.java` 的 `SchemaOps`（`:677` 起）与 `transform`（`:60` 起），`MixtiRuntime.java` 的 `SCHEMA_LOADED_CLASSES`（`:49`）与 `Transformer.transform`（`:193` 起）。

- **加载期（`classBeingRedefined == null`）**：
  - `SchemaOps.addFromMixin` 收集：
    - 接口：Mixin 是接口则加 Mixin 自身接口；类 Mixin 则加其 `classNode.interfaces`。
    - `@Accessor` / `@Invoker`：在目标类生成公开实现方法，调用 helper 静态方法（底层 `ShadowSupport.getAuto/setAuto` / `invokeAuto`）。
    - 类 Mixin 的非 `private`、非注入 handler、非 `@Shadow`/`@Accessor`/`@Invoker`、有代码的方法：加入 `mergedMethods`，在目标类生成委托方法调用 helper。
    - `@WrapMethod`：重命名原方法为 `mixti$original$<seq>$<name>` 并生成 wrapper，属于 schema 变更。
  - 如果目标类字节码缺少上述成员，`schema.apply` 在返回给 JVM 的字节码副本上添加接口/方法。
- **已加载类 retransform 且需要 schema 变更**：
  - `MixtiRuntime.SCHEMA_LOADED_CLASSES` 只记录“首次加载时已由 Mixti 应用过 schema”的类名。
  - 对已加载类（`classBeingRedefined != null`）若 `schemaNeeded && !schemaAllowed`，`TargetTransformer.transform` 直接抛出：
    `Target is already loaded and this mixin requires schema changes (@Accessor/@Invoker/interface/WrapMethod). Register schema-changing mixins before the target class is loaded.`
  - `MixtiRuntime.registerParsed` 捕获异常后回滚已加入的 `MixinPlan`，并移除 `REGISTERED_MIXINS` 标记。
  - **当前没有“已加载类影子类模式 / klass 指针换血 / 类替换”逻辑**。
- **字段处理**：
  - 不向目标类新增字段（加载期也不加）。
  - `@Shadow` 字段：Unsafe 直接读写目标原有字段。
  - Mixin 自己的非静态字段：旁路表存储。
  - Mixin 静态字段与 `<clinit>`：复制到 helper 类。

### 3.3 旁路存储（Side storage）与 Unsafe

位置：`src/main/java/io/mikaple/mixti/internal/ShadowSupport.java`

- **Unsafe 获取**：`ShadowSupport.findUnsafe()`（`:47`）反射取 `sun.misc.Unsafe.theUnsafe`。
  - 使用 `sun.misc.Unsafe` 的 `getBoolean/getByte/getChar/getShort/getInt/getLong/getFloat/getDouble/getObject`、`put*`、`staticFieldBase/staticFieldOffset/objectFieldOffset`。
  - 没有使用 `jdk.internal.misc.Unsafe`，没有 CAS/compareAndSwap* 调用。
  - 当前 `build.gradle`/测试参数没有 `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`，也没有 `--sun-misc-unsafe-memory-access=allow`。
  - JDK 25 基线测试实测：编译出现 5 条 `Unsafe 是内部专用 API` 警告；测试运行出现 `sun.misc.Unsafe::objectFieldOffset` terminally deprecated 警告；未在 JDK 27 上运行本项目（**JDK 27 的 Unsafe 行为未验证**）。
- **Shadow 字段缓存**：
  - `FIELDS: ConcurrentHashMap<FieldKey, ResolvedField>`，`FieldKey(owner,name,isStatic)`，`ResolvedField(owner,staticBase,offset,type)`。
  - `AUTO_FIELDS: ConcurrentHashMap<AutoFieldKey, ResolvedField>`（供 `@Accessor` 自动解析字段）。
  - `METHODS` / `AUTO_METHODS` 缓存反射 `Method` 或 `MethodHandle`。
- **旁路表数据结构**（`:41-42`, `:323-401`）：
  - `SIDE_QUEUE = new ReferenceQueue<>()`
  - `SIDE = new HashMap<WeakKey, ConcurrentHashMap<String, Object>>()`
  - `WeakKey extends WeakReference<Object>`，identity hash/equals；`expungeSide()` 清理已回收引用。
  - 访问入口：`getSide(Object target, String mixin, String field)` / `setSide(...)`，key 为 `mixinInternalName + "#" + field`；`synchronized(SIDE)` 保护外层表，内层 `ConcurrentHashMap`。
  - `SIDE` 中保存装箱后的值；`HelperGenerator` 对 Mixin 非静态字段生成 `mixti$side$<i>$get/$set` 方法（`HelperGenerator.java:219/239`），原始类型缺失时补默认值。
  - `@Shadow` 字段生成 `mixti$shadow$<i>$get/$set`（`HelperGenerator.java:184/201`）；`@Shadow` 方法生成 `mixti$shadow$call$<i>` 反射桥（`:82` 附近）。

### 3.4 目标类枚举与现有加载/重转换逻辑

- `MixtiRuntime.retransformLoaded(Instrumentation, targetInternalName, mixinLoader)`（`:165`）：
  - 遍历 `inst.getAllLoadedClasses()`；
  - 按 `c.getName().equals(binaryName)` 且 `c.getClassLoader() == mixinLoader` 过滤；
  - 调用 `inst.retransformClasses(targets...)`。
- **没有实例枚举**（没有堆遍历、`LiveInstanceSource`、JVMTI heap walk、native 代码）。
- 现有 schema 校验依赖 `SCHEMA_LOADED_CLASSES` + `ClassFileTransformer` 传入的 `classBeingRedefined` 是否为空。

### 3.5 已有基础设施核对

| 项目 | 状态 | 位置 |
| --- | --- | --- |
| ASM 依赖 | 已有 | `build.gradle`（asm / asm-tree / asm-commons 9.10.1） |
| Instrumentation 持有 | 已有 | `MixtiRuntime.instrumentation`、`MixtiAgent.INSTRUMENTATION_KEY` |
| 目标类枚举逻辑 | 部分已有（仅已加载 `Class<?>` 枚举，非实例枚举） | `MixtiRuntime.retransformLoaded` |
| JVMTI / native 代码 | 缺失 | 仓库无 `.c/.cpp`、无 JNI/JVMTI、无 native 构建步骤 |
| Unsafe 封装 | 已有（仅 `sun.misc.Unsafe`） | `internal/ShadowSupport.java` |
| ClassLoader 内定义辅助类 | 已有 | `MethodHandles.privateLookupIn(mixinClass, ...).defineClass(helperBytes)`，`MixtiRuntime.java:139-146` |
| 头布局探测 / klass 指针逻辑 | 缺失 | 无相关类/字段/代码 |
| 测试框架 | 已有 | JUnit 5.11.4，`build.gradle` |
| 构建脚本 | 已有 | Gradle 9.9.4 wrapper，`build.gradle` / `settings.gradle` / `gradle.properties` |
| 方法体 Mixin 注入路径 | 已有 | `TargetTransformer` + `HelperGenerator` + `AsmUtil` |

## 4. 阶段 1~4 现状标记

| 阶段 | 状态 | 说明 / 对应路径 |
| --- | --- | --- |
| 阶段 1：最小 PoC（独立 `poc/`、Shadow 类、klass 换血、预热/GC/矩阵） | **缺失** | 无 `poc/` 目录；无 `Shadow extends Target` 示例；无 `allocateInstance` 样本；无 klass 头布局探测；无 `run-matrix.sh`；无 `RESULTS.md` |
| 阶段 2：字段空隙探测（`maxFieldEnd`、`$ext`、全 int/long/byte/多层继承、回退旁路） | **缺失** | 仓库无 `maxFieldEnd` / `$ext` / 字段布局探测；现有旁路表在 `internal/ShadowSupport.java`（`SIDE`、`getSide/setSide`），`HelperGenerator` 生成 `mixti$side$*`，可复用；当前没有字段添加逻辑 |
| 阶段 3：枚举存活实例（`LiveInstanceSource`、并发验证、可选 JVMTI） | **缺失** | 无 `LiveInstanceSource`；无堆遍历/实例枚举；无并发换血测试；无 JVMTI/native；`gcc`/`clang` 可用（仅环境具备，代码不存在） |
| 阶段 4：接入现有 Mixin 流程（已加载类→影子类模式、每个目标合并 `T$$Mixti`、`new T` 改写、负面测试/回退） | **部分已有** | 已有 schema 收集/应用分支：`internal/TargetTransformer.java` 的 `SchemaOps`（`:677` 起）及 `transform`（`:60` 起），已有加载期接口/方法/`@Accessor`/`@Invoker`/`@WrapMethod` 合并、已加载类报错拒绝（`TargetTransformer.java:88-93`）；**缺失** 影子类生成 `T$$Mixti`、klass 指针换血、`new T` 字节码改写、`LiveInstanceSource` 替换、final/finalizer/`getClass()` 负面测试及回退影子模式 |

因此后续仅需实现阶段 1、2、3（缺失）以及阶段 4 中列出的缺失部分；现有方法体 retransform 路径和旁路存储语义保持不变。

## 5. 现有测试与基线运行

测试框架：JUnit 5.11.4，测试文件位于 `src/test/java/io/mikaple/mixti/`。

测试覆盖现状（13 个 `@Test`）：

- `MixtiRuntimeTest`（4）：未加载目标类（独立 `IsolatedLoader`）加载期转换；已加载目标类顺序 retransform；Inject/Redirect/Overwrite/Shadow 字段/Shadow 方法/Static Shadow；Mixin 私有实例字段旁路存储；Instrumentation 状态。
- `OpsMixinsTest`（3）：TAIL、INVOKE BEFORE/AFTER 注入、实例 Redirect、静态 Overwrite、void/long 注入、cancellable INVOKE 提前返回（void / 非 void / BEFORE / AFTER）；非法 Mixin 报错与回滚。
- `CompatMixinsTest`（1）：lambda（invokedynamic 重写）、构造函数 RETURN 注入、`@Share` + `@WrapOperation`、Sponge 风格 `@Mixin` + Sponge `CallbackInfoReturnable`。
- `ExtrasMixinsTest`（3）：MixTIn Extras/Sponge 注入器（WrapOperation 静态/实例、WrapWithCondition、ModifyExpressionValue、ModifyReturnValue、ModifyReceiver、ModifyVariable + @Local、ModifyArg、ModifyArgs、ModifyConstant、Share、Local）；未加载类 Accessor/Invoker/WrapMethod；已加载目标类 schema Mixin 明确拒绝。
- `MergeMixinsTest`（2）：类 Mixin 接口与普通方法合并到未加载目标类；裸方法名按 handler 参数类型解析重载。

基线命令与实际结果（JDK 25 toolchain）：

```bash
cd /home/mikaple/Projects/Crythst-mixti
JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew test --rerun-tasks --console=plain
```

结果：`BUILD SUCCESSFUL in 15s`，**13/13 测试 PASSED**（输出中同时观察到动态 agent 加载警告与 `sun.misc.Unsafe::objectFieldOffset` terminally deprecated 警告）。完整输出保存在 `/tmp/opencode/mixti-baseline-test.txt`。

注意：当前没有在 JDK 27 上运行现有测试（Gradle toolchain 固定 Java 25）；JDK 27 行为将在后续阶段实际矩阵测试中验证。
