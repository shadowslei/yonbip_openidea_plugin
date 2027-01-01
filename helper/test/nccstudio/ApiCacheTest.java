package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** The interface index's caches on a made-up Home; run by build.sh, fails with an exception. */
public final class ApiCacheTest {
    private static final String EXTEND = "hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/";
    private static File root;
    private static Home home;
    private static File cache;

    public static void main(String[] args) throws IOException {
        root = Files.createTempDirectory("nccstudio-api").toFile();
        System.setProperty("user.home", new File(root, "user").getPath()); // the cache's place
        try {
            File dir = new File(root, "home");
            for (String d : new String[] {"middleware", "modules/a/classes/x/y", "external/classes/other", "lib"}) {
                new File(dir, d).mkdirs();
            }
            write(new File(dir, "ierp/bin/prop.xml"), "<root/>", "UTF-8");
            home = Home.open(dir.getPath());
            cache = Actions.cacheFile(home, "-xml");

            write(file(EXTEND + "pu/action/a.xml"), xml("pu.est.query", "nc.A", "查询"), "GBK");
            write(file(EXTEND + "pu/action/b.xml"), xml("pu.est.save", "nc.B", "保存"), "UTF-8");
            write(file(EXTEND + "pu/action/none.xml"), "<menu/>", "UTF-8");
            write(file("external/classes/yyconfig/modules/so/action/c.xml"), xml("so.order.query", "nc.C", ""), "UTF-8");
            write(file("external/classes/other/not.xml"), xml("no.such.action", "nc.No", ""), "UTF-8");
            expect("first", "pu/est/query nc.A 查询", "pu/est/save nc.B 保存", "so/order/query nc.C ");
            check(cache.isFile(), "no cache written");
            check(ApiIndex.readCache(cache).size() == 4, "files without actions are cached too");

            // Unchanged: answered from the cache, which isn't written again.
            check(cache.setLastModified(1000000000000L), "touch");
            expect("unchanged", "pu/est/query nc.A 查询", "pu/est/save nc.B 保存", "so/order/query nc.C ");
            check(cache.lastModified() == 1000000000000L, "cache rewritten without a change");

            // Really from the cache: same size and time, other content.
            File a = file(EXTEND + "pu/action/a.xml");
            long time = a.lastModified();
            write(a, xml("pu.est.query", "nc.Z", "查询"), "GBK");
            check(a.setLastModified(time), "touch");
            check(list(false).contains("pu/est/query nc.A 查询"), "the cache wasn't used");
            check(list(true).contains("pu/est/query nc.Z 查询"), "refresh must read the files again");

            // Changed in size, changed in time only, added, deleted.
            write(a, xml("pu.est.query", "nc.LongerName", "查询"), "GBK");
            File b = file(EXTEND + "pu/action/b.xml");
            time = b.lastModified();
            write(b, xml("pu.est.save", "nc.Y", "保存"), "UTF-8");
            check(b.setLastModified(time + 5000), "touch");
            write(file(EXTEND + "pu/action/d.xml"), xml("pu.est.del", "nc.D", ""), "UTF-8");
            check(file("external/classes/yyconfig/modules/so/action/c.xml").delete(), "delete");
            expect("changed", "pu/est/query nc.LongerName 查询", "pu/est/save nc.Y 保存", "pu/est/del nc.D ");

            // Only a deletion: the entry goes as well.
            check(file(EXTEND + "pu/action/d.xml").delete(), "delete");
            expect("deleted", "pu/est/query nc.LongerName 查询", "pu/est/save nc.Y 保存");
            check(ApiIndex.readCache(cache).size() == 3, "a deleted file stays in the cache");

            // A damaged cache: rows cut short, or no cache at all in there.
            String text = new String(ApiIndex.readAll(new FileInputStream(cache)), "UTF-8");
            write(cache, text.replaceAll("(?m)^(E\t.*)\t[^\t]*$", "$1"), "UTF-8");
            expect("damaged rows", "pu/est/query nc.LongerName 查询", "pu/est/save nc.Y 保存");
            write(cache, "\u0000garbage\nE\tx\nJ\t1\n", "UTF-8");
            expect("garbage", "pu/est/query nc.LongerName 查询", "pu/est/save nc.Y 保存");

            // A class folder's stamp follows a file changed in place, deep down, and the folder itself.
            File classes = file("modules/a/classes");
            File deep = new File(classes, "x/y/K.class");
            write(deep, "k", "UTF-8");
            check(deep.setLastModified(4000000000000L), "touch");
            check(ApiIndex.stamp(classes) == 4000000000000L, "stamp " + ApiIndex.stamp(classes));
            check(deep.delete(), "delete");
            check(ApiIndex.stamp(classes) < 4000000000000L, "stamp after deleting");
            check(ApiIndex.stamp(a) == a.lastModified(), "a file's stamp is its time");
            System.out.println("api index cache ok");
        } finally {
            delete(root);
        }
    }

    /** The cached answer is as wanted, and the same as reading everything afresh. */
    private static void expect(String what, String... want) throws IOException {
        List<String> got = list(false);
        List<String> wanted = new ArrayList<String>(java.util.Arrays.asList(want));
        List<String> sorted = new ArrayList<String>(got);
        java.util.Collections.sort(sorted);
        java.util.Collections.sort(wanted);
        check(sorted.equals(wanted), what + ": " + got);
        long time = cache.lastModified();
        check(list(true).equals(got), what + ": differs from a refresh");
        cache.setLastModified(time);
    }

    private static List<String> list(boolean refresh) throws IOException {
        List<String> out = new ArrayList<String>();
        for (ApiIndex.Api a : ApiIndex.all(home, null, refresh, new int[2])) {
            check(a.line == 0 && ApiIndex.ACTION.equals(a.verb) && new File(a.where).isFile(), a.where);
            out.add(a.path + " " + a.className + " " + a.label);
        }
        return out;
    }

    private static String xml(String name, String clazz, String label) {
        return "<actions>\n<action>\n<name>" + name + "</name>\n<label>" + label + "</label>\n<clazz>" + clazz
                + "</clazz>\n</action>\n</actions>\n";
    }

    private static File file(String path) {
        return new File(home.dir, path);
    }

    private static void write(File f, String text, String charset) throws IOException {
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes(charset));
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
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
