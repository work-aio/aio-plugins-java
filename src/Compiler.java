import com.sun.source.util.JavacTask;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import javax.annotation.processing.Processor;
import javax.tools.DiagnosticListener;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * The compiler of Java, kept ready for the next question: opening all libraries again takes longer than most answers.
 * Only the libraries of the last modules stay open, and none after `close`.
 */
final class Compiler implements AutoCloseable {
    /** The code of a module and its tests, or two modules that are edited in turns. */
    private static final int KEPT = 2;

    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    private final Map<List<String>, StandardJavaFileManager> open = new LinkedHashMap<>(4, 0.75f, true);
    private String lombok;
    private URLClassLoader lombokLoader;

    static JavaFileObject inMemory(URI place, String text) {
        return new SimpleJavaFileObject(place, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreErrors) {
                return text;
            }
        };
    }

    StandardJavaFileManager files(List<String> libraries) throws IOException {
        StandardJavaFileManager files = open.get(libraries);
        if (files == null) {
            files = compiler.getStandardFileManager(null, java.util.Locale.ENGLISH, null);
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, libraries.stream().map(Path::of).toList());
            open.put(List.copyOf(libraries), files);
            if (open.size() > KEPT) {
                var oldest = open.entrySet().iterator();
                oldest.next().getValue().close();
                oldest.remove();
            }
        }
        return files;
    }

    /** Only for the syntax of a file, so no libraries are opened for it. */
    static JavacTask parser(JavaFileObject unit, List<String> options, DiagnosticListener<JavaFileObject> problems) {
        List<String> all = new ArrayList<>(options);
        all.add("-proc:none");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        return (JavacTask) compiler.getTask(null, compiler.getStandardFileManager(null, java.util.Locale.ENGLISH, null), problems, all, null, List.of(unit));
    }

    /** `sources` is where classes that are not in the libraries are looked for. `lombok` is its .jar, or null. */
    JavacTask task(List<String> libraries, List<Path> sources, List<String> options, String lombok, DiagnosticListener<JavaFileObject> problems, List<? extends JavaFileObject> units) throws IOException {
        StandardJavaFileManager files = files(libraries);
        // It would stay from the last question. Without any, the compiler looks for code in the libraries.
        files.setLocationFromPaths(StandardLocation.SOURCE_PATH, sources);
        List<String> all = new ArrayList<>(options);
        // Java 21 and later ask for this, when there are processors.
        all.add(lombok == null ? "-proc:none" : Runtime.version().feature() >= 21 ? "-proc:full" : "-Xlint:-processing");
        var task = (JavacTask) compiler.getTask(null, files, problems, all, null, units);
        if (lombok != null) task.setProcessors(processors(lombok));
        return task;
    }

    /** New ones each time, but their classes are only loaded once. */
    private List<Processor> processors(String jar) throws IOException {
        if (!jar.equals(lombok)) {
            if (lombokLoader != null) lombokLoader.close();
            lombokLoader = new URLClassLoader(new URL[] {Path.of(jar).toUri().toURL()}, Compiler.class.getClassLoader());
            lombok = jar;
        }
        List<Processor> found = new ArrayList<>();
        ServiceLoader.load(Processor.class, lombokLoader).forEach(found::add);
        return found;
    }

    @Override
    public void close() throws IOException {
        for (StandardJavaFileManager files : open.values()) files.close();
        open.clear();
        if (lombokLoader != null) lombokLoader.close();
        lombokLoader = null;
        lombok = null;
    }
}
