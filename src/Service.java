import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Answers questions about code until its input ends: one line of JSON each, for all projects. What takes long to get is
 * on disk. What is in memory is only for the last project, and is dropped when nobody asks for a while.
 */
final class Service {
    /** In seconds. After that the libraries are closed. Opening them again is what one waits for after a pause. */
    private static final int REST = 90;
    /** In milliseconds: until Maven is asked again after it failed. */
    private static final long PAUSE = 60_000;
    /** In milliseconds: how long a click waits for Maven. Typing does not. */
    private static final long PATIENCE = 10_000;
    /** In milliseconds: how old the list of classes of the project can be. */
    private static final long OLD = 10_000;

    /** `rank` is 0 for what the user waits for. */
    private record Question(int rank, long number, String about, Map<String, Object> asked) implements Comparable<Question> {
        @Override
        public int compareTo(Question other) {
            return rank != other.rank ? Integer.compare(rank, other.rank) : Long.compare(number, other.number);
        }
    }

    /** Something that is done aside, or how it went. */
    private static final class Lookup {
        boolean isRunning = true;
        String problem;
        long ended;
    }

    private interface Work {
        /** Returns what went wrong, or null. */
        String run() throws IOException, InterruptedException;
    }

    private final PrintStream out = System.out;
    private final PriorityBlockingQueue<Question> questions = new PriorityBlockingQueue<>();
    /** The last question of each kind about each file: older ones need no answer any more. */
    private final Map<String, Long> last = new ConcurrentHashMap<>();
    private final Map<String, Lookup> lookups = new HashMap<>();
    private final Compiler compiler = new Compiler(() -> {
        Question next = questions.peek();
        return next != null && next.rank == 0;
    });
    private final Completion.Memory memory = new Completion.Memory();
    private Project project;
    private long projectSum;
    private List<Names.Name> own;
    private long ownRead;

    void run() throws IOException {
        // Lombok and the compiler can print something, which is no answer.
        System.setOut(System.err);
        Thread worker = new Thread(this::work, "answers");
        worker.setDaemon(true);
        worker.start();
        long number = 0;
        try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                Map<String, Object> asked = Json.readObject(line);
                String about = asked.get("do") + "\n" + asked.get("project") + "\n" + asked.get("path");
                last.put(about, ++number);
                questions.add(new Question("problems".equals(asked.get("do")) ? 1 : 0, number, about, asked));
            }
        }
        // The app is gone.
        System.exit(0);
    }

    private void work() {
        boolean isResting = true;
        while (true) {
            try {
                Question question = isResting ? questions.take() : questions.poll(REST, TimeUnit.SECONDS);
                isResting = question == null;
                if (isResting) rest();
                else answer(question);
            } catch (InterruptedException ended) {
                return;
            } catch (IOException closing) {
                // Then they stay open.
            }
        }
    }

    private void rest() throws IOException {
        compiler.close();
        memory.clear();
        project = null;
        own = null;
        // Gives the memory back to the Mac.
        System.gc();
    }

    private void answer(Question question) throws IOException {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("id", ((Number) question.asked.get("id")).longValue());
        try {
            // Removed when it is the last one, so that this does not grow with each file.
            boolean isLast = last.remove(question.about, question.number);
            answer.put("result", isLast ? resultOf(question.asked) : null);
        } catch (Compiler.Stopped stopped) {
            // It is done after what is more urgent, unless a later one came.
            if (last.putIfAbsent(question.about, question.number) == null) {
                questions.add(question);
                return;
            }
            answer.put("result", null);
        } catch (Problem problem) {
            answer.put("error", problem.getMessage());
        } catch (Exception | Error broken) {
            if (broken instanceof OutOfMemoryError) rest();
            broken.printStackTrace();
            answer.put("error", "This file could not be read: " + broken);
        }
        out.println(Json.write(answer));
        out.flush();
    }

    private Object resultOf(Map<String, Object> asked) throws IOException, InterruptedException {
        Project project = projectAt(Path.of((String) asked.get("project")).toRealPath());
        Settings settings = new Settings(project.top);
        String what = (String) asked.get("do");
        if (what.equals("source")) return new Sources(project, settings, compiler).answer(asked, (module, tests) -> libraries(project, settings, module, tests, 0),
            (module, tests) -> libraries(project, settings, module, tests, PATIENCE));

        Path file = project.top.resolve((String) asked.get("path")).normalize();
        String text = (String) asked.get("text");
        if (what.equals("problems")) {
            var found = Syntax.check(compiler, project, settings, file, text, (module, tests) -> libraries(project, settings, module, tests, 0));
            // A click on a name asks for all of them, and should not be the first to do so.
            if (!found.containsKey("again") && project.of(file) != null && settings.get("trusted") != null) libraries(project, settings, project.of(file), true, 0);
            return found;
        }
        if (!what.equals("completions")) throw new Problem("This cannot be asked: " + what);

        Project.Module module = project.of(file);
        List<String> known = libraries(project, settings, module, module == null || Syntax.isTest(module, file), 0).paths();
        // Lombok only runs where the code of the project may.
        String lombok = settings.get("trusted") == null ? null : Syntax.lombokOf(known);
        Path names = Names.fileFor(settings, known);
        if (!Files.exists(names)) {
            Path missing = names;
            start(missing.toString(), () -> {
                Names.write(missing, known);
                return null;
            });
            names = null;
        }
        if (own == null || System.currentTimeMillis() - ownRead > OLD) {
            own = Names.ofProject(project);
            ownRead = System.currentTimeMillis();
        }
        // What was compiled last can be too old, or not there: then the code itself tells.
        return new Completion(text, ((Number) asked.get("offset")).intValue())
            .answer(compiler, memory, file.toUri(), known, project.sources(true), Syntax.options(module), lombok, names, own);
    }

    /** The same one as long as no pom.xml is changed. */
    private Project projectAt(Path top) throws IOException {
        if (project == null || !project.top.equals(top) || projectSum != sumOf(project)) {
            project = new Project(top);
            projectSum = sumOf(project);
            own = null;
        }
        return project;
    }

    private static long sumOf(Project project) {
        long sum = 0;
        for (Project.Module module : project.modules) sum = sum * 31 + module.path.resolve("pom.xml").toFile().lastModified();
        return sum;
    }

    // ---------- what takes long ----------

    /** Maven is asked aside, and `patience` is how long that is waited for. */
    private Syntax.Libraries libraries(Project project, Settings settings, Project.Module module, boolean tests, long patience) throws IOException {
        try {
            Sources sources = new Sources(project, settings, compiler);
            String problem = null;
            boolean isAsking = false;
            if (!sources.isFresh(module, tests)) {
                Lookup lookup = start(project.top + "\n" + module.folder + "\n" + tests, () -> new Sources(project, settings, compiler).ask(module, tests));
                synchronized (lookup) {
                    if (lookup.isRunning && patience > 0) lookup.wait(patience);
                    isAsking = lookup.isRunning;
                    problem = lookup.problem;
                }
            }
            return new Syntax.Libraries(sources.libraries(module, tests), problem, isAsking);
        } catch (InterruptedException ended) {
            throw new IOException(ended);
        }
    }

    /** Begins it, unless it is under way or has just failed. */
    private Lookup start(String key, Work work) {
        Lookup before = lookups.get(key);
        if (before != null) {
            synchronized (before) {
                if (before.isRunning || before.problem != null && System.currentTimeMillis() - before.ended < PAUSE) return before;
            }
        }
        Lookup lookup = new Lookup();
        lookups.put(key, lookup);
        Thread thread = new Thread(() -> {
            String problem;
            try {
                problem = work.run();
            } catch (Exception | Error broken) {
                problem = String.valueOf(broken.getMessage());
            }
            synchronized (lookup) {
                lookup.problem = problem;
                lookup.isRunning = false;
                lookup.ended = System.currentTimeMillis();
                lookup.notifyAll();
            }
        }, "aside");
        thread.setDaemon(true);
        thread.start();
        return lookup;
    }
}
