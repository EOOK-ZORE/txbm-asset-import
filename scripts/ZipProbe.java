import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * 模拟 ImportActivity 的双模式解压校验：
 *  1. 用 java.util.zip.ZipFile 验证中央目录与随机读取（本地高速模式）
 *  2. 用 java.util.zip.ZipInputStream 顺序遍历（SAF 流式模式）
 * 校验每个条目的实际可读字节数与 header 声明一致。
 */
public class ZipProbe {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("用法: java ZipProbe <tkfm-resources.zip> [--stream-only]");
            System.exit(2);
        }
        String path = args[0];
        boolean streamOnly = args.length > 1 && "--stream-only".equals(args[1]);

        int bad = 0;
        if (!streamOnly) {
            bad += probeZipFile(path);
        }
        bad += probeZipStream(path);

        System.out.println(bad == 0
                ? ">>> 双模式校验通过：手机端 ZipFile 与 ZipInputStream 均可完整读取该 zip"
                : ">>> 存在不一致（" + bad + "），手机端可能解压失败");
        System.exit(bad == 0 ? 0 : 1);
    }

    private static int probeZipFile(String path) throws Exception {
        System.out.println("=== [1/2] ZipFile 随机读取模式校验 ===");
        long entries = 0, dirs = 0, bytes = 0, files = 0;
        int mismatch = 0;
        long t0 = System.currentTimeMillis();
        long lastReport = 0;
        byte[] buf = new byte[1 << 20];

        try (ZipFile zf = new ZipFile(new File(path))) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                entries++;
                if (e.isDirectory()) { dirs++; continue; }
                long fe = 0;
                try (InputStream in = zf.getInputStream(e)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bytes += n;
                        fe += n;
                    }
                }
                if (e.getSize() >= 0 && fe != e.getSize()) {
                    mismatch++;
                    if (mismatch <= 5) {
                        System.out.println("  SIZE MISMATCH " + e.getName()
                                + "  read=" + fe + " header=" + e.getSize());
                    }
                }
                files++;
                if (bytes - lastReport > 2L * 1024 * 1024 * 1024) {
                    lastReport = bytes;
                    long el = (System.currentTimeMillis() - t0) / 1000;
                    System.out.println("  progress " + String.format("%.2f", bytes / 1073741824.0)
                            + " GB  files=" + files + "  " + el + "s");
                }
            }
        }
        long sec = (System.currentTimeMillis() - t0) / 1000;
        System.out.println("ZipFile: entries=" + entries + " files=" + files + " dirs=" + dirs
                + " bytes=" + String.format("%.2f GB", bytes / 1073741824.0)
                + " mismatches=" + mismatch + " elapsed=" + sec + "s");
        return mismatch;
    }

    private static int probeZipStream(String path) throws Exception {
        System.out.println("=== [2/2] ZipInputStream 流式模式校验 ===");
        long entries = 0, dirs = 0, bytes = 0, files = 0;
        int mismatch = 0;
        long t0 = System.currentTimeMillis();
        long lastReport = 0;

        try (ZipInputStream zin = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(path), 1 << 20))) {
            ZipEntry e;
            byte[] buf = new byte[1 << 20];
            while ((e = zin.getNextEntry()) != null) {
                entries++;
                if (e.isDirectory()) { dirs++; continue; }
                long fe = 0;
                int n;
                while ((n = zin.read(buf)) > 0) {
                    bytes += n;
                    fe += n;
                }
                if (e.getSize() >= 0 && fe != e.getSize()) {
                    mismatch++;
                    if (mismatch <= 5) {
                        System.out.println("  SIZE MISMATCH " + e.getName()
                                + "  read=" + fe + " header=" + e.getSize());
                    }
                }
                files++;
                if (bytes - lastReport > 2L * 1024 * 1024 * 1024) {
                    lastReport = bytes;
                    long el = (System.currentTimeMillis() - t0) / 1000;
                    System.out.println("  progress " + String.format("%.2f", bytes / 1073741824.0)
                            + " GB  files=" + files + "  " + el + "s");
                }
            }
        }
        long sec = (System.currentTimeMillis() - t0) / 1000;
        System.out.println("ZipInputStream: entries=" + entries + " files=" + files + " dirs=" + dirs
                + " bytes=" + String.format("%.2f GB", bytes / 1073741824.0)
                + " mismatches=" + mismatch + " elapsed=" + sec + "s");
        return mismatch;
    }
}
