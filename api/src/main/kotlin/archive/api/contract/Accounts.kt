package archive.api.contract

import com.fasterxml.jackson.annotation.JsonValue

/** TheWeb's roles, highest first. Archive admits owner and premium; members are refused. */
enum class Role(@get:JsonValue val wire: String) {
    OWNER("owner"),
    PREMIUM("premium"),
    MEMBER("member"),
    ;

    companion object {
        fun fromWire(value: String): Role? = entries.firstOrNull { it.wire == value }
    }
}

/** sub: the stable account id from sign-in. email: shown as the uploader, never checked. */
data class Account(val sub: String, val email: String, val role: Role)

data class MeResponse(val account: Account)
