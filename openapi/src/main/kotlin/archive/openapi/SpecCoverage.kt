package archive.openapi

/** Compares the routes an app serves ("GET /api/folders/{folderId}") with a spec, both ways. */
object SpecCoverage {
    fun problems(spec: OpenApiSpec, served: Set<String>): List<String> {
        val documented = spec.operations.associateBy { "${it.method} ${it.pathTemplate}" }
        val problems = mutableListOf<String>()
        for (route in served.sorted()) {
            if (route !in documented) {
                problems += "$route is served but not in ${spec.name}"
            }
        }
        for ((route, operation) in documented) {
            if (route !in served) {
                problems += "${operation.id} ($route) is in ${spec.name} but not served"
            }
        }
        return problems
    }
}
