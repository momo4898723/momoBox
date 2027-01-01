package dev.efah.nextbox.ai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class AiProfile(val id: Long, val name: String, val baseUrl: String, val model: String,
                     val encKey: String = "", // Keystore-encrypted, never plaintext
                     val timeoutSec: Int = 120, val routePreference: String = "auto",
                     val configVersion: Long = 1, val lastModifiedBy: String = RepairOwner.USER) {
    fun maskedKey(ctx: Context): String {
        val k = AiStore.decrypt(ctx, encKey)
        return if (encKey.isNotBlank() && k.isBlank()) "已失效，请重新输入" else if (k.length <= 4) "••••" else "••••" + k.takeLast(4)
    }
}

/** BYOK profiles; API keys AES-GCM encrypted with an Android Keystore key,
 * stored only as ciphertext in private SharedPreferences. */
object AiStore {
    private const val PREFS = "ai_profiles"; private const val ALIAS = "momobox_ai_key"
    private val json = Json { ignoreUnknownKeys = true }
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun profiles(ctx: Context): List<AiProfile> =
        prefs(ctx).getString("list", null)?.let { runCatching { json.decodeFromString<List<AiProfile>>(it) }.getOrDefault(emptyList()) } ?: emptyList()
    fun defaultId(ctx: Context): Long = prefs(ctx).getLong("default", 0)
    fun save(ctx: Context, list: List<AiProfile>, default: Long) {
        // commit (not apply): key must survive process kill right after save
        check(prefs(ctx).edit().putString("list", json.encodeToString(list))
            .putLong("default", default).commit()) { "档案落盘失败" }
    }
    fun upsert(ctx: Context, p: AiProfile, plainKey: String?): AiProfile {
        // blank key field = keep existing encrypted key (never overwrite with empty)
        val existing = profiles(ctx).firstOrNull { it.id == p.id }
        val based = if (existing != null && p.configVersion <= existing.configVersion)
            p.copy(configVersion = existing.configVersion + 1, lastModifiedBy = RepairOwner.USER) else p
        val stored = if (plainKey.isNullOrBlank()) based else based.copy(encKey = encrypt(ctx, plainKey.trim()))
        val list = profiles(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == stored.id }
        if (i >= 0) list[i] = stored else list += stored
        save(ctx, list, if (defaultId(ctx) == 0L) stored.id else defaultId(ctx))
        // read-back verification
        check(profiles(ctx).any { it.id == stored.id }) { "档案保存校验失败" }
        return stored
    }
    fun delete(ctx: Context, id: Long) {
        val list = profiles(ctx).filter { it.id != id }
        save(ctx, list, if (defaultId(ctx) == id) (list.firstOrNull()?.id ?: 0) else defaultId(ctx))
    }
    fun setDefault(ctx: Context, id: Long) = save(ctx, profiles(ctx), id)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun encrypt(ctx: Context, plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }
    /** True when a stored key exists but Keystore can no longer decrypt it
     * (e.g. lock-screen reset invalidated the key): prompt to re-enter. */
    fun isKeyInvalid(ctx: Context, enc: String): Boolean =
        enc.isNotBlank() && decrypt(ctx, enc).isBlank()

    fun decrypt(ctx: Context, enc: String): String {
        if (enc.isBlank()) return ""
        return runCatching {
            val (iv, ct) = enc.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrDefault("")
    }
}

/** Preset templates: base URL + example model only, no keys. */
val AiTemplates = listOf(
    Triple("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    Triple("Gemini（兼容模式）", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite"),
    Triple("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    Triple("自定义", "", ""),
)

/** B组事务落真实档案：RepairConfig <-> AiProfile，CAS 原子（synchronized+commit）。 */
class AiProfileRepairStore(private val ctx: Context) : RepairConfigStore {
    override fun load(profileId: Long): RepairConfig? =
        AiStore.profiles(ctx).firstOrNull { it.id == profileId }?.let {
            RepairConfig(it.id, it.model, it.timeoutSec, it.routePreference, it.configVersion, it.lastModifiedBy) }
    @Synchronized override fun cas(expectedVersion: Long, next: RepairConfig): Boolean {
        val list = AiStore.profiles(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == next.profileId }; if (i < 0) return false
        val cur = list[i]
        if (cur.configVersion != expectedVersion || next.configVersion <= expectedVersion) return false
        list[i] = cur.copy(model = next.model, timeoutSec = next.timeoutSec,
            routePreference = next.routePreference, configVersion = next.configVersion,
            lastModifiedBy = next.lastModifiedBy) // encKey/baseUrl/name 原样保留
        AiStore.save(ctx, list, AiStore.defaultId(ctx)); return true
    }
}
