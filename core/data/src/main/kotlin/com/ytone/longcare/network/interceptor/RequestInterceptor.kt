package com.ytone.longcare.network.interceptor

import com.ytone.longcare.common.config.RuntimeConfigProvider
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.common.utils.logI
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.common.network.RequestSessionGeneration
import com.ytone.longcare.model.User
import com.ytone.longcare.model.UserAccountSession
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONObject
import com.ytone.longcare.model.photoOwner
import java.security.SecureRandom
import java.io.IOException
import javax.inject.Inject

class RequestInterceptor @Inject constructor(
    private val userSessionRepository: UserSessionRepository,
    private val runtimeConfigProvider: RuntimeConfigProvider,
    private val requestDeviceInfoProvider: RequestDeviceInfoProvider,
    private val requestCryptoProvider: RequestCryptoProvider,
    private val privacyConsentManager: PrivacyConsentManager,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val requestBody = request.body
        if (!isBusinessUrl(url)) {
            return chain.proceed(request)
        }

        // Retrofit may queue a position until after a relogin. Bind headers to the same snapshot
        // checked here so that a later operator's credentials can never sign that position.
        val snapshot = userSessionRepository.sessionSnapshot.value
        val expectedLogin = request.tag(UserAccountSession::class.java)
        if (expectedLogin != null && (snapshot.accountSession !== expectedLogin || snapshot.user == null)) {
            throw IOException("Location request login changed")
        }
        val attempt = request.tag(SinglePostAttempt::class.java)
        if (attempt != null && (snapshot.generation != attempt.generation || snapshot.user?.photoOwner() != attempt.owner)) {
            throw IOException("POST session ended")
        }
        val encrypted = try {
            val key = generateRandomString(32)
            val builder = request.newBuilder()
                .tag(AesKeyTag::class.java, AesKeyTag(key))
                .tag(RequestSessionGeneration::class.java, snapshot.user?.let { RequestSessionGeneration(snapshot.generation) })
            iniHttpHeader(key, snapshot.user).forEach { (name, value) -> builder.addHeader(name, value) }

            val contentType = requestBody?.contentType()
            if (requestBody != null && !contentType?.type.equals("multipart", ignoreCase = true)) {
                val buffer = Buffer()
                requestBody.writeTo(buffer)
                val requestBodyBytes = buffer.readByteArray()
                // KLogger 只对日志文本脱敏；requestBodyBytes 保持原始内容并直接用于后续加密。
                if (runtimeConfigProvider.isDebug) {
                    val requestBodyLog = if (requestBodyBytes.size <= MAX_LOGGABLE_BODY_BYTES) {
                        String(requestBodyBytes, Charsets.UTF_8)
                    } else {
                        "<omitted large request body: ${requestBodyBytes.size} bytes>"
                    }
                    logI(
                        "【请求加密前】URL: ${url}\n请求体（日志已脱敏）: $requestBodyLog",
                        tag = "RequestInterceptor",
                    )
                }

                val payload = JSONObject().put("ParamJsonString", encryptRequest(key, requestBodyBytes))
                val encryptedBody = payload.toString().toRequestBody(contentType)
                val body = attempt?.singleUse(encryptedBody) {
                    val current = userSessionRepository.sessionSnapshot.value
                    if (current.generation != attempt.generation || current.user?.photoOwner() != attempt.owner) {
                        throw IOException("POST session ended before writing")
                    }
                } ?: encryptedBody
                builder.method(request.method, body)
            }
            builder.build()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed to encrypt business request", e)
        }
        return chain.proceed(encrypted)
    }

    private fun isBusinessUrl(url: HttpUrl): Boolean {
        val base = runtimeConfigProvider.baseUrl.toHttpUrl()
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port) return false
        val basePath = base.encodedPath.trimEnd('/')
        return url.encodedPath == basePath || url.encodedPath.startsWith("$basePath/")
    }

    private fun iniHttpHeader(randomString: String, user: User?): Map<String, String> {
        val baseMap = mutableMapOf<String, Any>(
            "userId" to (user?.userId ?: 0),
            "token" to user?.token.orEmpty(),
            "accountId" to (user?.accountId ?: 0),
            "companyId" to (user?.companyId ?: 0),
            "userIdentity" to (user?.userIdentity ?: 0),
            "nonce" to randomString,
            "timeSpan" to System.currentTimeMillis(),
            "platform" to "android",
            "versionCode" to requestDeviceInfoProvider.getAppVersionCode(),
            "versionName" to requestDeviceInfoProvider.getAppVersionName(),
            "channel" to "office"
        )
        // 用户同意隐私政策后才发送 deviceId，避免在同意前访问 ANDROID_ID
        if (privacyConsentManager.isPrivacyConsented) {
            baseMap["deviceId"] = requestDeviceInfoProvider.getAppInstanceId()
        }
        val headerInfo = JSONObject(baseMap).toString()

        // 请求头日志同样由 KLogger 脱敏，不改变实际加密内容。
        if (runtimeConfigProvider.isDebug) {
            logI(
                "【请求头加密前】请求头（日志已脱敏）: $headerInfo",
                tag = "RequestInterceptor",
            )
        }

        return mapOf(
            "AesKeyString" to getAKHead(randomString),
            "BaseParamString" to encryptRequest(randomString, headerInfo)
        )
    }

    private fun getAKHead(data: String): String {
        return requestCryptoProvider.encryptRsaToHex(data, runtimeConfigProvider.publicKey)
            .ifBlank { throw IOException("Request key encryption returned no ciphertext") }
    }

    private fun encryptRequest(key: String, data: String): String {
        return encryptRequest(key = key, data = data.toByteArray())
    }

    private fun encryptRequest(key: String, data: ByteArray): String {
        return requestCryptoProvider.encryptAesToHex(data, key)
            .ifBlank { throw IOException("Request encryption returned no ciphertext") }
    }

    private fun generateRandomString(length: Int): String {
        if (length <= 0) return ""
        val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        val random = SecureRandom()
        return buildString(length) {
            repeat(length) {
                append(chars[random.nextInt(chars.length)])
            }
        }
    }

    private companion object {
        const val MAX_LOGGABLE_BODY_BYTES = 16 * 1024
    }
}
