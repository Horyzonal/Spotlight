#!/bin/sh
# Tests cause lag horribly on low end machines
# Standalone benchmark; requires Java, Git, and the Gradle distribution downloaded by ./gradlew.
set -eu
cd "$(dirname "$0")/../.."
root=$(pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/spotlight-fuzzy.XXXXXX")
trap 'rm -rf "$tmp"' EXIT HUP INT TERM
lib=$(find .gradle-user-home/wrapper/dists -path '*/gradle-9.9.0/lib/kotlin-compiler-embeddable-2.4.21-min.jar' -print -quit)
if [ -z "$lib" ]; then echo 'Gradle 9.9.0 Kotlin compiler missing; run ./gradlew first.' >&2; exit 1; fi
lib=$(dirname "$lib")
stdlib="$root/$lib/kotlin-stdlib-2.4.21.jar"
mkdir -p "$tmp/head" "$tmp/current"
core=core/src/main/kotlin/zone/hory/spotlight/core
# Historical revisions may use a different package or source root.
head_source=$(git ls-tree -r --name-only HEAD | grep -E '^(core/)?src/main/kotlin/.*/core/Core.kt$' | sed -n '1p')
if [ -z "$head_source" ]; then echo 'Core.kt missing from HEAD.' >&2; exit 1; fi
git show "HEAD:$head_source" | sed 's/^package .*/package zone.hory.spotlight.core/' > "$tmp/head/Core.kt"
cp "$core/Core.kt" "$tmp/current/Core.kt"
for version in head current; do
  java -cp "$root/$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath "$stdlib" -d "$tmp/$version" "$tmp/$version/Core.kt"
done
cat > "$tmp/Bench.java" <<'JAVA'
import zone.hory.spotlight.core.Entry;
import zone.hory.spotlight.core.Fuzzy;
import java.lang.reflect.Method;
import java.util.*;

public class Bench {
    static volatile int sink;
    static final Method search = Arrays.stream(Fuzzy.class.getMethods()).filter(m -> m.getName().equals("search")).findFirst().orElseThrow();
    static List<Entry> data(int n) {
        List<Entry> entries = new ArrayList<>(n);
        String[] materials = {"oak", "diamond", "iron", "copper", "stone", "gold", "spruce", "redstone"};
        String[] items = {"sword", "pickaxe", "block", "stairs", "helmet", "chestplate", "shovel", "door"};
        for (int i = 0; i < n; i++) {
            String name = materials[i % materials.length] + " " + items[(i / materials.length) % items.length];
            String namespace = i < 1500 ? "minecraft" : "mod" + (i % 120);
            String id = namespace + ":" + name.replace(' ', '_') + "_" + i;
            entries.add(new Entry(id, name, "", id, Collections.emptyList()));
        }
        return entries;
    }
    static List<?> run(String query, List<Entry> data) throws Exception {
        Object[] args = search.getParameterCount() == 5
            ? new Object[]{query, data, Collections.emptySet(), Collections.emptyList(), 60}
            : new Object[]{query, data, Collections.emptySet(), Collections.emptyList(), 60, (kotlin.jvm.functions.Function0<Boolean>) () -> false};
        return (List<?>) search.invoke(Fuzzy.INSTANCE, args);
    }
    public static void main(String[] args) throws Exception {
        int n = Integer.parseInt(args[0]); String query = args[1]; String mode = args[2];
        List<Entry> entries = data(n);
        if (mode.equals("warm")) for (int i = 0; i < 50; i++) sink += run(query, entries).size();
        int count = mode.equals("warm") ? 60 : 1;
        for (int i = 0; i < count; i++) {
            long start = System.nanoTime(); List<?> result = run(query, entries); long elapsed = System.nanoTime() - start;
            sink += result.size();
            System.out.println(elapsed + "," + result.size());
        }
    }
}
JAVA
javac -cp "$tmp/current:$stdlib" -d "$tmp" "$tmp/Bench.java"
echo "# HEAD $(git rev-parse HEAD); current Core.kt $(git hash-object "$core/Core.kt")"
echo "# JVM flags: -Xms512m -Xmx512m; synthetic entries; 50 warmups + 60 samples per warm fork; cold = first search in fresh JVM with fresh entries"
echo "# 3 warm forks and 10 cold forks per cell; timings exclude entry construction; first search includes lazy search-field initialization"
java -version 2>&1 | sed 's/^/# /'
uname -a | sed 's/^/# /'
if command -v sysctl >/dev/null 2>&1; then sysctl -n machdep.cpu.brand_string hw.memsize | sed 's/^/# /'; fi
echo 'version,size,query,mode,samples,median_ms,p95_ms,result_count'
for size in 1500 20000; do
  for query in 'diamond sword' 'diamnod sword' 'qzxvqq'; do
    for mode in cold warm; do
      for version in head current; do
        : > "$tmp/results"
        forks=10; [ "$mode" = warm ] && forks=3
        i=0
        while [ "$i" -lt "$forks" ]; do
          java -Xms512m -Xmx512m -cp "$tmp:$tmp/$version:$stdlib" Bench "$size" "$query" "$mode" >> "$tmp/results"
          i=$((i + 1))
        done
        awk -F, '{print $1}' "$tmp/results" | sort -n > "$tmp/sorted"
        awk -F, 'NR==1 { n=$2 } $2!=n { exit 1 } END { print n }' "$tmp/results" > "$tmp/count"
        awk -v v="$version" -v s="$size" -v q="$query" -v m="$mode" -v count="$(cat "$tmp/count")" '{ a[NR]=$1 } END { mid=(NR%2 ? a[(NR+1)/2] : (a[NR/2]+a[NR/2+1])/2); p=int((95*NR+99)/100); printf "%s,%s,%s,%s,%d,%.3f,%.3f,%s\n",v,s,q,m,NR,mid/1000000,a[p]/1000000,count }' "$tmp/sorted"
      done
    done
  done
done
