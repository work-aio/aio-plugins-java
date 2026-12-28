import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.EmptyStatementTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/** Reads Java with the parser of the compiler. */
final class Syntax {
    private Syntax() {}

    /** Old code is not always in UTF-8. Only letters in comments and texts look different then. */
    static String read(Path file) throws IOException {
        try {
            return Files.readString(file);
        } catch (java.nio.charset.CharacterCodingException other) {
            return Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1);
        }
    }

    static JavaFileObject inMemory(URI place, String text) {
        return new SimpleJavaFileObject(place, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreErrors) {
                return text;
            }
        };
    }

    /**
     * Prints what is wrong in a file, as file:line:column: error: message. Types and names are only looked at when the
     * syntax is right and all libraries are known: without them, that would find mistakes that are none.
     */
    static void check(Project project, Settings settings, Path file) throws IOException, InterruptedException {
        Project.Module module = project.of(file);
        int wanted = module == null ? 0 : module.java();
        int own = Runtime.version().feature();
        if (wanted > own) throw new Problem("This project is written for Java " + wanted + ". Download it in the Java tab to check its files.");
        // Words such as "record" and "yield" can be names in old code.
        List<String> options = wanted >= 8 ? List.of("--release", String.valueOf(wanted)) : List.of();
        List<Diagnostic<? extends JavaFileObject>> found = compile(file, List.of(), options, JavacTask::parse);
        if (!found.isEmpty() || module == null || file.endsWith("module-info.java")) {
            print(file, found);
            return;
        }
        if (settings.get("trusted") == null) {
            onlySyntax(file, "Click \"Allow\" in the Java tab, or start the project once, to check imports and types too.");
            return;
        }
        // Lombok only works with the versions of Java that it knows, and a new one can be too new for it.
        Jdk jdk = Jdk.choose(settings.get("jdk"), wanted);
        Jdk closest = Jdk.choose(null, Math.max(Math.max(17, wanted), jdk == null ? 0 : jdk.major()));
        if (closest != null && !closest.home().equals(System.getenv("AIO_HOME"))) {
            again(closest, file);
            return;
        }
        Sources sources = new Sources(project, settings);
        List<String> libraries;
        try {
            libraries = sources.librariesOf(module, isTest(module, file));
        } catch (Problem unknown) {
            onlySyntax(file, "The libraries of this project could not be read. " + unknown.getMessage());
            return;
        }
        String lombok = libraries.stream().filter(path -> path.matches(".*/lombok-\\d[^/]*\\.jar")).findFirst().orElse(null);
        if (lombok != null) {
            lombok = sources.lombokFor(lombok);
            // Its annotations have to be those that it knows, so it comes before the one of the project.
            libraries = Stream.concat(Stream.of(lombok), libraries.stream()).toList();
        }
        print(file, analyze(project, module, file, libraries, lombok, options));
    }

    /** The same in another version of Java. */
    private static void again(Jdk jdk, Path file) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(jdk.home() + "/bin/java"));
        command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), "Main", "syntax", file.toString()));
        ProcessBuilder builder = new ProcessBuilder(command).inheritIO();
        builder.environment().put("AIO_HOME", jdk.home());
        int code = builder.start().waitFor();
        if (code != 0) System.exit(code);
    }

    private static List<Diagnostic<? extends JavaFileObject>> analyze(Project project, Project.Module module, Path file, List<String> libraries, String lombok, List<String> options) throws IOException {
        List<String> all = new ArrayList<>(options);
        // Without this, a wrong import hides all other mistakes.
        all.addAll(List.of("-implicit:none", "-Xmaxerrs", "100000", "-XDshould-stop.ifError=FLOW", "-classpath", String.join(File.pathSeparator, libraries)));
        List<String> generating = new ArrayList<>(all);
        generating.addAll(lombok == null ? List.of("-proc:none") : List.of("-processorpath", lombok));
        try {
            // What was compiled before is enough most of the time. When it is not, it can be too old.
            var found = compile(file, List.of(), generating, JavacTask::analyze);
            return found.isEmpty() ? found : compile(file, codeFor(project, module, file), generating, JavacTask::analyze);
        } catch (RuntimeException | Error broken) {
            // Without what Lombok adds, only imports can be judged.
            all.add("-proc:none");
            List<String> lines = read(file).lines().toList();
            return compile(file, codeFor(project, module, file), all, JavacTask::analyze).stream()
                .filter(problem -> problem.getLineNumber() > 0 && lines.get((int) problem.getLineNumber() - 1).strip().startsWith("import ")).toList();
        }
    }

    private static boolean isTest(Project.Module module, Path file) {
        return !file.startsWith(module.path.resolve("src/main/java"));
    }

    /** The other code of a module, and of those that it needs. */
    private static List<Path> codeFor(Project project, Project.Module module, Path file) throws IOException {
        List<Path> found = new ArrayList<>();
        for (Project.Module other : project.modules) {
            if (!project.needs(module, other, new HashSet<>())) continue;
            for (String folder : other == module && isTest(module, file) ? List.of("src/main/java", "src/test/java") : List.of("src/main/java")) {
                if (!Files.isDirectory(other.path.resolve(folder))) continue;
                try (Stream<Path> files = Files.walk(other.path.resolve(folder))) {
                    files.filter(path -> path.toString().endsWith(".java") && !path.endsWith("module-info.java") && !path.equals(file)).forEach(found::add);
                }
            }
        }
        return found;
    }

    private interface Step {
        void take(JavacTask task) throws IOException;
    }

    /** The errors in a file, which can need others. */
    private static List<Diagnostic<? extends JavaFileObject>> compile(Path file, List<Path> others, List<String> options, Step step) throws IOException {
        DiagnosticCollector<JavaFileObject> problems = new DiagnosticCollector<>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        JavaFileObject unit = inMemory(file.toUri(), read(file));
        List<JavaFileObject> units = new ArrayList<>(List.of(unit));
        for (Path other : others) units.add(inMemory(other.toUri(), read(other)));
        try (var files = compiler.getStandardFileManager(problems, Locale.ENGLISH, null)) {
            step.take((JavacTask) compiler.getTask(null, files, problems, options, null, units));
        }
        List<Diagnostic<? extends JavaFileObject>> found = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> problem : problems.getDiagnostics()) {
            // It says so when it does not know this version of Java.
            if (problem.getMessage(Locale.ENGLISH).contains("lombok will not work")) throw new IllegalStateException("Lombok does not work");
            if (problem.getKind() == Diagnostic.Kind.ERROR && problem.getSource() != null && problem.getSource().toUri().equals(unit.toUri())) found.add(problem);
        }
        return found;
    }

    private static void print(Path file, List<Diagnostic<? extends JavaFileObject>> problems) {
        Set<String> lines = new LinkedHashSet<>();
        for (Diagnostic<? extends JavaFileObject> problem : problems.stream().sorted(Comparator.comparing(Diagnostic::getPosition)).toList()) {
            String message = problem.getMessage(Locale.ENGLISH).replaceAll("\\s*\\n\\s*", " ");
            lines.add(file + ":" + Math.max(1, problem.getLineNumber()) + ":" + Math.max(1, problem.getColumnNumber()) + ": error: " + message);
        }
        lines.forEach(System.out::println);
    }

    private static void onlySyntax(Path file, String reason) {
        System.out.println(file + ":1:1: info: Only the syntax was checked. " + reason.replaceAll("\\s*\\n\\s*", " "));
    }

    /**
     * The place that is meant by a line, as the debugger calls it, such as com.example.Outer$Inner:12. When there
     * is nothing to stop at in the line, it is the next one where there is.
     */
    static String stopAt(Path file, int line) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String[] found = {null};
        long[] best = {Long.MAX_VALUE};
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            var task = (JavacTask) compiler.getTask(null, files, problem -> {}, List.of("-proc:none"), null, List.of(inMemory(file.toUri(), read(file))));
            CompilationUnitTree unit = task.parse().iterator().next();
            var positions = Trees.instance(task).getSourcePositions();
            String prefix = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
            new TreeScanner<Void, String>() {
                @Override
                public Void scan(Tree tree, String owner) {
                    boolean runs = tree instanceof VariableTree variable ? variable.getInitializer() != null
                        : tree instanceof StatementTree && !(tree instanceof BlockTree) && !(tree instanceof ClassTree) && !(tree instanceof EmptyStatementTree);
                    if (runs && !owner.isEmpty()) {
                        // Annotations and "final" can be on lines of their own.
                        Tree start = tree instanceof VariableTree variable ? variable.getType() == null ? variable : variable.getType() : tree;
                        long position = positions.getStartPosition(unit, start);
                        long at = position < 0 ? -1 : unit.getLineMap().getLineNumber(position);
                        if (at >= line && at < best[0]) {
                            best[0] = at;
                            found[0] = owner + ":" + at;
                        }
                    }
                    return super.scan(tree, owner);
                }

                @Override
                public Void visitClass(ClassTree tree, String outer) {
                    // One without a name is numbered by the compiler, which cannot be known here.
                    if (tree.getSimpleName().isEmpty()) {
                        long from = unit.getLineMap().getLineNumber(Math.max(0, positions.getStartPosition(unit, tree)));
                        long to = unit.getLineMap().getLineNumber(Math.max(0, positions.getEndPosition(unit, tree)));
                        if (from < line && line < to) throw new Problem("Line " + line + " is in a class without a name, for which jdb cannot be given a breakpoint.");
                        return null;
                    }
                    return super.visitClass(tree, outer.isEmpty() ? prefix + tree.getSimpleName() : outer + "$" + tree.getSimpleName());
                }
            }.scan(unit, "");
        }
        if (found[0] == null) throw new Problem("There is nothing to stop at in line " + line + " or after it.");
        return found[0];
    }
}
