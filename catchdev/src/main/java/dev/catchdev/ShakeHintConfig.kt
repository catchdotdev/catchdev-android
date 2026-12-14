package dev.catchdev

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * How the "Shake to Report" hint looks, and whether it shows at all, as the app's Settings in the
 * catch.dev dashboard say. Fetched from `GET <endpoint>/api/v1/feedback/config`:
 *
 * ```json
 * { "shakeHint": { "enabled": true, "cornerRadius": 14, "backgroundColor": "#18181B", "textColor": "#FAFAFA" } }
 * ```
 *
 * The two colours come together or not at all: the backend sends both or neither. Without them
 * the hint has the SDK's own, which follow light and dark ([ShakeHintView]). One alone is not a
 * pair anybody chose, and is read as neither.
 */
internal data class ShakeHintConfig(
    /** False when the customer turned the hint off in the dashboard: it is never shown. */
    val enabled: Boolean,
    /** In dp, 0 to 24. The view draws at most half its height. */
    val cornerRadiusDp: Float = DEFAULT_CORNER_RADIUS_DP,
    val backgroundColor: Int? = null,
    val textColor: Int? = null,
) {
    /** The same shape the backend answers with, so one parser reads both. */
    fun toJson(): JSONObject =
        JSONObject().put(
            ROOT,
            JSONObject()
                .put("enabled", enabled)
                .put("cornerRadius", cornerRadiusDp.toDouble())
                .put("backgroundColor", backgroundColor?.let(::hex) ?: JSONObject.NULL)
                .put("textColor", textColor?.let(::hex) ?: JSONObject.NULL),
        )

    companion object {
        const val PATH = "/api/v1/feedback/config"
        const val DEFAULT_CORNER_RADIUS_DP = 14f
        private const val MAX_CORNER_RADIUS_DP = 24f
        private const val ROOT = "shakeHint"
        private val HEX_COLOR = Regex("#[0-9A-Fa-f]{6}")

        /**
         * What the request says of its sender, in place of the platform's own `User-Agent`, which
         * names the device's model, its build and its Android version: the SDK and its version.
         * This request is made for every install, whether or not anyone sends a report, so it
         * carries nothing about the device.
         */
        const val USER_AGENT = "catchdev-android/" + SdkInfo.VERSION

        /**
         * Ask the backend. Blocking: call from a background thread. Sends the access key and the
         * SDK's version in headers and nothing else: no body, no query. Throws what [Http] throws
         * (which reads at most 64 KB of an answer), and a [CatchDevError.Transport] when the
         * answer is not a config.
         */
        fun fetch(http: Http, configuration: Configuration): ShakeHintConfig {
            val answer = http.get(
                configuration.endpoint + PATH,
                mapOf("x-access-token" to configuration.apiKey, "User-Agent" to USER_AGENT),
            )
            return parse(answer.body) ?: throw CatchDevError.Transport(Refusal("the answer is not a config"))
        }

        /**
         * The config in [body], or null when [body] is not the JSON a config comes as. Whatever
         * reading it throws: JSON nested thousands deep ends in a StackOverflowError, which is no
         * Exception.
         */
        fun parse(body: String): ShakeHintConfig? =
            try {
                fromJson(JSONObject(body))
            } catch (error: Throwable) {
                null
            }

        /**
         * Null without `shakeHint.enabled` as a boolean: guessing it could show a hint the
         * customer turned off. Everything else has a default, and unknown fields are ignored.
         */
        fun fromJson(json: JSONObject): ShakeHintConfig? {
            val hint = json.optJSONObject(ROOT) ?: return null
            val enabled = hint.opt("enabled") as? Boolean ?: return null
            val radius =
                (hint.opt("cornerRadius") as? Number)?.toFloat()?.takeIf { it >= 0f && it <= MAX_CORNER_RADIUS_DP }
            val background = color(hint.opt("backgroundColor"))
            val text = color(hint.opt("textColor"))
            val both = background != null && text != null
            return ShakeHintConfig(
                enabled = enabled,
                cornerRadiusDp = radius ?: DEFAULT_CORNER_RADIUS_DP,
                backgroundColor = background.takeIf { both },
                textColor = text.takeIf { both },
            )
        }

        /**
         * `#RRGGBB` as an opaque colour, and null for anything else. Read by hand:
         * `Color.parseColor` also takes names (`red`), `#RGB` on some versions, and an alpha.
         */
        fun color(value: Any?): Int? {
            val text = value as? String ?: return null
            if (!HEX_COLOR.matches(text)) return null
            return 0xFF000000.toInt() or text.substring(1).toInt(16)
        }

        private fun hex(color: Int): String = String.format(Locale.ROOT, "#%06X", color and 0xFFFFFF)
    }
}

/**
 * What the hint keeps on the device, in one small file beside the outbox
 * (`<noBackupFilesDir>/catchdev/shake-hint.json`, which no backup copies off the device):
 *
 * - the last config fetched, with when, and with the endpoint and the hash of the access key it
 *   was fetched for ([Destination], as the outbox keeps a report's): a start with another key or
 *   endpoint never uses it;
 * - when the hint was last shown, which is the device's and not a key's.
 *
 * [CatchDev.reset] leaves it alone: neither is the signed-in user's.
 *
 * Blocking: call from a background thread. A file that can't be read (damaged, nested too deep,
 * larger than a config can be) is deleted and counts as an empty one. A write that fails says so:
 * [ShakeHint] keeps what it could not write in memory, for as long as the process lives.
 */
internal class ShakeHintStore(private val file: File) {
    class Saved(
        val destination: Destination? = null,
        val fetchedAt: Long = 0,
        val config: ShakeHintConfig? = null,
        val lastShownAt: Long? = null,
    ) {
        /** The config fetched for [destination], or null when there is none, or it is another's. */
        fun configFor(destination: Destination): ShakeHintConfig? = config.takeIf { this.destination == destination }
    }

    fun read(): Saved = synchronized(LOCK) {
        if (!swept) {
            swept = true
            sweep()
        }
        toSaved(readJson())
    }

    /**
     * Delete what writes left beside the file and never moved into place: 0.2.5 wrote
     * `shake-hint.json.tmp`, later versions `shake-hint.json.<n>.tmp`, and a process killed in
     * the middle of a write leaves one. Only those older than [STALE_MS]: a younger one may be
     * another process's write, under way.
     */
    private fun sweep() {
        try {
            val directory = file.parentFile ?: return
            val before = System.currentTimeMillis() - STALE_MS
            val left = directory.listFiles { candidate ->
                candidate.name.startsWith(file.name + ".") && candidate.name.endsWith(".tmp")
            }.orEmpty()
            for (stale in left) if (stale.isFile && stale.lastModified() < before) stale.delete()
        } catch (error: Throwable) {
            CatchDev.log("the shake hint's old files could not be tidied (${error.javaClass.simpleName})")
        }
    }

    /** False when the file could not be written. */
    fun saveConfig(destination: Destination, config: ShakeHintConfig, at: Long): Boolean =
        synchronized(LOCK) {
            val fetched = JSONObject(destination.toJson()).put("fetchedAt", at).put("config", config.toJson())
            write(readJson().put("fetched", fetched))
        }

    /** False when the file could not be written. */
    fun saveShown(at: Long): Boolean = synchronized(LOCK) { write(readJson().put("lastShownAt", at)) }

    private fun toSaved(json: JSONObject): Saved {
        val fetched = json.optJSONObject("fetched")
        val destination = fetched?.let(Destination::fromJson)
        val config = fetched?.optJSONObject("config")?.let(ShakeHintConfig::fromJson)
        return Saved(
            destination = destination.takeIf { config != null },
            fetchedAt = fetched?.optLong("fetchedAt") ?: 0,
            config = config.takeIf { destination != null },
            lastShownAt = (json.opt("lastShownAt") as? Number)?.toLong(),
        )
    }

    /**
     * A file that is missing is an empty one. So is one that can't be read, which is deleted: left
     * there, it would be read, and fail, at every look. Catches everything: JSON nested thousands
     * deep ends in a StackOverflowError.
     */
    private fun readJson(): JSONObject {
        try {
            if (!file.isFile) return JSONObject()
            if (file.length() <= MAX_BYTES) return JSONObject(file.readText())
        } catch (error: Throwable) {
            CatchDev.log("the shake hint's file could not be read (${error.javaClass.simpleName}); starting it again")
        }
        try {
            file.delete()
        } catch (error: Throwable) {
            // Nothing to do about it: it is read as empty all the same.
        }
        return JSONObject()
    }

    /**
     * Whole or not at all: written beside the file, then moved over it. The file beside it has a
     * name of its own for each write ([File.createTempFile] makes it, and no other writer gets
     * it): two processes of the app can write at once, and one must not move the other's half
     * written file into place, or write into it.
     */
    private fun write(json: JSONObject): Boolean {
        var temporary: File? = null
        try {
            val directory = file.parentFile ?: return false
            directory.mkdirs()
            temporary = File.createTempFile(file.name + ".", ".tmp", directory)
            temporary.writeText(json.toString())
            if (temporary.renameTo(file)) return true
        } catch (error: Throwable) {
            CatchDev.log("the shake hint's file could not be written (${error.javaClass.simpleName})")
        }
        try {
            temporary?.delete()
        } catch (error: Throwable) {
            // Nothing to do about it: a file beside the hint's is never read.
        }
        return false
    }

    companion object {
        /** One lock for every instance: they are all of the same file. */
        private val LOCK = Any()

        /** Whether this process has tidied the files beside the hint's ([sweep]). Under [LOCK]. */
        private var swept = false

        /** A write takes milliseconds. One left this long ago was never finished. */
        private const val STALE_MS = 60_000L

        /** Test hook: as in a new process, which tidies at its first read. */
        fun forgetSweepForTesting() = synchronized(LOCK) { swept = false }

        /** A config and a time are a few hundred bytes. A file larger than this is not ours to parse. */
        private const val MAX_BYTES = 64 * 1024L

        fun file(context: Context): File = File(context.noBackupFilesDir, "catchdev/shake-hint.json")
    }
}
