package com.plux.login.audit;

import java.io.File;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Regression tests for the bounded in-memory audit trail. */
public class AuditLoggerTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void recentOnEmptyTrailReturnsEmptyListInsteadOfThrowing() throws Exception {
        File data = folder.newFolder("plux-empty");
        AuditLogger logger = new AuditLogger(data);
        try {
            assertTrue(logger.recent(50).isEmpty());
            assertTrue(logger.recent(1).isEmpty());
        } finally {
            logger.close();
        }
    }

    @Test
    public void recentReturnsLatestEntriesBoundedByLimitAndSanitizesDelimiters() throws Exception {
        File data = folder.newFolder("plux-bounded");
        AuditLogger logger = new AuditLogger(data);
        try {
            logger.log("actor|name", "TEST_ACTION", "target", true, "line1\nline2");
            logger.log("actor2", "SECOND", "t2", false, "");
            logger.log("actor3", "THIRD", "t3", true, "ok");
            List<String> latestTwo = logger.recent(2);
            assertEquals(2, latestTwo.size());
            assertTrue(latestTwo.get(0).contains("SECOND"));
            assertTrue(latestTwo.get(1).contains("THIRD"));
            List<String> all = logger.recent(100);
            assertEquals(3, all.size());
            assertTrue(all.get(0).contains("actor/name"));
            assertFalse("newlines must not break one-entry-per-line audit logs", all.get(0).contains("\n"));
        } finally {
            logger.close();
        }
    }
}
