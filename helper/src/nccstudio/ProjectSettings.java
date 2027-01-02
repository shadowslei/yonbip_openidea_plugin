package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The disk side of OpenIDEA's Project Structure › Libraries, which live in the project's
 * `.openidea/settings.toml` (`projectStructure.libraries`). The plugin edits the TOML (it
 * has a parser that keeps the user's formatting); this class hands it the Home's libraries
 * and puts the edited file in place.
 */
final class ProjectSettings {
    static final String ABSENT = "absent";

    private ProjectSettings() {}

    /** `[{"name", "classes": [...], "sources": [...]}]`, libraries and entries in classpath order. */
    static void writeLibraries(File out, List<Classpath.Entry> entries) throws IOException {
        Map<String, List<String>> classes = new LinkedHashMap<String, List<String>>();
        Map<String, List<String>> sources = new LinkedHashMap<String, List<String>>();
        for (Classpath.Entry e : entries) {
            if (!classes.containsKey(e.group)) {
                classes.put(e.group, new ArrayList<String>());
                sources.put(e.group, new ArrayList<String>());
            }
            classes.get(e.group).add(ProjectFiles.slashes(e.path));
            if (e.sourcePath != null) {
                sources.get(e.group).add(ProjectFiles.slashes(e.sourcePath));
            }
        }
        List<Json> list = new ArrayList<Json>();
        for (String name : classes.keySet()) {
            list.add(Json.obj().put("name", name).put("classes", Json.arr(classes.get(name)))
                    .put("sources", Json.arr(sources.get(name))));
        }
        FileOutputStream o = new FileOutputStream(out);
        try {
            o.write(Json.obj().put("libraries", Json.arr(list)).toString().getBytes("UTF-8"));
        } finally {
            o.close();
        }
    }

    /**
     * Replaces the settings file in one step, so OpenIDEA, which watches it, never reads half
     * of it or finds it missing. `expect` is the hash of the text the new one was made from:
     * settings the user saved in between are not overwritten.
     */
    static Json replace(File project, File from, String expect) throws IOException {
        File file = new File(project, ".openidea/settings.toml");
        SafeFiles.checkNoLinks(project, file);
        String now = file.isFile() ? hash(ApiIndex.readAll(new FileInputStream(file))) : ABSENT;
        if (!now.equals(expect)) {
            throw new Main.UserError("项目设置（.openidea/settings.toml）刚刚被修改过，没有写入 Libraries，请再执行一次「更新Home类路径」");
        }
        SafeFiles.writeNoLinks(project, file, ApiIndex.readAll(new FileInputStream(from)));
        return Json.obj().put("ok", true).put("file", file.getPath());
    }

    /** FNV-1a 64, as the plugin's `fnv1a`. */
    static String hash(byte[] bytes) {
        long h = 0xcbf29ce484222325L;
        for (byte b : bytes) {
            h = (h ^ (b & 0xff)) * 0x100000001b3L;
        }
        return String.format("%016x", h);
    }
}
