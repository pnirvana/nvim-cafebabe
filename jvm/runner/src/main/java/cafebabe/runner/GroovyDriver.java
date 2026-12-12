package cafebabe.runner;

import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

import groovy.lang.GroovyClassLoader;
import org.codehaus.groovy.control.*;
import org.codehaus.groovy.control.messages.*;
import org.codehaus.groovy.syntax.SyntaxException;
import org.codehaus.groovy.tools.javac.*;

/** Loaded in a class loader containing the project's Groovy; joint-compiles Groovy and Java. */
public final class GroovyDriver {
    public static boolean compile(List<String> java, List<String> groovy, List<String> cp, String dest, String target,
                                  List<String> groovyOpts, Consumer<Object[]> sink, BiPredicate<List<String>, List<String>> javac) throws Exception {
        CompilerConfiguration config = new CompilerConfiguration();
        config.setTargetDirectory(new File(dest));
        config.setSourceEncoding("UTF-8");
        config.setClasspathList(cp);
        if (groovyOpts.contains("parameters")) config.setParameters(true);
        if (target != null) {
            String t = target.equals("8") ? "1.8" : target;
            // Newer targets than this Groovy knows are silently capped to its own maximum.
            if (Arrays.asList(CompilerConfiguration.ALLOWED_JDKS).contains(t)) config.setTargetBytecode(t);
        }
        Path stubs = Files.createTempDirectory("cafebabe-stubs");
        GroovyClassLoader loader = new GroovyClassLoader(GroovyDriver.class.getClassLoader(), config);
        GroovyClassLoader transforms = new GroovyClassLoader(GroovyDriver.class.getClassLoader(), config);
        CompilationUnit unit;
        boolean[] javaOk = {true};
        try {
            if (java.isEmpty()) {
                unit = new CompilationUnit(config, null, loader, transforms);
            } else {
                Map<String, Object> joint = new HashMap<>();
                joint.put("stubDir", stubs.toFile());
                joint.put("keepStubs", true);
                config.setJointCompilationOptions(joint);
                JavaAwareCompilationUnit ju = new JavaAwareCompilationUnit(config, loader, transforms);
                ju.setCompilerFactory(new JavaCompilerFactory() {
                    public JavaCompiler createCompiler(CompilerConfiguration c) {
                        return new JavaCompiler() {
                            public void compile(List<String> files, CompilationUnit cu) {
                                List<String> real = new ArrayList<>();
                                for (String f : files) if (!f.startsWith(stubs.toString())) real.add(f);
                                javaOk[0] = javac.test(real, Collections.singletonList(stubs.toString()));
                            }
                        };
                    }
                });
                // Only addSources() sorts Java files out of the Groovy ones.
                ju.addSources(java.toArray(new String[0]));
                unit = ju;
            }
            for (String f : groovy) unit.addSource(new File(f));
            unit.compile();
            return javaOk[0];
        } catch (MultipleCompilationErrorsException e) {
            for (Object m : e.getErrorCollector().getErrors()) message((Message) m, sink);
            return false;
        } finally {
            loader.close();
            transforms.close();
            delete(stubs.toFile());
        }
    }

    private static void message(Message m, Consumer<Object[]> sink) {
        if (m instanceof SyntaxErrorMessage) {
            SyntaxException x = ((SyntaxErrorMessage) m).getCause();
            String msg = x.getOriginalMessage();
            sink.accept(new Object[] {"error", x.getSourceLocator(), x.getStartLine(), x.getStartColumn(), x.getEndLine(), x.getEndColumn(), msg});
        } else if (m instanceof ExceptionMessage) {
            Throwable t = ((ExceptionMessage) m).getCause();
            t.printStackTrace();
            sink.accept(new Object[] {"error", null, 0, 0, 0, 0, t.toString()});
        } else if (m instanceof SimpleMessage) {
            sink.accept(new Object[] {"error", null, 0, 0, 0, 0, ((SimpleMessage) m).getMessage()});
        }
    }

    private static void delete(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) delete(k);
        f.delete();
    }
}
