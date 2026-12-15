# 天下布魔 · 离线版 APK 资源导入改造

把《天下布魔》离线版（v1.5，对应官方 2.3.0-erolabs）改造为**装好即可在手机上自助导入 10G 离线资源**的版本：不需要 root，不需要 adb，不需要连电脑。

原版游戏的资源读取路径在 native 层硬编码为应用私有目录，因此原版装好后资源是空的、无法自行补齐。本项目在原始 APK 上追加一个解压用 Activity，让应用自己把网盘下载的资源包解压进私有目录。

> 本仓库只存放**源码、脚本与文档**。约 10 GB 的资源包与 363 MB 的安装包不进入 git 历史，安装包通过 [Releases](../../releases) 分发。

---

## 实现思路

不动任何原有 dex，而是在原始 APK 上做两处改动：

| 改动 | 内容 |
|---|---|
| 替换 `AndroidManifest.xml` | 用 apktool 编出的二进制版本，将桌面唯一 `LAUNCHER` 入口指向 `ImportActivity`（沿用原版图标与名称） |
| 新增 `classes5.dex` | 仅包含 `ImportActivity`：资源未就绪时进入导入界面，就绪后自动无感直进原游戏，并注册长按快捷方式 |

其余所有条目——`classes.dex` ~ `classes4.dex`、`resources.arsc`、全部 `res/`、`assets/`、`lib/`、加固壳文件——**字节级保持原样**，然后重新 `zipalign` + 签名。

这一点很关键：`apktool b` 默认会重新编译 `resources.arsc` 和所有资源，那会引入未经验证的风险。本项目改为只从 apktool 产物中取出 `AndroidManifest.xml`，其余沿用原始 APK 的字节，因此改动面被压到最小。

APK 自己的进程当然有权限写自己的私有目录，所以整个导入过程无需 root / adb。

### 导入器特性

- **单桌面图标智能路由**：桌面只有一个与原版完全一致的游戏图标，避免双图标误删导致数据丢失；首次未导入资源时自动打开导入页，导入完成后点击图标**无感秒进游戏**；Android 7.1+ **长按游戏图标**即可弹出「导入 / 校验资源」快捷方式随时管理
- **双模式读取**：支持系统文件选择器（SAF）免权限直接选任意目录的 zip（兼容 Android 7 ~ 15+）；本地路径下优先走 `ZipFile` 随机访问，断点续传秒级跳过已存在文件，零无效磁盘读取
- **原子写盘与防并发**：先写 `.tmp` 校验大小后再原子替换，避免中断残留半截坏文件；进程级互斥锁 + `configChanges` 防止旋转屏幕触发重复导入
- **完整交互闭环**：水平进度条 / 实时速率 / 预计剩余时间、`PARTIAL_WAKE_LOCK` + 屏幕常亮、可安全停止续传、内置按 `.source-manifest.json` 校验完整性、一键启动游戏、可选二次确认删除本地 10G zip

---

## 目录结构

```text
.
├── LICENSE
├── README.md
├── docs/
│   ├── USAGE.md          # 面向使用者的安装与导入步骤
│   ├── BUILD.md          # 构建、校验过程与关键决策记录
│   └── APK改造说明.md     # 最初的需求与技术方案（历史设计稿归档）
├── src/
│   ├── probe/            # 最小验证 Activity（确认加固不拦截新增 dex）
│   └── import/           # 资源导入 Activity
└── scripts/
    ├── build.py                   # 跨平台一键端到端构建与自动校验脚本（推荐）
    ├── build_manifest_patch.ps1   # 手工模式：单次替换 manifest + 追加 classes5.dex
    ├── verify_apk.ps1             # 全量条目哈希比对（带退出码断言）
    ├── verify_resources.py        # 资源包（.zip / .tar）sha256 全量校验
    ├── tar2zip.py                 # 资源包 tar → store 模式 zip
    └── ZipProbe.java              # 用 ZipFile + ZipInputStream 双模式预验 zip 可读性
```

---

## 快速开始

使用者的完整步骤见 [docs/USAGE.md](docs/USAGE.md)，简要流程：

1. 卸载原版（签名不同，无法覆盖安装）
2. 安装 release 中的 `tkfm-import.apk`（桌面只会出现**一个「天下布魔初始养成版」图标**）
3. 首次打开游戏图标，会自动进入资源导入界面
4. 点**「选择资源包」**选中下载好的 `tkfm-resources.zip`（免权限，任意位置均可）；或把 zip 放到 `内部存储/Download/` 后点「授予权限」自动发现
5. 点**「开始导入」**→ 等待进度条跑完并自动完成清单校验
6. 点**「启动游戏」**进入游戏；之后每次点桌面游戏图标都会**直接进游戏**（如需再次打开导入/校验页，长按桌面游戏图标选择「导入 / 校验资源」即可）

---

## 构建

需要 JDK 17+、Python 3.8+、Android SDK build-tools 34、apktool 2.9+。

### 方式一：跨平台一键构建（推荐）

```bash
python scripts/build.py \
    --variant import \
    --base-apk base.apk \
    --sdk-root /path/to/android-sdk \
    --apktool /path/to/apktool.jar \
    --keystore /path/to/your.jks \
    --ks-pass <password> \
    --out tkfm-import.apk
```

脚本默认构建**单桌面图标智能路由版**（如需旧版双图标可追加 `--dual-icon`），自动完成：跳过 dex 反编译 → 自动改写 Manifest → 编译全部 `.class` 并用 `d8 --min-api 24` 打成 `classes5.dex` → 仅提取二进制 manifest 合成最小补丁 APK → `zipalign` 对齐 → `apksigner` 签名验签 → 全量条目 SHA256 比对断言。

### 方式二：分步手工构建

```bash
# 1. 反编译（跳过 dex，避免碰加固壳）
java -jar apktool.jar d base.apk -o work --no-src -f

# 2. 编译 Activity 为 classes5.dex（注意 --min-api 24 与 minSdk 对齐，且包含全部内部类 *.class）
javac -encoding UTF-8 -source 8 -target 8 -classpath android.jar \
      -d out_import src/import/com/tkfm/tools/ImportActivity.java
d8 --lib android.jar --min-api 24 --output dex_import \
      out_import/com/tkfm/tools/*.class

# 3. 往 work/AndroidManifest.xml 注入 ImportActivity 后回编译（仅取其中的二进制 AndroidManifest.xml）
java -jar apktool.jar b work -o step1_import.apk

# 4. 仅替换 manifest + 追加 classes5.dex（输出未对齐、未签名 APK）
./scripts/build_manifest_patch.ps1 -Variant import -Root .

# 5. 对齐并签名
zipalign -p -f 4 b_import.apk b_import_aligned.apk
apksigner sign --ks your.jks --min-sdk-version 24 \
      --v1-signing-enabled true --v2-signing-enabled true \
      --out tkfm-import.apk b_import_aligned.apk

# 6. 全量哈希比对校验（非预期变更将返回退出码 1）
./scripts/verify_apk.ps1 -BaseApk base.apk -TargetApk tkfm-import.apk
```

> Windows 环境下中间构建目录请使用**纯 ASCII 路径**（中文路径会导致 `javac` / `d8` 参数编码错乱）；使用 `scripts/build.py` 时默认会自动在纯 ASCII 临时目录中完成编译。

完整的校验数据与决策记录见 [docs/BUILD.md](docs/BUILD.md)。

---

## 关键结论

- 加固方案是 AppGuard，实测**不校验签名、不拦截新增 dex**，重签与追加 `classes5.dex` 均稳定运行
- 原版 `resources.arsc`、`res/`、`assets/`、`lib/` 及原有 dex 在改造后**哈希 100% 未变**
- 资源清单以资源包内的 `offline-resources/.source-manifest.json` 为准（2626 条），**不要**用 APK 里那份 2604 条的旧基础清单核对

---

## 版本信息

| 项 | 值 |
|---|---|
| 包名 | `com.pinkcore.tkfm.erolabt.offline.growth` |
| versionName / versionCode | 1.5 / 194 |
| minSdk / targetSdk | 24 / 34 |
| 原生库架构 | arm64-v8a |
| 离线内容版本 | 1.5（源头未知），对应官方 2.3.0-erolabs |

---

## 许可与免责声明

本仓库源码与脚本以 [MIT License](LICENSE) 开源。

本项目仅用于个人离线环境的资源导入便利化，不修改游戏内容、不涉及付费破解逻辑。原始 APK 与游戏资源版权归原厂所有，请勿用于商业分发。
