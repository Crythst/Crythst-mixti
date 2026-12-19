# Hash 扩展与 compact headers slack 补测结果（已实测）

- 环境：JDK25 `25.0.5.1` compact（`-XX:+UseCompactObjectHeaders`）；JDK27 `27.0.1.1` 默认 compact。
- 运行入口：`poc/run-hash-slack.sh`（4/4 配置 exit 0，`HASHSLACK_FLAG` 数量均为 0，全部 `HASHSLACK_DONE anyShape=true unsafe=false`）。
- 测试源码：`poc/src/poc/shapes/HashSlackMain.java`。
- 日志：`poc/logs/hashslack-JDK25-compact-G1.log`、`hashslack-JDK25-compact-ZGC.log`、`hashslack-JDK27-compact-G1.log`、`hashslack-JDK27-compact-ZGC.log`；对应 GC 日志 `hashslack-*-gc.log`；每行原始输出包含完整步骤。

## 1. 测试配置与移动证据方法

- G1 配置（为了在两次 GC 后都仍能观察到年轻对象移动，显式固定 tenuring 参数；完整 flags 见日志首行）：
  `-XX:+UseG1GC -Xmx256m -XX:InitialTenuringThreshold=15 -XX:MaxTenuringThreshold=15 -XX:TargetSurvivorRatio=100`
- ZGC 配置：
  `-XX:+UseZGC -Xmx256m -XX:ZCollectionInterval=0.05 -XX:ZCollectionIntervalMinor=0.05`
- 对象地址证据（不使用 JVMTI）：把被测对象放在 `Object[1] holder`，GC 后通过 `jdk.internal.misc.Unsafe.getInt/getLong` 读取 `holder[0]` 的**原始引用槽位值**：
  - G1 compressed oops（`refScale=4`, `arrayBase=12`）：原始压缩 oop（32-bit）。
  - ZGC（`refScale=8`, `arrayBase=16`）：原始 64-bit colored zpointer；取其低 32 位作为 4G heap reservation 内的地址/页偏移 key（高位 color/remap 位不参与 key 比较）。
  - 强制移动：持续分配 `byte[32K]` 垃圾小批次并轮询 `holder[0]` 原始值，直到地址 key 变化后立刻停止（G1 用 tenuring 参数避免对象第一次 GC 后即晋升 old 无法再移动；`-Xlog:gc` 日志分别记录 G1 Pause Young 3/4 次、ZGC Minor/Major 8/16 与 10/14 次）。
  - 下表中 `moved_after_hash` / `moved_after_id` 行给出移动前后 rawRef/addrKey、GC 计数、分配批次；`moved=true` 表示地址 key 确实变化。
- 每个配置仅对 `FieldLayoutProbe.probeIntHandle` 判定有 4 字节 slack 的 shape 运行：
  - compact G1：`with-byte`（size16，maxFieldEnd=11，tailSlack=5，handleOffset=12）。
  - compact ZGC：`with-byte`（16/11/5/12）、`mc-like-40`（240/234/6/236）、`mc-like-56`（344/337/7/340）。

## 2. 结论（已实测）

- **对象大小**：所有 shape 在 created、hash+GC moved、swap、id write、再 GC moved 每一步 `Instrumentation.getObjectSize` 均保持不变（16 / 240 / 344 字节），未观察到 hash 导致对象变大；所有 `sizeUnchanged=true`。
- **slack 原始字节**：
  - 取 hash 前、取 hash 后、hash+GC moved 后：slack 区（`[maxFieldEnd, targetSize)`）全部为 `00...00`，handle 区域也为全 0；没有观察到 identityHashCode 写入 slack。
  - 写入 `$id` 后：仅在 handle 4 字节出现小端 id（如 id=1 → `01000000`，落在 slack 尾部/中间），其余 slack 字节仍为 0；再次 GC 移动后保持不变。
  - reverse 顺序（先写 `$id` 再取 hash）：取 hash 前后 `slackChangedByHash=false`、`idChangedByHash=false`，hash 未写 slack，`$id` 未被覆盖。
- **hash 与 `$id` 校验**：forward 与 reverse 均通过；hash 始终不变，`$id` raw int 与 IdMode 读值一致，payload 弱引用存活；`HASHSLACK_PASS` 共 16 个顺序场景（8 个 config×shape 组合 × forward/reverse），无 `HASHSLACK_FLAG`、无 `SEVERE_DEFECT`、无崩溃。
- 因此按任务 4 的条件：**本次测试未发现 hash 扩展占用 slack 或让对象变大，IdMode 不属于“compact 下因 hash 扩展而不安全”的情况，不触发 compact 禁用条件**。
- 但按调整策略，**IdMode 仍暂列为实验项，不进入默认模式选择**；默认 `ModeSelector` 已改为 `direct-field -> fast-side-table`，日志明确输出 `id=experimental-disabled`（见 `poc/logs/adjust-mode-*.log`）。

## 3. 关键步骤摘录（完整 88 步见下表）

| 配置 / shape / 顺序 | 关键事实 |
| --- | --- |
| JDK25 compact G1 / with-byte / forward | hash=1368884364；hash后移动 raw `0xfe4d6768->0xfb800258` (gc 0->1)，slack 全 0；写 id=1 后 slack `0001000000`；再移动 raw `0xfb800258->0xf7e057f0` (gc 1->2)，hash/id 不变。 |
| JDK25 compact G1 / with-byte / reverse | 写 id=2 后 slack `0002000000`；取 hash=1530388690 后 slack/id 不变；移动 raw `0xfe7e20e8->0xf5c051e0` (gc 2->3)，hash/id 不变。 |
| JDK27 compact G1 / with-byte / forward | hash=1637506559；移动 raw `0xf0373aa8->0xf05196f0` (gc 1->2)，slack 全 0；写 id=1 后 slack `0001000000`；再移动 raw `0xf05196f0->0xf0300270` (gc 2->3)，hash/id 不变。 |
| JDK27 compact G1 / with-byte / reverse | id=2，hash=1811075214；取 hash 前后 slack 不变；移动 raw `0xf1779fc8->0xf0a00270` (gc 3->4)，hash/id 不变。 |
| JDK25/27 compact ZGC / with-byte, mc-like-40, mc-like-56 | 3 个 shapes 的 forward/reverse 全部通过；例如 JDK27 ZGC with-byte forward: hash=1637506559，移动 key `0x99dd1510->0x99dd1a20` (gc 12->14)，slack 全 0；id=1 后 slack `0001000000`；再移动 key `0x97308a30->0x97308510` (gc 18->21)；reverse hash=1811075214，`slackChangedByHash=false`，移动 key `0x209e1530->0x209e1a20` (gc 24->27)。mc-like-40/56 同样保持 size 240/344、slack 全 0/handle id 不变。 |

## 4. 逐步完整记录

| JDK/GC | shape | order | step | size | slack bytes | handleRegion | hash | $id | rawRef / GC evidence |
| --- | --- | --- | --- | ---: | --- | --- | ---: | ---: | --- |
| JDK25-compact-G1 | with-byte | forward | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0xfe4d6768 |
| JDK25-compact-G1 | with-byte | forward | hash_taken | 16 | 0000000000 | 00000000 | 1368884364 | 0 | raw 0xfe4d6768 |
| JDK25-compact-G1 | with-byte | forward | moved_after_hash | 16 | 0000000000 | 00000000 | 1368884364 | 0 | raw 0xfe4d6768->0xfb800258; key 0xfe4d6768->0xfb800258; gc 0->1, batches 42; moved=true; sizeUnchanged=true |
| JDK25-compact-G1 | with-byte | forward | swapped | 16 | 0000000000 | 00000000 | 1368884364 | 0 | raw 0xfb800258 |
| JDK25-compact-G1 | with-byte | forward | id_written | 16 | 0001000000 | 01000000 | 1368884364 | 1 | raw 0xfb800258 |
| JDK25-compact-G1 | with-byte | forward | moved_after_id | 16 | 0001000000 | 01000000 | 1368884364 | 1 | raw 0xfb800258->0xf7e057f0; key 0xfb800258->0xf7e057f0; gc 1->2, batches 100; moved=true |
| JDK25-compact-G1 | with-byte | reverse | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0xfe7e20e8 |
| JDK25-compact-G1 | with-byte | reverse | swapped | 16 | 0000000000 | 00000000 | unset | 0 | raw 0xfe7e20e8 |
| JDK25-compact-G1 | with-byte | reverse | id_written | 16 | 0002000000 | 02000000 | unset | 2 | raw 0xfe7e20e8 |
| JDK25-compact-G1 | with-byte | reverse | hash_taken_after_id | 16 | 0002000000 | 02000000 | 1530388690 | 2 | raw 0xfe7e20e8; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK25-compact-G1 | with-byte | reverse | moved_after_hash | 16 | 0002000000 | 02000000 | 1530388690 | 2 | raw 0xfe7e20e8->0xf5c051e0; key 0xfe7e20e8->0xf5c051e0; gc 2->3, batches 133; moved=true |
| JDK25-compact-ZGC | with-byte | forward | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0x80000ff2ed1510 |
| JDK25-compact-ZGC | with-byte | forward | hash_taken | 16 | 0000000000 | 00000000 | 598446861 | 0 | raw 0x80000ff2ed1a20 |
| JDK25-compact-ZGC | with-byte | forward | moved_after_hash | 16 | 0000000000 | 00000000 | 598446861 | 0 | raw 0x80000ff2ed1a20->0x40000838fb88510; key 0xf2ed1a20->0x8fb88510; gc 18->20, batches 13; moved=true; sizeUnchanged=true |
| JDK25-compact-ZGC | with-byte | forward | swapped | 16 | 0000000000 | 00000000 | 598446861 | 0 | raw 0x800000033d1530 |
| JDK25-compact-ZGC | with-byte | forward | id_written | 16 | 0001000000 | 01000000 | 598446861 | 1 | raw 0x800000033d1530 |
| JDK25-compact-ZGC | with-byte | forward | moved_after_id | 16 | 0001000000 | 01000000 | 598446861 | 1 | raw 0x800000033d1530->0x1000000067a2a30; key 0x33d1530->0x67a2a30; gc 24->28, batches 64; moved=true |
| JDK25-compact-ZGC | with-byte | reverse | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0x40002fec0208a20 |
| JDK25-compact-ZGC | with-byte | reverse | swapped | 16 | 0000000000 | 00000000 | unset | 0 | raw 0x40002fec0208a20 |
| JDK25-compact-ZGC | with-byte | reverse | id_written | 16 | 0002000000 | 02000000 | unset | 2 | raw 0x40002fec0208a20 |
| JDK25-compact-ZGC | with-byte | reverse | hash_taken_after_id | 16 | 0002000000 | 02000000 | 1289696681 | 2 | raw 0x40002fec0208a20; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK25-compact-ZGC | with-byte | reverse | moved_after_hash | 16 | 0002000000 | 02000000 | 1289696681 | 2 | raw 0x40002fec0208a20->0x40002fec0208510; key 0xc0208a20->0xc0208510; gc 30->33, batches 33; moved=true |
| JDK25-compact-ZGC | mc-like-40 | forward | created | 240 | 000000000000 | 00000000 | unset | 0 | raw 0x8000a3ff591510 |
| JDK25-compact-ZGC | mc-like-40 | forward | hash_taken | 240 | 000000000000 | 00000000 | 2143192188 | 0 | raw 0x8000a3ff591510 |
| JDK25-compact-ZGC | mc-like-40 | forward | moved_after_hash | 240 | 000000000000 | 00000000 | 2143192188 | 0 | raw 0x8000a3ff591510->0x8000a3ff591620; key 0xff591510->0xff591620; gc 36->40, batches 90; moved=true; sizeUnchanged=true |
| JDK25-compact-ZGC | mc-like-40 | forward | swapped | 240 | 000000000000 | 00000000 | 2143192188 | 0 | raw 0x100004000822630 |
| JDK25-compact-ZGC | mc-like-40 | forward | id_written | 240 | 000003000000 | 03000000 | 2143192188 | 3 | raw 0x100004000822630 |
| JDK25-compact-ZGC | mc-like-40 | forward | moved_after_id | 240 | 000003000000 | 03000000 | 2143192188 | 3 | raw 0x100004000822630->0x100004000822510; key 0x822630->0x822510; gc 40->44, batches 80; moved=true |
| JDK25-compact-ZGC | mc-like-40 | reverse | created | 240 | 000000000000 | 00000000 | unset | 0 | raw 0x8000987cd01510 |
| JDK25-compact-ZGC | mc-like-40 | reverse | swapped | 240 | 000000000000 | 00000000 | unset | 0 | raw 0x8000987cd01510 |
| JDK25-compact-ZGC | mc-like-40 | reverse | id_written | 240 | 000004000000 | 04000000 | unset | 4 | raw 0x8000987cd01510 |
| JDK25-compact-ZGC | mc-like-40 | reverse | hash_taken_after_id | 240 | 000004000000 | 04000000 | 1100439041 | 4 | raw 0x8000987cd01510; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK25-compact-ZGC | mc-like-40 | reverse | moved_after_hash | 240 | 000004000000 | 04000000 | 1100439041 | 4 | raw 0x8000987cd01510->0x8000987cd01620; key 0x7cd01510->0x7cd01620; gc 44->46, batches 62; moved=true |
| JDK25-compact-ZGC | mc-like-56 | forward | created | 344 | 00000000000000 | 00000000 | unset | 0 | raw 0x10001962b202620 |
| JDK25-compact-ZGC | mc-like-56 | forward | hash_taken | 344 | 00000000000000 | 00000000 | 1973538135 | 0 | raw 0x10001962b202620 |
| JDK25-compact-ZGC | mc-like-56 | forward | moved_after_hash | 344 | 00000000000000 | 00000000 | 1973538135 | 0 | raw 0x10001962b202620->0x10001962b202910; key 0x2b202620->0x2b202910; gc 48->51, batches 15; moved=true; sizeUnchanged=true |
| JDK25-compact-ZGC | mc-like-56 | forward | swapped | 344 | 00000000000000 | 00000000 | 1973538135 | 0 | raw 0x800008067a1930 |
| JDK25-compact-ZGC | mc-like-56 | forward | id_written | 344 | 00000005000000 | 05000000 | 1973538135 | 5 | raw 0x800008067a1930 |
| JDK25-compact-ZGC | mc-like-56 | forward | moved_after_id | 344 | 00000005000000 | 05000000 | 1973538135 | 5 | raw 0x800008067a1930->0x200002019e84a20; key 0x67a1930->0x19e84a20; gc 51->58, batches 124; moved=true |
| JDK25-compact-ZGC | mc-like-56 | reverse | created | 344 | 00000000000000 | 00000000 | unset | 0 | raw 0x4000923f6188a20 |
| JDK25-compact-ZGC | mc-like-56 | reverse | swapped | 344 | 00000000000000 | 00000000 | unset | 0 | raw 0x4000923f6188a20 |
| JDK25-compact-ZGC | mc-like-56 | reverse | id_written | 344 | 00000003000000 | 03000000 | unset | 3 | raw 0x4000923f6188a20 |
| JDK25-compact-ZGC | mc-like-56 | reverse | hash_taken_after_id | 344 | 00000003000000 | 03000000 | 1023487453 | 3 | raw 0x4000923f6188a20; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK25-compact-ZGC | mc-like-56 | reverse | moved_after_hash | 344 | 00000003000000 | 03000000 | 1023487453 | 3 | raw 0x4000923f6188a20->0x4000923f6188510; key 0xf6188a20->0xf6188510; gc 58->61, batches 174; moved=true |
| JDK27-compact-G1 | with-byte | forward | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0xf04da590 |
| JDK27-compact-G1 | with-byte | forward | hash_taken | 16 | 0000000000 | 00000000 | 1637506559 | 0 | raw 0xf0373aa8 |
| JDK27-compact-G1 | with-byte | forward | moved_after_hash | 16 | 0000000000 | 00000000 | 1637506559 | 0 | raw 0xf0373aa8->0xf05196f0; key 0xf0373aa8->0xf05196f0; gc 1->2, batches 2; moved=true; sizeUnchanged=true |
| JDK27-compact-G1 | with-byte | forward | swapped | 16 | 0000000000 | 00000000 | 1637506559 | 0 | raw 0xf05196f0 |
| JDK27-compact-G1 | with-byte | forward | id_written | 16 | 0001000000 | 01000000 | 1637506559 | 1 | raw 0xf05196f0 |
| JDK27-compact-G1 | with-byte | forward | moved_after_id | 16 | 0001000000 | 01000000 | 1637506559 | 1 | raw 0xf05196f0->0xf0300270; key 0xf05196f0->0xf0300270; gc 2->3, batches 2; moved=true |
| JDK27-compact-G1 | with-byte | reverse | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0xf1779fc8 |
| JDK27-compact-G1 | with-byte | reverse | swapped | 16 | 0000000000 | 00000000 | unset | 0 | raw 0xf1779fc8 |
| JDK27-compact-G1 | with-byte | reverse | id_written | 16 | 0002000000 | 02000000 | unset | 2 | raw 0xf1779fc8 |
| JDK27-compact-G1 | with-byte | reverse | hash_taken_after_id | 16 | 0002000000 | 02000000 | 1811075214 | 2 | raw 0xf1779fc8; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK27-compact-G1 | with-byte | reverse | moved_after_hash | 16 | 0002000000 | 02000000 | 1811075214 | 2 | raw 0xf1779fc8->0xf0a00270; key 0xf1779fc8->0xf0a00270; gc 3->4, batches 12; moved=true |
| JDK27-compact-ZGC | with-byte | forward | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0x80000d99dd1510 |
| JDK27-compact-ZGC | with-byte | forward | hash_taken | 16 | 0000000000 | 00000000 | 1637506559 | 0 | raw 0x80000d99dd1510 |
| JDK27-compact-ZGC | with-byte | forward | moved_after_hash | 16 | 0000000000 | 00000000 | 1637506559 | 0 | raw 0x80000d99dd1510->0x80000d99dd1a20; key 0x99dd1510->0x99dd1a20; gc 12->14, batches 16; moved=true; sizeUnchanged=true |
| JDK27-compact-ZGC | with-byte | forward | swapped | 16 | 0000000000 | 00000000 | 1637506559 | 0 | raw 0x400008197308a30 |
| JDK27-compact-ZGC | with-byte | forward | id_written | 16 | 0001000000 | 01000000 | 1637506559 | 1 | raw 0x400008197308a30 |
| JDK27-compact-ZGC | with-byte | forward | moved_after_id | 16 | 0001000000 | 01000000 | 1637506559 | 1 | raw 0x400008197308a30->0x400008197308510; key 0x97308a30->0x97308510; gc 18->21, batches 36; moved=true |
| JDK27-compact-ZGC | with-byte | reverse | created | 16 | 0000000000 | 00000000 | unset | 0 | raw 0x20001b482784510 |
| JDK27-compact-ZGC | with-byte | reverse | swapped | 16 | 0000000000 | 00000000 | unset | 0 | raw 0x20001b482784510 |
| JDK27-compact-ZGC | with-byte | reverse | id_written | 16 | 0002000000 | 02000000 | unset | 2 | raw 0x80006d209e1530 |
| JDK27-compact-ZGC | with-byte | reverse | hash_taken_after_id | 16 | 0002000000 | 02000000 | 1811075214 | 2 | raw 0x80006d209e1530; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK27-compact-ZGC | with-byte | reverse | moved_after_hash | 16 | 0002000000 | 02000000 | 1811075214 | 2 | raw 0x80006d209e1530->0x80006d209e1a20; key 0x209e1530->0x209e1a20; gc 24->27, batches 61; moved=true |
| JDK27-compact-ZGC | mc-like-40 | forward | created | 240 | 000000000000 | 00000000 | unset | 0 | raw 0x400050d94f08a20 |
| JDK27-compact-ZGC | mc-like-40 | forward | hash_taken | 240 | 000000000000 | 00000000 | 231685785 | 0 | raw 0x400050d94f08a20 |
| JDK27-compact-ZGC | mc-like-40 | forward | moved_after_hash | 240 | 000000000000 | 00000000 | 231685785 | 0 | raw 0x400050d94f08a20->0x400050d94f08910; key 0x94f08a20->0x94f08910; gc 30->32, batches 98; moved=true; sizeUnchanged=true |
| JDK27-compact-ZGC | mc-like-40 | forward | swapped | 240 | 000000000000 | 00000000 | 231685785 | 0 | raw 0x200002037b04930 |
| JDK27-compact-ZGC | mc-like-40 | forward | id_written | 240 | 000003000000 | 03000000 | 231685785 | 3 | raw 0x200002037b04930 |
| JDK27-compact-ZGC | mc-like-40 | forward | moved_after_id | 240 | 000003000000 | 03000000 | 231685785 | 3 | raw 0x200002037b04930->0x200002037b04a20; key 0x37b04930->0x37b04a20; gc 34->37, batches 84; moved=true |
| JDK27-compact-ZGC | mc-like-40 | reverse | created | 240 | 000000000000 | 00000000 | unset | 0 | raw 0x40004e3e6808a20 |
| JDK27-compact-ZGC | mc-like-40 | reverse | swapped | 240 | 000000000000 | 00000000 | unset | 0 | raw 0x40004e3e6808a20 |
| JDK27-compact-ZGC | mc-like-40 | reverse | id_written | 240 | 000004000000 | 04000000 | unset | 4 | raw 0x40004e3e6808a20 |
| JDK27-compact-ZGC | mc-like-40 | reverse | hash_taken_after_id | 240 | 000004000000 | 04000000 | 114935352 | 4 | raw 0x40004e3e6808a20; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK27-compact-ZGC | mc-like-40 | reverse | moved_after_hash | 240 | 000004000000 | 04000000 | 114935352 | 4 | raw 0x40004e3e6808a20->0x40004e3e6808910; key 0xe6808a20->0xe6808910; gc 38->42, batches 84; moved=true |
| JDK27-compact-ZGC | mc-like-56 | forward | created | 344 | 00000000000000 | 00000000 | unset | 0 | raw 0x400002550488620 |
| JDK27-compact-ZGC | mc-like-56 | forward | hash_taken | 344 | 00000000000000 | 00000000 | 515132998 | 0 | raw 0x400002550488620 |
| JDK27-compact-ZGC | mc-like-56 | forward | moved_after_hash | 344 | 00000000000000 | 00000000 | 515132998 | 0 | raw 0x400002550488620->0x100000954122510; key 0x50488620->0x54122510; gc 45->52, batches 111; moved=true; sizeUnchanged=true |
| JDK27-compact-ZGC | mc-like-56 | forward | swapped | 344 | 00000000000000 | 00000000 | 515132998 | 0 | raw 0x80000808aa1530 |
| JDK27-compact-ZGC | mc-like-56 | forward | id_written | 344 | 00000003000000 | 03000000 | 515132998 | 3 | raw 0x80000808aa1530 |
| JDK27-compact-ZGC | mc-like-56 | forward | moved_after_id | 344 | 00000003000000 | 03000000 | 515132998 | 3 | raw 0x80000808aa1530->0x80000808aa1620; key 0x8aa1530->0x8aa1620; gc 52->56, batches 132; moved=true |
| JDK27-compact-ZGC | mc-like-56 | reverse | created | 344 | 00000000000000 | 00000000 | unset | 0 | raw 0x1000270fd842620 |
| JDK27-compact-ZGC | mc-like-56 | reverse | swapped | 344 | 00000000000000 | 00000000 | unset | 0 | raw 0x1000270fd842620 |
| JDK27-compact-ZGC | mc-like-56 | reverse | id_written | 344 | 00000002000000 | 02000000 | unset | 2 | raw 0x1000270fd842620 |
| JDK27-compact-ZGC | mc-like-56 | reverse | hash_taken_after_id | 344 | 00000002000000 | 02000000 | 1694819250 | 2 | raw 0x1000270fd842620; sizeUnchanged=true; slackChangedByHash=false; idChangedByHash=false |
| JDK27-compact-ZGC | mc-like-56 | reverse | moved_after_hash | 344 | 00000002000000 | 02000000 | 1694819250 | 2 | raw 0x1000270fd842620->0x1000270fd842910; key 0xfd842620->0xfd842910; gc 56->59, batches 145; moved=true |
