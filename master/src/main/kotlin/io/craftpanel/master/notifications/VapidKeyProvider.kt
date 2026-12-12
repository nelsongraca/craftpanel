package io.craftpanel.master.notifications

import io.craftpanel.master.config.PushConfig
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.service.EncryptedSettingValue
import io.craftpanel.master.service.repo.PushSubscriptionRepository
import io.craftpanel.master.service.repo.VapidKeyRepository
import org.slf4j.LoggerFactory

/**
 * Owns the VAPID keypair. Explicit `PUSH_VAPID_*` config wins; otherwise the pair is generated on
 * first boot and persisted (`webpush_vapid_private` encrypted at rest). A stored pair that no longer
 * derives its public key — or a config change — clears every subscription, because subscriptions
 * are bound to the `applicationServerKey` they were created with.
 */
class VapidKeyProvider(private val config: PushConfig, private val repository: VapidKeyRepository, private val cipher: SecretCipher, private val subscriptionRepository: PushSubscriptionRepository) {

    data class VapidKeys(val publicKey: String, val privateKey: String, val subject: String)

    private val log = LoggerFactory.getLogger(VapidKeyProvider::class.java)

    @Volatile
    private var cached: VapidKeys? = null

    fun keys(): VapidKeys = cached ?: synchronized(this) { cached ?: load().also { cached = it } }

    private fun load(): VapidKeys {
        configKeys()?.let { configured ->
            val storedPublic = repository.get(PUBLIC_KEY_KEY)
            if (storedPublic != null && storedPublic != configured.publicKey) {
                log.warn("VAPID keys changed — clearing existing push subscriptions")
                subscriptionRepository.deleteAll()
            }
            repository.put(PUBLIC_KEY_KEY, configured.publicKey)
            repository.put(PRIVATE_KEY_KEY, EncryptedSettingValue.encrypt(cipher, configured.privateKey))
            return VapidKeys(configured.publicKey, configured.privateKey, config.subject)
        }

        val storedPublic = repository.get(PUBLIC_KEY_KEY)
        val storedPrivateEncrypted = repository.get(PRIVATE_KEY_KEY)
        if (storedPublic != null && storedPrivateEncrypted != null) {
            val storedPrivate = runCatching { EncryptedSettingValue.decrypt(cipher, storedPrivateEncrypted) }.getOrNull()
            if (storedPrivate != null && WebPushCrypto.verifyPair(storedPublic, storedPrivate)) {
                return VapidKeys(storedPublic, storedPrivate, config.subject)
            }
            log.warn("Stored VAPID keypair is invalid or undecryptable — generating a new pair and clearing subscriptions")
        }

        val generated = WebPushCrypto.generate()
        repository.put(PUBLIC_KEY_KEY, generated.publicKey)
        repository.put(PRIVATE_KEY_KEY, EncryptedSettingValue.encrypt(cipher, generated.privateKey))
        subscriptionRepository.deleteAll()
        log.info("Generated a new VAPID keypair for Web Push")
        return VapidKeys(generated.publicKey, generated.privateKey, config.subject)
    }

    private fun configKeys(): VapidKeys? {
        if (config.vapidPublicKey.isBlank() || config.vapidPrivateKey.isBlank()) return null
        if (!WebPushCrypto.verifyPair(config.vapidPublicKey, config.vapidPrivateKey)) {
            log.error("PUSH_VAPID_PUBLIC_KEY / PUSH_VAPID_PRIVATE_KEY are not a valid P-256 pair — falling back to stored/generated keys")
            return null
        }
        return VapidKeys(config.vapidPublicKey, config.vapidPrivateKey, config.subject)
    }

    companion object {

        const val PUBLIC_KEY_KEY = "webpush_vapid_public"
        const val PRIVATE_KEY_KEY = "webpush_vapid_private"
    }
}
