package archive.api.access

import archive.api.contract.Account
import archive.api.contract.Folders
import archive.api.contract.Role
import archive.api.contract.Visibility
import archive.api.testing.AccessCases
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The rules hold every shared case (openapi/cases/access.json, which the web's copy runs too). */
class ArchiveAccessTest {
    @Test
    fun `every shared case gets its expected decision`() {
        for (case in AccessCases.cases) {
            assertEquals(case.expected, ArchiveAccess.can(case.account, case.request), "${case.why}: ${case.account.sub} ${case.request}")
        }
    }

    @Test
    fun `owner and premium accounts are admitted, members and the system owner are not`() {
        for (entry in AccessCases.admits) {
            assertEquals(entry.admits, ArchiveAccess.admits(entry.account), entry.account.sub)
        }
        assertFalse(ArchiveAccess.admits(Account(Folders.SYSTEM_SUB, "owner@example.com", Role.OWNER)))
    }

    @Test
    fun `the api's policy is this one`() {
        assertSame(ArchiveAccess, AccessConfig().accessPolicy())
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `a private or shared folder stays hidden from every other account, the owner role included, whatever is asked`(
        visibility: Visibility,
    ) {
        val owner = Account("test:premium", "premium@example.com", Role.PREMIUM)
        val folder = FolderRef(UUID.randomUUID(), Folders.PUBLIC_ROOT_ID, visibility, owner.sub)
        val asset = AssetRef(UUID.randomUUID(), folder.id, owner.sub)
        val others = listOf(Account("test:owner", "owner@example.com", Role.OWNER), Account("test:premium-2", "p2@example.com", Role.PREMIUM))
        val requests = FolderAction.entries.map { AccessRequest.OnFolder(it, folder) } +
            AssetAction.entries.map { AccessRequest.OnAsset(it, asset, folder) } +
            Visibility.entries.map { AccessRequest.CreateFolder(folder, it) }
        for (other in others) {
            for (request in requests) {
                assertEquals(AccessDecision.Denied(AccessDenial.NOT_VISIBLE), ArchiveAccess.can(other, request), "${other.sub} $request")
            }
        }
        assertTrue(requests.filterNot { it is AccessRequest.CreateFolder }.all { ArchiveAccess.can(owner, it) == AccessDecision.Allowed })
    }
}
