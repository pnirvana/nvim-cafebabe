package cafebabe.spring;

import cafebabe.*;

import groovyjarjarasm.asm.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.*;

/** Beans that configuration classes in Spring jars can define. Whether their conditions hold is not evaluated. */
public final class Libraries {
    /** Binary names; params are the erased parameter types of the method. */
    public record LibraryBean(String name, String type, String owner, String method, List<String> params) {
        Sym sym() { return Sym.method(owner, method, params); }
    }
    public record Index(List<LibraryBean> beans, Set<String> names) { }

    private static final Map<Path, List<LibraryBean>> JARS = new ConcurrentHashMap<>();

    static List<LibraryBean> jar(Path jar) {
        return JARS.computeIfAbsent(jar, j -> {
            List<LibraryBean> out = new ArrayList<>();
            if (!Files.isRegularFile(j) || !j.toString().endsWith(".jar")) return out;
            try (ZipFile z = new ZipFile(j.toFile())) {
                boolean boot = z.getEntry("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports") != null || z.getEntry("META-INF/spring.factories") != null;
                if (!boot && !j.getFileName().toString().contains("spring")) return out;
                for (var e = z.entries(); e.hasMoreElements(); ) {
                    ZipEntry x = e.nextElement();
                    if (x.getName().startsWith("META-INF/") || !x.getName().matches(".*(Config|Configuration|AutoConfiguration|Registrar|Configurations)(\\$\\w+)*\\.class")) continue;
                    read(z.getInputStream(x).readAllBytes(), out);
                }
            } catch (IOException | RuntimeException e) {
                Log.info("no beans from " + j + ": " + e);
            }
            return out;
        });
    }

    private static void read(byte[] b, List<LibraryBean> out) {
        new ClassReader(b).accept(new ClassVisitor(Opcodes.ASM9) {
            String owner;
            @Override public void visit(int v, int a, String n, String s, String sup, String[] i) { owner = n.replace('/', '.'); }
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] x) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public AnnotationVisitor visitAnnotation(String desc, boolean vis) {
                        if (!desc.equals("Lorg/springframework/context/annotation/Bean;")) return null;
                        List<String> ps = new ArrayList<>(), names = new ArrayList<>();
                        for (Type t : Type.getArgumentTypes(d)) ps.add(binary(t));
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override public AnnotationVisitor visitArray(String k) { return new AnnotationVisitor(Opcodes.ASM9) { @Override public void visit(String q, Object o) { if (o instanceof String y) names.add(y); } }; }
                            @Override public void visitEnd() { for (String y : names.isEmpty() ? List.of(n) : names) out.add(new LibraryBean(y, binary(Type.getReturnType(d)), owner, n, ps)); }
                        };
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    private static String binary(Type t) { return t.getSort() == Type.ARRAY ? binary(t.getElementType()) + "[]".repeat(t.getDimensions()) : t.getClassName(); }

    static Index index(Collection<Path> jars) {
        List<LibraryBean> all = jars.parallelStream().flatMap(j -> jar(j).stream()).toList();
        Set<String> n = new HashSet<>();
        for (LibraryBean b : all) n.add(b.name);
        return new Index(all, n);
    }
}
