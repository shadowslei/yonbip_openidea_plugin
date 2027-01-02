package nccstudio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/** A saved password only goes where it was saved for; a made-up driver, no network. Run by build.sh. */
public final class DatasourcesTest {
    /** Records what it is asked to connect with. */
    public static class Mock implements Driver {
        static String got;

        public Connection connect(String url, Properties p) throws SQLException {
            got = url + " " + p.getProperty("user") + " " + p.getProperty("password");
            throw new SQLException("mock");
        }

        public boolean acceptsURL(String url) {
            return true;
        }

        public DriverPropertyInfo[] getPropertyInfo(String url, Properties p) {
            return new DriverPropertyInfo[0];
        }

        public int getMajorVersion() {
            return 1;
        }

        public int getMinorVersion() {
            return 0;
        }

        public boolean jdbcCompliant() {
            return false;
        }

        public java.util.logging.Logger getParentLogger() {
            return null;
        }
    }

    public static final class Mock2 extends Mock {
    }

    private static final String URL = "jdbc:mock://host-a:1000/db?x=1";
    private static File root;

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("nccstudio-db").toFile();
        try {
            new File(root, "middleware").mkdirs();
            new File(root, "modules").mkdirs();
            write("driver/m.jar", "");
            write("ierp/bin/dbdriverset.xml", "<root>" + type("MOCK") + type("MOCK2") + "</root>");
            reset();

            // Unchanged: the saved password, and the URL as it is, parameters included.
            eq(test(form()), URL + " ua SECRET-A");
            // An empty port is the one the saved URL has.
            Map<String, Object> noPort = form();
            noPort.put("port", "");
            eq(test(noPort), URL + " ua SECRET-A");
            // Any other server, database, account or driver: asked for, and nothing connected.
            String[][] changes = {{"host", "host-b"}, {"port", "2000"}, {"dbName", "other"}, {"user", "ub"},
                    {"type", "MOCK2"}, {"driverType", "OTHER"}};
            for (String[] c : changes) {
                Map<String, Object> f = form();
                f.put(c[0], c[1]);
                refused(f, "test");
                for (String action : new String[] {"save", "copy", "design"}) {
                    f.put("action", action);
                    f.put("newName", "new");
                    refused(f, action);
                }
                f.put("password", "TYPED");
                String got = test(f);
                eq(got.endsWith(" TYPED") + "", "true");
            }

            // Saving the unchanged form keeps it; so do a copy and an OID change.
            Map<String, Object> same = form();
            same.put("action", "save");
            same.put("oid", "BB");
            save(same);
            eq(block("a"), URL + " ua SECRET-A");
            same.put("action", "copy");
            same.put("newName", "b");
            save(same);
            eq(block("b"), URL + " ua SECRET-A");
            // With the password typed in, the other connection is saved.
            Map<String, Object> moved = form();
            moved.put("action", "save");
            moved.put("host", "host-b");
            moved.put("password", "TYPED");
            save(moved);
            eq(block("a"), "jdbc:mock://host-b:1000/db?x=1 ua TYPED");
            eq(block("b"), URL + " ua SECRET-A");

            // Another Home with a data source of the same name: the password is that one's.
            write("ierp/bin/prop.xml", prop().replace("host-a", "host-c"));
            refused(form(), "test");
            // No saved password, nothing to protect.
            write("ierp/bin/prop.xml", prop().replace("SECRET-A", ""));
            Map<String, Object> free = form();
            free.put("host", "host-b");
            eq(test(free), "jdbc:mock://host-b:1000/db?x=1 ua ");

            // prop.xml and its backup are never written through a link.
            reset();
            write("outside.txt", "OUTSIDE");
            File backup = new File(root, "ierp/bin/prop.xml.nccstudio.bak");
            backup.delete();
            Files.createSymbolicLink(backup.toPath(), new File(root, "outside.txt").toPath());
            Map<String, Object> f = form();
            f.put("action", "save");
            try {
                save(f);
                throw new AssertionError("not refused");
            } catch (Main.UserError e) {
                eq(e.getMessage().contains("符号链接") + "", "true");
            }
            eq(read("outside.txt") + read("ierp/bin/prop.xml").equals(prop()), "OUTSIDEtrue");
            System.out.println("data source passwords ok");
        } finally {
            new File(root, "ierp/bin/prop.xml.nccstudio.bak").delete();
            Patch.delete(root);
        }
    }

    private static String type(String name) {
        String driver = "<driver><driverType>%s</driverType><driverLib>m.jar</driverLib><driverClass>%s</driverClass>"
                + "<driverUrl>jdbc:mock://h:1/d</driverUrl></driver>";
        return "<database><databaseType>" + name + "</databaseType>" + String.format(driver, "JDBC", Mock.class.getName())
                + String.format(driver, "OTHER", Mock2.class.getName()) + "</database>";
    }

    private static String prop() {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<root>\n");
        for (String name : new String[] {"design", "a"}) {
            sb.append("<dataSource>\n<dataSourceName>").append(name).append("</dataSourceName>\n<oidMark>AA</oidMark>\n<databaseUrl>")
                    .append(URL).append("</databaseUrl>\n<user>ua</user>\n<password>SECRET-A</password>\n<driverClassName>")
                    .append(Mock.class.getName()).append("</driverClassName>\n<databaseType>MOCK</databaseType>\n</dataSource>\n");
        }
        return sb.append("</root>\n").toString();
    }

    private static Map<String, Object> form() {
        Map<String, Object> f = new LinkedHashMap<String, Object>();
        String[] v = {"name", "a", "type", "MOCK", "driverType", "JDBC", "host", "host-a", "port", "1000", "dbName", "db",
                "user", "ua", "password", "", "oid", "AA", "base", "design"};
        for (int i = 0; i < v.length; i += 2) {
            f.put(v[i], v[i + 1]);
        }
        return f;
    }

    private static Datasources open() throws IOException {
        return new Datasources(Home.open(root.getPath()));
    }

    private static String test(Map<String, Object> f) throws Exception {
        Mock.got = null;
        try {
            open().test(f);
        } catch (Main.UserError e) {
            if (Mock.got == null) {
                throw e;
            }
        }
        return Mock.got;
    }

    private static void save(Map<String, Object> f) throws Exception {
        open().save(f);
    }

    private static void refused(Map<String, Object> f, String action) throws Exception {
        String before = read("ierp/bin/prop.xml");
        try {
            if ("test".equals(action)) {
                test(f);
            } else {
                save(f);
            }
        } catch (Main.UserError e) {
            eq(e.getMessage().contains("请重新输入密码") + " " + Mock.got, "true null");
            eq(e.getMessage().contains("SECRET") + "", "false");
            eq(read("ierp/bin/prop.xml"), before);
            return;
        }
        throw new AssertionError("not refused: " + action + " " + f);
    }

    private static String block(String name) throws IOException {
        String text = read("ierp/bin/prop.xml");
        String b = text.substring(text.indexOf("<dataSourceName>" + name + "<"));
        b = b.substring(0, b.indexOf("</dataSource>"));
        return Datasources.tag(b, "databaseUrl") + " " + Datasources.tag(b, "user") + " " + Datasources.tag(b, "password");
    }

    private static void reset() throws IOException {
        write("ierp/bin/prop.xml", prop());
    }

    private static void write(String path, String text) throws IOException {
        File f = new File(root, path);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes("UTF-8"));
    }

    private static String read(String path) throws IOException {
        return new String(Files.readAllBytes(new File(root, path).toPath()), "UTF-8");
    }

    private static void eq(String got, String want) {
        if (!want.equals(got)) {
            throw new AssertionError("got " + got + ", want " + want);
        }
    }
}
