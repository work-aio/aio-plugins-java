#!/bin/bash
# Checks files of small projects, and compares what is found. Needs Maven, JDK 17 and a connection.
# Choices and downloads go to a folder of its own: those of the user stay as they are.
set -uo pipefail
java="$(cd "$(dirname "$0")/.." && pwd)/scripts/java.sh"
work="$(cd "$(mktemp -d -t aio-java-tests)" && pwd -P)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/home/Library/Application Support" "$work/results"
ln -s "$HOME/Library/Java" "$work/home/Library/Java"
export HOME="$work/home"

# project NAME [LIBRARY [LOMBOK]]: two modules, of which app uses core. LIBRARY is the version of commons-lang3.
project() {
  local top="$work/$1" code="$work/$1/app/src/main/java/sample/app"
  mkdir -p "$top/core/src/main/java/sample/core" "$code"
  cat > "$top/pom.xml" << XML
<project>
  <modelVersion>4.0.0</modelVersion>
  <groupId>sample</groupId><artifactId>top</artifactId><version>1</version><packaging>pom</packaging>
  <modules><module>core</module><module>app</module></modules>
  <properties><java.version>17</java.version><maven.compiler.release>17</maven.compiler.release></properties>
  <dependencies>
    <!-- Older than what the plugin checks with. -->
    <dependency><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId><version>${3:-1.18.36}</version></dependency>
  </dependencies>
  <profiles><profile><id>extra</id></profile></profiles>
</project>
XML
  cat > "$top/core/pom.xml" << XML
<project>
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>sample</groupId><artifactId>top</artifactId><version>1</version></parent>
  <artifactId>core</artifactId>
</project>
XML
  cat > "$top/app/pom.xml" << XML
<project>
  <modelVersion>4.0.0</modelVersion>
  <parent><groupId>sample</groupId><artifactId>top</artifactId><version>1</version></parent>
  <artifactId>app</artifactId>
  <dependencies>
    <dependency><groupId>sample</groupId><artifactId>core</artifactId><version>1</version></dependency>
    <dependency><groupId>org.apache.commons</groupId><artifactId>commons-lang3</artifactId><version>${2:-3.18.0}</version></dependency>
    <dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version><scope>test</scope></dependency>
  </dependencies>
</project>
XML
  printf 'package sample.core;\n\n@lombok.Data\npublic class Person {\n    private String name;\n}\n' > "$top/core/src/main/java/sample/core/Person.java"
  cat > "$top/core/src/main/java/sample/core/Hand.java" << JAVA
package sample.core;

import lombok.*;
import lombok.experimental.SuperBuilder;

@Value @Builder @With @AllArgsConstructor(staticName = "of")
public class Hand {
    int size;
    String name;
    boolean open;

    public Hand(int size) { this(size, null, false); }

    public int getSize() { return size; }

    public void both(int a) {}
    public void both(int a, int b) {}

    @SuperBuilder
    public static class Parent { private String name; }

    @SuperBuilder
    public static class Child extends Parent {
        private int more;
    }
}
JAVA
  cat > "$code/Good.java" << JAVA
package sample.app;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import sample.core.Person;

@RequiredArgsConstructor
class Good {
    private final List<Person> people;

    String first() {
        return StringUtils.upperCase(people.get(0).getName());
    }

    static Good empty() {
        return new Good(List.of());
    }
}
JAVA
  printf 'package sample.app;\n\nclass BadSyntax {\n    int one = 1\n}\n' > "$code/BadSyntax.java"
  printf 'package sample.app;\n\nimport java.util.Lisst;\n\nclass BadJdk {}\n' > "$code/BadJdk.java"
  printf 'package sample.app;\n\nimport sample.core.Nobody;\n\nclass BadProject {}\n' > "$code/BadProject.java"
  printf 'package sample.app;\n\nimport com.google.common.collect.Lists;\n\nclass BadLibrary {}\n' > "$code/BadLibrary.java"
  printf 'package sample.app;\n\nimport org.junit.Test;\n\nclass BadScope {}\n' > "$code/BadScope.java"
  printf 'package sample.app;\n\nclass BadType {\n    int one = "1";\n    Nobody two;\n}\n' > "$code/BadType.java"
}

allow() {
  (cd "$work/$1" && echo '{"trusted":true}' | /bin/bash "$java" choose)
}

# ok NAME COMMAND...
ok() {
  local name="$1"
  shift
  if "$@"; then echo "ok      $name"; else echo "FAILED  $name"; fi > "$work/results/$name.txt"
}

nothing_compiled() { [ -z "$(find "$work"/*/*/target -name '*.class' 2> /dev/null)" ]; }

for name in main locked offline missing chosen broken; do project "$name"; done
# Half a download: this is no .jar.
echo nothing > "$work/broken/half.jar"
perl -pi -e "s|<dependencies>|<dependencies><dependency><groupId>sample</groupId><artifactId>half</artifactId><version>1</version><scope>system</scope><systemPath>$work/broken/half.jar</systemPath></dependency>|" "$work/broken/app/pom.xml"
project missing 0.0.0-none
# This version of Lombok does not work with any Java that the plugin can run in.
project old 3.18.0 1.16.6
for name in main offline missing chosen old broken; do allow "$name"; done
# Counts how often Maven goes online there.
printf '#!/bin/bash\n[[ "$*" == *--offline* ]] || echo online >> "%s"\nexec "%s" "$@"\n' "$work/online" "$(type -p mvn)" > "$work/missing/mvnw"
chmod +x "$work/missing/mvnw"

# A repository with nothing in it, so that all libraries have to be downloaded.
mkdir -p "$work/offline/.mvn"
echo "-Dmaven.repo.local=$work/repository" > "$work/offline/.mvn/maven.config"

# What was chosen in the tab of the plugin for Maven.
choice="$work/home/Library/Application Support/aio-maven/projects/$(cd "$work/chosen" && pwd -P | shasum | cut -c1-40)"
mkdir -p "$(dirname "$choice")"
printf '#!/bin/bash\necho "$*" >> "%s"\nexec "%s" "$@"\n' "$work/calls" "$(type -p mvn)" > "$work/mvn"
chmod +x "$work/mvn"
printf 'maven\t%s\nprofiles\textra\n' "$work/mvn" > "$choice"

for group in main offline missing chosen old broken; do
  {
    python3 "$(dirname "$0")/ask.py" "$work" "$java" "$group" > "$work/results/$group.txt" 2> "$work/results/$group.python" || true
    tail -1 "$work/results/$group.txt" | grep -q 'ends with the app' ||
      { echo "FAILED  the service"; tail -5 "$work/results/$group.python"; grep -v '^WARNING' "$work/results/$group.log" | tail -20; } >> "$work/results/$group.txt"
  } &
done
wait

# Two programs of the same name without a pom.xml, and a folder that nobody may read.
mkdir -p "$work/plain/a" "$work/plain/b" "$work/plain/closed"
for name in a b; do printf 'class Main {\n    public static void main(String[] args) {}\n}\n' > "$work/plain/$name/Main.java"; done
chmod 000 "$work/plain/closed"
plan() { (cd "$work/plain" && /bin/bash "$java" plan "$work/plan-$1" "${@:2}" 2>&1) && cat "$work/plan-$1"; }
plan file run file "$work/plain/b/Main.java" > "$work/plan.txt"
plan other run file "$work/plain/a/Main.java" > "$work/other.txt"
plan one debug "$(printf '\tone')" > "$work/one.txt"
plan two debug "$(printf '\ttwo')" > "$work/two.txt"
found="$(cd "$work/plain" && /bin/bash "$java" find /dev/null 2>&1)"
chmod 700 "$work/plain/closed"
address() { grep -o 'address=127.0.0.1:[0-9]*' "$1"; }
ok "the file that was meant" grep -q '/plain/b/Main.java' "$work/plan.txt"
into() { grep -o "'[^']*/classes[^']*'" "$1" | head -1; }
ok "one does not replace the other" test -n "$(into "$work/plan.txt")" -a "$(into "$work/plan.txt")" != "$(into "$work/other.txt")"
ok "each program has a name of its own" test "$(grep -o '"id": *"[^"]*"' <<< "$found" | sort -u | wc -l)" -eq 2
ok "a port for each debugger" test -n "$(address "$work/one.txt")" -a "$(address "$work/one.txt")" != "$(address "$work/two.txt")"

ok "chosen Maven" grep -qs -- '--activate-profiles=extra' "$work/calls"
ok "downloaded" test -f "$work/repository/org/apache/commons/commons-lang3/3.18.0/commons-lang3-3.18.0.jar"
ok "online only once" test "$(wc -l < "$work/online")" -eq 1
ok "nothing compiled" nothing_compiled
cat "$work"/results/*.txt
! grep -q '^FAILED' "$work"/results/*.txt
