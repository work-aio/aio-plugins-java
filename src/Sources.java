import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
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
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/** Finds the code that a name leads to: in the project, in a library or in the JDK. */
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
    private final Compiler compiler;
    /** Why the libraries are not known, if so. */
    private String failure;
    /** What Maven is asked for: "test" is all, and "compile" what code has that is not for tests. */
    private String scope = "test";
    private boolean online = true;

    Sources(Project project, Settings settings, Compiler compiler) {
        this.project = project;
        this.settings = settings;
        this.compiler = compiler;
    }

    /** Where a name leads: a class by its file, and maybe something in it. Or `place`, in the code that the name is in. */
    private record Target(String module, String outer, List<String> nested, Element member, Place place) {}

    /** Both from 1, and counted as in the window. */
    private record Place(int line, int column) {}

    /** The name that was clicked. `column` is 0 when it is not known, and `qualifier` is what is before the dot. */
    private record Word(String name, int line, int column, String qualifier) {}

    /** The code that a name is in. `container` is a .jar, "jdk", or null for a file of the project. */
    private record Origin(Project.Module module, String container, String outer, String text, URI file) {}

    /**
     * Null when nobody knows it. What is in the project itself is only told to an app that asks for `places`. That is
     * mostly found with the libraries that are known `now`. Only for the others, Maven is waited for with `later`.
     */
    Map<String, Object> answer(Map<String, Object> asked, Syntax.Lookup now, Syntax.Lookup later) throws IOException, InterruptedException {
        Origin origin = originOf(asked);
        Syntax.Libraries known = now.of(origin.module, true);
        if (known.isAsking()) {
            Map<String, Object> found = Boolean.TRUE.equals(asked.get("places")) ? answer(asked, origin, new Syntax.Libraries(known.paths(), null, false)) : null;
            if (found != null) return found;
            known = later.of(origin.module, true);
        }
        return answer(asked, origin, known);
    }

    private Map<String, Object> answer(Map<String, Object> asked, Origin origin, Syntax.Libraries known) throws IOException, InterruptedException {
        boolean places = Boolean.TRUE.equals(asked.get("places"));
        int column = asked.get("column") instanceof Number number ? number.intValue() : 0;
        var word = new Word((String) asked.get("name"), ((Number) asked.get("line")).intValue(), column, (String) asked.get("qualifier"));
        List<Path> roots = rootsFor(origin);
        Target target = find(origin, known.paths(), roots, word);
        if (target != null && target.place != null) {
            if (!places) return null;
            if (origin.container == null) return inProject(Path.of(origin.file), target.place);
            return inLibrary(origin.module, origin.container, target.module, origin.outer, origin.text, target.place.line);
        }
        String container = null;
        if (target != null) {
            String file = target.outer.replace('.', '/') + ".java";
            for (Path sources : roots) {
                Path found = sources.resolve(file);
                // What is on screen can be newer.
                if (Files.exists(found)) return places ? inProject(found, placeOf(found.toUri().equals(origin.file) ? origin.text : Syntax.read(found), target)) : null;
            }
            // A class that is imported has a name also when nobody knows where it is.
            container = target.module.isEmpty() ? jarWith(target.outer, known.paths()) : JDK;
        }
        if (container == null) {
            if (known.isAsking()) throw new Problem("Maven is still being asked for the libraries of this project. Try it again in a moment.");
            if (known.problem() != null) throw new Problem("The libraries of this project could not be read. " + known.problem());
            return null;
        }
        String text = textOf(container, target.outer, origin.module);
        return inLibrary(origin.module, container, target.module, target.outer, text, placeOf(text, target).line);
    }

    private static Map<String, Object> inProject(Path file, Place place) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("place", file.toString());
        answer.put("line", place.line);
        answer.put("column", place.column);
        return answer;
    }

    private static Map<String, Object> inLibrary(Project.Module module, String container, String part, String outer, String text, int line) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("module", module == null ? null : module.folder);
        key.put("container", container);
        key.put("type", outer);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("title", (container.equals(JDK) ? part : Path.of(container).getFileName()) + "/" + outer.replace('.', '/') + ".java");
        answer.put("key", Json.write(key));
        answer.put("line", line);
        answer.put("text", text);
        return answer;
    }

    /** Where the code of the project is. Without a pom.xml, the package tells that for the file itself. */
    private List<Path> rootsFor(Origin origin) {
        List<Path> roots = new ArrayList<>(project.sources(true));
        if (origin.module != null) {
            // Two applications can have a class of the same name, and its own is meant.
            roots.sort(Comparator.comparing(root -> root.startsWith(origin.module.path) ? 0 : 1));
        } else if (origin.container == null) {
            var named = java.util.regex.Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;").matcher(origin.text);
            Path folder = Path.of(origin.file).getParent();
            Path end = named.find() ? Path.of(named.group(1).replace('.', '/')) : null;
            if (end == null) roots.add(folder);
            else if (folder.endsWith(end) && folder.getNameCount() > end.getNameCount()) {
                for (int up = end.getNameCount(); up > 0; up--) folder = folder.getParent();
                roots.add(folder);
                if (folder.endsWith("src/test/java") && Files.isDirectory(folder.resolve("../../main/java"))) roots.add(folder.resolve("../../main/java").normalize());
            }
        }
        return roots;
    }

    private Origin originOf(Map<String, Object> asked) throws IOException, InterruptedException {
        if (asked.get("key") instanceof String key) {
            Map<String, Object> place = Json.readObject(key);
            Project.Module module = place.get("module") == null ? null : project.named((String) place.get("module"));
            String container = (String) place.get("container");
            String outer = (String) place.get("type");
            // It comes back from a window that may show what others wrote.
            if (!container.equals(JDK) && !libraries(module, true).contains(container)) throw new Problem("This library is not used any more.");
            return new Origin(module, container, outer, textOf(container, outer, module), URI.create("string:///" + outer.replace('.', '/') + ".java"));
        }
        Path file = project.top.resolve((String) asked.get("path")).normalize();
        String text = asked.get("text") instanceof String shown ? shown : Syntax.read(file);
        return new Origin(project.of(file), null, null, text, file.toUri());
    }

    // ---------- what the name means ----------

    private Target find(Origin origin, List<String> libraries, List<Path> roots, Word word) throws IOException {
        if (!JDK.equals(origin.container)) {
            String text = Lombok.expand(origin.text);
            return targetIn(compiler.lookup(libraries, roots, Compiler.inMemory(origin.file, text)), text, origin.text, word);
        }
        // A class of java.base cannot be in another module, so it takes the place of the one there.
        Path patch = Files.createTempDirectory("aio-java");
        JavaCompiler alone = ToolProvider.getSystemJavaCompiler();
        try (var files = alone.getStandardFileManager(null, null, null)) {
            Path file = patch.resolve(origin.outer.replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, origin.text);
            List<String> options = List.of("-implicit:none", "-Xmaxerrs", "1", "-proc:none", "--patch-module", moduleOf(origin.outer) + "=" + patch);
            return targetIn((JavacTask) alone.getTask(null, files, problem -> {}, options, null, files.getJavaFileObjects(file)), origin.text, origin.text, word);
        } finally {
            delete(patch);
        }
    }

    /** `text` is what the compiler reads, and `shown` is what is on screen. */
    private static Target targetIn(JavacTask task, String text, String shown, Word word) throws IOException {
        CompilationUnitTree tree = task.parse().iterator().next();
        try {
            task.analyze();
        } catch (OutOfMemoryError full) {
            throw full;
        } catch (RuntimeException | Error tooBroken) {
            // What was understood before that can be enough.
        }
        Trees trees = Trees.instance(task);
        Element element = new Clicked(tree, trees, task, text, word).element();
        if (element == null) return null;
        Place place = declaredIn(tree, trees, text, element);
        // What Lombok adds is not on screen.
        if (place != null && isAt(shown, place, element)) return new Target(moduleNameOf(element, task), "", List.of(), element, place);
        return targetOf(element, task);
    }

    private static boolean isAt(String text, Place place, Element element) {
        List<String> lines = text.lines().skip(place.line - 1).limit(1).toList();
        String name = nameOf(element);
        return !lines.isEmpty() && lines.get(0).startsWith(name, place.column - 1);
    }

    private static String nameOf(Element element) {
        return (element.getKind() == ElementKind.CONSTRUCTOR ? element.getEnclosingElement() : element).getSimpleName().toString();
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

    /** Finds what the clicked name stands for. */
    private static final class Clicked extends TreePathScanner<Void, Void> {
        private final CompilationUnitTree unit;
        private final Trees trees;
        private final JavacTask task;
        private final String text;
        private final Word word;
        private final SourcePositions positions;
        private final List<Element> found = new ArrayList<>();

        Clicked(CompilationUnitTree unit, Trees trees, JavacTask task, String text, Word word) {
            this.unit = unit;
            this.trees = trees;
            this.task = task;
            this.text = text;
            this.word = word;
            positions = trees.getSourcePositions();
        }

        Element element() {
            scan(new TreePath(unit), null);
            return found.isEmpty() ? null : found.get(0);
        }

        private boolean isHere(long start) {
            if (start < 0) return false;
            Place place = placeAt(unit, start);
            return place.line == word.line && (word.column == 0 || place.column == word.column);
        }

        /** `start` is where the name begins; `before` is what is in front of the dot. */
        private void look(CharSequence own, long start, Tree before) {
            if (!own.toString().equals(word.name) || !isHere(start)) return;
            Element element = meant(before);
            if (element == null) return;
            // Without a column, the one that was clicked goes first when the line has the name more than once.
            boolean isSame = before == null ? word.qualifier == null : word.qualifier != null && before.toString().replaceAll("\\(.*\\)$", "").endsWith(word.qualifier);
            found.add(isSame ? 0 : found.size(), element);
        }

        private Element meant(Tree before) {
            TreePath path = getCurrentPath();
            TreePath parent = path.getParentPath();
            if (parent != null && parent.getLeaf() instanceof ParameterizedTypeTree) parent = parent.getParentPath();
            // Behind "new" it is the constructor, when there is one.
            if (parent != null && parent.getLeaf() instanceof NewClassTree made && made.getClassBody() == null && isIn(made.getIdentifier(), path.getLeaf())) {
                Element constructor = trees.getElement(parent);
                if (isKnown(constructor) && constructor.getKind() == ElementKind.CONSTRUCTOR) return constructor;
            }
            Element element = trees.getElement(path);
            if (word.name.equals("super") && element instanceof VariableElement) return typeOf(element.asType());
            if (word.name.equals("this") && element instanceof VariableElement) return typeOf(element.asType());
            return isKnown(element) ? element : guessed(before);
        }

        private static boolean isIn(Tree type, Tree leaf) {
            return type == leaf || type instanceof ParameterizedTypeTree generic && generic.getType() == leaf;
        }

        private static boolean isKnown(Element element) {
            return element != null && !(element instanceof TypeElement && element.asType().getKind() == TypeKind.ERROR);
        }

        private Element typeOf(TypeMirror type) {
            if (type != null && type.getKind() == TypeKind.ARRAY) return typeOf(((ArrayType) type).getComponentType());
            Element element = type == null || type.getKind() == TypeKind.ERROR ? null : task.getTypes().asElement(type);
            return isKnown(element) ? element : null;
        }

        /** While code is written, what is in the brackets often fits nothing. Then the name and their number have to do. */
        private Element guessed(Tree before) {
            TreePath path = getCurrentPath();
            int count = path.getParentPath().getLeaf() instanceof MethodInvocationTree call && call.getMethodSelect() == path.getLeaf() ? call.getArguments().size() : -1;
            if (before != null) {
                TreePath object = new TreePath(path, before);
                Element type = typeOf(trees.getTypeMirror(object));
                return member(type == null ? trees.getElement(object) : type, count);
            }
            for (TreePath outer = path; outer != null; outer = outer.getParentPath()) {
                Element element = outer.getLeaf() instanceof ClassTree ? member(trees.getElement(outer), count) : null;
                if (element != null) return element;
            }
            return null;
        }

        private Element member(Element owner, int count) {
            if (!(owner instanceof TypeElement type) || !isKnown(owner)) return null;
            Element best = null;
            for (Element member : task.getElements().getAllMembers(type)) {
                if (!member.getSimpleName().contentEquals(word.name)) continue;
                if (count < 0) {
                    if (best == null || !(member instanceof ExecutableElement)) best = member;
                } else if (member instanceof ExecutableElement method) {
                    if (best == null || method.getParameters().size() == count) best = member;
                }
            }
            return best;
        }

        @Override
        public Void visitIdentifier(IdentifierTree tree, Void nothing) {
            look(tree.getName(), positions.getStartPosition(unit, tree), null);
            return super.visitIdentifier(tree, nothing);
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree tree, Void nothing) {
            look(tree.getIdentifier(), positions.getEndPosition(unit, tree) - tree.getIdentifier().length(), tree.getExpression());
            return super.visitMemberSelect(tree, nothing);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void nothing) {
            look(tree.getName(), positions.getEndPosition(unit, tree) - tree.getName().length(), tree.getQualifierExpression());
            return super.visitMemberReference(tree, nothing);
        }

        // ---------- the names of what is declared ----------

        private void declared(Tree tree, CharSequence name) {
            if (name.toString().equals(word.name) && isHere(startOf(unit, positions, text, tree, name))) add(trees.getElement(getCurrentPath()));
        }

        private void add(Element element) {
            if (isKnown(element)) found.add(element);
        }

        @Override
        public Void visitVariable(VariableTree tree, Void nothing) {
            declared(tree, tree.getName());
            if (word.name.matches("va[rl]") && word.column > 0) {
                // It stands for a type that is not written there. That of Lombok was replaced by the other one.
                int start = startOf(unit, positions, text, tree, tree.getName());
                int before = start < 0 ? -1 : text.substring(0, start).stripTrailing().length() - 3;
                Element element = before >= 0 && text.startsWith("var", before) && isHere(before) ? trees.getElement(getCurrentPath()) : null;
                if (element != null) add(typeOf(element.asType()));
            }
            return super.visitVariable(tree, nothing);
        }

        @Override
        public Void visitMethod(MethodTree tree, Void nothing) {
            Tree owner = getCurrentPath().getParentPath().getLeaf();
            declared(tree, tree.getReturnType() == null && owner instanceof ClassTree type ? type.getSimpleName() : tree.getName());
            return super.visitMethod(tree, nothing);
        }

        @Override
        public Void visitClass(ClassTree tree, Void nothing) {
            if (!tree.getSimpleName().isEmpty()) declared(tree, tree.getSimpleName());
            return super.visitClass(tree, nothing);
        }

        @Override
        public Void visitTypeParameter(TypeParameterTree tree, Void nothing) {
            declared(tree, tree.getName());
            return super.visitTypeParameter(tree, nothing);
        }
    }

    private static Place placeAt(CompilationUnitTree unit, long position) {
        var lines = unit.getLineMap();
        long line = lines.getLineNumber(position);
        return new Place((int) line, (int) (position - lines.getStartPosition(line)) + 1);
    }

    /** Where the name of a declaration begins: not the comment, the annotations or the type before it. */
    private static int startOf(CompilationUnitTree unit, SourcePositions positions, String text, Tree tree, CharSequence name) {
        long start = positions.getStartPosition(unit, tree);
        List<Tree> before = new ArrayList<>();
        if (tree instanceof MethodTree method) {
            before.add(method.getModifiers());
            before.addAll(method.getTypeParameters());
            before.add(method.getReturnType());
        }
        if (tree instanceof ClassTree type) before.add(type.getModifiers());
        if (tree instanceof VariableTree variable) {
            before.add(variable.getModifiers());
            before.add(variable.getType());
        }
        for (Tree item : before) if (item != null) start = Math.max(start, positions.getEndPosition(unit, item));
        var word = java.util.regex.Pattern.compile("(?<![\\w$])" + java.util.regex.Pattern.quote(name.toString()) + "(?![\\w$])").matcher(text);
        return start >= 0 && start <= text.length() && word.find((int) start) ? word.start() : (int) start;
    }

    /** Where this file declares it, or null. */
    private static Place declaredIn(CompilationUnitTree unit, Trees trees, String text, Element element) {
        Place[] found = {null};
        new TreePathScanner<Void, Void>() {
            @Override
            public Void scan(Tree tree, Void nothing) {
                return found[0] == null ? super.scan(tree, nothing) : null;
            }

            private void look(Tree tree) {
                if (trees.getElement(getCurrentPath()) != element) return;
                int start = startOf(unit, trees.getSourcePositions(), text, tree, nameOf(element));
                if (start >= 0) found[0] = placeAt(unit, start);
            }

            @Override
            public Void visitVariable(VariableTree tree, Void nothing) {
                look(tree);
                return super.visitVariable(tree, nothing);
            }

            @Override
            public Void visitMethod(MethodTree tree, Void nothing) {
                look(tree);
                return super.visitMethod(tree, nothing);
            }

            @Override
            public Void visitClass(ClassTree tree, Void nothing) {
                look(tree);
                return super.visitClass(tree, nothing);
            }

            @Override
            public Void visitTypeParameter(TypeParameterTree tree, Void nothing) {
                look(tree);
                return super.visitTypeParameter(tree, nothing);
            }
        }.scan(new TreePath(unit), null);
        return found[0];
    }

    private static String moduleNameOf(Element element, JavacTask task) {
        ModuleElement module = task.getElements().getModuleOf(element);
        return module == null || module.isUnnamed() ? "" : module.getQualifiedName().toString();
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
        return new Target(moduleNameOf(type, task), ((TypeElement) type).getQualifiedName().toString(), nested, member, null);
    }

    // ---------- where it is written ----------

    private static Place placeOf(String text, Target target) {
        List<String> path = new ArrayList<>(List.of(target.outer.substring(target.outer.lastIndexOf('.') + 1)));
        path.addAll(target.nested);
        try {
            JavacTask task = Compiler.parser(Compiler.inMemory(URI.create("string:///A.java"), text), List.of(), problem -> {});
            CompilationUnitTree unit = task.parse().iterator().next();
            var positions = Trees.instance(task).getSourcePositions();
            Place found = placeIn(unit, positions, text, path, target.member, false);
            // The builder of Lombok is in no file: what it sets are fields of the class around it.
            if (found == null && path.size() > 1 && path.get(path.size() - 1).matches(".*Builder(Impl)?")) {
                found = placeIn(unit, positions, text, path.subList(0, path.size() - 1), target.member, true);
            }
            if (found != null) return found;
        } catch (IOException closing) {
            // The line is known all the same.
        }
        return new Place(1, 1);
    }

    /** The class at least, or null when it is not there. */
    private static Place placeIn(CompilationUnitTree unit, SourcePositions positions, String text, List<String> path, Element wantedMember, boolean isBuilder) {
        int[] best = {0, -1};
        new TreeScanner<Void, List<String>>() {
            private void offer(Tree tree, CharSequence name, int score) {
                if (score <= best[1]) return;
                best[0] = Math.max(0, startOf(unit, positions, text, tree, name));
                best[1] = score;
            }

            @Override
            public Void visitClass(ClassTree tree, List<String> outer) {
                List<String> here = new ArrayList<>(outer);
                here.add(tree.getSimpleName().toString());
                if (here.equals(path)) {
                    offer(tree, tree.getSimpleName(), 0);
                    if (wantedMember != null) for (Tree item : tree.getMembers()) member(item, tree);
                }
                return super.visitClass(tree, here);
            }

            private void member(Tree item, ClassTree owner) {
                String wanted = wantedMember.getSimpleName().toString();
                boolean isMethod = wantedMember instanceof ExecutableElement;
                if (item instanceof VariableTree field) {
                    String name = field.getName().toString();
                    if (!isMethod && name.equals(wanted)) offer(item, name, 3);
                    // What Lombok or a record makes for a field is in no file.
                    else if (isMethod && Lombok.isFor(wanted, name)) offer(item, name, 2);
                    else if (isBuilder && name.equals(wanted + "s")) offer(item, name, 1);
                }
                if (!(item instanceof MethodTree method)) return;
                if (isBuilder) {
                    if (!Lombok.marksOf(method.getModifiers().getAnnotations()).containsKey("Builder")) return;
                    for (VariableTree part : method.getParameters()) if (part.getName().contentEquals(wanted)) offer(part, wanted, 2);
                    return;
                }
                if (!method.getName().contentEquals(wanted) || !(wantedMember instanceof ExecutableElement element)) return;
                var given = method.getParameters();
                var parameters = element.getParameters();
                int score = 3;
                if (given.size() == parameters.size()) {
                    score += 100;
                    for (int index = 0; index < given.size(); index++) {
                        if (simple(given.get(index).getType().toString()).equals(simple(parameters.get(index).asType().toString()))) score++;
                    }
                }
                offer(item, wanted.equals("<init>") ? owner.getSimpleName() : wanted, score);
            }
        }.scan(unit, List.of());
        return best[1] < 0 ? null : placeAt(unit, best[0]);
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

    /** The compiler has them open already, and knows what is in them. */
    private String jarWith(String outer, List<String> libraries) throws IOException {
        JavaFileObject found = compiler.files(libraries).getJavaFileForInput(StandardLocation.CLASS_PATH, outer, JavaFileObject.Kind.CLASS);
        String place = found == null ? "" : found.toUri().toString();
        // Such as jar:file:///a/b.jar!/c/D.class.
        return place.startsWith("jar:") ? Path.of(URI.create(place.substring(4, place.lastIndexOf("!/")))).toString() : null;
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
    private String lombokFor(String own) throws IOException, InterruptedException {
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

    /** Whether Maven need not be asked. */
    boolean isFresh(Project.Module module, boolean tests) throws IOException {
        if (module == null) return true;
        scope = tests ? "test" : "compile";
        List<String> known = Files.exists(listOf(module)) ? Files.readAllLines(listOf(module)) : List.of();
        if (known.isEmpty() || !known.get(0).equals(sum())) return false;
        // They can be deleted from ~/.m2.
        return known.size() < 2 || Stream.of(known.get(1).split(File.pathSeparator)).allMatch(path -> !path.endsWith(".jar") || Files.exists(Path.of(path)));
    }

    /** Asks Maven, which can take long and downloads what is missing. Returns why that failed, or null. */
    String ask(Project.Module module, boolean tests) throws IOException, InterruptedException {
        scope = tests ? "test" : "compile";
        Path failed = settings.folder("classpath").resolve(listOf(module).getFileName() + ".failed");
        String before = "";
        if (Files.exists(failed) && Files.getLastModifiedTime(failed).toInstant().isAfter(Instant.now().minus(Duration.ofMinutes(PAUSE)))) before = Files.readString(failed);
        online = !before.startsWith(sum() + "\n");
        askMaven(module);
        if (failure == null) return null;
        if (!online) return before.substring(before.indexOf('\n') + 1);
        Files.writeString(failed, sum() + "\n" + failure);
        return failure;
    }

    /** All that the code of a module can use, as far as it is known. The Lombok to check with comes first. */
    List<String> libraries(Project.Module module, boolean tests) throws IOException, InterruptedException {
        scope = tests ? "test" : "compile";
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
        if (Files.exists(listOf(module))) {
            List<String> known = Files.readAllLines(listOf(module));
            if (known.size() > 1) for (String library : known.get(1).split(File.pathSeparator)) if (!library.isBlank()) found.add(library);
        }
        String lombok = Syntax.lombokOf(List.copyOf(found));
        if (lombok == null) return List.copyOf(found);
        // Its annotations have to be those that it knows, so it comes before the one of the project.
        LinkedHashSet<String> all = new LinkedHashSet<>(List.of(lombokFor(lombok)));
        all.addAll(found);
        return List.copyOf(all);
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
