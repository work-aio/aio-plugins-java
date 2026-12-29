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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The names of all public classes of the libraries, to suggest those that are not imported yet. They are in a file,
 * which is read from its start to its end for each new word. That takes some milliseconds, and little memory.
 */
final class Names {
    /** How long a file is kept that nobody reads, in days. */
    private static final int KEPT = 30;
    /** A class without a name, or in a method. */
    private static final Pattern NUMBERED = Pattern.compile("\\$(\\d|\\.|\\$)");
    private static final int PUBLIC = 0x0001;
    private static final int INTERFACE = 0x0200;
    private static final int ANNOTATION = 0x2000;
    private static final int ENUM = 0x4000;

    /** `kind` is "class", "interface", "enum" or "annotation". The folder of one in another class is that class. */
    record Name(String simple, String folder, String kind) {
        String full() {
            return folder.isEmpty() ? simple : folder + "." + simple;
        }

        /** Classes have a capital letter, and packages have none. */
        boolean isNested() {
            return !folder.isEmpty() && Character.isUpperCase(folder.charAt(folder.lastIndexOf('.') + 1));
        }
    }

    private Names() {}

    /** The file for these libraries, together with the JDK that this runs in. */
    static Path fileFor(Settings settings, List<String> libraries) {
        // The number changes with what is written into the file.
        StringBuilder all = new StringBuilder("2 " + Runtime.version());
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

    /** The names with this first letter, small or not: all that can fit while a word is typed. */
    static List<Name> with(Path file, char first) throws IOException {
        if (Files.getLastModifiedTime(file).toInstant().isBefore(Instant.now().minus(Duration.ofDays(1)))) Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        List<Name> found = new ArrayList<>();
        try (BufferedReader in = Files.newBufferedReader(file)) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (Character.toLowerCase(line.charAt(0)) == Character.toLowerCase(first)) found.add(nameOf(line));
            }
        }
        return found;
    }

    /** Hands over the names that fit, best first and not more than `limit`. Tells whether there are more. */
    static boolean find(List<Name> names, String typed, int limit, Consumer<Name> take) {
        List<Name> found = names.stream().filter(name -> fits(name.simple, typed)).toList();
        // It keeps the order of the libraries for those that are equally good.
        found.stream().sorted(Comparator.comparingInt(name -> distance(name, typed))).limit(limit).forEach(take);
        return found.size() > limit;
    }

    /** The classes that are called exactly like this. */
    static List<Name> called(Path file, String simple) throws IOException {
        try (Stream<String> lines = Files.lines(file)) {
            return lines.filter(line -> line.startsWith(simple + "\t")).map(Names::nameOf).toList();
        }
    }

    private static Name nameOf(String line) {
        String[] fields = line.split("\t", -1);
        return new Name(fields[0], fields[1], fields[2]);
    }

    /** Lower is better: what begins as it was typed, what everybody uses, and short names. */
    private static int distance(Name name, String typed) {
        int distance = name.simple.startsWith(typed) ? 0 : name.simple.regionMatches(true, 0, typed, 0, typed.length()) ? 1 : 2;
        distance = distance * 2 + (name.isNested() ? 1 : 0);
        distance = distance * 2 + (name.folder.equals("java.lang") || name.folder.startsWith("java.util") ? 0 : 1);
        return distance * 1000 + name.simple.length();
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
                    // A class with others in it is there by itself.
                    if (!Character.isUpperCase(next.charAt(0)) && seen.add(next)) take.accept(new Name(next, folder, "namespace"));
                }
            }
        }
    }

    static boolean fits(String name, String typed) {
        return fits(name, name.length(), typed);
    }

    /** It starts with what was typed, or `ArLi`, `AL` and `arrli` for ArrayList. */
    private static boolean fits(String name, int length, String typed) {
        if (name.regionMatches(true, 0, typed, 0, typed.length())) return typed.length() <= length;
        if (typed.isEmpty() || Character.toLowerCase(name.charAt(0)) != Character.toLowerCase(typed.charAt(0))) return false;
        return fits(name, 1, length, typed, 1);
    }

    /** Each letter comes right after the one before, or begins a later word of the name. */
    private static boolean fits(String name, int at, int length, String typed, int index) {
        if (index == typed.length()) return true;
        char letter = typed.charAt(index);
        boolean isUpper = Character.isUpperCase(letter);
        if (!isUpper && at < length && name.charAt(at) == letter && fits(name, at + 1, length, typed, index + 1)) return true;
        for (int next = at; next < length; next++) {
            boolean isFitting = isUpper ? name.charAt(next) == letter : isStart(name, next, length) && Character.toLowerCase(name.charAt(next)) == letter;
            if (isFitting && fits(name, next + 1, length, typed, index + 1)) return true;
        }
        return false;
    }

    /** Whether a word begins there, such as the C in URLConnection and the V in MAX_VALUE. */
    private static boolean isStart(String name, int at, int length) {
        if (!Character.isUpperCase(name.charAt(at))) return false;
        return !Character.isUpperCase(name.charAt(at - 1)) || at + 1 < length && Character.isLowerCase(name.charAt(at + 1));
    }

    private static void ofJar(File jar, BufferedWriter out) throws IOException {
        if (!jar.isFile()) return;
        Map<String, String> found = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(jar)) {
            for (var entries = zip.entries(); entries.hasMoreElements();) {
                ZipEntry entry = entries.nextElement();
                String path = entry.getName();
                if (!isClass(path) || path.startsWith("META-INF/")) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    add(path, in, found);
                }
            }
        } catch (java.util.zip.ZipException broken) {
            // The compiler cannot use it either.
        }
        write(found, out);
    }

    private static void ofJdk(BufferedWriter out) throws IOException {
        Map<String, String> found = new LinkedHashMap<>();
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
                            add(path, in, found);
                        }
                    }
                }
            }
        }
        write(found, out);
    }

    /** Not one without a name, or in a method: these have a number. */
    private static boolean isClass(String path) {
        return path.endsWith(".class") && !path.endsWith("-info.class") && !NUMBERED.matcher(path).find();
    }

    private static void add(String path, InputStream in, Map<String, String> found) throws IOException {
        int flags = flagsOf(in);
        if ((flags & PUBLIC) == 0) return;
        String kind = (flags & ANNOTATION) != 0 ? "annotation" : (flags & INTERFACE) != 0 ? "interface" : (flags & ENUM) != 0 ? "enum" : "class";
        found.put(path.substring(0, path.length() - ".class".length()), kind);
    }

    private static void write(Map<String, String> found, BufferedWriter out) throws IOException {
        for (var each : found.entrySet()) {
            String name = each.getKey();
            // Nobody can use one in a class that is not public.
            boolean isHidden = false;
            for (int end = name.lastIndexOf('$'); end > 0; end = name.lastIndexOf('$', end - 1)) isHidden |= !found.containsKey(name.substring(0, end));
            if (isHidden) continue;
            int end = Math.max(name.lastIndexOf('/'), name.lastIndexOf('$'));
            out.write(name.substring(end + 1) + "\t" + name.substring(0, Math.max(0, end)).replace('/', '.').replace('$', '.') + "\t" + each.getValue() + "\n");
        }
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
            for (Path file : Project.codeIn(root)) {
                String path = root.relativize(file).toString();
                if (path.endsWith("-info.java")) continue;
                int slash = path.lastIndexOf('/');
                found.add(new Name(path.substring(slash + 1, path.length() - ".java".length()), path.substring(0, Math.max(0, slash)).replace('/', '.'), "class"));
            }
        }
        return found;
    }
}
