#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
root=$(pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/spotlight-synthetic.XXXXXX")
trap 'rm -rf "$tmp"' EXIT HUP INT TERM
compiler=$(find .gradle-user-home/wrapper/dists -path '*/gradle-9.9.0/lib/kotlin-compiler-embeddable-2.4.21-min.jar' -print -quit)
if [ -z "$compiler" ]; then echo 'Gradle 9.9.0 Kotlin compiler missing; run ./gradlew first.' >&2; exit 1; fi
lib="$root/$(dirname "$compiler")"
stdlib="$lib/kotlin-stdlib-2.4.21.jar"
core=core/src/main/kotlin/zone/hory/spotlight/core
java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$stdlib" -d "$tmp" "$core/Core.kt" "$core/FuzzyIndex.kt" "$core/SearchOperators.kt"
# Adapt the standalone Java harness to the current Kotlin signatures without changing it.
sed -e 's/new Entry(id, title, "", id)/new Entry(id, title, "", id, List.of())/' \
    -e 's/60, NOT_CANCELLED);/60, NOT_CANCELLED, entry -> true, entry -> List.of());/' \
    scripts/lib/FuzzyBenchmark.java > "$tmp/FuzzyBenchmark.java"
javac -cp "$tmp:$stdlib" -d "$tmp" "$tmp/FuzzyBenchmark.java"
printf '# Synthetic deterministic catalog; 5 warmups, 30 fresh catalogs per size; one JVM per size.\n'
printf '# First query includes ranking and production top-k sorting; sort proxy is a separate title/id sort of returned entries, not production sorting.\n'
printf '# Index includes snapshot creation, field normalization and word splitting. Entry creation excludes indexing.\n'
printf '# p50 midpoint median; p95 nearest-rank. Timings include allocation, JIT and GC effects; no real catalog, UI, concurrent load or cold JVM startup.\n'
java -version 2>&1 | sed 's/^/# /'
uname -a | sed 's/^/# /'
printf 'size,stage,samples,p50_ms,p95_ms\n'
for size in 1500 20000; do
    java -Xms512m -Xmx512m -cp "$tmp:$stdlib" FuzzyBenchmark "$size" 5 30
done
