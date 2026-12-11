package com.hippo.anotherviewer.client;

import com.hippo.anotherviewer.client.exception.SiteException;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins [SiteEngine.throwIfBanned] behavior: EH IP-ban pages must surface as
 * SiteException (message carries "rate" so the web layer classifies it as
 * throttling), while normal and empty pages pass through untouched.
 */
public class SiteEngineBanDetectionTest {

    private static final String BAN_BODY = "<html><head><title>Sad Panda</title></head><body>"
            + "Your IP address has been temporarily banned for excessive pageloads which "
            + "indicates scripted or automated collection of images. The ban expires in "
            + "8 hours and 41 minutes</body></html>";

    private static void invokeThrowIfBanned(String body) throws Throwable {
        Method m = SiteEngine.class.getDeclaredMethod("throwIfBanned", String.class);
        m.setAccessible(true);
        try {
            m.invoke(null, body);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    public void banPageThrowsSiteExceptionWithRateMarker() {
        try {
            invokeThrowIfBanned(BAN_BODY);
            fail("ban page must throw SiteException");
        } catch (SiteException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("rate"));
        } catch (Throwable t) {
            throw new AssertionError("unexpected exception type: " + t, t);
        }
    }

    @Test
    public void normalPagePassesThrough() throws Throwable {
        invokeThrowIfBanned("<html><body>gallery list</body></html>");
    }

    @Test
    public void emptyPagePassesThrough() throws Throwable {
        invokeThrowIfBanned("");
    }
}
