package dev.catchdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import java.util.Arrays;
import java.util.Collections;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The options as Java code writes them, as catch.dev/docs/android shows them. A Kotlin change
 * that breaks a Java spelling (a missing @JvmStatic, a renamed accessor) stops this compiling.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class JavaApiTest {
    /** Compiled, not run: these act on a real app, the network or the outbox. */
    @SuppressWarnings("unused")
    private static void compiledOnly(Context context) {
        CatchDev.start(context, "ck_your_key");
        CatchDev.recordFailedRequest("GET", "https://api.example.com/cart", 500);
        CatchDev.presentReporter();
        CatchDev.reset();
    }

    @After
    public void restoreDefaults() {
        CatchDev.setUser(null, null);
        CatchDev.setMetadata(Collections.<String, String>emptyMap());
        CatchDev.setEnvironment(null);
        CatchDev.setScreen(null);
        CatchDev.setAreas(CatchDev.DEFAULT_AREAS);
        CatchDev.setContactFieldEnabled(false);
        CatchDev.setReporterAppearance(ReporterAppearance.AUTOMATIC);
        CatchDev.setScreenshotAttachmentEnabled(true);
        CatchDev.setAutomaticBreadcrumbsEnabled(true);
        CatchDev.setNetworkCaptureEnabled(false);
        CatchDev.setShakeToReportEnabled(true);
        CatchDev.setShakeHintEnabled(true);
        CatchDev.setShakeHintIntervalDays(7);
        CatchDev.setOnFeedbackSentListener(null);
        CatchDev.setDebugLoggingEnabled(false);
    }

    @Test
    public void everyOptionHasAJavaSpelling() {
        CatchDev.setUser("123", "user@example.com");
        CatchDev.setUser("123"); // the id alone: no email goes to Catch
        CatchDev.setUserEmail("user@example.com");
        CatchDev.setReporterAppearance(ReporterAppearance.DARK);
        CatchDev.setMetadata(Collections.singletonMap("screen", "Checkout"));
        CatchDev.putMetadata("cartId", "42");
        CatchDev.setEnvironment("production");
        CatchDev.setScreen("Checkout");
        CatchDev.setAreas(Arrays.asList("Checkout", "Search"));
        CatchDev.setContactFieldEnabled(true);
        CatchDev.setScreenshotAttachmentEnabled(false);
        CatchDev.setAutomaticBreadcrumbsEnabled(false);
        CatchDev.setNetworkCaptureEnabled(true);
        CatchDev.setShakeToReportEnabled(false);
        CatchDev.setShakeHintEnabled(true);
        CatchDev.setShakeHintIntervalDays(30);
        CatchDev.setOnFeedbackSentListener((ok, id, error) -> { });
        CatchDev.setDebugLoggingEnabled(true);

        assertEquals(Arrays.asList("Checkout", "Search"), CatchDev.getAreas());
        assertTrue(CatchDev.isContactFieldEnabled());
        assertFalse(CatchDev.isScreenshotAttachmentEnabled());
        assertFalse(CatchDev.isAutomaticBreadcrumbsEnabled());
        assertTrue(CatchDev.isNetworkCaptureEnabled());
        assertFalse(CatchDev.isShakeToReportEnabled());
        assertTrue(CatchDev.isShakeHintEnabled());
        assertEquals(30, CatchDev.getShakeHintIntervalDays());
        CatchDev.setShakeHintIntervalDays(-3); // a negative interval is 0: every launch
        assertEquals(0, CatchDev.getShakeHintIntervalDays());
        assertTrue(CatchDev.isDebugLoggingEnabled());
        assertEquals(4, CatchDev.DEFAULT_AREAS.size());
    }

    @Test
    public void aTraceparentHasAJavaSpelling() {
        String sampled = CatchDev.traceparent();
        String unsampled = CatchDev.traceparent(false);
        assertTrue(sampled, sampled.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"));
        assertTrue(unsampled, unsampled.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-00"));
    }
}
