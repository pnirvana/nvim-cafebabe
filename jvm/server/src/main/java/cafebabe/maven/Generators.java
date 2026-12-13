package cafebabe.maven;

import cafebabe.*;
import cafebabe.Project.Module;

import com.google.gson.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/** Finds out which modules get code from Maven plugins or annotation processors. */
public final class Generators {
    /** Bound to the phases before compiling, but not for writing code; or known without running them. */
    private static final Pattern NOT = Pattern.compile("maven-(enforcer|checkstyle|pmd|toolchains|clean|compiler|surefire|failsafe|jar|war|ear|install|deploy|site|source|javadoc|shade|assembly|release|gpg)-plugin|(build-helper|gmavenplus|jacoco|flatten|git-commit-id|buildnumber|spotless|fmt|formatter|impsort|sortpom|license|animal-sniffer|versions|properties|lombok|spotbugs|sonar|cyclonedx|spring-boot|frontend|docker|jib).*");
    private static final Pattern KNOWN = Pattern.compile("openapi|swagger|avro|proto|grpc|antlr|jooq|jaxb|xjc|jaxws|wsimport|cxf-codegen|wsdl|axis|thrift|jsonschema2pojo|javacc|jflex|modello|sqldelight|apt-maven|graphql|codegen|generator|smithy|raml|xmlbeans|flatbuffers|sbe-|templating|hibernate-tool|plugin-tools|sdo|fmpp");
    private static final Set<String> MAIN = Set.of("generate-sources", "process-sources"), TEST = Set.of("generate-test-sources", "process-test-sources");

    private Generators() { }

    /** The phase that has to run to get all generated sources, or null when no plugin generates any. */
    public static String phase(JsonObject project) {
        String out = null;
        for (JsonObject m : J.objs(project, "modules")) for (JsonObject p : J.objs(m, "plugins")) {
            String name = J.str(p, "artifactId", "");
            for (JsonObject e : J.objs(p, "executions")) {
                String phase = J.str(e, "phase");
                List<String> goals = J.strs(e, "goals");
                if (NOT.matcher(name).matches() && !(name.startsWith("gmavenplus") && goals.contains("execute"))) continue;
                boolean test = phase == null ? goals.stream().anyMatch(g -> g.toLowerCase(Locale.ROOT).contains("test")) : TEST.contains(phase);
                if (phase == null ? !KNOWN.matcher(name).find() : !MAIN.contains(phase) && !test) continue;
                if (test) return "process-test-sources"; // compiles the main code on the way, as Maven does
                out = "process-sources";
            }
        }
        return out;
    }

    /** Puts the folders Maven ended up with into the imported model. */
    public static void merge(JsonObject project, JsonObject roots) {
        for (JsonObject m : J.objs(project, "modules")) for (JsonObject r : J.objs(roots, "modules")) {
            if (!Objects.equals(J.str(m, "pom"), J.str(r, "pom"))) continue;
            JsonArray generated = new JsonArray();
            for (String k : new String[] {"sources", "testSources"}) {
                Set<String> all = new LinkedHashSet<>(J.strs(m, k));
                for (String s : J.strs(r, k)) if (all.add(s) && Files.isDirectory(Path.of(s))) generated.add(s);
                m.add(k, J.arr(all, JsonPrimitive::new));
            }
            for (String k : new String[] {"resources", "testResources"}) if (r.has(k)) m.add(k, r.get(k));
            m.add("generatedRoots", generated);
        }
        project.addProperty("generated", true);
    }

    /** Whether generated folders are gone, e.g. after mvn clean, or were never made. */
    public static boolean missing(JsonObject project) {
        if (phase(project) == null) return false;
        if (!J.bool(project, "generated", false)) return true;
        for (JsonObject m : J.objs(project, "modules")) for (String s : J.strs(m, "generatedRoots")) if (!Files.isDirectory(Path.of(s))) return true;
        return false;
    }

    /** Whether an annotation processor writes code for the module that does not exist yet. */
    public static boolean unprocessed(Module m) {
        if (m.mainRoots.stream().noneMatch(Files::isDirectory) || "none".equals(J.str(m.compiler(), "proc"))) return false;
        if (Files.isDirectory(m.target.resolve("generated-sources/annotations"))) return false;
        List<String> path = J.strs(m.compiler(), "processorPath");
        return path.isEmpty() ? m.main.jars().stream().anyMatch(Generators::processor) : path.stream().anyMatch(p -> processor(Path.of(p)));
    }

    private static boolean processor(Path jar) {
        // These change classes or write no code.
        if (jar.getFileName().toString().matches("(lombok|log4j|spring-boot).*") || !jar.toString().endsWith(".jar")) return false;
        try (ZipFile z = new ZipFile(jar.toFile())) {
            return z.getEntry("META-INF/services/javax.annotation.processing.Processor") != null;
        } catch (IOException e) {
            return false;
        }
    }
}
