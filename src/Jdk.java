import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** A JDK on this Mac, as common.sh found it. */
record Jdk(String source, String version, String vendor, String home) {
    static final Comparator<Jdk> OLDEST_FIRST = (a, b) -> compare(a.version, b.version);

    static List<Jdk> all() {
        List<Jdk> found = new ArrayList<>();
        for (String line : System.getenv().getOrDefault("AIO_JDKS", "").split("\n")) {
            String[] fields = line.split("\t");
            if (fields.length == 4) found.add(new Jdk(fields[0], fields[1], fields[2], fields[3]));
        }
        return found;
    }

    /** 8 for 1.8.0_492, and 21 for 21.0.12. Nothing is 0. */
    static int major(String version) {
        String[] parts = version.trim().replaceFirst("^1\\.", "").split("\\D", 2);
        return parts[0].isEmpty() ? 0 : Integer.parseInt(parts[0]);
    }

    int major() {
        return major(version);
    }

    static int compare(String a, String b) {
        String[] left = a.replaceFirst("^1\\.", "").split("\\D+");
        String[] right = b.replaceFirst("^1\\.", "").split("\\D+");
        for (int index = 0; index < Math.max(left.length, right.length); index++) {
            int one = index < left.length && !left[index].isEmpty() ? Integer.parseInt(left[index]) : 0;
            int other = index < right.length && !right[index].isEmpty() ? Integer.parseInt(right[index]) : 0;
            if (one != other) return Integer.compare(one, other);
        }
        return 0;
    }

    /** The one that was chosen, or the newest of the wanted version, or the next one that can do as well. */
    static Jdk choose(String chosenHome, int wanted) {
        List<Jdk> all = all();
        for (Jdk jdk : all) if (jdk.home.equals(chosenHome)) return jdk;
        all.sort(OLDEST_FIRST.reversed());
        if (wanted == 0) return all.isEmpty() ? null : all.get(0);
        for (Jdk jdk : all) if (jdk.major() == wanted) return jdk;
        return all.stream().filter(jdk -> jdk.major() > wanted).min(Comparator.comparingInt(Jdk::major)).orElse(null);
    }

    File file(String path) {
        return new File(home, path);
    }
}
