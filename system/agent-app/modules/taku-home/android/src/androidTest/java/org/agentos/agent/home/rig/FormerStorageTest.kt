package org.agentos.agent.home.rig

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.agentos.agent.live.auth.SecretStore
import org.agentos.agent.live.data.FormerStorage
import org.agentos.agent.live.data.LiveBackend
import org.agentos.agent.live.data.LiveSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/** An update from a build that stored things under the former names loses neither sign-in, keys nor switches. */
internal class FormerStorageTest {
  private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
  private val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
  private fun former(file: String) = context.getSharedPreferences(file, Context.MODE_PRIVATE)

  @Before fun clean() {
    for (file in listOf(FormerStorage.SETTINGS, FormerStorage.SECRETS, "taku-live.settings", "taku-live.secrets")) context.deleteSharedPreferences(file)
    for (alias in listOf(FormerStorage.SECRETS, "taku-live.secrets")) keystore.deleteEntry(alias)
  }

  /** As the former build wrote it. */
  private fun storeSecret(name: String, value: String) {
    val key = keystore.getKey(FormerStorage.SECRETS, null) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
      init(
        KeyGenParameterSpec.Builder(FormerStorage.SECRETS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
      )
      generateKey()
    }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    val stored = cipher.doFinal(value.toByteArray())
    former(FormerStorage.SECRETS).edit().putString(name, Base64.encodeToString(cipher.iv + stored, Base64.NO_WRAP)).commit()
  }

  @Test fun everythingMovesOnce() {
    former(FormerStorage.SETTINGS).edit().putBoolean("speech", false).putString("backend", "QWEN").putFloat("speech_speed", 1.5f)
      .putInt("daily_limit", 10).putLong("qwen_key_saved_at", 1_700_000_000_000).putBoolean("long_press_consent", true).putBoolean("long_press_start", true).commit()
    storeSecret("qwen_key", "sk-example")
    storeSecret("chatgpt", "{\"a\":\"登录\"}")

    val current = LiveSettings(context).current
    assertFalse(current.speech)
    assertEquals(LiveBackend.QWEN, current.backend)
    assertEquals(1.5f, current.speechSpeed)
    assertEquals(10, current.dailyLimit)
    assertEquals(1_700_000_000_000, current.qwenKeySavedAt)
    assertTrue(current.longPressStart && current.longPressConsent)

    val secrets = SecretStore(context)
    assertEquals("sk-example", secrets.read("qwen_key"))
    assertEquals("{\"a\":\"登录\"}", secrets.read("chatgpt"))
    assertTrue(former(FormerStorage.SETTINGS).all.isEmpty() && former(FormerStorage.SECRETS).all.isEmpty())
    assertFalse(keystore.containsAlias(FormerStorage.SECRETS))

    // Signing out afterwards stays signed out at the next start.
    secrets.clear("chatgpt")
    assertEquals(null, SecretStore(context).read("chatgpt"))
  }

  @Test fun aSecretThatCannotBeReadStaysForTheNextStart() {
    storeSecret("qwen_key", "sk-example")
    former(FormerStorage.SECRETS).edit().putString("fish_audio_key", "not encrypted").commit()
    assertEquals("sk-example", SecretStore(context).read("qwen_key"))
    assertEquals(setOf("fish_audio_key"), former(FormerStorage.SECRETS).all.keys)
    assertTrue(keystore.containsAlias(FormerStorage.SECRETS))
  }

  @Test fun aFreshInstallHasDefaults() {
    assertTrue(LiveSettings(context).current.speech)
    assertFalse(keystore.containsAlias(FormerStorage.SECRETS))
  }
}
