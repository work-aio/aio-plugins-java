"""Asks the service about the projects that check.sh made: one program for all of them, as in the app.
The group is one of these projects; what is about code is asked with "main"."""

import json
import os
import subprocess
import sys
import time

work, java, group = sys.argv[1:]
service = subprocess.Popen(["/bin/bash", java, "serve"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=open(f"{work}/results/{group}.log", "w"), text=True)
last = 0
failed = False


def ask(**question):
    global last
    last += 1
    service.stdin.write(json.dumps({"id": last, **question}) + "\n")
    service.stdin.flush()
    answer = json.loads(service.stdout.readline())
    assert answer["id"] == last, answer
    return answer.get("error") or answer["result"]


def tell(name, is_right, found):
    global failed
    failed = failed or not is_right
    print(f"ok      {name}" if is_right else f"FAILED  {name}\n{json.dumps(found, indent=1)[:1500]}")


def path_of(name):
    return f"app/src/main/java/sample/app/{name}.java"


def read(project, name):
    with open(f"{work}/{project}/{path_of(name)}") as file:
        return file.read()


def problems(project, name, *wanted, text=None):
    """Each one that is found has to begin like this, and there are no others."""
    text = text or read(project, name)
    end = time.time() + 90
    while True:
        found = ask(do="problems", project=f"{work}/{project}", path=f"{work}/{project}/{path_of(name)}", text=text)
        if not isinstance(found, dict) or "again" not in found or time.time() > end:
            break
        time.sleep(0.3)
    lines = [f"{item['line']}:{item['column']}: {item['severity']}: {item['message']}" for item in found.get("problems", [])] if isinstance(found, dict) else [found]
    is_right = len(lines) == len(wanted) and all(line.startswith(start) for line, start in zip(lines, wanted))
    tell(f"{project} {name}", is_right and "again" not in found, found)


def complete(project, code, *wanted, without=(), name="Good", before="    static Good empty() {\n"):
    """`|` in the code is the cursor. It is put in front of a method, or into it when it ends with a line end."""
    text = read(project, name)
    at = text.index(before) + (len(before) if code.endswith("\n") else 0)
    cursor = at + code.index("|")
    text = text[:at] + code.replace("|", "", 1) + text[at:]
    found = ask(do="completions", project=f"{work}/{project}", path=f"{work}/{project}/{path_of(name)}", text=text, offset=cursor)
    items = {f"{item['label']} {item.get('detail', '')}".strip(): item for item in found["items"]} if isinstance(found, dict) else {}
    is_right = all(any(key.startswith(start) for key in items) for start in wanted) and not any(key.startswith(start) for key in items for start in without)
    tell(f"{project} complete {code.strip()}", is_right, [wanted, list(items)[:80]])
    return items


def source(project, name, word, line, qualifier, title, text):
    found = ask(do="source", project=f"{work}/{project}", path=f"{work}/{project}/{path_of(name)}", text=read(project, name), name=word, line=line, qualifier=qualifier, key=None)
    is_right = found is None if title is None else isinstance(found, dict) and found["title"].endswith(title) and text in found["text"].split("\n")[found["line"] - 1]
    tell(f"{project} source {word}", is_right, str(found)[:300])
    return found


ONLY = "1:1: info: Only the syntax was checked"

if group == "missing":
    problems("missing", "BadJdk", ONLY)
    problems("missing", "BadType", ONLY)
elif group != "main":
    problems(group, "Good")
    if group == "old":
        problems("old", "BadType", "4:15: error: incompatible types", "5:5: error: cannot find symbol")
else:
    problems("main", "Good")
    problems("main", "BadSyntax", "4:16: error: ")
    problems("main", "BadJdk", "3:17: error: cannot find symbol")
    problems("main", "BadProject", "3:19: error: cannot find symbol")
    problems("main", "BadLibrary", "3:33: error: package com.google.common.collect does not exist")
    problems("main", "BadScope", "3:17: error: package org.junit does not exist")
    problems("main", "BadType", "4:15: error: incompatible types", "5:5: error: cannot find symbol")
    # What is on screen counts, and not what is on disk.
    problems("main", "BadType", text="package sample.app;\n\nclass BadType {\n    int one = 1;\n}\n")
    problems("main", "Good", "3:17: error: cannot find symbol", text="package sample.app;\n\nimport java.util.Lisst;\n\nclass Good {}\n")
    problems("locked", "BadJdk", ONLY)
    problems("locked", "BadSyntax", "4:16: error: ")
    complete("main", "        people.|\n", "add (Person", "stream ()", "size ()", without=["empty", "of"])
    # Lombok makes these.
    complete("main", "        new Person().|\n", "getName (): String", "setName (String", without=["name"])
    found = complete("main", "        new Person().get|\n", "getName (): String")
    tell("method without parameters", found["getName (): String"].get("template") == "getName()", found["getName (): String"])
    found = complete("main", "        new Person().setN|(null);\n", "setName (String")
    tell("brackets that are there stay", not any("template" in item for key, item in found.items() if key.startswith("setName")), found)
    complete("main", "        List.|\n", "of (E)", "copyOf", "class", without=["size", "stream"])
    complete("main", "        String text = \"a\"; int number = 1;\n        te|\n", "text String", "number int", "empty (): Good", "true")
    complete("main", "        if (peop|) {}\n", "people List<Person>")
    complete("main", "        int[] many = {}; many.|\n", "length int", "clone")
    complete("main", "        Runnable run = Good::|\n", "empty", "new")
    complete("main", "        fo|\n", "for", "fori for with an index", "iter for each")
    # The names of all classes are read aside the first time.
    end = time.time() + 20
    folder = f"{os.environ['HOME']}/Library/Application Support/aio-java/names"
    while not [name for name in os.listdir(folder) if not name.endswith(".tmp")] and time.time() < end:
        time.sleep(0.2)
    found = complete("main", "        ArrayL|\n", "ArrayList java.util")
    wanted = [{"from": len("package sample.app;\n\n"), "insert": "import java.util.ArrayList;\n"}]
    tell("import in its place", found.get("ArrayList java.util", {}).get("edits") == wanted, found.get("ArrayList java.util"))
    found = complete("main", "        Strin|\n", "String java.lang", "StringUtils org.apache.commons.lang3")
    tell("no import twice", not any("edits" in item for key, item in found.items() if key in ("String java.lang", "StringUtils org.apache.commons.lang3")), found)
    complete("main", "        CoBu|\n", without=["ConcurrentHashMap"])
    complete("main", "    private Per|", "Person sample.core")
    complete("main", "    @Overr|\n", "Override java.lang", without=["OverridingMethodsMustInvokeSuper"], before="class Good {\n")
    complete("main", "import org.apache.commons.|\n", "lang3", name="BadJdk", before="package sample.app;\n\n")
    complete("main", "import sample.core.|\n", "Person", name="BadJdk", before="package sample.app;\n\n")
    complete("locked", "        people.|\n", "size ()")

    source("main", "Good", "StringUtils", 13, None, ".jar/org/apache/commons/lang3/StringUtils.java", "class StringUtils")
    source("main", "Good", "upperCase", 13, "StringUtils", "StringUtils.java", "String upperCase(")
    found = source("main", "Good", "List", 10, None, "java.base/java/util/List.java", "interface List<")
    # From there it goes on.
    line = next(number for number, text in enumerate(found["text"].split("\n"), 1) if "extends SequencedCollection<" in text or "extends Collection<" in text)
    word = "SequencedCollection" if "SequencedCollection<" in found["text"].split("\n")[line - 1] else "Collection"
    further = ask(do="source", project=f"{work}/main", path=None, text=None, name=word, line=line, qualifier=None, key=found["key"])
    tell("from one library to the next", isinstance(further, dict) and further["title"].endswith(f"/{word}.java"), str(further)[:300])
    source("main", "Good", "Person", 10, None, None, "")
    source("locked", "Good", "List", 10, None, "java.base/java/util/List.java", "interface List<")

service.stdin.close()
tell("ends with the app", service.wait(10) == 0, None)
sys.exit(failed)
