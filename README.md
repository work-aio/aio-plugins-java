# Java for Work-AiO

Adds a **Java** tab to **Carson CLI**, the terminal and code window of Work-AiO. It finds out how a project is started,
runs and debugs it, and manages the versions of Java on your Mac. In the editor it marks errors, and
`Cmd`+click opens the classes of libraries.

![The Java tab](images/java.png)

## Install

It needs Work-AiO 0.5.2 or later, and one JDK of version 17 or later for itself. When there is none, the tab can
download it.

1. In Carson CLI click `⚙`.
2. Enter `github.com/work-aio/aio-plugins-java`, press `Enter`, look at the programs that are shown, and click *Install*.
3. Choose a project and click *Java*.

## Run, debug and stop

There is one set of buttons at the top, for what is chosen in the list below:

- **Run** starts it in a tab.
- **Debug** starts it for the debugger, see [Debugging](#debugging).
- **Stop** ends it, also while Maven is still compiling. It can end in good order; after 8 seconds it is ended by force.
  `Ctrl+C` in its tab does the same.

What runs has a green dot. When you have not chosen anything, the **smart** choice counts, in this order:

1. what was started last in this project,
2. the application that is chosen in IntelliJ IDEA,
3. the only application there is, or the one that fits best.

In the menu of a project, *Smart run* and *Smart debug* start the same, and *Stop* ends everything that was started
here.

| Found | Started with |
| --- | --- |
| A class with `main`, or a Spring Boot application | Maven compiles it with the modules that it needs, then `java` runs it |
| A module with the plugin of Quarkus | `mvn quarkus:dev` |
| A module that makes a `.war` | Maven packages it, then it runs on a Tomcat that was found on this Mac |
| A `main` in a project without `pom.xml` | `javac` and `java`, with the `.jar` files in `lib` or `libs` |
| Configurations of IntelliJ IDEA: Spring Boot, Application, JUnit, Maven, Quarkus and Tomcat | The same, with their profiles, options, arguments and variables |

Right-click a `.java` file, or its tab, for **Run this file**: its `main`, its tests, or an application that uses it.
While
it runs, it is in the list too, so that you can stop it.

**Click the sliders** beside a configuration to change its Spring profiles, VM options, arguments and Maven profiles.
An empty field means
what IntelliJ IDEA has. That is kept outside
of the project, and IntelliJ IDEA is not changed. A profile is never chosen for you: without one from IntelliJ IDEA or
from you, the application starts with its default.

### IntelliJ IDEA

Its configurations are read from `.idea/workspace.xml`, `.idea/runConfigurations` and `.run` each time, so there is
nothing to import. The tab only tells *that* there are options, arguments or variables, not what is in them, because
passwords can be there.

### Debugging

*Debug* opens two tabs: the program, which waits, and `jdb`, the debugger of Java, which connects to it.

Click left of the number of a line to set a breakpoint, or press `Cmd+F8`. The tab lists them all. They can also be set and
removed while the debugger runs. In a line where there is nothing to stop at, the next one with code counts.

| In `jdb` | |
| --- | --- |
| `where` | How the program got here |
| `locals`, `print NAME` | Variables. For local ones the code has to be compiled with `-g`, which Maven does |
| `step`, `next`, `cont` | Into the next call, to the next line, on to the next breakpoint |
| `quit` | Ends the debugger |

From a menu, only one tab can be opened: start the program with *Debug*, then choose **Attach debugger** in the menu of
the project.

## Versions of Java

The tab lists the JDKs in `~/Library/Java`, `/Library/Java`, `~/.jdks` and `~/.gradle/jdks`, and those of Homebrew and
SDKMAN. *Auto* takes the newest one of the version that `pom.xml` asks for, or else the next higher one. You can choose
another one for each project.

*Download* gets [Amazon Corretto](https://aws.amazon.com/corretto/) and only keeps it when its checksum is right. It is
used by this plugin alone: what `java` means in your terminal stays the same. *Remove* deletes only what was downloaded
here.

## New classes and packages

Right-click a folder in *Files*, or next to the files, for **Java Class**, **Groovy Class**, **Kotlin Class/File**, **File**,
**Package** and **package-info.java**. They are there in place of *New File…* and *New Folder…* when `pom.xml`, a build file of Gradle
or a `.java` file is in the folder, or in one above it in the project.

A class gets its `package` line. In `src/main/java` and the like, dots stand for packages: `order.api.Shop` creates `Shop` in
`order/api`, and *Package* creates `com.example.shop` at once. Elsewhere *Package* creates one folder with the name as you
typed it.

## In the editor

- **Errors** are marked about 0.3 seconds after you stop typing. Nothing has to be saved. Wrong syntax, imports of classes
  that do not exist, and wrong names and types are marked. Without a `pom.xml`, only the syntax is looked at.
- **Suggestions** come while you type, and after a dot: variables, fields and methods, also those that Lombok makes, classes of
  the project, of its libraries and of the JDK, with their import, keywords, and templates such as `sout`, `psvm`, `fori`, `iter`, `ifn` and `trycatch`.
  What has the type that is needed comes first, with the values of an enum. `sb` finds `StringBuilder`, `Collectors.` works before it is
  imported, and the name of a method from above, typed right in a class, overrides it.
- **Declarations:** `Cmd`+click a name to go where the compiler says that it is declared: a class, a constructor, a method, a field or a
  variable, also after `var` and in a lambda. A method that Lombok makes leads to its field, unless you wrote it yourself. The
  project need not be compiled. This needs Work-AiO 0.5.0 or later.
- **Libraries:** When the name is not in the project, its code is opened in a tab
  that cannot be edited: from the `-sources.jar` in `~/.m2`, from the JDK, or else decompiled. You can go on from there.

For imports, types and libraries, Maven is asked which libraries there are, and downloads those that are missing. It
is the one that was chosen in the tab of [aio-plugins-java-maven](https://github.com/work-aio/aio-plugins-java-maven),
with its profiles. A library that is in no `pom.xml` is not looked for: its import is marked. Maven, and Lombok, can run
code of the project. So they are only started after you started the project here once, or clicked *Allow* in the tab.
After a `pom.xml` was changed, the first time takes longer.

When a project uses Lombok, a check takes version 1.18.46 in place of an older one, so that it works with Java 17 to 25.
The project itself and how it is built stay the same.

Errors are found with what was compiled last, and with the files that were changed since. When these are more than 300, only the
syntax is checked until you compile the project.

All of this is done by one Java program for all projects. It starts with the first `.java` file that you open, and ends when it was not used
for 2 minutes. Its heap has a limit of 256 MB, and it takes about 300 MB in all while you type. Only the libraries of the last two modules are open in it. The names
of all classes are not kept in memory, but in files; only those with the first letter of the word that is typed are.

## What it does on your Mac

- It runs the scripts in [`scripts`](scripts) and the code in [`src`](src), which it compiles the first time. It starts
  Maven, Java, `jdb` and Tomcat as described above. They run code of your project.
- It connects to `corretto.github.io` and `corretto.aws` for versions of Java, and once each to `repo.maven.apache.org`
  for [Vineflower](https://vineflower.org), which decompiles, and [Lombok](https://projectlombok.org), for checks. Their
  checksums are part of this plugin.
- It saves downloads, choices and the names of classes in `~/Library/Application Support/aio-java`. That is not encrypted, so do not write
  passwords into the options. The folder stays when you remove the plugin.
- A Tomcat that it uses stays as it is: ports and the application are in a folder of their own.

## When something does not work

| | |
| --- | --- |
| *This needs a JDK of version 17 or later* | Download 21 or 25 in the tab |
| It still runs after its tab was closed | Choose it in the list and click *Stop* |
| *There is no Maven on this Mac* | Install [aio-plugins-java-maven](https://github.com/work-aio/aio-plugins-java-maven) and download one there |
| *No Tomcat … was found* | Unpack one into your home folder. Up to version 9 for `javax.servlet`, 10 and later for `jakarta.servlet` |
| *The libraries of this project could not be read* | Maven tells why. Run the project once, and look at the tab. Checks only go online again after 10 minutes, or when a `pom.xml` was changed |
| A class is not found that MapStruct, QueryDSL or another generator makes | Compile the project once |
| Only imports are marked, not types | Lombok could not be downloaded, and the older version of the project does not work with the Java that checks it, which is 17 or later |
| A local variable is not known in `jdb` | The line is not in the method, or the code was compiled without `-g` |

Gradle and Kotlin are not supported yet.

How to write plugins is explained in [aio-plugins-guide](https://github.com/work-aio/aio-plugins-guide).
