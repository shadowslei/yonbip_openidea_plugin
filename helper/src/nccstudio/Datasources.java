package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.Charset;
import java.sql.Connection;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The Home's data sources (`ierp/bin/prop.xml`) as the original plugin's Home dialog
 * edits them: list, test a connection, save, copy, write as `design`, delete, and the
 * base database. Database types and drivers come from `ierp/bin/dbdriverset.xml`.
 *
 * prop.xml is edited as text: only the affected `<dataSource>` blocks and
 * `<securityDataSource>` change, everything else stays byte for byte, and the file is
 * copied to `prop.xml.nccstudio.bak` before each write. Passwords never leave the helper:
 * listings only say whether one is set, and an empty password in a request stands for the
 * stored one only while type, driver, address, database and user are the stored ones too:
 * it never goes to another server or account. They are encoded with the Home's own `nc.vo.framework.rsa.Encode` when
 * prop.xml says `<isEncode>true</isEncode>`.
 */
final class Datasources {
    static final String DESIGN = "design";
    private static final Pattern BLOCK = Pattern.compile("([ \\t]*)<dataSource>(.*?)</dataSource>", Pattern.DOTALL);
    private static final String BACKUP = "prop.xml.nccstudio.bak";

    private final Home home;
    private final File propFile;
    private final Charset charset;
    private String text;
    private final List<DbType> types;
    private Object encoder;
    private boolean encoderLoaded;

    Datasources(Home home) throws IOException {
        this.home = home;
        this.propFile = home.file("ierp/bin/prop.xml");
        if (!propFile.isFile()) {
            throw new Main.UserError("找不到 " + propFile);
        }
        this.charset = charsetOf(propFile);
        this.text = new String(readBytes(propFile), charset);
        this.types = loadTypes(home);
    }

    // ---------------------------------------------------------------- listing

    Json list() {
        Json out = Json.obj().put("ok", true);
        out.put("propFile", propFile.getPath());
        out.put("isEncode", isEncode());
        String security = tag(text, "securityDataSource");
        out.put("security", security);
        String base = DESIGN;
        List<Object> list = new ArrayList<Object>();
        List<Block> blocks = blocks();
        // design first, as the original dialog shows it.
        List<Block> ordered = new ArrayList<Block>();
        for (Block b : blocks) {
            if (DESIGN.equals(b.name())) {
                ordered.add(0, b);
            } else {
                ordered.add(b);
            }
        }
        for (Block b : ordered) {
            if ("true".equalsIgnoreCase(b.get("isBase"))) {
                base = b.name();
            }
            list.add(describe(b));
        }
        out.put("base", base);
        out.put("dataSources", list);
        List<Object> typeList = new ArrayList<Object>();
        for (DbType t : types) {
            List<Object> drivers = new ArrayList<Object>();
            for (DbDriver d : t.drivers) {
                drivers.add(Json.obj().put("type", d.type).put("url", d.url).put("port", jdbcInfo(d.url)[1]));
            }
            typeList.add(Json.obj().put("name", t.name()).put("drivers", drivers));
        }
        out.put("types", typeList);
        return out;
    }

    private Json describe(Block b) {
        String url = b.get("databaseUrl");
        String[] info = address(url);
        String typeName = typeName(b);
        DbDriver driver = driver(b);
        String stored = b.get("password");
        Json j = Json.obj()
                .put("name", b.name())
                .put("type", typeName)
                .put("driverType", driver == null ? "" : driver.type)
                .put("url", url)
                .put("host", info[0])
                .put("port", info[1])
                .put("dbName", info[2])
                .put("oid", b.get("oidMark"))
                .put("user", b.get("user"))
                .put("hasPassword", !stored.isEmpty());
        if (!stored.isEmpty()) {
            j.put("passwordReadable", decodePassword(stored) != null);
        }
        return j;
    }

    private static String typeName(Block b) {
        return notBlank(b.get("databaseSubType")) ? b.get("databaseSubType") : b.get("databaseType");
    }

    /** The configured driver `b` uses, or null. */
    private DbDriver driver(Block b) {
        DbType type = type(typeName(b));
        if (type != null) {
            for (DbDriver d : type.drivers) {
                if (d.cls.equals(b.get("driverClassName"))) {
                    return d;
                }
            }
        }
        return null;
    }

    /** host, port and database as the form shows them. */
    private static String[] address(String url) {
        return isJdbc(url) ? jdbcInfo(url) : new String[] {"", "", odbcDbName(url)};
    }

    /** The password stored for `source` ("" when none), refused when the form connects elsewhere. */
    private String storedPassword(Block source, Form f, String user) {
        String stored = source == null ? "" : source.get("password");
        if (!stored.isEmpty() && !(f.driver == driver(source) && f.type == type(typeName(source))
                && f.url(source).equals(source.get("databaseUrl")) && user.equals(source.get("user")))) {
            throw new Main.UserError("类型、驱动、地址、端口、数据库名或用户改过了，不能沿用数据源 " + source.name()
                    + " 已保存的密码，请重新输入密码");
        }
        return stored;
    }

    // ---------------------------------------------------------------- test

    /** Connects with the form's values; an empty password uses the one stored for `name`, for the same connection only. */
    Json test(Map<String, Object> req) throws Exception {
        Form f = form(req);
        Block source = block(JsonIn.str(req, "name"));
        String password = JsonIn.raw(req, "password");
        if (password.isEmpty()) {
            password = decodePassword(storedPassword(source, f, JsonIn.str(req, "user")));
            if (password == null) {
                throw new Main.UserError("无法解密已保存的密码，请重新输入密码后测试");
            }
        }
        String url = f.url(source);
        long start = System.currentTimeMillis();
        connect(f, url, JsonIn.str(req, "user"), password);
        return Json.obj().put("ok", true).put("url", url).put("millis", System.currentTimeMillis() - start);
    }

    private void connect(Form f, String url, String user, String password) throws Exception {
        final URLClassLoader loader = new URLClassLoader(driverJars(f.type, f.driver), Datasources.class.getClassLoader());
        final Driver driver;
        try {
            driver = (Driver) loader.loadClass(f.driver.cls).newInstance();
        } catch (ClassNotFoundException e) {
            throw new Main.UserError("驱动 jar 里没有 " + f.driver.cls + "，请检查 dbdriverset.xml 的 driverLib");
        }
        final Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        final String jdbcUrl = url;
        ExecutorService pool = Executors.newSingleThreadExecutor(new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "db-test");
                t.setDaemon(true);
                return t;
            }
        });
        try {
            Future<Void> result = pool.submit(new Callable<Void>() {
                public Void call() throws Exception {
                    java.sql.DriverManager.setLoginTimeout(15);
                    Connection c = driver.connect(jdbcUrl, props);
                    if (c == null) {
                        throw new Main.UserError("驱动不接受这个连接串：" + jdbcUrl);
                    }
                    try {
                        try {
                            if (!c.isValid(5)) {
                                throw new Main.UserError("连接已建立但校验失败");
                            }
                        } catch (AbstractMethodError ignored) {
                            // very old drivers: the connection itself is the answer
                        }
                    } finally {
                        c.close();
                    }
                    return null;
                }
            });
            result.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new Main.UserError("连接失败：30 秒内没有响应（" + f.hostPort() + "），请检查网络、VPN 或防火墙");
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof Main.UserError) {
                throw (Main.UserError) t;
            }
            throw new Main.UserError("连接失败：" + rootMessage(t));
        } finally {
            pool.shutdownNow();
        }
    }

    private URL[] driverJars(DbType type, DbDriver driver) throws IOException {
        List<URL> urls = new ArrayList<URL>();
        for (String lib : driver.lib.split(",")) {
            lib = lib.trim();
            if (lib.isEmpty()) {
                continue;
            }
            File f = lib.startsWith("driver") ? home.file(lib) : home.file("driver/" + lib);
            if (!f.exists()) {
                f = home.file("lib/" + lib);
            }
            if (!f.exists()) {
                throw new Main.UserError("找不到数据库驱动 " + lib + "，请检查 Home 的 ierp/bin/dbdriverset.xml 中的 driverLib 路径");
            }
            urls.add(f.toURI().toURL());
        }
        if (type.name().toUpperCase().startsWith("ORACLE")) {
            // The original plugin adds Oracle's charset jar: without it non-ASCII text fails.
            List<URL> i18n = jarsStartingWith(home.file("lib"), "orai18n-");
            if (i18n.isEmpty()) {
                i18n = jarsStartingWith(home.file("external/lib"), "orai18n-");
            }
            urls.addAll(0, i18n);
        }
        return urls.toArray(new URL[0]);
    }

    private static List<URL> jarsStartingWith(File dir, String prefix) throws IOException {
        List<URL> out = new ArrayList<URL>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.getName().startsWith(prefix) && f.getName().endsWith(".jar")) {
                    out.add(f.toURI().toURL());
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- save

    /**
     * action save: write the form as data source `name` (added when new);
     * copy: as a new data source `newName`; design: as `design`; delete: remove `name`.
     * `base` sets the base database. As in the original plugin, securityDataSource
     * becomes the data source written (design after a delete).
     */
    Json save(Map<String, Object> req) throws Exception {
        String action = JsonIn.str(req, "action");
        String name = JsonIn.str(req, "name");
        String base = JsonIn.str(req, "base");
        String target;
        String message;
        if ("delete".equals(action)) {
            if (DESIGN.equals(name)) {
                throw new Main.UserError("禁止删除 design 开发库！");
            }
            Block b = block(name);
            if (b == null) {
                throw new Main.UserError("数据源不存在：" + name);
            }
            text = text.substring(0, b.start) + text.substring(lineEnd(b.end));
            if (base.isEmpty() || base.equals(name)) {
                base = DESIGN;
            }
            target = DESIGN;
            message = "已删除数据源 " + name + "。";
        } else {
            if ("copy".equals(action)) {
                target = JsonIn.str(req, "newName");
                if (target.isEmpty()) {
                    throw new Main.UserError("请输入新的数据源名称");
                }
                if (block(target) != null) {
                    throw new Main.UserError("数据源已存在：" + target);
                }
            } else if ("design".equals(action)) {
                target = DESIGN;
            } else if ("save".equals(action)) {
                target = name;
            } else {
                throw new Main.UserError("未知操作：" + action);
            }
            checkName(target);
            Form f = form(req);
            Block source = block(name);
            Block existing = block(target);
            String password = JsonIn.raw(req, "password");
            // Empty: what the source data source has, as stored.
            String storedPassword = password.isEmpty() ? storedPassword(source, f, JsonIn.str(req, "user"))
                    : encodePassword(password);
            String url = f.url(source);
            String updated = (existing != null ? existing.text : templateBlock(source));
            updated = setTag(updated, "dataSourceName", target);
            updated = setTag(updated, "oidMark", f.oid);
            updated = setTag(updated, "databaseUrl", url);
            updated = setTag(updated, "user", JsonIn.str(req, "user"));
            updated = setTag(updated, "password", storedPassword);
            updated = setTag(updated, "driverClassName", f.driver.cls);
            updated = setTag(updated, "databaseType", f.type.databaseType);
            updated = f.type.subType.isEmpty()
                    ? removeTag(updated, "databaseSubType")
                    : setTagAfter(updated, "databaseSubType", f.type.subType, "databaseType");
            if (existing == null) {
                updated = setTag(updated, "maxCon", "50");
                updated = setTag(updated, "minCon", "1");
                List<Block> all = blocks();
                if (all.isEmpty()) {
                    throw new Main.UserError("prop.xml 里没有 <dataSource>，无法添加");
                }
                Block last = all.get(all.size() - 1);
                int at = lineEnd(last.end);
                String nl = text.substring(last.end, at).isEmpty() ? "\n" : "";
                text = text.substring(0, at) + nl + last.indent + updated + "\n" + text.substring(at);
            } else {
                text = text.substring(0, existing.start) + existing.indent + updated + text.substring(existing.end);
            }
            if (base.isEmpty()) {
                base = currentBase();
            }
            message = ("copy".equals(action) ? "已复制为数据源 " : "已保存数据源 ") + target + "。";
        }
        if (block(base) == null) {
            base = DESIGN;
        }
        // isBase: exactly the base database.
        for (Block b : reversed(blocks())) {
            String t = setTag(b.text, "isBase", String.valueOf(b.name().equals(base)));
            text = text.substring(0, b.start) + b.indent + t + text.substring(b.end);
        }
        if (text.contains("<securityDataSource>")) {
            text = text.replaceFirst("<securityDataSource>[^<]*</securityDataSource>",
                    Matcher.quoteReplacement("<securityDataSource>" + xml(target) + "</securityDataSource>"));
        }
        write();
        Json out = list();
        out.put("message", message + "（原文件已备份为 ierp/bin/" + BACKUP + "）");
        out.put("selected", target);
        return out;
    }

    private String currentBase() {
        for (Block b : blocks()) {
            if ("true".equalsIgnoreCase(b.get("isBase"))) {
                return b.name();
            }
        }
        return DESIGN;
    }

    private String templateBlock(Block source) {
        if (source != null) {
            return source.text;
        }
        List<Block> all = blocks();
        if (!all.isEmpty()) {
            return all.get(0).text;
        }
        return "<dataSource>\n</dataSource>";
    }

    private static void checkName(String name) {
        if (name.isEmpty()) {
            throw new Main.UserError("请输入数据源名称");
        }
        if (!name.matches("[^<>&\"'\\s]+")) {
            throw new Main.UserError("数据源名称不能包含空格或 < > & \" '：" + name);
        }
    }

    private void write() throws IOException {
        File backup = new File(propFile.getParentFile(), BACKUP);
        SafeFiles.checkOutput(home.dir, propFile);
        SafeFiles.checkOutput(home.dir, backup);
        SafeFiles.replace(backup, readBytes(propFile), propFile);
        SafeFiles.replace(propFile, text.getBytes(charset), propFile);
    }

    // ---------------------------------------------------------------- form

    private final class Form {
        DbType type;
        DbDriver driver;
        String host;
        String port;
        String dbName;
        String oid;

        String hostPort() {
            return host + (port.isEmpty() ? "" : ":" + port);
        }

        /** The JDBC URL: the existing one's extra parameters kept when the type is unchanged. */
        String url(Block existing) {
            String example = driver.url;
            if (existing != null && isJdbc(existing.get("databaseUrl"))) {
                if (type.name().equals(typeName(existing)) && driver.cls.equals(existing.get("driverClassName"))) {
                    example = existing.get("databaseUrl");
                    String[] info = address(example);
                    if (host.equals(info[0]) && port.equals(info[1]) && dbName.equals(info[2])) {
                        return example;
                    }
                }
            }
            return isJdbc(example) ? jdbcUrl(example, dbName, host, port) : odbcUrl(example, dbName);
        }
    }

    private Form form(Map<String, Object> req) {
        Form f = new Form();
        f.type = type(JsonIn.str(req, "type"));
        if (f.type == null) {
            throw new Main.UserError("请选择数据库类型");
        }
        String driverType = JsonIn.str(req, "driverType");
        for (DbDriver d : f.type.drivers) {
            if (d.type.equals(driverType)) {
                f.driver = d;
            }
        }
        if (f.driver == null) {
            if (f.type.drivers.isEmpty()) {
                throw new Main.UserError("dbdriverset.xml 中 " + f.type.name() + " 没有驱动");
            }
            f.driver = f.type.drivers.get(0);
        }
        f.host = JsonIn.str(req, "host");
        f.port = JsonIn.str(req, "port");
        f.dbName = JsonIn.str(req, "dbName");
        f.oid = JsonIn.str(req, "oid");
        boolean jdbc = isJdbc(f.driver.url);
        if (jdbc && f.host.isEmpty()) {
            throw new Main.UserError("请输入数据库地址");
        }
        if (!f.port.isEmpty() && !f.port.matches("\\d{1,5}")) {
            throw new Main.UserError("端口要是数字：" + f.port);
        }
        if (f.dbName.isEmpty()) {
            throw new Main.UserError("请输入数据库名");
        }
        if (!f.oid.isEmpty() && !f.oid.matches("[A-Za-z0-9]{2}")) {
            throw new Main.UserError("OID 标识要是两位字母或数字：" + f.oid);
        }
        f.oid = f.oid.toUpperCase();
        return f;
    }

    // ---------------------------------------------------------------- passwords

    private boolean isEncode() {
        return "true".equalsIgnoreCase(tag(text, "isEncode"));
    }

    /** The clear password, or null when it cannot be decoded here. */
    String decodePassword(String stored) {
        if (stored.isEmpty()) {
            return "";
        }
        try {
            if (stored.startsWith("#")) {
                return aesDecode(stored.substring(1));
            }
            if (!isEncode()) {
                return stored;
            }
            Object enc = encoder();
            if (enc == null) {
                return null;
            }
            Method m = enc.getClass().getMethod("decode", String.class);
            return (String) m.invoke(enc, stored);
        } catch (Exception e) {
            return null;
        }
    }

    private String encodePassword(String clear) throws Exception {
        if (!isEncode()) {
            return clear;
        }
        Object enc = encoder();
        if (enc == null) {
            throw new Main.UserError("prop.xml 要求加密密码，但 Home 里找不到 nc.vo.framework.rsa.Encode（lib/basic.jar）");
        }
        Method m = enc.getClass().getMethod("encode", String.class);
        return (String) m.invoke(enc, clear);
    }

    /** The Home's own nc.vo.framework.rsa.Encode, loaded from its jars. */
    private Object encoder() {
        if (encoderLoaded) {
            return encoder;
        }
        encoderLoaded = true;
        List<File> candidates = new ArrayList<File>();
        candidates.add(home.file("lib/basic.jar"));
        candidates.add(home.file("external/lib/basic.jar"));
        for (String dir : new String[] {"lib", "external/lib", "middleware", "framework"}) {
            File[] files = home.file(dir).listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.getName().endsWith(".jar")) {
                        candidates.add(f);
                    }
                }
            }
        }
        for (File jar : candidates) {
            if (!jar.isFile() || !hasEntry(jar, "nc/vo/framework/rsa/Encode.class")) {
                continue;
            }
            try {
                URLClassLoader loader = new URLClassLoader(new URL[] {jar.toURI().toURL()}, Datasources.class.getClassLoader());
                encoder = loader.loadClass("nc.vo.framework.rsa.Encode").newInstance();
                return encoder;
            } catch (Throwable ignored) {
                // try the next jar
            }
        }
        return null;
    }

    /** Passwords written as "#hex" by newer tools: AES with the Home's ierp/bin/key.properties. */
    private String aesDecode(String hex) throws Exception {
        File keyFile = home.file("ierp/bin/key.properties");
        if (!keyFile.isFile()) {
            return null;
        }
        Properties p = new Properties();
        InputStream in = new FileInputStream(keyFile);
        try {
            p.load(in);
        } finally {
            in.close();
        }
        String key = p.getProperty("secret_key");
        if (key == null) {
            return null;
        }
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(hex(key.trim()), "AES"),
                new IvParameterSpec("1234567890123456".getBytes("UTF-8")));
        return new String(c.doFinal(hex(hex)), "UTF-8");
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    private static boolean hasEntry(File jar, String entry) {
        try {
            JarFile j = new JarFile(jar);
            try {
                return j.getEntry(entry) != null;
            } finally {
                j.close();
            }
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- JDBC URLs (the original plugin's rules)

    /** False for ODBC-style `jdbc:odbc:name`. */
    static boolean isJdbc(String url) {
        return url != null && !url.trim().matches("[^:]+:[^:]+:[^:]+");
    }

    /** host, port, database of a JDBC URL ("" when absent). */
    static String[] jdbcInfo(String url) {
        String[] r = {"", "", ""};
        if (url == null) {
            return r;
        }
        Matcher m = Pattern.compile("(?<=//|@)([^:;/?]+)(?::(\\d+))?.*?[=:/]([^<;]+)").matcher(url);
        if (m.find()) {
            r[0] = m.group(1);
            r[1] = m.group(2) == null ? "" : m.group(2);
            String db = m.group(3);
            int q = db.indexOf('?');
            r[2] = q >= 0 ? db.substring(0, q) : db;
        }
        return r;
    }

    /** `example` with host, port and database replaced; its other parameters kept. */
    static String jdbcUrl(String example, String db, String host, String port) {
        Matcher m = Pattern.compile("(.*)(?<=//|@)([^:;/?]+)(:\\d+)?(.*?[=:/])([^<;]+)(.*)", Pattern.DOTALL).matcher(example);
        if (!m.find()) {
            return example;
        }
        StringBuilder url = new StringBuilder(m.group(1)).append(host);
        if (m.group(3) != null) {
            url.append(port.isEmpty() ? m.group(3) : ":" + port);
        } else if (!port.isEmpty()) {
            url.append(':').append(port);
        }
        url.append(m.group(4)).append(db);
        String oldDb = m.group(5);
        int q = oldDb.indexOf('?');
        if (q >= 0) {
            url.append(oldDb.substring(q));
        }
        return url.append(m.group(6)).toString();
    }

    static String odbcUrl(String example, String db) {
        int i = example.lastIndexOf(':');
        return i < 0 ? example : example.substring(0, i + 1) + db;
    }

    static String odbcDbName(String url) {
        int i = url == null ? -1 : url.lastIndexOf(':');
        return i < 0 ? "" : url.substring(i + 1);
    }

    // ---------------------------------------------------------------- dbdriverset.xml

    static final class DbDriver {
        String type = "";
        String lib = "";
        String cls = "";
        String url = "";
    }

    static final class DbType {
        String databaseType = "";
        String subType = "";
        final List<DbDriver> drivers = new ArrayList<DbDriver>();

        String name() {
            return subType.isEmpty() ? databaseType : subType;
        }
    }

    private DbType type(String name) {
        for (DbType t : types) {
            if (t.name().equals(name)) {
                return t;
            }
        }
        return null;
    }

    private static List<DbType> loadTypes(Home home) {
        File f = home.file("ierp/bin/dbdriverset.xml");
        if (!f.isFile()) {
            f = home.file("bin/dbdriverset.xml");
        }
        if (!f.isFile()) {
            throw new Main.UserError("找不到 Home 的 ierp/bin/dbdriverset.xml");
        }
        List<DbType> out = new ArrayList<DbType>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document doc = factory.newDocumentBuilder().parse(f);
            NodeList dbs = doc.getElementsByTagName("database");
            for (int i = 0; i < dbs.getLength(); i++) {
                Element db = (Element) dbs.item(i);
                DbType t = new DbType();
                t.databaseType = child(db, "databaseType");
                t.subType = child(db, "databaseSubType");
                NodeList drivers = db.getElementsByTagName("driver");
                for (int j = 0; j < drivers.getLength(); j++) {
                    Element d = (Element) drivers.item(j);
                    DbDriver dd = new DbDriver();
                    dd.type = child(d, "driverType");
                    dd.lib = child(d, "driverLib");
                    dd.cls = child(d, "driverClass");
                    dd.url = child(d, "driverUrl");
                    t.drivers.add(dd);
                }
                out.add(t);
            }
        } catch (Main.UserError e) {
            throw e;
        } catch (Exception e) {
            throw new Main.UserError("无法读取 dbdriverset.xml：" + e.getMessage());
        }
        return out;
    }

    private static String child(Element e, String name) {
        NodeList l = e.getElementsByTagName(name);
        return l.getLength() == 0 ? "" : l.item(0).getTextContent().trim();
    }

    // ---------------------------------------------------------------- prop.xml text

    final class Block {
        final int start;
        final int end;
        final String indent;
        final String text;

        Block(int start, int end, String indent, String text) {
            this.start = start;
            this.end = end;
            this.indent = indent;
            this.text = text;
        }

        String get(String tag) {
            return tag(text, tag);
        }

        String name() {
            return get("dataSourceName");
        }
    }

    private List<Block> blocks() {
        List<Block> out = new ArrayList<Block>();
        Matcher m = BLOCK.matcher(text);
        while (m.find()) {
            String whole = m.group();
            String indent = m.group(1);
            out.add(new Block(m.start(), m.end(), indent, whole.substring(indent.length())));
        }
        return out;
    }

    private Block block(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        for (Block b : blocks()) {
            if (b.name().equals(name)) {
                return b;
            }
        }
        return null;
    }

    private static <T> List<T> reversed(List<T> l) {
        List<T> r = new ArrayList<T>(l);
        java.util.Collections.reverse(r);
        return r;
    }

    /** End of the line `pos` is on, after its line break. */
    private int lineEnd(int pos) {
        int i = pos;
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
        if (i < text.length() && text.charAt(i) == '\r') {
            i++;
        }
        if (i < text.length() && text.charAt(i) == '\n') {
            i++;
        }
        return i;
    }

    static String tag(String text, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">(.*?)</" + tag + ">", Pattern.DOTALL).matcher(text);
        if (m.find()) {
            return unxml(m.group(1)).trim();
        }
        return "";
    }

    /** `block` with `<tag>value</tag>`, added before `</dataSource>` when missing. */
    static String setTag(String block, String tag, String value) {
        Pattern p = Pattern.compile("<" + tag + ">.*?</" + tag + ">|<" + tag + "\\s*/>", Pattern.DOTALL);
        String element = "<" + tag + ">" + xml(value) + "</" + tag + ">";
        Matcher m = p.matcher(block);
        if (m.find()) {
            return block.substring(0, m.start()) + element + block.substring(m.end());
        }
        return insertBefore(block, element, block.lastIndexOf("</dataSource>"));
    }

    private static String setTagAfter(String block, String tag, String value, String after) {
        if (Pattern.compile("<" + tag + "[\\s>/]").matcher(block).find()) {
            return setTag(block, tag, value);
        }
        Matcher m = Pattern.compile("</" + after + ">").matcher(block);
        String element = "<" + tag + ">" + xml(value) + "</" + tag + ">";
        if (!m.find()) {
            return setTag(block, tag, value);
        }
        int lineStart = block.lastIndexOf('\n', m.start()) + 1;
        String indent = block.substring(lineStart, m.start()).replaceAll("\\S.*", "");
        int lineEndAt = block.indexOf('\n', m.end());
        if (lineEndAt < 0) {
            return block.substring(0, m.end()) + element + block.substring(m.end());
        }
        return block.substring(0, lineEndAt + 1) + indent + element + "\n" + block.substring(lineEndAt + 1);
    }

    private static String removeTag(String block, String tag) {
        return block.replaceAll("(?m)^[ \\t]*<" + tag + ">[^<]*</" + tag + ">[ \\t]*\\r?\\n", "")
                .replaceAll("(?m)^[ \\t]*<" + tag + "\\s*/>[ \\t]*\\r?\\n", "")
                .replaceAll("<" + tag + ">[^<]*</" + tag + ">", "")
                .replaceAll("<" + tag + "\\s*/>", "");
    }

    private static String insertBefore(String block, String element, int closeAt) {
        if (closeAt < 0) {
            return block + element;
        }
        int lineStart = block.lastIndexOf('\n', closeAt);
        String closeIndent = lineStart < 0 ? "" : block.substring(lineStart + 1, closeAt);
        String childIndent = closeIndent + (closeIndent.contains("\t") || closeIndent.isEmpty() ? "\t" : "  ");
        if (lineStart < 0) {
            return block.substring(0, closeAt) + element + block.substring(closeAt);
        }
        return block.substring(0, lineStart + 1) + childIndent + element + "\n" + block.substring(lineStart + 1);
    }

    static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String unxml(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        return root.getClass().getSimpleName() + (msg == null ? "" : "：" + msg);
    }

    // ---------------------------------------------------------------- files

    private static Charset charsetOf(File f) throws IOException {
        byte[] head = new byte[200];
        InputStream in = new FileInputStream(f);
        int n;
        try {
            n = in.read(head);
        } finally {
            in.close();
        }
        Matcher m = Pattern.compile("encoding=[\"']([A-Za-z0-9._-]+)[\"']").matcher(new String(head, 0, Math.max(n, 0), "ISO-8859-1"));
        if (m.find()) {
            try {
                return Charset.forName(m.group(1));
            } catch (Exception ignored) {
                // unknown name: fall through
            }
        }
        return Charset.forName("UTF-8");
    }

    private static byte[] readBytes(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) {
                out.write(b, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
