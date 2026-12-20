package archive.api.folders

import archive.api.contract.Account
import archive.api.contract.CreateFolderRequest
import archive.api.contract.Folder
import archive.api.contract.FolderListResponse
import archive.api.contract.InvalidInput
import archive.api.contract.UpdateFolderRequest
import archive.api.contract.Uuids
import archive.api.http.QueryParams
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class FoldersController(private val folders: FolderService) {
    @GetMapping("/api/folders")
    fun list(account: Account) = FolderListResponse(folders.list(account))

    @PostMapping("/api/folders")
    fun create(account: Account, @RequestBody body: CreateFolderRequest): ResponseEntity<Folder> =
        ResponseEntity.status(HttpStatus.CREATED).body(folders.create(account, body.validated()))

    @PatchMapping("/api/folders/{folderId}")
    fun update(account: Account, @PathVariable folderId: String, @RequestBody body: UpdateFolderRequest): Folder =
        folders.update(account, Uuids.parse(folderId, "folderId"), body.validated())

    @DeleteMapping("/api/folders/{folderId}")
    fun delete(account: Account, @PathVariable folderId: String, request: HttpServletRequest): ResponseEntity<Void> {
        val id = Uuids.parse(folderId, "folderId")
        val recursive = when (QueryParams.one(request, "recursive")) {
            null, "false" -> false
            "true" -> true
            else -> throw InvalidInput("recursive", "Use true or false.")
        }
        folders.delete(account, id, recursive)
        return ResponseEntity.noContent().build()
    }
}
