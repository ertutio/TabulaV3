# #112 / A/B / 质量清单 / #114 台账 — 交付索引

本目录是**独立工作区** `D:\VIBEcoding\.p112`（分支 `perf/ocr-112-evidence`，从 `origin/master` 切出），
只放证据与清单，不含生产代码改动。全部数字来自 Actions 产物，未经手算改写。

---

## 交付物

| # | 文件 | 对应任务 | 状态 |
|---|---|---|---|
| 1 | [`112-capacity-verification.md`](112-capacity-verification.md) | 核实 #112 容量结果 | ✅ 完成，含一处正文纠错 |
| 2 | [`ab-baseline-vs-candidate.md`](ab-baseline-vs-candidate.md) | 整机 A/B 表 | ✅ 完成 |
| 3 | [`ocr-quality-pairs.md`](ocr-quality-pairs.md) | 质量对照清单 | ✅ 清单就绪，等候选 SHA 后跑 |
| 4 | [`114-acceptance-ledger.md`](114-acceptance-ledger.md) | #114 验收台账 | ✅ 完成 |

原始产物（逐字复制，未改写）：

- `raw-112/` — `2ed4291` run 46291371121 的 `ocr-large-benchmark.txt`、`stdout-large.txt`、`summary-large.txt`、`stdout-large-ui.txt`、`summary-large-ui.txt`、`display.txt`
- `raw-ab/` — run 46259633323 的 `baseline.json`、`metrics.csv`、`README.md`
- `raw-114/` — `p31` / `p35` / `v33` / `v35` 四份 `verdict.txt` + API35 的 `error-summary.json`

---

## 三条要 GPT 定的事

### 1. #112 正文有一句要改（事实错误，不是措辞）

正文写：

> 淘汰名单 | 按写入顺序淘汰最早的 10 条复制体；**96 张原夹具全部幸存**

产物给的是相反构成：

```json
"originalRetained":86,"copyRetained":314,"evictedTotal":10,"evictedOriginals":10,"evictedCopies":0
```

**淘汰的是 10 张原始夹具（manifest 前 10 个文件），314 张复制体全部留存。**
与测试实现一致：先插 96 张原始夹具、再插 314 张复制体，按写入顺序淘汰最早的。

你先前核对的「86 + 314 = 400」是对的，正文那句是错的。

### 2. A/B 表头与内容不符

正文表头写「A/B 两轮差异」，列里放的却是**基线单侧**的 `roundSpreadPercent`
（0.9% / 81.8% / 2.5% / 2.7% / 7.1% / 0.7%）。真正的 A/B 差异在下一段
`pairedChangePercent` 里，与你给的数字一致：

- 冷启动 **+2.5% / +8.5%**（两轮均偏慢）
- 切牌 P95 **−0.9% / +0.5%**（方向不同）

建议表头改成「基线侧轮间散布」，并补 baseline / candidate 各自 p50 两列。

### 3. 页面耗时等计时修正

`ocr-large-ui-benchmark` 的 `pageOverheadMs` 是**负数**（冷 −1873 / 暖 −98），
说明 `firstReadyMs` 与 `analyzerMs` 的计时起点不在同一点。按你的要求**未入表**，
原始行留在 `112-capacity-verification.md` §6。

---

## 关键数字速查

### #112 容量（`2ed4291`）

| 项 | 值 |
|---|---:|
| 冷轮后缓存条目 | 400 |
| 原始夹具留存 / 复制体留存 | 86 / 314 |
| 淘汰 | 10（全部原始夹具） |
| 暖轮命中 / 重识别 | 400 / 10 |
| 冷轮 / 暖轮分析完成 | 202261.44 ms / 4862.93 ms |

### A/B（`9904af7` vs `267849a`）

| 指标 | baseline p50 | candidate p50 | 配对 a / b |
|---|---:|---:|---|
| 冷启动 TTID | 1385.18 | 1445.89 | +2.53% / +8.49% |
| 切牌 P95 | 130.01 | 130.10 | −0.86% / +0.53% |
| 摸牌 P95 | 128.93 | 129.31 | −1.13% / −1.71% |
| 大图 P95 | 205.61 | 210.99 | +4.42% / +0.60% |
| startup PSS | 67.77 | 67.27 | −0.99% / −1.21% |

候选是**当时测量的那个 `267849a`**，之后 master 又前进了；不能当作当前 master 的结论。

### 质量清单（12 对）

| 组 | 对数 | 覆盖 |
|---|---:|---|
| A 小字优惠券 | 2 | `coupon-expired-03/04` |
| B 明确截止日期 | 3 | `promo-flash-02`、`event-signup-02`、`share-cloud-01` |
| C 票务/订单/发票保护 | 3 | `protect-ticket-02`、`protect-order-01`、`protect-invoice-02` |
| D 模糊/旋转/混合 | 4 | `hard-blurry-01/02`、`hard-rotate-01`、`hard-mixed-01` |

已核对：高分辨率按 LANCZOS 缩回 720×1280 后与低分辨率逐像素 `meanAbsDiff ≤ 0.75/255`，
即同一内容。

### #114

- 已通过：本机 API 35 普通查看器 A→B、回收站六步、亮图对比度（关闭 16.26–18.06:1 / 分享 13.92–18.06:1）、单元 1,210 项、云端 API 31 探针 + API 33 查看器
- 未完成：**API 33 探针、API 35 查看器、API 35 探针** —— 三个 run 一致断在 `adb: device offline`
- 判定原则：`success=false` + `failures=[]` + `env_error=True` → 记「未完成」

---

## 复现命令

```bash
# #112 容量
gh run download 46291371121 -n IntentBatch-device-results
grep 'phase":"capacity' ocr-large-benchmark.txt

# A/B
gh run download 46259633323 -n TabulaPerf-v1-reference
python -c "import json;d=json.load(open('baseline.json'));print(d['comparison']['a_coldStartup.timeToInitialDisplayMs'])"

# #114
gh run view 46289667606 --json jobs --jq '.jobs[]|"\(.name) \(.conclusion)"'
```
