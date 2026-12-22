#!/usr/bin/env bash
# ============================================================
#  DocLens build script (macOS / Linux / WSL)
#  Requires only a JDK (17+). No Maven, no Gradle, no deps.
#
#  Usage:
#    ./build.sh        compile + run self-tests + package jar
#    ./build.sh test   compile only
# ============================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
OUT="$ROOT/build"
CLASSES="$OUT/classes"
TEST_CLASSES="$OUT/test-classes"
JAR="$OUT/doclens.jar"

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
  JAVAC="$JAVA_HOME/bin/javac"
  JAR_TOOL="$JAVA_HOME/bin/jar"
  JAVA="$JAVA_HOME/bin/java"
else
  JAVAC="javac"
  JAR_TOOL="jar"
  JAVA="java"
fi

# POSIX classpath separator is ':' (Windows uses ';')
CP_SEP=":"

mkdir -p "$OUT"

# 使用相对路径 + 正斜杠：同一份脚本在 Linux、macOS 与 Windows(WSL/cygwin) 下都能工作
cd "$ROOT"

echo "==> Compiling main sources"
rm -rf "$CLASSES"
mkdir -p "$CLASSES"
find src/main/java -name '*.java' > build/sources.txt
"$JAVAC" -encoding UTF-8 -d build/classes @build/sources.txt
echo "    $(wc -l < build/sources.txt) source files"

echo "==> Packaging jar"
rm -f "$JAR"
"$JAR_TOOL" --create --file build/doclens.jar --main-class io.github.doclens.cli.Cli -C build/classes .
echo "    build/doclens.jar"

if [[ "${1:-}" == "test" ]]; then
  exit 0
fi

echo "==> Compiling and running self-tests"
rm -rf "$TEST_CLASSES"
mkdir -p "$TEST_CLASSES"
find src/test/java -name '*.java' > build/test-sources.txt
"$JAVAC" -encoding UTF-8 -cp build/classes -d build/test-classes @build/test-sources.txt
"$JAVA" "-Dfile.encoding=UTF-8" -cp "build/classes$CP_SEP$TEST_CLASSES" io.github.doclens.test.SelfTest

echo "==> Done"
echo "    Run: java -jar $JAR --help"
