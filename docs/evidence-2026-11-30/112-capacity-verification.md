# #112 容量结果核实（原始产物 → 可引用数字）

核实对象：#112「OCR 大批量云端性能基线」里的 **410 张超容量重开** 一段。
本文件只做**从原始产物提取 + 交叉核对**，不改任何生产代码，也不改 #112 正文。

- 产物来源：commit `2ed4291`（分支 `perf/ocr-large-batch-baseline`）
- CI run：[46291371121](https://github.com/ertutio/TabulaV3/actions/runs/46291371121)，build + device 双绿
- 产物名：`IntentBatch-device-results`（`ocr-large-benchmark.txt`、`stdout-large.txt`、`summary-large.txt`）
- 测试源码：`app/src/androidTest/java/com/tabula/v3/IntentLargeBatchOcrBenchmarkTest.kt` @ `2ed4291`
  → `measuresReopenBeyondCacheCapacity`

---

## 1. 结论先行

| 项 | 值 | 判定 |
|---|---|---|
| 冷轮后缓存条目 | **400** | 与 `IntentVerdictCache.MAX_ENTRIES` 一致，封顶生效 |
| 冷轮保留：原始夹具 | **86** | 96 张原始夹具里 86 张留存 |
| 冷轮保留：复制体 | **314** | 314 张复制体全部留存 |
| 留存合计 | 86 + 314 = **400** | 与缓存条目数相等 |
| 淘汰总数 | **10** | 410 − 400 |
| 淘汰构成 | 原始 10 / 复制体 0 | 与 #112 正文「淘汰 10 条」方向一致，但**构成与正文描述相反**，见 §4 |
| 暖轮命中 | **400** | 等于留存数 |
| 暖轮重识别 | **10** | 等于淘汰数 |
| 暖轮 命中 + 重识别 | 400 + 10 = **410** | 覆盖全部候选 |

你先前核对的「冷轮保留 86 张原始夹具 + 314 张复制体 = 400 条」**与产物完全一致**。

---

## 2. 原始记录（逐行引用，未改写）

`ocr-large-benchmark.txt` 中 `phase=capacity-inventory` 一行（冷轮结束、暖轮开始之间）：

```json
{"phase":"capacity-inventory","cacheEntriesAfterCold":400,"originalRetained":86,"copyRetained":314,
 "evictedTotal":10,"evictedOriginals":10,"evictedCopies":0,
 "evictedNames":["code-invite-01.png","code-invite-02.png","code-pickup-01.png","code-pickup-02.png",
 "code-sms-01.png","code-sms-02.png","coupon-expired-01.png","coupon-expired-02.png",
 "coupon-expired-03.png","coupon-expired-04.png"]}
```

`phase=capacity` 一行（暖轮结束）：

```json
{"phase":"capacity","candidateCount":410,"cacheCapacity":400,
 "coldReadyMs":202261.44448,"coldDecodeMs":8251.479224,"coldNativeMs":187646.045408,
 "coldCacheWriteMs":5.487538,"coldOcrAttempts":410,"coldCacheEntries":400,
 "warmReadyMs":4862.933617,"warmDecodeMs":101.931274,"warmNativeMs":4583.5889,
 "warmOcrAttempts":10,"warmCacheHits":400,
 "originalsRetainedInCache":86,"evictedCount":10,"evictedOriginals":10,"evictedCopies":0}
```

`summary-large.txt`：

```
INSTRUMENTATION_STATUS: class=com.tabula.v3.IntentLargeBatchOcrBenchmarkTest
INSTRUMENTATION_STATUS: numtests=2
INSTRUMENTATION_STATUS: test=measuresReopenBeyondCacheCapacity
OK (2 tests)
```

---

## 3. 三段分开（留存 / 淘汰 / 暖轮重识别）

产物把三件事混在同一对字段里，读表时容易串。分开列：

### 3.1 留存（暖轮能命中的）

| 群 | 数量 | 说明 |
|---|---:|---|
| 原始夹具（`perf_large_manifest.json` 的 96 个文件名） | 86 | 96 减去被淘汰的 10 |
| 复制体（`capacity-NNNN-<原名>`） | 314 | 314 张全部留存 |
| **合计** | **400** | = `cacheEntriesAfterCold` = `cacheCapacity` |

### 3.2 淘汰（冷轮写过、但被挤出缓存的）

| 群 | 数量 |
|---|---:|
| 原始夹具 | 10 |
| 复制体 | 0 |
| **合计** | **10** |

淘汰名单（10 条，全部是原始夹具，按名单顺序）：

```
code-invite-01.png     code-invite-02.png
code-pickup-01.png     code-pickup-02.png
code-sms-01.png        code-sms-02.png
coupon-expired-01.png  coupon-expired-02.png
coupon-expired-03.png  coupon-expired-04.png
```

### 3.3 暖轮重识别（= 被淘汰后必须重算的）

| 项 | 值 | 断言 |
|---|---:|---|
| `warmOcrAttempts` | 10 | 测试断言 `assertEquals("暖轮重新识别数必须等于淘汰数", evictedIdentities.size, warm.ocrAttemptCount)` |
| `warmCacheHits` | 400 | 测试断言 `assertEquals("暖轮命中数必须等于留存数", inCacheAfterCold.size, warm.usedCacheCount)` |
| 覆盖 | 410 | `assertEquals(410, warm.ocrAttemptCount + warm.usedCacheCount)` |

---

## 4. 与 #112 正文的一处口径冲突（必须由 GPT 决定怎么改）

#112 正文写的是：

> 淘汰名单 | 按写入顺序淘汰最早的 10 条复制体；**96 张原夹具全部幸存**

原始产物给的是相反的构成：

- `evictedOriginals: 10`、`evictedCopies: 0` → **被淘汰的是 10 张原始夹具，不是复制体**
- `originalRetained: 86` → 96 张原始夹具里**只幸存 86 张**
- `originalsRetainedInCache: 86` 在两行里互相印证

这个方向其实与测试实现一致，可复核：

- 插入顺序：先 `manifest.mapIndexed { stageFixture(...) }` 插 96 张原始夹具，再 `repeat(314)` 插复制体。
- 淘汰策略：`IntentVerdictCache` 按写入顺序淘汰最早的条目。
- 因此最早写入的 10 条（正是 manifest 前 10 个文件）被挤出，复制体因为写得晚全部留存。

**结论：正文那句「淘汰最早的 10 条复制体；96 张原夹具全部幸存」是错的，正确表述是「淘汰最早的 10 条原始夹具（manifest 前 10 个文件），复制体 314 张全部留存」。**

另有一处旁证：上一轮 run [46164484746](https://github.com/ertutio/TabulaV3/actions/runs/46164484746)（commit `90d059f`）的同一测试输出的是旧字段 `"retainedOriginals":400`——那是**字段含义不同**（旧版把「留存身份键总数」误标成 originals），不能与 `2ed4291` 的 `originalRetained:86` 对比。`2ed4291` 里 `0c58557` 那次提交正是「audit 410 eviction by media identity」，把字段拆成了 `originalRetained` / `copyRetained` / `evictedOriginals` / `evictedCopies`。

---

## 5. 冷轮 / 暖轮耗时（`2ed4291`，单次，不取中位数）

`measuresReopenBeyondCacheCapacity` 只跑一轮，没有中位数概念。原始值：

| 阶段 | 冷轮 (ms) | 暖轮 (ms) |
|---|---:|---:|
| 分析完成（`coldReadyMs` / `warmReadyMs`） | 202261.44 | 4862.93 |
| 解码 | 8251.48 | 101.93 |
| 原生 OCR | 187646.05 | 4583.59 |
| 缓存写入 | 5.49 | — |
| OCR 次数 | 410 | 10 |
| 缓存命中 | 0 | 400 |

暖轮/冷轮 = 2.4%。其中暖轮仍花 4583.59 ms 原生 OCR，正好对应那 10 张被淘汰后的重识别。

> 与 #112 正文的 224141.9 / 210202.5 / 5397.3 是**不同 run**（那是 `90d059f` 的 run 46164484746）。
> 两者不可混用；本次以 `2ed4291` 为准，因为它是当前分支 HEAD 的产物。

---

## 6. 页面耗时：按你的要求**暂不入表**

`ocr-large-ui-benchmark` 行（`stdout-large-ui.txt`）：

```json
{"phase":"measure","cacheState":"cold","candidateCount":96,"width":720,"height":1280,
 "textAssist":false,"firstReadyMs":47943,"analyzerMs":49816,"pageOverheadMs":-1873,
 "ocrAttempts":96,"cacheHits":0,"ocrStatus":"本地识别 96 张，用时 49816 ms"}
{"phase":"measure","cacheState":"warm","candidateCount":96,"width":720,"height":1280,
 "textAssist":false,"firstReadyMs":3,"analyzerMs":101,"pageOverheadMs":-98,
 "ocrAttempts":0,"cacheHits":96,"ocrStatus":"本地识别 0 张，复用缓存 96 张，用时 101 ms"}
```

**`pageOverheadMs` 为负**（冷 −1873、暖 −98）。这个字段是 `firstReadyMs − analyzerMs`，
负值说明「从点击到首屏可用」比「analyzer 自身耗时」还短——计时起点不在同一个点上
（页面入口计时从点击算，analyzer 计时从 `analyze()` 调用算，两者之间还有跳转与首帧）。
所以这一列**现在不能当作「页面开销」写进表**，等 GPT 修正计时口径后再入表。
本文件只把原始行留在这里。

---

## 7. 复跑命令

```
gh workflow run verify-intent-batch.yml --ref perf/ocr-large-batch-baseline
# 产物：IntentBatch-device-results → ocr-large-benchmark.txt 里 grep 'phase":"capacity'
```

`2ed4291` 之前的 `0c58557` 起，容量测试已按媒体身份（`卷|ID`）而不是显示名核对留存与淘汰，
所以复制体与原始夹具不会因为同名而互相混淆。

---

## 8. 给 GPT 的三条待办

1. **改 #112 正文那句淘汰构成**：从「淘汰最早的 10 条复制体；96 张原夹具全部幸存」
   改成「淘汰最早的 10 条原始夹具（manifest 前 10 个文件），复制体 314 张全部留存」。
2. **决定耗时用哪一轮**：`2ed4291`（202261.44 / 4862.93）与 `90d059f`（224141.9 / 5397.3）
   是不同 run，正文目前引的是后者。建议统一到 `2ed4291`，并在正文标注 run 链接。
3. **页面耗时等计时修正**：`pageOverheadMs` 为负，先不入表。

---

## 9. 两轮产物字段对照（读表时最容易串的地方）

| 字段 | `90d059f`（run 46164484746） | `2ed4291`（run 46291371121） |
|---|---|---|
| 原始夹具留存 | `retainedOriginals: 400` ← **字段含义错**，实为「留存身份键总数」 | `originalRetained: 86` |
| 复制体留存 | 无 | `copyRetained: 314` |
| 淘汰构成 | 无（只有 `evictedCount: 10`） | `evictedOriginals: 10` / `evictedCopies: 0` |
| 淘汰名单 | 无 | `evictedNames: [...]` 10 条 |

`0c58557`（"audit 410 eviction by media identity"）把上一轮那个错标字段拆成了
`originalRetained` / `copyRetained` / `evictedOriginals` / `evictedCopies`。
所以**只有 `2ed4291` 的产物能回答「淘汰的是原始还是复制体」**；
拿 `90d059f` 的 `retainedOriginals:400` 去说「400 张原始夹具全部留存」是误读——
那 400 是缓存条目总数，而当时只有 96 张原始夹具。

### 9.1 原始产物清单（本目录 `raw-112/`）

| 文件 | 来源 | 用途 |
|---|---|---|
| `ocr-large-benchmark.txt` | `2ed4291` run 46291371121 | 主证据（含 capacity-inventory 与 capacity 两行） |
| `ocr-large-benchmark-90d059f.txt` | `90d059f` run 46164484746 | 上一轮对照，字段口径不同 |
| `stdout-large.txt` / `summary-large.txt` | `2ed4291` | 完整 stdout 与 `OK (2 tests)` |
| `stdout-large-ui.txt` / `summary-large-ui.txt` | `2ed4291` | 页面耗时（负值，暂不入表） |
| `display.txt` | `2ed4291` | 模拟器规格 |
