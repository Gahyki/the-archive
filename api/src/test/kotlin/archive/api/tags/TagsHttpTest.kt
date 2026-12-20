package archive.api.tags

import archive.api.contract.Asset
import archive.api.contract.CapturedOnSource
import archive.api.contract.PartialDate
import archive.api.contract.PeopleListResponse
import archive.api.contract.PersonNames
import archive.api.contract.Visibility
import archive.api.testing.MetadataHttpTest
import archive.api.testing.blobInfo
import archive.api.testing.TestAccounts
import archive.openapi.RequestCheck
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.test.context.TestPropertySource
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@TestPropertySource(properties = ["archive.test.app=tags"])
class TagsHttpTest : MetadataHttpTest() {
    private lateinit var folderId: UUID

    @BeforeEach
    fun folder() {
        folderId = createFolder(premium, unique("Tagged")).id
    }

    private fun setTags(assetId: UUID, body: String, caller: Caller = premium2, check: RequestCheck = RequestCheck.VALID) =
        caller.put("/api/assets/$assetId/tags", body, check)

    private fun people(caller: Caller, q: String = ""): List<String> {
        val answer = caller.get("/api/people" + if (q.isEmpty()) "" else "?q=${URLEncoder.encode(q, StandardCharsets.UTF_8)}")
        assertEquals(200, answer.status)
        return read<PeopleListResponse>(answer).people.map { it.name }
    }

    @Test
    fun `anyone may tag a public file - a partial date and people, normalized and deduplicated`() {
        val file = uploadFile(premium, folderId, "beach.jpg")
        val answer = setTags(file.assetId, """{"capturedOn":{"year":2010,"month":6},"people":["  Ana   María ","ana maría","Jason Kim","ＪＡＳＯＮ ＫＩＭ"]}""")
        assertEquals(200, answer.status)
        val asset = read<Asset>(answer)
        assertEquals(PartialDate(2010, 6), asset.capturedOn)
        assertEquals(CapturedOnSource.USER, asset.capturedOnSource)
        assertEquals(listOf("Ana María", "Jason Kim"), asset.people.map { it.name })
        assertEquals(asset.people, read<Asset>(premium.get("/api/assets/${file.assetId}")).people)
    }

    @Test
    fun `the same name on another file is the same person`() {
        val first = uploadFile(premium, folderId, "one.jpg")
        val second = uploadFile(premium, folderId, "two.jpg")
        val a = read<Asset>(setTags(first.assetId, """{"capturedOn":null,"people":["Mina Park"]}"""))
        val b = read<Asset>(setTags(second.assetId, """{"capturedOn":null,"people":["mina  PARK"]}"""))
        assertEquals(a.people, b.people, "the first spelling stays")
    }

    @Test
    fun `a date read from the file stays 'file' until someone changes it, and null clears it`() {
        val file = uploadFile(premium, folderId, "exif.jpg", blobInfo(capturedOn = PartialDate(2010, 6, 15)))
        val peopleOnly = read<Asset>(setTags(file.assetId, """{"capturedOn":{"year":2010,"month":6,"day":15},"people":["Ana María"]}"""))
        assertEquals(CapturedOnSource.FILE, peopleOnly.capturedOnSource)
        val changed = read<Asset>(setTags(file.assetId, """{"capturedOn":{"year":2010,"month":6,"day":16},"people":[]}"""))
        assertEquals(CapturedOnSource.USER, changed.capturedOnSource)
        assertEquals(emptyList(), changed.people)
        val cleared = read<Asset>(setTags(file.assetId, """{"capturedOn":null,"people":[]}"""))
        assertNull(cleared.capturedOn)
        assertNull(cleared.capturedOnSource)
    }

    @Test
    fun `a future date read from the file (a wrong camera clock) can be saved back with people`() {
        val file = uploadFile(premium, folderId, "clock.jpg", blobInfo(capturedOn = PartialDate(2036)))
        val answer = setTags(file.assetId, """{"capturedOn":{"year":2036},"people":["Ana María"]}""")
        assertEquals(200, answer.status, answer.toString())
        val asset = read<Asset>(answer)
        assertEquals(CapturedOnSource.FILE, asset.capturedOnSource)
        assertEquals(listOf("Ana María"), asset.people.map { it.name })
        val future = setTags(file.assetId, """{"capturedOn":{"year":2037},"people":[]}""")
        assertEquals(400, future.status)
        assertEquals("That date hasn't happened yet.", message(future))
    }

    @Test
    fun `bad dates and too many people are refused`() {
        val file = uploadFile(premium, folderId, "bad.jpg")
        for (capturedOn in listOf("""{"year":2010,"day":3}""", """{"year":999}""", """{"year":2010,"month":13}""", "\"2010-06-15\"")) {
            assertEquals(400, setTags(file.assetId, """{"capturedOn":$capturedOn,"people":[]}""", check = RequestCheck.INVALID).status, capturedOn)
        }
        assertEquals(400, setTags(file.assetId, """{"capturedOn":{"year":2011,"month":2,"day":29},"people":[]}""").status, "a day the month doesn't have")
        assertEquals(400, setTags(file.assetId, """{"capturedOn":{"year":2027},"people":[]}""").status, "after tomorrow")
        val many = List(51) { "\"A\"" }.joinToString(",", "[", "]")
        assertEquals(400, setTags(file.assetId, """{"capturedOn":null,"people":$many}""", check = RequestCheck.INVALID).status)
        assertEquals(400, setTags(file.assetId, """{"capturedOn":null,"people":["   "]}""").status)
        assertEquals(400, setTags(file.assetId, """{"people":[]}""", check = RequestCheck.INVALID).status)
        assertEquals(400, setTags(file.assetId, """{"capturedOn":null,"people":[null]}""", check = RequestCheck.INVALID).status)
        assertEquals(200, setTags(file.assetId, """{"capturedOn":{"year":2024,"month":2,"day":29},"people":[]}""").status)
    }

    @Test
    fun `autocomplete matches the start of the name or of any word in it`() {
        val file = uploadFile(premium, folderId, "group.jpg")
        setTags(file.assetId, """{"capturedOn":null,"people":["Oberon Lee","Joon Oberon","Coberon","Oberonna Stone"]}""")
        assertEquals(listOf("Oberon Lee", "Oberonna Stone", "Joon Oberon"), people(premium, "ober"))
        assertEquals(listOf("Oberon Lee", "Oberonna Stone", "Joon Oberon"), people(premium, "  OBER  "))
        assertEquals(listOf("Oberon Lee", "Oberonna Stone", "Joon Oberon"), people(premium, "\tOBER\n"), "spacing, as names are spaced")
        assertEquals(listOf("Oberonna Stone"), people(premium, "ston"))
        assertEquals(listOf("Oberon Lee"), read<PeopleListResponse>(premium.get("/api/people?q=ober&limit=1")).people.map { it.name })
        assertEquals(400, premium.get("/api/people?limit=51", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/people?q=${"x".repeat(81)}", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/people?q=a&q=b", RequestCheck.INVALID).status)
        for (bad in listOf("q=%00", "q=a%00b", "q=a%7Fb")) {
            assertEquals(400, premium.get("/api/people?$bad", RequestCheck.INVALID).status, bad)
        }
        assertEquals(400, premium.get("/api/people?q=%C3%28").status, "not UTF-8")
        assertEquals(400, premium.get("/api/people?other=%C3%28", RequestCheck.INVALID).status, "not UTF-8, in a parameter the route doesn't read")
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `people only on files in someone's private or shared folder, or on no file, stay hidden`(visibility: Visibility) {
        val hidden = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
        val secret = insertAsset(hidden, "secret.jpg", TestAccounts.OTHER_PREMIUM)
        val name = "Zed ${visibility.wire}"
        val person = jdbc.sql("insert into people (name, name_key) values (:name, :key) returning id")
            .param("name", name)
            .param("key", PersonNames.key(name))
            .query(UUID::class.java)
            .single()
        jdbc.sql("insert into asset_people (asset_id, person_id) values (:asset, :person)").param("asset", secret).param("person", person).update()
        assertEquals(emptyList(), people(premium, name))
        assertEquals(emptyList(), people(owner, name))
        assertEquals(listOf(name), people(premium2, name))

        val file = uploadFile(premium, folderId, "untag.jpg")
        setTags(file.assetId, """{"capturedOn":null,"people":["Quinn Gone"]}""")
        assertEquals(listOf("Quinn Gone"), people(premium, "quinn"))
        setTags(file.assetId, """{"capturedOn":null,"people":[]}""")
        assertEquals(emptyList(), people(premium, "quinn"))
    }

    @Test
    fun `two saves adding the same new people in opposite order both succeed`() {
        val file = uploadFile(premium, folderId, "pair.jpg")
        val (ana, ben) = unique("Ana") to unique("Ben")
        sideConnection().use { other ->
            other.run("insert into people (name, name_key) values (?, ?) on conflict (name_key) do nothing", ana, PersonNames.key(ana))
            val answer = inBackground { setTags(file.assetId, """{"capturedOn":null,"people":[${quote(ben)},${quote(ana)}]}""") }
            untilSomeoneWaits()
            other.run("insert into people (name, name_key) values (?, ?) on conflict (name_key) do nothing", ben, PersonNames.key(ben))
            other.commit()
            val saved = answer.get()
            assertEquals(200, saved.status, saved.toString())
            assertEquals(listOf(ana, ben), read<Asset>(saved).people.map { it.name })
        }
    }

    @Test
    fun `members are refused, and a missing asset is 404`() {
        val file = uploadFile(premium, folderId, "member.jpg")
        assertEquals(403, setTags(file.assetId, """{"capturedOn":null,"people":[]}""", member).status)
        assertEquals(403, member.get("/api/people").status)
        assertEquals(404, setTags(UUID.fromString("00000000-0000-4000-8000-00000000abcd"), """{"capturedOn":null,"people":[]}""").status)
    }
}
