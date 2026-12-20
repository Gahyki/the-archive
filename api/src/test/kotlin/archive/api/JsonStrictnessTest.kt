package archive.api

import archive.api.contract.CreateFolderRequest
import archive.api.contract.CreateUploadRequest
import archive.api.contract.PartialDate
import archive.api.contract.SetTagsRequest
import archive.api.contract.UpdateAssetRequest
import archive.api.contract.UpdateFolderRequest
import archive.api.testing.TestJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/** Bodies are read as strictly as the spec reads them. */
class JsonStrictnessTest {
    private inline fun <reified T> read(text: String): T = TestJson.mapper.readValue(text, T::class.java)

    @Test
    fun `well-formed bodies are read, with defaults`() {
        val folder = read<CreateFolderRequest>("""{"parentId":"00000000-0000-4000-8000-000000000001","name":"Trips"}""")
        assertEquals("public", folder.visibility.wire)
        assertEquals(UpdateFolderRequest(name = "Trips"), read<UpdateFolderRequest>("""{"name":"Trips"}"""))
        assertEquals(UpdateAssetRequest(folderId = "x"), read<UpdateAssetRequest>("""{"folderId":"x"}"""))
        assertEquals(PartialDate(2010, 6), read<PartialDate>("""{"year":2010,"month":6}"""))
    }

    @Test
    fun `unknown fields, wrong types and duplicate keys are refused`() {
        val refused = listOf<() -> Any>(
            { read<CreateFolderRequest>("""{"parentId":"x","name":"a","ownerSub":"me"}""") },
            { read<CreateFolderRequest>("""{"parentId":"x","name":"a","name":"b"}""") },
            { read<CreateFolderRequest>("""{"parentId":"x","name":5}""") },
            { read<CreateFolderRequest>("""{"parentId":"x","name":"a","visibility":"secret"}""") },
            { read<CreateFolderRequest>("""{"parentId":"x","name":"a","visibility":0}""") },
            { read<CreateFolderRequest>("""{"parentId":"x"}""") },
            { read<CreateFolderRequest>("""{"parentId":"x","name":"a"} trailing""") },
            { read<PartialDate>("""{"year":"2010"}""") },
            { read<PartialDate>("""{"year":2010.5}""") },
            { read<PartialDate>("""{"year":null}""") },
            { read<PartialDate>("""{"year":2020,"month":null}""") },
            { read<PartialDate>("""{"year":2020,"month":1,"day":null}""") },
            { read<SetTagsRequest>("""{"capturedOn":null,"people":[null]}""") },
            { read<UpdateFolderRequest>("""{"name":null,"parentId":"x"}""") },
            { read<UpdateFolderRequest>("""{"name":"a","parentId":null}""") },
            { read<UpdateAssetRequest>("""{"name":null,"folderId":"x"}""") },
            { read<UpdateAssetRequest>("""{"name":"a","folderId":null}""") },
            { read<SetTagsRequest>("""{"people":[]}""") },
            { read<CreateUploadRequest>("""{"folderId":"x","name":"a","size":"5","mime":"image/png"}""") },
            { read<CreateUploadRequest>("""{"folderId":"x","name":"a","size":5,"mime":"text/html"}""") },
        )
        for ((index, attempt) in refused.withIndex()) {
            assertFails("case $index should be refused") { attempt() }
        }
    }
}
