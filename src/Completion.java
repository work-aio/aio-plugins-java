import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ErroneousTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Scope;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.util.Elements;
import javax.tools.JavaFileObject;

/** How to go on with what is typed in a file. */
final class Completion {
    /** Stands at the cursor, so that the compiler sees a name there. */
    private static final String MARK = "aio$here";
    private static final int CLASSES = 100;
    private static final Pattern IMPORT = Pattern.compile("^[ \\t]*import[ \\t]+(static[ \\t]+)?([\\w.]*\\.)?$");
    private static final Pattern IMPORTED = Pattern.compile("(?m)^[ \\t]*import[ \\t]+(?!static\\b)([\\w.]+)[ \\t]*;");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^[ \\t]*package[ \\t]+[\\w.]+[ \\t]*;[^\\n]*");
    private static final List<String> KEYWORDS = List.of(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "continue", "default", "do", "double", "else", "enum",
        "extends", "false", "final", "finally", "float", "for", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
        "new", "null", "package", "private", "protected", "public", "record", "return", "short", "static", "super", "switch", "synchronized",
        "this", "throw", "throws", "transient", "true", "try", "var", "void", "volatile", "while", "yield");
    /** Written like the templates of the editor: `${name}` is a place to fill in, and `${}` the last one. */
    private static final Map<String, String[]> TEMPLATES = Map.ofEntries(
        Map.entry("sout", new String[] {"System.out.println()", "System.out.println(${});"}),
        Map.entry("psvm", new String[] {"main method", "public static void main(String[] args) {\n\t${}\n}"}),
        Map.entry("fori", new String[] {"for with an index", "for (int ${i} = 0; ${i} < ${count}; ${i}++) {\n\t${}\n}"}),
        Map.entry("iter", new String[] {"for each", "for (${var} ${item} : ${items}) {\n\t${}\n}"}),
        Map.entry("ifn", new String[] {"if null", "if (${value} == null) {\n\t${}\n}"}),
        Map.entry("inn", new String[] {"if not null", "if (${value} != null) {\n\t${}\n}"}),
        Map.entry("trycatch", new String[] {"try and catch", "try {\n\t${}\n} catch (${Exception} ${problem}) {\n\tthrow ${problem};\n}"}),
        Map.entry("switchcase", new String[] {"switch", "switch (${value}) {\n\tcase ${1}:\n\t\t${}\n\t\tbreak;\n\tdefault:\n\t\tbreak;\n}"}));

    private final String text;
    private final int start;
    private final int end;
    private final String typed;
    private final List<Object> items = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();
    private boolean more;

    Completion(String text, int offset) {
        this.text = text;
        int from = offset;
        while (from > 0 && Character.isJavaIdentifierPart(text.charAt(from - 1))) from--;
        int to = offset;
        while (to < text.length() && Character.isJavaIdentifierPart(text.charAt(to))) to++;
        start = from;
        end = to;
        typed = text.substring(from, offset);
    }

    /** `names` is the file with the classes of the libraries, or null while it is not there. */
    Map<String, Object> answer(Compiler compiler, URI file, List<String> libraries, List<Path> sources, List<String> options, String lombok, Path names, List<Names.Name> own) throws IOException {
        Matcher imported = IMPORT.matcher(text.substring(text.lastIndexOf('\n', start - 1) + 1, start));
        if (imported.find()) imports(imported.group(2) == null ? "" : imported.group(2).replaceFirst("\\.$", ""), names, own);
        else if (typed.isEmpty() || !Character.isDigit(typed.charAt(0))) code(compiler, file, libraries, sources, options, lombok, names, own);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("from", start);
        answer.put("items", items);
        answer.put("more", more);
        return answer;
    }

    // ---------- imports ----------

    private void imports(String folder, Path names, List<Names.Name> own) throws IOException {
        java.util.function.Consumer<Names.Name> take = name -> add(name.simple(), name.kind(), name.full(), null, null, 0);
        String start = folder.isEmpty() ? "" : folder + ".";
        for (Names.Name name : own) {
            if (name.folder().equals(folder)) take.accept(name);
            else if (name.folder().startsWith(start)) take.accept(new Names.Name(name.folder().substring(start.length()).split("\\.")[0], folder, "namespace"));
        }
        if (names != null) Names.below(names, folder, take);
    }

    // ---------- code ----------

    private void code(Compiler compiler, URI file, List<String> libraries, List<Path> sources, List<String> options, String lombok, Path names, List<Names.Name> own) throws IOException {
        String line = text.substring(text.lastIndexOf('\n', start - 1) + 1, start);
        int lineEnd = text.indexOf('\n', end);
        boolean isLast = text.substring(end, lineEnd < 0 ? text.length() : lineEnd).isBlank();
        String before = text.substring(0, start).stripTrailing();
        boolean isReference = before.endsWith("::");
        boolean isMember = isReference || before.endsWith(".") && !before.endsWith("..");
        boolean isAnnotation = before.endsWith("@");
        boolean isNew = before.matches("(?s).*\\bnew");
        // As the type of a variable it can stand among statements, and also right in a class.
        String mark = MARK + (!isLast ? "" : line.isBlank() && !isMember ? " aio;" : isAnnotation ? "" : ";");
        String code = withoutOthers(text.substring(0, start) + mark + text.substring(end));

        List<String> all = new ArrayList<>(options);
        all.addAll(List.of("-implicit:none", "-XDshould-stop.ifError=FLOW"));
        List<JavaFileObject> units = new ArrayList<>(List.of(Compiler.inMemory(file, code)));
        JavacTask task;
        CompilationUnitTree unit;
        try {
            task = compiler.task(libraries, sources, all, lombok, problem -> {}, units);
            unit = task.parse().iterator().next();
            task.analyze();
        } catch (RuntimeException | Error broken) {
            if (lombok == null || broken instanceof OutOfMemoryError) throw broken;
            // It does not know this version of Java. What it adds is missing then.
            lombok = null;
            task = compiler.task(libraries, sources, all, null, problem -> {}, units);
            unit = task.parse().iterator().next();
            task.analyze();
        }
        Trees trees = Trees.instance(task);
        TreePath here = find(unit);
        if (isMember) {
            if (here == null) return;
            List<JavaFileObject> others = lombok == null ? List.of() : codeOf(ownerOf(here), trees, unit);
            if (!others.isEmpty()) {
                // Lombok only looks at what is compiled itself, and not at classes that this needs.
                units.addAll(others);
                task = compiler.task(libraries, sources, all, lombok, problem -> {}, units);
                unit = task.parse().iterator().next();
                task.analyze();
                trees = Trees.instance(task);
                here = find(unit);
            }
            members(here, trees, task, isReference);
            return;
        }
        if (typed.isEmpty() && !isNew && !isAnnotation) return;
        String folder = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
        Set<String> inScope = new HashSet<>();
        if (here != null) scope(here, trees, task, isNew || isAnnotation, isAnnotation, inScope);
        if (!isNew && !isAnnotation) {
            for (String word : KEYWORDS) add(word, "keyword", null, null, null, 5);
            TEMPLATES.forEach((name, template) -> add(name, "snippet", template[0], template[1], null, 0));
        }
        if (typed.length() >= 2) classes(names, own, folder, isAnnotation, inScope, options.isEmpty() ? null : task.getElements());
        // With one more letter, or once the names are read, there are classes too.
        if (typed.length() < 2 || names == null) more = true;
    }

    /** What other methods do cannot matter here, so their code is taken out: that is most of the work. */
    private String withoutOthers(String code) throws IOException {
        JavacTask task = Compiler.parser(Compiler.inMemory(URI.create("string:///A.java"), code), List.of(), problem -> {});
        CompilationUnitTree unit = task.parse().iterator().next();
        var positions = Trees.instance(task).getSourcePositions();
        char[] letters = code.toCharArray();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethod(MethodTree method, Void nothing) {
                BlockTree body = method.getBody();
                if (body == null) return null;
                int from = (int) positions.getStartPosition(unit, body);
                int to = (int) positions.getEndPosition(unit, body);
                if (from < 0 || to < 0 || from <= start && start <= to) return super.visitMethod(method, nothing);
                for (int at = from + 1; at < to - 1; at++) if (letters[at] != '\n') letters[at] = ' ';
                return null;
            }
        }.scan(unit, null);
        return new String(letters);
    }

    private static TreePath find(CompilationUnitTree unit) {
        TreePath[] found = {null};
        new TreePathScanner<Void, Void>() {
            private void look(CharSequence name) {
                if (name.toString().equals(MARK)) found[0] = getCurrentPath();
            }

            @Override
            public Void visitIdentifier(IdentifierTree tree, Void nothing) {
                look(tree.getName());
                return super.visitIdentifier(tree, nothing);
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree tree, Void nothing) {
                look(tree.getIdentifier());
                return super.visitMemberSelect(tree, nothing);
            }

            @Override
            public Void visitMemberReference(MemberReferenceTree tree, Void nothing) {
                look(tree.getName());
                return super.visitMemberReference(tree, nothing);
            }

            @Override
            public Void visitErroneous(ErroneousTree tree, Void nothing) {
                return scan(tree.getErrorTrees(), nothing);
            }
        }.scan(new TreePath(unit), null);
        return found[0];
    }

    // ---------- after a dot ----------

    /** What is in front of the dot, or null. */
    private static TreePath ownerOf(TreePath here) {
        ExpressionTree owner = here.getLeaf() instanceof MemberSelectTree select ? select.getExpression() : here.getLeaf() instanceof MemberReferenceTree reference ? reference.getQualifierExpression() : null;
        return owner == null ? null : new TreePath(here, owner);
    }

    /** The files of the project that a class and those above it are written in, when they were read instead of compiled ones. */
    private static List<JavaFileObject> codeOf(TreePath owner, Trees trees, CompilationUnitTree unit) {
        List<JavaFileObject> found = new ArrayList<>();
        TypeMirror type = owner == null ? null : trees.getTypeMirror(owner);
        for (int depth = 0; type instanceof DeclaredType declared && depth < 10; depth++) {
            TypeElement element = (TypeElement) declared.asElement();
            TreePath path = trees.getPath(element);
            if (path != null && path.getCompilationUnit() != unit) found.add(path.getCompilationUnit().getSourceFile());
            type = element.getSuperclass();
        }
        return found;
    }

    private void members(TreePath here, Trees trees, JavacTask task, boolean isReference) {
        TreePath path = ownerOf(here);
        if (path == null) return;
        Element element = trees.getElement(path);
        Scope scope = trees.getScope(here);
        if (element instanceof PackageElement folder) {
            for (Element item : folder.getEnclosedElements()) if (item instanceof TypeElement type && trees.isAccessible(scope, type)) type(type, null, 0);
            return;
        }
        boolean isType = element instanceof TypeElement;
        TypeMirror type = trees.getTypeMirror(path);
        if (type == null) return;
        if (type instanceof ArrayType) {
            add("length", "property", "int", null, null, 20);
            // Only arrays let everybody call it.
            add("clone", "method", "(): " + simple(type), "clone()", null, 10);
            type = task.getElements().getTypeElement("java.lang.Object").asType();
        }
        while (type instanceof TypeVariable variable) type = variable.getUpperBound();
        List<? extends TypeMirror> types = type.getKind() == TypeKind.INTERSECTION ? task.getTypes().directSupertypes(type) : List.of(type);
        for (TypeMirror each : types) {
            if (!(each instanceof DeclaredType declared) || each.getKind() == TypeKind.ERROR) continue;
            for (Element member : task.getElements().getAllMembers((TypeElement) declared.asElement())) {
                boolean isStatic = member.getModifiers().contains(Modifier.STATIC);
                if (member instanceof TypeElement ? !isType : !isReference && isStatic != isType) continue;
                if (member.getKind() == ElementKind.CONSTRUCTOR || !trees.isAccessible(scope, member, declared)) continue;
                member(member, declared, task, isReference);
            }
        }
        if (isType && isReference) add("new", "keyword", null, null, null, 0);
        if (isType && !isReference) add("class", "keyword", null, null, null, 0);
    }

    private void member(Element member, DeclaredType owner, JavacTask task, boolean isPlain) {
        if (member instanceof TypeElement type) {
            type(type, null, -5);
            return;
        }
        boolean isOfAll = member.getEnclosingElement().toString().equals("java.lang.Object");
        TypeMirror type = member.asType();
        try {
            if (owner != null) type = task.getTypes().asMemberOf(owner, member);
        } catch (IllegalArgumentException other) {
            // As it is written then.
        }
        String name = member.getSimpleName().toString();
        if (member instanceof ExecutableElement method && type instanceof ExecutableType shape) method(name, method, shape, isPlain, isOfAll ? -20 : 10);
        else add(name, member.getKind() == ElementKind.ENUM_CONSTANT ? "enum" : "property", simple(type), null, null, 15);
    }

    private void method(String name, ExecutableElement method, ExecutableType shape, boolean isPlain, int boost) {
        List<String> parameters = new ArrayList<>();
        for (int index = 0; index < shape.getParameterTypes().size(); index++) {
            String type = simple(shape.getParameterTypes().get(index));
            boolean isLast = index == shape.getParameterTypes().size() - 1;
            if (isLast && method.isVarArgs()) type = type.replaceFirst("\\[]$", "...");
            String called = method.getParameters().get(index).getSimpleName().toString();
            // That is what the compiler calls it when nobody knows.
            parameters.add(called.matches("arg\\d+") ? type : type + " " + called);
        }
        String detail = "(" + String.join(", ", parameters) + "): " + simple(shape.getReturnType());
        // What is there already is not written twice.
        boolean hasCall = isPlain || end < text.length() && text.charAt(end) == '(';
        add(name, "method", detail, hasCall || name.contains("$") ? null : parameters.isEmpty() ? name + "()" : name + "(${})", null, boost);
    }

    /** `Map<String, List<T>>` without the packages and annotations. */
    private static String simple(TypeMirror type) {
        return type.toString().replaceAll("@[\\w.]+(\\([^)]*\\))? ?", "").replaceAll("\\b[a-z_][\\w]*\\.(?=[\\w])", "").replace(",", ", ").replaceAll(" {2,}", " ").replaceAll("capture#\\d+ of ", "");
    }

    // ---------- names ----------

    private void scope(TreePath here, Trees trees, JavacTask task, boolean onlyTypes, boolean isAnnotation, Set<String> inScope) {
        if (here.getParentPath() != null && here.getParentPath().getLeaf() instanceof AnnotationTree) onlyTypes = true;
        Set<TypeElement> classes = new HashSet<>();
        for (Scope scope = trees.getScope(here); scope != null; scope = scope.getEnclosingScope()) {
            for (Element element : scope.getLocalElements()) {
                String name = element.getSimpleName().toString();
                if (element instanceof TypeElement type) {
                    inScope.add(name);
                    if (isAnnotation ? type.getKind() == ElementKind.ANNOTATION_TYPE : true) if (Names.fits(name, typed)) type(type, null, 10);
                } else if (!onlyTypes && !name.equals("this") && !name.equals("super") && !name.equals("aio")) {
                    if (element instanceof ExecutableElement) member(element, null, task, false);
                    else add(name, "variable", simple(element.asType()), null, null, 40);
                }
            }
            TypeElement owner = scope.getEnclosingClass();
            if (owner == null || onlyTypes || !classes.add(owner)) continue;
            for (Element member : task.getElements().getAllMembers(owner)) {
                if (member.getKind() == ElementKind.CONSTRUCTOR || member.getSimpleName().contentEquals("aio") || !trees.isAccessible(scope, member, (DeclaredType) owner.asType())) continue;
                if (member instanceof TypeElement type) inScope.add(type.getSimpleName().toString());
                member(member, (DeclaredType) owner.asType(), task, false);
            }
        }
    }

    private void type(TypeElement type, Object edits, int boost) {
        String kind = switch (type.getKind()) {
            case INTERFACE -> "interface";
            case ENUM -> "enum";
            case ANNOTATION_TYPE -> "annotation";
            default -> "class";
        };
        add(type.getSimpleName().toString(), kind, type.getEnclosingElement().toString(), null, edits, boost);
    }

    /** Classes that can be used once they are imported. */
    private void classes(Path names, List<Names.Name> own, String folder, boolean isAnnotation, Set<String> inScope, Elements older) throws IOException {
        List<Names.Name> found = new ArrayList<>();
        for (Names.Name name : own) if (Names.fits(name.simple(), typed)) found.add(name);
        if (names != null) more = Names.find(names, typed, CLASSES, found::add);
        String imported = IMPORTED.matcher(text).results().map(result -> result.group(1)).collect(Collectors.joining("\n", "\n", "\n"));
        for (Names.Name name : found) {
            // The kind of a class of the project is not known.
            if (isAnnotation && !name.kind().equals("annotation") && !own.contains(name)) continue;
            boolean isKnown = name.folder().equals(folder) || name.folder().equals("java.lang") || name.folder().isEmpty() || imported.contains("\n" + name.full() + "\n");
            // Another class has this name here already.
            if (!isKnown && inScope.contains(name.simple())) continue;
            // The project is written for an older Java, which does not have all of these.
            if (older != null && name.folder().startsWith("java") && older.getTypeElement(name.full()) == null) continue;
            add(name.simple(), name.kind(), name.folder(), null, isKnown ? null : List.of(importOf(name.full())), isKnown ? 8 : -10);
        }
    }

    /** Where the line for a new import goes: in the order of the alphabet, as far as the others are. */
    private Map<String, Object> importOf(String name) {
        int at = -1;
        String line = "import " + name + ";\n";
        for (Matcher other = IMPORTED.matcher(text); other.find();) {
            if (other.group(1).compareTo(name) > 0) {
                at = other.start();
                break;
            }
            int next = text.indexOf('\n', other.end());
            at = next < 0 ? text.length() : next + 1;
        }
        if (at < 0) {
            Matcher own = PACKAGE.matcher(text);
            if (own.find()) {
                at = Math.min(text.length(), own.end() + 1);
                line = "\n" + line;
            } else {
                at = 0;
                line += "\n";
            }
        }
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("from", at);
        edit.put("insert", line);
        return edit;
    }

    private void add(String label, String kind, String detail, String template, Object edits, int boost) {
        if (label.contains(MARK) || !seen.add(label + "\n" + ("method".equals(kind) ? detail.substring(0, detail.indexOf("): ")) : "keyword".equals(kind) ? "" : detail))) return;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("label", label);
        item.put("kind", kind);
        if (detail != null && !detail.isEmpty()) item.put("detail", detail);
        if (template != null) item.put("template", template);
        if (edits != null) item.put("edits", edits);
        if (boost != 0) item.put("boost", boost);
        items.add(item);
    }
}
