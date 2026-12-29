import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.lang.model.element.Modifier;

/**
 * Writes what Lombok adds to a class into its code, so that the compiler knows it when a name is looked up. Lombok itself
 * only does so for files that are compiled, and not for those that they use. It is all put in front of the last bracket
 * of the class: every line keeps its number. Nothing of this is ever run.
 */
final class Lombok {
    private static final Map<String, String> LOGS = Map.of(
        "Slf4j", "org.slf4j.Logger", "XSlf4j", "org.slf4j.ext.XLogger", "Log4j2", "org.apache.logging.log4j.Logger", "Log4j", "org.apache.log4j.Logger",
        "Log", "java.util.logging.Logger", "CommonsLog", "org.apache.commons.logging.Log", "JBossLog", "org.jboss.logging.Logger",
        "Flogger", "com.google.common.flogger.FluentLogger");

    private final String text;
    private final CompilationUnitTree unit;
    private final SourcePositions positions;
    /** What is put in, by its place. */
    private final TreeMap<Integer, String> added = new TreeMap<>();

    private Lombok(String text) throws IOException {
        this.text = text;
        JavacTask task = Compiler.parser(Compiler.inMemory(URI.create("string:///A.java"), text), List.of(), problem -> {});
        unit = task.parse().iterator().next();
        positions = Trees.instance(task).getSourcePositions();
    }

    static String expand(String text) {
        if (!text.contains("lombok")) return text;
        try {
            return new Lombok(text).expanded();
        } catch (IOException | RuntimeException tooBroken) {
            return text;
        }
    }

    private String expanded() {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitClass(ClassTree tree, Void nothing) {
                add(tree);
                return super.visitClass(tree, nothing);
            }

            @Override
            public Void visitVariable(VariableTree tree, Void nothing) {
                // Of the same length, and what the compiler has for it.
                int start = tree.getType() == null ? -1 : (int) positions.getStartPosition(unit, tree.getType());
                if (start >= 0 && text.startsWith("val ", start)) added.put(start, "var");
                return super.visitVariable(tree, nothing);
            }
        }.scan(unit, null);
        StringBuilder all = new StringBuilder(text);
        for (var item : added.descendingMap().entrySet()) {
            boolean isVal = item.getValue().equals("var");
            all.replace(item.getKey(), item.getKey() + (isVal ? 3 : 0), item.getValue());
        }
        return all.toString();
    }

    private void add(ClassTree type) {
        Map<String, AnnotationTree> marks = marksOf(type.getModifiers().getAnnotations());
        String own = type.getSimpleName().toString();
        boolean isEnum = type.getKind() == Tree.Kind.ENUM;
        boolean isClass = type.getKind() == Tree.Kind.CLASS;
        if (own.isEmpty() || !isEnum && !isClass) {
            // A record can only have a builder, and its log.
            if (type.getKind() != Tree.Kind.RECORD) return;
        }
        String parameters = declared(type.getTypeParameters());
        String self = own + used(type.getTypeParameters());
        Set<String> known = new HashSet<>();
        List<VariableTree> fields = new ArrayList<>();
        for (Tree member : type.getMembers()) {
            if (member instanceof MethodTree method) known.add(method.getName().toString());
            // The values of an enum are static too.
            if (member instanceof VariableTree field && !field.getModifiers().getFlags().contains(Modifier.STATIC)) fields.add(field);
        }
        StringBuilder code = new StringBuilder();
        boolean isData = marks.containsKey("Data");
        boolean isValue = marks.containsKey("Value");
        if (type.getKind() != Tree.Kind.RECORD) {
            for (VariableTree field : fields) {
                Map<String, AnnotationTree> its = marksOf(field.getModifiers().getAnnotations());
                AnnotationTree style = its.getOrDefault("Accessors", marks.get("Accessors"));
                boolean isFluent = "true".equals(value(style, "fluent"));
                boolean isChained = isFluent || "true".equals(value(style, "chain"));
                String name = field.getName().toString();
                String kind = typeOf(field);
                boolean isBoolean = kind.equals("boolean");
                String bare = isBoolean && name.matches("is\\p{Lu}.*") ? name.substring(2) : capital(name);
                if (isData || isValue || marks.containsKey("Getter") || its.containsKey("Getter")) {
                    method(code, known, kind, isFluent ? name : (isBoolean ? "is" : "get") + bare, "");
                }
                boolean isFinal = isValue || field.getModifiers().getFlags().contains(Modifier.FINAL);
                if (!isFinal && (isData || marks.containsKey("Setter") || its.containsKey("Setter"))) {
                    method(code, known, isChained ? self : "void", isFluent ? name : "set" + bare, kind + " value");
                }
                if (marks.containsKey("With") || its.containsKey("With")) method(code, known, self, "with" + bare, kind + " value");
            }
        }
        LOGS.forEach((mark, log) -> {
            if (marks.containsKey(mark)) code.append(" private static final ").append(log).append(" log = null;");
        });
        boolean isMade = isData || isValue;
        for (String mark : List.of("AllArgsConstructor", "RequiredArgsConstructor", "NoArgsConstructor", "Data", "Value")) {
            AnnotationTree found = marks.get(mark);
            if (found == null) continue;
            isMade = true;
            String name = value(found, mark.equals("Data") || mark.equals("Value") ? "staticConstructor" : "staticName");
            if (name != null && known.add(name)) code.append(" public static ").append(parameters).append(' ').append(self).append(' ').append(name).append("(Object... all) { return null; }");
        }
        // Which one of them is called makes no difference here.
        if (isMade) code.append(isEnum ? " " : " public ").append(own).append("(Object... all) {}");

        if (marks.containsKey("Builder")) builder(code, type, known, marks.get("Builder"), own + "Builder", self, parameters, used(type.getTypeParameters()), fields);
        else if (marks.containsKey("SuperBuilder")) superBuilder(code, type, known, fields);
        for (Tree member : type.getMembers()) {
            if (!(member instanceof MethodTree method)) continue;
            AnnotationTree mark = marksOf(method.getModifiers().getAnnotations()).get("Builder");
            if (mark == null) continue;
            boolean isConstructor = method.getReturnType() == null;
            String made = isConstructor ? self : line(method.getReturnType().toString());
            var generic = isConstructor ? type.getTypeParameters() : method.getTypeParameters();
            String name = isConstructor ? own : made.replaceAll("<.*", "").replaceAll(".*\\.", "");
            builder(code, type, known, mark, name + "Builder", made, declared(generic), used(generic), method.getParameters());
        }
        put(type, code, isEnum);
    }

    /** Fields of a class, or the parameters of what makes it. */
    private void builder(StringBuilder code, ClassTree type, Set<String> known, AnnotationTree mark, String usual, String made, String parameters, String used, List<? extends VariableTree> parts) {
        String chosen = value(mark, "builderClassName");
        String name = chosen == null || chosen.isEmpty() ? usual : chosen;
        String start = value(mark, "builderMethodName");
        String end = value(mark, "buildMethodName");
        String self = name + used;
        method(code, known, "static " + parameters + " " + self, start == null ? "builder" : start, "");
        method(code, known, self, "toBuilder", "");

        // Some of it can be written by hand.
        ClassTree own = null;
        for (Tree member : type.getMembers()) if (member instanceof ClassTree nested && nested.getSimpleName().contentEquals(name)) own = nested;
        Set<String> there = new HashSet<>();
        if (own != null) for (Tree member : own.getMembers()) if (member instanceof MethodTree method) there.add(method.getName().toString());
        StringBuilder inside = new StringBuilder();
        parts(inside, there, self, parts);
        method(inside, there, made, end == null ? "build" : end, "");
        if (own != null) put(own, inside, false);
        else code.append(" public static class ").append(name).append(parameters).append(" {").append(inside).append(" }");
    }

    /** One that goes on with that of the class above. */
    private void superBuilder(StringBuilder code, ClassTree type, Set<String> known, List<VariableTree> fields) {
        String own = type.getSimpleName().toString();
        String name = own + "Builder";
        for (Tree member : type.getMembers()) if (member instanceof ClassTree nested && nested.getSimpleName().contentEquals(name)) return;
        String self = own + used(type.getTypeParameters());
        String more = type.getTypeParameters().stream().map(TypeParameterTree::toString).map(item -> line(item) + ", ").collect(Collectors.joining());
        String names = type.getTypeParameters().stream().map(item -> item.getName() + ", ").collect(Collectors.joining());
        String above = "";
        if (type.getExtendsClause() != null) {
            String parent = line(type.getExtendsClause().toString());
            String bare = parent.replaceAll("<.*", "");
            String given = parent.contains("<") ? parent.substring(parent.indexOf('<') + 1, parent.lastIndexOf('>')) + ", " : "";
            above = " extends " + bare + "." + bare.replaceAll(".*\\.", "") + "Builder<" + given + "C_, B_>";
        }
        StringBuilder inside = new StringBuilder();
        Set<String> there = new HashSet<>();
        parts(inside, there, "B_", fields);
        method(inside, there, "C_", "build", "");
        String wild = names + "?, ?>";
        method(code, known, "static " + declared(type.getTypeParameters()) + " " + name + "<" + wild, "builder", "");
        method(code, known, name + "<" + wild, "toBuilder", "");
        code.append(" public static class ").append(name).append('<').append(more).append("C_ extends ").append(self).append(", B_ extends ").append(name).append('<').append(names)
            .append("C_, B_>>").append(above).append(" {").append(inside).append(" }");
    }

    private static void parts(StringBuilder code, Set<String> known, String self, List<? extends VariableTree> parts) {
        for (VariableTree part : parts) {
            String name = part.getName().toString();
            method(code, known, self, name, typeOf(part) + " value");
            AnnotationTree mark = marksOf(part.getModifiers().getAnnotations()).get("Singular");
            if (mark == null) continue;
            String one = value(mark, "value");
            method(code, known, self, one != null ? one : name.replaceFirst("s$", ""), "Object... value");
        }
    }

    /** A method that is written by hand is the one that counts. */
    private static void method(StringBuilder code, Set<String> known, String returned, String name, String parameters) {
        if (known.add(name)) code.append(" public ").append(returned).append(' ').append(name).append('(').append(parameters).append(") ").append(returned.equals("void") ? "{}" : "{ return null; }");
    }

    private void put(ClassTree type, CharSequence code, boolean isEnum) {
        int end = (int) positions.getEndPosition(unit, type) - 1;
        if (code.isEmpty() || end < 0 || end >= text.length() || text.charAt(end) != '}') return;
        // Its values can end without one.
        added.merge(end, (isEnum ? ";" : "") + code, String::concat);
    }

    // ---------- reading what is there ----------

    static Map<String, AnnotationTree> marksOf(List<? extends AnnotationTree> annotations) {
        Map<String, AnnotationTree> found = new TreeMap<>();
        for (AnnotationTree item : annotations) {
            String name = item.getAnnotationType().toString().replaceAll(".*\\.", "");
            // Spring has one of this name too, which always has something in it.
            boolean isOther = name.equals("Value") && !item.getArguments().isEmpty() && value(item, "staticConstructor") == null;
            if (!isOther) found.put(name, item);
        }
        return found;
    }

    /** Null when it is not there, or no plain value. */
    private static String value(AnnotationTree mark, String name) {
        if (mark == null) return null;
        for (ExpressionTree item : mark.getArguments()) {
            if (item instanceof AssignmentTree set && set.getVariable().toString().equals(name) && set.getExpression() instanceof LiteralTree literal) return String.valueOf(literal.getValue());
        }
        return null;
    }

    private static String typeOf(VariableTree variable) {
        return variable.getType() == null ? "Object" : line(variable.getType().toString());
    }

    private static String declared(List<? extends TypeParameterTree> parameters) {
        return parameters.isEmpty() ? "" : parameters.stream().map(item -> line(item.toString())).collect(Collectors.joining(", ", "<", ">"));
    }

    private static String used(List<? extends TypeParameterTree> parameters) {
        return parameters.isEmpty() ? "" : parameters.stream().map(item -> item.getName().toString()).collect(Collectors.joining(", ", "<", ">"));
    }

    private static String line(String code) {
        return code.replaceAll("\\s+", " ");
    }

    static String capital(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /** Whether Lombok makes a method of this name for a field, or a record does. */
    static boolean isFor(String method, String field) {
        if (method.equals(field)) return true;
        for (String start : List.of("get", "set", "is", "with")) {
            if (!method.startsWith(start)) continue;
            String rest = method.substring(start.length());
            if (rest.equals(capital(field)) || field.equals("is" + rest)) return true;
        }
        return false;
    }
}
