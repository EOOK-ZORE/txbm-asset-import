#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""资源包全量校验：逐个比对 .zip 或 .tar 内文件与 .source-manifest.json 的 sha256 / size。

用法:
    python scripts/verify_resources.py <tkfm-resources.zip|tkfm-resources.tar> [--manifest <path>]

manifest 默认从归档内读取 `offline-resources/.source-manifest.json`（或根目录 `.source-manifest.json`）。
注意：核对基准是资源包内的 .source-manifest.json（2626 条），
而不是 APK 里 assets/offline/resource-pack/manifest.json 那份旧清单（2604 条）。
"""
import argparse
import hashlib
import json
import sys
import tarfile
import time
import zipfile

MANIFEST_CANDIDATES = (
    'offline-resources/.source-manifest.json',
    '.source-manifest.json',
)


def normalize_name(name):
    name = name.replace('\\', '/')
    while name.startswith('./'):
        name = name[2:]
    return name


def load_manifest_from_zip(zip_path):
    with zipfile.ZipFile(zip_path, 'r') as zf:
        names = {normalize_name(n): n for n in zf.namelist()}
        for cand in MANIFEST_CANDIDATES:
            if cand in names:
                with zf.open(names[cand], 'r') as f:
                    return json.loads(f.read().decode('utf-8'))
    raise RuntimeError('zip 中找不到 .source-manifest.json')


def load_manifest_from_tar(tar_path):
    with tarfile.open(tar_path, 'r:*') as tar:
        for member in tar:
            if normalize_name(member.name) in MANIFEST_CANDIDATES:
                f = tar.extractfile(member)
                if f is not None:
                    with f:
                        return json.loads(f.read().decode('utf-8'))
    raise RuntimeError('tar 中找不到 .source-manifest.json')


def iter_archive_files(archive_path, is_zip):
    """统一产出 (规范化路径, 声明大小, 二进制只读流) 供校验循环消费。"""
    if is_zip:
        with zipfile.ZipFile(archive_path, 'r') as zf:
            for info in zf.infolist():
                if info.is_dir():
                    continue
                with zf.open(info, 'r') as f:
                    yield normalize_name(info.filename), info.file_size, f
    else:
        with tarfile.open(archive_path, 'r:*') as tar:
            for member in tar:
                if not member.isfile():
                    continue
                f = tar.extractfile(member)
                if f is None:
                    continue
                with f:
                    yield normalize_name(member.name), member.size, f


def main():
    ap = argparse.ArgumentParser(description='校验资源包 (.zip 或 .tar) 与 .source-manifest.json 的一致性')
    ap.add_argument('archive', help='tkfm-resources.zip 或 tkfm-resources.tar 路径')
    ap.add_argument('--manifest', default=None, help='可选的外部清单 json 路径')
    args = ap.parse_args()

    is_zip = zipfile.is_zipfile(args.archive)
    t0 = time.time()

    if args.manifest:
        with open(args.manifest, 'r', encoding='utf-8') as f:
            meta = json.load(f)
    else:
        print(f'从 {"zip" if is_zip else "tar"} 中读取清单...')
        meta = load_manifest_from_zip(args.archive) if is_zip else load_manifest_from_tar(args.archive)

    # 同时兼容归档带 / 不带 offline-resources/ 前缀
    expected = {}
    for item in meta['files']:
        rel = normalize_name(item['path'])
        expected[rel] = (item['sha256'].lower(), item['size'])

    print(f'格式: {"ZIP" if is_zip else "TAR"}  清单条目: {len(expected)}  '
          f'expected_bundles={meta.get("expected_bundles")}  complete={meta.get("complete")}')

    ok = 0
    bad_hash = []
    bad_size = []
    not_in_manifest = []
    missing = set(expected.keys())
    total_bytes = 0
    last_report = 0

    for name, declared_size, stream in iter_archive_files(args.archive, is_zip):
        rel = name[len('offline-resources/'):] if name.startswith('offline-resources/') else name
        if rel not in expected:
            not_in_manifest.append(name)
            continue

        missing.discard(rel)
        exp_hash, exp_size = expected[rel]
        if declared_size != exp_size:
            bad_size.append((rel, declared_size, exp_size))

        h = hashlib.sha256()
        actual_size = 0
        while True:
            chunk = stream.read(1 << 20)
            if not chunk:
                break
            h.update(chunk)
            actual_size += len(chunk)
            total_bytes += len(chunk)

        if actual_size != exp_size and declared_size == exp_size:
            bad_size.append((rel, actual_size, exp_size))

        digest = h.hexdigest().lower()
        if digest != exp_hash:
            bad_hash.append((rel, exp_hash, digest))
        else:
            ok += 1

        if total_bytes - last_report >= 2 * 1024 * 1024 * 1024:
            last_report = total_bytes
            print(f'  已校验 {total_bytes / 1073741824:.2f} GB ({ok} 个通过, {time.time() - t0:.0f}s)',
                  flush=True)

    print('')
    print('=' * 50)
    print(f'耗时 {time.time() - t0:.0f}s，读取 {total_bytes / 1073741824:.2f} GB')
    print(f'sha256 全部匹配 : {ok}')
    print(f'size 不一致     : {len(bad_size)}')
    print(f'sha256 不一致   : {len(bad_hash)}')
    print(f'清单有但包内缺  : {len(missing)}')
    print(f'包内有但清单无  : {len(not_in_manifest)}')

    for x in bad_size[:10]:
        print('   [SIZE]', x)
    for x in bad_hash[:10]:
        print('   [HASH]', x)
    for x in list(missing)[:10]:
        print('   [MISS]', x)

    return 0 if not (bad_size or bad_hash or missing) else 1


if __name__ == '__main__':
    sys.exit(main())
