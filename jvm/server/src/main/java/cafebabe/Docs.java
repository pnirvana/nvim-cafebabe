package cafebabe;

import java.util.regex.*;

/** Converts Javadoc/Groovydoc comments to Markdown. */
public final class Docs {
    public static String markdown(String doc) {
        if (doc == null || doc.isBlank()) return "";
        String s = doc.strip();
        if (s.startsWith("/**")) s = s.substring(3, s.endsWith("*/") ? s.length() - 2 : s.length());
        s = s.replaceAll("(?m)^[ \\t]*\\*[ \\t]?", "");
        s = inline(s);
        s = s.replaceAll("(?is)<pre>\\s*(?:<code>)?(.*?)(?:</code>)?\\s*</pre>", "\n```java\n$1\n```\n")
             .replaceAll("(?i)</?p\\s*/?>", "\n\n").replaceAll("(?i)<br\\s*/?>", "  \n")
             .replaceAll("(?i)<li>\\s*", "\n- ").replaceAll("(?i)</?(ul|ol|li|dl|dd|table|tbody|thead|tr|blockquote|div|span)[^>]*>", "")
             .replaceAll("(?i)<dt>", "\n- ").replaceAll("(?i)<(/?)(b|strong)>", "**").replaceAll("(?i)<(/?)(i|em|var)>", "*")
             .replaceAll("(?i)</?(code|tt)>", "`").replaceAll("(?is)<h\\d[^>]*>(.*?)</h\\d>", "\n**$1**\n")
             .replaceAll("(?is)<a\\s[^>]*href=\"([^\"]*)\"[^>]*>(.*?)</a>", "$2").replaceAll("(?i)</?(a|th|td|caption|sup|sub|small|hr|img|dt)\\b[^>]*>", " ")
             .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#064;", "@").replace("&amp;", "&");
        StringBuilder body = new StringBuilder(), tags = new StringBuilder();
        boolean inTag = false;
        for (String line : s.split("\n")) {
            String t = line.strip();
            Matcher m = Pattern.compile("^@(\\w+)\\s*(.*)$").matcher(t);
            if (m.matches()) {
                inTag = true;
                String k = m.group(1), v = m.group(2);
                switch (k) {
                    case "param", "throws", "exception" -> {
                        String[] w = v.split("\\s+", 2);
                        tags.append("\n- ").append(k.equals("param") ? "" : "throws ").append('`').append(w[0]).append('`').append(w.length > 1 ? " — " + w[1] : "");
                    }
                    case "return" -> tags.append("\n- **returns** ").append(v);
                    case "deprecated" -> body.insert(0, "**Deprecated.** " + v + "\n\n");
                    case "see", "since" -> tags.append("\n- *").append(k).append("* ").append(v);
                    default -> inTag = !k.matches("author|version|serial\\w*|jls|apiNote|implNote|implSpec");
                }
            } else if (inTag) tags.append(t.isEmpty() ? "" : " " + t);
            else body.append(line).append('\n');
        }
        return (body.toString().replaceAll("\n{3,}", "\n\n").strip() + (tags.isEmpty() ? "" : "\n" + tags)).strip();
    }

    /** Resolves inline tags, allowing nested braces in {@code}. */
    private static String inline(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (!s.startsWith("{@", i)) { out.append(s.charAt(i)); continue; }
            int depth = 0, e = i;
            for (; e < s.length(); e++) {
                if (s.charAt(e) == '{') depth++;
                else if (s.charAt(e) == '}' && --depth == 0) break;
            }
            String[] w = s.substring(i + 2, Math.min(e, s.length())).split("\\s+", 2);
            String v = w.length > 1 ? w[1] : "";
            switch (w[0]) {
                case "code", "literal", "value" -> out.append(v.contains("\n") ? v : "`" + v + "`");
                case "link", "linkplain" -> {
                    Matcher m = Pattern.compile("^([^\\s(]+(?:\\([^)]*\\))?)\\s*(.*)$", Pattern.DOTALL).matcher(v);
                    out.append('`').append(m.matches() ? (m.group(2).isBlank() ? m.group(1).replaceFirst("^#", "").replace('#', '.') : m.group(2)) : v).append('`');
                }
                case "inheritDoc" -> { }
                default -> out.append(v);
            }
            i = e;
        }
        return out.toString();
    }
}
