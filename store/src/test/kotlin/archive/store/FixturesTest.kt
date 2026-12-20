package archive.store

import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.media.CapturedOn
import archive.store.media.Sniffer
import archive.store.testing.Media
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The fixture files (store/src/test/resources/fixtures) are what the builders
 * in testing/Media make. To write them again: ARCHIVE_WRITE_FIXTURES=1 and run
 * this test, then pin the binary ones in scripts/binary-files.sha256.
 */
class FixturesTest {
    private fun fixture(name: String): Path = Path.of(javaClass.getResource("/fixtures/$name")!!.toURI())

    @Test
    fun `the fixture files are what their builders make`() {
        if (System.getenv("ARCHIVE_WRITE_FIXTURES") == "1") {
            val dir = Path.of("src/test/resources/fixtures")
            Media.FIXTURES.forEach { (name, build) -> Files.write(dir.resolve(name), build()) }
        }
        for ((name, build) in Media.FIXTURES) {
            assertContentEquals(build(), Files.readAllBytes(fixture(name)), name)
        }
    }

    @Test
    fun `each fixture sniffs as its type and gives the date in its name`() {
        val expected = mapOf(
            "photo-2010-06-15.jpg" to (AcceptedMime.JPEG to "2010-06-15"),
            "pixels.png" to (AcceptedMime.PNG to null),
            "one-page.pdf" to (AcceptedMime.PDF to null),
            "silence.mp3" to (AcceptedMime.MP3 to null),
            "boxes-h264-2021-03-04.mp4" to (AcceptedMime.MP4 to "2021-03-04"),
            "boxes-hevc-2019-07-04.mov" to (AcceptedMime.QUICKTIME to "2019-07-04"),
            "boxes-2015-12-31.heic" to (AcceptedMime.HEIC to "2015-12-31"),
        )
        assertEquals(expected.keys, Media.FIXTURES.keys)
        for ((name, want) in expected) {
            val sniffed = Sniffer.sniffFile(fixture(name))
            assertEquals(want.first, sniffed.mime, name)
            val date = sniffed.movie?.let(CapturedOn::ofMovie)
                ?: if (sniffed.kind == AssetKind.IMAGE) CapturedOn.readPhoto(fixture(name), sniffed.mime).capturedOn else null
            val text = date?.let { "%04d-%02d-%02d".format(it.year, it.month, it.day) }
            assertEquals(want.second, text, name)
        }
    }
}
