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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/** Reads Java with the parser of the compiler. */
final class Syntax {
    /** Files that are compiled together with the one on screen. With more of them, an answer would take seconds. */
    private static final int TOO_MANY = 300;
    private static final String NOT_COMPILED = "Much of this project was not compiled since it was changed. Compile it once to check imports and types too.";

    private Syntax() {}

    /** Old code is not always in UTF-8. Only letters in comments and texts look different then. */
    static String read(Path file) throws IOException {
        try {
            return Files.readString(file);
        } catch (java.nio.charset.CharacterCodingException other) {
            return Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1);
        }
    }

    /** The libraries of a module, as far as they are known now. */
    record Libraries(List<String> paths, String problem, boolean isAsking) {}

    interface Lookup {
        Libraries of(Project.Module module, boolean tests) throws IOException;
    }

    private static final class Found {
        final List<Object> problems = new ArrayList<>();
        final Map<String, Object> answer = new LinkedHashMap<>();

        Found() {
            answer.put("problems", problems);
        }

        Map<String, Object> with(List<Diagnostic<? extends JavaFileObject>> errors) {
            Set<Object> seen = new HashSet<>();
            for (Diagnostic<? extends JavaFileObject> error : errors.stream().sorted(Comparator.comparing(Diagnostic::getPosition)).toList()) {
                var problem = problem(error.getLineNumber(), error.getColumnNumber(), "error", error.getMessage(Locale.ENGLISH));
                if (seen.add(problem)) problems.add(problem);
            }
            return answer;
        }

        Map<String, Object> onlySyntax(String reason) {
            problems.add(problem(1, 1, "info", "Only the syntax was checked. " + reason));
            return answer;
        }

        private static Map<String, Object> problem(long line, long column, String severity, String message) {
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("line", Math.max(1, line));
            problem.put("column", Math.max(1, column));
            problem.put("severity", severity);
            problem.put("message", message.replaceAll("\\s*\\n\\s*", " "));
            return problem;
        }
    }

    /**
     * What is wrong in a file, whose text can be newer than what is on disk. Types and names are only looked at when the
     * syntax is right and all libraries are known: without them, that would find mistakes that are none.
     */
    static Map<String, Object> check(Compiler compiler, Project project, Settings settings, Path file, String text, Lookup lookup) throws IOException {
        Found found = new Found();
        Project.Module module = project.of(file);
        List<String> options = options(module);
        List<Diagnostic<? extends JavaFileObject>> syntax = new ArrayList<>();
        JavaFileObject unit = Compiler.inMemory(file.toUri(), text);
        Compiler.parser(unit, options, problem -> keepError(problem, unit, syntax)).parse();
        if (!syntax.isEmpty() || module == null || file.endsWith("module-info.java")) return found.with(syntax);
        if (settings.get("trusted") == null) return found.onlySyntax("Click \"Allow\" in the Java tab, or start the project once, to check imports and types too.");
        Libraries libraries = lookup.of(module, isTest(module, file));
        if (libraries.isAsking) {
            found.answer.put("again", 2000);
            return found.answer;
        }
        if (libraries.problem != null) return found.onlySyntax("The libraries of this project could not be read. " + libraries.problem);
        String lombok = lombokOf(libraries.paths);
        try {
            var errors = analyze(compiler, unit, List.of(), libraries.paths, lombok, options);
            if (errors.isEmpty()) return found.answer;
            // What was compiled before is enough most of the time. Now it can be too old.
            List<Path> changed = changedFor(project, module, file);
            if (changed.size() > TOO_MANY) return found.onlySyntax(NOT_COMPILED);
            return found.with(changed.isEmpty() ? errors : analyze(compiler, unit, changed, libraries.paths, lombok, options));
        } catch (OutOfMemoryError full) {
            compiler.close();
            return found.onlySyntax(NOT_COMPILED);
        } catch (RuntimeException | Error broken) {
            // Without what Lombok adds, only imports can be judged.
            List<String> lines = text.lines().toList();
            return found.with(analyze(compiler, unit, changedFor(project, module, file), libraries.paths, null, options).stream()
                .filter(problem -> problem.getLineNumber() > 0 && lines.get((int) problem.getLineNumber() - 1).strip().startsWith("import ")).toList());
        }
    }

    /** Words such as "record" and "yield" can be names in old code. */
    static List<String> options(Project.Module module) {
        int wanted = module == null ? 0 : module.java();
        int own = Runtime.version().feature();
        if (wanted > own) throw new Problem("This project is written for Java " + wanted + ". Download it in the Java tab to check its files.");
        return wanted >= 8 && wanted < own ? List.of("--release", String.valueOf(wanted)) : List.of();
    }

    /** The first one, which `Sources` puts before that of the project. */
    static String lombokOf(List<String> libraries) {
        return libraries.stream().filter(path -> path.matches(".*/lombok-\\d[^/]*\\.jar")).findFirst().orElse(null);
    }

    static boolean isTest(Project.Module module, Path file) {
        return !file.startsWith(module.path.resolve("src/main/java"));
    }

    /** The other code of a module, and of those that it needs, that is newer than what was made of it. */
    private static List<Path> changedFor(Project project, Project.Module module, Path file) throws IOException {
        List<Path> found = new ArrayList<>();
        for (Project.Module other : project.modules) {
            if (!project.needs(module, other, new HashSet<>())) continue;
            for (String kind : other == module && isTest(module, file) ? List.of("main", "test") : List.of("main")) {
                Path code = other.path.resolve("src/" + kind + "/java");
                Path classes = other.path.resolve(kind.equals("main") ? "target/classes" : "target/test-classes");
                if (!Files.isDirectory(code)) continue;
                try (Stream<Path> files = Files.walk(code)) {
                    for (Path path : (Iterable<Path>) files::iterator) {
                        String name = path.toString();
                        if (!name.endsWith(".java") || name.endsWith("-info.java") || path.equals(file)) continue;
                        File made = classes.resolve(code.relativize(path).toString().replaceFirst("\\.java$", ".class")).toFile();
                        if (made.lastModified() < path.toFile().lastModified()) found.add(path);
                    }
                }
            }
        }
        return found;
    }

    /** The errors in a file, which can need others. */
    private static List<Diagnostic<? extends JavaFileObject>> analyze(Compiler compiler, JavaFileObject unit, List<Path> others, List<String> libraries, String lombok, List<String> options) throws IOException {
        List<String> all = new ArrayList<>(options);
        // Without the last one, a wrong import hides all other mistakes.
        all.addAll(List.of("-implicit:none", "-Xmaxerrs", "100000", "-XDshould-stop.ifError=FLOW"));
        List<JavaFileObject> units = new ArrayList<>(List.of(unit));
        for (Path other : others) units.add(Compiler.inMemory(other.toUri(), read(other)));
        List<Diagnostic<? extends JavaFileObject>> found = new ArrayList<>();
        boolean[] isBroken = {false};
        compiler.task(libraries, List.of(), all, lombok, problem -> {
            // It says so when it does not know this version of Java.
            if (problem.getMessage(Locale.ENGLISH).contains("lombok will not work")) isBroken[0] = true;
            keepError(problem, unit, found);
        }, units).analyze();
        if (isBroken[0]) throw new IllegalStateException("Lombok does not work");
        return found;
    }

    private static void keepError(Diagnostic<? extends JavaFileObject> problem, JavaFileObject unit, List<Diagnostic<? extends JavaFileObject>> found) {
        if (problem.getKind() == Diagnostic.Kind.ERROR && problem.getSource() != null && problem.getSource().toUri().equals(unit.toUri())) found.add(problem);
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
            var task = (JavacTask) compiler.getTask(null, files, problem -> {}, List.of("-proc:none"), null, List.of(Compiler.inMemory(file.toUri(), read(file))));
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
