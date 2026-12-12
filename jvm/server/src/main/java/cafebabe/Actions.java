package cafebabe;

import cafebabe.Sources.Source;
import cafebabe.Sym.Kind;
import cafebabe.Sym.Ref;
import cafebabe.Text.Span;
import cafebabe.java.*;

import com.google.gson.*;

import java.util.*;
import java.util.regex.*;

/** Quick fixes, generators and refactorings. */
public final class Actions {
    private final Engine engine;

    public Actions(Engine e) { engine = e; }

    private static JsonObject action(String title, String kind, Source s, List<JsonObject> edits) {
        return J.obj("title", title, "kind", kind, "edit", J.obj("documentChanges", J.arr(List.of(Engine.document(s, edits)))));
    }

    /** Lets the client start a rename on the freshly introduced name. */
    private static JsonObject thenRename(JsonObject action, Source s, int line, int col) {
        action.add("command", J.obj("title", "Rename", "command", "cafebabe.renameAt", "arguments", List.of(J.obj("uri", Uris.of(s.path), "line", line, "character", col))));
        return action;
    }

    public JsonArray actions(Source s, int start, int end, JsonObject context) {
        List<String> only = J.strs(context, "only");
        JsonArray out = new JsonArray();
        if (wants(only, "source.organizeImports")) {
            JsonObject e = new Imports(s.text, s.groovy, s.pkg()).organize(Engine.used(s), missing(s));
            if (e != null) out.add(action("Organize imports", "source.organizeImports", s, List.of(e)));
        }
        if (wants(only, "quickfix")) { quickfixes(s, context, out); inspections(s, start, end, out); }
        if (wants(only, "refactor")) refactorings(s, start, end, out);
        if (wants(only, "source") && only.stream().noneMatch(k -> k.startsWith("source.o"))) generators(s, start, out);
        return out;
    }

    private static boolean wants(List<String> only, String kind) {
        return only.isEmpty() || only.stream().anyMatch(k -> kind.equals(k) || kind.startsWith(k + ".") || k.startsWith(kind + "."));
    }

    private static final Pattern UNRESOLVED = Pattern.compile("(?s)symbol:\\s+(class|variable)\\s+(\\w+)|unable to resolve class ([\\w.]+)|The variable \\[([A-Z]\\w*)] is undeclared|No such property: ([A-Z]\\w*) for class");

    private static String unresolved(JsonObject d) {
        Matcher m = UNRESOLVED.matcher(J.str(d, "message", ""));
        if (!m.find()) return null;
        String n = m.group(2) != null ? m.group(2) : m.group(3) != null ? m.group(3) : m.group(4) != null ? m.group(4) : m.group(5);
        return n.contains(".") || m.group(1) != null && m.group(1).equals("variable") && !Character.isUpperCase(n.charAt(0)) ? null : n;
    }

    /** Unresolved type names with exactly one import candidate. */
    private Set<String> missing(Source s) {
        Set<String> out = new TreeSet<>();
        for (JsonElement d : engine.diagnostics(s)) {
            String n = unresolved(d.getAsJsonObject());
            if (n == null) continue;
            List<String> c = engine.candidates(s, n);
            if (c.size() == 1) out.add(c.get(0).replace('$', '.'));
        }
        return out;
    }

    private void quickfixes(Source s, JsonObject context, JsonArray out) {
        Imports im = new Imports(s.text, s.groovy, s.pkg());
        Set<String> done = new HashSet<>();
        for (JsonObject d : J.objs(context, "diagnostics")) {
            String n = unresolved(d), code = J.str(d, "code", ""), msg = J.str(d, "message", "");
            int at = s.text.offset(J.sub(J.sub(d, "range"), "start"));
            if (n != null && done.add(n)) {
                List<String> c = engine.candidates(s, n);
                for (String q : c.subList(0, Math.min(8, c.size()))) {
                    JsonObject e = im.add(q.replace('$', '.'));
                    if (e == null) continue;
                    JsonObject a = action("Import " + q.replace('$', '.'), "quickfix", s, List.of(e));
                    a.add("diagnostics", J.arr(List.of(d)));
                    if (c.size() == 1) a.addProperty("isPreferred", true);
                    out.add(a);
                }
                out.add(createClass(s, n));
            }
            if (code.equals(Loggers.CODE)) for (Finding.Fix f : Loggers.fixes(engine, s, at)) if (done.add(f.title())) out.add(action(f.title(), "quickfix", s, edits(s, f)));
            Finding.Fix missing = new Syntax(s).fix(code, msg, at);
            if (missing != null && done.add(missing.toString())) {
                JsonObject x = action(missing.title(), "quickfix", s, edits(s, missing));
                x.add("diagnostics", J.arr(List.of(d)));
                x.addProperty("isPreferred", true);
                out.add(x);
            }
            if (code.equals("unused.import")) {
                int l = s.text.line(at);
                out.add(action("Remove unused import", "quickfix", s, List.of(s.text.edit(s.text.lineStart(l), s.text.lineStart(l + 1), ""))));
            }
            if (code.contains("unreported.exception")) exceptions(s, at, msg, out);
            if (code.contains("does.not.override.abstract") || msg.contains("Can't have an abstract method in a non-abstract class") || msg.contains("must implement")) implement(s, at, out, "quickfix");
            Matcher m = Pattern.compile("(?s)symbol:\\s+method\\s+(\\w+)\\((.*?)\\)\\s*(?:location:\\s+(.*))?$").matcher(msg);
            if (m.find()) createMethod(s, at, m.group(1), m.group(2), m.group(3), out);
            Matcher v = Pattern.compile("(?s)symbol:\\s+variable\\s+([a-z]\\w*)").matcher(msg);
            if (v.find()) createField(s, at, v.group(1), out);
        }
    }

    private static List<JsonObject> edits(Source s, Finding.Fix f) {
        List<JsonObject> e = new ArrayList<>();
        for (Finding.Edit x : f.edits()) e.add(s.text.edit(x.start(), x.end(), x.text()));
        Imports im = new Imports(s.text, s.groovy, s.pkg());
        for (String i : f.imports()) { JsonObject x = im.add(i); if (x != null) e.add(x); }
        return e;
    }

    private void inspections(Source s, int a, int b, JsonArray out) {
        List<Finding> all = engine.inspections.of(s), near = all.stream().filter(f -> f.span().start() <= b && a <= f.span().end()).toList();
        if (near.isEmpty() && a == b) near = all.stream().filter(f -> s.text.line(f.span().start()) == s.text.line(a)).toList(); // like other fixes, for the whole line
        Set<String> seen = new HashSet<>();
        for (Finding f : near) for (Finding.Fix x : f.fixes()) if (seen.add(x.title() + f.span())) out.add(action(x.title(), "quickfix", s, edits(s, x)));
        for (Finding f : near) {
            if (!seen.add(f.id())) continue;
            List<JsonObject> every = new ArrayList<>();
            Set<String> imports = new LinkedHashSet<>();
            int n = 0, last = -1;
            for (Finding g : all) {
                if (!g.id().equals(f.id()) || g.fixes().isEmpty() || f.fixes().isEmpty()) continue;
                int from = g.fixes().get(0).edits().stream().mapToInt(Finding.Edit::start).min().orElse(0), to = g.fixes().get(0).edits().stream().mapToInt(Finding.Edit::end).max().orElse(0);
                if (from < last) continue; // nested in the previous one
                last = Math.max(to, from + 1);
                n++;
                every.addAll(edits(s, new Finding.Fix("", g.fixes().get(0).edits(), List.of())));
                imports.addAll(g.fixes().get(0).imports());
            }
            if (n > 1) {
                every.addAll(edits(s, new Finding.Fix("", List.of(), List.copyOf(imports).subList(0, Math.min(1, imports.size())))));
                if (imports.size() < 2) out.add(action("Fix all " + n + " '" + f.id() + "' problems in this file", "quickfix", s, every));
            }
            int line = s.text.lineStart(s.text.line(f.span().start()));
            out.add(action("Suppress '" + f.id() + "' here", "quickfix", s, List.of(s.text.edit(line, line, s.text.indentAt(line) + "//noinspection " + f.id() + "\n"))));
        }
    }

    private static JsonObject createClass(Source s, String n) {
        String ext = s.groovy ? ".groovy" : ".java";
        String text = (s.pkg().isEmpty() ? "" : "package " + s.pkg() + (s.groovy ? "" : ";") + "\n\n") + (s.groovy ? "" : "public ") + "class " + n + " {\n}\n", uri = Uris.of(s.path.resolveSibling(n + ext));
        JsonObject zero = J.obj("line", 0, "character", 0);
        return J.obj("title", "Create class '" + n + "'", "kind", "quickfix", "edit", J.obj("documentChanges", J.arr(List.of(
                J.obj("kind", "create", "uri", uri, "options", J.obj("ignoreIfExists", true)),
                J.obj("textDocument", J.obj("uri", uri, "version", JsonNull.INSTANCE), "edits", J.arr(List.of(J.obj("range", J.obj("start", zero, "end", zero), "newText", text))))))));
    }

    private void exceptions(Source s, int at, String msg, JsonArray out) {
        Matcher m = Pattern.compile("unreported exception ([\\w.$]+)").matcher(msg);
        if (!m.find()) return;
        String full = m.group(1), n = Sym.simple(full);
        JsonObject im = full.contains(".") ? new Imports(s.text, false, s.pkg()).add(full) : null;
        Span st = engine.unit(s).statement(at);
        if (st != null) {
            String ind = s.text.indentAt(st.start()), body = s.text.sub(st).replace("\n", "\n    ");
            List<JsonObject> e = new ArrayList<>(List.of(s.text.edit(st.start(), st.end(), "try {\n" + ind + "    " + body + "\n" + ind + "} catch (" + n + " e) {\n" + ind + "    throw new RuntimeException(e);\n" + ind + "}")));
            if (im != null) e.add(im);
            out.add(action("Surround with try/catch", "quickfix", s, e));
        }
        Decl d = Engine.enclosing(engine.decls(s), at);
        if (d == null || !d.isMethod()) return;
        int close = closing(s, s.text.s.indexOf('(', d.span.end()));
        if (close < 0) return;
        String rest = s.text.s.substring(close + 1);
        Matcher t = Pattern.compile("^\\s*throws\\s+[\\w.,\\s]*[\\w]").matcher(rest);
        int pos = t.find() ? close + 1 + t.end() : close + 1;
        List<JsonObject> e = new ArrayList<>(List.of(s.text.edit(pos, pos, pos == close + 1 ? " throws " + n : ", " + n)));
        if (im != null) e.add(im);
        out.add(action("Add 'throws " + n + "'", "quickfix", s, e));
    }

    private static int closing(Source s, int open) {
        int d = 0;
        for (Lexer.Token t : Lexer.lex(s.text.s, s.groovy)) {
            if (t.start() < open) continue;
            if (t.is("(")) d++;
            else if (t.is(")") && --d == 0) return t.start();
        }
        return -1;
    }

    private Decl enclosingType(Source s, int at) {
        Decl[] r = {null};
        Decl.walk(engine.decls(s), d -> { if (d.isType() && d.full.has(at)) r[0] = d; });
        return r[0];
    }

    /** Edit adding members before the closing brace of a type. */
    private JsonObject append(Source s, Decl type, String code) {
        int close = s.text.s.lastIndexOf('}', Math.max(type.full.start(), type.full.end() - 1));
        String ind = s.text.indentAt(type.full.start()), in = ind + "    ";
        String block = "\n" + (in + code.strip().replace("\t", "    ").replace("\n", "\n" + in)).replaceAll("(?m)^[ ]+$", "") + "\n";
        int ls = s.text.lineStart(s.text.line(close));
        if (s.text.s.substring(ls, close).isBlank() && ls > type.full.start()) return s.text.edit(ls, ls, block);
        return s.text.edit(close, close, block + ind);
    }

    private void createMethod(Source s, int at, String name, String args, String location, JsonArray out) {
        Source in = s;
        Decl type = enclosingType(s, at);
        if (location != null) {
            Matcher m = Pattern.compile("(?:of type|class|interface)\\s+([\\w.$]+)").matcher(location);
            if (m.find()) {
                Source other = engine.sources.type(s.scope, m.group(1));
                if (other != null) { in = other; type = Decl.type(engine.decls(other), m.group(1)); }
                else if (!m.group(1).contains(".") || engine.sources.type(null, m.group(1)) == null && location.contains("of type")) { if (location.contains("of type")) return; }
            }
        }
        if (type == null) return;
        StringJoiner ps = new StringJoiner(", ");
        int i = 1;
        for (String a : args.isBlank() ? new String[0] : args.split(",(?![^<]*>)")) {
            String t = a.strip().replaceAll("\\b(?:[a-z_]\\w*\\.)+", "").replace("<null>", "Object");
            ps.add(t + " " + (t.matches("[A-Z]\\w*") ? Character.toLowerCase(t.charAt(0)) + t.substring(1) : "arg" + i));
            i++;
        }
        boolean iface = type.kind == Decl.Kind.INTERFACE;
        String code = iface ? "void " + name + "(" + ps + ");" : (in == s ? "private " : "public ") + "void " + name + "(" + ps + ") {\n\tthrow new UnsupportedOperationException(\"" + name + "\");\n}";
        out.add(action("Create method '" + name + "' in " + type.name, "quickfix", in, List.of(append(in, type, code))));
    }

    private void createField(Source s, int at, String name, JsonArray out) {
        Decl type = enclosingType(s, at);
        if (type == null) return;
        Span st = engine.unit(s).statement(at);
        if (st != null) out.add(action("Create local variable '" + name + "'", "quickfix", s, List.of(s.text.edit(st.start(), st.start(), "Object " + name + " = null;\n" + s.text.indentAt(st.start())))));
        int b = s.text.s.indexOf('{', type.span.end());
        if (b > 0) out.add(action("Create field '" + name + "'", "quickfix", s, List.of(s.text.edit(b + 1, b + 1, "\n" + s.text.indentAt(type.full.start()) + "    private Object " + name + ";"))));
    }

    private void implement(Source s, int at, JsonArray out, String kind) {
        Decl t = enclosingType(s, at);
        if (t == null || t.isAbstract || t.kind == Decl.Kind.INTERFACE || t.kind == Decl.Kind.TRAIT) return;
        Set<String> types = new LinkedHashSet<>();
        List<String> stubs = engine.unit(s) instanceof JavaUnit u ? JavaStubs.missing(u, t.owner, types) : ((cafebabe.groovy.GroovyUnit) engine.unit(s)).missing(t.owner, types);
        if (stubs.isEmpty()) return;
        List<JsonObject> e = new ArrayList<>();
        Imports im = new Imports(s.text, s.groovy, s.pkg());
        for (String n : types) { JsonObject x = im.add(n); if (x != null) e.add(x); }
        e.add(append(s, t, String.join("\n\n", stubs)));
        out.add(action("Implement " + stubs.size() + " missing method" + (stubs.size() > 1 ? "s" : ""), kind, s, e));
    }

    private void generators(Source s, int at, JsonArray out) {
        Decl t = enclosingType(s, at);
        if (t == null) return;
        if (!t.supers.isEmpty() && out.asList().stream().noneMatch(x -> J.str(x.getAsJsonObject(), "title").startsWith("Implement"))) implement(s, at, out, "source.implement");
        List<Decl> fields = t.children.stream().filter(c -> c.isVariable() && !c.isStatic && c.kind != Decl.Kind.CONSTANT).toList();
        if (!s.groovy && t.kind == Decl.Kind.CLASS && !fields.isEmpty()) {
            List<Decl> init = fields.stream().filter(f -> !s.text.sub(f.full).contains("=") ).toList();
            Set<String> have = new HashSet<>();
            for (Decl c : t.children) if (c.isMethod()) have.add(c.name);
            if (!init.isEmpty() && t.children.stream().noneMatch(c -> c.kind == Decl.Kind.CTOR && c.params.size() == init.size())) {
                StringJoiner ps = new StringJoiner(", "), as = new StringJoiner("\n\t");
                for (Decl f : init) { ps.add(f.detail + " " + f.name); as.add("this." + f.name + " = " + f.name + ";"); }
                int last = fields.get(fields.size() - 1).full.end();
                String in = s.text.indentAt(t.full.start()) + "    ";
                String code = "public " + t.name + "(" + ps + ") {\n\t" + as + "\n}";
                out.add(action("Generate constructor", "source.generate", s, List.of(s.text.edit(last, last, "\n\n" + in + code.replace("\t", "    ").replace("\n", "\n" + in)))));
            }
            List<String> get = new ArrayList<>(), set = new ArrayList<>();
            for (Decl f : fields) {
                String cap = Sym.capitalize(f.name), g = (f.detail.equals("boolean") ? "is" : "get") + cap;
                if (!have.contains(g)) get.add("public " + f.detail + " " + g + "() {\n\treturn " + f.name + ";\n}");
                if (!have.contains("set" + cap) && !s.text.s.substring(f.full.start(), f.span.start()).contains("final ")) set.add("public void set" + cap + "(" + f.detail + " " + f.name + ") {\n\tthis." + f.name + " = " + f.name + ";\n}");
            }
            if (!get.isEmpty()) out.add(action("Generate getters", "source.generate", s, List.of(append(s, t, String.join("\n\n", get)))));
            if (!set.isEmpty()) { List<String> both = new ArrayList<>(get); both.addAll(set); out.add(action("Generate getters and setters", "source.generate", s, List.of(append(s, t, String.join("\n\n", both))))); }
            Imports im = new Imports(s.text, false, s.pkg());
            if (!have.contains("equals") && !have.contains("hashCode")) {
                StringJoiner eq = new StringJoiner("\n\t\t&& "), h = new StringJoiner(", ");
                for (Decl f : fields) {
                    eq.add(f.detail.matches("byte|short|int|long|char|boolean") ? f.name + " == that." + f.name : f.detail.matches("double|float") ? Sym.capitalize(f.detail) + ".compare(" + f.name + ", that." + f.name + ") == 0"
                            : f.detail.endsWith("[]") ? "java.util.Arrays.equals(" + f.name + ", that." + f.name + ")" : "Objects.equals(" + f.name + ", that." + f.name + ")");
                    h.add(f.name);
                }
                String code = "@Override\npublic boolean equals(Object o) {\n\tif (this == o) {\n\t\treturn true;\n\t}\n\tif (o == null || getClass() != o.getClass()) {\n\t\treturn false;\n\t}\n\t" + t.name + " that = (" + t.name + ") o;\n\treturn " + eq + ";\n}\n\n@Override\npublic int hashCode() {\n\treturn Objects.hash(" + h + ");\n}";
                List<JsonObject> e = new ArrayList<>(List.of(append(s, t, code)));
                JsonObject x = im.add("java.util.Objects");
                if (x != null) e.add(x);
                out.add(action("Generate equals() and hashCode()", "source.generate", s, e));
            }
            if (!have.contains("toString")) {
                StringJoiner j = new StringJoiner(" + \", ");
                for (Decl f : fields) j.add(f.name + "=\" + " + f.name);
                out.add(action("Generate toString()", "source.generate", s, List.of(append(s, t, "@Override\npublic String toString() {\n\treturn \"" + t.name + "{" + j + " + \"}\";\n}"))));
            }
        }
        if (s.scope != null && !s.scope.test && t.kind != Decl.Kind.INTERFACE && t.kind != Decl.Kind.ANNOTATION)
            out.add(J.obj("title", "Create test for " + t.name, "kind", "source.test", "command", J.obj("title", "Create test", "command", "cafebabe.createTest", "arguments", List.of(J.obj("uri", Uris.of(s.path), "type", t.owner)))));
    }

    // ---- refactorings

    private void refactorings(Source s, int a, int b, JsonArray out) {
        String src = s.text.s;
        Unit u = engine.unit(s);
        if (a == b) { inline(s, u, a, out); return; }
        while (a < b && Character.isWhitespace(src.charAt(a))) a++;
        while (b > a && (Character.isWhitespace(src.charAt(b - 1)) || src.charAt(b - 1) == ';' && u.expression(a, b - 1) != null)) b--;
        if (a >= b) return;
        Unit.Expr e = u.expression(a, b);
        Decl type = enclosingType(s, a), member = Engine.enclosing(engine.decls(s), a);
        if (e != null) {
            Span st = u.statement(a);
            String name = suggest(src.substring(a, b), e.type(), used(u, member));
            String end = s.groovy ? "" : ";";
            if (st != null) {
                String decl = (e.type().contains("&") || e.type().contains("capture") ? "var" : s.groovy ? "def" : e.type()) + " " + name + " = " + src.substring(a, b) + end;
                int line = s.text.line(st.start()), col = st.start() - s.text.lineStart(line) + decl.indexOf(" " + name + " ") + 1;
                List<JsonObject> edits = new ArrayList<>();
                if (st.start() == a && src.substring(b, st.end()).matches(";?\\s*")) edits.add(s.text.edit(a, st.end(), decl));
                else {
                    edits.add(s.text.edit(st.start(), st.start(), decl + "\n" + s.text.indentAt(st.start())));
                    edits.add(s.text.edit(a, b, name));
                }
                out.add(thenRename(action("Extract variable", "refactor.extract", s, edits), s, line, col));
                // Same text elsewhere in the rest of the enclosing member.
                if (member != null && st.start() != a) {
                    List<JsonObject> all = new ArrayList<>(edits);
                    String text = src.substring(a, b);
                    for (int i = src.indexOf(text, b); i >= 0 && i < member.full.end(); i = src.indexOf(text, i + text.length())) if (u.expression(i, i + text.length()) != null) all.add(s.text.edit(i, i + text.length(), name));
                    if (all.size() > 2) out.add(thenRename(action("Extract variable (replace " + (all.size() - 1) + " occurrences)", "refactor.extract", s, all), s, line, col));
                }
            }
            if (type != null && type.kind != Decl.Kind.INTERFACE) {
                int br = src.indexOf('{', type.span.end());
                String in = s.text.indentAt(type.full.start()) + "    ";
                boolean constant = true;
                for (Ref r : u.refs()) if (r.span().start() >= a && r.span().end() <= b && r.sym().kind() == Kind.LOCAL) constant = false;
                if (br > 0 && constant) {
                    String t = s.groovy && e.type().equals("def") ? "def" : e.type(), up = name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
                    String decl = (s.groovy ? "static final " : "private static final ") + t + " " + up + " = " + src.substring(a, b) + end;
                    out.add(thenRename(action("Extract constant", "refactor.extract", s, List.of(s.text.edit(br + 1, br + 1, "\n" + in + decl), s.text.edit(a, b, up))), s, s.text.line(br) + 1, in.length() + decl.indexOf(" " + up + " ") + 1));
                }
            }
        }
        extractMethod(s, u, type, member, a, b, e, out);
    }

    private static Set<String> used(Unit u, Decl member) {
        Set<String> out = new HashSet<>();
        for (Ref r : u.refs()) if (r.decl() && r.sym().kind() != Kind.METHOD && r.sym().kind() != Kind.CTOR && (member == null || r.sym().kind() != Kind.LOCAL || member.full.has(r.span().start()))) out.add(r.sym().name());
        return out;
    }

    private static String suggest(String expr, String type, Set<String> taken) {
        Matcher m = Pattern.compile("(\\w+)\\s*(\\([^()]*(?:\\([^()]*\\)[^()]*)*\\))?$").matcher(expr);
        String n = expr.startsWith("new ") ? type.replaceAll("<.*", "") : m.find() && !Character.isDigit(m.group(1).charAt(0)) ? m.group(1).replaceFirst("^(get|is|find|create|to)(?=[A-Z])", "") : type.replaceAll("<.*|\\[.*", "");
        if (n.isEmpty() || !Character.isJavaIdentifierStart(n.charAt(0))) n = "value";
        n = Character.toLowerCase(n.charAt(0)) + n.substring(1);
        if (javax.lang.model.SourceVersion.isKeyword(n) || n.equals("def") || n.equals("string")) n = "value";
        String r = n;
        for (int i = 2; taken.contains(r); i++) r = n + i;
        return r;
    }

    private void extractMethod(Source s, Unit u, Decl type, Decl member, int a, int b, Unit.Expr expr, JsonArray out) {
        if (type == null || member == null || member.isType()) return;
        String src = s.text.s;
        if (expr == null) { // whole statements of one block
            Span first = u.statement(a), last = u.statement(b - 1);
            if (first == null || last == null || first.start() != a || last.end() < b || !src.substring(b, last.end()).matches(";?\\s*")) return;
            b = last.end();
            if (Text.find(src.substring(a, b), "return", 0) >= 0 || src.substring(a, b).matches("(?s).*\\b(break|continue)\\b.*") && !src.substring(a, b).matches("(?s).*\\b(for|while|switch)\\b.*")) return;
        }
        Map<Sym, Ref> params = new LinkedHashMap<>(), results = new LinkedHashMap<>();
        for (Ref r : u.refs()) {
            if (r.sym().kind() != Kind.LOCAL) continue;
            boolean in = r.span().start() >= a && r.span().end() <= b, declaredIn = r.sym().offset() >= a && r.sym().offset() < b;
            if (in && !declaredIn) {
                params.putIfAbsent(r.sym(), r);
                if (src.substring(r.span().end()).matches("(?s)\\s*([-+*/%&|^]?=(?!=)|\\+\\+|--).*") || src.substring(0, r.span().start()).matches("(?s).*(\\+\\+|--)\\s*")) results.putIfAbsent(r.sym(), r);
            }
            if (!in && declaredIn && r.span().start() >= b) results.putIfAbsent(r.sym(), r);
        }
        if (results.size() > 1 || expr != null && !results.isEmpty()) return;
        String name = "extracted", in = s.text.indentAt(type.full.start()) + "    ", end = s.groovy ? "" : ";";
        StringJoiner ps = new StringJoiner(", ", "(", ")"), as = new StringJoiner(", ", "(", ")");
        params.forEach((y, r) -> { String t = u.typeText(r); ps.add((t.equals("def") ? "" : t + " ") + y.name()); as.add(y.name()); });
        Ref res = results.isEmpty() ? null : results.values().iterator().next();
        String ret = expr != null ? expr.type() : res == null ? "void" : u.typeText(res);
        String body = src.substring(a, b), call = name + as, ind = s.text.indentAt(a);
        if (expr != null) body = (s.groovy ? "" : "return ") + body + end;
        else {
            body = body.replace("\n" + ind, "\n");
            if (res != null) {
                body += "\n" + (s.groovy ? "" : "return ") + res.sym().name() + end;
                boolean declared = res.sym().offset() >= a;
                call = (declared ? (s.groovy ? "def" : ret) + " " : "") + res.sym().name() + " = " + call;
            }
            call += end;
        }
        String mods = s.groovy ? "private " : "private " + (member.isStatic ? "static " : "");
        String method = "\n\n" + in + mods + ret + " " + name + ps + " {\n" + in + "    " + body.replace("\n", "\n" + in + "    ") + "\n" + in + "}";
        int line = s.text.line(a), col = a - s.text.lineStart(line) + call.indexOf(name + "(");
        out.add(thenRename(action("Extract method", "refactor.extract", s, List.of(s.text.edit(a, b, call), s.text.edit(member.full.end(), member.full.end(), method))), s, line, col));
    }

    private void inline(Source s, Unit u, int at, JsonArray out) {
        for (Ref r : u.at(at)) {
            if (r.sym().kind() != Kind.LOCAL) continue;
            Span st = u.statement(r.sym().offset());
            if (st == null) return;
            String src = s.text.s, decl = s.text.sub(st);
            Matcher m = Pattern.compile("(?s)^(?:final\\s+)?[\\w.<>\\[\\], ?]+\\s+" + Pattern.quote(r.sym().name()) + "\\s*=\\s*(.*?);?\\s*$").matcher(decl);
            if (!m.matches() || Pattern.compile("\\b(for|if|while|try)\\b").matcher(decl.substring(0, m.start(1))).find()) return;
            String value = m.group(1);
            boolean atom = value.matches("(?s)[\\w.]+(\\(.*\\))?|\"[^\"]*\"|'[^']*'") ;
            List<JsonObject> edits = new ArrayList<>();
            for (Ref x : u.refs()) {
                if (!x.sym().equals(r.sym()) || x.decl()) continue;
                if (src.substring(x.span().end()).matches("(?s)\\s*([-+*/]?=(?!=)|\\+\\+|--).*")) return; // reassigned
                boolean interpolated = x.span().start() > 0 && src.charAt(x.span().start() - 1) == '$';
                edits.add(s.text.edit(x.span().start(), x.span().end(), interpolated ? "{" + value + "}" : atom ? value : "(" + value + ")"));
            }
            if (edits.isEmpty()) return;
            int l = s.text.lineStart(s.text.line(st.start())), e = s.text.lineStart(s.text.line(st.end()) + 1);
            edits.add(0, s.text.edit(l, e, ""));
            out.add(action("Inline variable '" + r.sym().name() + "'", "refactor.inline", s, edits));
            return;
        }
    }
}
