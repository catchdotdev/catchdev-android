package dev.catchdev

import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The hint's config: how the backend's answer is read, how it is asked for, what is kept of it on
 * the device, and the two decisions made from what is kept (fetch again? show again?).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShakeHintConfigTest {
    private lateinit var server: MockWebServer
    private lateinit var file: File

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        file = ShakeHintStore.file(ApplicationProvider.getApplicationContext())
        file.delete()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun hint(fields: String) = ShakeHintConfig.parse("""{"shakeHint":{$fields}}""")

    // MARK: - Reading the answer

    @Test
    fun theAnswerIsReadWithItsColoursAndItsRadius() {
        val config = ShakeHintConfig.parse(
            """{ "shakeHint": { "enabled": true, "cornerRadius": 8, "backgroundColor": "#18181B", "textColor": "#fafafa" } }""",
        )
        assertEquals(ShakeHintConfig(true, 8f, 0xFF18181B.toInt(), 0xFFFAFAFA.toInt()), config)
    }

    @Test
    fun whatTheAnswerLeavesOutIsTheDefault() {
        assertEquals(ShakeHintConfig(enabled = true, cornerRadiusDp = 14f, backgroundColor = null, textColor = null), hint(""""enabled":true"""))
        assertEquals(
            ShakeHintConfig(enabled = true),
            hint(""""enabled":true,"cornerRadius":null,"backgroundColor":null,"textColor":null"""),
        )
    }

    @Test
    fun turnedOffInTheDashboardIsRead() {
        assertEquals(false, hint(""""enabled":false,"backgroundColor":"#000000"""")?.enabled)
    }

    @Test
    fun aColourThatIsNotSixHexDigitsIsNoColour() {
        // `Color.parseColor` would take the first three of these.
        for (bad in listOf("\"red\"", "\"#80FF0000\"", "\"#F00\"", "\"18181B\"", "\"#GGGGGG\"", "\"#18181B \"", "\"\"", "1579035", "{}", "true")) {
            assertNull("$bad", ShakeHintConfig.color(org.json.JSONObject("""{"c":$bad}""").opt("c")))
        }
        assertEquals(0xFF18181B.toInt(), ShakeHintConfig.color("#18181B"))
        assertEquals("either case", 0xFFFAFAFA.toInt(), ShakeHintConfig.color("#fafafa"))
    }

    /**
     * The backend sends both colours or neither. One alone (the other missing, null, or no colour)
     * is not a pair anybody chose: the hint then has its own two, which are readable together.
     */
    @Test
    fun oneColourAloneIsReadAsNeither() {
        for (fields in listOf(
            """"backgroundColor":"#18181B"""",
            """"textColor":"#FAFAFA"""",
            """"backgroundColor":"#18181B","textColor":null""",
            """"backgroundColor":"teal","textColor":"#FAFAFA"""",
        )) {
            val config = hint(""""enabled":true,$fields""")!!
            assertNull("backgroundColor of $fields", config.backgroundColor)
            assertNull("textColor of $fields", config.textColor)
        }
    }

    /** JSON nested thousands deep ends in a StackOverflowError when it is read, which is no Exception. */
    @Test
    fun anAnswerNestedTooDeepToReadIsNoConfigAndThrowsNothing() {
        assertNull(ShakeHintConfig.parse("""{"shakeHint":""" + "[".repeat(60_000)))
        assertNull(ShakeHintConfig.parse("""{"a":""".repeat(10_000) + "1" + "}".repeat(10_000)))
    }

    @Test
    fun afterAFailureTheBackendIsLeftAloneForAnHourOrAsLongAsItAsksUpToADay() {
        val hour = 60 * 60 * 1_000L
        assertEquals(hour, ShakeHint.waitAfter(CatchDevError.Server(500)))
        assertEquals(hour, ShakeHint.waitAfter(CatchDevError.Transport(java.io.IOException("no route"))))
        assertEquals("less than an hour asked", hour, ShakeHint.waitAfter(CatchDevError.Server(429, "60")))
        assertEquals(2 * hour, ShakeHint.waitAfter(CatchDevError.Server(429, "7200")))
        assertEquals(2 * hour, ShakeHint.waitAfter(CatchDevError.Server(503, " 7200 ")))
        assertEquals("a day at most", 24 * hour, ShakeHint.waitAfter(CatchDevError.Server(429, "999999")))
        assertEquals(24 * hour, ShakeHint.waitAfter(CatchDevError.Server(429, "99999999999999999999999")))
        for (noNumber in listOf("", "soon", "-5", "1.5", "Wed, 21 Oct 2026 07:28:00 GMT")) {
            assertEquals(noNumber, hour, ShakeHint.waitAfter(CatchDevError.Server(429, noNumber)))
        }
    }

    @Test
    fun aRadiusOutsideZeroToTwentyFourOrNotANumberIsTheDefault() {
        for (bad in listOf("-1", "24.5", "1000", "\"8\"", "true", "{}")) {
            assertEquals("cornerRadius $bad", 14f, hint(""""enabled":true,"cornerRadius":$bad""")!!.cornerRadiusDp)
        }
        for ((good, read) in listOf("0" to 0f, "24" to 24f, "7.5" to 7.5f)) {
            assertEquals("cornerRadius $good", read, hint(""""enabled":true,"cornerRadius":$good""")!!.cornerRadiusDp)
        }
    }

    @Test
    fun fieldsTheSdkDoesNotKnowAreIgnored() {
        val config = ShakeHintConfig.parse(
            """{"shakeHint":{"enabled":true,"cornerRadius":8,"icon":"bell","position":{"x":1}},"reporter":{"title":"Hi"},"version":3}""",
        )
        assertEquals(ShakeHintConfig(enabled = true, cornerRadiusDp = 8f), config)
    }

    @Test
    fun anAnswerThatIsNotAConfigIsNoConfig() {
        val notConfigs = listOf(
            "",
            "<html>Sign in to the hotel's Wi-Fi</html>",
            "[]",
            "null",
            "{}",
            """{"shakeHint":null}""",
            """{"shakeHint":"on"}""",
            """{"shakeHint":{}}""",
            // Whether it is on is never guessed.
            """{"shakeHint":{"cornerRadius":8}}""",
            """{"shakeHint":{"enabled":"true"}}""",
            """{"shakeHint":{"enabled":1}}""",
            """{"enabled":true}""",
        )
        for (body in notConfigs) assertNull(body, ShakeHintConfig.parse(body))
    }

    // MARK: - Asking for it

    @Test
    fun itIsAskedForWithAGetThatCarriesTheKeyAndTheSdksVersionAndNothingElse() {
        server.enqueue(MockResponse().setBody("""{"shakeHint":{"enabled":true}}"""))

        val config = ShakeHintConfig.fetch(Http(), Configuration("ck_test_key", "http://127.0.0.1:${server.port}"))

        assertEquals(ShakeHintConfig(enabled = true), config)
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/api/v1/feedback/config", request.path) // the path whole: no query
        assertEquals("ck_test_key", request.getHeader("x-access-token"))
        assertEquals("no body", 0, request.bodySize)
        // Left to itself the platform says which device this is: "Dalvik/2.1.0 (Linux; U; Android
        // 16; Pixel 9 Build/…)". This request is made for every install, so it says the SDK instead.
        assertEquals("catchdev-android/${SdkInfo.VERSION}", request.getHeader("User-Agent"))
        assertEquals("one User-Agent", 1, request.headers.values("User-Agent").size)
        // The key, who is asking, the mark every request of the SDK's carries, and what the
        // platform adds by itself, none of which is about the device.
        val platform = setOf("host", "connection", "accept", "accept-encoding")
        assertEquals(
            setOf("x-access-token", "user-agent", "x-catchdev-internal"),
            request.headers.names().map { it.lowercase() }.toSet() - platform,
        )
    }

    @Test
    fun itIsNotAskedForOverPlainHttpFromAnotherMachine() {
        try {
            ShakeHintConfig.fetch(Http(), Configuration("ck_test_key", "http://config.example.com"))
            fail("the request was made")
        } catch (error: CatchDevError.Transport) {
            assertTrue(error.error is Refusal) // refused by the SDK, before any connection
        }
    }

    @Test
    fun anAnswerThatIsARefusalARedirectOrNotAConfigIsAFailure() {
        val elsewhere = MockWebServer().apply { start() }
        try {
            val answers = listOf(
                MockResponse().setResponseCode(401),
                MockResponse().setResponseCode(404),
                MockResponse().setResponseCode(429),
                MockResponse().setResponseCode(500),
                MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/api/v1/feedback/config")),
                MockResponse().setBody("<html>Sign in to the hotel's Wi-Fi</html>"),
            )
            for (answer in answers) {
                server.enqueue(answer)
                try {
                    ShakeHintConfig.fetch(Http(), Configuration("ck_test_key", "http://127.0.0.1:${server.port}"))
                    fail("an answer of ${answer.status} with ${answer.getBody()?.size} bytes gave a config")
                } catch (expected: CatchDevError) {
                    // a failed fetch
                }
            }
            assertEquals("one request each: a failure is not tried again", answers.size, server.requestCount)
            assertEquals("the key was not taken to where a redirect points", 0, elsewhere.requestCount)
        } finally {
            elsewhere.shutdown()
        }
    }

    // MARK: - What is kept on the device

    private val here = Configuration("ck_one", "https://api.catch.dev").destination

    @Test
    fun aConfigIsKeptWithWhenItWasFetchedAndComesBackTheSame() {
        val config = ShakeHintConfig(true, 9.5f, 0xFF18181B.toInt(), 0xFFFAFAFA.toInt())
        assertTrue("written", ShakeHintStore(file).saveConfig(here, config, at = 1_000))

        val saved = ShakeHintStore(file).read()
        assertEquals(config, saved.configFor(here))
        assertEquals(1_000, saved.fetchedAt)
        assertNull("never shown", saved.lastShownAt)
        assertFalse("the access key is not in the file", file.readText().contains("ck_one"))
    }

    @Test
    fun aConfigIsOnlyForTheKeyAndTheEndpointItWasFetchedWith() {
        ShakeHintStore(file).saveConfig(here, ShakeHintConfig(true), at = 1_000)

        val saved = ShakeHintStore(file).read()
        assertNull("another key", saved.configFor(Configuration("ck_two", "https://api.catch.dev").destination))
        assertNull("another endpoint", saved.configFor(Configuration("ck_one", "https://staging.example.com").destination))
        // The same place, spelled differently, is the same place: as for a queued report.
        assertEquals(ShakeHintConfig(true), saved.configFor(Configuration("ck_one", "HTTPS://API.catch.dev/").destination))
    }

    @Test
    fun whenItWasShownAndTheConfigAreKeptApart() {
        val store = ShakeHintStore(file)
        store.saveShown(5_000)
        store.saveConfig(here, ShakeHintConfig(true), at = 6_000)
        assertEquals(5_000L, store.read().lastShownAt)

        store.saveShown(7_000)
        assertEquals(7_000L, store.read().lastShownAt)
        assertEquals(ShakeHintConfig(true), store.read().configFor(here))

        // Another key's config takes the first one's place. When the hint was shown is the device's.
        val there = Configuration("ck_two", "https://api.catch.dev").destination
        store.saveConfig(there, ShakeHintConfig(false), at = 8_000)
        assertNull(store.read().configFor(here))
        assertEquals(ShakeHintConfig(false), store.read().configFor(there))
        assertEquals(7_000L, store.read().lastShownAt)
    }

    @Test
    fun aFileThatIsMissingOrDamagedIsAnEmptyOne() {
        assertNull(ShakeHintStore(file).read().config)
        for (damaged in listOf("", "{", "[1]", """{"fetched":7,"lastShownAt":"soon"}""", """{"fetched":{"endpoint":"https://api.catch.dev","keyHash":"x","config":{"shakeHint":{}}}}""")) {
            file.parentFile!!.mkdirs()
            file.writeText(damaged)
            val saved = ShakeHintStore(file).read()
            assertNull(damaged, saved.config)
            assertNull(damaged, saved.destination)
            assertNull(damaged, saved.lastShownAt)
        }
        // And it can be written again.
        ShakeHintStore(file).saveShown(1)
        assertEquals(1L, ShakeHintStore(file).read().lastShownAt)
    }

    /**
     * Reading JSON nested this deep ends in a StackOverflowError, on every look, for good. The
     * file is deleted instead, and the next write starts it again.
     */
    @Test
    fun aFileNestedTooDeepToReadIsDeletedAndThrowsNothing() {
        file.parentFile!!.mkdirs()
        file.writeText("[".repeat(60_000))

        val saved = ShakeHintStore(file).read()

        assertNull(saved.config)
        assertNull(saved.lastShownAt)
        assertFalse("deleted", file.exists())
        assertTrue(ShakeHintStore(file).saveShown(5))
        assertEquals(5L, ShakeHintStore(file).read().lastShownAt)
    }

    /** What the SDK writes is a few hundred bytes. A file of megabytes is not read into memory to find that out. */
    @Test
    fun aFileLargerThanAConfigCanBeIsDeletedUnread() {
        file.parentFile!!.mkdirs()
        file.writeText("""{"lastShownAt":7,"x":"""" + "y".repeat(200_000) + """"}""")

        assertNull("not read: it would have said 7", ShakeHintStore(file).read().lastShownAt)
        assertFalse("deleted", file.exists())
    }

    @Test
    fun aWriteThatFailsSaysSo() {
        val directory = file.parentFile!!
        directory.mkdirs()
        assertTrue(directory.setWritable(false)) // nothing new can be made beside the file
        try {
            assertFalse(ShakeHintStore(file).saveShown(5))
            assertFalse(ShakeHintStore(file).saveConfig(here, ShakeHintConfig(true), at = 1))
            assertNull(ShakeHintStore(file).read().lastShownAt)
        } finally {
            directory.setWritable(true)
        }
        assertEquals("and nothing is left beside it", listOf<String>(), directory.list()!!.toList())
    }

    /**
     * What writes left beside the file and never moved into place (0.2.5's fixed name, or one of a
     * process killed while it wrote) is deleted at a process's first read. One written within the
     * last minute may be another process's write under way, and is left.
     */
    @Test
    fun filesLeftBesideItByOldWritesAreDeletedAtTheFirstRead() {
        file.parentFile!!.mkdirs()
        val hourAgo = System.currentTimeMillis() - 60 * 60 * 1_000L
        val fixedName = File(file.path + ".tmp").apply { writeText("{") }
        val killed = File(file.path + ".1234.tmp").apply { writeText("{") }
        for (old in listOf(fixedName, killed)) assertTrue(old.setLastModified(hourAgo))
        val underWay = File(file.path + ".5678.tmp").apply { writeText("{") }
        val someoneElses = File(file.parentFile, "outbox.tmp").apply { writeText("{") }
        assertTrue(someoneElses.setLastModified(hourAgo))
        ShakeHintStore.forgetSweepForTesting()

        ShakeHintStore(file).read()

        assertFalse("0.2.5's", fixedName.exists())
        assertFalse("a killed write's", killed.exists())
        assertTrue("a write under way is left", underWay.exists())
        assertTrue("files not the hint's are left", someoneElses.exists())
    }

    /**
     * Two processes of one app (a `:remote` service beside the app) may write the file at the same
     * moment. Each writes beside it under a name of its own, so neither moves the other's half
     * written file into place. Here the other process is half way through its write when this one
     * writes: what it has written so far is where it left it.
     */
    @Test
    fun aWriteLeavesAnotherProcesssHalfWrittenFileAlone() {
        file.parentFile!!.mkdirs()
        val theirs = File(file.path + ".tmp") // the name 0.2.5 wrote beside the file, in every process
        theirs.writeText("{\"lastShownAt\":")

        assertTrue(ShakeHintStore(file).saveShown(5))

        assertEquals(5L, ShakeHintStore(file).read().lastShownAt)
        assertEquals("the other writer's file, as it left it", "{\"lastShownAt\":", theirs.readText())
        val beside = file.parentFile!!.list()!!.filter { it != file.name && it != theirs.name }
        assertEquals("nothing of this write is left beside the file", listOf<String>(), beside)
    }

    // MARK: - Fetch again?

    private val hour = 60 * 60 * 1_000L
    private val day = 24 * hour

    @Test
    fun aConfigIsFetchedAgainOnceItIsADayOld() {
        val now = 1_800_000_000_000
        fun fetched(ago: Long) = ShakeHintStore.Saved(here, now - ago, ShakeHintConfig(true))

        assertTrue("none yet", ShakeHint.isStale(ShakeHintStore.Saved(), here, now))
        assertFalse("just fetched", ShakeHint.isStale(fetched(0), here, now))
        assertFalse("23 hours old", ShakeHint.isStale(fetched(23 * hour), here, now))
        assertTrue("24 hours old", ShakeHint.isStale(fetched(day), here, now))
        assertTrue("a week old", ShakeHint.isStale(fetched(7 * day), here, now))
        assertTrue("fetched tomorrow: the clock was set back", ShakeHint.isStale(fetched(-day), here, now))
        val there = Configuration("ck_two", "https://api.catch.dev").destination
        assertTrue("another key's, just fetched", ShakeHint.isStale(fetched(0), there, now))
    }

    // MARK: - Show again?

    @Test
    fun theHintIsDueOnceTheIntervalHasPassed() {
        val now = 1_800_000_000_000
        fun due(shownAgo: Long?, days: Int, thisProcess: Boolean = false) =
            ShakeHint.isDue(shownAgo?.let { now - it }, now, days, thisProcess)

        assertTrue("never shown", due(null, 7))
        assertFalse("shown 6 days ago", due(6 * day, 7))
        assertFalse("shown a second short of 7 days ago", due(7 * day - 1_000, 7))
        assertTrue("shown 7 days ago", due(7 * day, 7))
        assertTrue("shown 8 days ago", due(8 * day, 7))
        assertFalse("shown 8 days ago, every 30", due(8 * day, 30))
        // In this process too: the time is what counts.
        assertFalse("shown a minute ago in this process", due(60_000, 7, thisProcess = true))
        assertTrue("shown tomorrow: the clock was set back", due(-day, 7))
    }

    @Test
    fun anIntervalOfZeroOrLessIsOncePerProcess() {
        val now = 1_800_000_000_000
        for (days in listOf(0, -1, Int.MIN_VALUE)) {
            assertTrue("$days: shown a second ago by another process", ShakeHint.isDue(now - 1_000, now, days, shownThisProcess = false))
            assertTrue("$days: never shown", ShakeHint.isDue(null, now, days, shownThisProcess = false))
            assertFalse("$days: shown by this process", ShakeHint.isDue(now - 1_000, now, days, shownThisProcess = true))
            assertFalse("$days: shown by this process, days ago", ShakeHint.isDue(now - 9 * day, now, days, shownThisProcess = true))
        }
    }
}
