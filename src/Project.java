import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.w3c.dom.Element;

/** The modules of a repository, as its pom.xml files tell. Maven is not asked: that takes seconds. */
final class Project {
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)}");
    private static final Set<String> SKIPPED = Set.of("target", "build", "out", "node_modules", "src");
    private static final int DEPTH = 6;

    static final class Module {
        /** From the top of the repository; empty for the one that is there. */
        String folder;
        Path path;
        String name;
        Element pom;
        /** The one that has it in its list of modules. */
        Module above;
        /** The one that it names as its parent, if that is in the repository: properties and plugins come from there. */
        Module parent;
        final Map<String, String> properties = new HashMap<>();
        final Set<String> dependencies = new LinkedHashSet<>();

        /** Where Maven is started, so that it knows all modules that this one needs. */
        Module root() {
            Module root = this;
            for (int depth = 0; root.above != null && depth < 20; depth++) root = root.above;
            return root;
        }

        String property(String name) {
            for (Module module = this; module != null; module = module.parent) {
                String value = module.properties.get(name);
                if (value != null) return value;
            }
            return null;
        }

        /** Puts in what variables stand for. Empty when one is not known. */
        String fill(String text) {
            for (int time = 0; time < 5 && text.contains("${"); time++) {
                text = VARIABLE.matcher(text).replaceAll(found -> {
                    String value = property(found.group(1));
                    return Matcher.quoteReplacement(value == null ? found.group() : value);
                });
            }
            return text.contains("${") ? "" : text;
        }

        boolean hasPlugin(String name) {
            for (Module module = this; module != null; module = module.parent) {
                for (Element plugin : Xml.children(Xml.child(module.pom, "build", "plugins"), "plugin")) {
                    if (Xml.text(plugin, "artifactId").equals(name)) return true;
                }
            }
            return false;
        }

        String packaging() {
            String packaging = Xml.text(pom, "packaging");
            return packaging.isEmpty() ? "jar" : packaging;
        }

        /** The version of Java that it is written for, or 0. */
        int java() {
            for (String name : List.of("maven.compiler.release", "java.version", "maven.compiler.source", "java-version", "jdk.version")) {
                String value = property(name);
                if (value != null && Jdk.major(fill(value)) > 0) return Jdk.major(fill(value));
            }
            for (Module module = this; module != null; module = module.parent) {
                for (Element plugin : Xml.all(module.pom, "plugin")) {
                    if (!Xml.text(plugin, "artifactId").equals("maven-compiler-plugin")) continue;
                    for (String name : List.of("release", "source")) {
                        int version = Jdk.major(fill(Xml.text(plugin, "configuration", name)));
                        if (version > 0) return version;
                    }
                }
            }
            return 0;
        }
    }

    final Path top;
    final List<Module> modules = new ArrayList<>();

    Project(Path top) throws IOException {
        this.top = top;
        Files.walkFileTree(top, Set.of(), DEPTH, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path folder, BasicFileAttributes attributes) {
                String name = folder.getFileName().toString();
                boolean skip = !folder.equals(top) && (name.startsWith(".") || SKIPPED.contains(name));
                return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (file.getFileName().toString().equals("pom.xml")) add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException problem) {
                return FileVisitResult.CONTINUE;
            }
        });
        modules.sort((a, b) -> a.folder.compareTo(b.folder));
        for (Module module : modules) link(module);
        for (Module module : modules) {
            String version = module.fill(first(Xml.text(module.pom, "version"), Xml.text(module.pom, "parent", "version")));
            module.properties.putIfAbsent("project.version", version);
        }
    }

    private void add(Path file) {
        Element pom = Xml.read(file.toFile());
        if (pom == null || !pom.getTagName().equals("project")) return;
        Module module = new Module();
        module.path = file.getParent();
        module.folder = top.relativize(module.path).toString();
        module.pom = pom;
        module.name = first(Xml.text(pom, "artifactId"), module.path.getFileName().toString());
        Element properties = Xml.child(pom, "properties");
        for (var node = properties == null ? null : properties.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element property) module.properties.put(property.getTagName(), property.getTextContent().trim());
        }
        module.properties.put("project.artifactId", module.name);
        for (Element item : Xml.children(Xml.child(pom, "dependencies"), "dependency")) {
            module.dependencies.add(Xml.text(item, "groupId") + ":" + Xml.text(item, "artifactId") + ":" + Xml.text(item, "scope"));
        }
        modules.add(module);
    }

    /** Finds the modules that this one lists, and its parent. */
    private void link(Module module) {
        List<Element> lists = new ArrayList<>(Xml.children(module.pom, "modules"));
        for (Element profile : Xml.children(Xml.child(module.pom, "profiles"), "profile")) lists.addAll(Xml.children(profile, "modules"));
        for (Element list : lists) {
            for (Element item : Xml.children(list, "module")) {
                Module below = at(module.path.resolve(item.getTextContent().trim().replaceFirst("/?pom\\.xml$", "")).normalize());
                if (below != null && below != module && below.above == null && module.root() != below) below.above = module;
            }
        }
        Element named = Xml.child(module.pom, "parent");
        if (named == null) return;
        String name = Xml.text(named, "artifactId");
        Element place = Xml.child(named, "relativePath");
        String path = place == null ? ".." : place.getTextContent().trim().replaceFirst("/?pom\\.xml$", "");
        // An empty path means that it is not in the repository.
        Module parent = place != null && place.getTextContent().isBlank() ? null : at(module.path.resolve(path).normalize());
        if (parent == null || !parent.name.equals(name)) parent = modules.stream().filter(other -> other.name.equals(name)).findFirst().orElse(null);
        for (Module next = parent; next != null; next = next.parent) if (next == module) return;
        module.parent = parent;
    }

    /** The .java files in a folder. What cannot be read is left out. */
    static List<Path> codeIn(Path folder) throws IOException {
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path next, BasicFileAttributes attributes) {
                String name = next.getFileName().toString();
                return !next.equals(folder) && (name.startsWith(".") || name.equals("node_modules")) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (file.toString().endsWith(".java")) found.add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException problem) {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path next, IOException problem) {
                return FileVisitResult.CONTINUE;
            }
        });
        return found;
    }

    private Module at(Path folder) {
        for (Module module : modules) if (module.path.equals(folder)) return module;
        return null;
    }

    /** The module that a file is in: the one with the longest path. */
    Module of(Path file) {
        Module found = null;
        for (Module module : modules) {
            if (file.startsWith(module.path) && (found == null || module.path.getNameCount() > found.path.getNameCount())) found = module;
        }
        return found;
    }

    Module named(String folder) {
        for (Module module : modules) if (module.folder.equals(folder)) return module;
        return null;
    }

    /** Whether one module uses another, also by way of a third. */
    boolean needs(Module module, Module other, Set<Module> seen) {
        if (module == other) return true;
        if (!seen.add(module)) return false;
        for (Module next : modules) {
            if (module.dependencies.stream().anyMatch(name -> name.split(":", -1)[1].equals(next.name)) && needs(next, other, seen)) return true;
        }
        return false;
    }

    /** Where the code of all modules is, for the compiler and the debugger. */
    List<Path> sources(boolean tests) {
        List<Path> found = new ArrayList<>();
        for (Module module : modules) {
            for (String folder : tests ? List.of("src/main/java", "src/test/java") : List.of("src/main/java")) {
                if (Files.isDirectory(module.path.resolve(folder))) found.add(module.path.resolve(folder));
            }
        }
        return found;
    }

    static String first(String... texts) {
        for (String text : texts) if (text != null && !text.isEmpty()) return text;
        return "";
    }
}
