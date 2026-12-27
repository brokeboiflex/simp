package com.anytech.simp.privileged.adb

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

internal interface AdbKeyStore {
    fun put(bytes: ByteArray)
    fun get(): ByteArray?
}

internal class PreferenceAdbKeyStore(
    private val preferences: SharedPreferences,
    private val preferenceKey: String = "simp_adbkey",
) : AdbKeyStore {
    override fun put(bytes: ByteArray) {
        check(
            preferences.edit()
                .putString(preferenceKey, Base64.encodeToString(bytes, Base64.NO_WRAP))
                .commit(),
        ) { "Failed to persist encrypted ADB key" }
    }

    override fun get(): ByteArray? {
        val raw = preferences.getString(preferenceKey, null) ?: return null
        return try {
            Base64.decode(raw, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal class AdbKeyException(cause: Throwable) : Exception("Failed to load or create ADB RSA key", cause)

/**
 * Manages SIMP's RSA-2048 Wireless-ADB identity key (encrypted at rest via `AndroidKeyStore`
 * AES-256-GCM), Android 524-byte `RSAPublicKey` encoding, and zero-BouncyCastle self-signed
 * X.509v3 TLSv1.3 context.
 */
internal class AdbKey private constructor(
    val privateKey: RSAPrivateKey,
    val publicKey: RSAPublicKey,
    val certificate: X509Certificate,
    private val keyName: String,
) {
    /** Pure-JVM constructor usable in desktop JVM unit tests without `AndroidKeyStore`. */
    constructor(privateKey: RSAPrivateKey, name: String) : this(
        privateKey = privateKey,
        publicKey = derivePublicKey(privateKey),
        certificate = X509SelfSignedCert.generate(derivePublicKey(privateKey), privateKey),
        keyName = name,
    )

    /** Production constructor encrypting/decrypting the PKCS#8 RSA-2048 key via `AndroidKeyStore`. */
    constructor(
        adbKeyStore: AdbKeyStore,
        name: String,
        encryptionKeyProvider: () -> Key = ::getOrCreateAndroidKeyStoreAesKey,
    ) : this(loadOrGeneratePrivateKey(adbKeyStore, encryptionKeyProvider), name)

    val adbPublicKey: ByteArray by lazy {
        encodeAdbPublicKeyPayload(publicKey, keyName)
    }

    /** Signs a 20-byte legacy ADB `A_AUTH` SHA-1 token using RFC 8017 PKCS#1 v1.5 DigestInfo padding. */
    fun sign(token20: ByteArray?): ByteArray {
        require(token20 != null && token20.size == 20) { "ADB auth token must be 20 bytes" }
        return java.security.Signature.getInstance("NONEwithRSA").run {
            initSign(privateKey)
            update(SHA1_DIGEST_INFO_PREFIX)
            update(token20)
            sign()
        }
    }

    val sslContext: SSLContext by lazy {
        val ctx = try {
            SSLContext.getInstance("TLSv1.3")
        } catch (_: Exception) {
            SSLContext.getInstance("TLS")
        }
        ctx.init(arrayOf(createKeyManager()), arrayOf(createLoopbackTrustManager()), SecureRandom())
        ctx
    }

    private fun createKeyManager(): X509ExtendedKeyManager = object : X509ExtendedKeyManager() {
        private val alias = "simp_adb_rsa"

        override fun chooseClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = if (keyTypes?.any { it.equals("RSA", ignoreCase = true) } == true) alias else null

        override fun chooseEngineClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = if (keyTypes?.any { it.equals("RSA", ignoreCase = true) } == true) alias else null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = if (keyType.equals("RSA", ignoreCase = true)) alias else null

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = if (keyType.equals("RSA", ignoreCase = true)) alias else null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) arrayOf(certificate) else null

        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == this.alias) privateKey else null

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (keyType.equals("RSA", ignoreCase = true)) arrayOf(alias) else null

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (keyType.equals("RSA", ignoreCase = true)) arrayOf(alias) else null
    }

    private fun createLoopbackTrustManager(): X509ExtendedTrustManager = object : X509ExtendedTrustManager() {
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit

        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit

        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit

        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit

        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ENCRYPTION_KEY_ALIAS = "_simp_adbkey_encryption_key_"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16

        const val ANDROID_PUBKEY_MODULUS_SIZE = 2048 / 8
        const val ANDROID_PUBKEY_MODULUS_SIZE_WORDS = ANDROID_PUBKEY_MODULUS_SIZE / 4
        const val RSA_PUBLIC_KEY_STRUCT_SIZE = 524

        // ASN.1 DER DigestInfo prefix for SHA-1 (OID 1.3.14.3.2.26) preceding a 20-byte digest.
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        fun generateEphemeral(name: String = "simp"): AdbKey {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            val pair = kpg.generateKeyPair()
            return AdbKey(pair.private as RSAPrivateKey, name)
        }

        internal fun encodeAdbPublicKeyStruct(publicKey: RSAPublicKey): ByteArray {
            val r32 = BigInteger.ZERO.setBit(32)
            val n0inv = publicKey.modulus.remainder(r32).modInverse(r32).negate()
            val r = BigInteger.ZERO.setBit(ANDROID_PUBKEY_MODULUS_SIZE * 8)
            val rr = r.modPow(BigInteger.valueOf(2), publicKey.modulus)

            val buffer = ByteBuffer.allocate(RSA_PUBLIC_KEY_STRUCT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(ANDROID_PUBKEY_MODULUS_SIZE_WORDS)
            buffer.putInt(n0inv.toInt())
            toAdbWords(publicKey.modulus).forEach { buffer.putInt(it) }
            toAdbWords(rr).forEach { buffer.putInt(it) }
            buffer.putInt(publicKey.publicExponent.toInt())
            return buffer.array()
        }

        internal fun encodeAdbPublicKeyPayload(publicKey: RSAPublicKey, name: String): ByteArray {
            val structBytes = encodeAdbPublicKeyStruct(publicKey)
            val base64Bytes = Base64.encode(structBytes, Base64.NO_WRAP)
            val suffix = " $name\u0000".toByteArray(StandardCharsets.UTF_8)
            val out = ByteArray(base64Bytes.size + suffix.size)
            base64Bytes.copyInto(out, 0)
            suffix.copyInto(out, base64Bytes.size)
            return out
        }

        private fun toAdbWords(value: BigInteger): IntArray {
            val encoded = IntArray(ANDROID_PUBKEY_MODULUS_SIZE_WORDS)
            val r32 = BigInteger.ZERO.setBit(32)
            var tmp = value
            for (i in 0 until ANDROID_PUBKEY_MODULUS_SIZE_WORDS) {
                val qr = tmp.divideAndRemainder(r32)
                tmp = qr[0]
                encoded[i] = qr[1].toInt()
            }
            return encoded
        }

        private fun derivePublicKey(privateKey: RSAPrivateKey): RSAPublicKey =
            KeyFactory.getInstance("RSA")
                .generatePublic(RSAPublicKeySpec(privateKey.modulus, RSAKeyGenParameterSpec.F4)) as RSAPublicKey

        private fun getOrCreateAndroidKeyStoreAesKey(): Key {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            keyStore.getKey(ENCRYPTION_KEY_ALIAS, null)?.let { return it }

            val spec = KeyGenParameterSpec.Builder(
                ENCRYPTION_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(spec)
            return generator.generateKey()
        }

        private fun loadOrGeneratePrivateKey(
            adbKeyStore: AdbKeyStore,
            encryptionKeyProvider: () -> Key,
        ): RSAPrivateKey {
            val encryptionKey = try {
                encryptionKeyProvider()
            } catch (t: Throwable) {
                throw AdbKeyException(t)
            }
            val aad = ByteArray(16)
            "simp_adbkey".toByteArray(StandardCharsets.UTF_8).copyInto(aad)

            adbKeyStore.get()?.let { stored ->
                try {
                    val decrypted = decryptGcm(encryptionKey, stored, aad)
                    if (decrypted != null) {
                        return KeyFactory.getInstance("RSA")
                            .generatePrivate(PKCS8EncodedKeySpec(decrypted)) as RSAPrivateKey
                    }
                } catch (_: Exception) {
                }
            }

            return try {
                val kpg = KeyPairGenerator.getInstance("RSA")
                kpg.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
                val privateKey = kpg.generateKeyPair().private as RSAPrivateKey
                encryptGcm(encryptionKey, privateKey.encoded, aad)?.let { adbKeyStore.put(it) }
                privateKey
            } catch (t: Throwable) {
                throw AdbKeyException(t)
            }
        }

        private fun encryptGcm(key: Key, plaintext: ByteArray, aad: ByteArray): ByteArray? {
            if (plaintext.size > Int.MAX_VALUE - GCM_IV_BYTES - GCM_TAG_BYTES) return null
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            val encrypted = cipher.doFinal(plaintext)
            val iv = cipher.iv
            if (iv == null || iv.size != GCM_IV_BYTES) return null
            val out = ByteArray(GCM_IV_BYTES + encrypted.size)
            iv.copyInto(out, 0)
            encrypted.copyInto(out, GCM_IV_BYTES)
            return out
        }

        private fun decryptGcm(key: Key, ciphertext: ByteArray, aad: ByteArray): ByteArray? {
            if (ciphertext.size < GCM_IV_BYTES + GCM_TAG_BYTES) return null
            val spec = GCMParameterSpec(8 * GCM_TAG_BYTES, ciphertext, 0, GCM_IV_BYTES)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext, GCM_IV_BYTES, ciphertext.size - GCM_IV_BYTES)
        }
    }
}
