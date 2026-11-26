package com.plux.login.importer.authme;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Immutable import statistics; unknown password algorithms are reported separately. */
public final class ImportReport {
    private final int total;
    private final int imported;
    private final int skipped;
    private final int conflicts;
    private final int failed;
    private final int requiresReset;
    private final Map<String, Integer> algorithmDistribution;
    private final List<String> messages;

    public ImportReport(int total, int imported, int skipped, int conflicts, int failed,
                        int requiresReset, Map<String, Integer> algorithmDistribution,
                        List<String> messages) {
        this.total = total;
        this.imported = imported;
        this.skipped = skipped;
        this.conflicts = conflicts;
        this.failed = failed;
        this.requiresReset = requiresReset;
        this.algorithmDistribution = Collections.unmodifiableMap(
                new LinkedHashMap<>(algorithmDistribution));
        this.messages = Collections.unmodifiableList(new ArrayList<>(messages));
    }

    public ImportReport(int total, int imported, int skipped, int conflicts, int failed,
                        Map<String, Integer> algorithmDistribution, List<String> messages) {
        this(total, imported, skipped, conflicts, failed, 0, algorithmDistribution, messages);
    }

    public int getTotal() { return total; }
    public int getImported() { return imported; }
    public int getSkipped() { return skipped; }
    public int getConflicts() { return conflicts; }
    public int getFailed() { return failed; }
    public int getRequiresReset() { return requiresReset; }
    public Map<String, Integer> getAlgorithmDistribution() { return algorithmDistribution; }
    public Map<String, Integer> getAlgorithms() { return algorithmDistribution; }
    public List<String> getMessages() { return messages; }

    static ImportReport empty() {
        return new ImportReport(0, 0, 0, 0, 0, 0,
                Collections.<String, Integer>emptyMap(), Collections.<String>emptyList());
    }

    static final class Builder {
        private int total;
        private int imported;
        private int skipped;
        private int conflicts;
        private int failed;
        private int requiresReset;
        private final Map<String, Integer> algorithms = new LinkedHashMap<>();
        private final List<String> messages = new ArrayList<>();

        void row() { total++; }
        void imported() { imported++; }
        void skipped() { skipped++; }
        void conflict() { conflicts++; }
        void failed() { failed++; }
        void requiresReset() { requiresReset++; }

        void algorithm(String algorithm) {
            Integer previous = algorithms.get(algorithm);
            algorithms.put(algorithm, previous == null ? 1 : previous + 1);
        }

        void message(String message) {
            if (messages.size() < 50) messages.add(message);
            else if (messages.size() == 50) messages.add("更多导入消息已省略，请查看统计数量。");
        }

        ImportReport build() {
            return new ImportReport(total, imported, skipped, conflicts, failed, requiresReset,
                    algorithms, messages);
        }
    }
}
