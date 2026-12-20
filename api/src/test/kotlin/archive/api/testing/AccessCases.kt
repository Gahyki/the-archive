package archive.api.testing

import archive.api.access.AccessDecision
import archive.api.access.AccessDenial
import archive.api.access.AccessRequest
import archive.api.access.AssetAction
import archive.api.access.AssetRef
import archive.api.access.FolderAction
import archive.api.access.FolderRef
import archive.api.contract.Account
import archive.api.contract.Role
import archive.api.contract.Visibility
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * openapi/cases/access.json as Kotlin values. The web's can() runs the same
 * file; ArchiveAccessTest checks every case:
 * `AccessCases.cases.forEach { assertEquals(it.expected, policy.can(it.account, it.request), it.why) }`.
 */
object AccessCases {
    data class Case(val why: String, val account: Account, val request: AccessRequest, val expected: AccessDecision)

    data class Admits(val account: Account, val admits: Boolean)

    private val root: JsonNode by lazy {
        TestJson.mapper.readTree(AccessCases::class.java.getResource("/openapi/cases/access.json")!!.readText())
    }

    private val accounts: Map<String, Account> by lazy {
        root.path("accounts").properties().associate { (name, node) ->
            name to Account(node.text("sub"), node.text("email"), Role.fromWire(node.text("role")) ?: error("role of $name"))
        }
    }

    private val folders: Map<String, FolderRef> by lazy {
        root.path("folders").properties().associate { (name, node) ->
            val parent = node.path("parentId")
            name to FolderRef(
                UUID.fromString(node.text("id")),
                if (parent.isNull) null else UUID.fromString(parent.asString()),
                Visibility.fromWire(node.text("visibility")) ?: error("visibility of $name"),
                node.text("ownerSub"),
            )
        }
    }

    private val assets: Map<String, AssetRef> by lazy {
        root.path("assets").properties().associate { (name, node) ->
            name to AssetRef(UUID.fromString(node.text("id")), UUID.fromString(node.text("folderId")), node.text("uploaderSub"))
        }
    }

    val admits: List<Admits> by lazy {
        root.path("admits").values().map { Admits(accounts.getValue(it.text("account")), it.path("admits").asBoolean()) }
    }

    val cases: List<Case> by lazy {
        root.path("cases").values().flatMap { entry ->
            val expected = decision(entry.text("expected"))
            entry.path("accounts").values().flatMap { account ->
                entry.path("actions").values().map { action ->
                    Case(entry.text("why"), accounts.getValue(account.asString()), request(entry, action.asString()), expected)
                }
            }
        }
    }

    private fun request(entry: JsonNode, action: String): AccessRequest {
        val wire = action.uppercase().replace('-', '_')
        return when {
            action == "create-folder" -> AccessRequest.CreateFolder(
                folders.getValue(entry.text("parent")),
                Visibility.fromWire(entry.text("visibility")) ?: error("visibility in ${entry.text("why")}"),
            )
            entry.has("asset") -> AccessRequest.OnAsset(
                AssetAction.valueOf(wire),
                assets.getValue(entry.text("asset")),
                folders.getValue(entry.text("folder")),
            )
            else -> AccessRequest.OnFolder(FolderAction.valueOf(wire), folders.getValue(entry.text("folder")))
        }
    }

    private fun decision(expected: String): AccessDecision =
        if (expected == "allowed") AccessDecision.Allowed else AccessDecision.Denied(AccessDenial.valueOf(expected.uppercase().replace('-', '_')))

    private fun JsonNode.text(field: String): String = path(field).asString().ifEmpty { error("$field missing in $this") }
}
