package nccstudio;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A small JSON reader for the requests the plugin sends on stdin. */
final class JsonIn {
    private final String s;
    private int i;

    private JsonIn(String s) {
        this.s = s;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(String text) {
        JsonIn p = new JsonIn(text == null ? "" : text);
        p.ws();
        if (p.i >= p.s.length()) {
            return new LinkedHashMap<String, Object>();
        }
        Object v = p.value();
        if (!(v instanceof Map)) {
            throw new Main.UserError("请求不是 JSON 对象");
        }
        return (Map<String, Object>) v;
    }

    static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    /** Like {@link #str} but untrimmed (passwords). */
    static String raw(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private Object value() {
        ws();
        if (i >= s.length()) {
            throw err();
        }
        char c = s.charAt(i);
        if (c == '{') {
            i++;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            ws();
            if (peek('}')) {
                i++;
                return m;
            }
            while (true) {
                ws();
                String k = string();
                ws();
                expect(':');
                m.put(k, value());
                ws();
                if (peek(',')) {
                    i++;
                    ws();
                    if (peek('}')) { // trailing comma (JSON with comments, as Zed writes it)
                        i++;
                        return m;
                    }
                    continue;
                }
                expect('}');
                return m;
            }
        }
        if (c == '[') {
            i++;
            List<Object> l = new ArrayList<Object>();
            ws();
            if (peek(']')) {
                i++;
                return l;
            }
            while (true) {
                l.add(value());
                ws();
                if (peek(',')) {
                    i++;
                    ws();
                    if (peek(']')) {
                        i++;
                        return l;
                    }
                    continue;
                }
                expect(']');
                return l;
            }
        }
        if (c == '"') {
            return string();
        }
        if (s.startsWith("true", i)) {
            i += 4;
            return Boolean.TRUE;
        }
        if (s.startsWith("false", i)) {
            i += 5;
            return Boolean.FALSE;
        }
        if (s.startsWith("null", i)) {
            i += 4;
            return null;
        }
        int start = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
            i++;
        }
        if (start == i) {
            throw err();
        }
        return new java.math.BigDecimal(s.substring(start, i));
    }

    private String string() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') {
                return sb.toString();
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i >= s.length()) {
                break;
            }
            char e = s.charAt(i++);
            switch (e) {
                case 'n': sb.append('\n'); break;
                case 't': sb.append('\t'); break;
                case 'r': sb.append('\r'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'u':
                    sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                    break;
                default: sb.append(e);
            }
        }
        throw err();
    }

    /** Whitespace and line or block comments. */
    private void ws() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (s.startsWith("//", i)) {
                int n = s.indexOf('\n', i);
                i = n < 0 ? s.length() : n + 1;
            } else if (s.startsWith("/*", i)) {
                int n = s.indexOf("*/", i + 2);
                i = n < 0 ? s.length() : n + 2;
            } else {
                return;
            }
        }
    }

    private boolean peek(char c) {
        return i < s.length() && s.charAt(i) == c;
    }

    private void expect(char c) {
        if (!peek(c)) {
            throw err();
        }
        i++;
    }

    private Main.UserError err() {
        return new Main.UserError("请求的 JSON 格式不对（位置 " + i + "）");
    }
}
