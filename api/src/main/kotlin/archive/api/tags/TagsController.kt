package archive.api.tags

import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.InvalidInput
import archive.api.contract.PeopleListResponse
import archive.api.contract.PersonNames
import archive.api.contract.SetTagsRequest
import archive.api.contract.Uuids
import archive.api.contract.hasControlCharacters
import archive.api.http.QueryParams
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class TagsController(private val tags: TagService) {
    @PutMapping("/api/assets/{assetId}/tags")
    fun setTags(account: Account, @PathVariable assetId: String, @RequestBody body: SetTagsRequest): Asset =
        tags.setTags(account, Uuids.parse(assetId, "assetId"), body.validated())

    @GetMapping("/api/people")
    fun listPeople(account: Account, request: HttpServletRequest): PeopleListResponse {
        val query = QueryParams.one(request, "q")
        when {
            query == null -> {}
            query.length > PersonNames.MAX_LENGTH -> throw InvalidInput("q", "Use at most ${PersonNames.MAX_LENGTH} characters.")
            hasControlCharacters(PersonNames.normalize(query)) -> throw InvalidInput("q", "Names cannot contain control characters.")
        }
        val limit = QueryParams.int(request, "limit", PersonNames.DEFAULT_LIMIT, 1..PersonNames.MAX_LIMIT)
        return tags.listPeople(account, query, limit)
    }
}
