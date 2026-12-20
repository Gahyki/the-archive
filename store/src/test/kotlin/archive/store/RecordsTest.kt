package archive.store

import archive.openapi.OpenApiSpec
import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.DerivativeState
import archive.store.disk.ReadResult
import archive.store.disk.Records
import archive.store.disk.StoredNames
import archive.store.testing.TestStore
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RecordsTest {
    @Test
    fun `an info json written in format 1 by the first (TypeScript) store still reads, and maps to BlobInfo`() {
        val file = Path.of(javaClass.getResource("/fixtures/info-format-1.json")!!.toURI())
        val stored = assertIs<ReadResult.Found<*>>(Records.readBlob(file)).value as archive.store.disk.StoredBlob
        val info = stored.toBlobInfo()
        assertEquals(DerivativeState.READY, info.derivative)
        assertEquals("video/mp4", info.renditions.display?.mime)
        assertEquals(emptyList(), OpenApiSpec.store.checkSchema("BlobInfo", TestStore.JSON.writeValueAsString(info)))
    }

    @Test
    fun `every name stored on disk is one the wire types still know`() {
        StoredNames.KINDS.forEach { kind -> assertTrue(AssetKind.entries.any { it.wire == kind }, kind) }
        StoredNames.MIMES.forEach { mime -> assertTrue(AcceptedMime.fromWire(mime) != null, mime) }
        StoredNames.DERIVATIVE_STATES.forEach { state -> assertTrue(DerivativeState.entries.any { it.wire == state }, state) }
    }
}
