package cafebabe.java;

import cafebabe.*;
import cafebabe.Sources.Source;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.tools.*;

/** File manager that serves project sources (including unsaved buffers, Groovy stubs and expanded Lombok) from memory. */
final class SourceManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
    /** A source presented to javac; text may differ from the file (stubs, expansions, completion patches). */
    static final class Unit extends SimpleJavaFileObject {
        final Source source;
        final String text, binaryName;

        Unit(Source source, String binaryName, String text) {
            super(URI.create(source.path.toUri().toString()), Kind.SOURCE);
            this.source = source;
            this.binaryName = binaryName;
            this.text = text;
        }

        @Override public CharSequence getCharContent(boolean ignore) { return text; }
        @Override public long getLastModified() { return Long.MAX_VALUE; }
        @Override public boolean isNameCompatible(String simpleName, Kind kind) { return !simpleName.endsWith("-info") || source.path.endsWith(simpleName + ".java"); }
        @Override public NestingKind getNestingKind() { return null; }
        @Override public Modifier getAccessLevel() { return null; }
        @Override public boolean equals(Object o) { return o instanceof Unit u && u.source == source && u.binaryName.equals(binaryName); }
        @Override public int hashCode() { return source.path.hashCode(); }
    }

    private final Project.Scope scope;
    private final Sources sources;
    private final Function<Source, String> view;
    /** The file being analysed; served from its root unit, not from the source path. */
    Source target;
    Unit targetUnit;
    /** The JDK module the analysed file belongs to: javac only accepts its packages as part of that module. */
    String module;

    private record Patch(String module) implements Location {
        @Override public String getName() { return "PATCH[" + module + "]"; }
        @Override public boolean isOutputLocation() { return false; }
    }

    SourceManager(StandardJavaFileManager std, Project.Scope scope, Sources sources, Function<Source, String> view) {
        super(std);
        this.scope = scope;
        this.sources = sources;
        this.view = view;
    }

    @Override public boolean hasLocation(Location l) { return l == StandardLocation.SOURCE_PATH || module != null && l == StandardLocation.PATCH_MODULE_PATH || super.hasLocation(l); }

    @Override public Location getLocationForModule(Location l, JavaFileObject f) throws IOException {
        if (module != null && l == StandardLocation.PATCH_MODULE_PATH) return f == targetUnit ? new Patch(module) : null;
        return super.getLocationForModule(l, f);
    }

    @Override public Location getLocationForModule(Location l, String name) throws IOException {
        return module != null && l == StandardLocation.PATCH_MODULE_PATH ? null : super.getLocationForModule(l, name);
    }

    @Override public String inferModuleName(Location l) throws IOException { return l instanceof Patch p ? p.module : super.inferModuleName(l); }

    @Override public Iterable<JavaFileObject> list(Location l, String pkg, Set<JavaFileObject.Kind> kinds, boolean recurse) throws IOException {
        if (l != StandardLocation.SOURCE_PATH) {
            return l == StandardLocation.CLASS_OUTPUT || l == StandardLocation.SOURCE_OUTPUT ? List.of() : super.list(l, pkg, kinds, recurse);
        }
        List<JavaFileObject> out = new ArrayList<>();
        if (!kinds.contains(JavaFileObject.Kind.SOURCE)) return out;
        for (Source s : sources.inPackage(scope, pkg)) {
            if (s == target) { out.add(targetUnit); continue; }
            for (String n : s.topLevel()) out.add(new Lazy(s, n));
        }
        return out;
    }

    /** Defers stub generation until javac actually wants the class. */
    private final class Lazy extends SimpleJavaFileObject {
        final Source source;
        final String name;

        Lazy(Source s, String name) {
            super(URI.create(s.path.toUri().toString()), Kind.SOURCE);
            source = s;
            this.name = name;
        }

        @Override public CharSequence getCharContent(boolean ignore) { return view.apply(source); }
        @Override public long getLastModified() { return Long.MAX_VALUE; }
        @Override public boolean isNameCompatible(String simpleName, Kind kind) { return !simpleName.endsWith("-info"); }
        @Override public boolean equals(Object o) { return o instanceof Lazy u && u.source == source && u.name.equals(name); }
        @Override public int hashCode() { return source.path.hashCode(); }
    }

    static Source sourceOf(JavaFileObject f) {
        return f instanceof Unit u ? u.source : f instanceof Lazy z ? z.source : null;
    }

    @Override public String inferBinaryName(Location l, JavaFileObject f) {
        if (f instanceof Unit u) return u.binaryName;
        if (f instanceof Lazy z) return z.name;
        return super.inferBinaryName(l, f);
    }

    @Override public boolean isSameFile(FileObject a, FileObject b) {
        boolean ma = a instanceof Unit || a instanceof Lazy, mb = b instanceof Unit || b instanceof Lazy;
        return ma || mb ? a.toUri().equals(b.toUri()) : super.isSameFile(a, b);
    }

    @Override public boolean contains(Location l, FileObject f) throws IOException {
        return f instanceof Unit || f instanceof Lazy ? l == StandardLocation.SOURCE_PATH : super.contains(l, f);
    }

    /** Annotation processors must never write into the project from the editor. */
    @Override public JavaFileObject getJavaFileForOutput(Location l, String name, JavaFileObject.Kind kind, FileObject sibling) {
        return new SimpleJavaFileObject(URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind) {
            private final ByteArrayOutputStream b = new ByteArrayOutputStream();
            @Override public OutputStream openOutputStream() { return b; }
            @Override public Writer openWriter() { return new OutputStreamWriter(b, StandardCharsets.UTF_8); }
            @Override public CharSequence getCharContent(boolean i) { return b.toString(StandardCharsets.UTF_8); }
        };
    }

    @Override public FileObject getFileForOutput(Location l, String pkg, String rel, FileObject sibling) {
        return getJavaFileForOutput(l, rel, JavaFileObject.Kind.OTHER, sibling);
    }

    @Override public void close() { } // shared between tasks
    @Override public void flush() { }
}
