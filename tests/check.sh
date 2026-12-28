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

# expect PROJECT CLASS TEXT...: each line that is found has to have the text at its place, and there are no others.
expect() {
  local file="$work/$1/app/src/main/java/sample/app/$2.java" name="$1 $2" out line ok=yes
  shift 2
  out="$(cd "${file%%/app/src/*}" && /bin/bash "$java" syntax "$file" 2> "$work/results/$name.log")" || ok=no
  while IFS= read -r line; do
    [ -n "$line$*" ] || continue
    [ $# -gt 0 ] && [[ "$line" == "$file:$1"* ]] || ok=no
    [ $# -eq 0 ] || shift
  done <<< "$out"
  [ $# -eq 0 ] || ok=no
  if [ "$ok" = yes ]; then echo "ok      $name"; else
    echo "FAILED  $name"; echo "$out"; grep -v '^WARNING' "$work/results/$name.log" | tail -5
  fi > "$work/results/$name.txt"
}

# ok NAME COMMAND...
ok() {
  local name="$1"
  shift
  if "$@"; then echo "ok      $name"; else echo "FAILED  $name"; fi > "$work/results/$name.txt"
}

nothing_compiled() { [ -z "$(find "$work"/*/*/target -name '*.class' 2> /dev/null)" ]; }

for name in main locked offline missing chosen; do project "$name"; done
project missing 0.0.0-none
# This version of Lombok does not work with any Java that the plugin can run in.
project old 3.18.0 1.16.6
for name in main offline missing chosen old; do allow "$name"; done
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

# The first one asks Maven, and the others use what it said.
{
  expect main Good
  expect main BadSyntax "4:16: error: " &
  expect main BadJdk "3:17: error: cannot find symbol" &
  expect main BadProject "3:19: error: cannot find symbol" &
  expect main BadLibrary "3:33: error: package com.google.common.collect does not exist" &
  expect main BadScope "3:17: error: package org.junit does not exist" &
  expect main BadType "4:15: error: incompatible types" "5:5: error: cannot find symbol" &
  wait
} &
expect locked BadJdk "1:1: info: Only the syntax was checked" &
expect locked BadSyntax "4:16: error: " &
expect offline Good &
{
  expect missing BadJdk "1:1: info: Only the syntax was checked"
  cp "$work/online" "$work/online.before"
  expect missing BadType "1:1: info: Only the syntax was checked"
} &
expect chosen Good &
{
  expect old Good
  expect old BadType "4:15: error: incompatible types" "5:5: error: cannot find symbol"
} &
wait

ok "chosen Maven" grep -qs -- '--activate-profiles=extra' "$work/calls"
ok "downloaded" test -f "$work/repository/org/apache/commons/commons-lang3/3.18.0/commons-lang3-3.18.0.jar"
ok "not online again" cmp -s "$work/online.before" "$work/online"
ok "nothing compiled" nothing_compiled
cat "$work"/results/*.txt
! grep -q '^FAILED' "$work"/results/*.txt
