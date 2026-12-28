import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.ModuleElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/** Finds the code of a library or of the JDK that a name leads to. */
final class Sources {
    private static final String JDK = "jdk";
    private static final String DECOMPILER = "https://repo.maven.apache.org/maven2/org/vineflower/vineflower/1.12.0/vineflower-1.12.0.jar";
    private static final String DECOMPILER_SUM = "1dfcfe974395734fa467ce620661c7623d05ba83670de0529b1fbd63ff548b9d";
    /** Works with Java 17 to 25, and also in place of the older versions that projects have. */
    private static final String LOMBOK_VERSION = "1.18.46";
    private static final String LOMBOK = "https://repo.maven.apache.org/maven2/org/projectlombok/lombok/" + LOMBOK_VERSION + "/lombok-" + LOMBOK_VERSION + ".jar";
    private static final String LOMBOK_SUM = "01f7b1a015e33e2b62d5f5f37053306357ab1415fd181fcba7794f5d198c1126";
    /** The app stops everything after 2 minutes. */
    private static final int PATIENCE = 90;
    /** How long checks do not go online again after that failed, in minutes: they come with each save. */
    private static final int PAUSE = 10;

    private final Project project;
    private final Settings settings;
    /** Why the libraries are not known, if so. */
    private String failure;
    /** What Maven is asked for: "test" is all, and "compile" what code has that is not for tests. */
    private String scope = "test";
    private boolean online = true;

    Sources(Project project, Settings settings) {
        this.project = project;
        this.settings = settings;
    }

    /** Where a name leads: a class by its file, and maybe something in it. */
    private record Target(String module, String outer, List<String> nested, Element member) {}

    /** The code that a name is in. `container` is a .jar, "jdk", or null for a file of the project. */
    private record Origin(Project.Module module, String container, String outer, String text, URI file) {}

    void answer(String question) throws IOException, InterruptedException {
        Map<String, Object> asked = Json.readObject(question);
        String name = (String) asked.get("name");
        int line = ((Number) asked.get("line")).intValue();
        String qualifier = (String) asked.get("qualifier");
        Origin origin = originOf(asked);

        Target target = null;
        String container = null;
        // Maven is only asked when what is known already does not lead anywhere.
        for (boolean ask : isFresh(origin.module) ? new boolean[] {false} : new boolean[] {false, true}) {
            List<String> libraries = libraries(origin.module, ask);
            target = find(origin, libraries, name, line, qualifier);
            if (target == null) continue;
            String file = target.outer.replace('.', '/') + ".java";
            for (Path sources : project.sources(true)) if (Files.exists(sources.resolve(file))) return;
            // A class that is imported has a name also when nobody knows where it is.
            container = target.module.isEmpty() ? jarWith(target.outer, libraries) : JDK;
            if (container != null) break;
        }
        if (container == null) {
            if (failure != null) throw new Problem("The libraries of this project could not be read. " + failure);
            return;
        }
        String text = textOf(container, target.outer, origin.module);
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("module", origin.module == null ? null : origin.module.folder);
        key.put("container", container);
        key.put("type", target.outer);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("title", (container.equals(JDK) ? target.module : Path.of(container).getFileName()) + "/" + target.outer.replace('.', '/') + ".java");
        answer.put("key", Json.write(key));
        answer.put("line", lineOf(text, target));
        answer.put("text", text);
        System.out.println(Json.write(answer));
    }

    private Origin originOf(Map<String, Object> asked) throws IOException, InterruptedException {
        if (asked.get("key") instanceof String key) {
            Map<String, Object> place = Json.readObject(key);
            Project.Module module = place.get("module") == null ? null : project.named((String) place.get("module"));
            String container = (String) place.get("container");
            String outer = (String) place.get("type");
            // It comes back from a window that may show what others wrote.
            if (!container.equals(JDK) && !libraries(module, false).contains(container)) throw new Problem("This library is not used any more.");
            return new Origin(module, container, outer, textOf(container, outer, module), URI.create("string:///" + outer.replace('.', '/') + ".java"));
        }
        Path file = project.top.resolve((String) asked.get("path")).normalize();
        String text = asked.get("text") instanceof String shown ? shown : Syntax.read(file);
        return new Origin(project.of(file), null, null, text, file.toUri());
    }

    // ---------- what the name means ----------

    private Target find(Origin origin, List<String> libraries, String name, int line, String qualifier) throws IOException {
        List<String> options = new ArrayList<>(List.of("-proc:none", "-implicit:none", "-Xmaxerrs", "1"));
        options.addAll(List.of("-classpath", String.join(File.pathSeparator, libraries)));
        String sources = String.join(File.pathSeparator, project.sources(true).stream().map(Path::toString).toList());
        if (!sources.isEmpty()) options.addAll(List.of("-sourcepath", sources));
        Path patch = null;
        JavaFileObject unit = Syntax.inMemory(origin.file, origin.text);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            if (JDK.equals(origin.container)) {
                // A class of java.base cannot be in another module, so it takes the place of the one there.
                patch = Files.createTempDirectory("aio-java");
                Path file = patch.resolve(origin.outer.replace('.', '/') + ".java");
                Files.createDirectories(file.getParent());
                Files.writeString(file, origin.text);
                String module = moduleOf(origin.outer);
                options.add("--patch-module");
                options.add(module + "=" + patch);
                unit = files.getJavaFileObjects(file).iterator().next();
            }
            var task = (JavacTask) compiler.getTask(null, files, problem -> {}, options, null, List.of(unit));
            CompilationUnitTree tree = task.parse().iterator().next();
            try {
                task.analyze();
            } catch (RuntimeException | Error tooBroken) {
                // What was understood before that can be enough.
            }
            Element element = elementAt(tree, Trees.instance(task), name, line, qualifier);
            return element == null ? null : targetOf(element, task);
        } finally {
            if (patch != null) delete(patch);
        }
    }

    private static String moduleOf(String type) {
        String entry = type.replace('.', '/') + ".class";
        try {
            Class<?> found = Class.forName(type, false, ClassLoader.getPlatformClassLoader());
            return found.getModule().getName();
        } catch (ClassNotFoundException | LinkageError none) {
            for (var module : ModuleLayer.boot().modules()) {
                try (InputStream in = module.getResourceAsStream(entry)) {
                    if (in != null) return module.getName();
                } catch (IOException unreadable) {
                    // Another one may have it.
                }
            }
            return "java.base";
        }
    }

    private static Element elementAt(CompilationUnitTree unit, Trees trees, String name, int line, String qualifier) {
        List<Element> found = new ArrayList<>();
        var positions = trees.getSourcePositions();
        var lines = unit.getLineMap();
        new TreePathScanner<Void, Void>() {
            /** `end` is where the name ends; `before` is what is in front of the dot. */
            private void look(Tree tree, CharSequence own, long start, Tree before) {
                if (!own.toString().equals(name) || start < 0 || lines.getLineNumber(start) != line) return;
                Element element = trees.getElement(getCurrentPath());
                if (element == null || element.asType().getKind() == TypeKind.ERROR) return;
                // The one that was clicked goes first, when the line has the name more than once.
                boolean isSame = before == null ? qualifier == null : qualifier != null && before.toString().replaceAll("\\(.*\\)$", "").endsWith(qualifier);
                found.add(isSame ? 0 : found.size(), element);
            }

            @Override
            public Void visitIdentifier(IdentifierTree tree, Void nothing) {
                look(tree, tree.getName(), positions.getStartPosition(unit, tree), null);
                return super.visitIdentifier(tree, nothing);
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree tree, Void nothing) {
                look(tree, tree.getIdentifier(), positions.getEndPosition(unit, tree) - tree.getIdentifier().length(), tree.getExpression());
                return super.visitMemberSelect(tree, nothing);
            }

            @Override
            public Void visitMemberReference(MemberReferenceTree tree, Void nothing) {
                look(tree, tree.getName(), positions.getEndPosition(unit, tree) - tree.getName().length(), tree.getQualifierExpression());
                return super.visitMemberReference(tree, nothing);
            }
        }.scan(new TreePath(unit), null);
        return found.isEmpty() ? null : found.get(0);
    }

    /** Null for what is only in the file itself, such as a variable. */
    private static Target targetOf(Element element, JavacTask task) {
        Element member = null;
        Element type = element;
        if (!(element instanceof TypeElement)) {
            if (element.getKind() == ElementKind.LOCAL_VARIABLE || element.getKind() == ElementKind.PARAMETER || element.getKind() == ElementKind.TYPE_PARAMETER) return null;
            member = element;
            type = element.getEnclosingElement();
        }
        if (!(type instanceof TypeElement)) return null;
        List<String> nested = new ArrayList<>();
        while (type.getEnclosingElement() instanceof TypeElement outer) {
            nested.add(0, type.getSimpleName().toString());
            type = outer;
        }
        ModuleElement module = task.getElements().getModuleOf(type);
        String name = module == null || module.isUnnamed() ? "" : module.getQualifiedName().toString();
        return new Target(name, ((TypeElement) type).getQualifiedName().toString(), nested, member);
    }

    // ---------- where it is written ----------

    private static int lineOf(String text, Target target) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int[] best = {1, -1};
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            var task = (JavacTask) compiler.getTask(null, files, problem -> {}, List.of("-proc:none"), null, List.of(Syntax.inMemory(URI.create("string:///A.java"), text)));
            CompilationUnitTree unit = task.parse().iterator().next();
            var positions = Trees.instance(task).getSourcePositions();
            List<String> path = new ArrayList<>(List.of(target.outer.substring(target.outer.lastIndexOf('.') + 1)));
            path.addAll(target.nested);
            new TreeScanner<Void, List<String>>() {
                private void offer(Tree tree, CharSequence name, int score) {
                    if (score <= best[1]) return;
                    // Not the comment or the annotations before it, but the line with the name.
                    int start = (int) positions.getStartPosition(unit, tree);
                    if (tree instanceof MethodTree method) start = (int) Math.max(start, positions.getEndPosition(unit, method.getModifiers()));
                    if (tree instanceof ClassTree type) start = (int) Math.max(start, positions.getEndPosition(unit, type.getModifiers()));
                    if (tree instanceof VariableTree variable) start = (int) Math.max(start, positions.getEndPosition(unit, variable.getModifiers()));
                    var word = java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(name.toString()) + "\\b").matcher(text);
                    if (word.find(Math.max(0, start))) start = word.start();
                    best[0] = (int) unit.getLineMap().getLineNumber(Math.max(0, start));
                    best[1] = score;
                }

                @Override
                public Void visitClass(ClassTree tree, List<String> outer) {
                    List<String> here = new ArrayList<>(outer);
                    here.add(tree.getSimpleName().toString());
                    if (here.equals(path)) {
                        offer(tree, tree.getSimpleName(), 0);
                        if (target.member != null) for (Tree item : tree.getMembers()) member(item, tree);
                    }
                    return super.visitClass(tree, here);
                }

                private void member(Tree item, ClassTree owner) {
                    String wanted = target.member.getSimpleName().toString();
                    if (item instanceof VariableTree field && field.getName().contentEquals(wanted)) offer(item, wanted, 1);
                    if (!(item instanceof MethodTree method) || !method.getName().contentEquals(wanted)) return;
                    if (!(target.member instanceof ExecutableElement element)) return;
                    var given = method.getParameters();
                    var parameters = element.getParameters();
                    int score = 1;
                    if (given.size() == parameters.size()) {
                        score += 100;
                        for (int index = 0; index < given.size(); index++) {
                            if (simple(given.get(index).getType().toString()).equals(simple(parameters.get(index).asType().toString()))) score++;
                        }
                    }
                    offer(item, wanted.equals("<init>") ? owner.getSimpleName() : wanted, score);
                }
            }.scan(unit, List.of());
        } catch (IOException closing) {
            // The line is known all the same.
        }
        return best[0];
    }

    /** `List` for `java.util.List<? super T>`, and `T[]` for `T...`. */
    private static String simple(String type) {
        String text = type.replaceAll("@\\S+\\s+", "");
        while (text.contains("<")) {
            String next = text.replaceAll("<[^<>]*>", "");
            if (next.equals(text)) break;
            text = next;
        }
        return text.replace("...", "[]").replaceAll("[\\w$]+\\.", "").trim();
    }

    private String textOf(String container, String outer, Project.Module module) throws IOException, InterruptedException {
        String entry = outer.replace('.', '/') + ".java";
        if (container.equals(JDK)) {
            List<Jdk> jdks = new ArrayList<>();
            Jdk chosen = Jdk.choose(settings.get("jdk"), module == null ? 0 : module.java());
            if (chosen != null) jdks.add(chosen);
            // One that the project does not know yet can still be read.
            Jdk.all().stream().sorted(Jdk.OLDEST_FIRST.reversed()).forEach(jdks::add);
            for (Jdk jdk : jdks) {
                for (String place : List.of("lib/src.zip", "src.zip")) {
                    String text = inZip(jdk.file(place), moduleOf(outer) + "/" + entry, entry);
                    if (text != null) return text;
                }
            }
            throw new Problem("None of the JDKs on this Mac has the code of " + outer + ".");
        }
        String text = inZip(new File(container.replaceFirst("\\.jar$", "-sources.jar")), entry);
        return text != null ? text : decompile(container, outer);
    }

    private static String inZip(File file, String... entries) throws IOException {
        if (!file.isFile()) return null;
        try (ZipFile zip = new ZipFile(file)) {
            for (String name : entries) {
                ZipEntry entry = zip.getEntry(name);
                if (entry == null) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
                }
            }
        }
        return null;
    }

    private static String jarWith(String outer, List<String> libraries) throws IOException {
        String entry = outer.replace('.', '/') + ".class";
        for (String library : libraries) {
            if (!library.endsWith(".jar") || !new File(library).isFile()) continue;
            try (ZipFile zip = new ZipFile(library)) {
                if (zip.getEntry(entry) != null) return library;
            }
        }
        return null;
    }

    private String decompile(String jar, String outer) throws IOException, InterruptedException {
        Path kept = settings.data.resolve("sources").resolve(Settings.hash(jar + new File(jar).lastModified() + outer) + ".java");
        if (Files.exists(kept)) return Files.readString(kept);
        Path work = Files.createTempDirectory("aio-java");
        try {
            Path in = Files.createDirectories(work.resolve("in"));
            Path out = Files.createDirectories(work.resolve("out"));
            String prefix = outer.replace('.', '/');
            try (ZipFile zip = new ZipFile(jar)) {
                for (ZipEntry entry : (Iterable<ZipEntry>) () -> zip.stream().map(ZipEntry.class::cast).iterator()) {
                    if (!entry.getName().equals(prefix + ".class") && !(entry.getName().startsWith(prefix + "$") && entry.getName().endsWith(".class"))) continue;
                    try (InputStream bytes = zip.getInputStream(entry)) {
                        Files.copy(bytes, in.resolve(entry.getName().substring(entry.getName().lastIndexOf('/') + 1)));
                    }
                }
            }
            Process process = new ProcessBuilder(System.getenv("AIO_HOME") + "/bin/java", "-jar", download(DECOMPILER, DECOMPILER_SUM, "Vineflower, which is needed to show a library without its code,").toString(), "--log-level=error", in.toString(), out.toString())
                .redirectErrorStream(true).redirectOutput(work.resolve("log").toFile()).start();
            if (!process.waitFor(PATIENCE, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new Problem(outer + " took too long to decompile.");
            }
            try (Stream<Path> files = Files.walk(out)) {
                Path made = files.filter(path -> path.toString().endsWith(".java")).findFirst().orElseThrow(() -> new Problem(outer + " could not be decompiled."));
                String text = "// Decompiled from " + Path.of(jar).getFileName() + ", which comes without its code. Names and lines can differ.\n" + Files.readString(made);
                Files.createDirectories(kept.getParent());
                Files.writeString(kept, text);
                return text;
            }
        } finally {
            delete(work);
        }
    }

    /** The Lombok to check with: the one of the project only when that is newer, or when there is no connection. */
    String lombokFor(String own) throws IOException, InterruptedException {
        String version = Path.of(own).getFileName().toString().replaceAll("^lombok-|\\.jar$", "");
        if (Jdk.compare(version, LOMBOK_VERSION) >= 0) return own;
        try {
            return download(LOMBOK, LOMBOK_SUM, "Lombok").toString();
        } catch (Problem offline) {
            return own;
        }
    }

    /** A tool of this plugin, downloaded the first time. Only the file that was looked at when this was written is taken. */
    private Path download(String address, String wanted, String name) throws IOException, InterruptedException {
        Path file = settings.data.resolve(address.substring(address.lastIndexOf('/') + 1));
        if (Files.exists(file)) return file;
        HttpRequest request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(60)).build();
        HttpResponse<byte[]> response;
        try {
            response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build().send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException offline) {
            throw new Problem(name + " could not be downloaded.");
        }
        String sum;
        try {
            sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(response.body()));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        if (!sum.equals(wanted)) throw new Problem(name + " was damaged when it was downloaded: its checksum is wrong.");
        Path next = Files.createTempFile(settings.data, "download", null);
        Files.write(next, response.body());
        return Files.move(next, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    // ---------- the libraries of a module ----------

    private Path listOf(Project.Module module) throws IOException {
        return settings.folder("classpath").resolve(Settings.hash(module.folder) + (scope.equals("test") ? ".all" : ".compile"));
    }

    /** Changes whenever a pom.xml does, or what was chosen for Maven. */
    private String sum() throws IOException {
        StringBuilder all = new StringBuilder(Launch.chosen(project, "profiles"));
        for (Project.Module module : project.modules) all.append(Files.readString(module.path.resolve("pom.xml"), StandardCharsets.ISO_8859_1));
        return Settings.hash(all.toString());
    }

    private boolean isFresh(Project.Module module) throws IOException {
        if (module == null) return true;
        List<String> known = Files.exists(listOf(module)) ? Files.readAllLines(listOf(module)) : List.of();
        if (known.isEmpty() || !known.get(0).equals(sum())) return false;
        // They can be deleted from ~/.m2.
        return known.size() < 2 || Stream.of(known.get(1).split(File.pathSeparator)).allMatch(path -> !path.endsWith(".jar") || Files.exists(Path.of(path)));
    }

    /** All that the code of a module can use. Maven is only asked, and downloads, when something is not known. */
    List<String> librariesOf(Project.Module module, boolean tests) throws IOException, InterruptedException {
        scope = tests ? "test" : "compile";
        Path failed = settings.folder("classpath").resolve(listOf(module).getFileName() + ".failed");
        String before = "";
        if (Files.exists(failed) && Files.getLastModifiedTime(failed).toInstant().isAfter(Instant.now().minus(Duration.ofMinutes(PAUSE)))) before = Files.readString(failed);
        online = !before.startsWith(sum() + "\n");
        List<String> found = libraries(module, !isFresh(module));
        if (failure == null) return found;
        if (!online) throw new Problem(before.substring(before.indexOf('\n') + 1));
        Files.writeString(failed, sum() + "\n" + failure);
        throw new Problem(failure);
    }

    private List<String> libraries(Project.Module module, boolean ask) throws IOException, InterruptedException {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        List<Project.Module> modules = new ArrayList<>(project.modules);
        // Two applications can have a class of the same name: its own comes first, then those of modules that it needs.
        if (module != null) modules.sort(Comparator.comparing(other -> other == module ? 0 : project.needs(module, other, new HashSet<>()) ? 1 : 2));
        for (Project.Module other : modules) {
            for (String folder : List.of("target/classes", "target/test-classes")) {
                if (Files.isDirectory(other.path.resolve(folder))) found.add(other.path.resolve(folder).toString());
            }
        }
        if (module == null) {
            for (String folder : List.of("lib", "libs")) {
                if (!Files.isDirectory(project.top.resolve(folder))) continue;
                try (Stream<Path> files = Files.list(project.top.resolve(folder))) {
                    files.map(Path::toString).filter(path -> path.endsWith(".jar")).sorted().forEach(found::add);
                }
            }
            return List.copyOf(found);
        }
        if (ask) askMaven(module);
        if (Files.exists(listOf(module))) {
            List<String> known = Files.readAllLines(listOf(module));
            if (known.size() > 1) for (String library : known.get(1).split(File.pathSeparator)) if (!library.isBlank()) found.add(library);
        }
        return List.copyOf(found);
    }

    private static List<String> with(String option, List<String> goals) {
        List<String> all = new ArrayList<>(List.of(option));
        all.addAll(goals);
        return all;
    }

    private void askMaven(Project.Module module) throws IOException, InterruptedException {
        if (settings.get("trusted") == null) {
            // Looking at a name must not run the code of a project that was only opened to read it.
            failure = "Maven has to be asked, which can run code of the project. Start the project once, or click \"Allow\" in the Java tab.";
            return;
        }
        Path out = Files.createTempFile("aio-java", null);
        Path log = Files.createTempFile("aio-java", null);
        try {
            String profiles = "";
            Configs configs = new Configs(project, settings);
            for (Config config : configs.all) if (config.module == module) profiles = Project.first(profiles, Launch.effective(settings, config, "maven", ""));
            profiles = Project.first(profiles, Launch.chosen(project, "profiles"));
            Jdk jdk = Jdk.choose(settings.get("jdk"), module.java());
            // What is on this Mac is enough most of the time. Modules only find each other after "compile", which is
            // reached without compiling: the code can be half written.
            List<String> skipping = List.of("compile", "-Dmaven.main.skip=true", "dependency:build-classpath");
            List<String> compiling = List.of("compile", "dependency:build-classpath");
            List<List<String>> ways = new ArrayList<>(List.of(List.of("--offline", "dependency:build-classpath"), with("--offline", skipping), with("--offline", compiling)));
            if (online) ways.addAll(List.of(skipping, compiling));
            boolean isMissing = false;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE);
            for (List<String> goals : ways) {
                // Only what makes code for one module can need the classes of another. That finds no libraries.
                if (isMissing && goals.containsAll(compiling) && !goals.containsAll(skipping)) continue;
                List<String> command = Launch.maven(project, module, profiles, goals);
                command.addAll(List.of("--batch-mode", "--quiet", "-Dmdep.outputFile=" + out, "-DincludeScope=" + scope));
                ProcessBuilder builder = new ProcessBuilder(command).directory(project.top.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
                if (jdk != null) builder.environment().put("JAVA_HOME", jdk.home());
                Process process = builder.start();
                process.getOutputStream().close();
                if (!process.waitFor(Math.max(1, end - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    failure = "Maven took too long. Run the project once, and try it again.";
                    return;
                }
                if (process.exitValue() == 0) {
                    Files.writeString(listOf(module), sum() + "\n" + Files.readString(out).trim() + "\n");
                    failure = null;
                    return;
                }
                isMissing = Files.readString(log, StandardCharsets.ISO_8859_1).matches("(?s).*Could not (resolve|collect|find) .*");
            }
            failure = Files.readAllLines(log, StandardCharsets.ISO_8859_1).stream().filter(line -> line.contains("ERROR")).findFirst().orElse("Maven failed.").replaceFirst("^.*?\\[ERROR]\\s*", "");
        } finally {
            Files.delete(out);
            Files.delete(log);
        }
    }

    private static void delete(Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : (Iterable<Path>) files.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(file);
        }
    }
}
