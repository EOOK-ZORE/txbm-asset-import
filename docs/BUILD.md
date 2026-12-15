# 天下布魔 · 资源导入版 APK — 构建与校验说明

构建环境参考：JDK 17+ / Python 3.8+ / Android SDK build-tools 34.0.0 / platform android-34 / apktool 2.9.3

---

## 1. 产物说明

| 文件 | 大小 | 说明 |
|---|---|---|
| `tkfm-probe.apk` | 约 363 MB | 最小验证包（空 Activity），用于在首次验证加固是否放行新增 dex |
| `tkfm-import.apk` | 约 363 MB | **主交付物**。带「导入资源」完整界面的版本 |
| `tkfm-resources.zip` | 约 9.99 GB | 资源包，store 模式，根目录 `offline-resources/` |

改造包使用自签密钥签名，**不能与原版共存**，安装前必须卸载原版。

---

## 2. 最小改动构建策略（关键决策）

常规流程是 `apktool d --no-src` → 改 manifest → `apktool b` → 追加 dex。

实测对比后发现：`apktool b` 会**重新编译 `resources.arsc` 和全部 `res/` 资源**。虽然 aapt2 借助 `public.xml` 保留了资源 ID，但原版 `resources.arsc`（166652 字节）的哈希会变化，引入了不必要的变量。

因此本项目采用更保守的最小补丁路径：

```text
原始 base.apk
  ├── 原封不动保留：classes.dex ~ classes4.dex、assets/、lib/、res/、resources.arsc
  ├── 替换：AndroidManifest.xml（仅从 apktool 回编译产物中取出二进制版本）
  ├── 新增：classes5.dex（store 模式，d8 --min-api 24 编译）
  └── 重新 zipalign -p -f 4 对齐 + apksigner v1/v2 签名
```

全量条目 SHA256 比对结果（`scripts/verify_apk.ps1` 或 `scripts/build.py` 内置校验）：

```text
新增条目:  classes5.dex、META-INF/<ALIAS>.SF、META-INF/<ALIAS>.RSA
删除条目:  原签名 META-INF/*.SF / *.RSA
内容变更:  AndroidManifest.xml、META-INF/MANIFEST.MF
resources.arsc 与原版一致 : True
res/ 变更文件数           : 0
assets/ 变更文件数        : 0
lib/ 变更文件数           : 0
原有 dex 变更数           : 0
```

即：**除 `AndroidManifest.xml`、新增的 `classes5.dex` 和签名文件外，包内其余字节完全未变**。

新 manifest 引用的资源 ID 均存在于原版 `resources.arsc` 中：

| ID | 资源 |
|---|---|
| `0x7f080000` | `mipmap/app_icon` |
| `0x7f0b0006` | `style/UnityThemeSelector` |
| `0x7f0a0001` | `string/FreeformWindowOrientation_portrait` |
| `0x7f0a0002` | `string/FreeformWindowSize_maximize` |
| `0x7f060000` | `integer/google_play_services_version` |

---

## 3. 关键验证结论

### 3.1 AppGuard 加固实测结论

- 加固壳（`classes.dex`、`assets/39285EFA.dex`、`lib/arm64-v8a/lib39285EFA.so`）**不校验 APK 签名**、**不拦截新增 `classes5.dex`**。
- `tkfm-probe.apk` 与 `tkfm-import.apk` 均已实机安装运行通过。

### 3.2 资源清单基准

**核对基准是资源包内的 `offline-resources/.source-manifest.json`（2626 条）**，不是 APK 里的 `assets/offline/resource-pack/manifest.json`（后者是旧的基础清单，只有 2604 条）。

全量校验结果（`python scripts/verify_resources.py tkfm-resources.zip`）：

| 项 | 结果 |
|---|---|
| `.source-manifest.json` 文件数 | **2626** |
| sha256 全部匹配 | **2626 / 2626** |
| 大小不一致 | 0 |
| 清单有、包内缺 | 0 |
| 实际读取量 | 9.97 GB |

**注意 `expected_bundles` 与实际声明差 1**：清单里 `expected_bundles = 2624`，但 `files[]` 实际只声明了 **2623** 个 `.bundle`，`complete = false`。这是原始资源包本身的状态，不是导入造成的，也不影响已声明的 2626 个文件全部落地。

### 3.3 配置里的版本目录差异

资源实际落在 `bundle/85/beta/20261012113323/`，而部分配置文件里写的是另一个日期：

| 文件 | `asset_url` |
|---|---|
| `assets/offline/resource-pack/config.json`（APK 内） | `bundle/85/beta/20261012113323` ← 与资源目录一致 |
| `assets/offline/config-current.json`（APK 内） | `bundle/85/beta/20261103170842` |
| `config/85/tkfm-config-1101-62AB2FDF8A.json`（资源包内） | `bundle/85/beta/20261103170842` |

native 层硬编码读取 `20261012113323`。如果进游戏后「检查资源」提示版本不符或要求更新，优先排查此项。

资源包内另有 7 个不在清单中的辅助文件（`catalog_*.json/.hash`、`config/85/*.json`、`version/*.json`、`.prepared.json`、`.source-manifest.*`），属于打包元数据，随包一并解压即可，不要删除。

---

## 4. 导入 Activity 实现要点

源码在 `src/import/com/tkfm/tools/ImportActivity.java`，零外部依赖（纯 Android SDK API 24+）：

- **单桌面图标智能路由**：
  - 将桌面唯一 `MAIN/LAUNCHER` 挂载在 `ImportActivity`（不覆盖 `android:label`，沿用原版图标与名称），同时移除原 `LicenseActivity` 的 `LAUNCHER` intent-filter
  - 冷启动在 `setContentView()` 前毫秒级检查 `.import-done`（兼容旧版或已有 2500+ bundle 目录），资源已就绪则无感直接拉起 `LicenseActivity` 并 `finish()`
  - Android 7.1+ 通过 `ShortcutManager` 注册动态长按快捷方式「导入 / 校验资源」，复用 `getApplicationInfo().icon`（零硬编码资源 ID），随时可强制打开管理页
- **双模式读取**：
  - 本地文件走 `ZipFile` 随机访问：先读取中央目录获知精确总文件数/总体积，断点续传直接跳过已存在且大小一致的文件（零磁盘无效 IO）
  - 支持系统文件选择器（SAF `ACTION_OPEN_DOCUMENT`）：免申请「所有文件访问」权限，适配 Android 7 ~ 15+ 且不限制文件名和目录；若所选文件具备本地直读权限还会自动升级为 `ZipFile` 模式
- **全版本权限兼容**：Android 11+ 支持 `MANAGE_EXTERNAL_STORAGE`，Android 7~10 支持动态申请 `READ_EXTERNAL_STORAGE`，并在 `onResume()` 自动刷新状态
- **原子写盘与安全防护**：先写同目录 `.tmp`，写完核对字节数后再 `renameTo` 替换目标文件，失败或取消自动删 `.tmp`；使用 `getCanonicalPath()` 前缀做严格 Zip Slip 校验
- **防中断与防并发**：Manifest 声明 `configChanges` 与 `launchMode="singleTask"`，Java 层使用 `AtomicBoolean` 互斥锁防止并发写盘；运行时持有 `FLAG_KEEP_SCREEN_ON` + `PARTIAL_WAKE_LOCK`（原版 Manifest 已声明 `WAKE_LOCK`）
- **交互闭环**：水平 `ProgressBar` 实时显示百分比 / 速度 / ETA、支持安全停止、支持按 `.source-manifest.json` 快速校验、支持一键拉起游戏（`com.pinkcore.tkfm.offline.LicenseActivity`）及二次确认删除本地 zip
- **跳过未完成 `.part` 文件**：仅提示用户等待下载完成，不再误拿 `.part` 尝试解压

`debuggable` 保持 `false`。

---

## 5. 复现构建命令

### 5.1 推荐：使用跨平台一键脚本 `scripts/build.py`

```bash
# 若尚无签名密钥，先生成一个示例自签 keystore（请自行替换口令）
keytool -genkeypair -keystore tkfm.jks -alias tkfm \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass <your-password> -keypass <your-password> \
        -dname "CN=Local APK Build"

# 一键完成反编译、manifest 注入、编译 dex、最小合成、对齐、签名与全量哈希校验
python scripts/build.py \
        --variant import \
        --base-apk base.apk \
        --sdk-root <ANDROID_SDK_ROOT> \
        --apktool <path/to/apktool.jar> \
        --keystore tkfm.jks \
        --ks-pass <your-password> \
        --out tkfm-import.apk
```

### 5.2 手工分步命令（PowerShell 示例）

请将工作目录 `$B` 设在**纯 ASCII 路径**（如 `C:\tkfm_build`），避免 Windows 下中文路径导致 `javac`/`d8` 参数编码错乱：

```powershell
$B  = 'C:\tkfm_build'
$BT = '<ANDROID_SDK_ROOT>\build-tools\34.0.0'
$AJ = '<ANDROID_SDK_ROOT>\platforms\android-34\android.jar'

# 1. 反编译（跳过 dex）
java -jar apktool.jar d $B\base.apk -o $B\work_import --no-src -f

# 2. 编译 Activity（--min-api 24 必须与 minSdk 24 一致，且 d8 必须包含全部 *.class 内部类）
javac -encoding UTF-8 -source 8 -target 8 -classpath $AJ `
      -d $B\out_import src\import\com\tkfm\tools\ImportActivity.java
& "$BT\d8.bat" --lib $AJ --min-api 24 --output $B\dex_import `
      (Get-ChildItem "$B\out_import\com\tkfm\tools\*.class").FullName

# 3. 往 $B\work_import\AndroidManifest.xml 的 </application> 前插入 ImportActivity 声明后回编译
java -jar apktool.jar b $B\work_import -o $B\step1_import.apk

# 4. 最小补丁：仅替换 manifest + 追加 classes5.dex
.\scripts\build_manifest_patch.ps1 -Variant import -Root $B

# 5. 对齐 + 签名 + 验签
& "$BT\zipalign.bat" -p -f 4 $B\b_import.apk $B\b_import_aligned.apk
& "$BT\apksigner.bat" sign --ks $B\tkfm.jks --ks-pass pass:<your-password> `
      --key-pass pass:<your-password> --min-sdk-version 24 `
      --v1-signing-enabled true --v2-signing-enabled true `
      --out $B\tkfm-import.apk $B\b_import_aligned.apk
& "$BT\apksigner.bat" verify --print-certs $B\tkfm-import.apk

# 6. 全量条目哈希校验（失败时退出码为 1）
.\scripts\verify_apk.ps1 -BaseApk $B\base.apk -TargetApk $B\tkfm-import.apk
```

Manifest 中的单图标路由改动（移除 `com.pinkcore.tkfm.offline.LicenseActivity` 的 `LAUNCHER` `<intent-filter>`，并在 `</application>` 前注入 `ImportActivity`）：

```xml
<activity
    android:name="com.tkfm.tools.ImportActivity"
    android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"
    android:exported="true"
    android:launchMode="singleTask"
    android:theme="@android:style/Theme.Material.Light">
    <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
    </intent-filter>
</activity>
```

> 如需旧版双桌面图标行为，可向 `scripts/build.py` 追加 `--dual-icon` 参数。

---

## 6. 资源包转换与校验

```bash
# tar → store 模式 zip（支持 .tar / .tar.gz）
python scripts/tar2zip.py tkfm-resources.tar tkfm-resources.zip

# 全量校验 zip（或 tar）内文件与 .source-manifest.json 的 size & sha256
python scripts/verify_resources.py tkfm-resources.zip

# 使用 JDK 预验 zip 在 ZipFile + ZipInputStream 两种模式下的可读性
javac -encoding UTF-8 scripts/ZipProbe.java
java -cp scripts ZipProbe tkfm-resources.zip
```

资源包概况：
- 条目总数：2643（10 个目录 + 2633 个文件，含 2623 个 `.bundle`）
- `catalog`：`catalog_2020.12.07.07.50.36`，`client_build = 85`，`app_min = 191`
- 离线服务端配置：`ls_url: http://127.0.0.1:27385/ls/`、`game_server_url: http://127.0.0.1:27385/gs/`

---

## 7. 风险与回退

| 风险 | 状态与缓解措施 |
|---|---|
| AppGuard 拦截新增 dex / 重签 | **已实机验证通过**，不拦截 |
| apktool 重编破坏资源 | 已规避：仅提取二进制 manifest，`resources.arsc` 与 `res/` 字节级零改动 |
| Android 7.x dex 兼容性 | 已对齐 `d8 --min-api 24` 与 `apksigner --min-sdk-version 24` |
| Android 7~10 存储权限 / 分区存储 | 已支持动态请求 `READ_EXTERNAL_STORAGE` 及免权限 SAF 选择器 |
| 10G 解压中途旋转/切后台/断电 | 已加 `configChanges` + 互斥锁 + `WakeLock` + `.tmp` 原子落盘 + `ZipFile` 秒级续传 |
| 存储空间不足 | 首次导入需 zip(10G) + 解压(10G)，导完校验通过后可在导入器内一键删除 zip |

回退：随时重装原版 `base.apk`（卸载后重装会清除应用数据）。
