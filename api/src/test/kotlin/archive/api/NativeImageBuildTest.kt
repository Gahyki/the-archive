package archive.api

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the image Vercel builds from api/Dockerfile relies on, which only that build would show. */
class NativeImageBuildTest {
    private val stages = File("Dockerfile").readText().split(Regex("(?m)^FROM ")).drop(1)

    @Test
    fun `native-image fits Vercel's 8 GB build machine and makes a binary any x86-64 runs`() {
        assertTrue("""buildArgs.addAll("-J-Xmx5g", "-march=compatibility")""" in File("build.gradle.kts").readText())
    }

    @Test
    fun `the binary is built under a UTF-8 locale, and the image sets no HOST and the port Vercel's PORT names`() {
        val (build, image) = stages
        assertTrue(Regex("(?m)^ENV LANG=C\\.UTF-8 LC_ALL=C\\.UTF-8$").containsMatchIn(build))
        assertFalse(Regex("(?m)^ENV .*\\bHOST=").containsMatchIn(image))
        assertTrue(Regex("(?m)^ENV ARCHIVE_API_PORT=8080$").containsMatchIn(image))
    }
}
