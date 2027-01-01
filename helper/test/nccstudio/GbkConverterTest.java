package nccstudio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;

/** Converting UTF-8 sources to GBK; run by build.sh, fails with an exception. */
public final class GbkConverterTest {
    private static File root;

    public static void main(String[] args) throws IOException {
        // Text GBK has stays; the rest becomes escapes the compiler reads as the same text.
        gbk("// 供应商\r\nx\n", "// 供应商\r\nx\n");
        gbk("\uFEFFclass A {} // 采购", "class A {} // 采购");
        gbk("\"中\u0e01\u0e48\"", "\"中\\u0e01\\u0e48\"");
        gbk("\"中\uD83D\uDE00\"", "\"中\\ud83d\\ude00\"");
        gbk("\"中\\n\u0e01\"", "\"中\\n\\u0e01\"");
        gbk("\"中\\\\\u0e01\"", "\"中\\\\\\u0e01\"");
        gbk("// 中 \\\u0e01", "// 中 \\u005c\\u0e01");
        gbk("// 中 \\\\\\\u0e01", "// 中 \\\\\\u005c\\u0e01");
        gbk("\"中\\u0041\\\\u0041\"", "\"中\\u0041\\\\u0041\"");
        // GBK text whose bytes are valid UTF-8 as well would be taken for that: all escaped.
        String both = new String(new byte[] {(byte) 0xC4, (byte) 0xA3}, GbkConverter.GBK);
        gbk("// " + both, String.format("// \\u%04x", (int) both.charAt(0)));

        root = Files.createTempDirectory("nccstudio-gbk").toFile();
        try {
            write("s/A.java", "// 甲 \u0e01");
            write("s/b/B.java", "// 乙");
            write("s/c/C.java", "// 丙");
            Files.write(file("s/Short.java").toPath(), ("// " + both).getBytes("GBK"));
            Files.write(file("s/G1.java").toPath(), "// 供应商".getBytes("GBK"));
            SourceEncodings scan = SourceEncodings.scan(root, Arrays.asList("s"));
            eq(scan.utf8.toString(), "[s/A.java, s/b/B.java, s/c/C.java]");
            eq(scan.gbk.toString(), "[s/G1.java]"); // the ambiguous one is neither
            eq(scan.json().get("escapedFiles") + " " + scan.json().get("escapedChars"), "1 1");

            // A write that fails halfway puts everything back.
            File locked = file("s/c");
            if (locked.setWritable(false) && !canCreate(locked)) {
                refused("已恢复所有文件", "s/A.java", "s/b/B.java", "s/c/C.java");
                locked.setWritable(true);
                eq(read("s/A.java", "UTF-8") + read("s/b/B.java", "UTF-8"), "// 甲 \u0e01// 乙");
            }
            locked.setWritable(true);
            // Nothing is written when one of them isn't what it was.
            refused("没有转换任何文件", "s/A.java", "s/G1.java");
            refused("没有转换任何文件", "s/A.java", "../x.java");
            eq(read("s/A.java", "UTF-8"), "// 甲 \u0e01");

            Json done = GbkConverter.convert(root, scan.utf8);
            eq(String.valueOf(done.get("converted")), "3");
            eq(read("s/A.java", "GBK") + read("s/b/B.java", "GBK"), "// 甲 \\u0e01// 乙");
            File backup = new File(String.valueOf(done.get("backup")));
            eq(new String(Files.readAllBytes(new File(backup, "s/A.java").toPath()), "UTF-8"), "// 甲 \u0e01");
            eq(read(GbkConverter.BACKUPS + "/.gitignore", "UTF-8"), "*\n");
            eq(SourceEncodings.scan(root, Arrays.asList("s")).utf8.toString(), "[]");
            eq(Arrays.toString(file("s").list((d, n) -> n.endsWith(".tmp"))), "[]");
            System.out.println("gbk conversion ok");
        } finally {
            delete(root);
        }
    }

    private static void gbk(String text, String want) throws IOException {
        byte[] got = GbkConverter.toGbk(text.getBytes("UTF-8"));
        eq(new String(got, "GBK"), want);
        String plain = text.startsWith("\uFEFF") ? text.substring(1) : text;
        eq(GbkConverter.translate(new String(got, "GBK")), GbkConverter.translate(plain));
    }

    private static void refused(String why, String... files) throws IOException {
        try {
            GbkConverter.convert(root, Arrays.asList(files));
        } catch (Main.UserError e) {
            if (e.getMessage().contains(why)) {
                return;
            }
            throw new AssertionError("unexpected refusal: " + e.getMessage());
        }
        throw new AssertionError("not refused: " + why);
    }

    /** Root may write anywhere. */
    private static boolean canCreate(File dir) {
        try {
            return new File(dir, "probe").createNewFile() && new File(dir, "probe").delete();
        } catch (IOException e) {
            return false;
        }
    }

    private static File file(String path) {
        return new File(root, path);
    }

    private static void write(String path, String text) throws IOException {
        file(path).getParentFile().mkdirs();
        Files.write(file(path).toPath(), text.getBytes("UTF-8"));
    }

    private static String read(String path, String charset) throws IOException {
        return new String(Files.readAllBytes(file(path).toPath()), charset);
    }

    private static void eq(String got, String want) {
        if (!want.equals(got)) {
            throw new AssertionError("got " + got + ", want " + want);
        }
    }

    private static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                delete(c);
            }
        }
        f.delete();
    }
}
