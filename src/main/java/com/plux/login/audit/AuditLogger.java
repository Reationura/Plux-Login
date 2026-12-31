package com.plux.login.audit;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Bounded management audit trail. Secrets must never be included in details. */
public final class AuditLogger {
    private static final int MEMORY_LIMIT = 200;
    private final Deque<String> recent = new ArrayDeque<>();
    private final Logger logger;

    public AuditLogger(File dataFolder) throws IOException {
        File directory = new File(dataFolder, "logs");
        if (!directory.exists() && !directory.mkdirs()) throw new IOException("无法创建审计日志目录");
        logger = Logger.getLogger("PluxLogin-Audit-" + System.identityHashCode(this));
        logger.setUseParentHandlers(false);
        FileHandler handler = new FileHandler(new File(directory, "audit-%g.log").getPath(), 1_048_576, 5, true);
        handler.setEncoding("UTF-8");
        handler.setFormatter(new Formatter() {
            @Override public String format(LogRecord record) { return record.getMessage() + System.lineSeparator(); }
        });
        logger.addHandler(handler);
        logger.setLevel(Level.INFO);
    }

    public synchronized void log(String actor, String action, String target, boolean success, String details) {
        String entry = Instant.now().toString() + " | " + safe(actor) + " | " + safe(action)
                + " | target=" + safe(target) + " | " + (success ? "SUCCESS" : "FAILED")
                + (details == null || details.isEmpty() ? "" : " | " + safe(details));
        recent.addLast(entry);
        while (recent.size() > MEMORY_LIMIT) recent.removeFirst();
        logger.info(entry);
    }

    public synchronized List<String> recent(int limit) {
        List<String> all = new ArrayList<>(recent);
        if (all.isEmpty()) return new ArrayList<>();
        int count = Math.max(1, Math.min(limit, all.size()));
        return new ArrayList<>(all.subList(all.size() - count, all.size()));
    }

    public void close() {
        for (java.util.logging.Handler handler : logger.getHandlers()) {
            handler.close();
            logger.removeHandler(handler);
        }
    }

    private String safe(String value) {
        return value == null ? "-" : value.replace('\n', ' ').replace('\r', ' ').replace("|", "/");
    }
}
