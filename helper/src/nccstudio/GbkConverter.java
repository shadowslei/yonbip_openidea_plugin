package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

/**
 * Converts UTF-8 Java sources of a GBK project to GBK. Only the encoding changes: what GBK
 * has no character for is written as a Java Unicode escape, which the compiler reads as the
 * same character; a byte order mark, which javac rejects in GBK, is dropped.
 *
 * Every file is converted and checked in memory and backed up before the first is written,
 * and a failed write puts the ones already written back. Nothing is read or written through a
 * symbolic link, and a backup never replaces a file.
 */
final class GbkConverter {
    static final Charset GBK = Charset.forName("GBK");
    private static final Charset UTF8 = Charset.forName("UTF-8");
    static final String BACKUPS = ".openidea/encoding-backup";

    private GbkConverter() {}

    private static final class Change {
        final File file;
        final byte[] old;
        final byte[] now;

        Change(File file, byte[] old, byte[] now) {
            this.file = file;
            this.old = old;
            this.now = now;
        }
    }

    /** `files`: project-relative `.java` files, as `SourceEncodings` listed them. */
    static Json convert(File project, List<String> files) throws IOException {
        List<Change> changes = new ArrayList<Change>();
        for (String name : files) {
            File f = SafeFiles.absolute(new File(project, name).getPath());
            if (!name.endsWith(".java") || !f.toPath().startsWith(SafeFiles.absolute(project.getPath()).toPath())) {
                throw new Main.UserError("不是项目里的 Java 文件，没有转换任何文件：" + name);
            }
            SafeFiles.checkNoLinks(project, f);
            byte[] old = ApiIndex.readAll(new FileInputStream(f));
            if (!SourceEncodings.isUtf8(old)) {
                throw new Main.UserError("文件刚刚被修改过，没有转换任何文件，请再执行一次「更新Home类路径」：" + name);
            }
            byte[] now = toGbk(old);
            if (!translate(text(old)).equals(translate(new String(now, GBK)))) {
                throw new Main.UserError("转换后的内容和原来不一致，没有转换任何文件：" + name);
            }
            changes.add(new Change(f, old, now));
        }

        File backup = backup(project, changes);
        List<Change> written = new ArrayList<Change>();
        try {
            for (Change c : changes) {
                if (!Arrays.equals(c.old, ApiIndex.readAll(new FileInputStream(c.file)))) {
                    throw new IOException(HomeCopy.relative(project, c.file) + " 刚刚被修改过");
                }
                SafeFiles.writeNoLinks(project, c.file, c.now);
                written.add(c);
            }
        } catch (IOException e) {
            List<String> left = new ArrayList<String>();
            for (Change c : written) {
                try {
                    SafeFiles.writeNoLinks(project, c.file, c.old);
                } catch (IOException again) {
                    left.add(HomeCopy.relative(project, c.file));
                }
            }
            throw new Main.UserError("转换失败：" + e.getMessage() + "。" + (left.isEmpty() ? "已恢复所有文件。"
                    : "这些文件没能恢复：" + left + "，") + "原文件的备份在 " + backup.getPath());
        }
        return Json.obj().put("ok", true).put("converted", changes.size()).put("backup", ProjectFiles.slashes(backup.getPath()));
    }

    private static File backup(File project, List<Change> changes) throws IOException {
        File all = new File(project, BACKUPS);
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
        File dir = new File(all, stamp);
        SafeFiles.checkNoLinks(project, dir);
        for (int i = 2; dir.exists(); i++) {
            dir = new File(all, stamp + "_" + i);
        }
        SafeFiles.mkdirs(all);
        SafeFiles.checkNoLinks(project, dir);
        Files.createDirectory(dir.toPath());
        File ignore = new File(all, ".gitignore");
        SafeFiles.checkNoLinks(project, ignore);
        if (!ignore.exists()) {
            SafeFiles.create(project, ignore, "*\n".getBytes(UTF8));
        }
        for (Change c : changes) {
            File to = new File(dir, HomeCopy.relative(project, c.file));
            SafeFiles.create(project, to, c.old);
            to.setLastModified(c.file.lastModified());
        }
        return dir;
    }

    /** UTF-8 text without its byte order mark. */
    private static String text(byte[] utf8) {
        String s = new String(utf8, UTF8);
        return s.startsWith("\uFEFF") ? s.substring(1) : s;
    }

    /** How many characters of a UTF-8 file GBK lacks. */
    static int missing(byte[] utf8) {
        CharsetEncoder gbk = GBK.newEncoder();
        String s = text(utf8);
        int n = 0;
        for (int i = 0; i < s.length(); i += Character.charCount(s.codePointAt(i))) {
            n += inGbk(gbk, s.charAt(i)) ? 0 : 1;
        }
        return n;
    }

    static byte[] toGbk(byte[] utf8) {
        String s = text(utf8);
        byte[] out = escape(s, false).getBytes(GBK);
        // GBK bytes that happen to be valid UTF-8 would be read as that: leave no such text.
        return SourceEncodings.isAscii(out) || !SourceEncodings.isUtf8(out) ? out : escape(s, true).getBytes(GBK);
    }

    private static String escape(String s, boolean all) {
        CharsetEncoder gbk = GBK.newEncoder();
        StringBuilder out = new StringBuilder(s.length() + 64);
        int backslashes = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80 || (!all && inGbk(gbk, c))) {
                out.append(c);
            } else {
                if (backslashes % 2 == 1) {
                    // `\` before an escape would turn it into plain text: escape that one as well.
                    out.setLength(out.length() - 1);
                    out.append("\\u005c");
                }
                out.append(String.format("\\u%04x", (int) c));
            }
            backslashes = c == '\\' ? backslashes + 1 : 0;
        }
        return out.toString();
    }

    private static boolean inGbk(CharsetEncoder gbk, char c) {
        if (c < 0x80) {
            return true;
        }
        if (Character.isSurrogate(c) || !gbk.canEncode(c)) {
            return false;
        }
        String s = String.valueOf(c);
        return new String(s.getBytes(GBK), GBK).equals(s);
    }

    /** What the compiler makes of a source: its Unicode escapes as characters (JLS 3.3). */
    static String translate(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 == s.length()) {
                out.append(c);
                i++;
            } else if (s.charAt(i + 1) == 'u') {
                int at = i + 1;
                while (at < s.length() && s.charAt(at) == 'u') {
                    at++;
                }
                String hex = at + 4 <= s.length() ? s.substring(at, at + 4) : "";
                if (hex.matches("[0-9a-fA-F]{4}")) {
                    out.append((char) Integer.parseInt(hex, 16));
                    i = at + 4;
                } else {
                    out.append(c);
                    i++;
                }
            } else {
                // `\\` is a pair, whose second one starts no escape.
                int n = s.charAt(i + 1) == '\\' ? 2 : 1;
                out.append(s, i, i + n);
                i += n;
            }
        }
        return out.toString();
    }
}
