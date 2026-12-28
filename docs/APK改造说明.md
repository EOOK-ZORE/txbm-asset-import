# 天下布魔离线版 · 资源导入版 APK 改造说明（历史设计稿归档）

> **归档说明**：本文档保留最初的需求分析与原型方案记录。最新生产实现已升级为「原版 `LicenseActivity` 单界面直嵌 + `ZipFile` 秒级续传 / SAF 免权限选择 + `.prepared.json` 自动同步 + 最小补丁一键构建」，实际构建与使用请直接参考 [src/import/com/tkfm/tools/OfflineResourceBridge.java](../src/import/com/tkfm/tools/OfflineResourceBridge.java)、[docs/BUILD.md](BUILD.md) 和 [docs/USAGE.md](USAGE.md)。另：**约 10 GB 的离线资源包与原版 `base.apk` 不在本仓库及 Releases 中分发**。
>
> 原目标：把原版改造成「装好后在手机上点一个按钮，就能把网盘下载的 10G 资源导入进应用私有目录」的版本，全程不需要 root，不需要 adb。

---

## 0. 交付物

| 文件 | 说明 |
|---|---|
| `base.apk` | 原版安装包（手机端脚本已提取） |
| `tkfm-resources.tar` | 10G 离线资源，根目录是 `offline-resources/` |
| 本文档 | 操作步骤 |

最终产物：`tkfm-import.apk`

---

## 1. APK 现状（已确认）

| 项 | 值 |
|---|---|
| 包名 | `com.pinkcore.tkfm.erolabt.offline.growth` |
| versionName / Code | 1.5 / 194 |
| 加固 | AppGuard（`classes.dex` 是壳，`assets/39285EFA.dex`、`lib/arm64-v8a/lib39285EFA.so`） |
| dex | `classes.dex` ~ `classes4.dex`（`classes4.dex` 未加固，含 `com.pinkcore.tkfm.offline.*`） |
| debuggable | false（可改 true，已验证不影响启动） |
| allowBackup | false |
| 已声明的权限 | 含 `MANAGE_EXTERNAL_STORAGE` |
| 签名 | 自签 `CN=Local APK Build` |

**已验证**：把 `AndroidManifest.xml` 里 `debuggable` 由 0 改成 1、重新 zip + 重签 v1/v2 后，安装能正常启动。说明 AppGuard **不校验签名**，重签可行。

**未验证**：往 APK 里新增 dex 会不会被加固拦。所以建议先做第 5 节的“最小验证”。

**资源读取逻辑（native 硬编码，无法通过配置修改）**：

```
file://<dataDir>/offline-resources/bundle/85/beta/20261012113323/Android/<file>.bundle
```

`dataDir` = `/data/data/com.pinkcore.tkfm.erolabt.offline.growth/files`

所以资源必须落在 `files/offline-resources/` 下，且 `bundle/85/beta/.../Android/` 里的文件要和 `assets/offline/resource-pack/manifest.json` 的 `files[].path` 一一对应。

---

## 2. 环境准备（电脑）

- JDK 17
- Android SDK build-tools（`d8`、`zipalign`、`apksigner`）
- apktool 2.9+
- 7-Zip 或 `tar`（解 `tkfm-resources.tar`）

```bash
# macOS
brew install apktool openjdk@17
export ANDROID_HOME=~/Library/Android/sdk
# 或直接下 commandline-tools，sdkmanager "build-tools;34.0.0"
```

---

## 3. 资源包整理

手机端给出的 `tkfm-resources.tar` 结构：

```
offline-resources/
  bundle/85/beta/20261012113323/Android/*.bundle   (约 2602 个文件，10G)
  ...
```

电脑端转成 zip（**store 模式，不压缩**，快且省 CPU）：

```bash
tar -xf tkfm-resources.tar
zip -0 -r tkfm-resources.zip offline-resources
```

把 `tkfm-resources.zip` 上传网盘，手机上最终放在 **`/sdcard/Download/tkfm-resources.zip`**。

---

## 4. 改造方案：新增一个「导入资源」Activity

**思路**：不动任何原有 dex，新增一个 `classes5.dex`，里面只有一个 Activity，负责把 `/sdcard/Download/tkfm-resources.zip` 解压到 `getFilesDir()/offline-resources`。再在 manifest 里注册成桌面入口。

APK 自己的进程当然能写自己的私有目录，所以不需要 root / adb。

### 4.1 Java 源码

保存为 `src/com/tkfm/tools/ImportActivity.java`：

```java
package com.tkfm.tools;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class ImportActivity extends Activity {
    private TextView logView;
    private volatile boolean running = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);

        TextView tip = new TextView(this);
        tip.setTextSize(15);
        tip.setText("天下布魔 · 资源导入\n\n"
                + "1. 把 tkfm-resources.zip 放到 内部存储/Download/\n"
                + "2. 先点「授予所有文件访问权限」\n"
                + "3. 点「开始导入」，等它跑完（10G 约 10~30 分钟，别锁屏）");
        root.addView(tip);

        Button perm = new Button(this);
        perm.setText("授予所有文件访问权限");
        perm.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    startActivity(new Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                }
            }
        });
        root.addView(perm);

        Button start = new Button(this);
        start.setText("开始导入");
        start.setOnClickListener(v -> {
            if (!running) {
                running = true;
                new Thread(ImportActivity.this::doImport).start();
            } else {
                log("正在导入中…");
            }
        });
        root.addView(start);

        logView = new TextView(this);
        logView.setTextSize(12);
        ScrollView sc = new ScrollView(this);
        sc.addView(logView);
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private void log(String s) {
        runOnUiThread(() -> logView.append(s + "\n"));
    }

    private void doImport() {
        File zip = new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "tkfm-resources.zip");

        if (!zip.exists()) {
            log("找不到 " + zip.getAbsolutePath());
            running = false;
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            log("没有「所有文件访问」权限，请先点上面的授权按钮");
            running = false;
            return;
        }

        File filesDir = getFilesDir();
        File targetRoot = new File(filesDir, "offline-resources");

        // zip 根目录可能带 offline-resources/ 前缀，解压基准目录自适应
        File base = filesDir;
        long count = 0, bytes = 0;
        long t0 = System.currentTimeMillis();

        try (ZipInputStream zin = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip), 1 << 16))) {

            ZipEntry e;
            byte[] buf = new byte[1 << 16];

            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                if (name.contains("..")) {
                    log("跳过可疑路径: " + name);
                    continue;
                }
                File out = new File(base, name);

                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                out.getParentFile().mkdirs();

                try (BufferedOutputStream bos = new BufferedOutputStream(
                        new FileOutputStream(out), 1 << 16)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        bytes += n;
                    }
                }

                // 保留 zip 里的时间戳（可选）
                out.setLastModified(e.getTime());

                count++;
                if (count % 100 == 0) {
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    log(String.format("已导入 %d 个文件, %.2f GB, %d 秒",
                            count, bytes / 1073741824.0, sec));
                }
            }

            log("完成：" + count + " 个文件, "
                    + String.format("%.2f GB", bytes / 1073741824.0));
            log("现在可以回到游戏，点「检查资源」确认。");
        } catch (IOException ex) {
            log("失败: " + ex);
        } finally {
            running = false;
        }
    }
}
```

> 说明：zip 根如果是 `offline-resources/`，解到 `files/` 后就是 `files/offline-resources/...`，正好对。如果电脑端打成根是 `bundle/` 的 zip，需要把 `base` 改成 `targetRoot`。

### 4.2 编译成 classes5.dex

```bash
SDK=$ANDROID_HOME
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar

javac -source 8 -target 8 -bootclasspath "$AJ" -d out \
      src/com/tkfm/tools/ImportActivity.java

$BT/d8 --lib "$AJ" --min-api 24 --output outdex \
      out/com/tkfm/tools/*.class

mv outdex/classes.dex classes5.dex
```

### 4.3 改 manifest

用 apktool **跳过 dex 反编译**（重要，避免碰加固 dex）：

```bash
apktool d base.apk -o work --no-src
```

编辑 `work/AndroidManifest.xml`，在 `<application>` 内加一个 Activity：

```xml
<activity
    android:name="com.tkfm.tools.ImportActivity"
    android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"
    android:exported="true"
    android:label="天下布魔 导入资源"
    android:launchMode="singleTask"
    android:theme="@android:style/Theme.Material.Light">
    <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
    </intent-filter>
</activity>
```

建议顺带把 `android:debuggable` 保持 `false`（导入功能不需要它）。

回编译：

```bash
apktool b work -o step1.apk
```

### 4.4 塞入 classes5.dex + 对齐 + 签名

```bash
cp step1.apk step2.apk
zip -q step2.apk classes5.dex          # 追加新 dex

$BT/zipalign -p -f 4 step2.apk step3.apk

keytool -genkeypair -keystore tkfm.jks -alias tkfm \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass tkfm123 -keypass tkfm123 \
        -dname "CN=Local APK Build"

$BT/apksigner sign --ks tkfm.jks --ks-pass pass:tkfm123 \
        --key-pass pass:tkfm123 --v1-signing-enabled true \
        --v2-signing-enabled true --out tkfm-import.apk step3.apk

$BT/apksigner verify --print-certs tkfm-import.apk
```

产物 `tkfm-import.apk`。

---

## 5. 一定先做的最小验证

在写完整逻辑之前，**先用一个空 Activity 验证加固是否允许新增 dex**：

1. 把 `ImportActivity` 改成只有一行 `setContentView(new TextView(this))` 的 `TextView` 版本
2. 按 4.2~4.4 打包
3. 装到目标机，打开桌面上的新图标

| 结果 | 判断 |
|---|---|
| 能打开空白页 | 加固不拦新 dex，继续做完整版 |
| 一开就闪退 | 加固校验 dex 列表，此方案作废，回到 root 或 run-as 方案 |

---

## 6. 风险与回退

| 风险 | 说明 |
|---|---|
| AppGuard 校验 dex | 最大风险，见第 5 节先验证 |
| apktool 回编译破坏对齐 | 用 `zipalign` 后再签，`apksigner verify` 确认 |
| 10G 解压慢/发热 | 建议插电、别锁屏；代码里已做进度输出 |
| 存储空间 | 目标机至少需要 10G（zip）+ 10G（解压后）空间；可先删 zip 再进游戏 |
| 解压目录不对 | 进游戏后点「检查资源」，若仍提示缺失，检查 `files/offline-resources/bundle/85/beta/20261012113323/Android/` 是否存在 bundle 文件 |

回退：保留原 `base.apk`，随时重装原版即可（但会清数据）。

---

## 7. 验收清单

- [ ] 装 `tkfm-import.apk`，桌面出现「天下布魔 导入资源」
- [ ] 打开后授权「所有文件访问」
- [ ] 把 `tkfm-resources.zip` 放 `Download/`，点「开始导入」
- [ ] 进度到完成，无异常
- [ ] 打开游戏 → 启动页「检查资源」显示完整
- [ ] 「进入游戏」能进，存档正常

---

## 8. 附：资源清单核对

`assets/offline/resource-pack/manifest.json` 的字段：

```json
{
  "asset_path": "bundle/85/beta/20261012113323/Android",
  "complete": false,
  "expected_bundles": 2602,
  "files": [ {"path": "...", "sha256": "...", "size": 5979565}, ... ]
}
```

导入完成后可以用脚本核对文件数是否为 2602、sha256 是否一致。
