# Crythst-mixti

Crythst-mixti 是一个面向 Java 25 / Minecraft 的运行时 Mixin 实现，现已使用 **ASM** 重写字节码引擎，并直接兼容 **原版 MixinExtras** 与 **SpongePowered Mixin 注解/回调**。

- `@Mixin` 的 Mixti 注解为 **`@Mixti`**；同时也能直接解析 Sponge 的 `@Mixin`、`@Inject`、`@Redirect`、`@ModifyVariable`、`@Accessor`、`@Invoker` 等注解。
- **直接加载原版 MixinExtras**：依赖并直接使用 `com.llamalad7.mixinextras` 的注解与运行时接口（`Operation`、`LocalRef` / `LocalIntRef` / `LocalBooleanRef` 等），无需改写 Mixin 源码。
- 支持在**任意时刻**应用方法体级别的 Mixin：
  - 目标类尚未加载：在类加载阶段由 `ClassFileTransformer` 直接转换。
  - 目标类已经加载：动态 Attach agent 后用 `Instrumentation.retransformClasses` 立即重转换。
- 支持**目标类复制修改替换**式的加载期 schema 变换：读取目标类原字节码 → 在 ASM `ClassNode` 副本上添加接口 / 方法（`@Accessor`、`@Invoker`）或重命名原方法（`@WrapMethod`）→ 写出新字节码交给 JVM 作为该类的新定义。已加载类受 JVM 重定义规则限制，不能增删成员；遇到这种情况会明确报错而不是静默失败。

## 依赖

主代码依赖：

- `org.ow2.asm:asm`、`asm-tree`、`asm-commons` `9.10.1`
- `io.github.llamalad7:mixinextras-common:0.5.3`（直接使用原 MixinExtras 注解和接口）
- `net.fabricmc:sponge-mixin` 仅 `compileOnly`（解析 Sponge 注解/回调类型时使用；只写 `@Mixti` + MixinExtras 时运行期不需要）

## 核心设计

### 1. 任意时间方法体 Mixin

注册 `@Mixti` 类时，Mixti 会：

1. 用 ASM 读取 Mixin 字节码，解析出目标、handler、注入点、`@Shadow`、`@Accessor`、`@Invoker` 和 MixinExtras 注解。
2. 生成一个独立 helper 类：
   - Mixin 的实例方法转换成首参数为目标对象的静态方法（`this` 原本占 slot 0，因此局部变量布局不变）。
   - `@Shadow` 字段通过 `sun.misc.Unsafe` 读写；`@Shadow` 方法通过缓存的反射 / `MethodHandles` 调用。
   - Mixin 自己的实例字段使用按目标实例隔离的弱引用旁路存储；静态字段和 `<clinit>` 复制到 helper。
   - handler 中的 lambda / 方法引用（`invokedynamic`、`MethodHandle`、`ConstantDynamic`）会被重写到 helper。
3. 使用动态 Attach（首次注册时自动完成，或通过 `-javaagent:mixti.jar` 预加载），注册可 retransform 的 `ClassFileTransformer`。
4. 目标类只改方法体，不新增字段/方法，所以已加载类也能随时 retransform。

### 2. 加载期 Schema 变换（复制 → 修改 → 替换原类定义）

对需要改变类成员结构的 Mixin：

- 接口 Mixin / `@Accessor` / `@Invoker`：
  - 目标类复制为 ASM `ClassNode` 后，向 `interfaces` 添加 Mixin 接口，并生成公开实现方法。
  - 访问器通过 `ShadowSupport.getAuto/setAuto`（Unsafe）读写目标字段；Invoker 通过 `ShadowSupport.invokeAuto` 调用目标方法。
- 类 Mixin 的接口/普通方法合并：
  - Mixin 类 `implements` 的接口会加入目标类接口列表；
  - Mixin 中非 `private`、非注入 handler、非 `@Shadow`/`@Accessor`/`@Invoker` 的方法会生成目标类委托方法（调用 helper 静态实现），支持接口实现方法与覆盖目标父类方法的 Mixin（如 `Mob implements StructurePathMob`、`ClientLevel.clip`）。
- 裸方法名选择器（如 `method = "submitNameDisplay"`）遇到重载时，会根据 handler 参数类型自动筛选匹配的重载。
- `@WrapMethod`：
  - 将原方法体复制重命名为 `mixti$original$<seq>$<name>` 的私有合成方法。
  - 原方法体替换为调用 handler，并向 handler 传入原 MixinExtras `Operation`（绑定目标对象，`original.call(args...)` 调用重命名后的原方法）。

这类变换在目标类**尚未加载**时由 transformer 直接完成。如果目标类已经加载，JVM 的 retransform/redefine 规则禁止增删接口、字段或方法；Mixti 会抛出明确异常说明该 Mixin 必须在目标类加载前注册（无法把已存在实例迁移到修改后的类）。

### 3. 完整支持范围

#### Mixti 注解

| 注解 | 说明 |
| --- | --- |
| `@Mixti(value, targets, priority)` | 声明 Mixin 与目标类；同时兼容 Sponge `@Mixin`。 |
| `@Inject(method, at, cancellable)` | `HEAD`（构造函数会插到 `super()`/`this()` 调用之后）、`RETURN`、`TAIL`、`INVOKE`（`BEFORE`/`AFTER`、`ordinal`）。支持前缀参数、`CallbackInfo` / `CallbackInfoReturnable`（Mixti 和 Sponge 两套回调类型都支持）。 |
| `@Redirect(method, at)` | 重定向 `/INVOKE` 方法调用；支持实例/静态调用、receiver 参数和 `@Share`/`@Local` 糖参数。 |
| `@Overwrite` | 替换目标方法体；支持默认按 handler 名 + 描述符匹配或显式 `method`。 |
| `@Shadow` / `@Unique` | 目标字段/方法 shadow；Mixin 私有成员。 |
| `@Accessor` / `@Invoker` | 字段访问器与目标方法调用器（加载期添加接口和实现方法）。 |
| `@At(value, target, shift, ordinal)` | 支持 Mixti 的 `@At` 与 Sponge `@At`。 |

#### Sponge 注入器（直接兼容原注解）

- `@Inject`、`@Redirect`、`@Overwrite`
- `@ModifyVariable`（`HEAD`、`argsOnly`、`index`、`ordinal`、`name`，支持 `@Local` 糖参数）
- `@ModifyArg`（`index`；未指定时按 handler 参数类型匹配参数）
- `@ModifyArgs`（传入 Sponge `Args` 的可变实现 `MixtiArgs`）
- `@ModifyConstant`（int/long/float/double/string/class/null 常量）
- `@Accessor`、`@Invoker`、`@Shadow`、`@Unique`

#### 原版 MixinExtras（无需修改 import，直接加载原注解/接口）

- `@WrapOperation`（方法调用，`Operation` 为原版 `com.llamalad7.mixinextras.injector.wrapoperation.Operation`）
- `@WrapWithCondition`（v1 / v2，直接支持）
- `@ModifyExpressionValue`（方法调用返回值）
- `@ModifyReturnValue`
- `@ModifyReceiver`
- `@WrapMethod`
- `@Local`（`argsOnly`、`index`、`ordinal`、`name`、`type`；非参数局部变量需要调试 LocalVariableTable 或显式 `index`）
- `@Share`（`LocalRef<T>` 及全部原始类型 `LocalBooleanRef` / `LocalByteRef` / `LocalCharRef` / `LocalShortRef` / `LocalIntRef` / `LocalLongRef` / `LocalFloatRef` / `LocalDoubleRef`，`namespace` 支持）
- `@Cancellable` 参数标记已解析（与可取消回调配合）

#### 运行期能力

- 目标类未加载：加载期 transformer 直接完成所有变换。
- 目标类已加载：所有不改变成员结构的方法体注入可立即 retransform；重复注册多个 Mixin 会叠加应用。
- 动态 Attach 失败时自动启动子 JVM 执行 Attach；也支持 `-javaagent:Crythst-mixti-0.1.0.jar` 预加载。
- 注入点未匹配、类型不匹配、ordinal 越界、非法 Mixin 均会显式报错并回滚本次注册。

## 用法

```java
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import io.mikaple.mixti.*;
import org.spongepowered.asm.mixin.injection.At;

@Mixti(Greeter.class)
public abstract class GreeterMixin {
    @Shadow private int count;

    @Inject(method = "add(II)I", at = @io.mikaple.mixti.At("HEAD"), cancellable = true)
    private void head(int a, int b, io.mikaple.mixti.callback.CallbackInfoReturnable<Integer> cir) {
        if (a < 0) {
            cir.setReturnValue(0);
            cir.cancel();
        }
    }

    // 原版 MixinExtras 注解可直接使用
    @WrapOperation(method = "staticCall(I)I",
            at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I"))
    private int wrapMax(int a, int b, Operation<Integer> original) {
        return original.call(a + 1, b) + 100;
    }

    @ModifyReturnValue(method = "modifyReturn(I)I", at = @At("RETURN"))
    private int changeReturn(int original) {
        return original + 1;
    }

    @Inject(method = "localSugar(I)I",
            at = @io.mikaple.mixti.At(value = "INVOKE", target = "Ljava/lang/Math;max(II)I"))
    private void capture(@Local(index = 2) int local) {
        count = local;
    }
}

// 访问器 / Invoker 接口（目标类加载前注册）
@Mixti(targets = "com.example.AccessTarget")
public interface AccessTargetMixin {
    @Accessor("secret")
    int getSecret();

    @Accessor("secret")
    void setSecret(int value);

    @Invoker("secretMethod")
    int callSecretMethod(int a);
}
```

注册：

```java
MixtiRuntime.bootstrap();                     // 可选：提前安装 agent/transformer
MixtiRuntime.register(GreeterMixin.class);     // 类已加载/未加载均可（仅方法体注入）
MixtiRuntime.register(loader, "com.example.MixinName"); // 按类名 + ClassLoader 注册
```

## 构建与测试

要求 **JDK 25**。

```bash
./gradlew test
./gradlew build
```

测试覆盖：

- 未加载目标类（独立 ClassLoader）的加载期转换；
- 已加载目标类的多次顺序 retransform；
- Mixti `@Inject` / `@Redirect` / `@Overwrite` / `@Shadow` / `@Unique`；
- HEAD / RETURN / TAIL / INVOKE（BEFORE/AFTER）、void / long 返回值、构造函数返回注入；
- 静态/实例字段 shadow、私有方法 shadow；
- Mixin lambda / 方法引用（`invokedynamic` 重写）；
- Sponge 风格 `@Mixin` + `@Inject` + Sponge `CallbackInfoReturnable`；
- Sponge `@ModifyVariable`（含 `@Local`）、`@ModifyArg`、`@ModifyArgs`、`@ModifyConstant`；
- 原版 MixinExtras `@WrapOperation`（静态/实例、`Operation.call`）、`@WrapWithCondition`、`@ModifyExpressionValue`、`@ModifyReturnValue`、`@ModifyReceiver`、`@Local`、`@Share`；
- 加载期 `@Accessor` / `@Invoker` 接口实现与 `@WrapMethod`；
- 对已加载目标注册 schema Mixin 的明确拒绝与回滚。

## 后续接入 Minecraft

1. 在 Fabric 入口扫描 `@Mixti` / `@Mixin` 类并注册；schema Mixin 尽早注册（在 MC 类被加载前）。
2. 使用 Fabric 映射（intermediary / mojmap）重写目标类名、方法/字段描述符与 `@At` 目标；解析层已全部基于字符串字节码，不加载目标类。
3. 可以通过 `-javaagent` 启动，或在允许 Attach 的完整 JDK 上动态 Attach。
4. helper 定义在 Mixin 所在 ClassLoader 的同包（Knot ClassLoader 下与 MC 目标类一致）。
5. 当前已覆盖 Crythst / Crythst-quasar 现有 Mixin 使用的 MixinExtras 注解；表达式系统 `@Expression` / `@Definition` 以及 `@WrapOperation` 对字段访问 / `NEW` / `instanceof` / 常量等非方法调用表达式的扩展尚未实现，可在后续按需补充。

## 已知限制

- JVM 禁止对已加载类增删接口、字段和方法，因此 `@Accessor` / `@Invoker` / 接口 Mixin / `@WrapMethod` 只支持尚未加载的目标类；已加载目标会明确报错。
- `@WrapOperation` / `@WrapWithCondition` / `@ModifyExpressionValue` / `@ModifyReceiver` / `@ModifyArg` / `@ModifyArgs` 当前针对方法调用（`@At("INVOKE")`）；`@ModifyConstant` 针对常量子。
- `@Local` 捕获非参数局部变量依赖类的 `LocalVariableTable`（需编译调试信息），或显式提供 `index` / `argsOnly`。
- `@WrapMethod` 不能与同一目标方法上的其他注入器组合。
- Mixin 构造函数 `<init>` 不复制到 helper；实例字段请在 handler 中初始化或使用旁路存储默认值。
- Mixin 与目标类应在同一 ClassLoader（或目标可见 Mixin 所在 ClassLoader 的 helper）；已加载目标类 retransform 只匹配 Mixin 所用 ClassLoader 中的同名类。
- `sun.misc.Unsafe` 仍用于字段 shadow / 旁路存储，JDK 25 会打印 terminally-deprecated 警告；未来可能需要迁移到 `VarHandle`。

## 许可

MIT License，版权归 mikaple 所有；见 [LICENSE](LICENSE)。

第三方组件：ASM（BSD-3-Clause）、MixinExtras（MIT）、SpongePowered Mixin（MIT，仅兼容其注解/回调类型）。
