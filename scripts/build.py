#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""跨平台一键构建与校验脚本：在原始 APK 上最小改动追加 ImportActivity 或 ProbeActivity。

流程：
  1. apktool d --no-src 反编译（不碰原有 dex 与加固壳）
  2. 自动向 AndroidManifest.xml 注入 Activity 节点（幂等，含防重建与单任务属性）
  3. javac (-source 8 -target 8) + d8 (--min-api 24) 编译为 classes5.dex（自动包含全部内部类）
  4. apktool b 回编译并仅提取二进制 AndroidManifest.xml
  5. 以原始 base.apk 为基底，单次构建最小补丁包（仅替换 manifest、追加 store 模式 classes5.dex）
  6. zipalign -p -f 4 对齐 + apksigner (--min-sdk-version 24) v1/v2 签名 + apksigner verify
  7. 全量条目 SHA256 比对，断言 resources.arsc / res/ / assets/ / lib/ / 原有 dex 零字节改动

用法示例：
  python scripts/build.py \\
      --variant import \\
      --base-apk base.apk \\
      --sdk-root F:/projects/dsh/sdk \\
      --apktool F:/tools/apktool.jar \\
      --keystore F:/tkfm_build/tkfm.jks \\
      --ks-pass tkfm123 \\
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

ACTIVITY_SNIPPETS = {
    'import_single': """        <activity android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden" android:exported="true" android:launchMode="singleTask" android:name="com.tkfm.tools.ImportActivity" android:theme="@android:style/Theme.Material.Light">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>""",
    'import_dual': """        <activity android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden" android:exported="true" android:label="天下布魔 导入资源" android:launchMode="singleTask" android:name="com.tkfm.tools.ImportActivity" android:theme="@android:style/Theme.Material.Light">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>""",
    'probe': """        <activity android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden" android:exported="true" android:label="TKFM PROBE" android:launchMode="singleTask" android:name="com.tkfm.tools.ProbeActivity" android:theme="@android:style/Theme.Material.Light">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>""",
}

GAME_LAUNCHER_ACTIVITY = 'com.pinkcore.tkfm.offline.LicenseActivity'

ACTIVITY_CLASS = {
    'import': 'com.tkfm.tools.ImportActivity',
    'probe': 'com.tkfm.tools.ProbeActivity',
}

SIG_ENTRY_RE = re.compile(r'^META-INF/[^/]+\.(SF|RSA|DSA|EC)$')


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


def strip_game_launcher_filter(text: str) -> str:
    """移除原游戏入口 LicenseActivity 的 MAIN/LAUNCHER intent-filter，实现单桌面图标。"""
    act_pattern = re.compile(
        r'(<activity\b[^>]*android:name="' + re.escape(GAME_LAUNCHER_ACTIVITY) + r'"[^>]*>)(.*?)(</activity>)',
        re.DOTALL,
    )
    m = act_pattern.search(text)
    if not m:
        raise RuntimeError(f'AndroidManifest.xml 中找不到原游戏入口 {GAME_LAUNCHER_ACTIVITY}')

    open_tag, body, close_tag = m.group(1), m.group(2), m.group(3)
    filter_pattern = re.compile(r'\s*<intent-filter\b[^>]*>.*?</intent-filter>\s*', re.DOTALL)

    def drop_launcher_filter(fm):
        blk = fm.group(0)
        if 'android.intent.action.MAIN' in blk and 'android.intent.category.LAUNCHER' in blk:
            return ''
        return blk

    new_body, _ = filter_pattern.subn(drop_launcher_filter, body)
    if new_body == body:
        print(f'  {GAME_LAUNCHER_ACTIVITY} 已不含 LAUNCHER intent-filter，跳过移除')
        return text

    replacement = open_tag + new_body + close_tag if new_body.strip() else open_tag[:-1] + '/>'
    print(f'  已移除 {GAME_LAUNCHER_ACTIVITY} 的桌面 LAUNCHER 入口（转为由 ImportActivity 自动路由）')
    return text[:m.start()] + replacement + text[m.end():]


def inject_manifest(manifest_path: Path, variant: str, dual_icon: bool = False):
    text = manifest_path.read_text(encoding='utf-8')
    cls_name = ACTIVITY_CLASS[variant]

    if variant == 'import' and not dual_icon:
        text = strip_game_launcher_filter(text)

    if cls_name in text:
        print(f'  AndroidManifest.xml 已包含 {cls_name}，跳过重复注入')
        manifest_path.write_text(text, encoding='utf-8')
        return

    if variant == 'import':
        snippet = ACTIVITY_SNIPPETS['import_dual' if dual_icon else 'import_single']
    else:
        snippet = ACTIVITY_SNIPPETS['probe']

    idx = text.rfind('</application>')
    if idx < 0:
        raise RuntimeError(f'AndroidManifest.xml 缺少 </application> 标签: {manifest_path}')
    patched = text[:idx] + '\n' + snippet + '\n    ' + text[idx:]
    manifest_path.write_text(patched, encoding='utf-8')
    mode_desc = '双图标模式' if (variant == 'import' and dual_icon) else ('单图标智能路由模式' if variant == 'import' else 'probe 模式')
    print(f'  已注入 {cls_name} ({mode_desc}) 到 {manifest_path}')


def patch_apk_minimal(base_apk: Path, step1_apk: Path, dex_file: Path, out_apk: Path):
    """以 base.apk 为基底，单次写出最小补丁包：仅替换 AndroidManifest.xml 并追加 classes5.dex。"""
    with zipfile.ZipFile(step1_apk, 'r') as z_step1:
        manifest_bytes = z_step1.read('AndroidManifest.xml')
    dex_bytes = dex_file.read_bytes()

    print(f'  二进制 AndroidManifest.xml: {len(manifest_bytes)} bytes')
    print(f'  新增 classes5.dex: {len(dex_bytes)} bytes')

    with zipfile.ZipFile(base_apk, 'r') as zin, zipfile.ZipFile(out_apk, 'w', allowZip64=True) as zout:
        for info in zin.infolist():
            name = info.filename
            # 跳过待替换的 manifest、可能存在的旧 classes5.dex、以及旧签名文件（由 apksigner 重签）
            if name in ('AndroidManifest.xml', 'classes5.dex') or is_signature_entry(name):
                continue
            data = zin.read(name)
            new_info = zipfile.ZipInfo(filename=name, date_time=info.date_time)
            new_info.compress_type = info.compress_type
            new_info.external_attr = info.external_attr
            new_info.create_system = info.create_system
            new_info.flag_bits = info.flag_bits & ~0x8  # 清除 Data Descriptor 标记
            zout.writestr(new_info, data, compress_type=info.compress_type)

        # 写入新二进制 AndroidManifest.xml（deflate）
        m_info = zipfile.ZipInfo('AndroidManifest.xml')
        m_info.compress_type = zipfile.ZIP_DEFLATED
        zout.writestr(m_info, manifest_bytes, compress_type=zipfile.ZIP_DEFLATED)

        # 追加 classes5.dex（store 模式，便于后续 zipalign 对齐）
        d_info = zipfile.ZipInfo('classes5.dex')
        d_info.compress_type = zipfile.ZIP_STORED
        zout.writestr(d_info, dex_bytes, compress_type=zipfile.ZIP_STORED)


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


def verify_apk_minimal(base_apk: Path, target_apk: Path):
    print('\n>>> [7/7] 全量条目 SHA256 比对校验', flush=True)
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
    res_changed = sum(1 for k in changed if k.startswith('res/'))
    assets_changed = sum(1 for k in changed if k.startswith('assets/'))
    lib_changed = sum(1 for k in changed if k.startswith('lib/'))
    dex_changed = sum(1 for k in changed if re.match(r'^classes\d*\.dex$', k))

    unexpected_added = [k for k in added if k != 'classes5.dex' and not is_signature_entry(k)]
    unexpected_removed = [k for k in removed if not is_signature_entry(k)]
    unexpected_changed = [k for k in changed if k != 'AndroidManifest.xml' and not is_signature_entry(k)]

    ok = (
        arsc_same
        and 'classes5.dex' in new
        and 'AndroidManifest.xml' in changed
        and res_changed == 0
        and assets_changed == 0
        and lib_changed == 0
        and dex_changed == 0
        and not unexpected_added
        and not unexpected_removed
        and not unexpected_changed
    )

    print(f'  resources.arsc 一致={arsc_same}, res变更={res_changed}, assets变更={assets_changed}, '
          f'lib变更={lib_changed}, 原dex变更={dex_changed}')
    if not ok:
        raise RuntimeError(
            f'APK 最小改动校验失败！unexpected_added={unexpected_added}, '
            f'unexpected_removed={unexpected_removed}, unexpected_changed={unexpected_changed}'
        )
    print('>>> 校验通过：除 AndroidManifest.xml、classes5.dex 与签名外，其余条目字节级零改动。')


def main():
    repo_root = Path(__file__).resolve().parent.parent

    ap = argparse.ArgumentParser(description='一键构建并校验《天下布魔》离线资源导入版 APK')
    ap.add_argument('--variant', choices=('import', 'probe'), default='import', help='构建变体')
    ap.add_argument('--dual-icon', action='store_true', help='保留原版与导入器两个桌面图标（默认单桌面图标智能路由）')
    ap.add_argument('--base-apk', required=True, type=Path, help='原始 base.apk 路径')
    ap.add_argument('--sdk-root', type=Path, default=Path(os.environ.get('ANDROID_HOME', '')),
                    help='Android SDK 根目录（默认读取 ANDROID_HOME）')
    ap.add_argument('--build-tools', default='', help='指定 build-tools 版本（默认选最新）')
    ap.add_argument('--compile-sdk', type=int, default=34, help='compileSdk 版本（默认 34）')
    ap.add_argument('--min-api', type=int, default=24, help='d8 与 apksigner 的 minApi（必须 <= APK minSdk，默认 24）')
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
        # 将可能处于中文路径下的输入复制到纯 ASCII 工作目录（android.jar / apktool.jar / 源码 / base.apk）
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

        work_apktool = work_root / f'work_{args.variant}'
        out_classes = work_root / f'out_{args.variant}'
        out_dex = work_root / f'dex_{args.variant}'
        step1_apk = work_root / f'step1_{args.variant}.apk'
        patched_apk = work_root / f'patched_{args.variant}.apk'
        aligned_apk = work_root / f'aligned_{args.variant}.apk'
        signed_apk = work_root / f'signed_{args.variant}.apk'

        for d in (out_classes, out_dex):
            if d.exists():
                shutil.rmtree(d)
            d.mkdir(parents=True, exist_ok=True)

        # 1. 反编译（跳过 dex）
        run_cmd(
            ['java', '-jar', ascii_apktool, 'd', ascii_base, '-o', work_apktool, '--no-src', '-f'],
            label='1/7 apktool 反编译（跳过 dex）',
        )

        # 2. 注入 manifest
        print('\n>>> [2/7] 注入 AndroidManifest.xml', flush=True)
        inject_manifest(work_apktool / 'AndroidManifest.xml', args.variant, dual_icon=args.dual_icon)

        # 3. 编译 Java 与打包 classes5.dex
        java_files = sorted(ascii_src.rglob('*.java'))
        if not java_files:
            raise RuntimeError(f'在 {ascii_src} 下未找到任何 .java 文件')
        run_cmd(
            ['javac', '-encoding', 'UTF-8', '-source', '8', '-target', '8',
             '-classpath', ascii_android_jar, '-d', out_classes, *java_files],
            label='3a/7 javac 编译 Activity',
        )

        class_files = sorted(out_classes.rglob('*.class'))
        if not class_files:
            raise RuntimeError('javac 未产出任何 .class 文件')
        run_cmd(
            [tools['d8'], '--lib', ascii_android_jar, '--min-api', str(args.min_api),
             '--output', out_dex, *class_files],
            label=f'3b/7 d8 生成 classes5.dex (min-api {args.min_api}, {len(class_files)} classes)',
        )
        dex_file = out_dex / 'classes.dex'
        if not dex_file.is_file():
            raise RuntimeError(f'd8 未生成 {dex_file}')

        # 4. apktool 回编译仅为了得到二进制 AndroidManifest.xml
        run_cmd(
            ['java', '-jar', ascii_apktool, 'b', work_apktool, '-o', step1_apk],
            label='4/7 apktool 回编译提取二进制 AndroidManifest.xml',
        )

        # 5. 最小改动合成 APK
        print('\n>>> [5/7] 合成最小补丁 APK', flush=True)
        patch_apk_minimal(ascii_base, step1_apk, dex_file, patched_apk)

        # 6. zipalign + apksigner
        run_cmd(
            [tools['zipalign'], '-p', '-f', '4', patched_apk, aligned_apk],
            label='6a/7 zipalign 对齐',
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
        run_cmd(sign_cmd, label='6b/7 apksigner 签名')

        run_cmd(
            [tools['apksigner'], 'verify', '--print-certs', signed_apk],
            label='6c/7 apksigner 验签',
        )

        # 7. 全量哈希比对
        verify_apk_minimal(ascii_base, signed_apk)

        args.out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(signed_apk, args.out)
        print(f'\n构建完成: {args.out.resolve()} ({args.out.stat().st_size / 1048576:.1f} MB)')
    finally:
        if auto_tmp and not args.keep_work:
            shutil.rmtree(work_root, ignore_errors=True)
    return 0


if __name__ == '__main__':
    sys.exit(main())
