#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把资源包 tar 转成 store 模式 zip（不压缩），供手机端 ImportActivity 解压。

store 模式的意义：10 GB 内容几乎都是已压缩的 Unity bundle，再压一遍既慢又省不了多少，
且 ZipFile / ZipInputStream 读取 store 条目速度最快、CPU 占用最低。

用法:
    python scripts/tar2zip.py <input.tar[.gz]> <output.zip>
"""
import os
import sys
import tarfile
import time
import zipfile


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    tar_path, out_path = sys.argv[1], sys.argv[2]

    t0 = time.time()
    total_in = 0
    count = 0
    last_report = 0

    print(f'tar: {tar_path}  {os.path.getsize(tar_path) / 1073741824:.2f} GB', flush=True)

    # r:* 自动兼容未压缩 .tar 与 .tar.gz / .tar.xz / .tar.bz2
    with tarfile.open(tar_path, 'r:*') as t, zipfile.ZipFile(
            out_path, 'w', zipfile.ZIP_STORED, allowZip64=True, compresslevel=0) as z:
        for member in t:
            name = member.name.replace('\\', '/')
            try:
                mtime = time.localtime(member.mtime)
            except (ValueError, OSError):
                mtime = (2026, 1, 1, 0, 0, 0)
            if mtime[0] < 1980:
                mtime = (2026, 1, 1, 0, 0, 0)
            dt = (mtime[0], mtime[1], mtime[2], mtime[3], mtime[4], mtime[5])

            if member.isdir():
                zi = zipfile.ZipInfo(name.rstrip('/') + '/', dt)
                zi.external_attr = 0o40755 << 16
                zi.compress_type = zipfile.ZIP_STORED
                z.writestr(zi, b'')
                continue

            if not member.isfile():
                continue

            f = t.extractfile(member)
            if f is None:
                continue

            zi = zipfile.ZipInfo(name, dt)
            zi.compress_type = zipfile.ZIP_STORED
            zi.external_attr = 0o100644 << 16
            zi.file_size = member.size
            with f, z.open(zi, 'w') as w:
                while True:
                    chunk = f.read(1 << 20)
                    if not chunk:
                        break
                    w.write(chunk)
                    total_in += len(chunk)
            count += 1

            if total_in - last_report > 500 * 1024 * 1024:
                last_report = total_in
                print(f'  {total_in / 1073741824:.2f} GB  {count} 文件  '
                      f'{time.time() - t0:.0f}s', flush=True)

    el = time.time() - t0
    out_size = os.path.getsize(out_path)
    print('')
    print('=' * 50)
    print(f'完成: {count} 个文件, 读取 {total_in / 1073741824:.2f} GB, 耗时 {el:.0f}s')
    print(f'输出: {out_path}  {out_size / 1073741824:.2f} GB')
    if total_in > 0:
        print(f'压缩率: {out_size / total_in * 100:.1f}%（store 模式，应接近 100%）')
    else:
        print('警告: 未从 tar 中读取到任何常规文件内容')

    with zipfile.ZipFile(out_path) as z:
        names = z.namelist()
        print(f'自检: 条目数 {len(names)}')
        print(f'自检: 含 .source-manifest.json: '
              f'{"offline-resources/.source-manifest.json" in names}')
        print(f'自检: 根目录: {sorted(set(n.split("/")[0] for n in names if n))}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
