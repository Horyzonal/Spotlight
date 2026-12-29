import zone.hory.spotlight.core.Entry;
import zone.hory.spotlight.core.Fuzzy;
import zone.hory.spotlight.core.FuzzyIndex;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import kotlin.jvm.functions.Function0;

/** Synthetic microbenchmark, not a substitute for profiling an actual catalog. */
public class FuzzyBenchmark {
    private static volatile int sink;
    private static final Function0<Boolean> NOT_CANCELLED = () -> false;
    private static final String[] MATERIALS = {"oak", "diamond", "iron", "copper", "stone", "gold", "spruce", "redstone"};
    private static final String[] ITEMS = {"sword", "pickaxe", "block", "stairs", "helmet", "chestplate", "shovel", "door"};

    private static List<Entry> entries(int size) {
        List<Entry> result = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            String title = MATERIALS[i % 8] + " " + ITEMS[(i / 8) % 8];
            String id = "namespace" + (i % 120) + ":" + title.replace(' ', '_') + "_" + i;
            result.add(new Entry(id, title, "", id));
        }
        return result;
    }

    private static void report(int size, String stage, long[] samples) {
        Arrays.sort(samples);
        int n = samples.length;
        double median = (samples[(n - 1) / 2] / 2.0 + samples[n / 2] / 2.0) / 1_000_000.0;
        double p95 = samples[(int) Math.ceil(n * 0.95) - 1] / 1_000_000.0;
        System.out.printf(Locale.ROOT, "%d,%s,%d,%.3f,%.3f%n", size, stage, n, median, p95);
    }

    public static void main(String[] args) {
        int size = Integer.parseInt(args[0]);
        int warmups = Integer.parseInt(args[1]);
        int count = Integer.parseInt(args[2]);
        if (size <= 0 || warmups < 0 || count < 1) throw new IllegalArgumentException("invalid benchmark arguments");
        long[][] samples = new long[4][count];
        for (int run = -warmups; run < count; run++) {
            long start = System.nanoTime();
            List<Entry> entries = entries(size);
            long created = System.nanoTime();
            long generation = run;
            FuzzyIndex index = FuzzyIndex.Companion.create(entries, generation);
            while (!index.isComplete()) index = index.step(1000, size, () -> generation);
            long indexed = System.nanoTime();
            List<Entry> result = index.search("diamond sword", Set.of(), List.of(), 60, NOT_CANCELLED);
            long queried = System.nanoTime();
            List<Entry> sorted = new ArrayList<>(result);
            sorted.sort(Comparator.comparing(Entry::getTitle).thenComparing(Entry::getId));
            long sortedAt = System.nanoTime();
            if (result.isEmpty() || !result.equals(Fuzzy.INSTANCE.search("diamond sword", entries, Set.of(), List.of(), 60, NOT_CANCELLED))) {
                throw new AssertionError("indexed search mismatch");
            }
            sink += sorted.size();
            if (run >= 0) {
                samples[0][run] = created - start;
                samples[1][run] = indexed - created;
                samples[2][run] = queried - indexed;
                samples[3][run] = sortedAt - queried;
            }
        }
        String[] names = {"entry_creation", "index_create_and_normalize", "first_indexed_query_including_ranking_and_sort", "result_sort_proxy"};
        for (int i = 0; i < names.length; i++) report(size, names[i], samples[i]);
    }
}
