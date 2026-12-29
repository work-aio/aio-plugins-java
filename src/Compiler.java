import com.sun.source.util.JavacTask;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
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
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;
import javax.annotation.processing.Processor;
import javax.tools.DiagnosticListener;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.ForwardingJavaFileObject;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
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
    /** Whether something waits that is more urgent than a check. */
    private final BooleanSupplier isUrgent;
    private String lombok;
    private URLClassLoader lombokLoader;

    /** A check that made way for something else, and has to be done again. */
    static final class Stopped extends RuntimeException {
        private static final long serialVersionUID = 1;
    }

    Compiler(BooleanSupplier isUrgent) {
        this.isUrgent = isUrgent;
    }

    void makeWay() {
        if (isUrgent.getAsBoolean()) throw new Stopped();
    }

    /** Can end with `Stopped`, after any class. */
    void analyze(JavacTask task) throws IOException {
        task.addTaskListener(new TaskListener() {
            @Override
            public void started(TaskEvent event) {
                makeWay();
            }
        });
        try {
            task.analyze();
        } catch (RuntimeException broken) {
            // The compiler puts it into another one.
            for (Throwable cause = broken; cause != null; cause = cause.getCause()) if (cause instanceof Stopped stopped) throw stopped;
            throw broken;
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

    StandardJavaFileManager files(List<String> libraries) throws IOException {
        StandardJavaFileManager files = open.get(libraries);
        if (files == null) {
            files = compiler.getStandardFileManager(null, java.util.Locale.ENGLISH, null);
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, libraries.stream().filter(Compiler::isReadable).map(Path::of).toList());
            open.put(List.copyOf(libraries), files);
            if (open.size() > KEPT) {
                var oldest = open.entrySet().iterator();
                oldest.next().getValue().close();
                oldest.remove();
            }
        }
        return files;
    }

    /** With one broken .jar, such as half a download, the compiler would not look at anything. */
    private static boolean isReadable(String library) {
        if (!library.endsWith(".jar")) return true;
        try (ZipFile zip = new ZipFile(library)) {
            return true;
        } catch (IOException broken) {
            return false;
        }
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

    /** For looking up names in a file: what Lombok adds is known in all code that it uses, without running Lombok. */
    JavacTask lookup(List<String> libraries, List<Path> sources, JavaFileObject unit) throws IOException {
        StandardJavaFileManager files = files(libraries);
        files.setLocationFromPaths(StandardLocation.SOURCE_PATH, sources);
        var expanding = new ForwardingJavaFileManager<JavaFileManager>(files) {
            @Override
            public Iterable<JavaFileObject> list(Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse) throws IOException {
                var found = super.list(location, packageName, kinds, recurse);
                if (location != StandardLocation.SOURCE_PATH) return found;
                List<JavaFileObject> all = new ArrayList<>();
                for (JavaFileObject file : found) all.add(new Expanded(file));
                return all;
            }

            @Override
            public String inferBinaryName(Location location, JavaFileObject file) {
                return super.inferBinaryName(location, file instanceof Expanded expanded ? expanded.original() : file);
            }
        };
        // Without the last one, a mistake in the file would hide what comes after it.
        List<String> options = List.of("-proc:none", "-implicit:none", "-Xmaxerrs", "1", "-XDshould-stop.ifError=FLOW");
        return (JavacTask) compiler.getTask(null, expanding, problem -> {}, options, null, List.of(unit));
    }

    private static final class Expanded extends ForwardingJavaFileObject<JavaFileObject> {
        Expanded(JavaFileObject file) {
            super(file);
        }

        JavaFileObject original() {
            return fileObject;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreErrors) throws IOException {
            return Lombok.expand(super.getCharContent(true).toString());
        }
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
