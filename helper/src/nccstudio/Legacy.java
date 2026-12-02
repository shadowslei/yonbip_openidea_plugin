package nccstudio;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Settings an IDEA project already has from the original plugin, so the Home dialog can
 * start from them:
 *
 * - `.idea/NCHomeConfigSetting.xml` (component NCHomeConfig): `homePath`;
 * - its "YonBuilder Premium服务" run configuration (type NCCloud) in `.idea/workspace.xml`
 *   or `.run/*.run.xml`: `hotwebs`, `exModules` and the `vmParams` template, whose
 *   options beyond the standard template are kept as extra VM options;
 * - `.nc-home-config.json` (written by other YonBIP tools): `homePath`, `hotwebs`,
 *   `vmParameters`, as a fallback.
 *
 * Only these fields are read: the developer account, passwords and tokens stored next to
 * them are left alone.
 */
final class Legacy {
    private Legacy() {}

    /** Options of the standard template: the run configuration writes these itself. */
    private static final Pattern STANDARD = Pattern.compile(
            "-D(nc\\.exclude\\.modules|nc\\.runMode|nc\\.server\\.location|EJBConfigDir|org\\.owasp\\.esapi\\.resources"
                    + "|ExtServiceConfigDir|uap\\.hotwebs|uap\\.disable\\.codescan|file\\.encoding|user\\.timezone"
                    + "|apple\\.awt\\.UIElement)=.*|--add-opens(=.*)?|-Xmx.*");

    static Json read(File project) {
        Json out = Json.obj().put("ok", true);
        List<String> sources = new ArrayList<String>();

        String home = null;
        File setting = new File(project, ".idea/NCHomeConfigSetting.xml");
        Document doc = parse(setting);
        if (doc != null) {
            home = expand(option(doc.getDocumentElement(), "homePath"), project);
            if (home != null) {
                sources.add(".idea/NCHomeConfigSetting.xml");
            }
        }

        Element server = serverConfiguration(project, sources);
        String hotwebs = server == null ? null : blankToNull(option(server, "hotwebs"));
        String exModules = server == null ? null : option(server, "exModules");
        String vmParams = server == null ? null : option(server, "vmParams");

        File json = new File(project, ".nc-home-config.json");
        if (json.isFile()) {
            try {
                String text = ProjectFiles.read(json);
                boolean used = false;
                if (home == null && (home = blankToNull(jsonString(text, "homePath"))) != null) {
                    used = true;
                }
                if (hotwebs == null && (hotwebs = blankToNull(jsonString(text, "hotwebs"))) != null) {
                    used = true;
                }
                if (vmParams == null && (vmParams = blankToNull(jsonString(text, "vmParameters"))) != null) {
                    used = true;
                }
                if (used) {
                    sources.add(".nc-home-config.json");
                }
            } catch (Exception ignored) {
                // unreadable: skip it
            }
        }

        String xmx = null;
        List<String> extra = new ArrayList<String>();
        if (vmParams != null) {
            for (String o : Settings.splitOptions(vmParams)) {
                if (o.startsWith("-Xmx")) {
                    xmx = o.substring(4);
                } else if (!STANDARD.matcher(o).matches() && !extra.contains(o)) {
                    extra.add(o);
                }
            }
        }

        out.put("found", !sources.isEmpty());
        out.put("sources", sources);
        Json config = Json.obj();
        if (home != null) {
            config.put("home", home);
        }
        if (hotwebs != null) {
            config.put("hotwebs", hotwebs);
        }
        if (exModules != null) {
            config.put("exModules", exModules.trim());
        }
        if (xmx != null) {
            config.put("xmx", xmx);
        }
        if (vmParams != null) {
            config.put("vmExtra", Settings.joinOptions(extra));
        }
        out.put("config", config);
        return out;
    }

    /** The first NCCloud server configuration, shared (`.run`) ones before workspace ones. */
    private static Element serverConfiguration(File project, List<String> sources) {
        File[] runs = new File(project, ".run").listFiles();
        if (runs != null) {
            java.util.Arrays.sort(runs);
            for (File f : runs) {
                if (f.getName().endsWith(".run.xml")) {
                    Element c = firstServer(parse(f));
                    if (c != null) {
                        sources.add(".run/" + f.getName());
                        return c;
                    }
                }
            }
        }
        Element c = firstServer(parse(new File(project, ".idea/workspace.xml")));
        if (c != null) {
            sources.add(".idea/workspace.xml（" + c.getAttribute("name") + "）");
        }
        return c;
    }

    private static Element firstServer(Document doc) {
        if (doc == null) {
            return null;
        }
        NodeList list = doc.getElementsByTagName("configuration");
        for (int i = 0; i < list.getLength(); i++) {
            Element c = (Element) list.item(i);
            if ("NCCloud".equals(c.getAttribute("type")) && !"true".equals(c.getAttribute("default"))) {
                return c;
            }
        }
        return null;
    }

    /** `<option name="key" value="..."/>` directly or nested under `e`. */
    private static String option(Element e, String key) {
        NodeList list = e.getElementsByTagName("option");
        for (int i = 0; i < list.getLength(); i++) {
            Element o = (Element) list.item(i);
            if (key.equals(o.getAttribute("name")) && o.hasAttribute("value")) {
                return o.getAttribute("value");
            }
        }
        return null;
    }

    private static Document parse(File f) {
        if (!f.isFile()) {
            return null;
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setExpandEntityReferences(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(f);
        } catch (Exception e) {
            return null;
        }
    }

    /** `$PROJECT_DIR$` / `$USER_HOME$` expanded and the path normalized. */
    static String expand(String path, File project) {
        path = blankToNull(path);
        if (path == null) {
            return null;
        }
        path = path.replace("$PROJECT_DIR$", ProjectFiles.slashes(project.getAbsolutePath()))
                .replace("$USER_HOME$", ProjectFiles.slashes(System.getProperty("user.home")));
        if (path.contains("$")) {
            return null;
        }
        try {
            return ProjectFiles.slashes(new File(path).getCanonicalPath());
        } catch (java.io.IOException e) {
            return ProjectFiles.slashes(new File(path).getAbsolutePath());
        }
    }

    /** A top-level string value of a flat JSON object (enough for these config files). */
    static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        if (!m.find()) {
            return null;
        }
        String raw = m.group(1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'u':
                        if (i + 4 < raw.length()) {
                            sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                            i += 4;
                        }
                        break;
                    default: sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String blankToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }
}
