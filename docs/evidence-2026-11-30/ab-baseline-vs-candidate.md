# 整机 A/B 表（performance-baseline v1）

从 Actions 产物 `TabulaPerf-v1-reference`（`baseline.json` + `metrics.csv` + `README.md`）**逐字段抄出**，
不手算、不改写。本文件只做整理，判定留给 GPT。

- run：[46259633323](https://github.com/ertutio/TabulaV3/actions/runs/46259633323)（attempt 4，`success`）
- 工作流：`.github/workflows/performance-baseline.yml`（Tabula emulator performance baseline v1）
- 协议：`benchmark/protocol-v1.json`，`schemaVersion 1`
- `baseline.json` 的 `valid`：**true**

---

## 1. 两侧源码与产物

| 侧 | sourceCommit | harnessCommit | appSHA256 | appBytes |
|---|---|---|---|---:|
| baseline | `9904af78905a10e857cf286e3d3cca9aadccc081` | `90d059fc7509a838ba0abd2e0f3ba27e8ca69b43` | `d492b408eea661e47f45ea70f246862b9e0ee1a47aa1ed1448d6ef76667f86f4` | — |
| candidate | `267849ada136354fccf752ebee9a34042a0afa14` | `90d059fc7509a838ba0abd2e0f3ba27e8ca69b43` | `cc104f5d104f98e019dbbe2b6e311a918060460b154e7f53ab4b7156703d0891` | 59617770 |

两侧共用同一 harness（`90d059f`），同一协议（`protocolSHA256 ae16da1e…02ef8`）。
**候选是当时测量的那个 `267849a`** —— 它之后 master 又前进了（#110/#113/#114 等），
所以本表不能当作「当前 master 相对 4.0.1 preview」的结论。

### 1.1 环境（两侧同一台云模拟器规格）

| 项 | 值 |
|---|---|
| runner | ubuntu-24.04 |
| SDK / ABI | 36 / x86_64 |
| 指纹 | `google/sdk_gphone64_x86_64/emu64xa:16/BE2A.250530.026.F3/13894323:userdebug/dev-keys` |
| 屏幕 / 密度 | 1080×2400 / 420 |
| 动画 | window/transition/animator 均为 1.0 |
| 宿主 CPU | 4 核 AuthenticAMD |

`baseline.json` 自带的限制声明（原文，`limits` 字段）：

```
emulator-only, not phone GPU/ColorOS performance
memory is post-action PSS, not a continuous peak
host variation is visible in per-round medians
no fixed small-percentage pass/fail threshold
```

---

## 2. 主表（p50 / p95 / 两轮中位数 / 配对差异）

`roundAmedian` / `roundBmedian` 是**同一侧两个会话**（A、B 顺序相反）的中位数；
`pairedChangePercent` 是 `baseline.json.comparison` 里的原值，负值表示候选测得**更低**。

### 2.1 冷启动 TTID（`a_coldStartup.timeToInitialDisplayMs`）

| 侧 | n | p50 | p95 | roundA | roundB | 轮间散布 |
|---|---:|---:|---:|---:|---:|---:|
| baseline `9904af7` | 20 | 1385.18 | 1700.60 | 1382.78 | 1395.68 | 0.93% |
| candidate `267849a` | 20 | 1445.89 | 1904.65 | 1417.75 | 1514.20 | 6.58% |

配对差异：**a = +2.53% / b = +8.49%**（两轮都偏慢，同向）

### 2.2 切牌 CPU 帧耗时 P95（`c_shuffleCards.frameDurationCpuMs.iterationP95`）

| 侧 | n | p50 | p95 | roundA | roundB | 轮间散布 |
|---|---:|---:|---:|---:|---:|---:|
| baseline | 10 | 130.01 | 132.94 | 132.04 | 128.78 | 2.50% |
| candidate | 10 | 130.10 | 132.96 | 130.90 | 129.46 | 1.10% |

配对差异：**a = −0.86% / b = +0.53%**（方向相反）

### 2.3 摸牌 CPU 帧耗时 P95（`d_drawCards.frameDurationCpuMs.iterationP95`）

| 侧 | n | p50 | p95 | roundA | roundB | 轮间散布 |
|---|---:|---:|---:|---:|---:|---:|
| baseline | 10 | 128.93 | 133.86 | 131.39 | 127.87 | 2.72% |
| candidate | 10 | 129.31 | 133.56 | 129.91 | 125.68 | 3.31% |

配对差异：a = −1.13% / b = −1.71%（两轮同向，候选略快）

### 2.4 大图 CPU 帧耗时 P95（`e_viewer.frameDurationCpuMs.iterationP95`）

| 侧 | n | p50 | p95 | roundA | roundB | 轮间散布 |
|---|---:|---:|---:|---:|---:|---:|
| baseline | 10 | 205.61 | 223.79 | 213.28 | 198.64 | 7.11% |
| candidate | 10 | 210.99 | 225.37 | 222.71 | 199.83 | 10.83% |

配对差异：a = +4.42% / b = +0.60%（同向偏慢，但轮间散布 7–11% 大于差异本身）

### 2.5 热启动 TTID（`b_warmStartup.timeToInitialDisplayMs`）

| 侧 | n | p50 | p95 | roundA | roundB | 轮间散布 |
|---|---:|---:|---:|---:|---:|---:|
| baseline | 20 | 564.68 | 1162.32 | 1103.85 | 463.12 | **81.78%** |
| candidate | 20 | 600.48 | 1216.21 | 592.56 | 632.49 | 6.52% |

配对差异：a = −46.32% / b = +36.57%

**这一行不能用于任何结论**：基线自身两轮中位数相差 2.4 倍（1103.85 vs 463.12），
是会话内噪声，不是版本差异。

### 2.6 内存（Total PSS，MB，动作后快照）

| 指标 | baseline p50 | candidate p50 | 配对 a / b |
|---|---:|---:|---|
| startup | 67.77 | 67.27 | −0.99% / −1.21% |
| after12Swipes | 87.59 | 88.57 | +1.50% / +1.37% |
| viewer | 90.73 | 90.12 | −1.07% / −0.06% |
| afterViewerClose | 90.58 | 89.92 | −1.14% / +0.02% |

四项全部落在 ±1.5% 内，方向不统一。

---

## 3. 云端波动说明（原样保留）

`README.md` 的原始表述：

> 两轮独立云模拟器数据。帧耗时为每轮分位数的汇总；内存是动作后快照。
> 数值越小通常越好，但不代表实际手机表现。两轮差异用于提示云端噪声，不是改善结论。

`baseline.json` 的 `comparison.meaning` 对每项都写着同一句：

> negative means lower measured value; consistent repeated changes are needed

也就是说：**单轮差异不构成结论，需要重复一致**。本表里：

- 冷启动 +2.5% / +8.5% 同向，但幅度差 3.4 倍，且 8.5% 已超过基线自身的轮间散布 0.93%
- 切牌 −0.9% / +0.5% 方向相反 → 不构成一致变化
- 摸牌 −1.1% / −1.7% 同向且都很小 → 可视为无变化
- 大图 +4.4% / +0.6% 同向，但轮间散布 7.1%（基线）/ 10.8%（候选）覆盖了差异

---

## 4. 与 #112 正文的对照

#112 正文的 A/B 表：

| 指标 | 中位数 | A/B 两轮差异 |
|---|---|---|
| 进程冷启动 TTID | 1385.18 ms | 0.9% |
| 热启动 TTID | 564.68 ms | 81.8% |
| 切牌 CPU 帧耗时 P95 | 130.01 ms | 2.5% |
| 摸牌 CPU 帧耗时 P95 | 128.93 ms | 2.7% |
| 大图 CPU 帧耗时 P95 | 205.61 ms | 7.1% |
| 内存 startup PSS | 67.77 MB | 0.7% |

这六个数都是**基线侧**的 p50 与轮间散布，不是 A/B 差异。正文标题写「A/B 两轮差异」，
列里放的却是基线单侧的 `roundSpreadPercent`——读起来会误以为 0.9% 是候选相对基线的变化。
真正的 A/B 差异是 §2 里的 `pairedChangePercent`。

正文另有一句是对的：

> 配对差异（`pairedChangePercent`）：冷启动 +2.5%/+8.5%、切牌 P95 −0.9%/+0.5%——
> 两轮方向不一致，均落在 #111 A/A 波动带内，无一致性回归证据

与你给的「冷启动两轮均偏慢 +2.5% / +8.5%，切牌两轮方向不同 −0.9% / +0.5%」完全一致。

---

## 5. 建议 GPT 改的三处

1. **表头**：把「A/B 两轮差异」改成「基线侧轮间散布（`roundSpreadPercent`）」，
   否则与下面那句 `pairedChangePercent` 互相矛盾。
2. **补两列**：给 baseline / candidate 各自的 p50，读者才能自己看方向；
   只放基线 p50 无法判断候选是快还是慢。
3. **热启动那行**：标注「基线两轮相差 2.4 倍，会话内噪声，不作结论」，
   避免被当成 81.8% 的回归。

---

## 6. 原始文件

- `baseline.json`（129,337 B）：完整样本、环境、comparison
- `metrics.csv`（8,704 B）：每指标每侧一行，含 roundA/roundB 与散布
- `README.md`（1,644 B）：工作流生成的表与限制说明

三者都在本目录的 `raw-ab/` 下，逐字复制自 Actions 产物，未做任何改写。
