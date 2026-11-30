import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 模拟 ImportActivity 的解压循环：用 java.util.zip.ZipInputStream
 * 顺序遍历 zip，校验每个条目的实际可读字节数与 header 声明一致。
 */
public class ZipProbe {
    public static void main(String[] args) throws Exception {
        String path = args[0];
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
                if (e.getSize() > 0 && fe != e.getSize()) {
                    mismatch++;
                    if (mismatch <= 5) {
                        System.out.println("SIZE MISMATCH " + e.getName()
                                + "  read=" + fe + " header=" + e.getSize());
                    }
                }
                files++;
                if (bytes - lastReport > (long) 2 * 1024 * 1024 * 1024) {
                    lastReport = bytes;
                    long el = (System.currentTimeMillis() - t0) / 1000;
                    System.out.println("  progress " + String.format("%.2f", bytes / 1073741824.0)
                            + " GB  files=" + files + "  " + el + "s");
                }
            }
        }
        long sec = (System.currentTimeMillis() - t0) / 1000;
        System.out.println("entries=" + entries + " files=" + files + " dirs=" + dirs);
        System.out.println("bytes=" + bytes + " (" + String.format("%.2f", bytes / 1073741824.0) + " GB)");
        System.out.println("size mismatches=" + mismatch);
        System.out.println("elapsed=" + sec + "s");
        System.out.println(mismatch == 0 ? ">>> ZipInputStream 可完整读取该 zip"
                : ">>> 存在不一致，手机端可能解压失败");
    }
}
