package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * Reading and writing below a fixed folder (the project, the Home, a patch's temp folder).
 * Names come from project files, which may be someone else's: nothing is read or written
 * outside that folder, neither by `..` nor through a symbolic link. The folder itself may be
 * reached through one; the user chose it.
 *
 * Files are written to a new one next to them and moved into place, so a link that turns up
 * at the last moment is replaced, never followed.
 */
final class SafeFiles {
    private SafeFiles() {}

    /** Absolute, without `.` and `..`. */
    static File absolute(String path) {
        return new File(path).toPath().toAbsolutePath().normalize().toFile();
    }

    /** Whether `name` is one plain folder name on every system. */
    static boolean isSegment(String name) {
        // A trailing dot covers `.` and `..`; Windows drops it from other names.
        return !name.isEmpty() && !name.endsWith(".") && !name.matches("(?s).*[/\\\\:*?\"<>|\\x00-\\x1f\\x7f].*");
    }

    /** A Home module's folder name, from a module.xml or typed by the user. */
    static String module(String name, String where) {
        if (!isSegment(name)) {
            throw new Main.UserError("模块名称不合法" + where + "：「" + name.replaceAll("[\\x00-\\x1f\\x7f]", "?")
                    + "」。只能是一个目录名，不能包含 .. / \\ : * ? \" < > |");
        }
        return name;
    }

    /** Refuses an input file that isn't really in `root`, such as a link to one elsewhere. */
    static void checkInput(File root, File file) throws IOException {
        Path real;
        try {
            real = file.toPath().toRealPath();
        } catch (IOException e) {
            throw new Main.UserError("无法读取文件：" + file);
        }
        if (!real.startsWith(root.toPath().toRealPath())) {
            throw new Main.UserError("文件不在 " + root + " 里（可能是符号链接），没有读取：" + file);
        }
    }

    /**
     * Refuses an output that isn't below `root`, is a link itself, or is in a folder that
     * really is elsewhere. Links between folders inside `root` are fine.
     */
    static void checkOutput(File root, File file) throws IOException {
        check(root, file, true);
    }

    /** As {@link #checkOutput}, with no link at all between `root` and the file. */
    static void checkNoLinks(File root, File file) throws IOException {
        check(root, file, false);
    }

    private static void check(File root, File file, boolean innerLinks) throws IOException {
        Path base = absolute(root.getPath()).toPath();
        Path raw = file.toPath().toAbsolutePath();
        Path path = raw.normalize();
        if (path.equals(base) || !path.startsWith(base) || hasParentSegment(root.toPath().toAbsolutePath(), raw)) {
            throw new Main.UserError("目标不在 " + root + " 里，没有写入：" + file);
        }
        Path real = base.toRealPath();
        Path at = base;
        for (Path name : base.relativize(path)) {
            at = at.resolve(name);
            if (!Files.exists(at, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (Files.isSymbolicLink(at) && (!innerLinks || at.equals(path))) {
                throw new Main.UserError("目标是符号链接，没有写入：" + at);
            }
            Path actual;
            try {
                actual = at.toRealPath();
            } catch (IOException e) {
                throw new Main.UserError("目标是无效的符号链接，没有写入：" + at);
            }
            if (!actual.startsWith(real)) {
                throw new Main.UserError("目标经符号链接指向 " + root + " 外面，没有写入：" + at);
            }
        }
    }

    private static boolean hasParentSegment(Path root, Path path) {
        if (!path.startsWith(root)) {
            return false;
        }
        for (Path name : root.relativize(path)) {
            if ("..".equals(name.toString())) {
                return true;
            }
        }
        return false;
    }

    /** Creates or replaces `file` below `root`, with folders as needed. */
    static void write(File root, File file, byte[] bytes) throws IOException {
        checkOutput(root, file);
        mkdirs(file.getParentFile());
        checkOutput(root, file); // the folders as they are now
        replace(file, bytes, file);
    }

    /** As {@link #write}, refusing any link on the way. */
    static void writeNoLinks(File root, File file, byte[] bytes) throws IOException {
        checkNoLinks(root, file);
        mkdirs(file.getParentFile());
        checkNoLinks(root, file);
        replace(file, bytes, file);
    }

    /** Creates `file` below `root`; an existing one, link or not, is an error. */
    static void create(File root, File file, byte[] bytes) throws IOException {
        checkNoLinks(root, file);
        mkdirs(file.getParentFile());
        checkNoLinks(root, file);
        Files.write(file.toPath(), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    static void mkdirs(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建目录 " + dir);
        }
    }

    /**
     * Puts `bytes` at `file` in one step; a link there is replaced, not followed. It gets the
     * permissions of `like` when that exists (its own, or those of the file it is a copy of).
     */
    static void replace(File file, byte[] bytes, File like) throws IOException {
        Path target = file.toPath();
        Path tmp = temp(file);
        try {
            Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            if (Files.isRegularFile(like.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && Files.getFileStore(tmp).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(like.toPath(), LinkOption.NOFOLLOW_LINKS));
            }
            move(tmp, target);
        } catch (FileAlreadyExistsException e) {
            throw new IOException("无法覆盖 " + file);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** An unused name next to `file`. */
    static Path temp(File file) {
        return file.toPath().resolveSibling(".nccstudio-" + UUID.randomUUID() + ".tmp");
    }

    static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static byte[] read(File file) throws IOException {
        return ApiIndex.readAll(new FileInputStream(file));
    }
}
