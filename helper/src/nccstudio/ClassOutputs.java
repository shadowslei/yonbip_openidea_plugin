package nccstudio;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a project's compiled classes are. Several builds may have written them, each to its
 * own folder: the `.classpath` output (`out/classes`; jdtls, Eclipse), OpenIDEA's own build
 * (`out/production/<project folder>`, or the output set in Project Structure) and IDEA's
 * (`out/production/<module>`). A class is taken from the folder that compiled it last.
 */
final class ClassOutputs {
    /** One compiled source: the class and its inner classes, all from `dir`. */
    static final class Found {
        final File dir;
        final File main;
        final List<File> files;

        Found(File dir, File main, List<File> files) {
            this.dir = dir;
            this.main = main;
            this.files = files;
        }

        /** Older than its source; file systems and copies round times to a second or so. */
        boolean stale(File source) {
            return main.lastModified() + 1000 < source.lastModified();
        }

        /** The newest Java version any of the classes needs, 0 when unreadable. */
        int javaVersion() throws IOException {
            int max = 0;
            for (File f : files) {
                DataInputStream in = new DataInputStream(new FileInputStream(f));
                try {
                    if (in.readInt() == 0xCAFEBABE) {
                        in.readUnsignedShort();
                        max = Math.max(max, in.readUnsignedShort() - 44);
                    }
                } catch (java.io.EOFException e) {
                    // not a class file
                } finally {
                    in.close();
                }
            }
            return max;
        }
    }

    final List<File> dirs = new ArrayList<File>();
    private final Map<File, String[]> listings = new HashMap<File, String[]>();

    /** `configured`: outputs named in Project Structure, absolute or project-relative. */
    ClassOutputs(File project, List<String> configured) {
        Set<File> all = new LinkedHashSet<File>();
        for (String c : configured) {
            File f = new File(c);
            all.add(f.isAbsolute() ? f : new File(project, c));
        }
        all.add(Patch.outputDir(project));
        File[] production = new File(project, "out/production").listFiles();
        if (production != null) {
            Arrays.sort(production);
            all.addAll(Arrays.asList(production));
        }
        for (File f : all) {
            if (f.isDirectory()) {
                dirs.add(f);
            }
        }
    }

    /** The latest compiled `classPath` (`a/b/C`), or null. */
    Found find(String classPath) {
        File best = null;
        File dir = null;
        for (File d : dirs) {
            File f = new File(d, classPath + ".class");
            if (f.isFile() && (best == null || f.lastModified() > best.lastModified())) {
                best = f;
                dir = d;
            }
        }
        if (best == null) {
            return null;
        }
        // Inner classes only from the same build: another one's may not fit this class.
        String simple = best.getName().substring(0, best.getName().length() - ".class".length());
        List<File> files = new ArrayList<File>();
        for (String n : list(best.getParentFile())) {
            if (n.equals(simple + ".class") || (n.startsWith(simple + "$") && n.endsWith(".class"))) {
                files.add(new File(best.getParentFile(), n));
            }
        }
        return new Found(dir, best, files);
    }

    private String[] list(File dir) {
        String[] names = listings.get(dir);
        if (names == null) {
            names = dir.list();
            names = names == null ? new String[0] : names;
            Arrays.sort(names);
            listings.put(dir, names);
        }
        return names;
    }
}
