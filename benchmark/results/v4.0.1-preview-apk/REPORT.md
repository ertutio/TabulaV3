# TabulaV3 V4.0.1-preview — APK 字节账（一页可复算）

发布 APK 共 59,614,169 字节。离线中文模型与四种 ABI 的 Tesseract、Leptonica 合计 28,656,444 字节，占 48.07%。其中模型仅占 1,730,140 字节。值得试产一个 arm64 包，核对实际下载大小及升级路径。

## 1. 发布产物与校验

| 项 | 值 |
|---|---|
| 发布页 | https://github.com/ertutio/TabulaV3/releases/tag/V4.0.1-preview |
| 资产直链 | https://github.com/ertutio/TabulaV3/releases/download/V4.0.1-preview/TabulaV3-4.0.1-preview-code8-signed.apk |
| 校验清单 | https://github.com/ertutio/TabulaV3/releases/download/V4.0.1-preview/SHA256SUMS-preview.txt |
| 发布标签 / 时间 | `V4.0.1-preview`（prerelease）· 2026-11-27T18:59:48Z |
| 包名 / 版本 | `com.tabula.v3` · versionCode 8 · versionName 4.0.1-preview · minSdk 31 / targetSdk 36 |
| **文件字节数** | **59,614,169** |
| **SHA-256** | `55e7c0b678123c25b598c500abc8d43bf19021e5ab72a7d19f2378e7f3c441b2` |
| 与官方清单比对 | ✅ 一致（`SHA256SUMS-preview.txt` 同值） |
| 签名 | apksigner 验证通过 · 默认按应用 minSdk 验证时 v3 通过；显式限定 API 24–27 时 v2 通过· 证书 `CN=Tabula fork release, OU=ertutio, O=Tabula Fork` · RSA-3072 · 证书 SHA-256 `d483b29a8f509b6f9d70d48f459da319a0395a59ba8cf451c155cef46f0e301b` |

ZIP 条目 180 个；压缩后合计 **59,420,512**，解压后 **60,252,978**。其中 73 条为 stored（未压缩，占条目字节 96.94%），107 条 deflate 仅省 832,466 字节。应用的安装门槛为 minSdk 31。

## 2. 顶层字节账（压缩后）

| 分类 | 条目数 | 字节 | 占文件 |
|---|---:|---:|---:|
| 原生库 `lib/**` | 20 | 28,850,356 | 48.40% |
| DEX（`classes.dex` + `classes2.dex`） | 2 | 20,578,952 | 34.52% |
| 资源（`res/**` + `resources.arsc` + `AndroidManifest.xml`） | 83 | 8,181,900 | 13.72% |
| **OCR 模型** `assets/ocr/` | 1 | **1,730,140** | 2.90% |
| 其他（`assets/dexopt` + Kotlin/okhttp 元数据） | 15 | 62,759 | 0.11% |
| 签名及其他元数据 `META-INF/**` | 59 | 16,405 | 0.03% |
| **条目合计** | **180** | **59,420,512** | 99.68% |
| **容器差额（未计入条目）** | — | **193,657** | 0.32% |
| **文件总计** | | **59,614,169** | 100% |

`59,420,512 + 193,657 = 59,614,169` ✅ 残差 0。

明细：
- DEX = `classes.dex` 17,750,212 + `classes2.dex` 2,828,740
- 资源 = `res/**` 7,758,065 + `resources.arsc` 421,372 + `AndroidManifest.xml` 2,463（共 83 条）= 8,181,900 ✅
- 其他 = `assets/dexopt/baseline.prof` 6,968 + `.profm` 750 + `assets/ocr/chi_sim.traineddata.sha256` 78 + Kotlin builtins 与 okhttp publicsuffix 等 12 条 54,963

### 2.1 容器差额 193,657 拆分

| 组成 | 字节 | 占差额 | 说明 |
|---|---:|---:|---|
| 本地文件头固定部分和文件名 ×180 | 10,371 | 5.4% | 30 B/条 + 文件名 |
| **本地文件头 extra** | **165,286** | **85.4%** | 按本地头长度字段逐条读取，包含用于对齐的字节 |
| 相邻条目之间的间隙 | 0 | 0% | 按压缩数据结束位置复核 |
| Signing Block 前置填充 | 631 | 0.3% | |
| **APK Signing Block（v2+v3）** | **4,096** | 2.1% | 3 个 pair：v2 `0x7109871a`(1,992) / v3 `0xf05368c0`(1,992) / verity padding `0x42726577`(44) |
| Central Directory | 13,251 | 6.8% | 180 条 |
| EOCD（无 archive comment） | 22 | 0.01% | |
| **合计** | **193,657** | 100% | 残差 0 |

## 3. OCR 明确归属：路径与小计

口径：只有 **Tesseract 模型 + `libtesseract.so` + `libleptonica.so`** 算明确归属；`libjpeg/libpngx` 单列为共享库（见第 4 节）。

### 3.1 模型

| 路径 | 压缩后 | 解压后 | 占文件 |
|---|---:|---:|---:|
| `assets/ocr/chi_sim.traineddata` | **1,730,140** | 2,469,156 | 2.90% |
| **模型小计** | **1,730,140** | 2,469,156 | 2.90% |

自带校验文件 `assets/ocr/chi_sim.traineddata.sha256`（78 B）声明 `a5fcb6f0db1e1d6d8522f39db4e848f05984669172e584e8d76b6b3141e1f730`，实测一致 ✅。

### 3.2 OCR 原生库

| 路径 | 压缩后 |
|---|---:|
| `lib/arm64-v8a/libtesseract.so` | 4,152,872 |
| `lib/armeabi-v7a/libtesseract.so` | 3,002,448 |
| `lib/x86/libtesseract.so` | 4,323,340 |
| `lib/x86_64/libtesseract.so` | 4,334,632 |
| **`libtesseract.so` 小计（4 ABI）** | **15,813,292** |
| `lib/arm64-v8a/libleptonica.so` | 2,878,240 |
| `lib/armeabi-v7a/libleptonica.so` | 2,160,740 |
| `lib/x86/libleptonica.so` | 2,969,648 |
| `lib/x86_64/libleptonica.so` | 3,104,384 |
| **`libleptonica.so` 小计（4 ABI）** | **11,113,012** |
| **OCR 原生库小计** | **26,926,304** |

### 3.3 OCR 合计

| 项 | 字节 | 占文件 |
|---|---:|---:|
| 模型 `assets/ocr/chi_sim.traineddata` | 1,730,140 | 2.90% |
| `libtesseract.so` ×4 ABI | 15,813,292 | 26.53% |
| `libleptonica.so` ×4 ABI | 11,113,012 | 18.64% |
| **OCR 明确归属小计** | **28,656,444** | **48.07%** |

### 3.4 按 ABI 的 OCR 小计

| ABI | libtesseract | libleptonica | OCR 小计 | 该 ABI 原生库总计 | OCR 占比 |
|---|---:|---:|---:|---:|---:|
| arm64-v8a | 4,152,872 | 2,878,240 | 7,031,112 | 7,524,952 | 93.4% |
| armeabi-v7a | 3,002,448 | 2,160,740 | 5,163,188 | 5,529,740 | 93.4% |
| x86 | 4,323,340 | 2,969,648 | 7,292,988 | 7,820,568 | 93.3% |
| x86_64 | 4,334,632 | 3,104,384 | 7,439,016 | 7,975,096 | 93.3% |
| **合计** | **15,813,292** | **11,113,012** | **26,926,304** | **28,850,356** | 93.3% |

> 每个 ABI 的原生库有 **93% 是 OCR**。拆 ABI 本质就是"给每个架构发一份它自己的 Tesseract"。

---

## 4. 共享库单列（不计入 OCR 明确归属）

| 库 | arm64-v8a | armeabi-v7a | x86 | x86_64 | 合计 | 归属判断 |
|---|---:|---:|---:|---:|---:|---|
| `libjpeg.so` | 251,888 | 187,096 | 271,936 | 281,728 | 992,648 | 图像编解码库，单列统计；其他调用方待核实 |
| `libpngx.so` | 231,856 | 172,204 | 246,360 | 243,592 | 894,012 | 图像编解码库，同上 |
| `libandroidx.graphics.path.so` | 10,096 | 7,252 | 9,284 | 10,760 | 37,392 | **明确非 OCR**：AndroidX 图形路径 |
| **小计** | **493,840** | **366,552** | **527,580** | **536,080** | **1,924,052** | 占文件 3.23% |

交叉校验：`26,926,304（OCR 库）+ 1,924,052（共享/非 OCR 库）= 28,850,356` = 原生库桶总计 ✅

> 若把 jpeg/pngx 也计入 OCR 依赖，OCR 口径变成 `28,656,444 + 1,886,660 = 30,543,104`（51.23%）。本报告采用**保守口径**，避免把通用图像解码算进 OCR 账。

---

## 5. 按 ABI 的账与拆包收益

估算使用通用包字节数减去将移除的 ABI 原生库压缩数据。保留现有容器开销作为近似值。实际构建会重新生成文件头、对齐和签名布局。

| 保留 ABI | 估算字节 | 估算 MiB | 节省 MiB |
|---|---:|---:|---:|
| arm64-v8a | 38,288,765 | 36.5 | 20.3 |
| armeabi-v7a | 36,293,553 | 34.6 | 22.2 |
| x86 | 38,584,381 | 36.8 | 20.1 |
| x86_64 | 38,738,909 | 36.9 | 19.9 |
| arm64-v8a + armeabi-v7a | 43,818,505 | 41.8 | 15.1 |

优先验证通用包和 arm64 包组合。试产后登记两个签名产物的大小、证书与 versionCode，验证 arm64 设备安装、本地 OCR 和从上一版通用包覆盖升级，再决定分发方式。模型继续随包提供。

## 6. 复算方法

在本目录执行。Python 3 脚本读取 APK 的 ZIP 条目、实际本地文件头及签名块，并在字节残差非零时退出失败。签名方案由 Android SDK Build Tools 的 apksigner 独立验证。

```bash
gh release download V4.0.1-preview -R ertutio/TabulaV3 -p '*.apk' -p SHA256SUMS-preview.txt
sha256sum -c SHA256SUMS-preview.txt
apk=TabulaV3-4.0.1-preview-code8-signed.apk
python3 analyze_apk.py "$apk" reproduced.json
cmp apk-accounting.json reproduced.json
apksigner verify --verbose --print-certs "$apk"
apksigner verify --min-sdk-version 24 --max-sdk-version 27 --verbose "$apk"
```
