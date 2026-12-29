import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.ErroneousTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.InstanceOfTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.Scope;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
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
    /** Those that can stand where nothing is done, but declared. */
    private static final Set<String> DECLARING = Set.of(
        "abstract", "boolean", "byte", "char", "class", "default", "double", "enum", "extends", "final", "float", "implements", "import", "int",
        "interface", "long", "native", "package", "private", "protected", "public", "record", "short", "static", "synchronized", "throws",
        "transient", "void", "volatile");
    /** Added for what has the type that is needed. */
    private static final int WANTED = 35;
    /** Classes that one name can mean, when it is not imported. */
    private static final int MEANT = 5;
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

    /**
     * What is known about a place in the code, without the word that is typed there. `isOpen` tells whether keywords and
     * classes are suggested too, and `older` has the classes of the Java of the project when that is not this one.
     */
    private record Place(List<Object> asked, long since, List<Map<String, Object>> items, Set<String> seen, List<Map<String, Object>> types, Map<String, String> inScope, String folder, Elements older, boolean isOpen, boolean isDeclaring) {}

    /** Most of the work is the same for each letter of a word, so the last place is kept. */
    static final class Memory {
        /** In milliseconds: other files can change meanwhile. */
        private static final long OLD = 10_000;

        private Place place;
        /** The files that Lombok had to see for the last answer about this one. */
        private URI file;
        private Set<Path> others = Set.of();
        /** The file with the classes of the libraries, and those in it with the first letter of the last word. */
        private Path names;
        private char first;
        private List<Names.Name> known = List.of();

        private List<Names.Name> known(Path names, char first) throws IOException {
            if (!names.equals(this.names) || first != this.first) known = Names.with(names, first);
            this.names = names;
            this.first = first;
            return known;
        }

        void clear() {
            names = null;
            known = List.of();
            place = null;
            file = null;
            others = Set.of();
        }
    }

    private final String text;
    private final int start;
    private final int end;
    private final String typed;
    private final List<Map<String, Object>> items = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();
    /** Classes that have a name here already. Only those that fit are suggested. */
    private final List<Map<String, Object>> types = new ArrayList<>();
    /** Their full names, by the short ones. */
    private final Map<String, String> inScope = new LinkedHashMap<>();
    /** The type that is needed here, or null. */
    private TypeMirror wanted;
    private String folder = "";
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
    Map<String, Object> answer(Compiler compiler, Memory memory, URI file, List<String> libraries, List<Path> sources, List<String> options, String lombok, Path names, List<Names.Name> own) throws IOException {
        Matcher imported = IMPORT.matcher(text.substring(text.lastIndexOf('\n', start - 1) + 1, start));
        if (isInText()) more = false;
        else if (imported.find()) {
            String from = imported.group(2) == null ? "" : imported.group(2).replaceFirst("\\.$", "");
            if (imported.group(1) == null || !statics(from, compiler, libraries, sources, options)) imports(from, names, own);
        } else if (typed.isEmpty() || !Character.isDigit(typed.charAt(0))) code(compiler, memory, file, libraries, sources, options, lombok, names, own);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("from", start);
        answer.put("items", items);
        answer.put("more", more);
        return answer;
    }

    /** Whether the cursor is in a comment or between quotes, where nothing is code. */
    private boolean isInText() {
        int at = 0;
        while (at < start) {
            int last;
            if (text.startsWith("//", at)) last = text.indexOf('\n', at);
            else if (text.startsWith("/*", at)) last = text.indexOf("*/", at + 2) < 0 ? -1 : text.indexOf("*/", at + 2) + 1;
            else if (text.startsWith("\"\"\"", at)) last = endOf("\"\"\"", at + 3);
            else if (text.charAt(at) == '"' || text.charAt(at) == '\'') last = endOf(text.substring(at, at + 1), at + 1);
            else last = at;
            if (last < 0 || last >= start) return true;
            at = last + 1;
        }
        return false;
    }

    /** The last letter of what ends with these quotes, or with the line when these are single ones. -1 when nothing ends it. */
    private int endOf(String quotes, int from) {
        for (int at = from; at < text.length(); at += text.charAt(at) == '\\' ? 2 : 1) {
            if (text.startsWith(quotes, at)) return at + quotes.length() - 1;
            if (quotes.length() == 1 && text.charAt(at) == '\n') return at;
        }
        return -1;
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

    /** What a class lends to others by "import static". False when there is no such class. */
    private boolean statics(String owner, Compiler compiler, List<String> libraries, List<Path> sources, List<String> options) throws IOException {
        if (owner.isEmpty()) return false;
        List<String> all = new ArrayList<>(options);
        all.add("-implicit:none");
        JavacTask task = compiler.task(libraries, sources, all, null, problem -> {}, List.of(Compiler.inMemory(URI.create("string:///A.java"), "")));
        task.analyze();
        TypeElement type = task.getElements().getTypeElement(owner);
        if (type == null) return false;
        Set<String> done = new HashSet<>();
        for (Element member : task.getElements().getAllMembers(type)) {
            // One line imports all methods of a name.
            if (!member.getModifiers().containsAll(Set.of(Modifier.STATIC, Modifier.PUBLIC)) || !done.add(member.getSimpleName().toString())) continue;
            member(member, null, task.getTypes(), true, null);
        }
        return true;
    }

    // ---------- code ----------

    private void code(Compiler compiler, Memory memory, URI file, List<String> libraries, List<Path> sources, List<String> options, String lombok, Path names, List<Names.Name> own) throws IOException {
        String before = text.substring(0, start).stripTrailing();
        boolean isMember = before.endsWith("::") || before.endsWith(".") && !before.endsWith("..");
        boolean isAnnotation = before.endsWith("@");
        boolean isNew = before.endsWith("new") && (before.length() == 3 || !Character.isJavaIdentifierPart(before.charAt(before.length() - 4)));
        if (typed.isEmpty() && !isMember && !isNew && !isAnnotation) return;

        List<Object> asked = java.util.Arrays.asList(file, text.substring(0, start), text.substring(end), libraries, options, lombok, names);
        Place place = memory.place;
        if (place != null && place.asked.equals(asked) && System.currentTimeMillis() - place.since < Memory.OLD) {
            items.addAll(place.items);
            seen.addAll(place.seen);
            types.addAll(place.types);
            inScope.putAll(place.inScope);
            folder = place.folder;
        } else {
            // The one before is of no use, and what it holds is large.
            memory.place = null;
            place = look(asked, compiler, memory, file, libraries, sources, options, lombok, names, own, before, isMember, isNew, isAnnotation);
            if (!more) memory.place = place;
        }
        if (!place.isOpen) return;
        for (Map<String, Object> type : types) if (Names.fits((String) type.get("label"), typed)) add(type);
        if (!isNew && !isAnnotation) {
            for (String word : KEYWORDS) if (!place.isDeclaring || DECLARING.contains(word)) add(word, "keyword", null, null, null, 5);
            for (var template : TEMPLATES.entrySet()) {
                // Only this one is no statement.
                if (place.isDeclaring == template.getKey().equals("psvm")) add(template.getKey(), "snippet", template.getValue()[0], template.getValue()[1], null, 0);
            }
        }
        if (typed.length() >= 2) classes(memory, names, own, isAnnotation, place.older);
        // With one more letter, or once the names are read, there are classes too.
        if (typed.length() < 2 || names == null) more = true;
    }

    private Place look(List<Object> asked, Compiler compiler, Memory memory, URI file, List<String> libraries, List<Path> sources, List<String> options, String lombok, Path names, List<Names.Name> own, String before, boolean isMember, boolean isNew, boolean isAnnotation) throws IOException {
        String line = text.substring(text.lastIndexOf('\n', start - 1) + 1, start);
        int lineEnd = text.indexOf('\n', end);
        boolean isLast = text.substring(end, lineEnd < 0 ? text.length() : lineEnd).isBlank();
        // As the type of a variable it can stand among statements, and also right in a class.
        String mark = MARK + (!isLast ? "" : line.isBlank() && !isMember ? " aio;" : isAnnotation ? "" : ";");
        String code = withoutOthers(text.substring(0, start) + mark + text.substring(end));

        List<String> all = new ArrayList<>(options);
        all.addAll(List.of("-implicit:none", "-XDshould-stop.ifError=FLOW"));
        // Lombok only looks at what is compiled itself, and not at classes that this needs.
        Set<Path> others = isMember && lombok != null && file.equals(memory.file) ? memory.others : Set.of();
        JavacTask task;
        CompilationUnitTree unit;
        try {
            task = compiler.task(libraries, sources, all, lombok, problem -> {}, units(file, code, others));
            unit = task.parse().iterator().next();
            task.analyze();
        } catch (RuntimeException | Error broken) {
            if (lombok == null || broken instanceof OutOfMemoryError) throw broken;
            // It does not know this version of Java. What it adds is missing then.
            lombok = null;
            task = compiler.task(libraries, sources, all, null, problem -> {}, units(file, code, Set.of()));
            unit = task.parse().iterator().next();
            task.analyze();
        }
        Trees trees = Trees.instance(task);
        TreePath here = find(unit);
        if (unit.getPackageName() != null) folder = unit.getPackageName().toString();
        boolean isOpen = !isMember;
        boolean isDeclaring = isDeclaring(here);
        if (isMember && here != null) {
            Set<Path> needed = new LinkedHashSet<>();
            TreePath owner = lombok == null ? null : ownerOf(here);
            if (owner != null) {
                codeOf(trees.getTypeMirror(owner), trees, unit, needed);
                codeOf(castAt(here, owner, trees), trees, unit, needed);
            }
            if (!others.containsAll(needed)) {
                task = compiler.task(libraries, sources, all, lombok, problem -> {}, units(file, code, needed));
                unit = task.parse().iterator().next();
                task.analyze();
                trees = Trees.instance(task);
                here = find(unit);
            }
            memory.file = file;
            memory.others = needed;
            if (here != null) {
                wanted = wantedAt(here, trees, task);
                members(here, trees, task, before.endsWith("::"), sources, names, own);
            }
        } else if (here != null) {
            TypeMirror chosen = isNew || isAnnotation ? null : switchedAt(here, trees);
            if (chosen != null) {
                constants(chosen, task, false);
                isOpen = false;
            } else {
                boolean isValue = !isNew && !isAnnotation && !isDeclaring;
                if (isValue) wanted = wantedAt(here, trees, task);
                scope(here, trees, task, !isValue, isAnnotation);
                if (isValue && wanted != null) constants(wanted, task, true);
                if (isDeclaring && line.isBlank()) overrides(here, trees, task);
            }
        }
        // The project can be written for an older Java, which does not have all classes.
        return new Place(asked, System.currentTimeMillis(), List.copyOf(items), Set.copyOf(seen), List.copyOf(types), Map.copyOf(inScope), folder, options.isEmpty() ? null : task.getElements(), isOpen, isDeclaring);
    }

    private static List<JavaFileObject> units(URI file, String code, Set<Path> others) throws IOException {
        List<JavaFileObject> units = new ArrayList<>(List.of(Compiler.inMemory(file, code)));
        for (Path other : others) if (java.nio.file.Files.exists(other)) units.add(Compiler.inMemory(other.toUri(), Syntax.read(other)));
        return units;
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

    // ---------- what belongs here ----------

    /** Whether something is declared here, such as a field or the type of a parameter, so that no statement can stand here. */
    private static boolean isDeclaring(TreePath here) {
        if (here == null) return false;
        Tree below = here.getLeaf();
        for (TreePath path = here.getParentPath(); path != null; path = path.getParentPath()) {
            Tree tree = path.getLeaf();
            // In code that is not understood, anything can be meant.
            if (tree instanceof BlockTree || tree instanceof LambdaExpressionTree || tree instanceof CaseTree || tree instanceof AnnotationTree || tree instanceof ErroneousTree) return false;
            if (tree instanceof VariableTree variable && variable.getInitializer() == below) return false;
            if (tree instanceof MethodTree method) return method.getDefaultValue() != below;
            if (tree instanceof ClassTree || tree instanceof CompilationUnitTree) return true;
            below = tree;
        }
        return false;
    }

    /** The enum whose values are told apart, when this is behind "case". Else null. */
    private static TypeMirror switchedAt(TreePath here, Trees trees) {
        TreePath path = here.getParentPath();
        while (path != null && !(path.getLeaf() instanceof CaseTree) && path.getLeaf().getKind().name().endsWith("CASE_LABEL")) path = path.getParentPath();
        if (path == null || !(path.getLeaf() instanceof CaseTree one) || !one.getExpressions().contains(here.getLeaf())) return null;
        TreePath whole = path.getParentPath();
        Tree value = whole.getLeaf() instanceof SwitchTree old ? old.getExpression() : ((SwitchExpressionTree) whole.getLeaf()).getExpression();
        TypeMirror type = trees.getTypeMirror(new TreePath(whole, value));
        return isEnum(type) ? type : null;
    }

    private static boolean isEnum(TypeMirror type) {
        return type instanceof DeclaredType declared && declared.asElement().getKind() == ElementKind.ENUM;
    }

    /** The type that a value has to have here, or null when that is not known or anything will do. */
    private static TypeMirror wantedAt(TreePath here, Trees trees, JavacTask task) {
        TreePath path = here.getParentPath();
        Tree leaf = here.getLeaf();
        TypeMirror found = null;
        if (path.getLeaf() instanceof VariableTree variable && variable.getInitializer() == leaf && variable.getType() != null) found = trees.getTypeMirror(new TreePath(path, variable.getType()));
        else if (path.getLeaf() instanceof AssignmentTree change && change.getExpression() == leaf) found = trees.getTypeMirror(new TreePath(path, change.getVariable()));
        else if (path.getLeaf() instanceof ReturnTree) {
            while (path != null && !(path.getLeaf() instanceof MethodTree) && !(path.getLeaf() instanceof LambdaExpressionTree)) path = path.getParentPath();
            if (path != null && path.getLeaf() instanceof MethodTree method && method.getReturnType() != null) found = trees.getTypeMirror(new TreePath(path, method.getReturnType()));
        } else if (path.getLeaf() instanceof MethodInvocationTree call) {
            found = parameterAt(call.getArguments().indexOf(leaf), trees.getElement(new TreePath(path, call.getMethodSelect())));
        } else if (path.getLeaf() instanceof NewClassTree made) {
            found = parameterAt(made.getArguments().indexOf(leaf), trees.getElement(path));
        } else if (path.getLeaf() instanceof BinaryTree both) {
            Tree other = both.getLeftOperand() == leaf ? both.getRightOperand() : both.getLeftOperand();
            if (both.getKind() == Tree.Kind.EQUAL_TO || both.getKind() == Tree.Kind.NOT_EQUAL_TO) found = trees.getTypeMirror(new TreePath(path, other));
            if (both.getKind() == Tree.Kind.CONDITIONAL_AND || both.getKind() == Tree.Kind.CONDITIONAL_OR) found = task.getTypes().getPrimitiveType(TypeKind.BOOLEAN);
        } else if (path.getLeaf().getKind() == Tree.Kind.LOGICAL_COMPLEMENT || path.getLeaf() instanceof ParenthesizedTree && isCondition(path.getParentPath().getLeaf())) {
            found = task.getTypes().getPrimitiveType(TypeKind.BOOLEAN);
        }
        boolean isKnown = found != null && (found.getKind().isPrimitive() || found instanceof ArrayType || found.getKind() == TypeKind.DECLARED && !isObject(((DeclaredType) found).asElement()));
        return isKnown ? found : null;
    }

    private static boolean isCondition(Tree tree) {
        return tree instanceof IfTree || tree instanceof WhileLoopTree || tree instanceof DoWhileLoopTree;
    }

    private static TypeMirror parameterAt(int index, Element called) {
        return index >= 0 && called instanceof ExecutableElement method && index < method.getParameters().size() ? method.getParameters().get(index).asType() : null;
    }

    private static boolean isObject(Element type) {
        return type.toString().equals("java.lang.Object");
    }

    private int boostOf(TypeMirror type, Types types) {
        if (wanted == null || !(type.getKind().isPrimitive() || type instanceof ArrayType || type.getKind() == TypeKind.DECLARED)) return 0;
        return types.isAssignable(type, wanted) ? WANTED : 0;
    }

    /** The values of an enum, with its name in front or without. */
    private void constants(TypeMirror type, JavacTask task, boolean isNamed) {
        if (!isEnum(type)) return;
        TypeElement element = (TypeElement) ((DeclaredType) type).asElement();
        String full = element.getQualifiedName().toString();
        Element outer = element;
        while (outer.getEnclosingElement() instanceof TypeElement next) outer = next;
        String known = inScope.get(outer.getSimpleName().toString());
        boolean isHere = outer.toString().equals(known) || isKnown(outer.toString(), task.getElements().getPackageOf(outer).getQualifiedName().toString());
        // Another class can have the short name here already.
        String name = !isHere && known != null ? full : full.substring(outer.toString().length() - outer.getSimpleName().length());
        Object edits = isNamed && !isHere && known == null ? importsOf(List.of(outer.toString())) : null;
        for (Element constant : element.getEnclosedElements()) {
            if (constant.getKind() != ElementKind.ENUM_CONSTANT) continue;
            String label = constant.getSimpleName().toString();
            add(label, "enum", simple(type), isNamed && !label.contains("$") ? name + "." + label : null, edits, 50);
        }
    }

    /** Methods from above that a class can have too. They are written with their brackets and what they call. */
    private void overrides(TreePath here, Trees trees, JavacTask task) {
        TreePath path = here.getParentPath();
        if (!(path.getLeaf() instanceof VariableTree) || !(path.getParentPath().getLeaf() instanceof ClassTree)) return;
        if (!(trees.getElement(path.getParentPath()) instanceof TypeElement owner) || !(owner.asType() instanceof DeclaredType type)) return;
        if (owner.getKind().isInterface()) return;
        Scope scope = trees.getScope(here);
        for (Element member : task.getElements().getAllMembers(owner)) {
            Set<Modifier> modifiers = member.getModifiers();
            if (!(member instanceof ExecutableElement method) || member.getKind() != ElementKind.METHOD || member.getEnclosingElement().equals(owner)) continue;
            if (modifiers.contains(Modifier.FINAL) || modifiers.contains(Modifier.STATIC) || modifiers.contains(Modifier.PRIVATE) || !trees.isAccessible(scope, member, type)) continue;
            String name = method.getSimpleName().toString();
            ExecutableType shape = (ExecutableType) task.getTypes().asMemberOf(type, method);
            if (!shape.getTypeVariables().isEmpty() || name.contains("$")) continue;
            List<String> parameters = parametersOf(method, shape, true);
            String result = simple(shape.getReturnType());
            // Only a class can be called with "super" alone.
            boolean hasCode = !modifiers.contains(Modifier.ABSTRACT) && member.getEnclosingElement().getKind() == ElementKind.CLASS;
            String called = "super." + name + "(" + String.join(", ", method.getParameters().stream().map(each -> each.getSimpleName().toString()).toList()) + ");";
            String body = !hasCode ? "${}" : (shape.getReturnType().getKind() == TypeKind.VOID ? "" : "return ") + called + "${}";
            // It has to say so when what it calls does.
            List<? extends TypeMirror> problems = hasCode ? shape.getThrownTypes() : List.of();
            String thrown = String.join(", ", problems.stream().map(Completion::simple).toList());
            String access = modifiers.contains(Modifier.PUBLIC) ? "public " : modifiers.contains(Modifier.PROTECTED) ? "protected " : "";
            String template = "@Override\n" + access + result + " " + name + "(" + String.join(", ", parameters) + ")" + (thrown.isEmpty() ? "" : " throws " + thrown) + " {\n\t" + body + "\n}";
            Set<String> missing = new TreeSet<>();
            for (TypeMirror each : shape.getParameterTypes()) missing(each, task, missing);
            for (TypeMirror each : problems) missing(each, task, missing);
            missing(shape.getReturnType(), task, missing);
            add(name, "method", "(" + String.join(", ", parametersOf(method, shape, false)) + "): " + result, template, missing.isEmpty() ? null : importsOf(missing), hasCode ? 10 : 30);
        }
    }

    /** Adds the classes in a type that have to be imported. */
    private void missing(TypeMirror type, JavacTask task, Set<String> found) {
        if (type instanceof ArrayType array) missing(array.getComponentType(), task, found);
        if (type instanceof WildcardType any) {
            if (any.getExtendsBound() != null) missing(any.getExtendsBound(), task, found);
            if (any.getSuperBound() != null) missing(any.getSuperBound(), task, found);
        }
        if (!(type instanceof DeclaredType declared) || type.getKind() == TypeKind.ERROR) return;
        String full = ((TypeElement) declared.asElement()).getQualifiedName().toString();
        if (!full.equals(inScope.get(declared.asElement().getSimpleName().toString())) && !isKnown(full, task.getElements().getPackageOf(declared.asElement()).getQualifiedName().toString())) found.add(full);
        for (TypeMirror argument : declared.getTypeArguments()) missing(argument, task, found);
    }

    // ---------- after a dot ----------

    /** What is in front of the dot, or null. */
    private static TreePath ownerOf(TreePath here) {
        ExpressionTree owner = here.getLeaf() instanceof MemberSelectTree select ? select.getExpression() : here.getLeaf() instanceof MemberReferenceTree reference ? reference.getQualifierExpression() : null;
        return owner == null ? null : new TreePath(here, owner);
    }

    /** Adds the files of the project that a class and those above it are written in, when they were read instead of compiled ones. */
    private static void codeOf(TypeMirror type, Trees trees, CompilationUnitTree unit, Set<Path> found) {
        for (int depth = 0; type instanceof DeclaredType declared && depth < 10; depth++) {
            TypeElement element = (TypeElement) declared.asElement();
            TreePath path = trees.getPath(element);
            if (path != null && path.getCompilationUnit() != unit) found.add(Path.of(path.getCompilationUnit().getSourceFile().toUri()));
            type = element.getSuperclass();
        }
    }

    private void members(TreePath here, Trees trees, JavacTask task, boolean isReference, List<Path> sources, Path names, List<Names.Name> own) throws IOException {
        TreePath path = ownerOf(here);
        if (path == null) return;
        Element element = trees.getElement(path);
        Scope scope = trees.getScope(here);
        if (element instanceof PackageElement folder && !folder.getEnclosedElements().isEmpty()) {
            for (Element item : folder.getEnclosedElements()) if (item instanceof TypeElement type && trees.isAccessible(scope, type)) add(typeItem(type, 0));
            return;
        }
        boolean isType = element instanceof TypeElement;
        TypeMirror type = trees.getTypeMirror(path);
        if (path.getLeaf() instanceof IdentifierTree name && (type == null || type.getKind() == TypeKind.ERROR || type.getKind() == TypeKind.PACKAGE)) {
            notImported(name.getName().toString(), scope, trees, task, isReference, sources, names, own);
            return;
        }
        if (type == null) return;
        TypeMirror cast = isReference ? null : castAt(here, path, trees);
        if (type instanceof ArrayType) {
            add("length", "property", "int", null, null, 20);
            // Only arrays let everybody call it.
            add("clone", "method", "(): " + simple(type), "clone()", null, 10);
            type = task.getElements().getTypeElement("java.lang.Object").asType();
        }
        while (type instanceof TypeVariable variable) type = variable.getUpperBound();
        List<? extends TypeMirror> types = type.getKind() == TypeKind.INTERSECTION ? task.getTypes().directSupertypes(type) : List.of(type);
        for (TypeMirror each : types) membersOf(each, scope, trees, task, isType, isReference, null);
        if (isType && isReference) add("new", "keyword", null, null, null, 0);
        if (isType && !isReference) add("class", "keyword", null, null, null, 0);
        if (cast == null) return;
        // Those that are there without it were added already.
        int from = (int) trees.getSourcePositions().getStartPosition(path.getCompilationUnit(), path.getLeaf());
        List<Object> edits = List.of(insert(from, "((" + simple(cast) + ") "), insert(from + path.getLeaf().toString().length(), ")"));
        membersOf(cast, scope, trees, task, false, false, edits);
    }

    private void membersOf(TypeMirror type, Scope scope, Trees trees, JavacTask task, boolean isType, boolean isReference, Object edits) {
        if (!(type instanceof DeclaredType declared) || type.getKind() == TypeKind.ERROR) return;
        for (Element member : task.getElements().getAllMembers((TypeElement) declared.asElement())) {
            boolean isStatic = member.getModifiers().contains(Modifier.STATIC);
            if (member instanceof TypeElement ? !isType : !isReference && isStatic != isType) continue;
            if (member.getKind() == ElementKind.CONSTRUCTOR || !trees.isAccessible(scope, member, declared)) continue;
            member(member, declared, task.getTypes(), isReference, edits);
        }
    }

    /** What a class has that is only imported when something of it is chosen. */
    private void notImported(String name, Scope scope, Trees trees, JavacTask task, boolean isReference, List<Path> sources, Path names, List<Names.Name> own) throws IOException {
        List<Names.Name> meant = new ArrayList<>(own.stream().filter(each -> each.simple().equals(name)).toList());
        if (names == null) more = true;
        else meant.addAll(Names.called(names, name));
        List<TypeElement> found = meant.stream().map(each -> task.getElements().getTypeElement(each.full())).filter(java.util.Objects::nonNull).distinct().toList();
        if (found.size() > MEANT) found = mostUsed(found, sources);
        for (TypeElement type : found) {
            int before = items.size();
            // The same method in another one is not the same.
            seen.clear();
            membersOf(type.asType(), scope, trees, task, true, isReference, importsOf(List.of(type.getQualifiedName().toString())));
            if (found.size() == 1) continue;
            // They have to be told apart.
            for (Map<String, Object> item : items.subList(before, items.size())) item.merge("detail", type.getEnclosingElement().toString(), (detail, folder) -> detail + " · " + folder);
        }
    }

    /** Those that the project imports most. */
    private static List<TypeElement> mostUsed(List<TypeElement> types, List<Path> sources) throws IOException {
        Map<TypeElement, Integer> uses = new LinkedHashMap<>();
        for (TypeElement type : types) uses.put(type, 0);
        for (Path root : sources) {
            for (Path file : Project.codeIn(root)) {
                String code = Syntax.read(file);
                for (TypeElement type : types) if (code.contains("import " + type.getQualifiedName() + ";")) uses.merge(type, 1, Integer::sum);
            }
        }
        return types.stream().sorted(Comparator.comparing(type -> -uses.get(type))).limit(MEANT).toList();
    }

    /** What a variable is known to be by "if (x instanceof Y)" around this place, or null. */
    private static TypeMirror castAt(TreePath here, TreePath owner, Trees trees) {
        if (!(owner.getLeaf() instanceof IdentifierTree name)) return null;
        Tree below = here.getLeaf();
        for (TreePath path = here.getParentPath(); path != null && !(path.getLeaf() instanceof MethodTree); path = path.getParentPath()) {
            Tree tree = path.getLeaf();
            Tree condition = tree instanceof IfTree one && one.getThenStatement() == below ? one.getCondition()
                : tree instanceof ConditionalExpressionTree choice && choice.getTrueExpression() == below ? choice.getCondition()
                : tree instanceof BinaryTree both && both.getKind() == Tree.Kind.CONDITIONAL_AND && both.getRightOperand() == below ? both.getLeftOperand() : null;
            InstanceOfTree test = condition == null ? null : testOf(condition, name.getName().toString());
            if (test != null) return trees.getTypeMirror(new TreePath(path, test.getType()));
            below = tree;
        }
        return null;
    }

    private static InstanceOfTree testOf(Tree condition, String name) {
        if (condition instanceof ParenthesizedTree brackets) return testOf(brackets.getExpression(), name);
        if (condition instanceof BinaryTree both && both.getKind() == Tree.Kind.CONDITIONAL_AND) {
            InstanceOfTree left = testOf(both.getLeftOperand(), name);
            return left != null ? left : testOf(both.getRightOperand(), name);
        }
        // With a name for it, that one is meant to be used.
        return condition instanceof InstanceOfTree test && test.getPattern() == null && test.getExpression().toString().equals(name) ? test : null;
    }

    private void member(Element member, DeclaredType owner, Types types, boolean isPlain, Object edits) {
        if (member instanceof TypeElement type) {
            add(typeItem(type, -5));
            return;
        }
        boolean isOfAll = isObject(member.getEnclosingElement());
        TypeMirror type = member.asType();
        try {
            if (owner != null) type = types.asMemberOf(owner, member);
        } catch (IllegalArgumentException other) {
            // As it is written then.
        }
        String name = member.getSimpleName().toString();
        if (member instanceof ExecutableElement method && type instanceof ExecutableType shape) method(name, method, shape, isPlain, edits, (isOfAll ? -20 : 10) + boostOf(shape.getReturnType(), types));
        else add(name, member.getKind() == ElementKind.ENUM_CONSTANT ? "enum" : "property", simple(type), null, edits, 15 + boostOf(type, types));
    }

    private void method(String name, ExecutableElement method, ExecutableType shape, boolean isPlain, Object edits, int boost) {
        List<String> parameters = parametersOf(method, shape, false);
        String detail = "(" + String.join(", ", parameters) + "): " + simple(shape.getReturnType());
        // What is there already is not written twice.
        boolean hasCall = isPlain || end < text.length() && text.charAt(end) == '(';
        add(name, "method", detail, hasCall || name.contains("$") ? null : parameters.isEmpty() ? name + "()" : name + "(${})", edits, boost);
    }

    private static List<String> parametersOf(ExecutableElement method, ExecutableType shape, boolean isNamed) {
        List<String> parameters = new ArrayList<>();
        for (int index = 0; index < shape.getParameterTypes().size(); index++) {
            String type = simple(shape.getParameterTypes().get(index));
            boolean isLast = index == shape.getParameterTypes().size() - 1;
            if (isLast && method.isVarArgs()) type = type.replaceFirst("\\[]$", "...");
            String called = method.getParameters().get(index).getSimpleName().toString();
            // That is what the compiler calls it when nobody knows.
            parameters.add(!isNamed && called.matches("arg\\d+") ? type : type + " " + called);
        }
        return parameters;
    }

    /** `Map<String, List<T>>` without the packages and annotations. */
    private static String simple(TypeMirror type) {
        return type.toString().replaceAll("@[\\w.]+(\\([^)]*\\))? ?", "").replaceAll("\\b[a-z_][\\w]*\\.(?=[\\w])", "").replace(",", ", ").replaceAll(" {2,}", " ").replaceAll("capture#\\d+ of ", "");
    }

    // ---------- names ----------

    private void scope(TreePath here, Trees trees, JavacTask task, boolean onlyTypes, boolean isAnnotation) {
        if (here.getParentPath() != null && here.getParentPath().getLeaf() instanceof AnnotationTree) onlyTypes = true;
        String unset = unsetAt(here);
        Set<TypeElement> classes = new HashSet<>();
        for (Scope scope = trees.getScope(here); scope != null; scope = scope.getEnclosingScope()) {
            for (Element element : scope.getLocalElements()) {
                String name = element.getSimpleName().toString();
                if (name.isEmpty()) continue;
                if (element instanceof TypeElement type) {
                    inScope.putIfAbsent(name, type.getQualifiedName().toString());
                    if (!isAnnotation || type.getKind() == ElementKind.ANNOTATION_TYPE) types.add(typeItem(type, 10));
                } else if (!onlyTypes && !name.equals("this") && !name.equals("super") && !name.equals("aio")) {
                    if (element instanceof ExecutableElement) member(element, null, task.getTypes(), false, null);
                    else if (!name.equals(unset) || element.getKind() != ElementKind.LOCAL_VARIABLE) add(name, "variable", simple(element.asType()), null, null, 40 + boostOf(element.asType(), task.getTypes()));
                }
            }
            TypeElement owner = scope.getEnclosingClass();
            if (owner == null || !classes.add(owner)) continue;
            for (Element member : task.getElements().getAllMembers(owner)) {
                if (member.getKind() == ElementKind.CONSTRUCTOR || member.getSimpleName().contentEquals("aio") || !trees.isAccessible(scope, member, (DeclaredType) owner.asType())) continue;
                if (member instanceof TypeElement type) inScope.putIfAbsent(type.getSimpleName().toString(), type.getQualifiedName().toString());
                else if (onlyTypes) continue;
                member(member, (DeclaredType) owner.asType(), task.getTypes(), false, null);
            }
        }
    }

    /** The variable that gets its first value here, and cannot be used for that. */
    private static String unsetAt(TreePath here) {
        Tree below = here.getLeaf();
        for (TreePath path = here.getParentPath(); path != null; path = path.getParentPath()) {
            if (path.getLeaf() instanceof VariableTree variable && variable.getInitializer() == below) return variable.getName().toString();
            below = path.getLeaf();
        }
        return null;
    }

    private Map<String, Object> typeItem(TypeElement type, int boost) {
        String kind = switch (type.getKind()) {
            case INTERFACE -> "interface";
            case ENUM -> "enum";
            case ANNOTATION_TYPE -> "annotation";
            default -> "class";
        };
        return item(type.getSimpleName().toString(), kind, type.getEnclosingElement().toString(), null, null, boost);
    }

    /** Classes that can be used once they are imported. */
    private void classes(Memory memory, Path names, List<Names.Name> own, boolean isAnnotation, Elements older) throws IOException {
        List<Names.Name> found = new ArrayList<>();
        for (Names.Name name : own) if (Names.fits(name.simple(), typed)) found.add(name);
        if (names != null) more = Names.find(memory.known(names, typed.charAt(0)), typed, CLASSES, found::add);
        for (Names.Name name : found) {
            // The kind of a class of the project is not known.
            if (isAnnotation && !name.kind().equals("annotation") && !own.contains(name)) continue;
            boolean isKnown = isKnown(name.full(), name.folder());
            // Another class has this name here already.
            if (!isKnown && inScope.containsKey(name.simple())) continue;
            // The project is written for an older Java, which does not have all of these.
            if (older != null && name.folder().startsWith("java") && older.getTypeElement(name.full()) == null) continue;
            add(name.simple(), name.kind(), name.folder(), null, isKnown ? null : importsOf(List.of(name.full())), isKnown ? 8 : name.isNested() ? -15 : -10);
        }
    }

    // ---------- lines with "import" ----------

    /** Whether a class can be used by its short name. */
    private boolean isKnown(String full, String of) {
        if (of.equals(folder) || of.equals("java.lang") || of.isEmpty()) return true;
        return IMPORTED.matcher(text).results().anyMatch(result -> result.group(1).equals(full));
    }

    private List<Object> importsOf(Collection<String> names) {
        if (IMPORTED.matcher(text).find()) return names.stream().map(this::importOf).toList();
        String lines = names.stream().map(name -> "import " + name + ";\n").collect(Collectors.joining());
        Matcher own = PACKAGE.matcher(text);
        return List.of(own.find() ? insert(Math.min(text.length(), own.end() + 1), "\n" + lines) : insert(0, lines + "\n"));
    }

    /** Where the line for a new import goes: in the order of the alphabet, as far as the others are. */
    private Object importOf(String name) {
        int at = 0;
        for (Matcher other = IMPORTED.matcher(text); other.find();) {
            if (other.group(1).compareTo(name) > 0) {
                at = other.start();
                break;
            }
            int next = text.indexOf('\n', other.end());
            at = next < 0 ? text.length() : next + 1;
        }
        return insert(at, "import " + name + ";\n");
    }

    private static Object insert(int at, String text) {
        Map<String, Object> edit = new LinkedHashMap<>();
        edit.put("from", at);
        edit.put("insert", text);
        return edit;
    }

    // ---------- the answer ----------

    private void add(String label, String kind, String detail, String template, Object edits, int boost) {
        add(item(label, kind, detail, template, edits, boost));
    }

    private void add(Map<String, Object> item) {
        String label = (String) item.get("label");
        String detail = (String) item.getOrDefault("detail", "");
        if (!label.contains(MARK) && seen.add(label + "\n" + ("method".equals(item.get("kind")) ? detail.substring(0, detail.indexOf("): ")) : detail))) items.add(item);
    }

    private static Map<String, Object> item(String label, String kind, String detail, String template, Object edits, int boost) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("label", label);
        item.put("kind", kind);
        if (detail != null && !detail.isEmpty()) item.put("detail", detail);
        if (template != null) item.put("template", template);
        if (edits != null) item.put("edits", edits);
        if (boost != 0) item.put("boost", boost);
        return item;
    }
}
