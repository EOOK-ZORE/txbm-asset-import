package com.tkfm.tools;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.database.Cursor;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * 单桌面图标智能入口 & 资源导入 Activity：
 *  - 资源已就绪时，从桌面点击图标直接无感拉起游戏本体 (LicenseActivity) 并退出自身；
 *  - 资源未就绪、或用户长按桌面图标选择「导入 / 校验资源」快捷方式时，进入导入管理界面。
 *
 * 设计要点：
 *  1. 单桌面图标（沿用原游戏图标与名称）+ Android 7.1+ 动态长按快捷方式（ShortcutManager）
 *  2. 双模式读取：
 *     - 本地 File 路径优先走 ZipFile 随机访问：可提前获知总量、秒级跳过已存在文件（零无效 IO）
 *     - 支持系统文件选择器（SAF）直接选中任意位置的 zip：免「所有文件访问」权限，兼容 Android 7 ~ 15+
 *  3. 原子写盘：先写同目录 .tmp 再 renameTo 目标文件，杜绝中途崩溃留下残缺文件
 *  4. 严格 Zip Slip 规范路径校验，且不误伤文件名中合法包含 ".." 的条目
 *  5. 进程级防并发锁 + PARTIAL_WAKE_LOCK + 屏幕常亮，降低长时间解压中断风险
 *  6. 完整闭环：实时进度条/速率/ETA、支持取消、按 .source-manifest.json 快速校验、
 *     一键启动游戏、可选删除资源包释放空间
 */
public class ImportActivity extends Activity {

    public static final String ACTION_MANAGE_RESOURCES = "com.tkfm.tools.action.MANAGE_RESOURCES";
    public static final String EXTRA_FORCE_MANAGER = "com.tkfm.tools.FORCE_MANAGER";

    private static final String GAME_ENTRY_CLASS = "com.pinkcore.tkfm.offline.LicenseActivity";
    private static final String SHORTCUT_ID_MANAGE = "tkfm_manage_resources";
    private static final int LEGACY_READY_MIN_BUNDLES = 2500;

    private static final long GB = 1073741824L;
    private static final long MB = 1048576L;
    private static final int IO_BUF_SIZE = 1 << 20; // 1 MB
    private static final int REQ_PICK_ZIP = 1001;
    private static final int REQ_READ_PERM = 1002;
    private static final int MAX_LOG_CHARS = 32768;

    /** 进程级锁：防止配置变更或重复唤起导致双线程并发写盘 */
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile boolean cancelRequested = false;

    private boolean uiInitialized = false;
    private TextView statusView;
    private TextView progressText;
    private ProgressBar progressBar;
    private TextView logView;
    private Button permBtn;
    private Button pickBtn;
    private Button startBtn;
    private Button verifyBtn;
    private Button launchBtn;
    private Button deleteZipBtn;

    private volatile File detectedZip = null;
    private volatile Uri pickedUri = null;
    private volatile String pickedDisplayName = null;
    private volatile long pickedSize = -1L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 注册长按桌面图标快捷方式（Android 7.1+），随时可重新进入导入/校验界面
        registerManageShortcut();

        // 若不是从快捷方式强制进入、且未在导入中、且资源已完整就绪，直接无感秒进游戏
        if (!isForceManagerIntent(getIntent()) && !RUNNING.get() && isResourcesReady()) {
            if (launchGameInternal(true)) {
                finish();
                overridePendingTransition(0, 0);
                return;
            }
        }

        initManagerUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!uiInitialized) {
            initManagerUi();
        } else {
            refreshEnvironmentStatus();
        }
    }

    private boolean isForceManagerIntent(Intent intent) {
        if (intent == null) return false;
        return ACTION_MANAGE_RESOURCES.equals(intent.getAction())
                || intent.getBooleanExtra(EXTRA_FORCE_MANAGER, false);
    }

    private void registerManageShortcut() {
        if (Build.VERSION.SDK_INT < 25) return;
        try {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm == null) return;
            Intent manageIntent = new Intent(this, ImportActivity.class);
            manageIntent.setAction(ACTION_MANAGE_RESOURCES);
            manageIntent.putExtra(EXTRA_FORCE_MANAGER, true);

            ShortcutInfo.Builder builder = new ShortcutInfo.Builder(this, SHORTCUT_ID_MANAGE)
                    .setShortLabel("导入 / 校验资源")
                    .setLongLabel("天下布魔 · 资源导入与校验")
                    .setIntent(manageIntent);
            int appIconRes = getApplicationInfo().icon;
            if (appIconRes != 0) {
                builder.setIcon(Icon.createWithResource(this, appIconRes));
            }
            sm.setDynamicShortcuts(Collections.singletonList(builder.build()));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 毫秒级判断离线资源是否已就绪（供单图标冷启动自动路由使用）：
     *  1. 存在完整导入标记 .import-done（且不含非零 failed）并存在 .source-manifest.json
     *  2. 兼容老版本或手动导入：bundle 目录下已有 >= 2500 个文件，自动补写标记并放行
     */
    private boolean isResourcesReady() {
        File targetRoot = new File(getFilesDir(), "offline-resources");
        if (!targetRoot.isDirectory()) return false;

        File manifest = new File(targetRoot, ".source-manifest.json");
        File marker = new File(targetRoot, ".import-done");
        if (marker.isFile() && manifest.isFile()) {
            try {
                String content = new String(readAllBytes(marker), StandardCharsets.UTF_8);
                if (!content.contains("failed=") || content.contains("failed=0")) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }

        // 兼容旧版或 adb 迁入且尚未写入新版标记的情况
        File androidBundles = new File(targetRoot, "bundle/85/beta/20261012113323/Android");
        String[] list = androidBundles.list();
        if (list != null && list.length >= LEGACY_READY_MIN_BUNDLES) {
            writeImportDoneMarker(targetRoot, list.length, 0L, 0L);
            return true;
        }
        return false;
    }

    private void initManagerUi() {
        uiInitialized = true;
        // 10G 解压耗时长，保持屏幕常亮
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(36, 48, 36, 36);

        TextView tip = new TextView(this);
        tip.setTextSize(14);
        tip.setText("天下布魔 · 资源导入\n\n"
                + "方式 A（推荐，免权限）：点「选择资源包」直接选中 tkfm-resources.zip → 点「开始导入」\n"
                + "方式 B（自动查找）：把 tkfm-resources.zip 放到 内部存储/Download/ → 授予存储权限 → 点「开始导入」\n\n"
                + "导入完成后，下次点桌面游戏图标将直接进入游戏；长按游戏图标可随时再次打开本页面。");
        root.addView(tip);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setPadding(0, 16, 0, 12);
        root.addView(statusView);

        // 操作按钮行 1：选择文件 + 授权
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        pickBtn = new Button(this);
        pickBtn.setText("选择资源包");
        pickBtn.setOnClickListener(v -> openDocumentPicker());
        row1.addView(pickBtn, half);

        permBtn = new Button(this);
        permBtn.setText(Build.VERSION.SDK_INT >= 30 ? "授予所有文件权限" : "授予存储权限");
        permBtn.setOnClickListener(v -> requestStoragePermission());
        row1.addView(permBtn, half);
        root.addView(row1);

        // 操作按钮行 2：开始/停止导入 + 校验完整性
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);

        startBtn = new Button(this);
        startBtn.setText("开始导入");
        startBtn.setOnClickListener(v -> onStartOrCancelClicked());
        row2.addView(startBtn, half);

        verifyBtn = new Button(this);
        verifyBtn.setText("校验已导入资源");
        verifyBtn.setOnClickListener(v -> {
            if (RUNNING.get()) {
                log("正在导入中，请等待完成或停止后再校验");
                return;
            }
            new Thread(this::doVerifyOnly, "tkfm-verify").start();
        });
        row2.addView(verifyBtn, half);
        root.addView(row2);

        // 操作按钮行 3：启动游戏 + 删除资源包
        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);

        launchBtn = new Button(this);
        launchBtn.setText("启动游戏");
        launchBtn.setOnClickListener(v -> launchGame());
        row3.addView(launchBtn, half);

        deleteZipBtn = new Button(this);
        deleteZipBtn.setText("删除本地 zip");
        deleteZipBtn.setEnabled(false);
        deleteZipBtn.setOnClickListener(v -> confirmDeleteZip());
        row3.addView(deleteZipBtn, half);
        root.addView(row3);

        // 进度条与实时摘要
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.topMargin = 16;
        root.addView(progressBar, pbLp);

        progressText = new TextView(this);
        progressText.setTextSize(12);
        progressText.setText("就绪");
        progressText.setPadding(0, 6, 0, 10);
        root.addView(progressText);

        // 日志区
        logView = new TextView(this);
        logView.setTextSize(12);

        ScrollView sc = new ScrollView(this);
        sc.addView(logView);
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        log("程序私有目录: " + getFilesDir().getAbsolutePath());
        log("Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        if (isResourcesReady()) {
            log("当前离线资源已就绪，可点「校验已导入资源」核对，或点「启动游戏」直接进入。");
        }
        refreshEnvironmentStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (uiInitialized) {
            refreshEnvironmentStatus();
        }
    }

    private void refreshEnvironmentStatus() {
        if (!uiInitialized) return;
        boolean hasPerm = hasStorageReadPermission();
        File autoZip = findZip();
        detectedZip = autoZip;
        File partialZip = (autoZip == null) ? findPartialZip() : null;

        StringBuilder sb = new StringBuilder();
        sb.append("存储权限: ").append(hasPerm ? "已授予" : "未授予（用「选择资源包」可免权限）").append("\n");

        if (pickedUri != null) {
            String sizeStr = pickedSize > 0
                    ? String.format(Locale.US, " (%.2f GB)", pickedSize / (double) GB)
                    : "";
            sb.append("当前已选: ").append(pickedDisplayName != null ? pickedDisplayName : pickedUri.toString())
                    .append(sizeStr);
        } else if (autoZip != null) {
            sb.append("自动发现: ").append(autoZip.getAbsolutePath())
                    .append(String.format(Locale.US, " (%.2f GB)", autoZip.length() / (double) GB));
        } else if (partialZip != null) {
            sb.append("发现未下完文件: ").append(partialZip.getName())
                    .append("（请等待下载完成后再导入）");
        } else {
            sb.append("资源包: 未选择，也未在 Download/ 下找到 tkfm-resources.zip");
        }

        final String statusStr = sb.toString();
        final boolean canDelete = (!RUNNING.get() && autoZip != null && autoZip.canWrite());
        runOnUiThread(() -> {
            statusView.setText(statusStr);
            permBtn.setText(hasPerm ? "存储权限已授予" : (Build.VERSION.SDK_INT >= 30 ? "授予所有文件权限" : "授予存储权限"));
            deleteZipBtn.setEnabled(canDelete);
            updateActionButtons(RUNNING.get());
        });
    }

    private void updateActionButtons(boolean isRunning) {
        if (!uiInitialized) return;
        startBtn.setText(isRunning ? "停止导入" : "开始导入");
        pickBtn.setEnabled(!isRunning);
        permBtn.setEnabled(!isRunning);
        verifyBtn.setEnabled(!isRunning);
        if (isRunning) {
            deleteZipBtn.setEnabled(false);
        }
    }

    private boolean hasStorageReadPermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                log("「所有文件访问」权限已授予");
                refreshEnvironmentStatus();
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
                    log("无法打开权限页面: " + e2 + "，请改用「选择资源包」按钮");
                }
            }
        } else {
            if (hasStorageReadPermission()) {
                log("存储读取权限已授予");
                if (Build.VERSION.SDK_INT == 29) {
                    log("提示：Android 10 若自动读取受限，可直接点「选择资源包」手动选中 zip");
                }
                refreshEnvironmentStatus();
                return;
            }
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_READ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_READ_PERM) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            log(granted ? "已获得存储读取权限" : "未授予存储读取权限，你仍可直接点「选择资源包」导入");
            refreshEnvironmentStatus();
        }
    }

    private void openDocumentPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
                "*/*"
        });
        try {
            startActivityForResult(intent, REQ_PICK_ZIP);
        } catch (Exception e) {
            log("无法打开系统文件选择器: " + e);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_ZIP && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {
            }
            pickedUri = uri;
            queryPickedUriMeta(uri);
            log("已选择资源包: " + (pickedDisplayName != null ? pickedDisplayName : uri.toString())
                    + (pickedSize > 0 ? String.format(Locale.US, " (%.2f GB)", pickedSize / (double) GB) : ""));
            refreshEnvironmentStatus();
        }
    }

    private void queryPickedUriMeta(Uri uri) {
        pickedDisplayName = null;
        pickedSize = -1L;
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(
                    uri,
                    new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0) pickedDisplayName = cursor.getString(nameIdx);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) pickedSize = cursor.getLong(sizeIdx);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 若 SAF 选中的是外部主存储文件且进程具备直读权限，尝试还原为本地 File
     * 以便走更快的 ZipFile 随机访问与秒级续传。
     */
    private File tryResolveLocalFile(Uri uri) {
        if (uri == null) return null;
        try {
            if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
                File f = new File(uri.getPath());
                if (f.isFile() && f.canRead()) return f;
            }
            if ("com.android.externalstorage.documents".equals(uri.getAuthority())) {
                String docId = DocumentsContract.getDocumentId(uri);
                if (docId != null && docId.startsWith("primary:")) {
                    String rel = docId.substring("primary:".length());
                    File f = new File(Environment.getExternalStorageDirectory(), rel);
                    if (f.isFile() && f.canRead()) return f;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void onStartOrCancelClicked() {
        if (RUNNING.get()) {
            cancelRequested = true;
            log("正在安全停止导入，请稍候…");
            startBtn.setEnabled(false);
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            log("已有导入任务正在运行，请稍候…");
            return;
        }
        cancelRequested = false;
        updateActionButtons(true);
        new Thread(this::doImport, "tkfm-import").start();
    }

    private void log(String s) {
        if (!uiInitialized) return;
        runOnUiThread(() -> {
            if (logView.length() > MAX_LOG_CHARS) {
                CharSequence cur = logView.getText();
                logView.setText(cur.subSequence(cur.length() / 2, cur.length()));
            }
            logView.append(s + "\n");
            if (logView.getParent() instanceof ScrollView) {
                final ScrollView sv = (ScrollView) logView.getParent();
                sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
            }
        });
    }

    private void updateProgressUi(long doneBytes, long totalBytes, long processedFiles,
                                  long totalFiles, long writtenBytes, long elapsedMs) {
        if (!uiInitialized) return;
        final int promille;
        if (totalBytes > 0) {
            long p = (doneBytes * 1000L) / totalBytes;
            promille = (int) Math.max(0, Math.min(1000, p));
        } else {
            promille = 0;
        }
        double speedMBs = elapsedMs > 500 ? (writtenBytes / (double) MB) / (elapsedMs / 1000.0) : 0.0;
        String etaStr = "";
        if (totalBytes > 0 && doneBytes < totalBytes && speedMBs > 0.1) {
            long remainSec = (long) (((totalBytes - doneBytes) / (double) MB) / speedMBs);
            etaStr = String.format(Locale.US, " | 约剩 %d分%02d秒", remainSec / 60, remainSec % 60);
        }
        final String text;
        if (totalBytes > 0 && totalFiles > 0) {
            text = String.format(Locale.US, "%.1f%%  (%.2f / %.2f GB)  %d/%d 文件  %.1f MB/s%s",
                    promille / 10.0, doneBytes / (double) GB, totalBytes / (double) GB,
                    processedFiles, totalFiles, speedMBs, etaStr);
        } else if (totalBytes > 0) {
            text = String.format(Locale.US, "%.1f%%  (%.2f / %.2f GB)  %d 文件  %.1f MB/s%s",
                    promille / 10.0, doneBytes / (double) GB, totalBytes / (double) GB,
                    processedFiles, speedMBs, etaStr);
        } else {
            text = String.format(Locale.US, "已处理 %.2f GB  %d 文件  %.1f MB/s",
                    doneBytes / (double) GB, processedFiles, speedMBs);
        }
        runOnUiThread(() -> {
            progressBar.setIndeterminate(totalBytes <= 0);
            if (totalBytes > 0) progressBar.setProgress(promille);
            progressText.setText(text);
        });
    }

    private File[] candidateDownloadDirs() {
        List<File> list = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            list.add(new File("/sdcard/Download"));
            list.add(new File("/storage/emulated/0/Download"));
            list.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
            list.add(new File("/sdcard"));
        } else {
            list.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
            list.add(new File("/sdcard/Download"));
            list.add(new File("/sdcard"));
        }
        return list.toArray(new File[0]);
    }

    /** 查找已下载完成的资源包（刻意忽略 .part 未完成临时文件） */
    private File findZip() {
        String[] names = {"tkfm-resources.zip", "tkfm_resources.zip"};
        for (File d : candidateDownloadDirs()) {
            if (d == null) continue;
            for (String n : names) {
                File f = new File(d, n);
                if (f.isFile() && f.length() > 0) return f;
            }
        }
        return null;
    }

    private File findPartialZip() {
        String[] names = {"tkfm-resources.zip.part", "tkfm_resources.zip.part"};
        for (File d : candidateDownloadDirs()) {
            if (d == null) continue;
            for (String n : names) {
                File f = new File(d, n);
                if (f.isFile() && f.length() > 0) return f;
            }
        }
        return null;
    }

    private void doImport() {
        PowerManager.WakeLock wakeLock = null;
        try {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tkfm:AssetImport");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(2L * 60L * 60L * 1000L); // 最长 2 小时保护
                }
            } catch (Throwable ignored) {
            }
            importInternal();
        } catch (Throwable t) {
            log("异常终止: " + t);
        } finally {
            if (wakeLock != null && wakeLock.isHeld()) {
                try { wakeLock.release(); } catch (Throwable ignored) { }
            }
            RUNNING.set(false);
            cancelRequested = false;
            runOnUiThread(() -> {
                if (uiInitialized) {
                    startBtn.setEnabled(true);
                    updateActionButtons(false);
                }
            });
            refreshEnvironmentStatus();
        }
    }

    private void importInternal() {
        Uri uri = pickedUri;
        File localZip = null;
        if (uri != null) {
            localZip = tryResolveLocalFile(uri);
        } else {
            localZip = findZip();
        }

        if (uri == null && localZip == null) {
            File partial = findPartialZip();
            if (partial != null) {
                log("检测到未下载完成的文件: " + partial.getAbsolutePath() + "，请等待下载完毕后再导入");
            } else {
                log("未找到 tkfm-resources.zip，请点击「选择资源包」手动选择，或放到 内部存储/Download/");
            }
            return;
        }

        // 若未用 SAF，而仅靠自动路径查找，需先确保有存储权限
        if (uri == null && !hasStorageReadPermission()) {
            log("缺少存储访问权限：请点「授予权限」，或直接点「选择资源包」免权限导入");
            return;
        }

        File filesDir = getFilesDir();
        File targetRoot = new File(filesDir, "offline-resources");
        if (!targetRoot.exists() && !targetRoot.mkdirs()) {
            log("无法创建目标目录: " + targetRoot.getAbsolutePath());
            return;
        }

        String canonicalFilesPrefix;
        String canonicalTargetPrefix;
        try {
            canonicalFilesPrefix = filesDir.getCanonicalPath() + File.separator;
            canonicalTargetPrefix = targetRoot.getCanonicalPath() + File.separator;
        } catch (IOException e) {
            log("无法解析目标目录规范路径: " + e.getMessage());
            return;
        }

        long expectedZipSize = (localZip != null) ? localZip.length() : pickedSize;
        checkFreeSpace(filesDir, expectedZipSize);

        ImportStats stats;
        if (localZip != null && localZip.canRead()) {
            log("使用高速随机读取模式 (ZipFile): " + localZip.getAbsolutePath());
            stats = importViaZipFile(localZip, filesDir, targetRoot, canonicalFilesPrefix, canonicalTargetPrefix);
        } else if (uri != null) {
            log("使用系统文件选择器流式模式 (SAF): " + (pickedDisplayName != null ? pickedDisplayName : uri));
            stats = importViaUriStream(uri, expectedZipSize, filesDir, targetRoot,
                    canonicalFilesPrefix, canonicalTargetPrefix);
        } else {
            log("无法读取资源包（可能受系统分区存储限制），请点击「选择资源包」直接选中文件");
            return;
        }

        if (stats == null) return;

        long sec = (System.currentTimeMillis() - stats.startMs) / 1000;
        if (stats.cancelled) {
            log("────────── 已停止 ──────────");
            log(String.format(Locale.US, "已处理 %d 个文件（跳过 %d，失败 %d），用时 %d 分 %d 秒；下次可直接续传",
                    stats.processed, stats.skipped, stats.failed, sec / 60, sec % 60));
            return;
        }

        log("────────── 导入完成 ──────────");
        log(String.format(Locale.US, "共处理 %d 个文件，%.2f GB，用时 %d 分 %d 秒",
                stats.processed, stats.doneBytes / (double) GB, sec / 60, sec % 60));
        if (stats.skipped > 0) log("其中秒跳已存在文件 " + stats.skipped + " 个");
        if (stats.failed > 0) log("失败 " + stats.failed + " 个（可直接再点「开始导入」重试）");

        runOnUiThread(() -> {
            progressBar.setIndeterminate(false);
            progressBar.setProgress(1000);
            progressText.setText(String.format(Locale.US, "已完成 %d 个文件 (%.2f GB)",
                    stats.processed, stats.doneBytes / (double) GB));
        });

        // 导入结束后自动做一次基于 .source-manifest.json 的快速完整性校验
        boolean verified = verifyAgainstManifest(targetRoot);
        if (verified && stats.failed == 0) {
            // 仅在全部无失败且校验通过后写入完成标记，下次点桌面图标直接秒进游戏
            writeImportDoneMarker(targetRoot, stats.processed, stats.doneBytes, 0L);
            log("资源已就绪！点击「启动游戏」即可进入，下次点桌面图标将直接进游戏（长按图标可再进本页）。");
            log("确认游戏正常后，可点击「删除本地 zip」释放 10 GB 空间。");
        } else {
            log("建议检查上方日志；若存在缺失，可再次点击「开始导入」补齐。");
        }
    }

    private void writeImportDoneMarker(File targetRoot, long processed, long doneBytes, long failed) {
        File marker = new File(targetRoot, ".import-done");
        try (FileOutputStream fos = new FileOutputStream(marker)) {
            String info = processed + " files, " + doneBytes + " bytes, failed=" + failed + "\n";
            fos.write(info.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private void checkFreeSpace(File filesDir, long expectedZipSize) {
        long free = 0;
        try {
            StatFs sf = new StatFs(filesDir.getAbsolutePath());
            free = sf.getAvailableBytes();
        } catch (Throwable ignored) {
        }
        if (expectedZipSize > 0) {
            log(String.format(Locale.US, "可用空间 %.2f GB，资源包 %.2f GB",
                    free / (double) GB, expectedZipSize / (double) GB));
            if (free > 0 && free < expectedZipSize) {
                log("警告：剩余空间可能不足（若为首次完整导入约需 "
                        + String.format(Locale.US, "%.1f GB", expectedZipSize / (double) GB)
                        + "；断点续传则仅需增量空间）");
            }
        } else {
            log(String.format(Locale.US, "可用空间 %.2f GB", free / (double) GB));
        }
    }

    /** 规范路径映射与 Zip Slip 防护 */
    private File resolveSafeOutputFile(String rawName, File filesDir, File targetRoot,
                                       String canonicalFilesPrefix, String canonicalTargetPrefix) throws IOException {
        String name = rawName.replace('\\', '/');
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        if (name.isEmpty() || name.startsWith("/")) {
            return null;
        }
        File out;
        String allowedPrefix;
        if (name.startsWith("offline-resources/")) {
            out = new File(filesDir, name);
            allowedPrefix = canonicalFilesPrefix;
        } else {
            out = new File(targetRoot, name);
            allowedPrefix = canonicalTargetPrefix;
        }
        String canonicalOut = out.getCanonicalPath();
        if (!canonicalOut.startsWith(allowedPrefix)) {
            return null;
        }
        return out;
    }

    /** 原子写出单个条目：先写 .tmp，完整落盘校验大小后再替换目标文件 */
    private long extractStreamAtomically(InputStream in, File out, long expectedSize,
                                         long entryTime, byte[] buf, ProgressSink sink) throws IOException {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建目录: " + parent.getAbsolutePath());
        }
        File tmp = new File(parent, out.getName() + ".tmp");
        long written = 0;
        boolean ok = false;
        try {
            try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(tmp), IO_BUF_SIZE)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelRequested) {
                        throw new CancelledException();
                    }
                    bos.write(buf, 0, n);
                    written += n;
                    if (sink != null) sink.onBytesWritten(n);
                }
            }
            if (expectedSize >= 0 && written != expectedSize) {
                throw new IOException("字节数不匹配: 实际=" + written + " 期望=" + expectedSize);
            }
            if (entryTime > 0) {
                tmp.setLastModified(entryTime);
            }
            if (out.exists() && !out.delete()) {
                throw new IOException("无法覆盖旧文件: " + out.getName());
            }
            if (!tmp.renameTo(out)) {
                throw new IOException("无法重命名临时文件: " + out.getName());
            }
            ok = true;
            return written;
        } finally {
            if (!ok && tmp.exists()) {
                // 清理半截临时文件，防止污染续传
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /** 高速随机读取模式：秒级跳过已存在文件 + 精确总量进度 */
    private ImportStats importViaZipFile(File zipFile, File filesDir, File targetRoot,
                                         String canonicalFilesPrefix, String canonicalTargetPrefix) {
        ImportStats stats = new ImportStats();
        byte[] buf = new byte[IO_BUF_SIZE];

        try (ZipFile zf = new ZipFile(zipFile)) {
            // 第一遍只读内存中央目录（毫秒级），获取精确文件总数与总字节数
            List<ZipEntry> fileEntries = new ArrayList<>();
            long totalBytes = 0;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.isDirectory()) {
                    fileEntries.add(e);
                    if (e.getSize() > 0) totalBytes += e.getSize();
                }
            }
            final long totalFiles = fileEntries.size();
            final long finalTotalBytes = totalBytes;
            log(String.format(Locale.US, "资源包目录就绪：共 %d 个文件，总计 %.2f GB",
                    totalFiles, finalTotalBytes / (double) GB));

            final long[] lastUiUpdate = {0L};
            for (ZipEntry e : fileEntries) {
                if (cancelRequested) {
                    stats.cancelled = true;
                    break;
                }
                File out;
                try {
                    out = resolveSafeOutputFile(e.getName(), filesDir, targetRoot,
                            canonicalFilesPrefix, canonicalTargetPrefix);
                } catch (IOException ioe) {
                    stats.failed++;
                    log("路径解析失败: " + e.getName() + " — " + ioe.getMessage());
                    continue;
                }
                if (out == null) {
                    stats.failed++;
                    log("跳过不安全路径: " + e.getName());
                    continue;
                }

                long size = e.getSize();
                if (out.isFile() && size >= 0 && out.length() == size) {
                    stats.skipped++;
                    stats.processed++;
                    if (size > 0) stats.doneBytes += size;
                    long now = System.currentTimeMillis();
                    if (now - lastUiUpdate[0] >= 300) {
                        lastUiUpdate[0] = now;
                        updateProgressUi(stats.doneBytes, finalTotalBytes, stats.processed, totalFiles,
                                stats.writtenBytes, now - stats.startMs);
                    }
                    continue;
                }

                try (InputStream ein = zf.getInputStream(e)) {
                    extractStreamAtomically(ein, out, size, e.getTime(), buf, n -> {
                        stats.doneBytes += n;
                        stats.writtenBytes += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUiUpdate[0] >= 400) {
                            lastUiUpdate[0] = now;
                            updateProgressUi(stats.doneBytes, finalTotalBytes, stats.processed, totalFiles,
                                    stats.writtenBytes, now - stats.startMs);
                        }
                    });
                    stats.processed++;
                } catch (CancelledException ce) {
                    stats.cancelled = true;
                    break;
                } catch (IOException ioe) {
                    stats.failed++;
                    log("写入失败: " + e.getName() + " — " + ioe.getMessage());
                }

                if (stats.processed % 200 == 0) {
                    long sec = (System.currentTimeMillis() - stats.startMs) / 1000;
                    log(String.format(Locale.US, "[%d/%d] %.2f/%.2f GB  %ds  跳过 %d  失败 %d",
                            stats.processed, totalFiles, stats.doneBytes / (double) GB,
                            finalTotalBytes / (double) GB, sec, stats.skipped, stats.failed));
                }
            }
            updateProgressUi(stats.doneBytes, finalTotalBytes, stats.processed, totalFiles,
                    stats.writtenBytes, System.currentTimeMillis() - stats.startMs);
            return stats;
        } catch (SecurityException se) {
            log("无权直接读取该文件: " + se.getMessage() + "，请点击「选择资源包」改用系统选择器导入");
            return null;
        } catch (IOException ioe) {
            log("打开资源包失败: " + ioe.getMessage());
            return null;
        }
    }

    /** SAF 流式模式：免「所有文件访问」权限，适配所有 Android 版本与任意存储位置 */
    private ImportStats importViaUriStream(Uri uri, long estimatedTotalBytes, File filesDir,
                                           File targetRoot, String canonicalFilesPrefix,
                                           String canonicalTargetPrefix) {
        ImportStats stats = new ImportStats();
        byte[] buf = new byte[IO_BUF_SIZE];
        final long[] lastUiUpdate = {0L};

        try (InputStream raw = getContentResolver().openInputStream(uri)) {
            if (raw == null) {
                log("无法打开所选资源包输入流");
                return null;
            }
            try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(raw, IO_BUF_SIZE))) {
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (cancelRequested) {
                        stats.cancelled = true;
                        break;
                    }
                    if (e.isDirectory()) continue;

                    File out;
                    try {
                        out = resolveSafeOutputFile(e.getName(), filesDir, targetRoot,
                                canonicalFilesPrefix, canonicalTargetPrefix);
                    } catch (IOException ioe) {
                        stats.failed++;
                        log("路径解析失败: " + e.getName() + " — " + ioe.getMessage());
                        continue;
                    }
                    if (out == null) {
                        stats.failed++;
                        log("跳过不安全路径: " + e.getName());
                        continue;
                    }

                    long size = e.getSize();
                    if (out.isFile() && size >= 0 && out.length() == size) {
                        stats.skipped++;
                        stats.processed++;
                        if (size > 0) stats.doneBytes += size;
                        long now = System.currentTimeMillis();
                        if (now - lastUiUpdate[0] >= 400) {
                            lastUiUpdate[0] = now;
                            updateProgressUi(stats.doneBytes, estimatedTotalBytes, stats.processed, 0,
                                    stats.writtenBytes, now - stats.startMs);
                        }
                        continue;
                    }

                    try {
                        extractStreamAtomically(zin, out, size, e.getTime(), buf, n -> {
                            stats.doneBytes += n;
                            stats.writtenBytes += n;
                            long now = System.currentTimeMillis();
                            if (now - lastUiUpdate[0] >= 400) {
                                lastUiUpdate[0] = now;
                                updateProgressUi(stats.doneBytes, estimatedTotalBytes, stats.processed, 0,
                                        stats.writtenBytes, now - stats.startMs);
                            }
                        });
                        stats.processed++;
                    } catch (CancelledException ce) {
                        stats.cancelled = true;
                        break;
                    } catch (IOException ioe) {
                        stats.failed++;
                        log("写入失败: " + e.getName() + " — " + ioe.getMessage());
                    }

                    if (stats.processed % 200 == 0) {
                        long sec = (System.currentTimeMillis() - stats.startMs) / 1000;
                        log(String.format(Locale.US, "[%d] %.2f GB  %ds  跳过 %d  失败 %d",
                                stats.processed, stats.doneBytes / (double) GB, sec,
                                stats.skipped, stats.failed));
                    }
                }
            }
            updateProgressUi(stats.doneBytes, estimatedTotalBytes, stats.processed, 0,
                    stats.writtenBytes, System.currentTimeMillis() - stats.startMs);
            return stats;
        } catch (IOException ioe) {
            log("流式解压失败: " + ioe.getMessage());
            return null;
        }
    }

    private void doVerifyOnly() {
        File targetRoot = new File(getFilesDir(), "offline-resources");
        boolean ok = verifyAgainstManifest(targetRoot);
        if (ok) {
            writeImportDoneMarker(targetRoot, 0L, 0L, 0L);
        }
    }

    /** 基于 .source-manifest.json 快速核对已落地文件的存在性与文件大小 */
    private boolean verifyAgainstManifest(File targetRoot) {
        File manifestFile = new File(targetRoot, ".source-manifest.json");
        if (!manifestFile.isFile()) {
            log("未找到校验清单 .source-manifest.json（可能尚未导入或目录不完整）");
            return false;
        }
        try {
            byte[] data = readAllBytes(manifestFile);
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            JSONArray files = root.optJSONArray("files");
            if (files == null) {
                log("清单格式异常：缺少 files 数组");
                return false;
            }
            int total = files.length();
            int ok = 0;
            int missing = 0;
            int badSize = 0;
            long totalBytes = 0;
            for (int i = 0; i < total; i++) {
                JSONObject item = files.getJSONObject(i);
                String rel = item.getString("path");
                long expSize = item.optLong("size", -1L);
                File f = new File(targetRoot, rel);
                if (!f.isFile()) {
                    missing++;
                    if (missing <= 5) log("  [缺失] " + rel);
                } else if (expSize >= 0 && f.length() != expSize) {
                    badSize++;
                    if (badSize <= 5) {
                        log("  [大小不符] " + rel + " 实际=" + f.length() + " 期望=" + expSize);
                    }
                } else {
                    ok++;
                    totalBytes += f.length();
                }
            }
            log(String.format(Locale.US,
                    "清单校验：%d/%d 通过 (%.2f GB)，缺失 %d，大小不符 %d",
                    ok, total, totalBytes / (double) GB, missing, badSize));
            return missing == 0 && badSize == 0;
        } catch (Throwable t) {
            log("清单校验失败: " + t.getMessage());
            return false;
        }
    }

    private byte[] readAllBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private void launchGame() {
        if (launchGameInternal(false)) {
            finish();
        }
    }

    private boolean launchGameInternal(boolean silent) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(getPackageName(), GAME_ENTRY_CLASS));
            startActivity(intent);
            return true;
        } catch (Throwable t) {
            if (!silent) {
                log("无法拉起游戏入口 (" + GAME_ENTRY_CLASS + "): " + t.getMessage());
            }
            return false;
        }
    }

    private void confirmDeleteZip() {
        final File target = detectedZip;
        if (target == null || !target.isFile()) {
            log("未发现可删除的本地 Download 资源包");
            refreshEnvironmentStatus();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("确认删除资源包？")
                .setMessage("将永久删除：\n" + target.getAbsolutePath()
                        + String.format(Locale.US, " (%.2f GB)\n\n", target.length() / (double) GB)
                        + "请确认上方「校验已导入资源」已全部通过，删除后不影响游戏运行。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (dialog, which) -> {
                    boolean deleted = target.delete();
                    log(deleted ? "已删除资源包，释放空间成功: " + target.getAbsolutePath()
                            : "删除失败，请自行在文件管理器中删除: " + target.getAbsolutePath());
                    refreshEnvironmentStatus();
                })
                .show();
    }

    private interface ProgressSink {
        void onBytesWritten(int n);
    }

    private static final class CancelledException extends IOException {
    }

    private static final class ImportStats {
        final long startMs = System.currentTimeMillis();
        long processed = 0;
        long skipped = 0;
        long failed = 0;
        long doneBytes = 0;
        long writtenBytes = 0;
        boolean cancelled = false;
    }
}
