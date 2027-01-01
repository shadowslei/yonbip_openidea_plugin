package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * How a project's Java sources are encoded. NC projects are mostly GBK, often with some UTF-8
 * files in between, while OpenIDEA compiles a whole project with one encoding, UTF-8 unless
 * its settings say otherwise: every file in another one fails with "unmappable character".
 */
final class SourceEncodings {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    final List<String> gbk = new ArrayList<String>();
    final List<String> utf8 = new ArrayList<String>();
    /** Of the UTF-8 files: how many have characters GBK lacks, and how many characters. */
    private int escapedFiles;
    private int escapedChars;

    private SourceEncodings() {}

    /** The `.java` files below `folders` (project-relative) that have other than ASCII text. */
    static SourceEncodings scan(File project, List<String> folders) throws IOException {
        SourceEncodings out = new SourceEncodings();
        for (String folder : folders) {
            out.walk(project, new File(project, folder));
        }
        return out;
    }

    private void walk(File project, File f) throws IOException {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                Arrays.sort(children);
                for (File c : children) {
                    walk(project, c);
                }
            }
        } else if (f.getName().endsWith(".java")) {
            byte[] b = ApiIndex.readAll(new FileInputStream(f));
            if (isAscii(b)) {
                return;
            }
            String name = HomeCopy.relative(project, f);
            if (!isUtf8(b)) {
                gbk.add(name);
            } else if (!ambiguous(b)) {
                utf8.add(name);
                int missing = GbkConverter.missing(b);
                escapedFiles += missing > 0 ? 1 : 0;
                escapedChars += missing;
            }
        }
    }

    /** `gbk` and `utf8`: how many; `main`: the more common one; `others`: the files in the other. */
    Json json() {
        boolean mainGbk = gbk.size() > utf8.size();
        return Json.obj().put("gbk", gbk.size()).put("utf8", utf8.size()).put("main", mainGbk ? "gbk" : "utf-8")
                .put("others", Json.arr(mainGbk ? utf8 : gbk))
                .put("escapedFiles", escapedFiles).put("escapedChars", escapedChars);
    }

    /**
     * Valid UTF-8 that may as well be a few GBK characters: nothing but two-byte sequences
     * (Chinese has three in UTF-8). Such a file compiles either way and is left alone.
     */
    private static boolean ambiguous(byte[] b) {
        for (byte x : b) {
            if ((x & 0xff) >= 0xe0) {
                return false;
            }
        }
        try {
            GbkConverter.GBK.newDecoder().decode(ByteBuffer.wrap(b));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    static boolean isAscii(byte[] b) {
        for (byte x : b) {
            if (x < 0) {
                return false;
            }
        }
        return true;
    }

    static boolean isUtf8(byte[] b) {
        try {
            UTF8.newDecoder().decode(ByteBuffer.wrap(b));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }
}
