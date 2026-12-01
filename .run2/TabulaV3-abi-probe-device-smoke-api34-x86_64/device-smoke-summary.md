## 设备证据（由当次 device.txt 生成）

| 项 | 值 |
|---|---|
| 系统 | API 34 / Android 14 |
| 机型 | `sdk_gphone64_x86_64` |
| 模拟器 | 1 |
| **主 ABI（ro.product.cpu.abi）** | **`x86_64`** |
| 支持 ABI 列表（abilist） | `x86_64,arm64-v8a` |

| 包 | 字节 | APK 内 ABI | 本机可装 | 安装 | 启动 | 进程 |
|---|---:|---|---|---|---|---|
| `arm64-v8a` | 38184827 | `arm64-v8a` | yes | Success | ok | 2831 |
| `universal` | 59634118 | `arm64-v8a armeabi-v7a x86 x86_64` | yes | Success | ok | 2713 |

### 单次启动耗时（原始记录，不作性能结论）

| 包 | LaunchState | TotalTime (ms) | WaitTime (ms) |
|---|---|---:|---:|
| `arm64-v8a` | COLD | 3510 | 3527 |
| `universal` | COLD | 2361 | 2363 |

两包各自只跑了一次冷启动，且都先卸载再安装；单次样本不能用来比较性能。
要谈启动差异需要同机 A/B/A 交替重复。

### 本次实际结论

- `arm64-v8a`：安装 `Success`，启动 `Status: ok`，进程 2831。
- `universal`：安装 `Success`，启动 `Status: ok`，进程 2713。

### 待验（本 runner 无法覆盖）

- **原生 ARM 运行**：本机主 ABI 是 `x86_64`，支持列表虽含 arm64-v8a（转译路径），但进程不是原生 arm64 执行。
- **离线 OCR**：本步骤只做安装与启动，未构建 test APK，`chi_sim.traineddata` 解压与 Tesseract init 未在设备上实测。
- **保留数据的覆盖升级**：脚本每次安装前都先 `adb uninstall`，所以本次不构成覆盖升级验证。

