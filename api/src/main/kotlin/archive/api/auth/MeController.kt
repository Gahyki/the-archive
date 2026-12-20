package archive.api.auth

import archive.api.contract.Account
import archive.api.contract.MeResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class MeController {
    @GetMapping("/api/me")
    fun me(account: Account) = MeResponse(account)
}
