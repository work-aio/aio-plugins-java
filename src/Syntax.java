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
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
     * Prints what is wrong with the syntax of a file, as file:line:column: message. Types and names are not
     * looked at: without all libraries and what Lombok adds, that would find mistakes that are none.
     */
    static void check(Project project, Path file) throws IOException {
        Project.Module module = project.of(file);
        int wanted = module == null ? 0 : module.java();
        int own = Runtime.version().feature();
        if (wanted > own) throw new Problem("This project is written for Java " + wanted + ". Download it in the Java tab to check its files.");
        List<String> options = new ArrayList<>(List.of("-proc:none"));
        // Words such as "record" and "yield" can be names in old code.
        if (wanted >= 8) options.addAll(List.of("--release", String.valueOf(wanted)));
        DiagnosticCollector<JavaFileObject> problems = new DiagnosticCollector<>();
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(problems, Locale.ENGLISH, null)) {
            var task = (JavacTask) compiler.getTask(null, files, problems, options, null, List.of(inMemory(file.toUri(), read(file))));
            task.parse();
        }
        for (Diagnostic<? extends JavaFileObject> problem : problems.getDiagnostics()) {
            if (problem.getKind() != Diagnostic.Kind.ERROR || problem.getSource() == null) continue;
            String message = problem.getMessage(Locale.ENGLISH).replaceAll("\\s*\\n\\s*", " ");
            System.out.println(file + ":" + Math.max(1, problem.getLineNumber()) + ":" + Math.max(1, problem.getColumnNumber()) + ": " + message);
        }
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
