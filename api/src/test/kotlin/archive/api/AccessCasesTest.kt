package archive.api

import archive.api.access.AccessDecision
import archive.api.access.AccessDenial
import archive.api.access.AccessRequest
import archive.api.access.AssetAction
import archive.api.access.FolderAction
import archive.api.contract.Role
import archive.api.testing.AccessCases
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The shared access cases read into the Kotlin types whole, and they cover every action and answer. */
class AccessCasesTest {
    @Test
    fun `every case reads into the api's types`() {
        assertTrue(AccessCases.cases.isNotEmpty())
        assertEquals(Role.entries.toSet(), AccessCases.admits.map { it.account.role }.toSet())
    }

    @Test
    fun `the cases use every action and every denial`() {
        val requests = AccessCases.cases.map { it.request }
        assertEquals(FolderAction.entries.toSet(), requests.filterIsInstance<AccessRequest.OnFolder>().map { it.action }.toSet())
        assertEquals(AssetAction.entries.toSet(), requests.filterIsInstance<AccessRequest.OnAsset>().map { it.action }.toSet())
        assertTrue(requests.any { it is AccessRequest.CreateFolder })
        val answers = AccessCases.cases.map { it.expected }.toSet()
        assertEquals(AccessDenial.entries.map { AccessDecision.Denied(it) }.toSet() + AccessDecision.Allowed, answers)
    }
}
