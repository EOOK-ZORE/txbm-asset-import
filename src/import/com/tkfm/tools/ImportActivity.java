package com.tkfm.tools;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.Settings;
import android.view.ViewGroup;
import android.view.WindowManager;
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

/**
 * 资源导入 Activity：把 /sdcard/Download/tkfm-resources.zip 解压到
 * getFilesDir()/offline-resources/，供游戏 native 层读取。
 *
 * 设计要点：
 *  1. 兼容 zip 根目录带 / 不带 offline-resources/ 前缀两种打包方式
 *  2. 支持断点续传（跳过已存在且大小一致的文件），10G 中断后不用重来
 *  3. 只写本应用私有目录，不需要 root / adb
 */
public class ImportActivity extends Activity {

    private static final long GB = 1073741824L;
    private static final long MB = 1048576L;

    private TextView logView;
    private Button startBtn;
    private volatile boolean running = false;
    private volatile long doneBytes = 0;
    private volatile String currentFile = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 10G 解压耗时长，避免锁屏中断
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 60, 40, 40);

        TextView tip = new TextView(this);
        tip.setTextSize(15);
        tip.setText("天下布魔 · 资源导入\n\n"
                + "1. 把 tkfm-resources.zip 放到 内部存储/Download/\n"
                + "2. 点「授予所有文件访问权限」并在系统页面里允许\n"
                + "3. 点「开始导入」\n\n"
                + "10G 约需 10~30 分钟。请插上充电器、不要锁屏。\n"
                + "中途失败可直接再点一次，已导入的文件会跳过。");
        root.addView(tip);

        Button perm = new Button(this);
        perm.setText("授予所有文件访问权限");
        perm.setOnClickListener(v -> openAllFilesSettings());
        root.addView(perm);

        startBtn = new Button(this);
        startBtn.setText("开始导入");
        startBtn.setOnClickListener(v -> {
            if (!running) {
                running = true;
                startBtn.setEnabled(false);
                new Thread(this::doImport, "tkfm-import").start();
            } else {
                log("正在导入中，请稍候…");
            }
        });
        root.addView(startBtn);

        logView = new TextView(this);
        logView.setTextSize(12);

        ScrollView sc = new ScrollView(this);
        sc.addView(logView);
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        // 启动时先报告一下环境情况
        log("程序目录: " + getFilesDir().getAbsolutePath());
        log("Android API: " + Build.VERSION.SDK_INT);
        File zip = findZip();
        if (zip != null) {
            log("发现资源包: " + zip.getAbsolutePath()
                    + " (" + String.format("%.2f GB", zip.length() / (double) GB) + ")");
        } else {
            log("未找到资源包，请把它放到 Download/tkfm-resources.zip");
        }
    }

    private void openAllFilesSettings() {
        if (Build.VERSION.SDK_INT < 30) {
            log("Android 10 及以下无需此权限，直接开始导入即可");
            return;
        }
        try {
            startActivity(new Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception e2) {
                log("无法打开权限页面: " + e2);
            }
        }
    }

    private void log(String s) {
        runOnUiThread(() -> {
            logView.append(s + "\n");
            // 自动滚到底
            if (logView.getParent() instanceof ScrollView) {
                final ScrollView sv = (ScrollView) logView.getParent();
                sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
            }
        });
    }

    /** 依次尝试几个常见位置，找到就用 */
    private File findZip() {
        String[] names = {"tkfm-resources.zip", "tkfm_resources.zip", "tkfm-resources.zip.part"};
        File[] dirs;
        if (Build.VERSION.SDK_INT >= 29) {
            dirs = new File[]{
                    new File("/sdcard/Download"),
                    new File("/storage/emulated/0/Download"),
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    new File("/sdcard")
            };
        } else {
            dirs = new File[]{
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    new File("/sdcard/Download"),
                    new File("/sdcard")
            };
        }
        for (File d : dirs) {
            if (d == null) continue;
            for (String n : names) {
                File f = new File(d, n);
                if (f.isFile() && f.length() > 0) return f;
            }
        }
        return null;
    }

    private void doImport() {
        try {
            importInternal();
        } catch (Throwable t) {
            log("异常终止: " + t);
        } finally {
            running = false;
            runOnUiThread(() -> startBtn.setEnabled(true));
        }
    }

    private void importInternal() {
        File zip = findZip();
        if (zip == null) {
            log("找不到 tkfm-resources.zip，请确认放在 内部存储/Download/");
            return;
        }

        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            log("缺少「所有文件访问」权限，请先点上面的授权按钮");
            return;
        }

        File filesDir = getFilesDir();
        File targetRoot = new File(filesDir, "offline-resources");
        if (!targetRoot.exists()) targetRoot.mkdirs();

        // 空间检查
        long free = 0;
        try {
            StatFs sf = new StatFs(filesDir.getAbsolutePath());
            free = sf.getAvailableBytes();
        } catch (Throwable ignored) {
        }
        log(String.format("可用空间 %.2f GB，资源包 %.2f GB",
                free / (double) GB, zip.length() / (double) GB));
        if (free > 0 && free < zip.length()) {
            log("警告：剩余空间可能不足（解压后约需 " + String.format("%.1f GB", zip.length() / (double) GB) + "）");
        }

        long t0 = System.currentTimeMillis();
        long count = 0, skipped = 0, failed = 0, totalBytes = 0;
        long entryCount = 0;

        ZipInputStream zin = null;
        try {
            zin = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 1 << 20));
            ZipEntry e;
            byte[] buf = new byte[1 << 20];

            while ((e = zin.getNextEntry()) != null) {
                entryCount++;
                String name = e.getName().replace('\\', '/');

                if (name.startsWith("/") || name.contains("..")) {
                    log("跳过可疑路径: " + name);
                    failed++;
                    continue;
                }
                if (e.isDirectory()) {
                    continue;
                }

                // 兼容根目录是否带 offline-resources/ 前缀
                File out;
                if (name.startsWith("offline-resources/")) {
                    out = new File(filesDir, name);
                } else {
                    out = new File(targetRoot, name);
                }

                long size = e.getSize();
                if (out.isFile() && size > 0 && out.length() == size) {
                    skipped++;
                    totalBytes += size;
                    count++;
                    continue;
                }

                File parent = out.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    log("无法创建目录: " + parent.getAbsolutePath());
                    failed++;
                    continue;
                }

                currentFile = name;
                try (BufferedOutputStream bos =
                             new BufferedOutputStream(new FileOutputStream(out), 1 << 20)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        doneBytes += n;
                        totalBytes += n;
                    }
                } catch (IOException ioe) {
                    failed++;
                    log("写入失败: " + name + " — " + ioe.getMessage());
                    continue;
                }

                if (e.getTime() > 0) out.setLastModified(e.getTime());
                count++;

                long elapsed = (System.currentTimeMillis() - t0) / 1000;
                if (count % 100 == 0) {
                    log(String.format("[%d] %.2f GB  %d 秒  跳过 %d  失败 %d",
                            count, totalBytes / (double) GB, elapsed, skipped, failed));
                }
            }

            long sec = (System.currentTimeMillis() - t0) / 1000;
            log("────────── 完成 ──────────");
            log(String.format("处理 %d 个文件，%.2f GB，用时 %d 分 %d 秒",
                    count, totalBytes / (double) GB, sec / 60, sec % 60));
            if (skipped > 0) log("其中跳过已存在文件 " + skipped + " 个");
            if (failed > 0) log("失败 " + failed + " 个（可再点一次重试）");
            log("现在可以回到桌面打开游戏，点「检查资源」确认。");

            // 写完成标记，方便排查
            try {
                File marker = new File(targetRoot, ".import-done");
                FileOutputStream fos = new FileOutputStream(marker);
                fos.write((count + " files, " + totalBytes + " bytes\n").getBytes("UTF-8"));
                fos.close();
            } catch (Throwable ignored) {
            }

        } catch (Throwable t) {
            log("失败: " + t);
        } finally {
            if (zin != null) {
                try { zin.close(); } catch (Throwable ignored) { }
            }
        }
    }
}
