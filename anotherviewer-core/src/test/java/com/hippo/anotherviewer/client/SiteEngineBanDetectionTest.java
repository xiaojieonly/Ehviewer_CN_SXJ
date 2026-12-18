package com.hippo.anotherviewer.client;

import com.hippo.anotherviewer.client.exception.SiteException;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins [SiteEngine.throwIfBanned] behavior: EH IP-ban pages must surface as
 * SiteException (message carries "rate" so the web layer classifies it as
 * throttling), while normal and empty pages pass through untouched. Ban pages
 * with a "ban expires in ..." phrase must keep that snippet in the exception
 * message so EhAvailabilityService can parse the real TTL.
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

    private static SiteException expectBan(String body) {
        try {
            invokeThrowIfBanned(body);
            fail("ban page must throw SiteException");
            return null;
        } catch (SiteException e) {
            return e;
        } catch (AssertionError e) {
            throw e;
        } catch (Throwable t) {
            throw new AssertionError("unexpected exception type: " + t, t);
        }
    }

    private static void assertWellFormedSurrogates(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue("unpaired high surrogate at " + i,
                        i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1)));
                i++;
            } else if (Character.isLowSurrogate(c)) {
                fail("unpaired low surrogate at " + i);
            }
        }
    }

    @Test
    public void banPageThrowsSiteExceptionWithRateMarker() {
        SiteException e = expectBan(BAN_BODY);
        String message = e.getMessage();
        assertTrue(message, message.contains("temporarily banned"));
        assertTrue(message, message.contains("rate"));
        assertTrue(message, message.contains("ban expires in 8 hours and 41 minutes"));
        assertTrue(message, message.length() <= 300);
        assertFalse(message, message.contains("<"));
    }

    @Test
    public void banPageWithoutExpiryStillThrowsWithRateMarker() {
        SiteException e = expectBan("<html><head><title>Sad Panda</title></head><body>"
                + "Your IP address has been temporarily banned for excessive pageloads which "
                + "indicates scripted or automated collection of images.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("temporarily banned"));
        assertTrue(message, message.contains("rate"));
        assertFalse(message, message.contains("ban expires in"));
    }

    @Test
    public void excessivePageloadsWithoutBanPhraseStillThrows() {
        SiteException e = expectBan("<html><body>Blocked for excessive pageloads.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("temporarily banned"));
        assertTrue(message, message.contains("rate"));
    }

    @Test
    public void excessiveRequestRatePageKeepsExpiryAndRateMarker() {
        SiteException e = expectBan("<html><body>Blocked due to excessive request rate. "
                + "The ban expires in 5 minutes and 12 seconds.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("rate"));
        assertTrue(message, message.contains("ban expires in 5 minutes and 12 seconds"));
    }

    @Test
    public void banExpiryPhraseIsFoundCaseInsensitively() {
        SiteException e = expectBan("<html><body>Your IP address has been TEMPORARILY BANNED. "
                + "THE BAN EXPIRES IN 8 HOURS AND 41 MINUTES</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("rate"));
        assertTrue(message, message.contains("ban expires in 8 hours and 41 minutes"));
    }

    @Test
    public void banMessageUsesBoundedPlainTextSnippet() {
        SiteException e = expectBan("<html><body><p>Your IP address has been temporarily banned "
                + "for excessive pageloads. The <b>ban expires in 8 hours and 41 minutes</b>. "
                + "lorem ipsum dolor sit amet consectetur adipiscing elit "
                + "TAIL_OUTSIDE_SNIPPET</p></body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("ban expires in 8 hours and 41 minutes"));
        assertTrue(message, message.length() <= 300);
        assertFalse(message, message.contains("<"));
        assertFalse(message, message.contains("TAIL_OUTSIDE_SNIPPET"));
    }

    @Test
    public void excessiveRequestRateOnlyPageStillThrowsWithRateMarker() {
        SiteException e = expectBan("<html><body>Request blocked: excessive request rate.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("temporarily banned"));
        assertTrue(message, message.contains("rate"));
        assertFalse(message, message.contains("ban expires in"));
    }

    @Test
    public void taggedBanExpiryPhraseIsRecoveredFromPlainText() {
        // 原始 HTML 里短语被标签拆开，但去标签文本连续 → 仍能提取 TTL。
        SiteException e = expectBan("<html><body>Your IP address has been temporarily banned. "
                + "The <b>ban</b> expires in 8 hours and 41 minutes.</body></html>");
        assertTrue(e.getMessage(), e.getMessage().contains("ban expires in 8 hours and 41 minutes"));
    }

    @Test
    public void banExpirySnippetCoversDaysCommasAndAnd() {
        SiteException e = expectBan("<html><body>Your IP address has been temporarily banned. "
                + "This ban expires in 1 day, 2 hours, and 3 minutes. You may come back later.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("ban expires in 1 day, 2 hours, and 3 minutes"));
        assertTrue(message, message.contains("rate"));
    }

    @Test
    public void banExpirySnippetStopsBeforeUnrelatedTrailingNumbers() {
        // 短语之后的无关数字+单位不能被拼进片段（web 侧 parseBanRemainingMs 会把
        // 片段内所有 "N unit" 累加）：只保留到期短语本身。
        SiteException e = expectBan("<html><body>Your IP address has been temporarily banned. "
                + "The ban expires in 10 minutes. Please wait 30 minutes before trying another gallery.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("ban expires in 10 minutes"));
        assertFalse(message, message.contains("30 minutes"));
    }

    @Test
    public void banExpirySnippetNormalisesWhitespaceAndNbsp() {
        SiteException e = expectBan("<html><body>Your IP address has been temporarily banned.\n"
                + "The&nbsp;ban expires in&nbsp;8 hours\nand 41&nbsp;minutes.</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("ban expires in 8 hours and 41 minutes"));
        assertFalse(message, message.contains("\n"));
        assertFalse(message, message.contains("\u00A0"));
    }

    @Test
    public void banExpirySnippetTruncationIsSurrogateSafe() {
        // "ban expires in " (15) + 64 个 A = 79 个 UTF-16 code unit，第 80 个恰好是
        // emoji 的高代理：80 字符窗口必须整体舍弃该代理对，不能留下半个字符。
        SiteException e = expectBan("<html><body>ban expires in " + "A".repeat(64)
                + "\uD83D\uDE00\uD83D\uDE00 more text after the window</body></html>");
        String message = e.getMessage();
        assertTrue(message, message.contains("ban expires in"));
        assertTrue(message, message.length() <= 300);
        assertFalse(message, message.contains("\uD83D\uDE00"));
        assertWellFormedSurrogates(message);
    }

    @Test
    public void ordinaryErrorPagesPassThrough() throws Throwable {
        invokeThrowIfBanned("<html><head><title>404 Not Found</title></head><body><h1>Not Found</h1>"
                + "<p>The requested URL was not found on this server.</p></body></html>");
        invokeThrowIfBanned("<html><head><title>403 Forbidden</title></head><body><h1>Forbidden</h1>"
                + "<p>You don't have permission to access this resource.</p></body></html>");
    }

    @Test
    public void normalPagePassesThrough() throws Throwable {
        invokeThrowIfBanned("<html><body>gallery list</body></html>");
    }

    @Test
    public void nullPagePassesThrough() throws Throwable {
        invokeThrowIfBanned(null);
    }

    @Test
    public void emptyPagePassesThrough() throws Throwable {
        invokeThrowIfBanned("");
    }
}
