#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""跨平台一键构建与校验脚本：将离线资源导入能力直接融入原版启动页 (LicenseActivity)。

默认变体 `--variant import`（原版界面直嵌模式）：
  1. 仅用 apktool 内置 SmaliDecoder 反汇编未加固的 classes4.dex（完全不碰 AppGuard 加固壳）
  2. 对 classes4.dex 施加最小确定性 smali 补丁：
     - 将原版「资源准备」卡片中的「下载／补齐资源」改为「导入资源」并指向 OfflineResourceBridge
     - 挂载「选资源包 / 存储权限 / 删本地包 / 导入日志」紧凑工具栏与生命周期回调
     - 同步清理界面提示语中残留的「下载／补齐资源」文案
  3. 用 SmaliBuilder (API 24) 回编 classes4.dex
  4. 用 javac (-source 8 -target 8) + d8 (--min-api 24) 编译 OfflineResourceBridge.java 为 classes5.dex
  5. 以原始 base.apk 为基底，单次合成最小补丁包：仅替换 classes4.dex 并追加 classes5.dex，
     AndroidManifest.xml / resources.arsc / res/ / assets/ / lib/ / classes.dex~classes3.dex 全部字节级零改动
  6. zipalign -p -f 4 对齐 + apksigner (--min-sdk-version 24) v1/v2 签名 + apksigner verify
  7. 全量条目 SHA-256 比对断言

可选变体 `--variant probe`：构建最小探针包，用于验证新版本加固是否放行新增 classes5.dex。

用法示例：
  python scripts/build.py \\
      --variant import \\
      --base-apk base.apk \\
      --sdk-root /path/to/android-sdk \\
      --apktool /path/to/apktool.jar \\
      --keystore /path/to/tkfm.jks \\
      --ks-pass <password> \\
      --out tkfm-import.apk
"""
import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

PROBE_ACTIVITY_SNIPPET = """        <activity android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden" android:exported="true" android:label="TKFM PROBE" android:launchMode="singleTask" android:name="com.tkfm.tools.ProbeActivity" android:theme="@android:style/Theme.Material.Light">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>"""

SIG_ENTRY_RE = re.compile(r'^META-INF/[^/]+\.(SF|RSA|DSA|EC)$')

DEX4_HELPER_JAVA = r"""
import brut.androlib.src.SmaliBuilder;
import brut.androlib.src.SmaliDecoder;
import brut.directory.ExtFile;
import java.io.File;

public class Dex4Helper {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if ("decode".equals(mode)) {
            SmaliDecoder.decode(new File(args[1]), new File(args[2]), "classes4.dex", false, Integer.parseInt(args[3]));
        } else if ("build".equals(mode)) {
            SmaliBuilder.build(new ExtFile(args[1]), new File(args[2]), Integer.parseInt(args[3]));
        } else {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }
}
""".strip()


def smali_escape(text: str) -> str:
    """将任意文本编码为 smali 字符串字面量（非 ASCII 字符转为小写 \\uXXXX）。"""
    out = []
    for ch in text:
        code = ord(ch)
        if ch == '\\':
            out.append('\\\\')
        elif ch == '"':
            out.append('\\"')
        elif ch == '\n':
            out.append('\\n')
        elif ch == '\r':
            out.append('\\r')
        elif ch == '\t':
            out.append('\\t')
        elif 0x20 <= code <= 0x7E:
            out.append(ch)
        else:
            out.append(f'\\u{code:04x}')
    return ''.join(out)


def replace_exact(content: str, target: str, replacement: str, desc: str) -> str:
    count = content.count(target)
    if count != 1:
        raise RuntimeError(f'smali 补丁定位失败 [{desc}]：期望命中 1 次，实际命中 {count} 次')
    return content.replace(target, replacement, 1)


def patch_classes4_smali(smali_root: Path):
    pkg = smali_root / 'com' / 'pinkcore' / 'tkfm' / 'offline'

    # 1. LicenseActivity.smali：替换「下载／补齐资源」文案 + 挂载生命周期回调钩子
    la_path = pkg / 'LicenseActivity.smali'
    la = la_path.read_text(encoding='utf-8')

    la = replace_exact(
        la,
        f'const-string v11, "{smali_escape("下载／补齐资源")}"',
        f'const-string v11, "{smali_escape("导入资源")}"',
        'LicenseActivity 按钮文案改为导入资源',
    )

    la = replace_exact(
        la,
        '    invoke-super {p0, p1, p2, p3}, Landroid/app/Activity;->onActivityResult(IILandroid/content/Intent;)V\n',
        '    invoke-super {p0, p1, p2, p3}, Landroid/app/Activity;->onActivityResult(IILandroid/content/Intent;)V\n\n'
        '    invoke-static {p0, p1, p2, p3}, Lcom/tkfm/tools/OfflineResourceBridge;->onActivityResult(Landroid/app/Activity;IILandroid/content/Intent;)Z\n\n'
        '    move-result v0\n\n'
        '    if-eqz v0, :cond_tkfm_ar\n\n'
        '    return-void\n\n'
        '    :cond_tkfm_ar\n',
        'LicenseActivity.onActivityResult 拦截 SAF 选包回调',
    )

    la = replace_exact(
        la,
        '    const-string v0, "launcher-info"\n\n'
        '    invoke-direct {v2, v3, v0}, Ljava/lang/Thread;-><init>(Ljava/lang/Runnable;Ljava/lang/String;)V\n\n'
        '    invoke-virtual {v2}, Ljava/lang/Thread;->start()V\n\n'
        '    return-void\n',
        '    const-string v0, "launcher-info"\n\n'
        '    invoke-direct {v2, v3, v0}, Ljava/lang/Thread;-><init>(Ljava/lang/Runnable;Ljava/lang/String;)V\n\n'
        '    invoke-virtual {v2}, Ljava/lang/Thread;->start()V\n\n'
        '    invoke-static/range {p0 .. p0}, Lcom/tkfm/tools/OfflineResourceBridge;->onActivityCreated(Landroid/app/Activity;)V\n\n'
        '    return-void\n',
        'LicenseActivity.onCreate 挂载本地资源导入工具栏',
    )

    la = replace_exact(
        la,
        '.method public onDestroy()V\n'
        '    .locals 2\n',
        '.method public onDestroy()V\n'
        '    .locals 2\n\n'
        '    invoke-static {p0}, Lcom/tkfm/tools/OfflineResourceBridge;->onActivityDestroyed(Landroid/app/Activity;)V\n',
        'LicenseActivity.onDestroy 解绑 UI 引用',
    )

    la = replace_exact(
        la,
        '    invoke-virtual {v0}, Lcom/pinkcore/tkfm/offline/f;->d()V\n\n'
        '    :cond_2\n'
        '    return-void\n'
        '.end method',
        '    invoke-virtual {v0}, Lcom/pinkcore/tkfm/offline/f;->d()V\n\n'
        '    :cond_2\n'
        '    invoke-static {p0}, Lcom/tkfm/tools/OfflineResourceBridge;->onActivityResumed(Landroid/app/Activity;)V\n\n'
        '    return-void\n'
        '.end method\n\n'
        '.method public onRequestPermissionsResult(I[Ljava/lang/String;[I)V\n'
        '    .locals 0\n\n'
        '    invoke-super {p0, p1, p2, p3}, Landroid/app/Activity;->onRequestPermissionsResult(I[Ljava/lang/String;[I)V\n\n'
        '    invoke-static {p0, p1, p2, p3}, Lcom/tkfm/tools/OfflineResourceBridge;->onRequestPermissionsResult(Landroid/app/Activity;I[Ljava/lang/String;[I)Z\n\n'
        '    return-void\n'
        '.end method',
        'LicenseActivity.onResume 刷新状态并新增 onRequestPermissionsResult',
    )
    la_path.write_text(la, encoding='utf-8')

    # 2. I.smali：将原「下载／补齐资源」点击事件 (pswitch_0) 彻底改为本地「导入资源」
    i_path = pkg / 'I.smali'
    i_txt = i_path.read_text(encoding='utf-8')
    i_target = (
        '    :pswitch_0\n'
        '    iget-object p1, p0, Lcom/pinkcore/tkfm/offline/I;->b:Lcom/pinkcore/tkfm/offline/V;\n\n'
        f'    const-string v0, "{smali_escape("正在检查所需文件…")}"\n\n'
        '    invoke-virtual {p1, v0}, Lcom/pinkcore/tkfm/offline/V;->b(Ljava/lang/String;)Z\n\n'
        '    move-result v0\n\n'
        '    if-nez v0, :cond_0\n\n'
        '    goto :goto_1\n\n'
        '    :cond_0\n'
        '    const/4 v0, 0x0\n\n'
        '    iput-boolean v0, p1, Lcom/pinkcore/tkfm/offline/V;->i:Z\n\n'
        '    new-instance v0, Ljava/lang/Thread;\n\n'
        '    new-instance v1, Lcom/pinkcore/tkfm/offline/J;\n\n'
        '    const/4 v2, 0x2\n\n'
        '    invoke-direct {v1, p1, v2}, Lcom/pinkcore/tkfm/offline/J;-><init>(Lcom/pinkcore/tkfm/offline/V;I)V\n\n'
        '    const-string v2, "official-resource-plan"\n\n'
        '    invoke-direct {v0, v1, v2}, Ljava/lang/Thread;-><init>(Ljava/lang/Runnable;Ljava/lang/String;)V\n\n'
        '    iput-object v0, p1, Lcom/pinkcore/tkfm/offline/V;->m:Ljava/lang/Thread;\n\n'
        '    invoke-virtual {v0}, Ljava/lang/Thread;->start()V\n\n'
        '    :goto_1\n'
        '    return-void\n'
    )
    i_repl = (
        '    :pswitch_0\n'
        '    iget-object p1, p0, Lcom/pinkcore/tkfm/offline/I;->b:Lcom/pinkcore/tkfm/offline/V;\n\n'
        '    iget-object p1, p1, Lcom/pinkcore/tkfm/offline/V;->a:Landroid/app/Activity;\n\n'
        '    invoke-static {p1}, Lcom/tkfm/tools/OfflineResourceBridge;->onImportButtonClicked(Landroid/app/Activity;)V\n\n'
        '    return-void\n'
    )
    i_txt = replace_exact(i_txt, i_target, i_repl, 'I.smali 替换下载补齐点击事件为本地导入')
    i_path.write_text(i_txt, encoding='utf-8')

    # 3. S.smali：导入中点击原版「取消处理」按钮优先停止本地导入
    s_path = pkg / 'S.smali'
    s_txt = s_path.read_text(encoding='utf-8')
    s_txt = replace_exact(
        s_txt,
        '.method public final onClick(Landroid/view/View;)V\n'
        '    .locals 8\n',
        '.method public final onClick(Landroid/view/View;)V\n'
        '    .locals 8\n\n'
        '    invoke-static {}, Lcom/tkfm/tools/OfflineResourceBridge;->onCancelButtonClicked()Z\n\n'
        '    move-result v0\n\n'
        '    if-eqz v0, :cond_tkfm_cancel\n\n'
        '    return-void\n\n'
        '    :cond_tkfm_cancel\n',
        'S.smali 挂载取消处理回调',
    )
    s_path.write_text(s_txt, encoding='utf-8')

    # 4. V.smali：本地导入进行中时 V.f() 返回 true（自动联动返回键保护与按钮防并发）
    v_path = pkg / 'V.smali'
    v_txt = v_path.read_text(encoding='utf-8')
    v_txt = replace_exact(
        v_txt,
        '.method public final f()Z\n'
        '    .locals 2\n\n'
        '    const-class v0, Lcom/pinkcore/tkfm/offline/V;\n',
        '.method public final f()Z\n'
        '    .locals 2\n\n'
        '    invoke-static {}, Lcom/tkfm/tools/OfflineResourceBridge;->isImporting()Z\n\n'
        '    move-result v0\n\n'
        '    if-eqz v0, :cond_tkfm_imp\n\n'
        '    const/4 v0, 0x1\n\n'
        '    return v0\n\n'
        '    :cond_tkfm_imp\n'
        '    const-class v0, Lcom/pinkcore/tkfm/offline/V;\n',
        'V.f() 联动本地导入忙碌态',
    )
    v_path.write_text(v_txt, encoding='utf-8')

    # 5. 清理残留的「下载／补齐资源」引导文案
    b1_path = pkg / 'b.1.smali'
    b1_txt = b1_path.read_text(encoding='utf-8')
    b1_txt = replace_exact(
        b1_txt,
        f'"{smali_escape(chr(10) + "资源目录需要重新准备，请点下载／补齐资源。")}"',
        f'"{smali_escape(chr(10) + "资源目录需要重新准备，请点「导入资源」。")}"',
        'b.1.smali 提示语 1',
    )
    b1_txt = replace_exact(
        b1_txt,
        f'"{smali_escape(chr(10) + "请点下载／补齐资源。")}"',
        f'"{smali_escape(chr(10) + "请点「导入资源」。")}"',
        'b.1.smali 提示语 2',
    )
    b1_txt = replace_exact(
        b1_txt,
        f'"{smali_escape("资源需要补齐，点按详情")}"',
        f'"{smali_escape("资源需要导入，点按详情")}"',
        'b.1.smali 状态标题',
    )
    b1_path.write_text(b1_txt, encoding='utf-8')

    j_path = pkg / 'J.smali'
    j_txt = j_path.read_text(encoding='utf-8')
    j_txt = replace_exact(
        j_txt,
        f'"{smali_escape("可先检查缺项，再从官网下载补齐绑定的 r003 资源。")}"',
        f'"{smali_escape("可点「导入资源」直接导入本地 tkfm-resources.zip，导完自动就绪无需二次补齐。")}"',
        'J.smali 未就绪详情提示',
    )
    j_path.write_text(j_txt, encoding='utf-8')

    u1_path = pkg / 'u.1.smali'
    u1_txt = u1_path.read_text(encoding='utf-8')
    old_help = smali_escape('检查资源可查看缺项和下载量；下载／补齐资源仅处理绑定版本，正确文件保留。')
    new_help = smali_escape('检查资源可核对缺项；导入资源可直接导入本地 tkfm-resources.zip 并自动同步就绪，已导入文件自动跳过。')
    u1_txt = replace_exact(u1_txt, old_help, new_help, 'u.1.smali 使用帮助文案')
    u1_path.write_text(u1_txt, encoding='utf-8')

    print('  已精确完成 7 个 smali 文件的最小补丁修改')


def is_signature_entry(name: str) -> bool:
    return name == 'META-INF/MANIFEST.MF' or bool(SIG_ENTRY_RE.match(name))


def is_ascii_path(p: Path) -> bool:
    try:
        str(p).encode('ascii')
        return True
    except UnicodeEncodeError:
        return False


def find_tool(directory: Path, base_name: str) -> Path:
    candidates = [base_name + '.bat', base_name + '.exe', base_name] if os.name == 'nt' else [base_name]
    for name in candidates:
        cand = directory / name
        if cand.is_file():
            return cand
    raise FileNotFoundError(f'在 {directory} 下找不到工具 {base_name}')


def resolve_sdk_tools(sdk_root: Path, build_tools_version: str, compile_sdk: int):
    bt_root = sdk_root / 'build-tools'
    if not bt_root.is_dir():
        raise FileNotFoundError(f'SDK build-tools 目录不存在: {bt_root}')

    if build_tools_version:
        bt_dir = bt_root / build_tools_version
    else:
        versions = sorted([d for d in bt_root.iterdir() if d.is_dir()], key=lambda d: d.name, reverse=True)
        if not versions:
            raise FileNotFoundError(f'未在 {bt_root} 找到任何 build-tools 版本')
        bt_dir = versions[0]

    android_jar = sdk_root / 'platforms' / f'android-{compile_sdk}' / 'android.jar'
    if not android_jar.is_file():
        raise FileNotFoundError(f'找不到 android.jar: {android_jar}')

    return {
        'd8': find_tool(bt_dir, 'd8'),
        'zipalign': find_tool(bt_dir, 'zipalign'),
        'apksigner': find_tool(bt_dir, 'apksigner'),
        'android_jar': android_jar,
    }


def run_cmd(cmd, cwd=None, label=None):
    if label:
        print(f'\n>>> [{label}]', flush=True)
    cmd_str = [str(c) for c in cmd]
    print('  $', ' '.join(cmd_str), flush=True)
    proc = subprocess.run(cmd_str, cwd=str(cwd) if cwd else None)
    if proc.returncode != 0:
        raise RuntimeError(f'命令执行失败 (exit={proc.returncode}): {" ".join(cmd_str)}')


def inject_probe_manifest(manifest_path: Path):
    text = manifest_path.read_text(encoding='utf-8')
    if 'com.tkfm.tools.ProbeActivity' in text:
        print('  AndroidManifest.xml 已包含 ProbeActivity，跳过重复注入')
        return
    idx = text.rfind('</application>')
    if idx < 0:
        raise RuntimeError(f'AndroidManifest.xml 缺少 </application> 标签: {manifest_path}')
    patched = text[:idx] + '\n' + PROBE_ACTIVITY_SNIPPET + '\n    ' + text[idx:]
    manifest_path.write_text(patched, encoding='utf-8')
    print(f'  已注入 ProbeActivity 到 {manifest_path}')


def patch_apk_minimal(base_apk: Path, out_apk: Path, dex5_file: Path,
                      dex4_file: Path = None, manifest_bytes: bytes = None):
    """以 base.apk 为基底，单次写出最小补丁 APK，其余条目字节级与压缩方式原样保留。"""
    dex5_bytes = dex5_file.read_bytes()
    dex4_bytes = dex4_file.read_bytes() if dex4_file else None

    if manifest_bytes is not None:
        print(f'  替换 AndroidManifest.xml: {len(manifest_bytes)} bytes')
    if dex4_bytes is not None:
        print(f'  替换 classes4.dex: {len(dex4_bytes)} bytes')
    print(f'  新增 classes5.dex: {len(dex5_bytes)} bytes')

    dex4_compress_type = zipfile.ZIP_STORED

    with zipfile.ZipFile(base_apk, 'r') as zin, zipfile.ZipFile(out_apk, 'w', allowZip64=True) as zout:
        for info in zin.infolist():
            name = info.filename
            if is_signature_entry(name) or name == 'classes5.dex':
                continue
            if manifest_bytes is not None and name == 'AndroidManifest.xml':
                continue
            if dex4_bytes is not None and name == 'classes4.dex':
                dex4_compress_type = info.compress_type
                continue
            data = zin.read(name)
            new_info = zipfile.ZipInfo(filename=name, date_time=info.date_time)
            new_info.compress_type = info.compress_type
            new_info.external_attr = info.external_attr
            new_info.create_system = info.create_system
            new_info.flag_bits = info.flag_bits & ~0x8
            zout.writestr(new_info, data, compress_type=info.compress_type)

        if manifest_bytes is not None:
            m_info = zipfile.ZipInfo('AndroidManifest.xml')
            m_info.compress_type = zipfile.ZIP_DEFLATED
            zout.writestr(m_info, manifest_bytes, compress_type=zipfile.ZIP_DEFLATED)

        if dex4_bytes is not None:
            d4_info = zipfile.ZipInfo('classes4.dex')
            d4_info.compress_type = dex4_compress_type
            zout.writestr(d4_info, dex4_bytes, compress_type=dex4_compress_type)

        d5_info = zipfile.ZipInfo('classes5.dex')
        d5_info.compress_type = zipfile.ZIP_STORED
        zout.writestr(d5_info, dex5_bytes, compress_type=zipfile.ZIP_STORED)


def hash_apk_entries(apk_path: Path):
    result = {}
    with zipfile.ZipFile(apk_path, 'r') as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            h = hashlib.sha256()
            with zf.open(info, 'r') as f:
                while True:
                    chunk = f.read(1 << 20)
                    if not chunk:
                        break
                    h.update(chunk)
            result[info.filename] = (h.hexdigest(), info.file_size)
    return result


def verify_apk_minimal(base_apk: Path, target_apk: Path, variant: str):
    print('\n>>> [全量校验] 条目 SHA-256 比对', flush=True)
    base = hash_apk_entries(base_apk)
    new = hash_apk_entries(target_apk)

    added = sorted(k for k in new if k not in base)
    removed = sorted(k for k in base if k not in new)
    changed = sorted(k for k in new if k in base and new[k][0] != base[k][0])

    print(f'  原版条目: {len(base)}  产物条目: {len(new)}')
    print('  新增:', ', '.join(added) if added else '(无)')
    print('  删除:', ', '.join(removed) if removed else '(无)')
    print('  变更:', ', '.join(changed) if changed else '(无)')

    arsc_same = 'resources.arsc' in base and 'resources.arsc' in new and base['resources.arsc'][0] == new['resources.arsc'][0]
    manifest_same = 'AndroidManifest.xml' in base and 'AndroidManifest.xml' in new and base['AndroidManifest.xml'][0] == new['AndroidManifest.xml'][0]
    res_changed = sum(1 for k in changed if k.startswith('res/'))
    assets_changed = sum(1 for k in changed if k.startswith('assets/'))
    lib_changed = sum(1 for k in changed if k.startswith('lib/'))
    core_dex_changed = sum(1 for k in changed if k in ('classes.dex', 'classes2.dex', 'classes3.dex'))

    expected_changed_entry = 'classes4.dex' if variant == 'import' else 'AndroidManifest.xml'
    unexpected_added = [k for k in added if k != 'classes5.dex' and not is_signature_entry(k)]
    unexpected_removed = [k for k in removed if not is_signature_entry(k)]
    unexpected_changed = [k for k in changed if k != expected_changed_entry and not is_signature_entry(k)]

    ok = (
        arsc_same
        and 'classes5.dex' in new
        and (expected_changed_entry in changed)
        and (manifest_same if variant == 'import' else not manifest_same)
        and res_changed == 0
        and assets_changed == 0
        and lib_changed == 0
        and core_dex_changed == 0
        and not unexpected_added
        and not unexpected_removed
        and not unexpected_changed
    )

    print(
        f'  resources.arsc 一致={arsc_same}, AndroidManifest.xml 一致={manifest_same}, '
        f'res变更={res_changed}, assets变更={assets_changed}, lib变更={lib_changed}, '
        f'加固dex(1~3)变更={core_dex_changed}'
    )
    if not ok:
        raise RuntimeError(
            f'APK 最小改动校验失败！unexpected_added={unexpected_added}, '
            f'unexpected_removed={unexpected_removed}, unexpected_changed={unexpected_changed}'
        )
    if variant == 'import':
        print('>>> 校验通过：除 classes4.dex（原版启动页最小钩子）、classes5.dex 与签名外，其余全部条目（含 AndroidManifest.xml 与加固壳）字节级零改动。')
    else:
        print('>>> 校验通过：除 AndroidManifest.xml、classes5.dex 与签名外，其余条目字节级零改动。')


def main():
    repo_root = Path(__file__).resolve().parent.parent

    ap = argparse.ArgumentParser(description='一键构建并校验《天下布魔》离线资源导入版 APK')
    ap.add_argument('--variant', choices=('import', 'probe'), default='import',
                    help='构建变体：import=直嵌原版启动页（默认），probe=最小探针')
    ap.add_argument('--base-apk', required=True, type=Path, help='原始 base.apk 路径')
    ap.add_argument('--sdk-root', type=Path, default=Path(os.environ.get('ANDROID_HOME', '')),
                    help='Android SDK 根目录（默认读取 ANDROID_HOME）')
    ap.add_argument('--build-tools', default='', help='指定 build-tools 版本（默认选最新）')
    ap.add_argument('--compile-sdk', type=int, default=34, help='compileSdk 版本（默认 34）')
    ap.add_argument('--min-api', type=int, default=24, help='d8 / smali / apksigner 的 minApi（必须 <= APK minSdk，默认 24）')
    ap.add_argument('--apktool', required=True, type=Path, help='apktool.jar 路径')
    ap.add_argument('--keystore', required=True, type=Path, help='签名 keystore (.jks) 路径')
    ap.add_argument('--ks-pass', required=True, help='keystore 密码')
    ap.add_argument('--key-pass', default=None, help='key 密码（默认与 --ks-pass 相同）')
    ap.add_argument('--key-alias', default=None, help='可选 keystore alias')
    ap.add_argument('--work-dir', type=Path, default=None, help='中间构建目录（必须为纯 ASCII 路径；不填则自动创建临时目录）')
    ap.add_argument('--keep-work', action='store_true', help='构建完成后保留临时工作目录')
    ap.add_argument('--out', required=True, type=Path, help='最终输出已签名 APK 路径')
    args = ap.parse_args()

    if not args.base_apk.is_file():
        raise FileNotFoundError(f'找不到 base.apk: {args.base_apk}')
    if not args.apktool.is_file():
        raise FileNotFoundError(f'找不到 apktool.jar: {args.apktool}')
    if not args.keystore.is_file():
        raise FileNotFoundError(f'找不到 keystore: {args.keystore}')

    tools = resolve_sdk_tools(args.sdk_root.resolve(), args.build_tools, args.compile_sdk)
    src_root = repo_root / 'src' / args.variant
    if not src_root.is_dir():
        raise FileNotFoundError(f'找不到源码目录: {src_root}')

    auto_tmp = args.work_dir is None
    if auto_tmp:
        work_root = Path(tempfile.mkdtemp(prefix='tkfm_build_'))
    else:
        work_root = args.work_dir.resolve()
        work_root.mkdir(parents=True, exist_ok=True)

    if not is_ascii_path(work_root):
        raise ValueError(f'工作目录包含非 ASCII 字符，javac/d8 可能编码异常，请指定纯 ASCII 路径: {work_root}')

    print(f'工作目录: {work_root}')
    try:
        ascii_base = work_root / 'base.apk'
        ascii_apktool = work_root / 'apktool.jar'
        ascii_android_jar = work_root / 'android.jar'
        ascii_src = work_root / 'src'
        shutil.copy2(args.base_apk, ascii_base)
        shutil.copy2(args.apktool, ascii_apktool)
        shutil.copy2(tools['android_jar'], ascii_android_jar)
        if ascii_src.exists():
            shutil.rmtree(ascii_src)
        shutil.copytree(src_root, ascii_src)

        out_classes = work_root / f'out_{args.variant}'
        out_dex5 = work_root / f'dex5_{args.variant}'
        patched_apk = work_root / f'patched_{args.variant}.apk'
        aligned_apk = work_root / f'aligned_{args.variant}.apk'
        signed_apk = work_root / f'signed_{args.variant}.apk'

        for d in (out_classes, out_dex5):
            if d.exists():
                shutil.rmtree(d)
            d.mkdir(parents=True, exist_ok=True)

        # 1. 编译 Java 源码为 classes5.dex
        java_files = sorted(ascii_src.rglob('*.java'))
        if not java_files:
            raise RuntimeError(f'在 {ascii_src} 下未找到任何 .java 文件')
        run_cmd(
            ['javac', '-encoding', 'UTF-8', '-source', '8', '-target', '8',
             '-classpath', ascii_android_jar, '-d', out_classes, *java_files],
            label='1a/5 javac 编译扩展源码',
        )
        class_files = sorted(out_classes.rglob('*.class'))
        if not class_files:
            raise RuntimeError('javac 未产出任何 .class 文件')
        run_cmd(
            [tools['d8'], '--lib', ascii_android_jar, '--min-api', str(args.min_api),
             '--output', out_dex5, *class_files],
            label=f'1b/5 d8 生成 classes5.dex (min-api {args.min_api}, {len(class_files)} classes)',
        )
        dex5_file = out_dex5 / 'classes.dex'
        if not dex5_file.is_file():
            raise RuntimeError(f'd8 未生成 {dex5_file}')

        dex4_file = None
        manifest_bytes = None

        if args.variant == 'import':
            # 2. 仅反汇编未加固的 classes4.dex，施加最小 smali 钩子并回编
            helper_dir = work_root / 'helper'
            helper_dir.mkdir(parents=True, exist_ok=True)
            helper_java = helper_dir / 'Dex4Helper.java'
            helper_java.write_text(DEX4_HELPER_JAVA, encoding='ascii')
            run_cmd(
                ['javac', '-cp', ascii_apktool, '-d', helper_dir, helper_java],
                label='2a/5 编译 classes4 反汇编/回编辅助类',
            )

            smali4_dir = work_root / 'smali_classes4'
            if smali4_dir.exists():
                shutil.rmtree(smali4_dir)
            cp_sep = ';' if os.name == 'nt' else ':'
            helper_cp = f'{helper_dir}{cp_sep}{ascii_apktool}'

            run_cmd(
                ['java', '-cp', helper_cp, 'Dex4Helper', 'decode', ascii_base, smali4_dir, str(args.min_api)],
                label='2b/5 反汇编 classes4.dex（仅离线启动页，不碰加固壳）',
            )

            print('\n>>> [2c/5] 施加原版启动页最小 smali 补丁', flush=True)
            patch_classes4_smali(smali4_dir)

            dex4_file = work_root / 'classes4_patched.dex'
            run_cmd(
                ['java', '-cp', helper_cp, 'Dex4Helper', 'build', smali4_dir, dex4_file, str(args.min_api)],
                label=f'2d/5 回编 classes4.dex (min-api {args.min_api})',
            )
        else:
            # probe 变体：保持原 manifest 注入流程
            work_apktool = work_root / 'work_probe'
            step1_apk = work_root / 'step1_probe.apk'
            run_cmd(
                ['java', '-jar', ascii_apktool, 'd', ascii_base, '-o', work_apktool, '--no-src', '-f'],
                label='2a/5 apktool 反编译（跳过 dex）',
            )
            print('\n>>> [2b/5] 注入 ProbeActivity 到 AndroidManifest.xml', flush=True)
            inject_probe_manifest(work_apktool / 'AndroidManifest.xml')
            run_cmd(
                ['java', '-jar', ascii_apktool, 'b', work_apktool, '-o', step1_apk],
                label='2c/5 apktool 回编译提取二进制 AndroidManifest.xml',
            )
            with zipfile.ZipFile(step1_apk, 'r') as z_s1:
                manifest_bytes = z_s1.read('AndroidManifest.xml')

        # 3. 合成最小补丁 APK
        print('\n>>> [3/5] 合成最小补丁 APK', flush=True)
        patch_apk_minimal(ascii_base, patched_apk, dex5_file, dex4_file=dex4_file, manifest_bytes=manifest_bytes)

        # 4. zipalign + apksigner
        run_cmd(
            [tools['zipalign'], '-p', '-f', '4', patched_apk, aligned_apk],
            label='4a/5 zipalign 对齐',
        )

        key_pass = args.key_pass if args.key_pass is not None else args.ks_pass
        sign_cmd = [
            tools['apksigner'], 'sign',
            '--ks', args.keystore.resolve(),
            '--ks-pass', f'pass:{args.ks_pass}',
            '--key-pass', f'pass:{key_pass}',
            '--min-sdk-version', str(args.min_api),
            '--v1-signing-enabled', 'true',
            '--v2-signing-enabled', 'true',
            '--out', signed_apk,
        ]
        if args.key_alias:
            sign_cmd.extend(['--ks-key-alias', args.key_alias])
        sign_cmd.append(aligned_apk)
        run_cmd(sign_cmd, label='4b/5 apksigner 签名')

        run_cmd(
            [tools['apksigner'], 'verify', '--print-certs', signed_apk],
            label='4c/5 apksigner 验签',
        )

        # 5. 全量条目 SHA-256 断言
        verify_apk_minimal(ascii_base, signed_apk, args.variant)

        args.out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(signed_apk, args.out)
        print(f'\n构建完成: {args.out.resolve()} ({args.out.stat().st_size / 1048576:.1f} MB)')
    finally:
        if auto_tmp and not args.keep_work:
            shutil.rmtree(work_root, ignore_errors=True)
    return 0


if __name__ == '__main__':
    sys.exit(main())
