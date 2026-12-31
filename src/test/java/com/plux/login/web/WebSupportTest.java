package com.plux.login.web;

import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

/** Regression tests for HTTP primitives shared by the REST API and local console. */
public class WebSupportTest {

    @Test
    public void rateLimiterAllowsExactlyConfiguredRequestsPerWindow() {
        WebSupport.RateLimiter limiter = new WebSupport.RateLimiter(2, 60_000L);
        assertTrue(limiter.allow("1.2.3.4"));
        assertTrue(limiter.allow("1.2.3.4"));
        assertFalse("third request in the same window must be rejected", limiter.allow("1.2.3.4"));
        assertTrue("other clients keep their own window", limiter.allow("5.6.7.8"));
    }

    @Test
    public void queryParsingDecodesAndCapsDuplicateKeys() throws Exception {
        Map<String, List<String>> query = WebSupport.query("offset=0&search=a%20b&tag=1&tag=2&tag=3"
                + "&tag=4&tag=5&tag=6&tag=7&tag=8&tag=9&tag=10");
        assertEquals("0", WebSupport.parameter(query, "offset", null));
        assertEquals("a b", WebSupport.parameter(query, "search", null));
        assertEquals("values for one key are capped", 8, query.get("tag").size());
        assertNull(WebSupport.parameter(query, "missing", null));
    }

    @Test
    public void intParameterRejectsOutOfRangeAndNonNumericValues() throws Exception {
        Map<String, List<String>> query = WebSupport.query("limit=100&bad=abc&high=999");
        assertEquals(100, WebSupport.intParameter(query, "limit", 50, 1, 100));
        try {
            WebSupport.intParameter(query, "bad", 50, 1, 100);
            fail("non-numeric value must be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            WebSupport.intParameter(query, "high", 50, 1, 100);
            fail("out-of-range value must be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void constantTimeEqualsHandlesNullAndMismatch() {
        assertTrue(WebSupport.constantTimeEquals("secret", "secret"));
        assertFalse(WebSupport.constantTimeEquals("secret", "secreT"));
        assertFalse(WebSupport.constantTimeEquals(null, "secret"));
        assertFalse(WebSupport.constantTimeEquals("secret", null));
    }
}
