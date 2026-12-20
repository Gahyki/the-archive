package archive.api.testing

import archive.api.http.WebConfig
import tools.jackson.databind.json.JsonMapper

/** The api's own JSON settings, for unit tests that don't start the app. */
object TestJson {
    val mapper: JsonMapper = JsonMapper.builder().also { WebConfig().strictJson().customize(it) }.build()
}
