package com.tkfm.tools;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * 原版启动页 (LicenseActivity) 的离线资源导入桥接器（编译为 classes5.dex）。
 *
 * 核心能力：
 *  1. 直接融入原版「资源准备」卡片：将原「下载／补齐资源」替换为「导入资源」，
 *     复用原版进度条、状态徽章、副标题与「取消处理」按钮，不再弹出独立的第一界面。
 *  2. 保留原独立导入页的全部交互，以 1 行原生同风格紧凑工具栏挂载在「资源准备」卡片下方：
 *     - 「选资源包」：SAF 免权限选取任意目录 zip（兼容 Android 7 ~ 15+）
 *     - 「存储权限」：按 Android 版本申请 MANAGE_EXTERNAL_STORAGE / READ_EXTERNAL_STORAGE
 *     - 「删本地包」：二次确认删除 Download 本地 zip 释放 10 GB
 *     - 「导入日志」：弹窗查看环境信息、实时滚动日志并支持一键「清单校验」
 *  3. 一步到位消除二次补齐：导入并核对 2626 个文件后，自动按当前落盘文件真实
 *     lastModified() 毫秒时间戳与核心文件 SHA-256 原子同步 offline-resources/.prepared.json，
 *     并立即触发原版快速就绪校验，直接点亮「进入游戏」。
 */
public final class OfflineResourceBridge {

    private static final long GB = 1073741824L;
    private static final long MB = 1048576L;
    private static final int IO_BUF_SIZE = 1 << 20; // 1 MB
    private static final int REQ_PICK_ZIP = 0x544B;
    private static final int REQ_READ_PERM = 0x544C;
    private static final int REQ_IMPORT_SAVE = 0x544D;
    private static final int REQ_EXPORT_SAVE = 0x544E;
    private static final int MAX_LOG_CHARS = 32768;
    private static final String TOOLBAR_TAG = "tkfm_offline_import_toolbar";

    private static final String SAVE_FILE_NAME = "offline-save-v1.pb";
    private static final String SAVE_TMP_NAME = "offline-save-v1.pb.tkfmtmp";
    private static final String SAVE_BACKUP_DIR = "tkfm-save-backups";
    private static final String SAVE_LATEST_BACKUP = "latest-offline-save-v1.pb";
    private static final String ASSET_FULL_SAVE = "offline/local-login/LoginRes.pb";
    private static final int MAX_SAVE_BYTES = 2 * 1024 * 1024; // 与 libTkfmOffline.so 上限 0x200000 一致

    private static final String BUNDLE_BASE_DIR = "bundle/85/beta/20261012113323/Android/";
    private static final String CONFIG_FILE_REL = "config/85/tkfm-config-1101-62AB2FDF8A.json";

    /** 原版深蓝配色常量（与 g0.I / g0.M 保持一致） */
    private static final int COLOR_BTN_BG = 0xFF1D3652;
    private static final int COLOR_BTN_STROKE = 0xFF3A5A7D;
    private static final int COLOR_BTN_RIPPLE = 0x407EBEFF;
    private static final int COLOR_TEXT_ACTIVE = 0xFFA6D7FF;
    private static final int COLOR_TEXT_DISABLED = 0xFF6B85A3;
    private static final int COLOR_TEXT_SUB = 0xFFB7CDE5;

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile boolean cancelRequested = false;
    private static volatile boolean autoStartAfterPick = false;

    private static final Object LOG_LOCK = new Object();
    private static final StringBuilder LOG_BUFFER = new StringBuilder();

    private static volatile WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static volatile UiRefs uiRefs = null;
    private static volatile AlertDialog activeLogDialog = null;
    private static volatile TextView activeDialogLogView = null;
    private static volatile ScrollView activeDialogScrollView = null;
    private static volatile TextView activeDialogEnvView = null;
    private static volatile AlertDialog activeSaveDialog = null;
    private static volatile TextView activeSaveSummaryView = null;

    private static volatile File detectedZip = null;
    private static volatile Uri pickedUri = null;
    private static volatile String pickedDisplayName = null;
    private static volatile long pickedSize = -1L;

    private OfflineResourceBridge() {
    }

    // ==================== 供 classes4.dex smali 钩子调用的生命周期入口 ====================

    public static boolean isImporting() {
        return RUNNING.get();
    }

    public static void onActivityCreated(Activity activity) {
        if (activity == null) return;
        activityRef = new WeakReference<>(activity);
        try {
            UiRefs refs = bindOriginViews(activity);
            if (refs == null) return;
            uiRefs = refs;
            mountToolbarIfNeeded(activity, refs);
            if (LOG_BUFFER.length() == 0) {
                appendLog("私有目录: " + activity.getFilesDir().getAbsolutePath());
                appendLog("Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            }
            if (RUNNING.get()) {
                applyImportingUiState(true, "正在导入本地资源…");
            }
            refreshEnvironmentStatus(activity);
        } catch (Throwable t) {
            appendLog("挂载本地导入工具栏失败: " + t);
        }
    }

    public static void onActivityResumed(Activity activity) {
        if (activity == null) return;
        activityRef = new WeakReference<>(activity);
        if (RUNNING.get()) {
            applyImportingUiState(true, null);
        }
        refreshEnvironmentStatus(activity);
    }

    public static void onActivityDestroyed(Activity activity) {
        dismissLogDialogQuietly();
        dismissSaveDialogQuietly();
        Activity cur = activityRef.get();
        if (cur == activity) {
            activityRef = new WeakReference<>(null);
            uiRefs = null;
        }
    }

    public static boolean onActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_IMPORT_SAVE) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                handleImportSaveUri(activity, data.getData());
            } else {
                showToast(activity, "已取消导入存档");
            }
            return true;
        }
        if (requestCode == REQ_EXPORT_SAVE) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                handleExportSaveUri(activity, data.getData());
            } else {
                showToast(activity, "已取消导出存档");
            }
            return true;
        }
        if (requestCode != REQ_PICK_ZIP) {
            return false;
        }
        boolean shouldAutoStart = autoStartAfterPick;
        autoStartAfterPick = false;

        if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                activity.getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {
            }
            pickedUri = uri;
            queryPickedUriMeta(activity, uri);
            appendLog("已选择资源包: " + (pickedDisplayName != null ? pickedDisplayName : uri.toString())
                    + (pickedSize > 0 ? String.format(Locale.US, " (%.2f GB)", pickedSize / (double) GB) : ""));
            refreshEnvironmentStatus(activity);
            if (shouldAutoStart) {
                startImportIfReady(activity);
            }
        } else if (shouldAutoStart) {
            appendLog("已取消选择资源包");
            showToast(activity, "已取消选择资源包");
        }
        return true;
    }

    public static boolean onRequestPermissionsResult(Activity activity, int requestCode,
                                                     String[] permissions, int[] grantResults) {
        if (requestCode != REQ_READ_PERM) {
            return false;
        }
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        appendLog(granted ? "已获得存储读取权限" : "未授予存储读取权限，仍可使用「选资源包」免权限导入");
        showToast(activity, granted ? "存储读取权限已授予" : "未授权，可直接点「选资源包」免权限导入");
        refreshEnvironmentStatus(activity);
        return true;
    }

    /** 原版「下载／补齐资源」按钮被改为「导入资源」后的点击入口 */
    public static void onImportButtonClicked(Activity activity) {
        if (activity == null) activity = activityRef.get();
        if (activity == null) return;

        if (RUNNING.get()) {
            showToast(activity, "正在导入本地资源，请稍候");
            return;
        }
        if (isOriginResourceBusy(activity)) {
            showToast(activity, "正在检查资源，请等待完成或先取消");
            return;
        }

        // 若已通过 SAF 选过包，或在 Download 自动发现且有读取权限，直接开始导入
        Uri uri = pickedUri;
        File local = (uri != null) ? tryResolveLocalFile(uri) : findZip();
        boolean canDirectStart = (uri != null) || (local != null && hasStorageReadPermission(activity));

        if (!canDirectStart) {
            File partial = findPartialZip();
            if (partial != null) {
                appendLog("检测到未下载完成文件: " + partial.getName() + "，请等待下载完毕");
                showToast(activity, "检测到未下完的 .part 文件，请等待下载完成或手动选包");
            } else {
                appendLog("未自动检测到可读资源包，打开系统文件选择器供手动选择…");
            }
            autoStartAfterPick = true;
            openDocumentPicker(activity);
            return;
        }

        startImportIfReady(activity);
    }

    /** 原版「取消处理」按钮被点击时优先拦截本地导入取消 */
    public static boolean onCancelButtonClicked() {
        if (!RUNNING.get()) {
            return false;
        }
        Activity act = activityRef.get();
        if (act == null) {
            cancelRequested = true;
            return true;
        }
        new AlertDialog.Builder(act)
                .setTitle("停止导入资源？")
                .setMessage("已完成的文件会保留，下次点击「导入资源」将自动跳过并续传，不会留下损坏文件。")
                .setNegativeButton("继续导入", null)
                .setPositiveButton("停止导入", (d, w) -> {
                    cancelRequested = true;
                    appendLog("正在安全停止导入，请稍候…");
                    UiRefs refs = uiRefs;
                    if (refs != null && refs.cancelBtn != null) {
                        refs.cancelBtn.setEnabled(false);
                    }
                    setOriginStatusText("正在停止导入…", "等待当前文件落盘", "");
                })
                .show();
        return true;
    }

    // ==================== 绑定原版 LicenseActivity 视图与挂载紧凑工具栏 ====================

    private static UiRefs bindOriginViews(Activity activity) {
        try {
            Field fHolder = activity.getClass().getField("e");
            Object holder = fHolder.get(activity);
            if (holder == null) return null;

            UiRefs r = new UiRefs();
            r.holder = holder;
            r.checkBtn = (Button) holder.getClass().getField("p").get(holder);
            r.importBtn = (Button) holder.getClass().getField("r").get(holder);
            r.cancelBtn = (Button) holder.getClass().getField("s").get(holder);
            r.progressBar = (ProgressBar) holder.getClass().getField("o").get(holder);
            r.statusBadge = (TextView) holder.getClass().getField("l").get(holder);
            r.leftMeta = (TextView) holder.getClass().getField("m").get(holder);
            r.rightMeta = (TextView) holder.getClass().getField("n").get(holder);

            try {
                r.resourceMgr = activity.getClass().getField("g").get(activity);
            } catch (Throwable ignored) {
            }

            if (r.importBtn != null) {
                r.importBtn.setText("导入资源");
            }
            return r;
        } catch (Throwable t) {
            appendLog("反射绑定原版控件失败: " + t);
            return null;
        }
    }

    private static void mountToolbarIfNeeded(Activity activity, UiRefs refs) {
        if (refs.checkBtn == null) return;
        View btnRow = (View) refs.checkBtn.getParent();
        if (btnRow == null || !(btnRow.getParent() instanceof LinearLayout)) return;
        LinearLayout resourceCard = (LinearLayout) btnRow.getParent();

        View existing = resourceCard.findViewWithTag(TOOLBAR_TAG);
        if (existing != null) {
            resourceCard.removeView(existing);
        }

        LinearLayout container = new LinearLayout(activity);
        container.setTag(TOOLBAR_TAG);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1 行超紧凑工具按钮栏：资源包管理 + 存档工具 + 导入日志
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        int gap = dp(activity, 4);
        Button pickBtn = createCompactButton(activity, "选资源包");
        pickBtn.setOnClickListener(v -> {
            if (RUNNING.get()) {
                showToast(activity, "正在导入中，请稍候");
                return;
            }
            autoStartAfterPick = false;
            openDocumentPicker(activity);
        });

        Button permBtn = createCompactButton(activity, "存储权限");
        permBtn.setOnClickListener(v -> {
            if (RUNNING.get()) {
                showToast(activity, "正在导入中，请稍候");
                return;
            }
            requestStoragePermission(activity);
        });

        Button deleteBtn = createCompactButton(activity, "删本地包");
        deleteBtn.setEnabled(false);
        deleteBtn.setOnClickListener(v -> {
            if (RUNNING.get()) {
                showToast(activity, "正在导入中，请稍候");
                return;
            }
            confirmDeleteZip(activity);
        });

        Button saveBtn = createCompactButton(activity, "存档工具");
        saveBtn.setOnClickListener(v -> {
            if (RUNNING.get()) {
                showToast(activity, "正在导入资源，请稍后再操作存档");
                return;
            }
            showSaveToolsDialog(activity);
        });

        Button logBtn = createCompactButton(activity, "导入日志");
        logBtn.setOnClickListener(v -> showLogDialog(activity));

        Button[] btns = new Button[]{pickBtn, permBtn, deleteBtn, saveBtn, logBtn};
        for (int i = 0; i < btns.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < btns.length - 1) lp.rightMargin = gap;
            row.addView(btns[i], lp);
        }

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(activity, 6);
        container.addView(row, rowLp);

        // 紧凑单行包状态提示（导入中自动隐藏，避免挤占进度条高度）
        TextView hint = new TextView(activity);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        hint.setTextColor(COLOR_TEXT_SUB);
        hint.setSingleLine(true);
        hint.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(activity, 4);
        container.addView(hint, hintLp);

        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        resourceCard.addView(container, cLp);

        refs.toolbarContainer = container;
        refs.pickBtn = pickBtn;
        refs.permBtn = permBtn;
        refs.deleteBtn = deleteBtn;
        refs.saveBtn = saveBtn;
        refs.logBtn = logBtn;
        refs.sourceHint = hint;
    }

    private static Button createCompactButton(Activity activity, String label) {
        Button btn = new Button(activity);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setMinHeight(dp(activity, 32));
        btn.setMinimumHeight(dp(activity, 32));
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        int ph = dp(activity, 2);
        int pv = dp(activity, 4);
        btn.setPadding(ph, pv, ph, pv);

        ColorStateList textColors = new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{COLOR_TEXT_DISABLED, COLOR_TEXT_ACTIVE}
        );
        btn.setTextColor(textColors);

        GradientDrawable shape = new GradientDrawable();
        shape.setColor(COLOR_BTN_BG);
        shape.setCornerRadius(dp(activity, 10));
        shape.setStroke(dp(activity, 1), COLOR_BTN_STROKE);

        RippleDrawable bg = new RippleDrawable(ColorStateList.valueOf(COLOR_BTN_RIPPLE), shape, null);
        btn.setBackground(bg);
        return btn;
    }

    private static int dp(Context ctx, int value) {
        float density = ctx.getResources().getDisplayMetrics().density;
        return Math.max(1, Math.round(value * density));
    }

    // ==================== 权限、文件选择、删除与日志弹窗 ====================

    private static boolean hasStorageReadPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void requestStoragePermission(Activity activity) {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                appendLog("「所有文件访问」权限已授予");
                showToast(activity, "所有文件访问权限已授予");
                refreshEnvironmentStatus(activity);
                return;
            }
            try {
                activity.startActivity(new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName())));
            } catch (Exception e) {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception e2) {
                    appendLog("无法打开权限页: " + e2 + "，请改用「选资源包」");
                    showToast(activity, "无法打开权限页，可直接点「选资源包」免权限导入");
                }
            }
        } else {
            if (hasStorageReadPermission(activity)) {
                appendLog("存储读取权限已授予");
                if (Build.VERSION.SDK_INT == 29) {
                    showToast(activity, "已授权；Android 10 若自动读取受限请点「选资源包」");
                } else {
                    showToast(activity, "存储读取权限已授予");
                }
                refreshEnvironmentStatus(activity);
                return;
            }
            activity.requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_READ_PERM);
        }
    }

    private static void openDocumentPicker(Activity activity) {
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
            activity.startActivityForResult(intent, REQ_PICK_ZIP);
        } catch (Exception e) {
            autoStartAfterPick = false;
            appendLog("无法打开系统文件选择器: " + e);
            showToast(activity, "无法打开文件选择器: " + e.getMessage());
        }
    }

    private static void confirmDeleteZip(Activity activity) {
        final File target = detectedZip;
        if (target == null || !target.isFile()) {
            showToast(activity, "未发现可删除的本地 Download 资源包");
            refreshEnvironmentStatus(activity);
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("确认删除本地资源包？")
                .setMessage("将永久删除：\n" + target.getAbsolutePath()
                        + String.format(Locale.US, " (%.2f GB)\n\n", target.length() / (double) GB)
                        + "请确认上方资源已显示就绪；删除 zip 不影响游戏运行，可释放约 10 GB 空间。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (dialog, which) -> {
                    boolean deleted = target.delete();
                    String msg = deleted
                            ? "已删除本地 zip 释放空间: " + target.getName()
                            : "删除失败，请自行在文件管理器中删除: " + target.getAbsolutePath();
                    appendLog(msg);
                    showToast(activity, msg);
                    refreshEnvironmentStatus(activity);
                })
                .show();
    }

    private static void showLogDialog(Activity activity) {
        dismissLogDialogQuietly();

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 14);
        panel.setPadding(pad, dp(activity, 10), pad, dp(activity, 6));

        TextView envView = new TextView(activity);
        envView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        envView.setText(buildEnvironmentSummary(activity));
        panel.addView(envView);

        TextView logTv = new TextView(activity);
        logTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        logTv.setTextIsSelectable(true);
        synchronized (LOG_LOCK) {
            logTv.setText(LOG_BUFFER.toString());
        }

        ScrollView sv = new ScrollView(activity);
        sv.addView(logTv);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 260));
        svLp.topMargin = dp(activity, 10);
        panel.addView(sv, svLp);

        activeDialogEnvView = envView;
        activeDialogLogView = logTv;
        activeDialogScrollView = sv;

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("离线资源导入日志与状态")
                .setView(panel)
                .setPositiveButton("关闭", null)
                .setNeutralButton("清单校验", null)
                .setNegativeButton("清空日志", null)
                .create();

        dialog.setOnShowListener(d -> {
            Button verifyBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            if (verifyBtn != null) {
                verifyBtn.setOnClickListener(v -> {
                    if (RUNNING.get()) {
                        showToast(activity, "正在导入中，请等待完成再校验");
                        return;
                    }
                    new Thread(() -> runManualManifestVerify(activity), "tkfm-manifest-verify").start();
                });
            }
            Button clearBtn = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            if (clearBtn != null) {
                clearBtn.setOnClickListener(v -> {
                    synchronized (LOG_LOCK) {
                        LOG_BUFFER.setLength(0);
                    }
                    if (activeDialogLogView != null) {
                        activeDialogLogView.setText("");
                    }
                });
            }
            sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
        });
        dialog.setOnDismissListener(d -> {
            activeLogDialog = null;
            activeDialogLogView = null;
            activeDialogScrollView = null;
            activeDialogEnvView = null;
        });

        activeLogDialog = dialog;
        dialog.show();
    }

    private static void dismissLogDialogQuietly() {
        AlertDialog d = activeLogDialog;
        activeLogDialog = null;
        activeDialogLogView = null;
        activeDialogScrollView = null;
        activeDialogEnvView = null;
        if (d != null) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String buildEnvironmentSummary(Activity activity) {
        boolean hasPerm = hasStorageReadPermission(activity);
        File autoZip = findZip();
        File partialZip = (autoZip == null) ? findPartialZip() : null;

        StringBuilder sb = new StringBuilder();
        sb.append("存储权限：").append(hasPerm ? "已授予" : "未授予（选资源包可免权限）").append("\n");
        if (pickedUri != null) {
            sb.append("当前已选：").append(pickedDisplayName != null ? pickedDisplayName : pickedUri.toString());
            if (pickedSize > 0) sb.append(String.format(Locale.US, " (%.2f GB)", pickedSize / (double) GB));
        } else if (autoZip != null) {
            sb.append("自动发现：").append(autoZip.getAbsolutePath())
                    .append(String.format(Locale.US, " (%.2f GB)", autoZip.length() / (double) GB));
        } else if (partialZip != null) {
            sb.append("未下完文件：").append(partialZip.getName()).append("（请等待下载完毕）");
        } else {
            sb.append("资源包：未选择，也未在 Download/ 下发现 tkfm-resources.zip");
        }
        return sb.toString();
    }

    private static void refreshEnvironmentStatus(Activity activity) {
        if (activity == null) return;
        boolean hasPerm = hasStorageReadPermission(activity);
        File autoZip = findZip();
        detectedZip = autoZip;
        File partialZip = (autoZip == null) ? findPartialZip() : null;

        final String compactHint;
        if (pickedUri != null) {
            String name = pickedDisplayName != null ? pickedDisplayName : "已选资源包";
            String sz = pickedSize > 0 ? String.format(Locale.US, " (%.2f GB)", pickedSize / (double) GB) : "";
            compactHint = "当前包：" + name + sz;
        } else if (autoZip != null) {
            compactHint = String.format(Locale.US, "自动发现：%s (%.2f GB)%s",
                    autoZip.getName(), autoZip.length() / (double) GB,
                    hasPerm ? " · 可直接点「导入资源」" : " · 请点「存储权限」或「选资源包」");
        } else if (partialZip != null) {
            compactHint = "发现未下完文件 " + partialZip.getName() + "，请等待下载完成";
        } else {
            compactHint = "将 tkfm-resources.zip 放 Download/ 或点「选资源包」免权限导入";
        }

        final boolean importing = RUNNING.get();
        final boolean canDelete = (!importing && autoZip != null && autoZip.canWrite());
        final String envSummary = buildEnvironmentSummary(activity);

        activity.runOnUiThread(() -> {
            UiRefs refs = uiRefs;
            if (refs != null) {
                if (refs.permBtn != null) {
                    refs.permBtn.setText(hasPerm ? "权限已授" : "存储权限");
                    refs.permBtn.setEnabled(!importing);
                }
                if (refs.pickBtn != null) {
                    refs.pickBtn.setEnabled(!importing);
                }
                if (refs.deleteBtn != null) {
                    refs.deleteBtn.setEnabled(canDelete);
                }
                if (refs.saveBtn != null) {
                    refs.saveBtn.setEnabled(!importing);
                }
                if (refs.sourceHint != null) {
                    refs.sourceHint.setText(compactHint);
                    refs.sourceHint.setVisibility(importing ? View.GONE : View.VISIBLE);
                }
                if (refs.importBtn != null) {
                    refs.importBtn.setText("导入资源");
                }
            }
            if (activeDialogEnvView != null) {
                activeDialogEnvView.setText(envSummary);
            }
        });
    }

    // ==================== 核心导入流程（双模式 + 原子落盘 + .prepared.json 一步就绪） ====================

    private static void startImportIfReady(Activity activity) {
        if (!RUNNING.compareAndSet(false, true)) {
            showToast(activity, "已有导入任务正在运行");
            return;
        }
        cancelRequested = false;
        applyImportingUiState(true, "正在准备导入本地资源…");
        new Thread(() -> doImport(activity.getApplicationContext()), "tkfm-local-import").start();
    }

    private static void applyImportingUiState(boolean importing, String initialStatus) {
        Activity act = activityRef.get();
        if (act == null) return;
        act.runOnUiThread(() -> {
            try {
                if (importing) {
                    act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            } catch (Throwable ignored) {
            }

            UiRefs refs = uiRefs;
            if (refs == null) return;

            if (refs.cancelBtn != null) {
                refs.cancelBtn.setVisibility(importing ? View.VISIBLE : View.GONE);
                refs.cancelBtn.setEnabled(importing);
            }
            if (refs.progressBar != null) {
                refs.progressBar.setVisibility(importing ? View.VISIBLE : View.GONE);
                if (importing && initialStatus != null) {
                    refs.progressBar.setIndeterminate(false);
                    refs.progressBar.setMax(1000);
                    refs.progressBar.setProgress(0);
                }
            }
            if (refs.checkBtn != null) {
                refs.checkBtn.setEnabled(!importing);
                refs.checkBtn.setAlpha(importing ? 0.45f : 1.0f);
            }
            if (refs.importBtn != null) {
                refs.importBtn.setEnabled(!importing);
                refs.importBtn.setAlpha(importing ? 0.45f : 1.0f);
            }
            if (refs.pickBtn != null) refs.pickBtn.setEnabled(!importing);
            if (refs.permBtn != null) refs.permBtn.setEnabled(!importing);
            if (refs.deleteBtn != null && importing) refs.deleteBtn.setEnabled(false);
            if (refs.saveBtn != null) refs.saveBtn.setEnabled(!importing);
            if (refs.sourceHint != null) refs.sourceHint.setVisibility(importing ? View.GONE : View.VISIBLE);

            if (initialStatus != null) {
                if (refs.statusBadge != null) refs.statusBadge.setText(initialStatus);
                if (refs.leftMeta != null) refs.leftMeta.setText("");
                if (refs.rightMeta != null) refs.rightMeta.setText("");
            }

            // 触发原版根容器 E 重新测量，使 C.s 与 C.p/C.r 显隐联动生效
            if (refs.toolbarContainer != null) {
                refs.toolbarContainer.requestLayout();
            }
            refreshOriginReadyUi(act);
        });
    }

    private static void setOriginStatusText(String badge, String left, String right) {
        Activity act = activityRef.get();
        if (act == null) return;
        act.runOnUiThread(() -> {
            UiRefs refs = uiRefs;
            if (refs == null) return;
            if (badge != null && refs.statusBadge != null) refs.statusBadge.setText(badge);
            if (left != null && refs.leftMeta != null) refs.leftMeta.setText(left);
            if (right != null && refs.rightMeta != null) refs.rightMeta.setText(right);
        });
    }

    private static void updateProgressUi(long doneBytes, long totalBytes, long processedFiles,
                                         long totalFiles, long writtenBytes, long elapsedMs) {
        Activity act = activityRef.get();
        if (act == null) return;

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
            etaStr = String.format(Locale.US, "约剩 %d分%02d秒", remainSec / 60, remainSec % 60);
        }

        final String badge = totalBytes > 0
                ? String.format(Locale.US, "正在导入本地资源 %.1f%%", promille / 10.0)
                : String.format(Locale.US, "正在导入本地资源 (%.2f GB)", doneBytes / (double) GB);
        final String left = totalFiles > 0
                ? String.format(Locale.US, "%.2f/%.2f GB · %d/%d",
                doneBytes / (double) GB, totalBytes / (double) GB, processedFiles, totalFiles)
                : String.format(Locale.US, "已导入 %.2f GB · %d 项", doneBytes / (double) GB, processedFiles);
        final String right = etaStr.isEmpty()
                ? String.format(Locale.US, "%.1f MB/s", speedMBs)
                : String.format(Locale.US, "%.1f MB/s · %s", speedMBs, etaStr);

        act.runOnUiThread(() -> {
            UiRefs refs = uiRefs;
            if (refs == null) return;
            if (refs.progressBar != null) {
                refs.progressBar.setIndeterminate(totalBytes <= 0);
                if (totalBytes > 0) refs.progressBar.setProgress(promille);
            }
            if (refs.statusBadge != null) refs.statusBadge.setText(badge);
            if (refs.leftMeta != null) refs.leftMeta.setText(left);
            if (refs.rightMeta != null) refs.rightMeta.setText(right);
        });
    }

    private static void doImport(Context appCtx) {
        PowerManager.WakeLock wakeLock = null;
        boolean needTriggerFastCheck = false;
        try {
            try {
                PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tkfm:AssetImport");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(2L * 60L * 60L * 1000L);
                }
            } catch (Throwable ignored) {
            }
            needTriggerFastCheck = importInternal(appCtx);
        } catch (Throwable t) {
            appendLog("异常终止: " + t);
            setOriginStatusText("导入异常终止，请查看导入日志", t.getMessage(), "");
        } finally {
            if (wakeLock != null && wakeLock.isHeld()) {
                try { wakeLock.release(); } catch (Throwable ignored) { }
            }
            RUNNING.set(false);
            cancelRequested = false;
            applyImportingUiState(false, null);
            Activity act = activityRef.get();
            if (act != null) {
                refreshEnvironmentStatus(act);
                if (needTriggerFastCheck) {
                    triggerOriginFastReadyCheck(act);
                }
            }
        }
    }

    /** @return true 表示已完整导入并生成 .prepared.json，需要触发原版快速校验直接亮绿灯 */
    private static boolean importInternal(Context appCtx) {
        Uri uri = pickedUri;
        File localZip = (uri != null) ? tryResolveLocalFile(uri) : findZip();

        if (uri == null && localZip == null) {
            appendLog("未找到资源包，请点击「选资源包」手动选择");
            setOriginStatusText("未找到资源包", "请点「选资源包」或放 Download/", "");
            return false;
        }
        if (uri == null && !hasStorageReadPermission(appCtx)) {
            appendLog("缺少存储读取权限，请点「存储权限」或改用「选资源包」");
            setOriginStatusText("缺少存储权限", "点「存储权限」或「选资源包」", "");
            return false;
        }

        File filesDir;
        try {
            filesDir = appCtx.getFilesDir().getCanonicalFile();
        } catch (IOException e) {
            filesDir = appCtx.getFilesDir();
        }
        File targetRoot = new File(filesDir, "offline-resources");
        if (!targetRoot.exists() && !targetRoot.mkdirs()) {
            appendLog("无法创建目标目录: " + targetRoot.getAbsolutePath());
            setOriginStatusText("无法创建目录", targetRoot.getAbsolutePath(), "");
            return false;
        }

        String canonicalFilesPrefix;
        String canonicalTargetPrefix;
        try {
            canonicalFilesPrefix = filesDir.getCanonicalPath() + File.separator;
            canonicalTargetPrefix = targetRoot.getCanonicalPath() + File.separator;
        } catch (IOException e) {
            appendLog("无法解析目录规范路径: " + e.getMessage());
            return false;
        }

        long expectedZipSize = (localZip != null) ? localZip.length() : pickedSize;
        checkFreeSpace(filesDir, expectedZipSize);

        ImportStats stats;
        if (localZip != null && localZip.canRead()) {
            appendLog("使用高速随机读取模式 (ZipFile): " + localZip.getAbsolutePath());
            stats = importViaZipFile(localZip, filesDir, targetRoot, canonicalFilesPrefix, canonicalTargetPrefix);
        } else if (uri != null) {
            appendLog("使用系统文件选择器流式模式 (SAF): " + (pickedDisplayName != null ? pickedDisplayName : uri));
            stats = importViaUriStream(appCtx, uri, expectedZipSize, filesDir, targetRoot,
                    canonicalFilesPrefix, canonicalTargetPrefix);
        } else {
            appendLog("无法读取资源包（可能受分区存储限制），请点「选资源包」手动选中");
            setOriginStatusText("无法直读资源包", "请改点「选资源包」导入", "");
            return false;
        }

        if (stats == null) {
            setOriginStatusText("读取资源包失败，请查看导入日志", "", "");
            return false;
        }

        long sec = (System.currentTimeMillis() - stats.startMs) / 1000;
        if (stats.cancelled) {
            appendLog(String.format(Locale.US,
                    "已停止导入：处理 %d 个文件（跳过 %d，失败 %d），用时 %d 分 %d 秒；下次可直接续传",
                    stats.processed, stats.skipped, stats.failed, sec / 60, sec % 60));
            setOriginStatusText("已停止导入，下次可续传",
                    String.format(Locale.US, "已落盘 %d 项", stats.processed), "");
            return false;
        }

        appendLog(String.format(Locale.US,
                "解压完成：共处理 %d 个文件，%.2f GB，用时 %d 分 %d 秒（跳过 %d，失败 %d）",
                stats.processed, stats.doneBytes / (double) GB, sec / 60, sec % 60,
                stats.skipped, stats.failed));

        if (stats.failed > 0) {
            setOriginStatusText("导入部分失败 (" + stats.failed + " 项)，请再点导入重试",
                    "已完成文件将自动跳过", "");
            return false;
        }

        // 关键步骤：校验清单并同步写入精确匹配本机文件 lastModified() 的 .prepared.json，消除二次补齐
        setOriginStatusText("正在校验并写入就绪索引…", "耗时约 1 秒", "");
        boolean preparedOk = verifyAndSyncPreparedJson(targetRoot);
        if (preparedOk) {
            writeImportDoneMarker(targetRoot, stats.processed, stats.doneBytes, 0L);
            clearPendingOfficialDownloadFlag(appCtx);
            appendLog("已同步 .prepared.json，正在自动刷新原版资源就绪状态…");
            return true;
        } else {
            setOriginStatusText("导入后校验发现缺失，请再点导入补齐", "详情请看「导入日志」", "");
            return false;
        }
    }

    /**
     * 核对 .source-manifest.json 全部文件存在性与体积，并生成与原版 V.m() 100% 吻合的
     * offline-resources/.prepared.json（含每个文件的真实 lastModified() 毫秒时间戳和 3 个核心文件 SHA-256）。
     */
    private static boolean verifyAndSyncPreparedJson(File targetRoot) {
        File manifestFile = new File(targetRoot, ".source-manifest.json");
        if (!manifestFile.isFile()) {
            appendLog("缺少 .source-manifest.json，无法写入就绪索引");
            return false;
        }
        try {
            JSONObject manifest = new JSONObject(new String(readAllBytes(manifestFile), StandardCharsets.UTF_8));
            JSONArray files = manifest.optJSONArray("files");
            if (files == null || files.length() == 0) {
                appendLog("清单格式异常：缺少 files 数组");
                return false;
            }
            int total = files.length();
            int ok = 0;
            int missing = 0;
            int badSize = 0;
            long totalBytes = 0;
            JSONObject modifiedMap = new JSONObject();

            for (int i = 0; i < total; i++) {
                JSONObject item = files.getJSONObject(i);
                String rel = item.getString("path");
                long expSize = item.optLong("size", -1L);
                File f = new File(targetRoot, rel);
                if (!f.isFile()) {
                    missing++;
                    if (missing <= 5) appendLog("  [缺失] " + rel);
                } else if (expSize >= 0 && f.length() != expSize) {
                    badSize++;
                    if (badSize <= 5) {
                        appendLog("  [大小不符] " + rel + " 实际=" + f.length() + " 期望=" + expSize);
                    }
                } else {
                    ok++;
                    totalBytes += f.length();
                    modifiedMap.put(rel, f.lastModified());
                }
            }

            appendLog(String.format(Locale.US,
                    "清单校验：%d/%d 通过 (%.2f GB)，缺失 %d，大小不符 %d",
                    ok, total, totalBytes / (double) GB, missing, badSize));

            if (missing > 0 || badSize > 0) {
                return false;
            }

            // 计算原版 V.m() 要求的 3 个核心元数据文件 SHA-256
            String catalogName = manifest.getString("catalog");
            String catJsonRel = BUNDLE_BASE_DIR + catalogName + ".json";
            String catHashRel = BUNDLE_BASE_DIR + catalogName + ".hash";
            String[] coreFiles = new String[]{catJsonRel, catHashRel, CONFIG_FILE_REL};

            JSONObject prepared = new JSONObject();
            prepared.put("modified", modifiedMap);
            for (String rel : coreFiles) {
                File cf = new File(targetRoot, rel);
                if (!cf.isFile()) {
                    appendLog("缺少核心元数据文件: " + rel);
                    return false;
                }
                prepared.put(rel, sha256Hex(cf));
            }

            // 原子写入 .prepared.json
            File preparedFile = new File(targetRoot, ".prepared.json");
            File tmp = new File(targetRoot, ".prepared.json.tmp");
            byte[] outBytes = prepared.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(outBytes);
            }
            if (preparedFile.exists() && !preparedFile.delete()) {
                appendLog("警告：无法覆盖旧 .prepared.json");
                return false;
            }
            if (!tmp.renameTo(preparedFile)) {
                appendLog("警告：无法重命名 .prepared.json.tmp");
                return false;
            }
            return true;
        } catch (Throwable t) {
            appendLog("校验或写入 .prepared.json 失败: " + t.getMessage());
            return false;
        }
    }

    private static void runManualManifestVerify(Activity activity) {
        appendLog("开始快速清单校验…");
        File targetRoot = new File(activity.getFilesDir(), "offline-resources");
        boolean ok = verifyAndSyncPreparedJson(targetRoot);
        if (ok) {
            clearPendingOfficialDownloadFlag(activity);
            appendLog("清单校验通过且 .prepared.json 已同步，自动刷新主界面状态…");
            triggerOriginFastReadyCheck(activity);
        }
    }

    /**
     * 触发原版资源管理器 V 的快速就绪检查（等价于 LicenseActivity 启动检查 J case 9），
     * 毫秒级将主界面切为「资源已就绪」并点亮「进入游戏」按钮。
     */
    private static void triggerOriginFastReadyCheck(Activity activity) {
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            UiRefs refs = uiRefs;
            if (refs == null) return;
            try {
                Object mgr = refs.resourceMgr;
                if (mgr == null) {
                    mgr = activity.getClass().getField("g").get(activity);
                    refs.resourceMgr = mgr;
                }
                if (mgr != null) {
                    Method beginCheck = mgr.getClass().getMethod("b", String.class);
                    Boolean started = (Boolean) beginCheck.invoke(mgr, "正在刷新本机资源状态…");
                    if (Boolean.TRUE.equals(started)) {
                        Class<?> jClass = Class.forName("com.pinkcore.tkfm.offline.J", true,
                                activity.getClassLoader());
                        Constructor<?> ctor = jClass.getConstructor(mgr.getClass(), int.class);
                        Runnable task = (Runnable) ctor.newInstance(mgr, 9);
                        Thread t = new Thread(task, "resource-check-after-import");
                        try {
                            mgr.getClass().getField("m").set(mgr, t);
                        } catch (Throwable ignored) {
                        }
                        t.start();
                        return;
                    }
                }
            } catch (Throwable t) {
                appendLog("自动触发快速就绪刷新失败，回退触发检查按钮: " + t.getMessage());
            }
            // 兜底：直接触发原版「检查资源」按钮
            if (refs.checkBtn != null && refs.checkBtn.isEnabled()) {
                refs.checkBtn.performClick();
            }
        });
    }

    private static void refreshOriginReadyUi(Activity activity) {
        try {
            Method m = activity.getClass().getMethod("a");
            m.invoke(activity);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isOriginResourceBusy(Activity activity) {
        try {
            Object mgr = activity.getClass().getField("g").get(activity);
            if (mgr == null) return false;
            Field hField = mgr.getClass().getField("h");
            return Boolean.TRUE.equals(hField.get(mgr));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void clearPendingOfficialDownloadFlag(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("official-resource-download", Context.MODE_PRIVATE);
            sp.edit().putBoolean("pending", false).apply();
        } catch (Throwable ignored) {
        }
    }

    // ==================== Zip 解压、安全校验与底层 I/O ====================

    private static void checkFreeSpace(File filesDir, long expectedZipSize) {
        long free = 0;
        try {
            StatFs sf = new StatFs(filesDir.getAbsolutePath());
            free = sf.getAvailableBytes();
        } catch (Throwable ignored) {
        }
        if (expectedZipSize > 0) {
            appendLog(String.format(Locale.US, "可用空间 %.2f GB，资源包 %.2f GB",
                    free / (double) GB, expectedZipSize / (double) GB));
            if (free > 0 && free < expectedZipSize) {
                appendLog("警告：剩余空间可能不足（首次完整导入约需 "
                        + String.format(Locale.US, "%.1f GB", expectedZipSize / (double) GB)
                        + "；续传仅需增量空间）");
            }
        } else {
            appendLog(String.format(Locale.US, "可用空间 %.2f GB", free / (double) GB));
        }
    }

    private static File resolveSafeOutputFile(String rawName, File filesDir, File targetRoot,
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

    private static long extractStreamAtomically(InputStream in, File out, long expectedSize,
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
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static ImportStats importViaZipFile(File zipFile, File filesDir, File targetRoot,
                                                String canonicalFilesPrefix, String canonicalTargetPrefix) {
        ImportStats stats = new ImportStats();
        byte[] buf = new byte[IO_BUF_SIZE];

        try (ZipFile zf = new ZipFile(zipFile)) {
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
            appendLog(String.format(Locale.US, "目录解析就绪：共 %d 个文件，总计 %.2f GB",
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
                    appendLog("路径解析失败: " + e.getName() + " — " + ioe.getMessage());
                    continue;
                }
                if (out == null) {
                    stats.failed++;
                    appendLog("跳过不安全路径: " + e.getName());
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
                    appendLog("写入失败: " + e.getName() + " — " + ioe.getMessage());
                }

                if (stats.processed % 200 == 0) {
                    long sec = (System.currentTimeMillis() - stats.startMs) / 1000;
                    appendLog(String.format(Locale.US, "[%d/%d] %.2f/%.2f GB  %ds  跳过 %d  失败 %d",
                            stats.processed, totalFiles, stats.doneBytes / (double) GB,
                            finalTotalBytes / (double) GB, sec, stats.skipped, stats.failed));
                }
            }
            updateProgressUi(stats.doneBytes, finalTotalBytes, stats.processed, totalFiles,
                    stats.writtenBytes, System.currentTimeMillis() - stats.startMs);
            return stats;
        } catch (SecurityException se) {
            appendLog("无权直读文件: " + se.getMessage() + "，请点「选资源包」改用系统选择器导入");
            return null;
        } catch (IOException ioe) {
            appendLog("打开资源包失败: " + ioe.getMessage());
            return null;
        }
    }

    private static ImportStats importViaUriStream(Context appCtx, Uri uri, long estimatedTotalBytes,
                                                  File filesDir, File targetRoot,
                                                  String canonicalFilesPrefix, String canonicalTargetPrefix) {
        ImportStats stats = new ImportStats();
        byte[] buf = new byte[IO_BUF_SIZE];
        final long[] lastUiUpdate = {0L};

        try (InputStream raw = appCtx.getContentResolver().openInputStream(uri)) {
            if (raw == null) {
                appendLog("无法打开所选资源包输入流");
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
                        appendLog("路径解析失败: " + e.getName() + " — " + ioe.getMessage());
                        continue;
                    }
                    if (out == null) {
                        stats.failed++;
                        appendLog("跳过不安全路径: " + e.getName());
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
                        appendLog("写入失败: " + e.getName() + " — " + ioe.getMessage());
                    }

                    if (stats.processed % 200 == 0) {
                        long sec = (System.currentTimeMillis() - stats.startMs) / 1000;
                        appendLog(String.format(Locale.US, "[%d] %.2f GB  %ds  跳过 %d  失败 %d",
                                stats.processed, stats.doneBytes / (double) GB, sec,
                                stats.skipped, stats.failed));
                    }
                }
            }
            updateProgressUi(stats.doneBytes, estimatedTotalBytes, stats.processed, 0,
                    stats.writtenBytes, System.currentTimeMillis() - stats.startMs);
            return stats;
        } catch (IOException ioe) {
            appendLog("流式解压失败: " + ioe.getMessage());
            return null;
        }
    }

    // ==================== 辅助方法 ====================

    private static File[] candidateDownloadDirs() {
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

    private static File findZip() {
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

    private static File findPartialZip() {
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

    private static void queryPickedUriMeta(Activity activity, Uri uri) {
        pickedDisplayName = null;
        pickedSize = -1L;
        Cursor cursor = null;
        try {
            cursor = activity.getContentResolver().query(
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

    private static File tryResolveLocalFile(Uri uri) {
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

    private static void writeImportDoneMarker(File targetRoot, long processed, long doneBytes, long failed) {
        File marker = new File(targetRoot, ".import-done");
        try (FileOutputStream fos = new FileOutputStream(marker)) {
            String info = processed + " files, " + doneBytes + " bytes, failed=" + failed + "\n";
            fos.write(info.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readAllBytes(File file) throws IOException {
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

    private static String sha256Hex(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[1 << 18];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        byte[] digest = md.digest();
        char[] hex = new char[digest.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    private static void appendLog(String msg) {
        final String line = msg + "\n";
        synchronized (LOG_LOCK) {
            if (LOG_BUFFER.length() > MAX_LOG_CHARS) {
                LOG_BUFFER.delete(0, LOG_BUFFER.length() / 2);
            }
            LOG_BUFFER.append(line);
        }
        Activity act = activityRef.get();
        if (act == null) return;
        act.runOnUiThread(() -> {
            TextView tv = activeDialogLogView;
            ScrollView sv = activeDialogScrollView;
            if (tv != null) {
                synchronized (LOG_LOCK) {
                    tv.setText(LOG_BUFFER.toString());
                }
                if (sv != null) {
                    sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
                }
            }
        });
    }

    private static void showToast(Activity activity, String text) {
        if (activity == null) return;
        activity.runOnUiThread(() -> Toast.makeText(activity, text, Toast.LENGTH_SHORT).show());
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

    private static final class UiRefs {
        Object holder;
        Object resourceMgr;
        Button checkBtn;
        Button importBtn;
        Button cancelBtn;
        ProgressBar progressBar;
        TextView statusBadge;
        TextView leftMeta;
        TextView rightMeta;

        LinearLayout toolbarContainer;
        Button pickBtn;
        Button permBtn;
        Button deleteBtn;
        Button saveBtn;
        Button logBtn;
        TextView sourceHint;
    }

    // ==================== 存档工具（全收集档切换 / 导入导出 / 自动备份与恢复 / 完整性校验） ====================

    private static void showSaveToolsDialog(Activity activity) {
        dismissSaveDialogQuietly();

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 14);
        panel.setPadding(pad, dp(activity, 10), pad, dp(activity, 8));

        TextView summaryView = new TextView(activity);
        summaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        summaryView.setTextIsSelectable(true);
        summaryView.setText(buildSaveSummaryText(activity));
        panel.addView(summaryView);

        LinearLayout btnBox = new LinearLayout(activity);
        btnBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.topMargin = dp(activity, 10);

        Button applyMaxBtn = createSaveActionButton(activity, "一键应用：全满大满贯档(全角色/CG/拼图/活动)");
        applyMaxBtn.setOnClickListener(v -> confirmApplyFullMaxSave(activity));

        Button applyFullBtn = createSaveActionButton(activity, "一键应用：全角色初始收集档 (1级养成)");
        applyFullBtn.setOnClickListener(v -> confirmApplyFullUnlockSave(activity));

        Button exportBtn = createSaveActionButton(activity, "导出当前存档 (.pb)");
        exportBtn.setOnClickListener(v -> startExportSave(activity));

        Button importBtn = createSaveActionButton(activity, "导入外部存档 (.pb)");
        importBtn.setOnClickListener(v -> startImportSave(activity));

        Button restoreBtn = createSaveActionButton(activity, "恢复上次自动备份");
        restoreBtn.setOnClickListener(v -> confirmRestoreLatestBackup(activity));

        Button resetBtn = createSaveActionButton(activity, "重置为 4 角色初始养成档");
        resetBtn.setOnClickListener(v -> confirmResetToGrowthSave(activity));

        Button[] actions = new Button[]{applyMaxBtn, applyFullBtn, exportBtn, importBtn, restoreBtn, resetBtn};
        int gap = dp(activity, 7);
        for (int i = 0; i < actions.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = gap;
            btnBox.addView(actions[i], lp);
        }
        panel.addView(btnBox, boxLp);

        TextView tipView = new TextView(activity);
        tipView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tipView.setText("提示：操作前请确保游戏未在后台运行。每次覆写或重置前会自动备份原存档到私有备份目录，随时可一键恢复。");
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = dp(activity, 10);
        panel.addView(tipView, tipLp);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(panel);

        activeSaveSummaryView = summaryView;

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("离线存档工具")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        dialog.setOnDismissListener(d -> {
            activeSaveDialog = null;
            activeSaveSummaryView = null;
        });

        activeSaveDialog = dialog;
        dialog.show();
    }

    private static Button createSaveActionButton(Activity activity, String label) {
        Button btn = createCompactButton(activity, label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btn.setMinHeight(dp(activity, 38));
        btn.setMinimumHeight(dp(activity, 38));
        btn.setPadding(dp(activity, 10), dp(activity, 7), dp(activity, 10), dp(activity, 7));
        return btn;
    }

    private static void dismissSaveDialogQuietly() {
        AlertDialog d = activeSaveDialog;
        activeSaveDialog = null;
        activeSaveSummaryView = null;
        if (d != null) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void refreshSaveDialogSummary(Activity activity) {
        if (activity == null) return;
        final String text = buildSaveSummaryText(activity);
        activity.runOnUiThread(() -> {
            TextView tv = activeSaveSummaryView;
            if (tv != null) {
                tv.setText(text);
            }
        });
    }

    private static File getSaveFile(Context ctx) {
        return new File(ctx.getFilesDir(), SAVE_FILE_NAME);
    }

    private static File getSaveBackupDir(Context ctx) {
        return new File(ctx.getFilesDir(), SAVE_BACKUP_DIR);
    }

    private static File getLatestBackupFile(Context ctx) {
        return new File(getSaveBackupDir(ctx), SAVE_LATEST_BACKUP);
    }

    private static String buildSaveSummaryText(Context ctx) {
        File saveFile = getSaveFile(ctx);
        File backupFile = getLatestBackupFile(ctx);
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

        StringBuilder sb = new StringBuilder();
        if (!saveFile.isFile() || saveFile.length() <= 0) {
            sb.append("当前存档：尚未生成 offline-save-v1.pb\n");
            sb.append("默认行为：首次进游戏将使用 4 角色初始养成模板\n");
        } else {
            sb.append("当前存档：offline-save-v1.pb (")
                    .append(formatSizeBytes(saveFile.length())).append(")\n");
            sb.append("修改时间：").append(sdf.format(new Date(saveFile.lastModified()))).append("\n");
            try {
                byte[] data = readAllBytes(saveFile);
                SaveSummary s = parseAndValidateSave(data);
                if (s.valid) {
                    sb.append("玩家信息：").append(s.playerName.isEmpty() ? "(默认)" : s.playerName)
                            .append(" · Lv.").append(s.playerLv)
                            .append(" · VIP ").append(s.vipLv).append("\n");
                    sb.append("解锁概览：角色 ").append(s.charCount)
                            .append(" 名（满级 ").append(s.maxLvCharCount)
                            .append(" · 调教全解 ").append(s.femdomCharCount)
                            .append(" · 满突破 ").append(s.limitBreakCharCount)
                            .append("）\n")
                            .append("收集进度：拼图 ").append(s.jigsawUnlockedCount)
                            .append("/").append(Math.max(s.jigsawTotalCount, 50))
                            .append(" · 称号 ").append(s.titleCount)
                            .append(" · 主线 ").append(s.chapterCount)
                            .append(" 章 · 活动 ").append(s.eventChapterCount)
                            .append(" 章 · 道具 ").append(s.itemCount).append(" 种\n");
                    sb.append("结构校验：通过 (Basic/Bag/Stage/Social Id=1)\n");
                } else {
                    sb.append("结构校验：未通过 (").append(s.error).append(")\n");
                }
            } catch (Throwable t) {
                sb.append("读取失败：").append(t.getMessage()).append("\n");
            }
        }

        if (backupFile.isFile() && backupFile.length() > 0) {
            sb.append("最近备份：有 (").append(formatSizeBytes(backupFile.length()))
                    .append(" · ").append(sdf.format(new Date(backupFile.lastModified()))).append(")");
        } else {
            sb.append("最近备份：暂无");
        }
        return sb.toString();
    }

    private static void confirmApplyFullMaxSave(Activity activity) {
        new AlertDialog.Builder(activity)
                .setTitle("应用「终极全满大满贯存档」？")
                .setMessage("将基于原版模板生成完整全解锁存档：\n"
                        + "• 全 239 名角色 Lv.60 满级、满 5 星、满 5 宝羁绊、立绘差分全开\n"
                        + "• 潜能精确拉满（SSR/SR 12 阶 · R/N 6 阶）\n"
                        + "• 全 214 名可调教角色调教满级 + 全部调教房 CG 全解锁\n"
                        + "• 全 239 名角色限界突破 Lv.20 + 4 档 SP 能力全解锁\n"
                        + "• 全部 50/50 张拼图全解 + 全部 39 个称号解锁\n"
                        + "• 全部 30 个主线章节 + 全部 121 个活动章节（1,623 关）全通解锁回忆\n"
                        + "• 全 1,161 种道具 × 9,999,999 · 玩家 Lv.60 · VIP 15\n\n"
                        + "写入前会自动备份当前存档，随时可恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认应用", (d, w) -> applyFullMaxSave(activity))
                .show();
    }

    private static void applyFullMaxSave(Activity activity) {
        try {
            byte[] baseTemplate = readAssetBytes(activity, ASSET_FULL_SAVE);
            byte[] fullMax = buildFullMaxSaveFromTemplate(baseTemplate);
            SaveSummary check = parseAndValidateSave(fullMax);
            if (!check.valid) {
                String msg = "生成的满配存档校验失败: " + check.error;
                appendLog(msg);
                showToast(activity, msg);
                return;
            }
            backupCurrentSaveIfPresent(activity);
            writeBytesAtomically(activity.getFilesDir(), getSaveFile(activity), fullMax);
            String msg = String.format(Locale.US,
                    "已应用全满大满贯档：角色 %d · 拼图 %d · 活动 %d 章 · 称号 %d",
                    check.maxLvCharCount, check.jigsawUnlockedCount, check.eventChapterCount, check.titleCount);
            appendLog(msg);
            showToast(activity, msg);
            refreshSaveDialogSummary(activity);
        } catch (Throwable t) {
            String msg = "应用终极满配档失败: " + t.getMessage();
            appendLog(msg);
            showToast(activity, msg);
        }
    }

    /** 全部 50 张拼图 ID（35 张主线/插画拼图 + 15 张角色拼图） */
    private static final int[] ALL_JIGSAW_IDS = new int[]{
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18,
            19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35,
            10901, 10903, 10904, 10905, 10906, 10907, 10908, 10911, 10912, 10913,
            10915, 10916, 10917, 10919, 10920
    };

    /** Nickname_C 全部 39 个非零称号 ID */
    private static final int[] ALL_TITLE_IDS = new int[]{
            1, 2, 3, 101, 102, 103, 104,
            1001, 1002, 1003, 1004, 1005, 1006, 1007, 1008, 1009, 1010,
            2001, 2002, 2003, 2004, 2005, 2006, 2007, 2008, 2009, 2010,
            3001, 3002, 3003, 3004, 3005, 3006, 3007, 3008, 3009,
            4001, 4002, 5001
    };

    /** 全部 121 个活动章节（1,623 关）Stage.f23 原始 Protobuf 的 zlib+Base64 压缩块 */
    private static final String[] ALL_EVENT_CHAPTERS_PB_ZLIB_B64 = new String[]{
            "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"
    };

    /** 基于原版 LoginRes.pb 模板按官方配置表精确生成全满大满贯存档（全角色/调教CG/拼图/称号/活动章节） */
    private static byte[] buildFullMaxSaveFromTemplate(byte[] baseLoginRes) throws IOException {
        // 与实机 10215 逐字节一致的 LimitBreakInfo (Lv.20 + 4 档 SP 技能全解锁)
        final byte[] lbInfoBytes = new byte[]{
                0x08, 0x14,
                0x1A, 0x06, 0x08, 0x05, 0x10, 0x03, 0x18, 0x01,
                0x1A, 0x06, 0x08, 0x0A, 0x10, 0x03, 0x18, 0x01,
                0x1A, 0x06, 0x08, 0x0F, 0x10, 0x03, 0x18, 0x01,
                0x1A, 0x06, 0x08, 0x14, 0x10, 0x07, 0x18, 0x02
        };

        final byte[] jigsawSaveBytes = buildAllJigsawSaveBytes();
        final byte[] allTitlesPacked = buildAllTitlesPackedBytes();
        final byte[] allEventChaptersPb = inflateEventChaptersPb();

        ByteArrayOutputStream outTop = new ByteArrayOutputStream(baseLoginRes.length + 28672);
        PbCursor top = new PbCursor(baseLoginRes, 0, baseLoginRes.length);
        while (top.hasMore()) {
            int fieldStart = top.pos;
            long tag = top.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 2 && wt == 2) {
                long len = top.readVarint();
                if (len < 0 || top.pos + len > top.end) throw new IOException("Bag 越界");
                int bagStart = top.pos;
                int bagEnd = bagStart + (int) len;
                top.pos = bagEnd;

                ByteArrayOutputStream outBag = new ByteArrayOutputStream((int) len + 16384);
                PbCursor bag = new PbCursor(baseLoginRes, bagStart, bagEnd);
                while (bag.hasMore()) {
                    int bFieldStart = bag.pos;
                    long bTag = bag.readVarint();
                    int bf = (int) (bTag >>> 3);
                    int bwt = (int) (bTag & 7);
                    if (bf == 3 && bwt == 2) {
                        long cLen = bag.readVarint();
                        if (cLen < 0 || bag.pos + cLen > bag.end) throw new IOException("Char 越界");
                        int cStart = bag.pos;
                        int cEnd = cStart + (int) cLen;
                        bag.pos = cEnd;

                        byte[] maxedChar = upgradeCharacterToMax(baseLoginRes, cStart, cEnd, lbInfoBytes);
                        writePbBytesField(outBag, 3, maxedChar);
                    } else if (bf == 4 || bf == 5 || bf == 6) {
                        // 统一在尾部写入全拼图(f4)、经验重置次数(f5=9999)、全称号(f6)
                        bag.skipValue(bwt);
                    } else {
                        bag.skipValue(bwt);
                        outBag.write(baseLoginRes, bFieldStart, bag.pos - bFieldStart);
                    }
                }
                writePbBytesField(outBag, 4, jigsawSaveBytes);
                writePbVarintField(outBag, 5, 9999L);
                writePbBytesField(outBag, 6, allTitlesPacked);
                writePbBytesField(outTop, 2, outBag.toByteArray());
            } else if (f == 3 && wt == 2) {
                long len = top.readVarint();
                if (len < 0 || top.pos + len > top.end) throw new IOException("Stage 越界");
                int stStart = top.pos;
                int stEnd = stStart + (int) len;
                top.pos = stEnd;

                ByteArrayOutputStream outStage = new ByteArrayOutputStream((int) len + allEventChaptersPb.length + 64);
                PbCursor st = new PbCursor(baseLoginRes, stStart, stEnd);
                while (st.hasMore()) {
                    int sFieldStart = st.pos;
                    long sTag = st.readVarint();
                    int sf = (int) (sTag >>> 3);
                    int swt = (int) (sTag & 7);
                    if (sf == 23) {
                        st.skipValue(swt);
                    } else {
                        st.skipValue(swt);
                        outStage.write(baseLoginRes, sFieldStart, st.pos - sFieldStart);
                    }
                }
                outStage.write(allEventChaptersPb);
                writePbBytesField(outTop, 3, outStage.toByteArray());
            } else {
                top.skipValue(wt);
                outTop.write(baseLoginRes, fieldStart, top.pos - fieldStart);
            }
        }
        return outTop.toByteArray();
    }

    private static byte[] buildAllJigsawSaveBytes() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(600);
        for (int jid : ALL_JIGSAW_IDS) {
            ByteArrayOutputStream rec = new ByteArrayOutputStream(16);
            writePbVarintField(rec, 1, jid);
            writePbVarintField(rec, 2, 0xFFFFL);
            writePbVarintField(rec, 3, 1L);
            writePbBytesField(out, 1, rec.toByteArray());
        }
        return out.toByteArray();
    }

    private static byte[] buildAllTitlesPackedBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(96);
        for (int tid : ALL_TITLE_IDS) {
            writePbVarint(out, tid);
        }
        return out.toByteArray();
    }

    private static byte[] inflateEventChaptersPb() throws IOException {
        StringBuilder sb = new StringBuilder(5200);
        for (String part : ALL_EVENT_CHAPTERS_PB_ZLIB_B64) {
            sb.append(part);
        }
        byte[] compressed = decodeBase64(sb.toString());
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n > 0) {
                    out.write(buf, 0, n);
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                }
            }
            return out.toByteArray();
        } catch (Exception e) {
            throw new IOException("解压活动章节表失败: " + e.getMessage(), e);
        } finally {
            inflater.end();
        }
    }

    /** 零依赖标准 Base64 解码器（兼容 API 24+ 与标准桌面 JVM 单元测试） */
    private static byte[] decodeBase64(String s) throws IOException {
        int[] map = new int[128];
        Arrays.fill(map, -1);
        for (int i = 0; i < 26; i++) map['A' + i] = i;
        for (int i = 0; i < 26; i++) map['a' + i] = 26 + i;
        for (int i = 0; i < 10; i++) map['0' + i] = 52 + i;
        map['+'] = 62;
        map['/'] = 63;

        ByteArrayOutputStream out = new ByteArrayOutputStream((s.length() * 3) / 4);
        int acc = 0;
        int bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '=') break;
            if (ch <= ' ') continue;
            int v = (ch < 128) ? map[ch] : -1;
            if (v < 0) throw new IOException("非法 Base64 字符");
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >>> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static byte[] upgradeCharacterToMax(byte[] buf, int start, int end, byte[] lbInfoBytes) throws IOException {
        long cid = 0;
        long origRank = 0; // LoginRes.pb 中 SSR=0, SR=1, R=2, N=3
        PbCursor c = new PbCursor(buf, start, end);
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 1 && wt == 0) {
                cid = c.readVarint();
            } else if (f == 9 && wt == 0) {
                origRank = c.readVarint();
            } else {
                c.skipValue(wt);
            }
        }

        long maxRank = origRank + 2L;
        long maxPot = (origRank >= 2L) ? 6L : 12L;
        boolean isTwoRoomSpecialSsr = (cid == 10017L || cid == 10025L || cid == 10027L);
        int rooms;
        long flag;
        if (origRank == 3L) {
            rooms = 0;
            flag = 1L | 16L; // 17: 拥有 + LimitBreak 解锁
        } else if (origRank == 2L || isTwoRoomSpecialSsr) {
            rooms = 2;
            flag = 1L | 2L | 16L; // 19: 2 调教房 + LimitBreak 解锁
        } else {
            rooms = 3;
            flag = 1L | 2L | 4L | 16L; // 23: 3 调教房 + LimitBreak 解锁
        }
        long diff = (origRank <= 1L) ? 2L : 1L;

        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        writePbVarintField(out, 1, cid);
        writePbVarintField(out, 2, flag);
        writePbVarintField(out, 3, 5L);        // Attachment = 5 (满5宝羁绊)
        if (rooms > 0) {
            writePbVarintField(out, 4, rooms); // FemdomLv = 2 或 3
        }
        writePbVarintField(out, 7, 60L);       // Lv = 60
        writePbVarintField(out, 9, maxRank);   // Rank = 满 5 星
        writePbVarintField(out, 10, maxPot);   // PotentialLv = 12 (SSR/SR) 或 6 (R/N)
        writePbVarintField(out, 12, diff);     // Diff = 2 (SSR/SR) 或 1 (R/N)
        writePbBytesField(out, 16, lbInfoBytes);
        return out.toByteArray();
    }

    private static void writePbVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static void writePbVarintField(ByteArrayOutputStream out, int fieldNum, long value) {
        writePbVarint(out, ((long) fieldNum << 3));
        writePbVarint(out, value);
    }

    private static void writePbBytesField(ByteArrayOutputStream out, int fieldNum, byte[] payload) throws IOException {
        writePbVarint(out, ((long) fieldNum << 3) | 2L);
        writePbVarint(out, payload.length);
        out.write(payload);
    }

    private static void confirmApplyFullUnlockSave(Activity activity) {
        new AlertDialog.Builder(activity)
                .setTitle("应用「全角色·全道具·全主线档」？")
                .setMessage("将写入原版内置全收集存档模板 (LoginRes.pb)：\n"
                        + "• 全 239 名可收集角色全部解锁\n"
                        + "• 全 1,161 种道具与养成/调教/造型材料各 9,999,999\n"
                        + "• 玩家 Lv.60 · VIP 15 · 全货币 9,999,999 · 跳过新手引导\n"
                        + "• 全部 30 个主线常驻章节全星通关\n\n"
                        + "写入前会自动备份你当前的存档，可随时恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认应用", (d, w) -> applyFullUnlockSave(activity))
                .show();
    }

    private static void applyFullUnlockSave(Activity activity) {
        try {
            byte[] template = readAssetBytes(activity, ASSET_FULL_SAVE);
            SaveSummary check = parseAndValidateSave(template);
            if (!check.valid) {
                String msg = "内置全收集模板校验失败: " + check.error;
                appendLog(msg);
                showToast(activity, msg);
                return;
            }
            backupCurrentSaveIfPresent(activity);
            writeBytesAtomically(activity.getFilesDir(), getSaveFile(activity), template);
            String msg = String.format(Locale.US,
                    "已应用全收集存档：角色 %d 名 · 道具 %d 种 · 主线 %d 章",
                    check.charCount, check.itemCount, check.chapterCount);
            appendLog(msg);
            showToast(activity, msg);
            refreshSaveDialogSummary(activity);
        } catch (Throwable t) {
            String msg = "应用全收集存档失败: " + t.getMessage();
            appendLog(msg);
            showToast(activity, msg);
        }
    }

    private static void startExportSave(Activity activity) {
        File saveFile = getSaveFile(activity);
        if (!saveFile.isFile() || saveFile.length() <= 0) {
            showToast(activity, "尚未生成存档，请先进入一次游戏或先应用内置全收集档");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, SAVE_FILE_NAME);
        try {
            activity.startActivityForResult(intent, REQ_EXPORT_SAVE);
        } catch (Throwable t) {
            appendLog("无法打开存档导出位置: " + t);
            showToast(activity, "无法打开文件保存器: " + t.getMessage());
        }
    }

    private static void handleExportSaveUri(Activity activity, Uri uri) {
        File saveFile = getSaveFile(activity);
        if (!saveFile.isFile() || saveFile.length() <= 0) {
            showToast(activity, "当前没有可导出的存档文件");
            return;
        }
        try {
            byte[] data = readAllBytes(saveFile);
            try (OutputStream os = activity.getContentResolver().openOutputStream(uri, "w")) {
                if (os == null) throw new IOException("无法打开目标输出流");
                os.write(data);
                os.flush();
            }
            String msg = "存档已导出 (" + formatSizeBytes(data.length) + ")";
            appendLog(msg + " -> " + uri);
            showToast(activity, msg);
        } catch (Throwable t) {
            String msg = "导出存档失败: " + t.getMessage();
            appendLog(msg);
            showToast(activity, msg);
        }
    }

    private static void startImportSave(Activity activity) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            activity.startActivityForResult(intent, REQ_IMPORT_SAVE);
        } catch (Throwable t) {
            appendLog("无法打开存档选择器: " + t);
            showToast(activity, "无法打开文件选择器: " + t.getMessage());
        }
    }

    private static void handleImportSaveUri(Activity activity, Uri uri) {
        try {
            byte[] data;
            try (InputStream is = activity.getContentResolver().openInputStream(uri)) {
                if (is == null) throw new IOException("无法读取所选文件");
                data = readAllBytesBounded(is, MAX_SAVE_BYTES);
            }
            SaveSummary s = parseAndValidateSave(data);
            if (!s.valid) {
                String msg = "所选文件不是有效的离线存档: " + s.error;
                appendLog(msg);
                showToast(activity, msg);
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("确认导入此存档？")
                    .setMessage(String.format(Locale.US,
                            "文件大小：%s\n玩家：%s · Lv.%d · VIP %d\n角色：%d 名 · 道具：%d 种 · 主线：%d 章\n结构校验：通过\n\n导入前会自动备份当前存档。",
                            formatSizeBytes(data.length),
                            s.playerName.isEmpty() ? "(默认)" : s.playerName,
                            s.playerLv, s.vipLv, s.charCount, s.itemCount, s.chapterCount))
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认导入", (d, w) -> {
                        try {
                            backupCurrentSaveIfPresent(activity);
                            writeBytesAtomically(activity.getFilesDir(), getSaveFile(activity), data);
                            String ok = String.format(Locale.US,
                                    "存档已导入：角色 %d 名 · 道具 %d 种 · 主线 %d 章",
                                    s.charCount, s.itemCount, s.chapterCount);
                            appendLog(ok);
                            showToast(activity, ok);
                            refreshSaveDialogSummary(activity);
                        } catch (Throwable e) {
                            String err = "写入导入存档失败: " + e.getMessage();
                            appendLog(err);
                            showToast(activity, err);
                        }
                    })
                    .show();
        } catch (Throwable t) {
            String msg = "读取导入存档失败: " + t.getMessage();
            appendLog(msg);
            showToast(activity, msg);
        }
    }

    private static void confirmRestoreLatestBackup(Activity activity) {
        File backup = getLatestBackupFile(activity);
        if (!backup.isFile() || backup.length() <= 0) {
            showToast(activity, "暂无可恢复的自动备份");
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("恢复上次自动备份？")
                .setMessage("将用备份文件 (" + formatSizeBytes(backup.length()) + ") 还原当前的 offline-save-v1.pb。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认恢复", (d, w) -> {
                    try {
                        byte[] data = readAllBytes(backup);
                        SaveSummary s = parseAndValidateSave(data);
                        if (!s.valid) {
                            showToast(activity, "备份文件校验失败: " + s.error);
                            return;
                        }
                        writeBytesAtomically(activity.getFilesDir(), getSaveFile(activity), data);
                        String ok = String.format(Locale.US,
                                "已恢复备份：角色 %d 名 · 道具 %d 种 · 主线 %d 章",
                                s.charCount, s.itemCount, s.chapterCount);
                        appendLog(ok);
                        showToast(activity, ok);
                        refreshSaveDialogSummary(activity);
                    } catch (Throwable t) {
                        String err = "恢复备份失败: " + t.getMessage();
                        appendLog(err);
                        showToast(activity, err);
                    }
                })
                .show();
    }

    private static void confirmResetToGrowthSave(Activity activity) {
        new AlertDialog.Builder(activity)
                .setTitle("重置为 4 角色初始养成档？")
                .setMessage("会先自动备份当前存档，然后移除 offline-save-v1.pb。\n下次进入游戏将从原版 4 角色初始养成状态重新开始。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认重置", (d, w) -> {
                    try {
                        backupCurrentSaveIfPresent(activity);
                        File saveFile = getSaveFile(activity);
                        if (saveFile.exists() && !saveFile.delete()) {
                            throw new IOException("无法删除现有存档文件");
                        }
                        appendLog("已重置为 4 角色初始养成档（原档已备份）");
                        showToast(activity, "已重置为初始养成档，原档已自动备份");
                        refreshSaveDialogSummary(activity);
                    } catch (Throwable t) {
                        String err = "重置存档失败: " + t.getMessage();
                        appendLog(err);
                        showToast(activity, err);
                    }
                })
                .show();
    }

    private static void backupCurrentSaveIfPresent(Context ctx) throws IOException {
        File saveFile = getSaveFile(ctx);
        if (!saveFile.isFile() || saveFile.length() <= 0) {
            return;
        }
        byte[] existing = readAllBytes(saveFile);
        File backupDir = getSaveBackupDir(ctx);
        if (!backupDir.isDirectory() && !backupDir.mkdirs()) {
            throw new IOException("无法创建存档备份目录");
        }
        writeBytesAtomically(backupDir, getLatestBackupFile(ctx), existing);
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File stamped = new File(backupDir, "save-" + ts + ".pb");
        writeBytesAtomically(backupDir, stamped, existing);
        pruneOldStampedBackups(backupDir, 5);
    }

    private static void pruneOldStampedBackups(File backupDir, int keep) {
        try {
            File[] files = backupDir.listFiles((dir, name) ->
                    name != null && name.startsWith("save-") && name.endsWith(".pb"));
            if (files == null || files.length <= keep) return;
            Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (int i = keep; i < files.length; i++) {
                files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void writeBytesAtomically(File parentDir, File target, byte[] data) throws IOException {
        if (!parentDir.isDirectory() && !parentDir.mkdirs()) {
            throw new IOException("无法创建目标目录: " + parentDir.getAbsolutePath());
        }
        File tmp = new File(parentDir, SAVE_TMP_NAME);
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {
                }
            }
            if (target.exists() && !target.delete()) {
                // 在 POSIX 上 renameTo 可直接覆盖，仅作容错
            }
            if (!tmp.renameTo(target)) {
                // fallback: 直接覆盖写
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(data);
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (Throwable ignored) {
                    }
                }
                tmp.delete();
            }
        } finally {
            if (tmp.exists()) {
                tmp.delete();
            }
        }
    }

    private static byte[] readAssetBytes(Context ctx, String assetPath) throws IOException {
        try (InputStream is = ctx.getAssets().open(assetPath)) {
            return readAllBytesBounded(is, MAX_SAVE_BYTES);
        }
    }

    private static byte[] readAllBytesBounded(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = is.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("文件超过离线存档 2 MB 上限");
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static String formatSizeBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < MB) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (double) MB);
    }

    // ==================== 轻量零依赖 Protobuf 存档校验与摘要解析器 ====================

    private static final class SaveSummary {
        boolean valid = false;
        String error = "";
        long basicId = -1;
        long bagId = -1;
        long stageId = -1;
        long socialId = -1;
        String playerName = "";
        long playerLv = 0;
        long vipLv = 0;
        int itemCount = 0;
        int charCount = 0;
        int maxLvCharCount = 0;
        int femdomCharCount = 0;
        int limitBreakCharCount = 0;
        int jigsawTotalCount = 0;
        int jigsawUnlockedCount = 0;
        int titleCount = 0;
        int chapterCount = 0;
        int eventChapterCount = 0;
    }

    private static final class PbCursor {
        final byte[] buf;
        int pos;
        final int end;

        PbCursor(byte[] buf, int start, int end) {
            this.buf = buf;
            this.pos = start;
            this.end = end;
        }

        boolean hasMore() {
            return pos < end;
        }

        long readVarint() throws IOException {
            long result = 0;
            int shift = 0;
            while (pos < end) {
                int b = buf[pos++] & 0xFF;
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
                if (shift > 63) {
                    throw new IOException("varint 溢出");
                }
            }
            throw new IOException("varint 截断");
        }

        void skipValue(int wireType) throws IOException {
            switch (wireType) {
                case 0:
                    readVarint();
                    break;
                case 1:
                    if (pos + 8 > end) throw new IOException("fixed64 截断");
                    pos += 8;
                    break;
                case 2:
                    long len = readVarint();
                    if (len < 0 || pos + len > end) throw new IOException("长度字段越界");
                    pos += (int) len;
                    break;
                case 5:
                    if (pos + 4 > end) throw new IOException("fixed32 截断");
                    pos += 4;
                    break;
                default:
                    throw new IOException("非法 wireType=" + wireType);
            }
        }
    }

    private static SaveSummary parseAndValidateSave(byte[] data) {
        SaveSummary s = new SaveSummary();
        if (data == null || data.length == 0) {
            s.error = "文件为空";
            return s;
        }
        if (data.length > MAX_SAVE_BYTES) {
            s.error = "超过 2 MB 上限";
            return s;
        }
        try {
            PbCursor top = new PbCursor(data, 0, data.length);
            while (top.hasMore()) {
                long tag = top.readVarint();
                int field = (int) (tag >>> 3);
                int wt = (int) (tag & 7);
                if (field <= 0) {
                    s.error = "非法字段号 0";
                    return s;
                }
                if (wt == 2 && (field == 1 || field == 2 || field == 3 || field == 4)) {
                    long len = top.readVarint();
                    if (len < 0 || top.pos + len > top.end) {
                        s.error = "子消息越界";
                        return s;
                    }
                    int subStart = top.pos;
                    int subEnd = subStart + (int) len;
                    top.pos = subEnd;
                    if (field == 1) {
                        parseBasicSection(data, subStart, subEnd, s);
                    } else if (field == 2) {
                        parseBagSection(data, subStart, subEnd, s);
                    } else if (field == 3) {
                        parseStageSection(data, subStart, subEnd, s);
                    } else {
                        parseSocialSection(data, subStart, subEnd, s);
                    }
                } else {
                    top.skipValue(wt);
                }
            }
            if (s.basicId != 1 || s.bagId != 1 || s.stageId != 1 || s.socialId != 1) {
                s.error = String.format(Locale.US,
                        "核心区段 Id 异常 (Basic=%d, Bag=%d, Stage=%d, Social=%d，均需为 1)",
                        s.basicId, s.bagId, s.stageId, s.socialId);
                return s;
            }
            s.valid = true;
            return s;
        } catch (Throwable t) {
            s.error = "Protobuf 格式错误: " + t.getMessage();
            return s;
        }
    }

    private static void parseBasicSection(byte[] data, int start, int end, SaveSummary s) throws IOException {
        PbCursor c = new PbCursor(data, start, end);
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 1 && wt == 0) {
                s.basicId = c.readVarint();
            } else if (f == 3 && wt == 2) {
                long len = c.readVarint();
                if (len < 0 || c.pos + len > c.end) throw new IOException("Basic.Name 越界");
                s.playerName = new String(data, c.pos, (int) len, StandardCharsets.UTF_8);
                c.pos += (int) len;
            } else if (f == 8 && wt == 0) {
                s.playerLv = c.readVarint();
            } else if (f == 9 && wt == 0) {
                s.vipLv = c.readVarint();
            } else {
                c.skipValue(wt);
            }
        }
    }

    private static void parseBagSection(byte[] data, int start, int end, SaveSummary s) throws IOException {
        PbCursor c = new PbCursor(data, start, end);
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 1 && wt == 0) {
                s.bagId = c.readVarint();
            } else if (f == 2 && wt == 2) {
                c.skipValue(wt);
                s.itemCount++;
            } else if (f == 3 && wt == 2) {
                long len = c.readVarint();
                if (len < 0 || c.pos + len > c.end) throw new IOException("Char 越界");
                int cStart = c.pos;
                int cEnd = cStart + (int) len;
                c.pos = cEnd;
                s.charCount++;
                inspectCharStats(data, cStart, cEnd, s);
            } else if (f == 4 && wt == 2) {
                long len = c.readVarint();
                if (len < 0 || c.pos + len > c.end) throw new IOException("JigsawSave 越界");
                int jStart = c.pos;
                int jEnd = jStart + (int) len;
                c.pos = jEnd;
                inspectJigsawSaveStats(data, jStart, jEnd, s);
            } else if (f == 6 && wt == 2) {
                long len = c.readVarint();
                if (len < 0 || c.pos + len > c.end) throw new IOException("Titles 越界");
                PbCursor tc = new PbCursor(data, c.pos, c.pos + (int) len);
                c.pos += (int) len;
                while (tc.hasMore()) {
                    tc.readVarint();
                    s.titleCount++;
                }
            } else {
                c.skipValue(wt);
            }
        }
    }

    private static void inspectCharStats(byte[] data, int start, int end, SaveSummary s) throws IOException {
        PbCursor c = new PbCursor(data, start, end);
        boolean isMaxLv = false;
        boolean hasFemdom = false;
        boolean hasLb = false;
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 4 && wt == 0) {
                if (c.readVarint() >= 2L) hasFemdom = true;
            } else if (f == 7 && wt == 0) {
                if (c.readVarint() >= 60L) isMaxLv = true;
            } else if (f == 16 && wt == 2) {
                long len = c.readVarint();
                if (len < 0 || c.pos + len > c.end) throw new IOException("LimitBreak 越界");
                if (len > 0) hasLb = true;
                c.pos += (int) len;
            } else {
                c.skipValue(wt);
            }
        }
        if (isMaxLv) s.maxLvCharCount++;
        if (hasFemdom) s.femdomCharCount++;
        if (hasLb) s.limitBreakCharCount++;
    }

    private static void inspectJigsawSaveStats(byte[] data, int start, int end, SaveSummary s) throws IOException {
        PbCursor c = new PbCursor(data, start, end);
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 1 && wt == 2) {
                long len = c.readVarint();
                if (len < 0 || c.pos + len > c.end) throw new IOException("JigsawRec 越界");
                PbCursor r = new PbCursor(data, c.pos, c.pos + (int) len);
                c.pos += (int) len;
                s.jigsawTotalCount++;
                long flag = 0;
                while (r.hasMore()) {
                    long rt = r.readVarint();
                    int rf = (int) (rt >>> 3);
                    int rwt = (int) (rt & 7);
                    if (rf == 2 && rwt == 0) {
                        flag = r.readVarint();
                    } else {
                        r.skipValue(rwt);
                    }
                }
                if ((flag & 0xFFFEL) == 0xFFFEL) {
                    s.jigsawUnlockedCount++;
                }
            } else {
                c.skipValue(wt);
            }
        }
    }

    private static void parseStageSection(byte[] data, int start, int end, SaveSummary s) throws IOException {
        PbCursor c = new PbCursor(data, start, end);
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 1 && wt == 0) {
                s.stageId = c.readVarint();
            } else if (f == 2 && wt == 2) {
                c.skipValue(wt);
                s.chapterCount++;
            } else if (f == 23 && wt == 2) {
                c.skipValue(wt);
                s.eventChapterCount++;
            } else {
                c.skipValue(wt);
            }
        }
    }

    private static void parseSocialSection(byte[] data, int start, int end, SaveSummary s) throws IOException {
        PbCursor c = new PbCursor(data, start, end);
        while (c.hasMore()) {
            long tag = c.readVarint();
            int f = (int) (tag >>> 3);
            int wt = (int) (tag & 7);
            if (f == 1 && wt == 0) {
                s.socialId = c.readVarint();
            } else {
                c.skipValue(wt);
            }
        }
    }
}
