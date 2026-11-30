# 天下布魔 · 资源导入版 APK — 交付说明

生成时间：2026-11-30
构建机：Windows 10 / JDK 17.0.2 / build-tools 34.0.0 / apktool 2.9.3

---

## 1. 交付物

| 文件 | 大小 | 说明 |
|---|---|---|
| `tkfm-probe.apk` | 362.9 MB | **先装这个**。空 Activity，只用来验证加固不拦新增 dex |
| `tkfm-import.apk` | 363.0 MB | **主交付物**。带「导入资源」界面的完整版 |
| `tkfm-import-fullres.apk` | 362.6 MB | 备选版。apktool 全量重编资源后的版本，仅在主版本异常时尝试 |
| `tkfm-resources.zip` | 9.99 GB | 资源包，store 模式，根目录 `offline-resources/`。放手机 `Download/` |

三个包签名一致（自签 `CN=Local APK Build`，新密钥），**不能与原版共存**，安装前必须卸载原版。

---

## 2. 与原始方案的关键差异（重要）

原始说明书的流程是 `apktool d --no-src` → 改 manifest → `apktool b` → 追加 dex。

我实测对比后发现：`apktool b` 会**重新编译 `resources.arsc` 和所有 `res/` 资源**。虽然 aapt2 保留了资源 ID（`public.xml` 固定），但这引入了一个说明书里没验证过的变量——原版 APK 里 `resources.arsc` 的字节是 166652，重编后哈希变了。

所以主交付物改用了更保守的路径：

```
原始 base.apk
  ├── 原封不动保留：classes.dex ~ classes4.dex、assets/、lib/、res/、resources.arsc
  ├── 替换：AndroidManifest.xml（用 apktool 编好的二进制版本，18380 字节）
  ├── 新增：classes5.dex
  └── 重新对齐 + 签名
```

全量条目哈希比对结果（`F:\tkfm_build\verify_b.ps1`）：

```
新增条目:  classes5.dex (12380 bytes)、META-INF/TKFM.SF、META-INF/TKFM.RSA
删除条目:  META-INF/LOCAL.RSA、META-INF/LOCAL.SF（原签名）
内容变更:  AndroidManifest.xml、META-INF/MANIFEST.MF
resources.arsc 与原版一致: True
res/ 变更文件数: 0
assets/ 变更文件数: 0
lib/ 变更文件数: 0
```

即：**除 manifest 和一个新 dex 外，包内一个字节都没变**，最大程度贴合说明书里「已验证」的那条路径。

新 manifest 引用的资源 ID 已逐个核对存在于原版 arsc 中：

| ID | 资源 |
|---|---|
| `0x7f080000` | `mipmap/app_icon` |
| `0x7f0b0006` | `style/UnityThemeSelector` |
| `0x7f0a0001` | `string/FreeformWindowOrientation_portrait` |
| `0x7f0a0002` | `string/FreeformWindowSize_maximize` |
| `0x7f060000` | `integer/google_play_services_version` |

---

## 3. 安装与验证步骤

### 第 1 步：验证加固是否放行新 dex

1. 卸载手机上的原版天下布魔（签名不同，不卸载装不上）
2. 安装 `tkfm-probe.apk`
3. 桌面找到「TKFM PROBE」图标，点开

| 现象 | 结论 | 下一步 |
|---|---|---|
| 显示 `PROBE OK` 白底文字页 | 加固不拦新增 dex | 继续第 2 步 |
| 点开立刻闪退 | AppGuard 校验 dex 列表 | 方案作废，停在这里，不要再试 |

### 第 2 步：装完整版

1. 卸载 `tkfm-probe.apk`（同包名，必须卸）
2. 安装 `tkfm-import.apk`
3. 桌面出现「**天下布魔 导入资源**」

### 第 3 步：导入资源

1. 把工作区根目录的 `tkfm-resources.zip`（9.99 GB，已转好）放到手机 `内部存储/Download/`
2. 打开「天下布魔 导入资源」
3. 点「授予所有文件访问权限」，在系统页面里允许
4. 点「开始导入」，等它跑完（10G 约 10~30 分钟）
5. 打开游戏 → 启动页「检查资源」

### 第 4 步：核对

**核对基准是资源包内的 `offline-resources/.source-manifest.json`（2626 条）**，不是 APK 里的 `assets/offline/resource-pack/manifest.json`——后者是旧的基础清单，只有 2604 条，对不上。

对工作区的 `tkfm-resources.tar`（10.00 GB）已做全量校验：

| 项 | 结果 |
|---|---|
| `.source-manifest.json` 文件数 | **2626** |
| sha256 全部匹配 | **2626 / 2626** |
| 大小不一致 | 0 |
| 清单有、tar 缺 | 0 |
| 实际读取量 | 9.97 GB |
| 耗时 | 30 s |

导入完成后，手机上 `files/offline-resources/` 下应有 2626 个文件（其中 2623 个 `.bundle`）。

**注意 `expected_bundles` 与实际不符**：清单里 `expected_bundles = 2624`，但 `files[]` 实际只声明了 **2623** 个 `.bundle`，`complete = false`。这个差 1 是资源包本身的状态，不是导入造成的，也不影响已声明的 2626 个文件全部落地。

### 第 4.1 步：留意配置里的版本目录

资源实际落在 `bundle/85/beta/20261012113323/`，但两处配置写的是另一个日期：

| 文件 | `asset_url` |
|---|---|
| `assets/offline/resource-pack/config.json`（APK 内） | `bundle/85/beta/20261012113323` ← 与资源目录一致 |
| `assets/offline/config-current.json`（APK 内） | `bundle/85/beta/20261103170842` |
| `config/85/tkfm-config-1101-62AB2FDF8A.json`（资源包内） | `bundle/85/beta/20261103170842` |

native 层按说明书是硬编码 `20261012113323` 的。如果进游戏后「检查资源」提示版本不符或一直要求更新，先排查这一项。

资源包里另有 7 个不在清单中的辅助文件（`catalog_*.json/.hash`、`config/85/*.json`、`version/*.json`、`.prepared.json`、`.source-manifest.*`），属于打包元数据，一并解压即可，不要删。

---

## 4. 导入 Activity 的实现要点

代码在 `src\import\com\tkfm\tools\ImportActivity.java`，相比说明书原版做了这些增强：

- **兼容两种打包结构**：zip 根目录带 / 不带 `offline-resources/` 前缀都能正确落位
- **断点续传**：已存在且大小一致的文件直接跳过。10G 中途失败再点一次即可，不用重来
- **空间预检**：用 `StatFs` 检查剩余空间，不够会警告
- **多个候选路径**：依次找 `/sdcard/Download`、`/storage/emulated/0/Download`、`/sdcard`
- **保持屏幕常亮**：`FLAG_KEEP_SCREEN_ON`，避免 10G 解压时锁屏被杀
- **写 `.import-done` 标记**：导入完成后在目标目录留一个标记文件，方便排查
- **日志自动滚动**：每 100 个文件输出进度

`debuggable` 保持 `false`（说明书的建议，导入功能不需要它）。

---

## 5. 风险评估

| 风险 | 状态 |
|---|---|
| AppGuard 拦截新增 dex | **未验证**，这是唯一决定成败的点，靠 `tkfm-probe.apk` 现场验证 |
| 签名变更 | 已确认加固不校验签名（说明书结论），但需卸载重装 |
| apktool 破坏资源 | 主版本已规避：arsc 与 res 零改动 |
| 10G 解压慢/发热 | 已做断点续传 + 屏幕常亮 |
| 存储空间 | 手机需要 zip(10G) + 解压后(10G)，导完可删 zip |
| 解压目录不对 | 导入后游戏点「检查资源」，若仍缺失，检查 `files/offline-resources/bundle/85/...` |

回退：随时重装原版 `base.apk`（会清数据）。

---

## 6. 复现命令

所有构建在纯 ASCII 目录 `F:\tkfm_build` 完成（中文路径会导致 `javac`/`d8` 参数编码错乱）。

```powershell
$B = 'F:\tkfm_build'
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17.0.2'

# 反编译（跳过 dex）
java -jar $B\apktool.jar d $B\base.apk -o $B\work --no-src -f

# 编译 Activity
javac -encoding UTF-8 -source 8 -target 8 -classpath $B\android.jar `
      -d $B\out_import $B\src\import_com\tkfm\tools\ImportActivity.java
d8 --lib $B\android.jar --min-api 26 --output $B\dex_import `
      $B\out_import\com\tkfm\tools\ImportActivity.class

# 注入 manifest 后回编译，只取其中的 AndroidManifest.xml
java -jar $B\apktool.jar b $B\work_import -o $B\step1_import.apk

# 替换 manifest + 追加 dex（见 build_b.ps1）
.\build_b.ps1 -Variant import

# 对齐 + 签名
zipalign -p -f 4 $B\b_import.apk $B\b_import_aligned.apk
apksigner sign --ks $B\tkfm.jks --ks-pass pass:tkfm123 --key-pass pass:tkfm123 `
      --min-sdk-version 24 --v1-signing-enabled true --v2-signing-enabled true `
      --out $B\b_import-signed.apk $B\b_import_aligned.apk
```

签名密钥：`F:\tkfm_build\tkfm.jks`，alias `tkfm`，store/key 口令均为 `tkfm123`。

---

## 7. 过程记录

### APK 改造

- `apktool d` 耗时 3.5s，`apktool b` 耗时 12s
- 原版 APK 362.9 MB，364 个条目
- 工具栏：`F:\projects\dsh\天下布魔\sdk`（commandline-tools + build-tools 34.0.0 + android-34）
- 构建中间产物：`F:\tkfm_build`（可删除，约 4 GB）

### 资源包

| 项 | 值 |
|---|---|
| `tkfm-resources.tar` | 10.00 GB，2643 个条目（10 个目录 + 2633 个文件） |
| 其中 `.bundle` | 2623 |
| 清单 `.source-manifest.json` | 2626 条，sha256 全量校验通过 |
| `catalog` | `catalog_2020.12.07.07.50.36` |
| `client_build` / `app_min` | 85 / 191 |
| `complete` | false（expected_bundles=2624，实际声明 2623） |
| 转出 `tkfm-resources.zip` | store 模式，约 10 GB，`offline-resources/` 为根 |

资源包内 `version/tkfm-version-1101.json` 声明 `ls_url: http://127.0.0.1:27385/ls/`，
`config/85/*.json` 声明 `game_server_url: http://127.0.0.1:27385/gs/`——即这套资源是按本地
模拟服务端（127.0.0.1:27385）配置的离线环境准备的。
