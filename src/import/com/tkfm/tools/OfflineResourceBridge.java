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
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final int MAX_LOG_CHARS = 32768;
    private static final String TOOLBAR_TAG = "tkfm_offline_import_toolbar";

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
        Activity cur = activityRef.get();
        if (cur == activity) {
            activityRef = new WeakReference<>(null);
            uiRefs = null;
        }
    }

    public static boolean onActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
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

        // 1 行超紧凑工具按钮栏：保留原独立界面除「导入/停止」外的全部 4 项交互
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        int gap = dp(activity, 5);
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

        Button logBtn = createCompactButton(activity, "导入日志");
        logBtn.setOnClickListener(v -> showLogDialog(activity));

        Button[] btns = new Button[]{pickBtn, permBtn, deleteBtn, logBtn};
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
        refs.logBtn = logBtn;
        refs.sourceHint = hint;
    }

    private static Button createCompactButton(Activity activity, String label) {
        Button btn = new Button(activity);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btn.setAllCaps(false);
        btn.setSingleLine(true);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setMinHeight(dp(activity, 32));
        btn.setMinimumHeight(dp(activity, 32));
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        int ph = dp(activity, 4);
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
        Button logBtn;
        TextView sourceHint;
    }
}
