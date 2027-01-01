package nccstudio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The class path's order on a made-up Home; run by build.sh, fails with an exception. */
public final class ClasspathTest {
    private static File root;

    public static void main(String[] args) throws IOException {
        root = Files.createTempDirectory("nccstudio-home").toFile();
        try {
            for (String dir : new String[] {
                    "middleware/classes", "external/classes", "ejb", "resources",
                    "modules/a/classes", "modules/b/classes", "modules/b/extension/classes", "modules/a/hyext/classes",
                    "modules/b/client/classes", "modules/a/META-INF/classes", "modules/b/META-INF/classes",
                    "modules/a/META-INF/extra/classes"}) {
                new File(root, dir).mkdirs();
            }
            for (String file : new String[] {
                    "ierp/bin/prop.xml", "driver/pg/pg.jar", "external/lib/x-1.0.jar", "lib/x-1.2.jar", "lib/y.jar",
                    "middleware/core.jar", "modules/a/lib/puba.jar", "modules/b/lib/pubb.jar",
                    "modules/b/extension/lib/extb.jar", "modules/a/client/lib/uia.jar",
                    "modules/a/META-INF/lib/a.jar", "modules/b/META-INF/lib/b.jar", "langlib/l.jar", "ejb/e.jar"}) {
                File f = new File(root, file);
                f.getParentFile().mkdirs();
                f.createNewFile();
            }
            List<String> got = new ArrayList<String>();
            for (Classpath.Entry e : Classpath.collect(Home.open(root.getPath()))) {
                got.add(e.group + " " + ProjectFiles.slashes(e.path).substring(ProjectFiles.slashes(root.getPath()).length() + 1));
            }
            List<String> want = Arrays.asList(
                    "DB_Drive_Library driver/pg/pg.jar",
                    "Product_Common_Library external/classes",
                    "Product_Common_Library lib/x-1.2.jar", // the newest version, where the first one was
                    "Product_Common_Library lib/y.jar",
                    "Middleware_Library middleware/classes",
                    "Middleware_Library middleware/core.jar",
                    "Extension_Public_Library modules/b/extension/classes",
                    "Extension_Public_Library modules/b/extension/lib/extb.jar",
                    "Hyext_Public_Library modules/a/hyext/classes",
                    // Every module's folder before any module's jar.
                    "Module_Public_Library modules/a/classes",
                    "Module_Public_Library modules/b/classes",
                    "Module_Public_Library modules/a/lib/puba.jar",
                    "Module_Public_Library modules/b/lib/pubb.jar",
                    "Module_Client_Library modules/b/client/classes",
                    "Module_Client_Library modules/a/client/lib/uia.jar",
                    "Module_Private_Library modules/a/META-INF/classes",
                    "Module_Private_Library modules/b/META-INF/classes",
                    "Module_Private_Library modules/a/META-INF/extra/classes",
                    "Module_Private_Library modules/a/META-INF/lib/a.jar",
                    "Module_Private_Library modules/b/META-INF/lib/b.jar",
                    "Module_Lang_Library langlib/l.jar",
                    "Generated_EJB ejb",
                    "Generated_EJB ejb/e.jar",
                    "resources resources");
            if (!got.equals(want)) {
                throw new AssertionError("class path order\n got  " + got + "\n want " + want);
            }
            System.out.println("class path order ok (" + got.size() + " entries)");
        } finally {
            delete(root);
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
