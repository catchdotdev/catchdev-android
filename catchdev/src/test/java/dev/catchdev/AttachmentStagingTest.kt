package dev.catchdev

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * A file the user attaches is kept on disk until Send, never in memory: one can be 25 MB and a
 * report can carry ten. [AttachmentStaging] is where they wait, and what cleans up after a
 * reporter that closed — or never got the chance to.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AttachmentStagingTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AttachmentStaging.root(context).deleteRecursively()
    }

    @After
    fun tearDown() {
        AttachmentStaging.root(context).deleteRecursively()
    }

    private fun target() = AttachmentStaging.newFile(context, "reporter-1")

    // MARK: - Copying a picked file

    @Test
    fun aFileThatFitsIsCopiedByteForByte() {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val target = target()

        assertTrue(AttachmentStaging.copyCapped(ByteArrayInputStream(bytes), target, limit = 200_000))

        assertTrue("exactly at the limit still fits", bytes.contentEquals(target.readBytes()))
    }

    @Test
    fun aFileOverTheLimitIsRefusedAndLeavesNothingBehind() {
        val target = target()

        assertFalse(AttachmentStaging.copyCapped(ByteArrayInputStream(ByteArray(200_001)), target, limit = 200_000))

        assertFalse(target.exists())
    }

    /**
     * A content provider can report no size, or the wrong one, and then stream without end. The
     * copy stops by itself just past the limit: it neither fills the disk nor reads forever.
     */
    @Test
    fun anEndlessSourceIsCutOffJustPastTheLimit() {
        val endless = Endless()
        val target = target()

        assertFalse(AttachmentStaging.copyCapped(endless, target, limit = 1_000_000))

        assertFalse(target.exists())
        assertTrue("read ${endless.served} bytes of an endless stream", endless.served <= 1_000_000 + 64 * 1024)
    }

    @Test
    fun aSourceThatFailsLeavesNothingBehind() {
        val failing = object : InputStream() {
            private var served = 0

            override fun read(): Int = throw IOException("one byte at a time is not how this is read")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (served > 0) throw IOException("the provider went away")
                served = len
                return len
            }
        }
        val target = target()

        try {
            AttachmentStaging.copyCapped(failing, target, limit = 10_000_000)
            fail("the failure must reach the caller")
        } catch (e: IOException) {
            assertEquals("the provider went away", e.message)
        }
        assertFalse(target.exists())
    }

    // MARK: - Where they wait

    /** Beside the outbox, so — like it — never copied off the device by Auto Backup. */
    @Test
    fun stagedFilesAreKeptOutsideTheBackedUpFilesDir() {
        val staged = target()

        assertTrue(staged.absolutePath.startsWith(context.noBackupFilesDir.absolutePath + File.separator))
        assertFalse(staged.absolutePath.startsWith(context.filesDir.absolutePath + File.separator))
        assertTrue("its folder is ready to be written to", staged.parentFile!!.isDirectory)
        assertFalse("and the file itself is the caller's to create", staged.exists())
    }

    // MARK: - Cleaning up

    @Test
    fun aReporterThatClosesTakesItsFilesWithIt() {
        AttachmentStaging.opened("reporter-1")
        val staged = target().apply { writeBytes(byteArrayOf(1, 2, 3)) }

        AttachmentStaging.closed(context, "reporter-1")

        assertFalse(staged.exists())
        assertFalse(staged.parentFile!!.exists())
    }

    /**
     * A process that dies with a reporter open leaves that reporter's files behind. The next
     * `start()` removes them — but never the files of a reporter that is open right now.
     */
    @Test
    fun whatADeadReporterLeftIsReapedAndAnOpenOnesFilesAreNot() {
        val abandoned = AttachmentStaging.newFile(context, "reporter-of-a-dead-process").apply { writeBytes(byteArrayOf(1)) }
        AttachmentStaging.opened("reporter-open-now")
        val inUse = AttachmentStaging.newFile(context, "reporter-open-now").apply { writeBytes(byteArrayOf(2)) }

        AttachmentStaging.reap(context)

        assertFalse(abandoned.exists())
        assertFalse(abandoned.parentFile!!.exists())
        assertTrue(inUse.exists())

        AttachmentStaging.closed(context, "reporter-open-now")
        assertFalse(inUse.exists())
    }

    @Test
    fun reapingWithNothingStagedDoesNothing() {
        AttachmentStaging.reap(context) // no staging folder at all: must not throw
        assertFalse(AttachmentStaging.root(context).exists())
    }

    /** Zero bytes for as long as anyone keeps reading. */
    private class Endless : InputStream() {
        var served = 0L

        override fun read(): Int {
            served += 1
            return 0
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            b.fill(0, off, off + len)
            served += len
            return len
        }
    }
}
