# The api as a GraalVM native image: vercel.json's api service, on Vercel's Container runtime.
# Build from the repo's root: docker build -f api/Dockerfile -t archive-api .
# The build checks every dependency against gradle/verification-metadata.xml, as the normal one does.

FROM ghcr.io/graalvm/native-image-community:25.0.2@sha256:0d936f32bb8acb5bc60c41b33e05f064d7a6aaf36b726538296c54949bd4a3c0 AS build
# The binary decodes its environment with the charset native-image ran under, whatever the locale at
# run time. This image's LANG names a locale it doesn't have, which means ASCII; C.UTF-8 it has.
ENV LANG=C.UTF-8 LC_ALL=C.UTF-8
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY grant grant
COPY openapi openapi
COPY api api
# settings.gradle.kts names the store too; its build file is enough to configure it.
COPY store/build.gradle.kts store/build.gradle.kts
RUN ./gradlew --no-daemon -q -Pnative :api:nativeCompile

# The image links glibc and zlib from the system; Debian slim has both (distroless base has no zlib).
FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e
COPY --from=build /src/api/build/native/nativeCompile/ /app/
USER 65532:65532
# No HOST: the api listens on 127.0.0.1 unless HOST is set, so this image answers nobody outside
# itself until a deploy sets HOST on purpose. Vercel's Production settings set HOST=0.0.0.0, and
# PORT=8080, the port Vercel sends requests to, which must equal ARCHIVE_API_PORT here.
ENV ARCHIVE_API_PORT=8080
EXPOSE 8080
ENTRYPOINT ["/app/archive-api"]
