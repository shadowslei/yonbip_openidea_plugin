package nccstudio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;

/** Telling GBK from UTF-8 sources; run by build.sh, fails with an exception. */
public final class SourceEncodingsTest {
    public static void main(String[] args) throws IOException {
        File root = Files.createTempDirectory("nccstudio-encodings").toFile();
        String[] files = {"m/src/public/Ascii.java", "m/src/public/a/Gbk1.java", "m/src/private/Gbk2.java",
            "m/src/public/a/Utf8.java", "m/src/public/a/note.txt", "m/src/private/Bom.java", "m/src/private/Gbk3.java"};
        String[] charsets = {"GBK", "GBK", "GBK", "UTF-8", "UTF-8", "UTF-8", "GBK"};
        String[] texts = {"class A {}", "// 供应商", "// 采购", "// 供应商", "说明", "\uFEFF// 采购", "// 销售"};
        try {
            for (int i = 0; i < files.length; i++) {
                File f = new File(root, files[i]);
                f.getParentFile().mkdirs();
                Files.write(f.toPath(), texts[i].getBytes(charsets[i]));
            }
            SourceEncodings e = SourceEncodings.scan(root, Arrays.asList("m/src/private", "m/src/public"));
            check(e.gbk.toString(), "[m/src/private/Gbk2.java, m/src/private/Gbk3.java, m/src/public/a/Gbk1.java]");
            check(e.utf8.toString(), "[m/src/private/Bom.java, m/src/public/a/Utf8.java]");
            check(String.valueOf(e.json().get("main")), "gbk");
            check(String.valueOf(SourceEncodings.scan(root, Arrays.asList("none")).json().get("main")), "utf-8");
            System.out.println("source encodings ok");
        } finally {
            for (String f : files) {
                for (File d = new File(root, f); !d.equals(root); d = d.getParentFile()) {
                    d.delete();
                }
            }
            root.delete();
        }
    }

    private static void check(String got, String want) {
        if (!got.equals(want)) {
            throw new AssertionError("got " + got + ", want " + want);
        }
    }
}
