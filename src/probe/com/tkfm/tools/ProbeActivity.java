package com.tkfm.tools;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 最小验证 Activity：不引用任何资源，纯代码构建 UI。
 * 目的：确认 AppGuard 是否允许 APK 中新增 dex。
 */
public class ProbeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 96, 48, 48);
        root.setBackgroundColor(Color.WHITE);

        TextView tv = new TextView(this);
        tv.setTextSize(18);
        tv.setTextColor(Color.rgb(0, 0, 0));
        tv.setText("PROBE OK\n\n"
                + "新增的 classes5.dex 已被成功加载并运行。\n"
                + "说明 AppGuard 不校验 dex 列表，\n"
                + "可以继续安装完整的「导入资源」版本。\n\n"
                + "本页面可以安全关闭。");
        root.addView(tv);

        TextView dbg = new TextView(this);
        dbg.setTextSize(12);
        dbg.setTextColor(Color.GRAY);
        dbg.setText("\n进程: " + android.os.Process.myPid()
                + "\nAndroid: " + android.os.Build.VERSION.RELEASE
                + " (API " + android.os.Build.VERSION.SDK_INT + ")"
                + "\nfvm: " + System.getProperty("java.vm.version"));
        root.addView(dbg);

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        setContentView(sc);
    }
}
