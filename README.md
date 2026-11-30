# 天下布魔 · 离线版 APK 资源导入改造

把《天下布魔》离线版（v1.5，对应官方 2.3.0-erolabs）改造为**装好即可在手机上自助导入 10G 离线资源**的版本：不需要 root，不需要 adb，不需要连电脑。

原版游戏的资源读取路径在 native 层硬编码为应用私有目录，因此原版装好后资源是空的、无法自行补齐。本项目在原始 APK 上追加一个解压用 Activity，让应用自己把网盘下载的资源包解压进私有目录。

> 本仓库只存放**源码、脚本与文档**。约 10 GB 的资源包与 363 MB 的安装包不进入 git 历史，安装包通过 [Releases](../../releases) 分发。

---

## 实现思路

不动任何原有 dex，而是在原始 APK 上做两处改动：

| 改动 | 内容 |
|---|---|
| 替换 `AndroidManifest.xml` | 用 apktool 编出的二进制版本，注册一个新的 launcher Activity |
| 新增 `classes5.dex` | 只有一个 `ImportActivity`，负责把 zip 解压到 `getFilesDir()/offline-resources/` |

其余所有条目——`classes.dex` ~ `classes4.dex`、`resources.arsc`、全部 `res/`、`assets/`、`lib/`、加固壳文件——**字节级保持原样**，然后重新 zipalign + 签名。

这一点很关键：`apktool b` 默认会重新编译 `resources.arsc` 和所有资源，那会引入未经验证的风险。本项目改为只从 apktool 产物中取出 `AndroidManifest.xml`，其余沿用原始 APK 的字节，因此改动面被压到最小。

APK 自己的进程当然有权限写自己的私有目录，所以整个导入过程无需 root / adb。

---

## 目录结构

```
.
├── README.md
├── docs/
│   ├── USAGE.md          # 面向使用者的安装与导入步骤
│   ├── BUILD.md          # 构建、校验过程与关键决策记录
│   └── APK改造说明.md     # 最初的需求与技术方案
├── src/
│   ├── probe/            # 最小验证 Activity（确认加固不拦截新增 dex）
│   └── import/           # 资源导入 Activity
└── scripts/
    ├── build_manifest_patch.ps1   # 核心：替换 manifest + 追加 dex + 对齐 + 签名
    ├── verify_apk.ps1             # 全量条目哈希比对（证明只改了该改的）
    ├── verify_resources.py        # 资源包 sha256 全量校验
    ├── tar2zip.py                 # 资源包 tar → store 模式 zip
    └── ZipProbe.java              # 用 ZipInputStream 预验 zip 可解压性
```

---

## 快速开始

使用者的完整步骤见 [docs/USAGE.md](docs/USAGE.md)，简要流程：

1. 卸载原版（签名不同，无法覆盖安装）
2. 安装 release 中的 `tkfm-import.apk`
3. 把 `tkfm-resources.zip` 放到手机 `内部存储/Download/`
4. 打开桌面上的**「天下布魔 导入资源」**（与游戏是同一个应用的两个入口）
5. 授予「所有文件访问权限」→ 点「开始导入」→ 等待 10~30 分钟
6. 回到游戏点「检查资源」

⚠️ 两个桌面图标属于**同一个应用**，卸载任意一个都会连游戏和已导入资源一起删除。

---

## 构建

需要 JDK 17、Android SDK build-tools 34、apktool 2.9+。

```bash
# 1. 反编译（跳过 dex，避免碰加固壳）
apktool d base.apk -o work --no-src -f

# 2. 编译 Activity 为 classes5.dex
javac -encoding UTF-8 -source 8 -target 8 -classpath android.jar \
      -d out_import src/import/com/tkfm/tools/ImportActivity.java
d8 --lib android.jar --min-api 26 --output dex_import \
      out_import/com/tkfm/tools/ImportActivity.class

# 3. 注入 manifest 后回编译，只取其中的 AndroidManifest.xml
apktool b work_import -o step1.apk

# 4. 替换 manifest + 追加 classes5.dex + 对齐 + 签名
./scripts/build_manifest_patch.ps1 -Variant import

# 5. 校验
./scripts/verify_apk.ps1
```

> 构建必须在**纯 ASCII 路径**下进行。中文路径会让 `javac` / `d8` 的命令行参数编码错乱，踩过坑。

完整的校验数据与踩坑记录见 [docs/BUILD.md](docs/BUILD.md)。

---

## 关键结论

- 加固方案是 AppGuard，但**不校验签名、不拦截新增 dex**，因此重签与追加 dex 均可行
- 原版 `resources.arsc` 与 `res/` 在改造后**哈希完全未变**，包内只有 `AndroidManifest.xml` 一份文件内容被替换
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

## 免责声明

本项目仅用于个人离线环境的资源导入便利化，不修改游戏内容、不涉及付费破解逻辑。原始 APK 与游戏资源版权归原厂所有，请勿用于商业分发。
