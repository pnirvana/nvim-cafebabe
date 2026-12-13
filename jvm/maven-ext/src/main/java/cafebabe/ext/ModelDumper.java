package cafebabe.ext;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.*;
import org.apache.maven.project.*;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.WorkspaceReader;
import org.eclipse.aether.repository.WorkspaceRepository;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;

/**
 * Loaded into the user's own Maven via -Dmaven.ext.class.path. Once Maven has read the reactor, it writes
 * the effective project model (roots, resolved classpaths, compiler/surefire settings) as JSON and exits,
 * so settings.xml, mirrors, profiles and the wrapper are honoured exactly as in a real build.
 */
@Named("cafebabe")
@Singleton
public class ModelDumper extends AbstractMavenLifecycleParticipant {
    @Inject ProjectDependenciesResolver resolver;
    @Inject RepositorySystem repositorySystem;

    @Override
    public void afterProjectsRead(MavenSession session) {
        String out = System.getProperty("cafebabe.out");
        if (out == null) out = session.getUserProperties().getProperty("cafebabe.out");
        if (out == null) return;
        int code = 0;
        try {
            StringBuilder sb = new StringBuilder();
            write(sb, dump(session));
            File tmp = new File(out + ".tmp");
            Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), new File(out).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            t.printStackTrace();
            code = 1;
        }
        System.out.flush();
        Runtime.getRuntime().halt(code);
    }

    /** With -Dcafebabe.roots Maven really runs, and the plugins have added their folders by now; also after failures. */
    @Override
    public void afterSessionEnd(MavenSession session) {
        String out = System.getProperty("cafebabe.roots");
        if (out == null) out = session.getUserProperties().getProperty("cafebabe.roots");
        if (out == null || session.getProjects() == null) return;
        List<Object> modules = new ArrayList<>();
        for (MavenProject p : session.getProjects()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pom", p.getFile().getPath());
            List<Object> main = new ArrayList<>(), test = new ArrayList<>(), res = new ArrayList<>(), tres = new ArrayList<>();
            for (Object s : p.getCompileSourceRoots()) main.add(s.toString());
            for (Object s : p.getTestCompileSourceRoots()) test.add(s.toString());
            for (Resource r : p.getBuild().getResources()) res.add(resource(r));
            for (Resource r : p.getBuild().getTestResources()) tres.add(resource(r));
            m.put("sources", main);
            m.put("testSources", test);
            m.put("resources", res);
            m.put("testResources", tres);
            modules.add(m);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("modules", modules);
        StringBuilder sb = new StringBuilder();
        write(sb, root);
        try {
            Files.write(new File(out).toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            e.printStackTrace();
        }
    }

    private Map<String, Object> dump(MavenSession session) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("javaHome", System.getProperty("java.home"));
        root.put("mavenVersion", session.getSystemProperties().getProperty("maven.version"));
        root.put("localRepository", session.getLocalRepository() == null ? null : session.getLocalRepository().getBasedir());
        Reactor reactor = new Reactor(session.getProjects());
        DefaultRepositorySystemSession repo = new DefaultRepositorySystemSession(session.getRepositorySession());
        repo.setWorkspaceReader(reactor);
        List<Object> modules = new ArrayList<>();
        for (MavenProject p : session.getProjects()) modules.add(module(p, repo, session));
        root.put("modules", modules);
        Set<String> profiles = new TreeSet<>();
        Set<String> active = new TreeSet<>();
        for (MavenProject p : session.getProjects()) {
            for (MavenProject q = p; q != null; q = q.getParent())
                for (Profile pr : q.getOriginalModel().getProfiles()) profiles.add(pr.getId());
            for (Object pr : p.getActiveProfiles()) active.add(((Profile) pr).getId());
        }
        for (Object pr : session.getSettings().getProfiles()) profiles.add(((org.apache.maven.settings.Profile) pr).getId());
        root.put("profiles", new ArrayList<>(profiles));
        root.put("activeProfiles", new ArrayList<>(active));
        return root;
    }

    private Map<String, Object> module(MavenProject p, RepositorySystemSession repo, MavenSession session) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("groupId", p.getGroupId());
        m.put("artifactId", p.getArtifactId());
        m.put("version", p.getVersion());
        m.put("name", p.getName());
        m.put("packaging", p.getPackaging());
        m.put("dir", p.getBasedir().getPath());
        m.put("pom", p.getFile().getPath());
        MavenProject parent = p.getParent();
        m.put("parent", parent == null || parent.getFile() == null ? null : parent.getFile().getPath());
        Build b = p.getBuild();
        m.put("target", b.getDirectory());
        m.put("classes", b.getOutputDirectory());
        m.put("testClasses", b.getTestOutputDirectory());

        Set<String> main = new LinkedHashSet<>(), test = new LinkedHashSet<>();
        for (Object s : p.getCompileSourceRoots()) main.add(s.toString());
        for (Object s : p.getTestCompileSourceRoots()) test.add(s.toString());
        main.add(abs(p, "src/main/groovy"));
        test.add(abs(p, "src/test/groovy"));
        for (Plugin pl : p.getBuildPlugins()) {
            if (pl.getArtifactId().equals("build-helper-maven-plugin")) {
                for (PluginExecution e : pl.getExecutions()) {
                    for (String s : strings(dom(e.getConfiguration()), "sources")) {
                        if (e.getGoals().contains("add-source")) main.add(abs(p, s));
                        if (e.getGoals().contains("add-test-source")) test.add(abs(p, s));
                    }
                }
            } else if (pl.getArtifactId().equals("gmavenplus-plugin")) {
                List<Xpp3Dom> doms = new ArrayList<>();
                doms.add(dom(pl.getConfiguration()));
                for (PluginExecution e : pl.getExecutions()) doms.add(dom(e.getConfiguration()));
                for (Xpp3Dom d : doms) {
                    fileSets(p, d, "sources", main);
                    fileSets(p, d, "testSources", test);
                }
            }
        }
        m.put("sources", new ArrayList<>(main));
        m.put("testSources", new ArrayList<>(test));
        List<Object> res = new ArrayList<>(), tres = new ArrayList<>();
        for (Resource r : b.getResources()) res.add(resource(r));
        for (Resource r : b.getTestResources()) tres.add(resource(r));
        m.put("resources", res);
        m.put("testResources", tres);

        Plugin cp = p.getPlugin("org.apache.maven.plugins:maven-compiler-plugin");
        Map<String, Object> compiler = new LinkedHashMap<>();
        compiler.put("release", setting(p, cp, "release", "maven.compiler.release"));
        compiler.put("source", setting(p, cp, "source", "maven.compiler.source"));
        compiler.put("target", setting(p, cp, "target", "maven.compiler.target"));
        compiler.put("parameters", setting(p, cp, "parameters", "maven.compiler.parameters"));
        compiler.put("proc", setting(p, cp, "proc", "maven.compiler.proc"));
        compiler.put("enablePreview", setting(p, cp, "enablePreview", "maven.compiler.enablePreview"));
        Xpp3Dom cd = cp == null ? null : dom(cp.getConfiguration());
        List<String> args = new ArrayList<>(strings(cd, "compilerArgs"));
        String one = text(cd, "compilerArgument");
        if (one != null) args.add(one);
        compiler.put("args", args);
        compiler.put("processorPath", processorPath(p, cd, repo));
        m.put("compiler", compiler);
        Map<String, Object> props = new LinkedHashMap<>();
        for (String k : p.getProperties().stringPropertyNames()) props.put(k, p.getProperties().getProperty(k));
        m.put("properties", props);

        Plugin sf = p.getPlugin("org.apache.maven.plugins:maven-surefire-plugin");
        Xpp3Dom sd = sf == null ? null : dom(sf.getConfiguration());
        Map<String, Object> surefire = new LinkedHashMap<>();
        String argLine = text(sd, "argLine");
        surefire.put("argLine", argLine == null ? p.getProperties().getProperty("argLine") : argLine);
        Map<String, Object> sys = new LinkedHashMap<>(map(sd, "systemProperties"));
        sys.putAll(map(sd, "systemPropertyVariables"));
        surefire.put("systemProperties", sys);
        surefire.put("environment", map(sd, "environmentVariables"));
        surefire.put("workingDirectory", text(sd, "workingDirectory"));
        surefire.put("includes", strings(sd, "includes"));
        surefire.put("excludes", strings(sd, "excludes"));
        m.put("surefire", surefire);

        List<Object> plugins = new ArrayList<>();
        for (Plugin pl : p.getBuildPlugins()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("groupId", pl.getGroupId());
            o.put("artifactId", pl.getArtifactId());
            o.put("version", pl.getVersion());
            List<Object> ex = new ArrayList<>();
            for (PluginExecution e : pl.getExecutions()) {
                Map<String, Object> eo = new LinkedHashMap<>();
                eo.put("id", e.getId());
                eo.put("phase", e.getPhase());
                eo.put("goals", new ArrayList<Object>(e.getGoals()));
                ex.add(eo);
            }
            o.put("executions", ex);
            plugins.add(o);
        }
        m.put("plugins", plugins);

        DependencyResolutionResult result;
        List<Object> problems = new ArrayList<>();
        try {
            result = resolver.resolve(new DefaultDependencyResolutionRequest(p, repo));
        } catch (DependencyResolutionException e) {
            result = e.getResult();
            problems.add(String.valueOf(e.getMessage()));
        }
        List<Object> deps = new ArrayList<>();
        if (result != null) {
            for (org.eclipse.aether.graph.Dependency d : result.getResolvedDependencies()) {
                Map<String, Object> o = artifact(d.getArtifact());
                o.put("scope", d.getScope());
                o.put("file", d.getArtifact().getFile() == null ? null : d.getArtifact().getFile().getPath());
                o.put("reactor", session.getProjects().stream().anyMatch(q -> same(q, d.getArtifact())));
                deps.add(o);
            }
            DependencyNode graph = completeGraph(p, repo);
            if (graph == null) graph = result.getDependencyGraph();
            if (graph != null) m.put("tree", tree(graph, 0));
        }
        m.put("dependencies", deps);
        m.put("problems", problems);
        return m;
    }

    /** The graph with every place an artifact is asked for; the resolved one names each artifact only once. */
    private DependencyNode completeGraph(MavenProject p, RepositorySystemSession repo) {
        try {
            DefaultRepositorySystemSession verbose = new DefaultRepositorySystemSession(repo);
            verbose.setConfigProperty("aether.conflictResolver.verbose", "true");
            DefaultDependencyResolutionRequest rq = new DefaultDependencyResolutionRequest(p, verbose);
            rq.setResolutionFilter((n, parents) -> false); // the files are resolved already
            return resolver.resolve(rq).getDependencyGraph();
        } catch (DependencyResolutionException e) {
            return null;
        }
    }

    /** Places that lost against another one carry that one's version as "omitted" and have no children. */
    private List<Object> tree(DependencyNode n, int depth) {
        List<Object> out = new ArrayList<>();
        if (depth > 12) return out;
        for (DependencyNode c : n.getChildren()) {
            if (c.getArtifact() == null) continue;
            Map<String, Object> o = artifact(c.getArtifact());
            o.put("scope", c.getDependency() == null ? null : c.getDependency().getScope());
            Object winner = c.getData().get("conflict.winner");
            if (winner instanceof DependencyNode && ((DependencyNode) winner).getArtifact() != null) o.put("omitted", ((DependencyNode) winner).getArtifact().getVersion());
            List<Object> kids = tree(c, depth + 1);
            if (!kids.isEmpty()) o.put("children", kids);
            out.add(o);
        }
        return out;
    }

    private List<Object> processorPath(MavenProject p, Xpp3Dom cd, RepositorySystemSession repo) {
        List<Object> out = new ArrayList<>();
        if (cd == null || cd.getChild("annotationProcessorPaths") == null) return out;
        for (Xpp3Dom d : cd.getChild("annotationProcessorPaths").getChildren()) {
            String g = text(d, "groupId"), a = text(d, "artifactId"), v = text(d, "version"), c = text(d, "classifier");
            if (v == null && p.getDependencyManagement() != null)
                for (Dependency dm : p.getDependencyManagement().getDependencies())
                    if (dm.getGroupId().equals(g) && dm.getArtifactId().equals(a)) v = dm.getVersion();
            if (g == null || a == null || v == null) continue;
            try {
                CollectRequest cr = new CollectRequest();
                cr.setRoot(new org.eclipse.aether.graph.Dependency(new DefaultArtifact(g, a, c == null ? "" : c, "jar", v), "runtime"));
                cr.setRepositories(p.getRemoteProjectRepositories());
                for (ArtifactResult r : repositorySystem.resolveDependencies(repo, new DependencyRequest(cr, null)).getArtifactResults())
                    if (r.getArtifact() != null && r.getArtifact().getFile() != null) out.add(r.getArtifact().getFile().getPath());
            } catch (Exception e) {
                System.err.println("cafebabe: cannot resolve processor " + g + ":" + a + ":" + v + ": " + e.getMessage());
            }
        }
        return out;
    }

    private static Map<String, Object> artifact(Artifact a) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("groupId", a.getGroupId());
        o.put("artifactId", a.getArtifactId());
        o.put("version", a.getVersion());
        if (!a.getClassifier().isEmpty()) o.put("classifier", a.getClassifier());
        if (!"jar".equals(a.getExtension())) o.put("type", a.getExtension());
        return o;
    }

    private static Map<String, Object> resource(Resource r) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("dir", r.getDirectory());
        o.put("targetPath", r.getTargetPath());
        o.put("filtering", r.isFiltering());
        o.put("includes", new ArrayList<Object>(r.getIncludes()));
        o.put("excludes", new ArrayList<Object>(r.getExcludes()));
        return o;
    }

    private static boolean same(MavenProject q, Artifact a) {
        return q.getGroupId().equals(a.getGroupId()) && q.getArtifactId().equals(a.getArtifactId())
                && q.getVersion().equals(a.getBaseVersion());
    }

    private static String abs(MavenProject p, String s) {
        File f = new File(s);
        return f.isAbsolute() ? f.getPath() : new File(p.getBasedir(), s).getPath();
    }

    private static void fileSets(MavenProject p, Xpp3Dom d, String name, Set<String> into) {
        if (d == null || d.getChild(name) == null) return;
        for (Xpp3Dom fs : d.getChild(name).getChildren()) {
            String dir = text(fs, "directory");
            if (dir != null) into.add(abs(p, dir));
        }
    }

    private static String setting(MavenProject p, Plugin pl, String name, String prop) {
        String v = pl == null ? null : text(dom(pl.getConfiguration()), name);
        if (v == null && pl != null)
            for (PluginExecution e : pl.getExecutions())
                if (v == null && e.getId().startsWith("default-")) v = text(dom(e.getConfiguration()), name);
        return v != null ? v : p.getProperties().getProperty(prop);
    }

    private static Xpp3Dom dom(Object o) { return o instanceof Xpp3Dom ? (Xpp3Dom) o : null; }

    private static String text(Xpp3Dom d, String name) {
        Xpp3Dom c = d == null ? null : d.getChild(name);
        return c == null || c.getValue() == null || c.getValue().trim().isEmpty() ? null : c.getValue().trim();
    }

    private static List<String> strings(Xpp3Dom d, String name) {
        List<String> out = new ArrayList<>();
        Xpp3Dom c = d == null ? null : d.getChild(name);
        if (c != null) for (Xpp3Dom k : c.getChildren()) if (k.getValue() != null) out.add(k.getValue().trim());
        return out;
    }

    private static Map<String, String> map(Xpp3Dom d, String name) {
        Map<String, String> out = new LinkedHashMap<>();
        Xpp3Dom c = d == null ? null : d.getChild(name);
        if (c != null) for (Xpp3Dom k : c.getChildren()) out.put(k.getName(), k.getValue() == null ? "" : k.getValue());
        return out;
    }

    /** Resolves reactor modules to their output directories whether or not they have been built. */
    private static class Reactor implements WorkspaceReader {
        final WorkspaceRepository repository = new WorkspaceRepository("cafebabe");
        final List<MavenProject> projects;

        Reactor(List<MavenProject> projects) { this.projects = projects; }

        public WorkspaceRepository getRepository() { return repository; }

        public File findArtifact(Artifact a) {
            for (MavenProject q : projects) {
                if (!same(q, a)) continue;
                if ("pom".equals(a.getExtension())) return q.getFile();
                boolean tests = "tests".equals(a.getClassifier()) || "test-jar".equals(a.getExtension());
                return new File(tests ? q.getBuild().getTestOutputDirectory() : q.getBuild().getOutputDirectory());
            }
            return null;
        }

        public List<String> findVersions(Artifact a) {
            List<String> out = new ArrayList<>();
            for (MavenProject q : projects)
                if (q.getGroupId().equals(a.getGroupId()) && q.getArtifactId().equals(a.getArtifactId())) out.add(q.getVersion());
            return out;
        }
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder sb, Object o) {
        if (o == null || o instanceof Boolean) sb.append(o);
        else if (o instanceof Map) {
            sb.append('{');
            String sep = "";
            for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
                sb.append(sep);
                write(sb, e.getKey());
                sb.append(':');
                write(sb, e.getValue());
                sep = ",";
            }
            sb.append('}');
        } else if (o instanceof Collection) {
            sb.append('[');
            String sep = "";
            for (Object x : (Collection<Object>) o) {
                sb.append(sep);
                write(sb, x);
                sep = ",";
            }
            sb.append(']');
        } else {
            sb.append('"');
            for (char c : o.toString().toCharArray()) {
                if (c == '"' || c == '\\') sb.append('\\').append(c);
                else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                else sb.append(c);
            }
            sb.append('"');
        }
    }
}
