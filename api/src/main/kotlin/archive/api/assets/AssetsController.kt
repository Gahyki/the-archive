package archive.api.assets

import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.AssetListResponse
import archive.api.contract.AssetPages
import archive.api.contract.InvalidInput
import archive.api.contract.UpdateAssetRequest
import archive.api.contract.Uuids
import archive.api.contract.ViewGrantResponse
import archive.api.http.QueryParams
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class AssetsController(private val assets: AssetService) {
    @GetMapping("/api/folders/{folderId}/assets")
    fun list(account: Account, @PathVariable folderId: String, request: HttpServletRequest): AssetListResponse {
        val id = Uuids.parse(folderId, "folderId")
        val cursorText = QueryParams.one(request, "cursor")
        val limit = QueryParams.int(request, "limit", AssetPages.DEFAULT_SIZE, 1..AssetPages.MAX_SIZE)
        val cursor = cursorText?.let {
            if (it.isEmpty() || it.length > AssetPages.MAX_CURSOR_LENGTH) null else Cursor.decode(it)
        }
        if (cursorText != null && cursor == null) {
            throw InvalidInput("cursor", "That isn't a page cursor from this list.")
        }
        return assets.list(account, id, cursor, limit)
    }

    @GetMapping("/api/assets/{assetId}")
    fun get(account: Account, @PathVariable assetId: String): Asset = assets.get(account, Uuids.parse(assetId, "assetId"))

    @PatchMapping("/api/assets/{assetId}")
    fun update(account: Account, @PathVariable assetId: String, @RequestBody body: UpdateAssetRequest): Asset =
        assets.update(account, Uuids.parse(assetId, "assetId"), body.validated())

    @DeleteMapping("/api/assets/{assetId}")
    fun delete(account: Account, @PathVariable assetId: String): ResponseEntity<Void> {
        assets.delete(account, Uuids.parse(assetId, "assetId"))
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/api/assets/{assetId}/view")
    fun view(account: Account, @PathVariable assetId: String): ViewGrantResponse = assets.view(account, Uuids.parse(assetId, "assetId"))
}
