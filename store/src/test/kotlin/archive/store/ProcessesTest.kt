package archive.store

import archive.store.contract.AcceptedMime
import archive.store.derivatives.CancelToken
import archive.store.derivatives.CancelledException
import archive.store.derivatives.FfmpegTranscoder
import archive.store.derivatives.Processes
import archive.store.disk.AudioPlan
import archive.store.disk.DisplayPlan
import archive.store.disk.Durable
import archive.store.disk.FfmpegPlan
import archive.store.disk.OutputFormat
import archive.store.disk.VideoPlan
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How the store runs ffmpeg, with shell scripts standing in for it: an empty environment, the time limit, and cancel. */
class ProcessesTest {
    private val dir = Files.createTempDirectory("archive-processes-test-")

    @AfterTest
    fun cleanup() = Durable.deleteTree(dir)

    private fun script(name: String, body: String): Path =
        Files.writeString(dir.resolve(name), "#!/bin/sh\n$body").also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }

    /** A script that notes its own pid and a child's in dir, then waits on the child. */
    private fun sleeper(name: String): Path = script(name, "sleep 30 &\necho \$! > '$dir/$name.child'\necho \$\$ > '$dir/$name.self'\nwait\n")

    private fun pids(name: String) = listOf("self", "child").map { Files.readString(dir.resolve("$name.$it")).trim().toLong() }

    private fun alive(pid: Long) = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)

    private fun waitForPids(name: String) {
        repeat(500) {
            if (Files.exists(dir.resolve("$name.self")) && Files.exists(dir.resolve("$name.child"))) {
                return
            }
            Thread.sleep(10)
        }
        throw AssertionError("the script didn't start")
    }

    @Test
    fun `ffmpeg gets an empty environment - only what the shell sets itself`() {
        val result = Processes.run(listOf(script("env.sh", "env\n").toString()), dir, Duration.ofSeconds(10))
        assertEquals(0, result.exitCode)
        val names = result.text.lines().filter { it.isNotBlank() }.map { it.substringBefore('=') }.toSet()
        assertTrue(names.all { it in setOf("PWD", "OLDPWD", "SHLVL", "_") }, "the child saw $names")
        assertFalse(System.getenv().isEmpty(), "the test JVM has an environment to leak")
    }

    @Test
    fun `a run past its time limit ends at once, children and all`() {
        val started = System.nanoTime()
        val result = Processes.run(listOf(sleeper("slow").toString()), dir, Duration.ofMillis(300))
        assertTrue(result.timedOut)
        assertEquals(-1, result.exitCode)
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10))
        val (self, child) = pids("slow")
        repeat(100) { if (alive(self) || alive(child)) Thread.sleep(10) }
        assertFalse(alive(self), "the script was killed")
        assertFalse(alive(child), "and the process it started")
    }

    @Test
    fun `a cancelled copy kills ffmpeg at once, not when it would have finished`() {
        val ffmpeg = sleeper("ffmpeg")
        val cancel = CancelToken()
        val input = Files.write(dir.resolve("input.mov"), ByteArray(64))
        val output = dir.resolve("copy.mp4")
        Thread.ofVirtual().start {
            waitForPids("ffmpeg")
            cancel.cancel()
        }
        val started = System.nanoTime()
        assertFailsWith<CancelledException> {
            FfmpegTranscoder(ffmpeg, "test").makeDisplay(
                input, AcceptedMime.QUICKTIME, output, DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.H264, AudioPlan.NONE, OutputFormat.MP4)), 1_000_000, cancel,
            )
        }
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10), "the fake ffmpeg sleeps 30 s unless it is killed")
        val (self, child) = pids("ffmpeg")
        repeat(100) { if (alive(self) || alive(child)) Thread.sleep(10) }
        assertFalse(alive(self))
        assertFalse(alive(child))
    }
}
