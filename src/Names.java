import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The names of all public classes of the libraries, to suggest those that are not imported yet. They are in a file,
 * which is read from its start to its end for each question. That takes some milliseconds, and no memory.
 */
final class Names {
    /** How long a file is kept that nobody reads, in days. */
    private static final int KEPT = 30;
    private static final int PUBLIC = 0x0001;
    private static final int INTERFACE = 0x0200;
    private static final int ANNOTATION = 0x2000;
    private static final int ENUM = 0x4000;

    /** `kind` is "class", "interface", "enum" or "annotation". */
    record Name(String simple, String folder, String kind) {
        String full() {
            return folder.isEmpty() ? simple : folder + "." + simple;
        }
    }

    private Names() {}

    /** The file for these libraries, together with the JDK that this runs in. */
    static Path fileFor(Settings settings, List<String> libraries) {
        StringBuilder all = new StringBuilder(Runtime.version().toString());
        for (String library : libraries) if (library.endsWith(".jar")) all.append('\n').append(library).append(new File(library).lastModified());
        return settings.data.resolve("names").resolve(Settings.hash(all.toString()));
    }

    static void write(Path file, List<String> libraries) throws IOException {
        Files.createDirectories(file.getParent());
        try (Stream<Path> others = Files.list(file.getParent())) {
            for (Path other : (Iterable<Path>) others::iterator) {
                if (Files.getLastModifiedTime(other).toInstant().isBefore(Instant.now().minus(Duration.ofDays(KEPT)))) Files.deleteIfExists(other);
            }
        }
        Path next = Files.createTempFile(file.getParent(), "new", null);
        try (BufferedWriter out = Files.newBufferedWriter(next)) {
            ofJdk(out);
            for (String library : libraries) if (library.endsWith(".jar")) ofJar(new File(library), out);
        }
        Files.move(next, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Hands over the names that fit, until `take` was called `limit` times. Tells whether there can be more. */
    static boolean find(Path file, String typed, int limit, Consumer<Name> take) throws IOException {
        if (Files.getLastModifiedTime(file).toInstant().isBefore(Instant.now().minus(Duration.ofDays(1)))) Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        int count = 0;
        try (BufferedReader in = Files.newBufferedReader(file)) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                int end = line.indexOf('\t');
                if (!fits(line, end, typed)) continue;
                if (++count > limit) return true;
                String[] fields = line.split("\t", -1);
                take.accept(new Name(fields[0], fields[1], fields[2]));
            }
        }
        return false;
    }

    /** The packages and classes right below a package, for imports. */
    static void below(Path file, String folder, Consumer<Name> take) throws IOException {
        var seen = new java.util.HashSet<String>();
        String start = folder.isEmpty() ? "" : folder + ".";
        try (BufferedReader in = Files.newBufferedReader(file)) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                String[] fields = line.split("\t", -1);
                if (fields[1].equals(folder)) take.accept(new Name(fields[0], fields[1], fields[2]));
                else if (fields[1].startsWith(start)) {
                    String rest = fields[1].substring(start.length());
                    int dot = rest.indexOf('.');
                    String next = dot < 0 ? rest : rest.substring(0, dot);
                    if (seen.add(next)) take.accept(new Name(next, folder, "namespace"));
                }
            }
        }
    }

    static boolean fits(String name, String typed) {
        return fits(name, name.length(), typed);
    }

    /** It starts with what was typed, or `ArLi` and `AL` for ArrayList. */
    private static boolean fits(String name, int length, String typed) {
        if (name.regionMatches(true, 0, typed, 0, typed.length())) return typed.length() <= length;
        if (typed.isEmpty() || Character.toLowerCase(name.charAt(0)) != Character.toLowerCase(typed.charAt(0))) return false;
        int at = 1;
        for (int index = 1; index < typed.length(); index++) {
            char letter = typed.charAt(index);
            if (Character.isUpperCase(letter)) while (at < length && name.charAt(at) != letter) at++;
            else if (at < length && name.charAt(at) != letter) return false;
            if (at++ >= length) return false;
        }
        return true;
    }

    private static void ofJar(File jar, BufferedWriter out) throws IOException {
        if (!jar.isFile()) return;
        try (ZipFile zip = new ZipFile(jar)) {
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                ZipEntry entry = entries.nextElement();
                String path = entry.getName();
                if (!isClass(path) || path.startsWith("META-INF/")) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    add(path, in, out);
                }
            }
        } catch (java.util.zip.ZipException broken) {
            // The compiler cannot use it either.
        }
    }

    private static void ofJdk(BufferedWriter out) throws IOException {
        Path modules = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules");
        for (Module module : ModuleLayer.boot().modules()) {
            if (!module.getName().startsWith("java.")) continue;
            for (ModuleDescriptor.Exports exports : module.getDescriptor().exports()) {
                if (exports.isQualified()) continue;
                Path folder = modules.resolve(module.getName()).resolve(exports.source().replace('.', '/'));
                try (Stream<Path> files = Files.list(folder)) {
                    for (Path file : (Iterable<Path>) files::iterator) {
                        String path = exports.source().replace('.', '/') + "/" + file.getFileName();
                        if (!isClass(path)) continue;
                        try (InputStream in = Files.newInputStream(file)) {
                            add(path, in, out);
                        }
                    }
                }
            }
        }
    }

    /** Not one in another class: that is reached through the outer one. */
    private static boolean isClass(String path) {
        return path.endsWith(".class") && path.indexOf('$') < 0 && !path.endsWith("-info.class");
    }

    private static void add(String path, InputStream in, BufferedWriter out) throws IOException {
        int flags = flagsOf(in);
        if ((flags & PUBLIC) == 0) return;
        String kind = (flags & ANNOTATION) != 0 ? "annotation" : (flags & INTERFACE) != 0 ? "interface" : (flags & ENUM) != 0 ? "enum" : "class";
        int slash = path.lastIndexOf('/');
        out.write(path.substring(slash + 1, path.length() - ".class".length()) + "\t" + path.substring(0, Math.max(0, slash)).replace('/', '.') + "\t" + kind + "\n");
    }

    /** They come right after the constants of a class. 0 for a file that is no class. */
    private static int flagsOf(InputStream stream) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(stream, 4096));
        try {
            if (in.readInt() != 0xCAFEBABE) return 0;
            in.skipNBytes(4);
            int count = in.readUnsignedShort();
            for (int index = 1; index < count; index++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> in.skipNBytes(in.readUnsignedShort());
                    case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                    case 15 -> in.skipNBytes(3);
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                    case 5, 6 -> {
                        in.skipNBytes(8);
                        // These count twice.
                        index++;
                    }
                    default -> {
                        return 0;
                    }
                }
            }
            return in.readUnsignedShort();
        } catch (java.io.EOFException cutOff) {
            return 0;
        }
    }

    /** The classes of the project, by the names of their files. */
    static List<Name> ofProject(Project project) throws IOException {
        List<Name> found = new ArrayList<>();
        for (Path root : project.sources(true)) {
            try (Stream<Path> files = Files.walk(root)) {
                files.map(root::relativize).map(Path::toString).filter(path -> path.endsWith(".java") && !path.endsWith("-info.java")).forEach(path -> {
                    int slash = path.lastIndexOf('/');
                    found.add(new Name(path.substring(slash + 1, path.length() - ".java".length()), path.substring(0, Math.max(0, slash)).replace('/', '.'), "class"));
                });
            }
        }
        return found;
    }
}
