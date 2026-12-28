# 天下布魔 · 资源导入版 APK — 构建与校验说明

> [!IMPORTANT]
> **外置文件说明：原版基准安装包（`base.apk`）与约 10 GB 的离线资源包（`tkfm-resources.zip`）均不在本仓库及 Releases 中分发。**
> 自行复现构建或执行资源校验前，请自行准备好上述本地输入文件。

构建环境参考：JDK 17+ / Python 3.8+ / Android SDK build-tools 34.0.0 / platform android-34 / apktool 2.9.3

---

## 1. 产物与输入说明

| 文件 | 大小 | 来源 / 版本 | 说明 |
|---|---:|---|---|
| `tkfm-import-fullsave.apk` | 约 363 MB | `main` 主干构建 / Releases 下载 | **主交付物**。直嵌原版启动页「资源准备」卡片，含离线资源导入与按需使用的免 Root 存档工具 |
| `tkfm-import.apk` | 约 363 MB | `v1.5-import.2` tag / Releases 下载 | 纯净导入版（不含存档工具），与主交付物同签名 |
| `tkfm-probe.apk` | 约 363 MB | `--variant probe` 构建 | 可选最小验证包（空 Activity），用于在升级新版本游戏时验证加固策略 |
| `tkfm-resources.zip` | 约 9.99 GB | **不在本仓库及 Releases 内，需自行准备** | 外置离线资源包，store 模式，根目录 `offline-resources/` |

改造包使用自签密钥签名，**不能与原版共存**，安装前必须卸载原版。

---

## 2. 最小改动构建架构（直嵌原版启动页）

原版 APK 的离线启动页（`com.pinkcore.tkfm.offline.LicenseActivity` 与资源管理器 `V`）位于未加固的 `classes4.dex` 中，而 AppGuard 加固壳位于 `classes.dex`~`classes3.dex` 及 `assets/`、`lib/`。

为了彻底消除「先弹出独立导入页、再进原版页、还要再补齐一次资源」的割裂体验，同时将改动面压到极致，主交付物采用 **「`classes4.dex` 最小钩子 + `classes5.dex` 纯 Java 桥接」** 架构：

```text
原始 base.apk (364 条目)
  ├── 原封不动保留（字节级零改动）：
  │     AndroidManifest.xml、resources.arsc、res/、assets/、lib/、classes.dex ~ classes3.dex
  ├── 最小钩子更新：
  │     classes4.dex（仅改动 7 个 smali 文件中的极少挂钩行与按钮/提示文案，SmaliBuilder API 24 回编）
  ├── 新增桥接引擎：
  │     classes5.dex（store 模式，d8 --min-api 24 编译 OfflineResourceBridge.java）
  └── 重新 zipalign -p -f 4 对齐 + apksigner v1/v2 签名
```

### 2.1 `classes4.dex` 精确补丁清单（共 7 个 smali 文件）

| 文件 | 改动内容 |
|---|---|
| `LicenseActivity.smali` | 1. 按钮文案 `"下载／补齐资源"` → `"导入资源"`<br>2. `onCreate` 末尾调 `OfflineResourceBridge.onActivityCreated(this)` 挂载工具栏<br>3. `onResume` / `onDestroy` / `onActivityResult` 转发至桥接器<br>4. 新增重写 `onRequestPermissionsResult` 转发至桥接器 |
| `I.smali` | 将 `pswitch_0`（原「下载／补齐资源」点击事件）直接替换为 `OfflineResourceBridge.onImportButtonClicked(activity)`，不再保留官网补齐入口 |
| `S.smali` | 原版「取消处理」按钮点击入口优先判断 `OfflineResourceBridge.onCancelButtonClicked()` |
| `V.smali` | `V.f()` 开头联动 `OfflineResourceBridge.isImporting()`，自动获得原版返回键防误触和按钮防并发保护 |
| `b.1.smali` / `J.smali` / `u.1.smali` | 将界面残留的「请点下载／补齐资源」等提示语统一替换为「导入资源」引导文案 |

### 2.2 全量条目 SHA-256 校验结果

运行 `scripts/verify_apk.ps1`（或 `scripts/build.py` 内置断言）实测输出：

```text
原版条目: 364  产物条目: 365
新增条目:  classes5.dex、META-INF/<ALIAS>.SF、META-INF/<ALIAS>.RSA
删除条目:  原签名 META-INF/*.SF / *.RSA
内容变更:  classes4.dex、META-INF/MANIFEST.MF

resources.arsc 与原版一致     : True
AndroidManifest.xml 与原版一致: True
res/ 变更文件数               : 0
assets/ 变更文件数            : 0
lib/ 变更文件数               : 0
加固壳 dex(1~3) 变更数        : 0
```

同时通过 `dexdump -c` 校验新 `classes4.dex` 与 `classes5.dex`（DEX magic 均为 `dex\n037\0`，兼容 Android 7.0+）以及 `zipalign -c -p 4` 与 `apksigner verify`。

---

## 3. 彻底消除「导入后再补齐一次」的底层根因

分析 `classes4.dex` 中原版快速就绪检查 `V.m()` 后确认：

1. `V.m()` 首先核对 `offline-resources/.source-manifest.json` 哈希与 APK 内置 `assets/official-download/manifest.json` 一致（实测二者完全相同，SHA-256 均为 `84a4d38a...`）；
2. 校验清单声明的 2,626 个文件存在且体积一致；
3. 读取 `offline-resources/.prepared.json`，**逐一比对 `modified[path]` 与当前落盘文件的精确 `file.lastModified()` 毫秒时间戳**；
4. 校验 3 个核心元数据文件（`catalog_*.json`、`catalog_*.hash`、`config/85/tkfm-config-1101-62AB2FDF8A.json`）的 SHA-256 与 `.prepared.json` 中记录值一致。

**此前之所以导入完还必须“再补齐一次”**，正是因为 ZIP（DOS 时间戳）精度只有 2 秒，解压后的文件 `lastModified()` 与压缩包里附带的旧 `.prepared.json` 毫秒时间戳必然对不上，导致 `V.m()` 返回 `false`。

**根治方案（已内置于 `OfflineResourceBridge.verifyAndSyncPreparedJson()`）**：
导入完成后，自动核对 2,626 个文件存在性与大小、重算上述 3 个小文件的 SHA-256、采集每个落盘文件**此刻真实的 `file.lastModified()`** 原子写回 `.prepared.json`，随后立刻触发原版启动检查任务（`J` case 9）——`V.m()` 毫秒级返回 `true`，原版界面瞬间亮绿灯就绪。

---

## 4. `OfflineResourceBridge.java` 实现要点

源码位于 `src/import/com/tkfm/tools/OfflineResourceBridge.java`，零外部依赖（纯 Android SDK API 24+）：

- **原生视觉融合**：在「资源准备」卡片按钮行下方追加 1 行高度 32dp 的深蓝圆角工具栏（`选资源包` / `存储权限` / `删本地包` / `存档工具` / `导入日志`）与 1 行紧凑包状态提示（导入中自动隐藏），配色与原版 `g0.I` / `g0.M` 一致，不撑爆原版固定一屏 `E` 布局。
- **免 Root 离线存档工具**：内置零依赖 Protobuf 编解码与校验器，支持读取/写入应用私有目录 `offline-save-v1.pb`（上限 2 MB）、基于内置 `LoginRes.pb` 模板动态生成全满大满贯档或 1 级全收集档、SAF 导出/导入外部 `.pb` 以及每次覆写前的自动备份与一键恢复。
- **双模式高速解压**：本地可读 `File` 优先走 `ZipFile` 随机访问（毫秒级读目录获知精确总量、秒级跳过已完成文件零无效 IO）；无权限或任意目录走 SAF `ZipInputStream` 流式解压（免权限适配 Android 7 ~ 15+）。
- **原子写盘与安全防护**：先写 `.tmp` 校验写入字节数后再 `renameTo`，取消或异常自动清理 `.tmp`；严格 `getCanonicalPath()` Zip Slip 防护；跳过未下完的 `.part` 文件并给出提示。
- **后台保活与并发保护**：`AtomicBoolean` 进程级锁 + `FLAG_KEEP_SCREEN_ON` + `PARTIAL_WAKE_LOCK` + 联动 `V.f()` 返回键保护；导入完成自动清除旧版 `official-resource-download` pending 标记。

---

## 5. 一键复现构建命令

```bash
# 1. 若尚无签名密钥，生成自签 keystore（请自行替换密码）
keytool -genkeypair -keystore tkfm.jks -alias tkfm \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass <your-password> -keypass <your-password> \
        -dname "CN=Local APK Build"

# 2. 一键构建并自动完成全量哈希校验（默认自动在纯 ASCII 临时目录执行，约 15~20 秒）
python scripts/build.py \
        --variant import \
        --base-apk base.apk \
        --sdk-root <ANDROID_SDK_ROOT> \
        --apktool <path/to/apktool.jar> \
        --keystore tkfm.jks \
        --ks-pass <your-password> \
        --out tkfm-import.apk

# 3. 可选：用 PowerShell 独立复核全量条目哈希（兼容 PS 5.1+，失败返回退出码 1）
./scripts/verify_apk.ps1 -BaseApk base.apk -TargetApk tkfm-import.apk
```

---

## 6. 资源包转换与校验

```bash
# tar → store 模式 zip（自动兼容 .tar / .tar.gz）
python scripts/tar2zip.py tkfm-resources.tar tkfm-resources.zip

# 全量校验 zip（或 tar）内文件与 .source-manifest.json 的 size & sha256
python scripts/verify_resources.py tkfm-resources.zip

# 预验 zip 在 ZipFile + ZipInputStream 双模式下的可读性
javac -encoding UTF-8 scripts/ZipProbe.java
java -cp scripts ZipProbe tkfm-resources.zip
```

资源包概况：
- 清单 `.source-manifest.json`：2,626 条（含 2,623 个 `.bundle`，全量 SHA-256 校验通过，共 9.97 GB）；
- `expected_bundles = 2624` 与实际声明 2,623 差 1 属于原始资源包本身状态，不影响所有已声明文件完整落盘与就绪；
- 包内 7 个元数据辅助文件（`catalog_*.json/.hash`、`config/85/*.json`、`version/*.json`、`.prepared.json`、`.source-manifest.*`）随包一并解压，勿删。

---

## 7. 风险与回退

| 风险 | 状态与缓解措施 |
|---|---|
| AppGuard 加固拦截 | **已规避**：仅修改未加固的 `classes4.dex` 并追加 `classes5.dex`，不碰加固壳 `classes.dex`~`classes3.dex` 与资源 |
| Android 7.x dex 兼容性 | `classes4.dex`（`SmaliBuilder` API 24）与 `classes5.dex`（`d8 --min-api 24`）均为 DEX 037，且 `apksigner --min-sdk-version 24` |
| Android 7~10 存储权限 / 分区存储 | 已支持动态请求 `READ_EXTERNAL_STORAGE` 及免权限 SAF 选择器 |
| 导入后二次补齐 | 已自动按真实落盘 `lastModified()` 与核心文件 SHA-256 同步 `.prepared.json` 并刷新原版状态 |
| 10G 解压中途中断 | 已加 `WakeLock` + 屏幕常亮 + `.tmp` 原子落盘 + `ZipFile` 秒级续传 |

回退：随时重装原版 `base.apk`（卸载后重装会清除应用数据）。
