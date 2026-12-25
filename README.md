# Java for Work-AiO

Adds a **Java** tab to **Carson CLI**, the terminal and code window of Work-AiO. It finds out how a project is started,
runs and debugs it, and manages the versions of Java on your Mac. In the editor it marks syntax errors, and
`Cmd`+click opens the classes of libraries.

![The Java tab](images/java.png)

## Install

It needs Work-AiO 0.3.0 or later, and one JDK of version 17 or later for itself. When there is none, the tab can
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

To set a breakpoint, select something in a line, right-click it, and choose **Set or remove a breakpoint**. The tab
lists them all. They count from the next start of the debugger.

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

## In the editor

- **Syntax errors:** right-click a file and choose *Check file*, or turn on checks for a project in `⚙`, so that files
  are checked when they are saved. Only the syntax is looked at, not types and names.
- **Libraries:** `Cmd`+click a class, a method or a field. When it is not in the project, its code is opened in a tab
  that cannot be edited: from the `-sources.jar` in `~/.m2`, from the JDK, or else decompiled. You can go on from there.
  Maven is asked which libraries there are, and it can run code of the project. So that happens only after you started
  the project here once, or clicked *Allow* in the tab. After a `pom.xml` was changed, the first time takes longer.

## What it does on your Mac

- It runs the scripts in [`scripts`](scripts) and the code in [`src`](src), which it compiles the first time. It starts
  Maven, Java, `jdb` and Tomcat as described above. They run code of your project.
- It connects to `corretto.github.io` and `corretto.aws` for versions of Java, and once to `repo.maven.apache.org` for
  [Vineflower](https://vineflower.org), which decompiles. Its checksum is part of this plugin.
- It saves downloads and choices in `~/Library/Application Support/aio-java`. That is not encrypted, so do not write
  passwords into the options. The folder stays when you remove the plugin.
- A Tomcat that it uses stays as it is: ports and the application are in a folder of their own.

## When something does not work

| | |
| --- | --- |
| *This needs a JDK of version 17 or later* | Download 21 or 25 in the tab |
| It still runs after its tab was closed | Choose it in the list and click *Stop* |
| *There is no Maven on this Mac* | Install [aio-plugins-java-maven](https://github.com/work-aio/aio-plugins-java-maven) and download one there |
| *No Tomcat … was found* | Unpack one into your home folder. Up to version 9 for `javax.servlet`, 10 and later for `jakarta.servlet` |
| *The libraries of this project could not be read* | Maven tells why. Run the project once, and look at the tab |
| A local variable is not known in `jdb` | The line is not in the method, or the code was compiled without `-g` |

Gradle and Kotlin are not supported yet.

How to write plugins is explained in [aio-plugins-guide](https://github.com/work-aio/aio-plugins-guide).
