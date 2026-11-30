#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""资源包全量校验：逐个比对 tar 内文件与 .source-manifest.json 的 sha256 / size。

用法:
    python verify_resources.py <resources.tar> [--manifest <path>]

manifest 默认从 tar 中读取 `offline-resources/.source-manifest.json`。
注意：核对基准是资源包内的 .source-manifest.json（2626 条），
而不是 APK 里 assets/offline/resource-pack/manifest.json 那份旧清单（2604 条）。
"""
import argparse
import hashlib
import json
import sys
import tarfile
import time


def load_manifest_from_tar(tar_path):
    with tarfile.open(tar_path, 'r:') as tar:
        for member in tar:
            if member.name == 'offline-resources/.source-manifest.json':
                f = tar.extractfile(member)
                return json.loads(f.read().decode('utf-8'))
    raise RuntimeError('tar 中找不到 offline-resources/.source-manifest.json')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('tar', help='tkfm-resources.tar 路径')
    ap.add_argument('--manifest', default=None, help='可选的清单 json 路径')
    args = ap.parse_args()

    t0 = time.time()
    if args.manifest:
        with open(args.manifest, 'r', encoding='utf-8') as f:
            meta = json.load(f)
    else:
        print('从 tar 中读取清单...')
        meta = load_manifest_from_tar(args.tar)

    expected = {}
    for item in meta['files']:
        expected['offline-resources/' + item['path']] = (item['sha256'].lower(), item['size'])

    print(f'清单条目: {len(expected)}  '
          f'expected_bundles={meta.get("expected_bundles")}  complete={meta.get("complete")}')

    ok = 0
    bad_hash = []
    bad_size = []
    not_in_manifest = []
    missing = set(expected.keys())
    total_bytes = 0

    with tarfile.open(args.tar, 'r:') as tar:
        for member in tar:
            if not member.isfile():
                continue
            name = member.name.replace('\\', '/')
            if name not in expected:
                not_in_manifest.append(name)
                continue

            missing.discard(name)
            exp_hash, exp_size = expected[name]
            if member.size != exp_size:
                bad_size.append((name, member.size, exp_size))

            f = tar.extractfile(member)
            h = hashlib.sha256()
            while True:
                chunk = f.read(1 << 20)
                if not chunk:
                    break
                h.update(chunk)
                total_bytes += len(chunk)

            if h.hexdigest().lower() != exp_hash:
                bad_hash.append((name, exp_hash, h.hexdigest().lower()))
            else:
                ok += 1

    print('')
    print('=' * 50)
    print(f'耗时 {time.time() - t0:.0f}s，读取 {total_bytes / 1073741824:.2f} GB')
    print(f'sha256 全部匹配 : {ok}')
    print(f'size 不一致     : {len(bad_size)}')
    print(f'sha256 不一致   : {len(bad_hash)}')
    print(f'清单有但 tar 缺 : {len(missing)}')
    print(f'tar 有但清单无  : {len(not_in_manifest)}')

    for x in bad_size[:10]:
        print('   [SIZE]', x)
    for x in bad_hash[:10]:
        print('   [HASH]', x)
    for x in list(missing)[:10]:
        print('   [MISS]', x)

    return 0 if not (bad_size or bad_hash or missing) else 1


if __name__ == '__main__':
    sys.exit(main())
