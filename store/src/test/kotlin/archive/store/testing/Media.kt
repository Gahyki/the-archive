package archive.store.testing

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Builders for tiny, structurally valid media files used as test fixtures. */
object Media {
    private fun u16(value: Int) = ByteBuffer.allocate(2).putShort(value.toShort()).array()

    private fun u32(value: Long) = ByteBuffer.allocate(4).putInt(value.toInt()).array()

    private fun u32(value: Int) = u32(value.toLong())

    private fun u64(value: Long) = ByteBuffer.allocate(8).putLong(value).array()

    private fun latin1(text: String) = text.toByteArray(StandardCharsets.ISO_8859_1)

    fun concat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().apply { parts.forEach(::write) }.toByteArray()

    private fun concat(parts: List<ByteArray>) = concat(*parts.toTypedArray())

    private fun bytesOf(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = concat(*parts)
        return concat(u32(8 + body.size), latin1(type), body)
    }

    fun fullBox(type: String, version: Int, flags: Int, vararg parts: ByteArray): ByteArray =
        box(type, bytesOf(version, (flags shr 16) and 0xff, (flags shr 8) and 0xff, flags and 0xff), *parts)

    // --- JPEG ---

    private class ExifEntry(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    private fun ifd(entries: List<ExifEntry>, start: Int): ByteArray {
        val headerLength = 2 + entries.size * 12 + 4
        val extra = mutableListOf<ByteArray>()
        var extraOffset = start + headerLength
        val rows = entries.map { entry ->
            val row = ByteBuffer.allocate(12).putShort(entry.tag.toShort()).putShort(entry.type.toShort()).putInt(entry.count)
            if (entry.value.size <= 4) {
                row.put(entry.value)
            } else {
                row.putInt(extraOffset)
                extra += entry.value
                extraOffset += entry.value.size
            }
            row.array()
        }
        return concat(listOf(u16(entries.size)) + rows + listOf(u32(0)) + extra)
    }

    private fun ascii(text: String) = latin1("$text\u0000")

    /** A TIFF block (big endian) with IFD0 (Orientation) and an Exif IFD (DateTimeOriginal, DateTimeDigitized). */
    fun exifTiff(dateTimeOriginal: String? = null, createDate: String? = null, orientation: Int? = null): ByteArray {
        val exifEntries = buildList {
            dateTimeOriginal?.let { add(ExifEntry(0x9003, 2, 20, ascii(it))) }
            createDate?.let { add(ExifEntry(0x9004, 2, 20, ascii(it))) }
        }
        fun ifd0(exifOffset: Int) = buildList {
            orientation?.let { add(ExifEntry(0x0112, 3, 1, concat(u16(it), u16(0)))) }
            add(ExifEntry(0x8769, 4, 1, u32(exifOffset)))
        }
        val exifOffset = 8 + ifd(ifd0(0), 8).size
        return concat(latin1("MM\u0000*"), u32(8), ifd(ifd0(exifOffset), 8), ifd(exifEntries, exifOffset))
    }

    private fun segment(marker: Int, body: ByteArray) = concat(bytesOf(0xff, marker), u16(body.size + 2), body)

    /** An 8x8 mid-grey baseline JPEG; with EXIF when given. Another width or height changes only the frame header. */
    fun jpeg(dateTimeOriginal: String? = null, createDate: String? = null, orientation: Int? = null, width: Int = 8, height: Int = 8): ByteArray {
        val parts = mutableListOf(bytesOf(0xff, 0xd8))
        if (dateTimeOriginal != null || createDate != null || orientation != null) {
            parts += segment(0xe1, concat(latin1("Exif\u0000\u0000"), exifTiff(dateTimeOriginal, createDate, orientation)))
        }
        parts += segment(0xdb, concat(bytesOf(0x00), ByteArray(64) { 1 }))
        parts += segment(0xc0, bytesOf(8, height shr 8, height and 0xff, width shr 8, width and 0xff, 1, 1, 0x11, 0))
        // One-code Huffman tables: DC category 0 is "00", AC end-of-block is "00".
        parts += segment(0xc4, concat(bytesOf(0x00, 0, 1), ByteArray(14), bytesOf(0x00)))
        parts += segment(0xc4, concat(bytesOf(0x10, 0, 1), ByteArray(14), bytesOf(0x00)))
        parts += segment(0xda, bytesOf(1, 1, 0x00, 0, 63, 0))
        parts += bytesOf(0x0f)
        parts += bytesOf(0xff, 0xd9)
        return concat(parts)
    }

    // --- PNG ---

    private fun pngChunk(type: String, data: ByteArray): ByteArray {
        val typed = concat(latin1(type), data)
        val crc = CRC32().apply { update(typed) }.value
        return concat(u32(data.size), typed, u32(crc))
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer))
        }
        deflater.end()
        return out.toByteArray()
    }

    /** A PNG whose eXIf chunk claims length bytes and has none. */
    fun pngClaimingExif(length: Long): ByteArray {
        val header = concat(u32(2), u32(2), bytesOf(8, 2, 0, 0, 0))
        return concat(bytesOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a), pngChunk("IHDR", header), u32(length), latin1("eXIf"))
    }

    /** A 2x2 RGB PNG; with an eXIf chunk when given a date, exifPadBytes longer than it needs to be. */
    fun png(dateTimeOriginal: String? = null, exifPadBytes: Int = 0): ByteArray {
        val header = concat(u32(2), u32(2), bytesOf(8, 2, 0, 0, 0))
        val rows = bytesOf(0, 200, 30, 30, 30, 200, 30, 0, 30, 30, 200, 240, 240, 240)
        val exif = dateTimeOriginal?.let { listOf(pngChunk("eXIf", concat(exifTiff(dateTimeOriginal = it), ByteArray(exifPadBytes)))) }.orEmpty()
        return concat(
            listOf(bytesOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a), pngChunk("IHDR", header)) + exif +
                listOf(pngChunk("IDAT", deflate(rows)), pngChunk("IEND", ByteArray(0))),
        )
    }

    // --- PDF ---

    /** A one-page PDF that says the given text. */
    fun pdf(text: String = "Archive test PDF"): ByteArray {
        val content = "BT /F1 24 Tf 72 720 Td (${text.replace(Regex("[()\\\\]"), "")}) Tj ET"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
            "<< /Length ${content.length} >>\nstream\n$content\nendstream",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        )
        val body = StringBuilder("%PDF-1.4\n")
        val offsets = mutableListOf<Int>()
        objects.forEachIndexed { index, item ->
            offsets += body.length
            body.append("${index + 1} 0 obj\n$item\nendobj\n")
        }
        val xref = body.length
        body.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { body.append("${it.toString().padStart(10, '0')} 00000 n \n") }
        body.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return latin1(body.toString())
    }

    // --- WebP ---

    private fun le32(value: Long) = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array()

    private fun riffChunk(type: String, data: ByteArray) = concat(latin1(type), le32(data.size.toLong()), data, ByteArray(data.size and 1))

    private val VP8L = bytesOf(0x2f, 0x00, 0x00, 0x00, 0x10, 0x07, 0x10, 0x11, 0x11, 0x88, 0x88, 0xfe, 0x07, 0x00)

    /**
     * A 1x1 RIFF/WEBP file: one VP8L chunk, or with a date VP8X (EXIF flag),
     * VP8L and an EXIF chunk after the image, as the format puts it.
     * preamble: the EXIF chunk starts with "Exif\0\0", as some writers do.
     */
    fun webp(dateTimeOriginal: String? = null, preamble: Boolean = false): ByteArray {
        val chunks = if (dateTimeOriginal == null) {
            riffChunk("VP8L", VP8L.copyOf(13))
        } else {
            val exif = exifTiff(dateTimeOriginal = dateTimeOriginal).let { if (preamble) concat(latin1("Exif\u0000\u0000"), it) else it }
            concat(riffChunk("VP8X", bytesOf(0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0)), riffChunk("VP8L", VP8L.copyOf(13)), riffChunk("EXIF", exif))
        }
        return concat(latin1("RIFF"), le32(4L + chunks.size), latin1("WEBP"), chunks)
    }

    /** A WebP whose RIFF size and EXIF chunk claim far more bytes than the file has. */
    fun webpClaimingExif(riffSize: Long, exifLength: Long): ByteArray =
        concat(latin1("RIFF"), le32(riffSize), latin1("WEBP"), riffChunk("VP8X", bytesOf(0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0)), latin1("EXIF"), le32(exifLength))

    // --- MP3 and AAC ---

    /** MPEG-1 Layer III frames of silence (128 kb/s, 44.1 kHz); with an ID3v2 tag when asked. */
    fun mp3(frames: Int = 12, id3: Boolean = false, id3PadBytes: Int = 0): ByteArray {
        val frame = ByteArray(417).also { bytesOf(0xff, 0xfb, 0x90, 0xc4).copyInto(it) }
        val audio = concat(List(frames) { frame })
        if (!id3) {
            return audio
        }
        val title = concat(latin1("TIT2"), u32(6), u16(0), bytesOf(0), latin1("Test"), ByteArray(id3PadBytes))
        val size = title.size
        val syncSafe = bytesOf((size shr 21) and 0x7f, (size shr 14) and 0x7f, (size shr 7) and 0x7f, size and 0x7f)
        return concat(latin1("ID3"), bytesOf(3, 0, 0), syncSafe, title, audio)
    }

    /** ADTS AAC frames (AAC LC, 44.1 kHz, stereo) with empty payloads. */
    fun adts(frames: Int = 8): ByteArray {
        val length = 7 + 2
        val header = bytesOf(0xff, 0xf1, 0x50, 0x80 or ((length shr 11) and 0x03), (length shr 3) and 0xff, ((length and 0x07) shl 5) or 0x1f, 0xfc)
        val frame = concat(header, bytesOf(0x21, 0x10))
        return concat(List(frames) { frame })
    }

    // --- ISO base media (MP4, MOV, M4A, HEIC) ---

    private const val SECONDS_1904_TO_1970 = 2_082_844_800L

    data class Track(val handler: String, val codec: String)

    private fun sampleEntry(track: Track): ByteArray {
        val reserved = concat(ByteArray(6), u16(1))
        return when (track.handler) {
            "vide" -> {
                val visual = concat(ByteArray(16), u16(16), u16(16), u32(0x00480000), u32(0x00480000), u32(0))
                val rest = concat(u16(1), ByteArray(32), u16(0x18), bytesOf(0xff, 0xff))
                box(track.codec, reserved, visual, rest)
            }
            "soun" -> box(track.codec, reserved, concat(ByteArray(8), u16(2), u16(16), u16(0), u16(0), u32(44100L * 65536)))
            else -> box(track.codec, reserved)
        }
    }

    private fun trak(track: Track, id: Int): ByteArray {
        val stbl = box(
            "stbl",
            fullBox("stsd", 0, 0, u32(1), sampleEntry(track)),
            fullBox("stts", 0, 0, u32(0)),
            fullBox("stsc", 0, 0, u32(0)),
            fullBox("stsz", 0, 0, u32(0), u32(0)),
            fullBox("stco", 0, 0, u32(0)),
        )
        val hdlr = fullBox("hdlr", 0, 0, u32(0), latin1(track.handler), ByteArray(12), bytesOf(0))
        return box(
            "trak",
            fullBox("tkhd", 0, 3, u32(0), u32(0), u32(id), u32(0), u32(1000), ByteArray(60)),
            box("mdia", fullBox("mdhd", 0, 0, u32(0), u32(0), u32(1000), u32(1000), u32(0)), hdlr, box("minf", stbl)),
        )
    }

    private fun mvhd(creation: Instant?, durationMs: Long, version: Int): ByteArray {
        val seconds = creation?.let { it.epochSecond + SECONDS_1904_TO_1970 } ?: 0L
        val rest = concat(u32(0x00010000), u16(0x0100), ByteArray(10), ByteArray(36), ByteArray(24), u32(3))
        if (version == 1) {
            return fullBox("mvhd", 1, 0, u64(seconds), u64(seconds), u32(1000), u64(durationMs), rest)
        }
        return fullBox("mvhd", 0, 0, u32(seconds), u32(seconds), u32(1000), u32(durationMs), rest)
    }

    /** moov/meta with keys and ilst, the way iPhones write com.apple.quicktime.* values. */
    private fun appleMeta(values: Map<String, String>): ByteArray {
        val names = values.keys.toList()
        val keys = fullBox(
            "keys",
            0,
            0,
            u32(names.size),
            *names.map { concat(u32(8 + it.toByteArray().size), latin1("mdta"), it.toByteArray()) }.toTypedArray(),
        )
        val items = names.mapIndexed { index, name ->
            val data = box("data", u32(1), u32(0), values.getValue(name).toByteArray(StandardCharsets.UTF_8))
            concat(u32(8 + data.size), u32(index + 1), data)
        }
        val hdlr = fullBox("hdlr", 0, 0, u32(0), latin1("mdta"), ByteArray(12), bytesOf(0))
        return box("meta", hdlr, keys, box("ilst", *items.toTypedArray()))
    }

    val H264_AAC = listOf(Track("vide", "avc1"), Track("soun", "mp4a"))

    /** An MP4/MOV/M4A container with the given tracks. The samples aren't real; only the boxes are. */
    fun movie(
        brand: String = "isom",
        compatible: List<String>? = null,
        tracks: List<Track> = H264_AAC,
        creation: Instant? = null,
        durationMs: Long = 2000,
        mvhdVersion: Int = 0,
        apple: Map<String, String>? = null,
        /** moov after mdat, the way cameras write files before faststart. */
        moovLast: Boolean = false,
        mdatBytes: Int = 64,
        noMoov: Boolean = false,
    ): ByteArray {
        val ftyp = box(
            "ftyp",
            latin1(brand.padEnd(4, ' ')),
            u32(0x200),
            *(compatible ?: listOf(brand, "mp41")).map { latin1(it.padEnd(4, ' ')) }.toTypedArray(),
        )
        val moovParts = listOf(mvhd(creation, durationMs, mvhdVersion)) + tracks.mapIndexed { index, track -> trak(track, index + 1) } +
            listOfNotNull(apple?.let(::appleMeta))
        val moov = box("moov", *moovParts.toTypedArray())
        val mdat = box("mdat", ByteArray(mdatBytes) { 0x5a })
        return when {
            noMoov -> concat(ftyp, mdat)
            moovLast -> concat(ftyp, mdat, moov)
            else -> concat(ftyp, moov, mdat)
        }
    }

    /**
     * A HEIF container with a picture item that has no data, and EXIF when given a date: enough to sniff and
     * read the date, not to decode. exifLength: what iloc claims for the EXIF item instead of its real length;
     * exifPadBytes: real bytes after the EXIF.
     */
    fun heicShell(
        brand: String = "heic",
        dateTimeOriginal: String? = null,
        padBytes: Int = 0,
        compatible: String = "mif1heic",
        exifLength: Long? = null,
        exifPadBytes: Int = 0,
    ): ByteArray {
        val ftyp = box("ftyp", latin1(brand), u32(0), latin1(compatible))
        val exif = dateTimeOriginal?.let { concat(u32(6), latin1("Exif\u0000\u0000"), exifTiff(dateTimeOriginal = it), ByteArray(exifPadBytes)) } ?: ByteArray(0)
        val hdlr = fullBox("hdlr", 0, 0, u32(0), latin1("pict"), ByteArray(12), bytesOf(0))
        val pitm = fullBox("pitm", 0, 0, u16(1))
        fun infe(id: Int, type: String) = fullBox("infe", 2, 0, u16(id), u16(0), latin1(type), bytesOf(0))
        val iinf = fullBox("iinf", 0, 0, u16(if (exif.isNotEmpty()) 2 else 1), infe(1, "hvc1"), *(if (exif.isNotEmpty()) arrayOf(infe(2, "Exif")) else emptyArray()))
        fun build(exifOffset: Int): ByteArray {
            val items = mutableListOf(concat(u16(1), u16(0), u16(1), u32(0), u32(0)))
            if (exif.isNotEmpty()) {
                items += concat(u16(2), u16(0), u16(1), u32(exifOffset), u32(exifLength ?: exif.size.toLong()))
            }
            val iloc = fullBox("iloc", 0, 0, bytesOf(0x44, 0x00), u16(items.size), *items.toTypedArray())
            return box("meta", ByteArray(4), hdlr, pitm, iloc, iinf)
        }
        val pad = ByteArray(padBytes)
        val mdatStart = ftyp.size + build(0).size + 8 + pad.size
        return concat(ftyp, build(mdatStart), box("mdat", pad, exif))
    }

    /** The NAL units of an HEVC Annex B stream (00 00 01 or 00 00 00 01 before each). */
    fun nalUnits(annexB: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var at = 0
        while (at + 3 <= annexB.size) {
            if (annexB[at].toInt() == 0 && annexB[at + 1].toInt() == 0 && annexB[at + 2].toInt() == 1) {
                starts += at + 3
                at += 3
            } else {
                at += 1
            }
        }
        return starts.mapIndexed { index, start ->
            var end = if (index + 1 < starts.size) starts[index + 1] - 3 else annexB.size
            while (end > start && annexB[end - 1].toInt() == 0) {
                end -= 1
            }
            annexB.copyOfRange(start, end)
        }
    }

    /** One tile of a tiled HEIC: its decoder configuration (hvcC body) and its coded picture. */
    class Tile(val hvcC: ByteArray, val sample: ByteArray)

    /** A tile from an encoder's Annex B output: VPS, SPS and PPS go in hvcC, the rest is the sample (4-byte lengths). */
    fun hevcTile(annexB: ByteArray): Tile {
        val units = nalUnits(annexB)
        fun type(unit: ByteArray) = (unit[0].toInt() shr 1) and 0x3f
        val sets = listOf(32, 33, 34).map { kind -> units.filter { type(it) == kind } }
        val header = concat(
            bytesOf(1, 0x01, 0x60, 0, 0, 0, 0x90, 0, 0, 0, 0, 0, 90),
            bytesOf(0xf0, 0x00, 0xfc, 0xfd, 0xf8, 0xf8, 0, 0, 0x0f, sets.size),
        )
        val arrays = sets.mapIndexed { index, list ->
            concat(listOf(bytesOf(0x80 or (32 + index)), u16(list.size)) + list.flatMap { listOf(u16(it.size), it) })
        }
        val sample = concat(units.filter { type(it) !in 32..34 }.flatMap { listOf(u32(it.size), it) })
        return Tile(concat(listOf(header) + arrays), sample)
    }

    /**
     * A tiled HEIC the way phones save photos: the primary item is a grid of
     * columns x rows hvc1 tiles of tileWidth x tileHeight, cut to width x
     * height. Without tiles, each tile gets an empty decoder configuration and
     * sample: enough to read the sizes, not to decode.
     */
    fun heicGrid(
        width: Int,
        height: Int,
        tileWidth: Int,
        tileHeight: Int,
        columns: Int,
        rows: Int,
        tiles: List<Tile> = List(columns * rows) { Tile(bytesOf(1) + ByteArray(22), ByteArray(16)) },
        gridIspe: Pair<Int, Int>? = width to height,
    ): ByteArray {
        val count = columns * rows
        val gridId = count + 1
        val ftyp = box("ftyp", latin1("heic"), u32(0), latin1("mif1heic"))
        val hdlr = fullBox("hdlr", 0, 0, u32(0), latin1("pict"), ByteArray(12), bytesOf(0))
        val pitm = fullBox("pitm", 0, 0, u16(gridId))
        fun infe(id: Int, type: String) = fullBox("infe", 2, 0, u16(id), u16(0), latin1(type), bytesOf(0))
        val iinf = fullBox("iinf", 0, 0, u16(count + 1), *((1..count).map { infe(it, "hvc1") } + infe(gridId, "grid")).toTypedArray())
        val iref = fullBox("iref", 0, 0, box("dimg", u16(gridId), u16(count), *(1..count).map { u16(it) }.toTypedArray()))
        fun ispe(w: Int, h: Int) = fullBox("ispe", 0, 0, u32(w), u32(h))
        // ipco: tile i's hvcC is property i; then the tiles' ispe, then the grid's.
        val properties = tiles.map { box("hvcC", it.hvcC) } + ispe(tileWidth, tileHeight) + listOfNotNull(gridIspe?.let { ispe(it.first, it.second) })
        val tileIspe = count + 1
        val entries = (1..count).map { concat(u16(it), bytesOf(2, 0x80 or it, tileIspe)) } +
            concat(u16(gridId), if (gridIspe != null) bytesOf(1, tileIspe + 1) else bytesOf(0))
        val iprp = box("iprp", box("ipco", *properties.toTypedArray()), fullBox("ipma", 0, 0, u32(count + 1), *entries.toTypedArray()))
        val grid = bytesOf(0, 0, rows - 1, columns - 1) + u16(width) + u16(height)
        val idat = box("idat", grid)
        fun build(dataStart: Int): ByteArray {
            var offset = dataStart
            val items = tiles.mapIndexed { index, tile ->
                concat(u16(index + 1), u16(0), u16(0), u16(1), u32(offset), u32(tile.sample.size)).also { offset += tile.sample.size }
            } + concat(u16(gridId), u16(1), u16(0), u16(1), u32(0), u32(grid.size))
            val iloc = fullBox("iloc", 1, 0, bytesOf(0x44, 0x00), u16(items.size), *items.toTypedArray())
            return box("meta", ByteArray(4), hdlr, pitm, iloc, iinf, iref, iprp, idat)
        }
        val dataStart = ftyp.size + build(0).size + 8
        return concat(ftyp, build(dataStart), box("mdat", *tiles.map { it.sample }.toTypedArray()))
    }

    /**
     * A HEIC whose meta lists many items, each but the last two claiming
     * 65535 extents of zero bytes; the last two are the primary grid and the
     * Exif item, with data that isn't there. Small, but slow to read item by
     * item or extent by extent.
     */
    fun heicCrowded(items: Int): ByteArray {
        val ftyp = box("ftyp", latin1("heic"), u32(0), latin1("mif1heic"))
        val hdlr = fullBox("hdlr", 0, 0, u32(0), latin1("pict"), ByteArray(12), bytesOf(0))
        val grid = items - 1
        val pitm = fullBox("pitm", 0, 0, u16(grid))
        fun infe(id: Int, type: String) = fullBox("infe", 2, 0, u16(id), u16(0), latin1(type), bytesOf(0))
        val types = (1..items).map { id -> infe(id, if (id == grid) "grid" else if (id == items) "Exif" else "hvc1") }
        val iinf = fullBox("iinf", 0, 0, u16(items), *types.toTypedArray())
        val empty = (1 until grid).map { id -> concat(u16(id), u16(0), u16(0xffff)) }
        val iloc = fullBox("iloc", 0, 0, bytesOf(0x00, 0x00), u16(items), *empty.toTypedArray(), concat(u16(grid), u16(0), u16(0)), concat(u16(items), u16(0), u16(0)))
        return concat(ftyp, box("meta", ByteArray(4), hdlr, pitm, iloc, iinf))
    }

    val HTML = "<!doctype html><html><body><script>alert(1)</script></body></html>".toByteArray()
    val SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".toByteArray()
    val ZIP = concat(bytesOf(0x50, 0x4b, 0x03, 0x04), ByteArray(60))
    val ELF = concat(bytesOf(0x7f, 0x45, 0x4c, 0x46, 2, 1, 1, 0), ByteArray(120))
    val SCRIPT = "#!/bin/sh\necho hello\n".toByteArray()

    /**
     * The files in store/src/test/resources/fixtures, written by FixturesTest when
     * ARCHIVE_WRITE_FIXTURES=1. The JPEG, PNG and MP3 decode in browsers; the
     * MP4, MOV and HEIC hold the boxes only (no frames), enough to sniff and
     * read dates.
     */
    val FIXTURES: Map<String, () -> ByteArray> = linkedMapOf(
        "photo-2010-06-15.jpg" to { jpeg(dateTimeOriginal = "2010:06:15 14:30:00") },
        "pixels.png" to { png() },
        "one-page.pdf" to { pdf() },
        "silence.mp3" to { mp3() },
        "boxes-h264-2021-03-04.mp4" to { movie(creation = Instant.parse("2021-03-04T05:06:07Z")) },
        "boxes-hevc-2019-07-04.mov" to {
            movie(
                brand = "qt",
                compatible = listOf("qt"),
                tracks = listOf(Track("vide", "hvc1"), Track("soun", "mp4a")),
                apple = mapOf("com.apple.quicktime.creationdate" to "2019-07-04T23:30:00-0700"),
            )
        },
        "boxes-2015-12-31.heic" to { heicShell(dateTimeOriginal = "2015:12:31 22:00:00") },
    )
}
