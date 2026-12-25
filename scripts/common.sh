# Used by the other scripts. The bash of macOS is version 3.2.

# Not in the folder of the plugin: an update replaces that one.
data="$HOME/Library/Application Support/aio-java"
downloads="$data/jdks"
plugin="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
list=https://corretto.github.io/corretto-downloads/latest_links/indexmap_with_checksum.json

# What was started in the project that this runs in; see running.sh.
running="$data/running/$(pwd -P | shasum | cut -c1-24)"

# When a program was started. Together with its number that tells it from all others.
began() {
  LC_ALL=C /bin/ps -o lstart= -p "$1" 2> /dev/null || true
}

fail() {
  echo "$1" >&2
  exit 1
}

# All JDKs on this Mac, each as: source, version, vendor, home. The version is read from "release", as starting
# each of them takes time.
jdks() {
  local folder home source version vendor real seen=$'\n'
  for folder in "$downloads"/* "$HOME"/Library/Java/JavaVirtualMachines/* /Library/Java/JavaVirtualMachines/* \
    "$HOME"/.sdkman/candidates/java/* "$HOME"/.jdks/* "$HOME"/.gradle/jdks/* "$HOME"/.gradle/jdks/*/* \
    /opt/homebrew/opt/openjdk* /usr/local/opt/openjdk*; do
    home="$folder"
    [ -d "$folder/Contents/Home" ] && home="$folder/Contents/Home"
    [ -d "$folder/libexec/openjdk.jdk/Contents/Home" ] && home="$folder/libexec/openjdk.jdk/Contents/Home"
    # Without a compiler it is only a JRE.
    [ -x "$home/bin/javac" ] || continue
    real="$(cd "$home" && pwd -P)"
    case "$seen" in *$'\n'"$real"$'\n'*) continue ;; esac
    seen="$seen$real"$'\n'
    if [ -f "$home/release" ]; then
      version="$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$home/release")"
      vendor="$(sed -n 's/^IMPLEMENTOR="\(.*\)"$/\1/p' "$home/release")"
    else
      # Such as version 8 of Amazon.
      version="$(plutil -extract JavaVM.JVMVersion raw -o - "$home/../Info.plist" 2> /dev/null)" || continue
      vendor="$(plutil -extract JavaVM.JVMVendor raw -o - "$home/../Info.plist" 2> /dev/null)" || vendor=""
    fi
    [ -n "$version" ] || continue
    case "$folder" in
      "$downloads"/*) source=Downloaded ;;
      */.sdkman/*) source=SDKMAN ;;
      */homebrew/* | /usr/local/*) source=Homebrew ;;
      */.gradle/*) source=Gradle ;;
      *) source=Installed ;;
    esac
    printf '%s\t%s\t%s\t%s\n' "$source" "$version" "${vendor:--}" "$home"
  done
}

# 8 for 1.8.0_492, and 21 for 21.0.12.
major() {
  local version="${1#1.}"
  echo "${version%%[!0-9]*}"
}

# The newest JDK that is at least 17, to run the part of the plugin that is written in Java.
own_jdk() {
  local source version vendor home number best=0 found=""
  while IFS=$'\t' read -r source version vendor home; do
    number="$(major "$version")"
    if [ "${number:-0}" -ge 17 ] && [ "$number" -gt "$best" ]; then
      best="$number"
      found="$home"
    fi
  done <<< "$1"
  echo "$found"
}
