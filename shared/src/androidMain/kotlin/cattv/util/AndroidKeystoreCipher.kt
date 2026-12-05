package cattv.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Lightweight zero-dependency AES-256-GCM cipher backed by AndroidKeyStore.
 * Falls back gracefully to plaintext on broken/headless TV ROMs whose Keystore HAL fails,
 * and transparently reads legacy plaintext values on upgrade.
 */
internal object AndroidKeystoreCipher {
  private const val TAG = "CatTV-Crypto"
  private const val ANDROID_KEYSTORE = "AndroidKeyStore"
  private const val KEY_ALIAS = "cattv_cookie_aes_v1"
  private const val TRANSFORMATION = "AES/GCM/NoPadding"
  const val PREFIX = "enc:v1:"
  private const val GCM_IV_BYTES = 12
  private const val GCM_TAG_BITS = 128
  private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8

  sealed interface DecryptResult {
    data class Success(val plaintext: String) : DecryptResult
    data object CorruptedOrKeyMissing : DecryptResult
    data object TransientError : DecryptResult
  }

  private val keystoreBroken = AtomicBoolean(false)
  private val lock = Any()

  fun isEncryptedPayload(stored: String): Boolean = stored.startsWith(PREFIX)

  fun encrypt(plaintext: String): String {
    if (plaintext.isEmpty() || keystoreBroken.get()) return plaintext
    return encryptWithKeystoreOrNull(plaintext) ?: plaintext
  }

  /**
   * Encrypts [plaintext] and immediately verifies round-trip decryption succeeds before returning
   * the ciphertext. Returns `null` if keystore encryption is unavailable or round-trip verification
   * fails, so legacy plaintext migrations never overwrite valid cookies on broken Keymaster HALs.
   */
  fun encryptVerified(plaintext: String): String? {
    if (plaintext.isEmpty() || keystoreBroken.get()) return null
    val encrypted = encryptWithKeystoreOrNull(plaintext) ?: return null
    if (!encrypted.startsWith(PREFIX)) return null
    return if (decrypt(encrypted) == DecryptResult.Success(plaintext)) {
      encrypted
    } else {
      if (keystoreBroken.compareAndSet(false, true)) {
        AppLog.w(TAG, "AndroidKeyStore round-trip verification failed; disabling keystore encryption")
      }
      null
    }
  }

  /**
   * Decrypts a [PREFIX]-encoded payload, distinguishing permanent corruption / missing key from
   * transient AndroidKeyStore/Keymaster HAL errors so callers never wipe valid user cookies on
   * transient failures. Never blocked by `encrypt()`'s [keystoreBroken] flag.
   */
  fun decrypt(payload: String): DecryptResult {
    if (!payload.startsWith(PREFIX)) return DecryptResult.CorruptedOrKeyMissing
    val combined = try {
      Base64.decode(payload.removePrefix(PREFIX), Base64.NO_WRAP)
    } catch (_: IllegalArgumentException) {
      return DecryptResult.CorruptedOrKeyMissing
    }
    if (combined.size < GCM_IV_BYTES + GCM_TAG_BYTES) {
      return DecryptResult.CorruptedOrKeyMissing
    }

    return try {
      val key = getExistingKey() ?: return DecryptResult.CorruptedOrKeyMissing
      val cipher = Cipher.getInstance(TRANSFORMATION)
      val spec = GCMParameterSpec(GCM_TAG_BITS, combined, 0, GCM_IV_BYTES)
      cipher.init(Cipher.DECRYPT_MODE, key, spec)
      val plain = cipher.doFinal(combined, GCM_IV_BYTES, combined.size - GCM_IV_BYTES)
      DecryptResult.Success(String(plain, Charsets.UTF_8))
    } catch (err: KeyPermanentlyInvalidatedException) {
      AppLog.w(TAG, "AndroidKeyStore key permanently invalidated; removing alias", err)
      deleteKeyAlias()
      DecryptResult.CorruptedOrKeyMissing
    } catch (err: UnrecoverableKeyException) {
      AppLog.w(TAG, "AndroidKeyStore key unrecoverable; removing alias", err)
      deleteKeyAlias()
      DecryptResult.CorruptedOrKeyMissing
    } catch (err: AEADBadTagException) {
      AppLog.w(TAG, "AndroidKeyStore GCM tag mismatch; payload corrupted or key rotated", err)
      DecryptResult.CorruptedOrKeyMissing
    } catch (err: BadPaddingException) {
      AppLog.w(TAG, "AndroidKeyStore bad padding; payload corrupted", err)
      DecryptResult.CorruptedOrKeyMissing
    } catch (err: IllegalBlockSizeException) {
      AppLog.w(TAG, "AndroidKeyStore illegal block size; payload corrupted", err)
      DecryptResult.CorruptedOrKeyMissing
    } catch (err: KeyStoreException) {
      AppLog.w(TAG, "AndroidKeyStore transient KeyStore error during decrypt", err)
      DecryptResult.TransientError
    } catch (err: ProviderException) {
      AppLog.w(TAG, "AndroidKeyStore transient provider error during decrypt", err)
      DecryptResult.TransientError
    } catch (err: GeneralSecurityException) {
      AppLog.w(TAG, "AndroidKeyStore transient security error during decrypt", err)
      DecryptResult.TransientError
    } catch (err: IOException) {
      AppLog.w(TAG, "AndroidKeyStore transient IO error during decrypt", err)
      DecryptResult.TransientError
    } catch (err: RuntimeException) {
      AppLog.w(TAG, "AndroidKeyStore unexpected runtime error during decrypt", err)
      DecryptResult.TransientError
    }
  }

  /**
   * Decrypts a stored value. Legacy plaintext strings (without `enc:v1:` prefix) are returned as-is.
   * Returns `null` if an encrypted payload cannot be decrypted.
   */
  fun decryptOrNull(stored: String): String? {
    if (stored.isEmpty()) return ""
    if (!stored.startsWith(PREFIX)) return stored
    return (decrypt(stored) as? DecryptResult.Success)?.plaintext
  }

  private fun encryptWithKeystoreOrNull(plaintext: String): String? {
    if (plaintext.isEmpty() || keystoreBroken.get()) return null
    try {
      return encryptOnce(plaintext, forceRegenerate = false)
    } catch (err: Throwable) {
      val invalidated = err is KeyPermanentlyInvalidatedException ||
        err is UnrecoverableKeyException ||
        err is InvalidKeyException
      if (invalidated) {
        AppLog.w(TAG, "AndroidKeyStore key invalid during encrypt; deleting alias and retrying once", err)
        deleteKeyAlias()
        try {
          return encryptOnce(plaintext, forceRegenerate = true)
        } catch (retryErr: Throwable) {
          markKeystoreBroken(retryErr)
          return null
        }
      }
      markKeystoreBroken(err)
      return null
    }
  }

  private fun encryptOnce(plaintext: String, forceRegenerate: Boolean): String? {
    val key = getOrCreateKey(forceRegenerate = forceRegenerate) ?: return null
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key)
    val iv = cipher.iv
    if (iv == null || iv.size != GCM_IV_BYTES) return null
    val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
    val combined = ByteArray(iv.size + ciphertext.size)
    iv.copyInto(combined, destinationOffset = 0)
    ciphertext.copyInto(combined, destinationOffset = iv.size)
    return PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
  }

  private fun markKeystoreBroken(err: Throwable) {
    if (keystoreBroken.compareAndSet(false, true)) {
      AppLog.w(TAG, "AndroidKeyStore encryption unavailable; falling back to private storage", err)
    }
  }

  private fun deleteKeyAlias() {
    synchronized(lock) {
      runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.deleteEntry(KEY_ALIAS)
      }
    }
  }

  private fun getExistingKey(): SecretKey? = synchronized(lock) {
    val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    if (!ks.containsAlias(KEY_ALIAS)) return null
    ks.getKey(KEY_ALIAS, null) as? SecretKey
  }

  private fun getOrCreateKey(forceRegenerate: Boolean = false): SecretKey? = synchronized(lock) {
    if (keystoreBroken.get()) return null
    val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    if (forceRegenerate) {
      runCatching { ks.deleteEntry(KEY_ALIAS) }
    } else if (ks.containsAlias(KEY_ALIAS)) {
      val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
      if (existing != null) return existing
      runCatching { ks.deleteEntry(KEY_ALIAS) }
    }

    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec = KeyGenParameterSpec.Builder(
      KEY_ALIAS,
      KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    gen.init(spec)
    gen.generateKey()
  }
}
