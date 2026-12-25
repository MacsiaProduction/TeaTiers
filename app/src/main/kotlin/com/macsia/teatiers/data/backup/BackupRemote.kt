package com.macsia.teatiers.data.backup

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.macsia.teatiers.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject

internal class AccessDenied : IOException()
internal class MissingBackup : IOException()

/** Bind encrypted credentials to this build's configured endpoint. */
class DeviceCredential @Inject constructor() {
    private val alias = "teatiers-backup-v1"
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    fun seal(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(BuildConfig.BACKUP_BASE_URL.toByteArray())
        check(cipher.iv.size == 12)
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()))
    }

    fun open(value: String): String {
        val data = Base64.getDecoder().decode(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(BuildConfig.BACKUP_BASE_URL.toByteArray())
        return cipher.doFinal(data, 12, data.size - 12).decodeToString()
    }
}

class BackupRemote internal constructor(client: OkHttpClient, private val baseUrl: String) {
    @Inject constructor(client: OkHttpClient) : this(client, BuildConfig.BACKUP_BASE_URL)
    private val http = client.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(2, TimeUnit.MINUTES).writeTimeout(2, TimeUnit.MINUTES)
        .callTimeout(5, TimeUnit.MINUTES).build()

    private fun request(path: String, credential: String): Request.Builder {
        val endpoint = baseUrl.toHttpUrl()
        check(endpoint.isHttps)
        return Request.Builder().url(endpoint.newBuilder().addPathSegment(path).build())
            .header("Authorization", "Bearer $credential").header("Cache-Control", "no-store")
    }

    private fun <T> call(request: Request, block: (Response) -> T): T =
        http.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) throw AccessDenied()
            if (response.code == 404 && request.method == "GET") throw MissingBackup()
            if (!response.isSuccessful) throw IOException("Backup HTTP ${response.code}")
            block(response)
        }

    fun activate(input: String): String {
        val code = input.trim().replace("-", "").uppercase()
        require(code.matches(Regex("[A-Z2-7]{32}")))
        return call(request("activate", code).post(ByteArray(0).toRequestBody()).build()) {
            check(it.body.contentLength() == 43L)
            it.body.string().also { key -> check(key.matches(Regex("[a-zA-Z0-9_-]{43}"))) }
        }
    }

    fun upload(token: String, file: File, digest: String) {
        val req = request("latest", token).header("X-Backup-SHA256", digest)
            .put(file.asRequestBody("application/zip".toMediaType())).build()
        call(req) { check(it.header("X-Backup-SHA256") == digest) }
    }

    fun download(token: String, file: File) {
        call(request("latest", token).header("Accept-Encoding", "identity").build()) { response ->
            val length = response.body.contentLength()
            check(length in 1..MAX_ARCHIVE_BYTES)
            file.outputStream().use { out -> response.body.byteStream().copyTo(out) }
            check(file.length() == length)
            check(file.inputStream().use { it.sha256() } == response.header("X-Backup-SHA256"))
        }
    }

    fun revoke(token: String) {
        try {
            call(request("device", token).delete().build()) { }
        } catch (_: AccessDenied) {
            // Already revoked by the owner.
        }
    }
}

internal fun InputStream.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
