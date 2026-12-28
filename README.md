<div align="center">

# 天下布魔 · 离线资源自助导入改造

**面向《天下布魔》离线版 v1.5（对应官方 2.3.0-erolabs）的最小侵入式 APK 改造方案**  
免 Root · 免 ADB · 原版单界面直接导入 · 一步就绪无需二次补齐

[![Release](https://img.shields.io/github/v/release/EOOK-ZORE/txbm-asset-import?style=flat-square&label=Release)](https://github.com/EOOK-ZORE/txbm-asset-import/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024~34)-3DDC84?style=flat-square&logo=android&logoColor=white)](#版本与兼容性)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-informational?style=flat-square)](#版本与兼容性)

[功能特性](#功能特性) · [快速开始](#快速开始) · [实现原理](#实现原理) · [自行构建](#自行构建) · [项目结构](#项目结构) · [常见问题](#常见问题) · [免责声明](#开源协议与免责声明)

</div>

---

## 简介

《天下布魔》离线版在 native 层将约 10 GB 离线资源的读取路径硬编码为应用内部私有目录（`/data/data/<package>/files/offline-resources/`），原版 APK 装好后资源为空，普通未 Root 手机无法自行放入离线包。

本项目将本地离线资源导入能力**直接融入原版启动页（`LicenseActivity`）的「资源准备」卡片**：
- 将原版「检查资源」+「下载／补齐资源」改为 **「检查资源」+「导入资源」**，不再额外弹出独立导入界面，也不再保留「下载／补齐资源」；
- 导入完成后自动同步写入精确匹配本机文件毫秒时间戳与核心文件 SHA-256 的 `.prepared.json` 并刷新原版状态，**一步直接亮绿灯就绪，彻底消除「先导入、再补齐」的两步流程**。


> [!TIP]
> **当前分支为另类版本分支 `fullsave`（集成免 Root 离线存档工具 + 一键全满大满贯存档）**。  
> 如需不含存档工具的纯净离线资源导入版源码，请切换至 [`main`](https://github.com/EOOK-ZORE/txbm-asset-import/tree/main) 分支。

---

> [!IMPORTANT]
> **10 GB 离线资源包（`tkfm-resources.zip`）不在本仓库及 [Releases](https://github.com/EOOK-ZORE/txbm-asset-import/releases) 中分发。**
> - 本仓库仅存放**源码、构建/校验脚本与文档**；
> - 约 363 MB 的改造安装包（`tkfm-import-fullsave.apk` / `tkfm-import.apk`）与可选满配存档可前往 [Releases](https://github.com/EOOK-ZORE/txbm-asset-import/releases) 下载；
> - 约 10 GB 的离线资源包（`tkfm-resources.zip`）以及自行构建所需的原版 `base.apk` 请自行通过其他渠道获取并准备。

---

## 功能特性

- **原版单界面直嵌体验**：桌面仅保留原版唯一游戏图标与启动页，点开直接就是熟悉的「资源准备」界面；复用原版进度条、状态文字与「取消处理」按钮，视觉风格 100% 统一。
- **一步到位，零二次补齐**：自动按 `.source-manifest.json` 校验 2,626 个文件并生成与原版检查器完全吻合的 `.prepared.json`（修复 ZIP 解压时间戳精度差异导致的二次校验补齐），导入完成瞬间直接点亮「进入游戏」。
- **完整保留所有辅助交互**：紧贴「资源准备」主按钮行下方提供 1 行同配色紧凑工具栏，涵盖全部本地包管理功能：
  - **「选资源包」**：系统文件选择器（SAF）免权限选取任意目录 zip（兼容 Android 7 ~ 15+）；
  - **「存储权限」**：按系统版本一键授予「所有文件访问」或存储读取权限，自动启用 `ZipFile` 高速随机读取与秒级断点续传；
  - **「删本地包」**：导入就绪后可二次确认删除 Download 中的 10 GB zip 释放空间；
  - **「存档工具」**（`fullsave` 另类版专属）：免 Root 读写应用私有目录 `offline-save-v1.pb`，支持一键应用 **全满大满贯档**（全 239 角色 Lv.60/满 5 星/满 5 宝羁绊/精确满潜能 12/6 阶/全 214 名可调教角色全调教房 CG 解锁/全 239 角色限界突破 Lv.20 + 4 档 SP 能力全解锁/全部 50 张拼图/全部 39 个称号/30 主线 + 121 活动章节全通/全 1,161 道具 × 9,999,999）、一键应用 1 级全收集档、SAF 导出/导入 `.pb` 存档、自动备份与一键恢复；
  - **「导入日志」**：弹窗查看环境状态、实时滚动导入日志，并支持一键「清单校验」修复就绪状态。
- **稳定可靠的大文件落盘**：`.tmp` 原子写盘 + 写入字节数校验、规范路径 Zip Slip 防护、进程级互斥锁、`PARTIAL_WAKE_LOCK` + 屏幕常亮、导入中拦截返回键误触，支持随时通过「取消处理」安全停止并续传。
- **极小侵入改动面**：完全不碰 AppGuard 加固壳（`classes.dex`~`classes3.dex`）、`AndroidManifest.xml`、`resources.arsc`、`res/`、`assets/`、`lib/`，仅在未加固的 `classes4.dex` 挂载极少钩子并追加 `classes5.dex`。

---

## 快速开始

### 环境与空间要求

- **设备**：Android 7.0 及以上（API 24+），`arm64-v8a` 架构
- **存储空间**：至少预留 **20 GB** 可用空间（资源包约 10 GB + 解压后约 10 GB，导完可删资源包）
- **原版清理**：改造版使用独立签名，安装前需先卸载原版（会清除原版存档，请自行确认）

### 使用步骤

1. **安装 APK**：从 [Releases](https://github.com/EOOK-ZORE/txbm-asset-import/releases) 下载并安装 `tkfm-import-fullsave.apk`（若不需要存档工具可装纯净版 `tkfm-import.apk`，两版同签名可随时覆盖切换），桌面仅出现原版 **「天下布魔初始养成版」** 图标。
2. **自行准备 10 GB 离线资源包（不在本仓库与 Releases 内）**：将自行获取的 `tkfm-resources.zip`（约 10 GB，亦支持命名为 `tkfm_resources.zip`）拷贝到手机存储任意位置（建议 `内部存储/Download/`）；若持有的是 `.tar` 格式资源包，可先在电脑端运行 `scripts/tar2zip.py` 转换为 store 模式 zip。
3. **直接导入资源**：打开游戏，在启动页 **「资源准备」** 区域：
   - **免权限一步导入（推荐）**：直接点击 **「导入资源」**（若未自动找到或未授权，会自动弹出系统文件选择器），选中 `tkfm-resources.zip` 即自动开始导入；也可先点下方 **「选资源包」** 手动指定。
   - **Download 高速续传模式**：将 zip 放在 `内部存储/Download/tkfm-resources.zip` → 点工具栏 **「存储权限」** 授权 → 点 **「导入资源」**（自动走 `ZipFile` 随机读取，中断重来秒跳已完成文件）。
4. **就绪并进游戏**：等待原版进度条跑完（约 5 ~ 20 分钟），导入完成后会自动校验并同步 `.prepared.json`，界面直接显示资源已就绪；完成卡密验证后直接点 **「进入游戏」** 即可。

> [!TIP]
> 确认游戏能正常进入后，可在「资源准备」工具栏点击 **「删本地包」**（或手动删掉 zip）释放约 10 GB 空间；如需查看详细进度记录或对旧版已导资源做快速校验修复，点 **「导入日志」** 即可。

详细操作与排错指南请查阅 **[docs/USAGE.md](docs/USAGE.md)**。

---

## 实现原理

原版离线启动页逻辑位于未加固的 `classes4.dex`（`com.pinkcore.tkfm.offline.*`）。本项目采用 **「薄钩子（`classes4.dex`）+ 厚桥接（`classes5.dex`）」** 架构：

```text
原始 base.apk (364 条目)
 ├── AndroidManifest.xml          ──▶ 字节级原样保留（零改动）
 ├── resources.arsc & res/        ──▶ 字节级原样保留（零改动）
 ├── assets/ & lib/               ──▶ 字节级原样保留（零改动）
 ├── classes.dex ~ classes3.dex   ──▶ 字节级原样保留（不触碰 AppGuard 加固壳）
 ├── classes4.dex                 ──▶ 仅 7 个 smali 文件施加最小钩子与文案替换（API 24 回编）
 └── classes5.dex                 ──▶ 新增 OfflineResourceBridge（d8 --min-api 24，零外部依赖）
         │
         ▼
   zipalign -p -f 4  ──▶  apksigner (v1/v2, min-sdk 24)  ──▶  全量条目 SHA-256 校验
```

| 校验项 | 改造后状态 |
|---|---|
| `AndroidManifest.xml` | 与原版 SHA-256 **100% 一致** |
| `resources.arsc` / `res/` / `assets/` / `lib/` | **0** 文件变更 |
| 加固壳 `classes.dex` ~ `classes3.dex` | **0** 文件变更 |
| 改动与新增 | 仅 `classes4.dex` 最小钩子 + 新增 `classes5.dex`（DEX 037，兼容 Android 7.0+） |

---

## 自行构建

### 前置依赖

- **JDK** 17+（`javac`、`keytool`）
- **Python** 3.8+（仅用标准库，无需 `pip` 安装依赖）
- **Android SDK**：`build-tools` 34.x（`d8`、`zipalign`、`apksigner`）与 `platforms/android-34/android.jar`
- **apktool** 2.9+（仅调用内置 `SmaliDecoder` / `SmaliBuilder` 处理 `classes4.dex`）

### 一键构建（推荐）

```bash
# 1. 若尚无签名密钥，先生成自签 keystore（请自行替换密码）
keytool -genkeypair -keystore tkfm.jks -alias tkfm \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass <password> -keypass <password> \
        -dname "CN=Local APK Build"

# 2. 一键完成 classes5 编译、classes4 最小钩子补丁、合成 APK、对齐签名与全量哈希断言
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

- `--variant probe`：构建仅含空页面的最小探针包，用于验证新版本加固是否放行新增 dex。
- `--work-dir <ASCII路径>`：手动指定中间目录（默认自动创建纯 ASCII 临时目录，避免 Windows 中文路径引发 `javac`/`d8` 参数编码问题）。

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

完整实现细节、smali 钩子说明与校验数据见 **[docs/BUILD.md](docs/BUILD.md)**。

---

## 项目结构

```text
txbm-asset-import/
├── LICENSE                             # MIT 开源协议（适用于本仓库源码与脚本）
├── README.md
├── src/
│   ├── import/com/tkfm/tools/
│   │   └── OfflineResourceBridge.java  # 核心：原版启动页工具栏、双模式导入、原子写盘、.prepared.json 同步
│   └── probe/com/tkfm/tools/
│       └── ProbeActivity.java          # 最小探针 Activity（验证 AppGuard 放行新增 dex）
├── scripts/
│   ├── build.py                        # 跨平台一键构建与全量哈希校验脚本（推荐）
│   ├── verify_apk.ps1                  # 全量条目 SHA-256 比对（支持 inline / manifest 模式及非零退出码）
│   ├── build_manifest_patch.ps1        # PowerShell manifest 补丁脚本（用于 probe 探针手工流程）
│   ├── verify_resources.py             # 资源包（.zip / .tar）全量 SHA-256 校验
│   ├── tar2zip.py                      # tar → store 模式 zip 转换脚本
│   └── ZipProbe.java                   # ZipFile + ZipInputStream 双模式可读性预检
└── docs/
    ├── USAGE.md                        # 面向终端用户的使用与排错指南
    ├── BUILD.md                        # 构建决策、验证数据与实现细节说明
    └── APK改造说明.md                   # 最初的需求分析与原型方案（历史设计稿归档）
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
<summary><b>Q1：为什么现在导入完不用再“补齐一次资源”了？</b></summary>

原版启动页快速校验（`V.m()`）会严格核对 `offline-resources/.prepared.json` 中每个文件的 `lastModified()` 毫秒时间戳及 3 个核心元数据文件的 SHA-256；而 ZIP 解压的时间戳精度仅为 2 秒，此前会导致原版误判未就绪。新版导入完成后会自动校验 2,626 个文件并用当前真实落盘时间戳原子写回 `.prepared.json`，再立即触发原版快速刷新，一步到位亮绿灯。

</details>

<details>
<summary><b>Q2：之前用旧版导入过 10 GB 资源，升级新版需要重导吗？</b></summary>

不需要。使用同一签名覆盖安装后，如果原版界面提示尚未就绪，只需点「资源准备」下方的 **「导入日志」→「清单校验」**，1 秒内即可自动核对并补齐 `.prepared.json` 索引，直接恢复就绪。

</details>

<details>
<summary><b>Q3：怎么确认 10 GB 资源真的全部导入进去了？</b></summary>

资源位于应用内部私有目录 `/data/data/com.pinkcore.tkfm.erolabt.offline.growth/files/offline-resources/`，未 Root 时文件管理器不可见（也**不要**去 `Android/data/` 下查看，那里是空的）。直接点 **「检查资源」** 或 **「导入日志」→「清单校验」** 即可核对，正常应显示全部 2,626 个文件通过。

</details>

<details>
<summary><b>Q4：为什么本仓库和 Releases 里没有 10 GB 的 <code>tkfm-resources.zip</code>？</b></summary>

GitHub Releases 单文件大小上限为 2 GB，且本仓库仅维护开源改造代码、构建脚本、文档与改造后的轻量 APK，不托管也不分发游戏本体约 10 GB 的离线资源包。请自行通过其他渠道获取资源包（若为 `.tar` 格式，可用本仓库 `scripts/tar2zip.py` 转为 store 模式 zip）。

</details>

<details>
<summary><b>Q5：可以在电脑 x86 安卓模拟器上安装吗？</b></summary>

不支持纯 x86 模拟器。原版 APK 仅内置 `arm64-v8a` 原生库，需真机或支持 ARM64 转译的环境。

</details>

---

## 开源协议与免责声明

- 本仓库中的原创源码与构建脚本采用 **[MIT License](LICENSE)** 开源。
- 本项目仅用于个人离线环境下的资源导入便利化，不修改游戏本体逻辑，不涉及任何付费破解或作弊功能。
- 原始 APK 与游戏资源的全部知识产权归原开发商与发行方所有，请勿用于任何商业分发或侵权用途。
