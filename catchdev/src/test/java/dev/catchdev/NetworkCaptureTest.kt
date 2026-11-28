package dev.catchdev

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * What is kept of a failed request the host records: method, `scheme://host/path` and status.
 * These URLs are the host app's own, and they carry its users' credentials more often than
 * anyone means them to. Pure JVM.
 */
class NetworkCaptureTest {
    @Before
    fun setUp() = CatchDevNetworkCapture.clear()

    @After
    fun tearDown() = CatchDevNetworkCapture.clear()

    private fun redact(url: String) = CatchDevNetworkCapture.redact(url)

    @Test
    fun theQueryStringAndTheFragmentNeverLeaveTheDevice() {
        assertEquals("https://api.example.com/v1/cart", redact("https://api.example.com/v1/cart?token=SECRET&page=2"))
        assertEquals("https://api.example.com/callback", redact("https://api.example.com/callback#access_token=SECRET"))
        assertEquals("https://api.example.com/x", redact("https://api.example.com/x?X-Amz-Signature=SECRET#frag"))
        assertEquals("", redact("?token=SECRET"))
        assertEquals("/relative/path", redact("/relative/path?session=SECRET"))
    }

    @Test
    fun credentialsInTheAuthorityAreDropped() {
        assertEquals("https://api.example.com/x", redact("https://user:SECRET@api.example.com/x"))
        assertEquals("https://api.example.com/x", redact("https://user:SE@CRET@api.example.com:8443/x"))
        assertEquals("//api.example.com/x", redact("//user:SECRET@api.example.com/x"))
    }

    /**
     * `java.net.URI` refuses all of these — a space, a brace, a pipe — and what it refused used
     * to be kept whole up to the `?`: the credentials and the fragment went out with the report.
     */
    @Test
    fun aUrlTheJdkCannotParseIsRedactedJustTheSame() {
        assertEquals("https://api.example.com/a b", redact("https://user:SECRET@api.example.com/a b?token=SECRET"))
        assertEquals("https://api.example.com/a b", redact("https://api.example.com/a b#access_token=SECRET"))
        assertEquals("https://api.example.com/{id}/x", redact("https://api.example.com/{id}/x#token=SECRET"))
        assertEquals("https://api.example.com/x", redact("https://api.example.com/x?q={\"a\":1}&sig=SECRET"))
        assertEquals("https://my_host.example.com/x", redact("https://user:SECRET@my_host.example.com/x?token=SECRET"))
    }

    @Test
    fun pathParametersAreDropped() {
        assertEquals("https://shop.example.com/cart", redact("https://shop.example.com/cart;jsessionid=SECRET"))
        assertEquals("https://shop.example.com/a/b", redact("https://shop.example.com/a;v=1/b;jsessionid=SECRET?x=1"))
    }

    /** A value can sit in the path as `name=value`. It goes when the name looks like a credential. */
    @Test
    fun aCredentialWrittenIntoThePathLosesItsValue() {
        assertEquals("https://api.example.com/v1/token=REDACTED/items", redact("https://api.example.com/v1/token=SECRET/items"))
        assertEquals("https://api.example.com/api_key=REDACTED", redact("https://api.example.com/api_key=SECRET"))
        for (name in listOf("token", "key", "secret", "password", "signature", "sig", "auth", "session", "code", "X-Amz-Signature")) {
            val redacted = redact("https://api.example.com/a/$name=SECRET/b")
            assertEquals("for $name", "https://api.example.com/a/$name=REDACTED/b", redacted)
        }
        // A name that is nobody's credential keeps its value.
        assertEquals("https://api.example.com/page=2/sort=asc", redact("https://api.example.com/page=2/sort=asc"))
    }

    @Test
    fun thePortGoesAndTheHostStays() {
        assertEquals("http://localhost/x", redact("http://localhost:4000/x"))
        assertEquals("http://[::1]/x", redact("http://[::1]:4000/x?code=SECRET"))
        assertEquals("https://api.example.com", redact("https://api.example.com"))
        assertEquals("https://api.example.com/", redact("  https://api.example.com/  "))
    }

    /** Not a request URL, but it must not come back whole either: an address is personal data. */
    @Test
    fun aUrlWithNoAuthorityKeepsOnlyItsScheme() {
        assertEquals("mailto:", redact("mailto:someone@example.com"))
        assertEquals("data:", redact("data:text/plain;base64,U0VDUkVU"))
    }

    /**
     * All twenty records travel in the report's `meta`, which the backend drops whole above 16 KB,
     * taking the app's own metadata and the breadcrumbs with it. A record has a bounded size, as
     * on iOS: the URL at most 300 characters, the method 16.
     */
    @Test
    fun aLongUrlIsCutTo300CharactersAndALongMethodTo16() {
        CatchDevNetworkCapture.record("m".repeat(40), "https://api.example.com/" + "a".repeat(5_000) + "?token=SECRET", 500)

        val recorded = CatchDevNetworkCapture.snapshot().single()
        assertEquals("https://api.example.com/" + "a".repeat(300 - 24), recorded.url)
        assertEquals("M".repeat(16), recorded.method)
        assertEquals(500, recorded.status)
    }

    @Test
    fun whatIsRecordedIsWhatWasRedacted() {
        CatchDevNetworkCapture.record("post", "https://user:SECRET@api.example.com/login;jsessionid=SECRET?password=SECRET#SECRET", 401)

        val recorded = CatchDevNetworkCapture.snapshot().single()
        assertEquals(FailedRequest("POST", "https://api.example.com/login", 401), recorded)
        assertFalse(recorded.toString().contains("SECRET"))
    }
}
