package nccstudio;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A minimal JSON writer: objects keep insertion order. */
final class Json {
    private final Map<String, Object> fields;
    private final List<Object> items;

    private Json(Map<String, Object> fields, List<Object> items) {
        this.fields = fields;
        this.items = items;
    }

    static Json obj() {
        return new Json(new LinkedHashMap<String, Object>(), null);
    }

    static Json arr(Collection<?> values) {
        return new Json(null, new ArrayList<Object>(values));
    }

    Json put(String key, Object value) {
        fields.put(key, value);
        return this;
    }

    Object get(String key) {
        return fields == null ? null : fields.get(key);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        write(sb, this);
        return sb.toString();
    }

    /** Indented JSON (two spaces), for files people read and edit. */
    static String pretty(Object v) {
        StringBuilder sb = new StringBuilder();
        pretty(sb, v, "");
        return sb.append('\n').toString();
    }

    private static void pretty(StringBuilder sb, Object v, String indent) {
        if (v instanceof Map) {
            Json o = obj();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                o.put(String.valueOf(e.getKey()), e.getValue());
            }
            v = o;
        } else if (v instanceof Collection) {
            v = arr((Collection<?>) v);
        }
        if (!(v instanceof Json)) {
            write(sb, v);
            return;
        }
        Json j = (Json) v;
        String inner = indent + "  ";
        if (j.fields != null) {
            if (j.fields.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int n = 0;
            for (Map.Entry<String, Object> e : j.fields.entrySet()) {
                sb.append(inner);
                string(sb, e.getKey());
                sb.append(": ");
                pretty(sb, e.getValue(), inner);
                sb.append(++n < j.fields.size() ? ",\n" : "\n");
            }
            sb.append(indent).append('}');
        } else {
            if (j.items.isEmpty()) {
                sb.append("[]");
                return;
            }
            boolean simple = true;
            for (Object o : j.items) {
                simple &= !(o instanceof Json || o instanceof Map || o instanceof Collection);
            }
            if (simple && j.items.size() <= 4) {
                write(sb, j);
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < j.items.size(); i++) {
                sb.append(inner);
                pretty(sb, j.items.get(i), inner);
                sb.append(i + 1 < j.items.size() ? ",\n" : "\n");
            }
            sb.append(indent).append(']');
        }
    }

    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Json) {
            Json j = (Json) v;
            if (j.fields != null) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<String, Object> e : j.fields.entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    string(sb, e.getKey());
                    sb.append(':');
                    write(sb, e.getValue());
                }
                sb.append('}');
            } else {
                sb.append('[');
                for (int i = 0; i < j.items.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    write(sb, j.items.get(i));
                }
                sb.append(']');
            }
        } else if (v instanceof Boolean || v instanceof Number) {
            sb.append(v);
        } else if (v instanceof Map) {
            Json o = obj();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                o.put(String.valueOf(e.getKey()), e.getValue());
            }
            write(sb, o);
        } else if (v instanceof Collection) {
            write(sb, arr((Collection<?>) v));
        } else {
            string(sb, v.toString());
        }
    }

    private static void string(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
