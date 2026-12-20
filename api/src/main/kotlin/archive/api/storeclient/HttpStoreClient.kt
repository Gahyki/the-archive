package archive.api.storeclient

import archive.api.config.ApiConfig
import archive.api.contract.ErrorCode
import archive.api.contract.UploadLimits
import archive.grant.GrantValues
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Calls the store over HTTP. No redirects are followed and answers that
 * aren't the contract are errors: a tunnel's own error page is not the store.
 * The timeout covers the whole call, body included, and an answer over
 * 64 KiB is refused. A refusal carries the store's own message only when
 * its body is the store's ApiError.
 */
class HttpStoreClient(
    override val publicUrl: String,
    private val internalUrl: String,
    private val json: JsonMapper,
    private val http: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(5))
        .build(),
) : StoreClient {
    override fun health(timeout: Duration) {
        val body = call("GET", "/health", null, timeout, expectJson = true)
        if (runCatching { json.readTree(body).path("status").asString() }.getOrNull() != "ok") {
            throw StoreRequestException("The store's answer was not understood.", 200, null)
        }
    }

    override fun completeUpload(uploadId: String, grant: String, timeout: Duration): StoreBlobInfo =
        blob(call("POST", "/uploads/${segment(uploadId)}/complete", grant, timeout, expectJson = true))

    override fun blobInfo(blobId: String, grant: String, timeout: Duration): StoreBlobInfo =
        blob(call("GET", "/blobs/${segment(blobId)}", grant, timeout, expectJson = true))

    override fun deleteBlob(blobId: String, grant: String, timeout: Duration) {
        call("DELETE", "/blobs/${segment(blobId)}", grant, timeout, expectJson = false)
    }

    private fun blob(body: String): StoreBlobInfo {
        val info = try {
            json.readValue(body, StoreBlobInfo::class.java).also { it.capturedOn?.validated("capturedOn") }
        } catch (error: Exception) {
            throw StoreRequestException("The store's answer was not understood.", 200, null, error)
        }
        if (!GrantValues.isBlobId(info.blobId) || info.size !in 0..UploadLimits.MAX_DECLARED_SIZE) {
            throw StoreRequestException("The store's answer was not understood.", 200, null)
        }
        return info
    }

    private fun call(method: String, path: String, grant: String?, timeout: Duration, expectJson: Boolean): String {
        val builder = HttpRequest.newBuilder(URI.create(internalUrl + path))
            .timeout(timeout)
            .method(method, HttpRequest.BodyPublishers.noBody())
        if (grant != null) {
            builder.header("Authorization", "Bearer $grant")
        }
        val call = http.sendAsync(builder.build()) { info -> CappedBody(MAX_ANSWER_BYTES, info.statusCode()) }
        val response = try {
            call.get(timeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (error: InterruptedException) {
            call.cancel(true)
            Thread.currentThread().interrupt()
            throw StoreRequestException("The store did not answer.", null, null, error)
        } catch (error: TimeoutException) {
            call.cancel(true)
            throw StoreRequestException("The store did not answer.", null, null, error)
        } catch (error: ExecutionException) {
            val tooLarge = error.cause as? AnswerTooLarge
            if (tooLarge != null) {
                throw StoreRequestException("The store's answer was not understood.", tooLarge.status, null, error)
            }
            throw StoreRequestException("The store did not answer.", null, null, error)
        }
        val status = response.statusCode()
        val isJson = response.headers().firstValue("Content-Type").orElse("").startsWith("application/json")
        if (status !in 200..299) {
            val error = if (isJson) runCatching { json.readTree(response.body().decodeToString()).path("error") }.getOrNull() else null
            val code = error?.path("code")?.takeIf { it.isString }?.let { ErrorCode.fromWire(it.asString()) }
            val message = error?.path("message")?.takeIf { code != null && it.isString }?.asString()?.take(MAX_MESSAGE_LENGTH)
            throw StoreRequestException(message ?: "The store answered $status.", status, code)
        }
        if (expectJson && !isJson) {
            throw StoreRequestException("The store's answer was not understood.", status, null)
        }
        return response.body().decodeToString()
    }

    private fun segment(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private companion object {
        const val MAX_ANSWER_BYTES = 64 * 1024

        /** The store's own messages are fixed sentences for people; anything longer isn't one. */
        const val MAX_MESSAGE_LENGTH = 300
    }
}

internal class AnswerTooLarge(val status: Int) : IOException("The answer is too large.")

/** Collects an answer of at most cap bytes; past that it stops reading and fails. */
internal class CappedBody(private val cap: Int, private val status: Int) : HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()
    private val bytes = ByteArrayOutputStream()
    private var subscription: Flow.Subscription? = null

    override fun getBody(): CompletionStage<ByteArray> = result

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        subscription.request(Long.MAX_VALUE)
    }

    override fun onNext(item: List<ByteBuffer>) {
        for (buffer in item) {
            if (result.isDone) {
                return
            }
            if (bytes.size() + buffer.remaining() > cap) {
                subscription?.cancel()
                result.completeExceptionally(AnswerTooLarge(status))
                return
            }
            val chunk = ByteArray(buffer.remaining())
            buffer.get(chunk)
            bytes.write(chunk)
        }
    }

    override fun onError(throwable: Throwable) {
        result.completeExceptionally(throwable)
    }

    override fun onComplete() {
        result.complete(bytes.toByteArray())
    }
}

@Configuration(proxyBeanMethods = false)
class StoreClientConfig {
    @Bean
    fun storeClient(config: ApiConfig, json: JsonMapper): StoreClient =
        HttpStoreClient(config.storeUrl, config.storeInternalUrl, json)
}
