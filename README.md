<div align="center">

# 天下布魔 · 离线资源自助导入改造

**面向《天下布魔》离线版 v1.5（对应官方 2.3.0-erolabs）的最小侵入式 APK 改造方案**  
免 Root · 免 ADB · 免连电脑 · 单桌面图标无缝体验

[![Release](https://img.shields.io/github/v/release/EOOK-ZORE/txbm-asset-import?style=flat-square&label=Release)](https://github.com/EOOK-ZORE/txbm-asset-import/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024~34)-3DDC84?style=flat-square&logo=android&logoColor=white)](#版本与兼容性)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-informational?style=flat-square)](#版本与兼容性)

[功能特性](#功能特性) · [快速开始](#快速开始) · [实现原理](#实现原理) · [自行构建](#自行构建) · [项目结构](#项目结构) · [常见问题](#常见问题) · [免责声明](#开源协议与免责声明)

</div>

---

## 简介

《天下布魔》离线版在 native 层将约 10 GB 离线资源的读取路径硬编码为应用内部私有目录（`/data/data/<package>/files/offline-resources/`），导致原版 APK 安装后资源为空，普通未 Root 手机无法自行补齐。

本项目在不改动游戏原有逻辑与资源的前提下，为原始 APK 追加一个轻量级 `ImportActivity`（独立 `classes5.dex`），由应用自身将离线资源 zip 解压至私有目录，实现**装好即用、手机端自助完成 10 GB 资源导入**。

> [!NOTE]
> 本仓库仅存放**源码、构建/校验脚本与文档**。约 363 MB 的改造安装包与约 10 GB 的离线资源包不纳入 Git 历史，请前往 [Releases](https://github.com/EOOK-ZORE/txbm-asset-import/releases) 获取。

---

## 功能特性

- **单桌面图标智能路由**：安装后桌面仅保留一个与原版图标、名称完全一致的游戏图标；未导入资源时自动进入导入页，导入完成后点击图标**无感秒进游戏**；Android 7.1+ **长按游戏图标**即可弹出「导入 / 校验资源」快捷方式随时管理。
- **零侵入最小改动**：不反编译也不修改原版任何 dex、资源或加固壳——仅替换二进制 `AndroidManifest.xml` 并追加 `classes5.dex`，其余全部条目经全量 SHA-256 校验与原版**字节级一致**。
- **免权限选包 + 高速秒级续传**：
  - 支持系统文件选择器（SAF）直接选取任意目录的资源包，**无需授予「所有文件访问」权限**，全版本兼容 Android 7 ~ 15+；
  - 本地存储具备读取权限时自动启用 `ZipFile` 随机访问模式，中断续传**秒级跳过已落盘文件**，避免重复扫描 10 GB。
- **稳定可靠的大文件落盘**：采用 `.tmp` 原子写盘（校验字节数后再重命名）、严格 Zip Slip 规范路径校验、进程级防并发锁、`PARTIAL_WAKE_LOCK` + 屏幕常亮，支持随时安全停止与续传。
- **完整交互与一键校验**：实时水平进度条 / 写入速率 / 预计剩余时间（ETA），导入完成自动按 `.source-manifest.json` 核对全部 2,626 个文件，内置一键启动游戏与二次确认清理本地 zip。
- **全自动跨平台构建链**：提供纯 Python 零第三方依赖的一键构建脚本 `scripts/build.py`，串联反编译、Manifest 改写、编译打包、对齐签名与全量哈希断言。

---

## 快速开始

### 环境与空间要求

- **设备**：Android 7.0 及以上（API 24+），`arm64-v8a` 架构
- **存储空间**：至少预留 **20 GB** 可用空间（资源包约 10 GB + 解压后约 10 GB，导完可删资源包）
- **原版清理**：改造版使用独立签名，安装前需先卸载原版（会清除原版存档，请自行确认）

### 使用步骤

1. **安装 APK**：从 [Releases](https://github.com/EOOK-ZORE/txbm-asset-import/releases) 下载并安装 `tkfm-import.apk`，桌面将出现唯一的 **「天下布魔初始养成版」** 图标。
2. **准备资源包**：将 `tkfm-resources.zip`（约 10 GB）下载或拷贝到手机存储任意位置（建议 `内部存储/Download/`）。
3. **选择并导入**：首次点开游戏图标会自动进入资源导入页：
   - **方式 A（推荐，免权限）**：点击 **「选择资源包」** 选中 `tkfm-resources.zip` → 点击 **「开始导入」**；
   - **方式 B（Download 自动识别）**：将 zip 放于 `内部存储/Download/tkfm-resources.zip` → 授予存储权限 → 点击 **「开始导入」**（自动启用 `ZipFile` 极速续传）。
4. **校验并进入游戏**：约 5 ~ 20 分钟完成导入并自动校验（应显示 `2626/2626 通过`），点击 **「启动游戏」** 进入即可。

> [!TIP]
> - 导入完成后，之后每次点击桌面游戏图标都会**直接进入游戏**。如需再次核对或补导资源，**长按桌面图标 →「导入 / 校验资源」**即可重新打开管理界面。
> - 确认游戏运行正常后，可在管理页点击 **「删除本地 zip」**（或手动删除）释放 10 GB 空间。

详细操作与排错指南请查阅 **[docs/USAGE.md](docs/USAGE.md)**。

---

## 实现原理

直接执行 `apktool b` 会重新编译 `resources.arsc` 及全部 `res/` 文件，可能引入未知兼容性风险。本项目改用**二进制最小补丁合成**策略：

```text
原始 base.apk (364 条目)
 ├── classes.dex ~ classes4.dex   ──▶ 字节级原样保留（不触碰 AppGuard 加固壳）
 ├── resources.arsc & res/        ──▶ 字节级原样保留
 ├── assets/ & lib/               ──▶ 字节级原样保留
 ├── AndroidManifest.xml          ──▶ 替换为 apktool 编译出的二进制 Manifest（单入口路由）
 └── classes5.dex                 ──▶ 新增（store 模式，d8 --min-api 24，零外部依赖）
         │
         ▼
   zipalign -p -f 4  ──▶  apksigner (v1/v2, min-sdk 24)  ──▶  全量条目 SHA-256 校验
```

| 校验项 | 改造后状态 |
|---|---|
| `resources.arsc` | 与原版 SHA-256 **100% 一致** |
| `res/` / `assets/` / `lib/` | **0** 文件变更 |
| 原有 `classes.dex` ~ `classes4.dex` | **0** 文件变更 |
| 新增内容 | 仅 `classes5.dex`（DEX 037，兼容 Android 7.0+） |
| AppGuard 加固行为 | 实机验证不校验签名、不拦截新增 dex |

---

## 自行构建

### 前置依赖

- **JDK** 17+（`javac`、`keytool`）
- **Python** 3.8+（标准库即可，无需额外 `pip` 安装）
- **Android SDK**：`build-tools` 34.x（`d8`、`zipalign`、`apksigner`）与 `platforms/android-34/android.jar`
- **apktool** 2.9+

### 一键构建（推荐）

```bash
# 1. 若尚无签名密钥，先生成自签 keystore（请自行替换密码）
keytool -genkeypair -keystore tkfm.jks -alias tkfm \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass <password> -keypass <password> \
        -dname "CN=Local APK Build"

# 2. 一键完成反编译、Manifest 改写、dex 编译、最小合成、对齐签名与全量校验
python scripts/build.py \
        --variant import \
        --base-apk /path/to/base.apk \
        --sdk-root /path/to/android-sdk \
        --apktool /path/to/apktool.jar \
        --keystore /path/to/tkfm.jks \
        --ks-pass <password> \
        --out tkfm-import.apk
```

<details>
<summary>常用可选参数 & 资源包转换/校验命令</summary>

- `--variant probe`：构建仅含空页面的最小探针包，用于验证加固是否放行新增 dex。
- `--dual-icon`：切回旧版双桌面图标模式（默认单桌面图标智能路由）。
- `--work-dir <ASCII路径>`：手动指定中间目录（默认自动创建纯 ASCII 临时目录，规避 Windows 中文路径导致的 `javac`/`d8` 编码问题）。

```bash
# 将离线资源 tar 转为 store 模式 zip（支持 .tar / .tar.gz）
python scripts/tar2zip.py tkfm-resources.tar tkfm-resources.zip

# 全量校验资源包（支持 .zip 与 .tar）与 .source-manifest.json 的 SHA-256 / 大小
python scripts/verify_resources.py tkfm-resources.zip

# 预验 zip 在手机端 ZipFile + ZipInputStream 双模式下的可读性
javac -encoding UTF-8 scripts/ZipProbe.java
java -cp scripts ZipProbe tkfm-resources.zip
```

</details>

手工分步构建流程与完整验证记录见 **[docs/BUILD.md](docs/BUILD.md)**。

---

## 项目结构

```text
txbm-asset-import/
├── LICENSE                         # MIT 开源协议（适用于本仓库源码与脚本）
├── README.md
├── src/
│   ├── import/com/tkfm/tools/
│   │   └── ImportActivity.java     # 核心：单图标路由 + 双模式导入 + 原子写盘 + 清单校验
│   └── probe/com/tkfm/tools/
│       └── ProbeActivity.java      # 最小探针 Activity（验证 AppGuard 放行新增 dex）
├── scripts/
│   ├── build.py                    # 跨平台一键构建与全量哈希校验脚本（推荐）
│   ├── build_manifest_patch.ps1    # PowerShell 最小补丁脚本（单次替换 manifest + 追加 dex）
│   ├── verify_apk.ps1              # 全量条目 SHA-256 比对（异常返回非零退出码）
│   ├── verify_resources.py         # 资源包（.zip / .tar）全量 SHA-256 校验
│   ├── tar2zip.py                  # tar → store 模式 zip 转换脚本
│   └── ZipProbe.java               # ZipFile + ZipInputStream 双模式可读性预检
└── docs/
    ├── USAGE.md                    # 面向终端用户的使用与排错指南
    ├── BUILD.md                    # 构建决策、验证数据与手工复现说明
    └── APK改造说明.md               # 最初的需求分析与原型方案（历史设计稿归档）
```

---

## 版本与兼容性

| 项目 | 详情 |
|---|---|
| 应用包名 | `com.pinkcore.tkfm.erolabt.offline.growth` |
| 版本信息 | `versionName` `1.5` / `versionCode` `194`（对应官方 `2.3.0-erolabs`） |
| Android 支持 | `minSdk 24`（Android 7.0） ~ `targetSdk 34`（Android 14+） |
| 原生库架构 | `arm64-v8a` |
| 资源清单基准 | 资源包内 `offline-resources/.source-manifest.json`（2,626 个文件，约 9.97 GB） |

---

## 常见问题

<details>
<summary><b>Q1：怎么确认 10 GB 资源真的全部导入进去了？</b></summary>

资源位于应用内部私有目录 `/data/data/com.pinkcore.tkfm.erolabt.offline.growth/files/offline-resources/`，未 Root 时文件管理器不可见（也**不要**去 `Android/data/` 下查看，那里是空的）。长按桌面图标 → **「导入 / 校验资源」** → 点击 **「校验已导入资源」**，显示 `2626/2626 通过 (9.97 GB)` 即完全就绪。

</details>

<details>
<summary><b>Q2：从旧版（双图标版）覆盖安装新版，需要重新导入 10 GB 吗？</b></summary>

不需要。使用同一签名密钥覆盖安装后，新版启动时会自动识别已有的 `.import-done` 标记或已存在的 bundle 目录，直接秒进游戏。

</details>

<details>
<summary><b>Q3：为什么不核对 APK 里的 <code>assets/offline/resource-pack/manifest.json</code>？</b></summary>

APK 内置清单是旧版基础清单（仅 2,604 条）；实际离线资源包应以包内的 `offline-resources/.source-manifest.json`（2,626 条，含 2,623 个 `.bundle`）为准。

</details>

<details>
<summary><b>Q4：可以在电脑 x86 安卓模拟器上安装吗？</b></summary>

不支持纯 x86 模拟器。原版 APK 仅内置 `arm64-v8a` 原生库，需真机或支持 ARM64 转译的环境。

</details>

---

## 开源协议与免责声明

- 本仓库中的原创源码与构建脚本采用 **[MIT License](LICENSE)** 开源。
- 本项目仅用于个人离线环境下的资源导入便利化，不修改游戏本体逻辑，不涉及任何付费破解或作弊功能。
- 原始 APK 与游戏资源的全部知识产权归原开发商与发行方所有，请勿用于任何商业分发或侵权用途。
