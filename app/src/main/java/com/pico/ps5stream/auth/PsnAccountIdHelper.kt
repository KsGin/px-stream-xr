package com.pico.ps5stream.auth

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.cert.X509Certificate

data class PsnAuthSession(
    val accountIdBase64: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMs: Long
)

object PsnAccountIdHelper {
    private const val TAG = "Ps5StreamAuth"
    private const val CLIENT_ID = "ba495a24-818c-472b-b12d-ff231c1b5745"
    private const val CLIENT_SECRET = "mvaiZkRsAsI1IBkY"
    const val REDIRECT_URI = "https://remoteplay.dl.playstation.net/remoteplay/redirect"
    private const val TOKEN_URL = "https://auth.api.sonyentertainmentnetwork.com/2.0/oauth/token"
    private const val REMOTE_SCOPES =
        "psn:clientapp referenceDataService:countryConfig.read pushNotification:webSocket.desktop.connect sessionManager:remotePlaySession.system.update"

    init {
        // Prefer IPv4 for PSN OAuth / Remote Play APIs so broken corporate/router IPv6 routes
        // never stall dual-stack DNS/connect before falling back.
        try {
            System.setProperty("java.net.preferIPv4Stack", "true")
        } catch (_: Throwable) {
        }
    }

    val loginUrl: String
        get() = buildLoginUrl(null)

    fun buildLoginUrl(clientDuid: String?): String {
        val encodedScopes = URLEncoder.encode(REMOTE_SCOPES, "UTF-8").replace("+", "%20")
        val base = "https://auth.api.sonyentertainmentnetwork.com/2.0/oauth/authorize" +
            "?service_entity=urn:service-entity:psn" +
            "&response_type=code" +
            "&client_id=$CLIENT_ID" +
            "&redirect_uri=$REDIRECT_URI" +
            "&scope=$encodedScopes" +
            "&request_locale=zh_CN" +
            "&ui=pr&service_logo=ps&layout_type=popup&smcid=remoteplay&prompt=always&PlatformPrivacyWs1=minimal&"
        return if (!clientDuid.isNullOrBlank()) {
            base + "duid=${URLEncoder.encode(clientDuid, "UTF-8")}&"
        } else {
            base
        }
    }

    /**
     * Export Android's trusted system root certificates into a single PEM bundle file so native
     * libcurl (holepunch HTTPS/WSS + OpenSSL AIA chain repair) verifies Sony PSN servers reliably
     * on Android 14/15/16.
     */
    @Synchronized
    fun ensureAndroidCaBundleFile(context: Context): String? {
        return try {
            val outFile = File(context.cacheDir, "android_ca_bundle.pem")
            if (outFile.exists() && outFile.length() > 16_384L) {
                return outFile.absolutePath
            }
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val sb = StringBuilder(256 * 1024)
            val aliases = ks.aliases()
            var count = 0
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                val der = cert.encoded ?: continue
                val b64 = Base64.encodeToString(der, Base64.DEFAULT).trim()
                sb.append("-----BEGIN CERTIFICATE-----\n")
                sb.append(b64).append('\n')
                sb.append("-----END CERTIFICATE-----\n")
                count++
            }
            if (count == 0) return null
            val tmpFile = File(context.cacheDir, "android_ca_bundle.pem.tmp")
            tmpFile.writeText(sb.toString(), Charsets.US_ASCII)
            if (!tmpFile.renameTo(outFile)) {
                outFile.writeText(sb.toString(), Charsets.US_ASCII)
                tmpFile.delete()
            }
            Log.i(TAG, "Exported $count Android root CAs to ${outFile.absolutePath}")
            outFile.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "Failed to export Android CA bundle", e)
            null
        }
    }

    fun extractCodeFromRedirect(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (!url.startsWith(REDIRECT_URI)) return null
        return try {
            val query = URI(url).rawQuery ?: return null
            query.split("&")
                .mapNotNull { pair ->
                    val idx = pair.indexOf('=')
                    if (idx <= 0) null
                    else pair.substring(0, idx) to URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }
                .firstOrNull { it.first == "code" }
                ?.second
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun exchangeCodeForAccountIdBase64(code: String): Result<String> {
        return exchangeCodeForSession(code).map { it.accountIdBase64 }
    }

    suspend fun exchangeCodeForSession(code: String): Result<PsnAuthSession> = withContext(Dispatchers.IO) {
        try {
            val basicAuth = buildBasicAuth()
            val encodedScopes = URLEncoder.encode(REMOTE_SCOPES, "UTF-8").replace("+", "%20")
            val body = "grant_type=authorization_code" +
                "&code=${URLEncoder.encode(code, "UTF-8")}" +
                "&scope=$encodedScopes" +
                "&redirect_uri=$REDIRECT_URI&"
            val tokenJson = postTokenRequest(basicAuth, body)
                .getOrElse { return@withContext Result.failure(it) }

            val accessToken = tokenJson.optString("access_token")
            val refreshToken = tokenJson.optString("refresh_token")
            val expiresInSec = tokenJson.optLong("expires_in", 3599L).coerceAtLeast(60L)
            if (accessToken.isBlank()) {
                return@withContext Result.failure(IllegalStateException("未返回 access_token"))
            }

            val accountIdBase64 = fetchAccountIdBase64(basicAuth, accessToken)
                .getOrElse { return@withContext Result.failure(it) }

            Result.success(
                PsnAuthSession(
                    accountIdBase64 = accountIdBase64,
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    expiresAtMs = System.currentTimeMillis() + (expiresInSec - 60L) * 1000L
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshAccessToken(refreshToken: String): Result<PsnAuthSession> = withContext(Dispatchers.IO) {
        if (refreshToken.isBlank()) {
            return@withContext Result.failure(IllegalStateException("缺少 PSN 刷新凭据，请重新登录 PSN"))
        }
        try {
            val basicAuth = buildBasicAuth()
            val encodedScopes = URLEncoder.encode(REMOTE_SCOPES, "UTF-8").replace("+", "%20")
            val body = "grant_type=refresh_token" +
                "&refresh_token=${URLEncoder.encode(refreshToken, "UTF-8")}" +
                "&scope=$encodedScopes" +
                "&redirect_uri=$REDIRECT_URI&"
            val tokenJson = postTokenRequest(basicAuth, body)
                .getOrElse { return@withContext Result.failure(it) }

            val accessToken = tokenJson.optString("access_token")
            val newRefresh = tokenJson.optString("refresh_token").ifBlank { refreshToken }
            val expiresInSec = tokenJson.optLong("expires_in", 3599L).coerceAtLeast(60L)
            if (accessToken.isBlank()) {
                return@withContext Result.failure(IllegalStateException("刷新 PSN Token 失败：未返回 access_token"))
            }

            Result.success(
                PsnAuthSession(
                    accountIdBase64 = "",
                    accessToken = accessToken,
                    refreshToken = newRefresh,
                    expiresAtMs = System.currentTimeMillis() + (expiresInSec - 60L) * 1000L
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun buildBasicAuth(): String =
        "Basic " + Base64.encodeToString(
            "$CLIENT_ID:$CLIENT_SECRET".toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )

    private fun postTokenRequest(basicAuth: String, body: String): Result<JSONObject> {
        var lastError: Exception? = null
        for (attempt in 1..2) {
            val conn = (URL(TOKEN_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Authorization", basicAuth)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                return if (code !in 200..299) {
                    Result.failure(IllegalStateException("PSN Token 请求失败 ($code)"))
                } else {
                    Result.success(JSONObject(text))
                }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "PSN token request attempt $attempt failed: ${e.javaClass.simpleName}")
                if (attempt == 2) break
            } finally {
                conn.disconnect()
            }
        }
        return Result.failure(lastError ?: IllegalStateException("PSN Token 请求超时"))
    }

    private fun fetchAccountIdBase64(basicAuth: String, accessToken: String): Result<String> {
        val infoUrl = "$TOKEN_URL/${URLEncoder.encode(accessToken, "UTF-8")}"
        var lastError: Exception? = null
        for (attempt in 1..2) {
            val conn = (URL(infoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Authorization", basicAuth)
            }
            try {
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    return Result.failure(IllegalStateException("PSN Account 信息请求失败 ($code)"))
                }
                val userIdStr = JSONObject(text).optString("user_id")
                val userId = userIdStr.toLongOrNull()
                    ?: return Result.failure(IllegalStateException("无效的 user_id: $userIdStr"))
                val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(userId).array()
                return Result.success(Base64.encodeToString(bytes, Base64.NO_WRAP))
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "PSN account info attempt $attempt failed: ${e.javaClass.simpleName}")
                if (attempt == 2) break
            } finally {
                conn.disconnect()
            }
        }
        return Result.failure(lastError ?: IllegalStateException("PSN Account 信息请求超时"))
    }

    fun decodeAccountIdBase64(base64: String): ByteArray? {
        val trimmed = base64.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val bytes = Base64.decode(trimmed, Base64.DEFAULT)
            if (bytes.size == 8) bytes else null
        } catch (_: Exception) {
            null
        }
    }
}
