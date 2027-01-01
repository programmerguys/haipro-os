// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.Executors

class AudioHomeActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private var snapshot: AudioSettingsSnapshot? = null
    private var busy = false
    private var rendering = false
    private var failure: AudioSettingsFailure? = null
    private var notice = ""
    private var keyDialog: AlertDialog? = null
    private lateinit var state: TextView
    private lateinit var globalState: TextView
    private lateinit var audioEnabled: Switch
    private lateinit var microphone: TextView
    private lateinit var falState: TextView
    private lateinit var saveKey: TextView
    private lateinit var removeKey: TextView
    private lateinit var model: TextView
    private lateinit var liveProvider: TextView
    private lateinit var liveService: TextView
    private lateinit var geminiState: TextView
    private lateinit var saveGeminiKey: TextView
    private lateinit var removeGeminiKey: TextView
    private lateinit var liveModel: TextView
    private lateinit var liveVoice: TextView
    private lateinit var liveProactive: Switch
    private lateinit var liveClearSpeech: Switch
    private lateinit var fishState: TextView
    private lateinit var saveFishKey: TextView
    private lateinit var removeFishKey: TextView
    private lateinit var fishVoice: TextView
    private lateinit var fishModel: TextView
    private lateinit var refresh: TextView
    private lateinit var ui: AudioUi

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = AudioUi(this)
        val root = ui.page(ui.s("audio_home_title"), ui.s("audio_home_subtitle"), "audio_home_page")

        ui.section(root, ui.s("audio_home_settings_section"))
        val settings = ui.card(root)
        state = ui.text("", 13).apply {
            id = ui.id("audio_settings_state")
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        ui.add(settings, state, bottom = 12)
        refresh = ui.action(settings, ui.s("audio_home_refresh"), "audio_refresh") { request(AudioSettingsCommand.Read) }

        ui.section(root, ui.s("audio_home_voice_section"))
        val voice = ui.card(root)
        audioEnabled = ui.toggle(voice, ui.s("audio_home_enable_voice"), ui.s("audio_home_enable_summary"), "audio_enabled") { enabled ->
            if (!rendering) request(AudioSettingsCommand.SetAudioEnabled(enabled))
        }
        ui.rule(voice)
        globalState = ui.text("", 12)
        ui.add(voice, globalState, 14)
        microphone = ui.action(voice, "", "audio_microphone_permission") {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ||
                (getPreferences(MODE_PRIVATE).getBoolean("microphoneAsked", false) &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 10)
            }
        }

        ui.section(root, ui.s("audio_home_fal_section"))
        val fal = ui.card(root)
        falState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_fal_state") }
        ui.add(fal, falState, bottom = 16)
        saveKey = ui.action(fal, ui.s("audio_home_add_key"), "audio_save_fal_key", primary = true) { editKey(AudioLiveProvider.GROK) }
        removeKey = ui.action(fal, ui.s("audio_home_remove_key"), "audio_remove_fal_key") { confirmRemoveKey(AudioLiveProvider.GROK) }
        model = ui.action(fal, ui.s("audio_home_default_model"), "audio_model") { selectModel() }
        ui.add(fal, ui.text(ui.s("audio_home_fal_summary"), 12), 4)

        ui.section(root, ui.s("audio_home_live_section"))
        val live = ui.card(root)
        liveProvider = ui.action(live, ui.s("audio_home_live_provider"), "audio_live_provider") { selectLiveProvider() }
        liveService = ui.text("", 12)
        ui.add(live, liveService, bottom = 4)
        ui.add(live, ui.text(ui.s("audio_home_live_next"), 12), bottom = 14)
        ui.rule(live)
        geminiState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_gemini_state") }
        ui.add(live, geminiState, 14)
        saveGeminiKey = ui.action(live, ui.s("audio_home_add_gemini_key"), "audio_save_gemini_key", primary = true) { editKey(AudioLiveProvider.GEMINI) }
        removeGeminiKey = ui.action(live, ui.s("audio_home_remove_gemini_key"), "audio_remove_gemini_key") { confirmRemoveKey(AudioLiveProvider.GEMINI) }
        ui.rule(live)
        liveModel = ui.action(live, ui.s("audio_home_live_model"), "audio_live_model") { selectLiveModel() }
        liveVoice = ui.action(live, ui.s("audio_home_live_voice"), "audio_live_voice") { selectLiveVoice() }
        liveProactive = ui.toggle(live, ui.s("audio_home_live_proactive"), ui.s("audio_home_live_proactive_summary"), "audio_live_proactive") { enabled ->
            if (!rendering) request(AudioSettingsCommand.ConfigureLive(proactive = enabled))
        }
        ui.rule(live)
        liveClearSpeech = ui.toggle(live, ui.s("audio_home_live_clear_speech"), ui.s("audio_home_live_clear_speech_summary"), "audio_live_clear_speech") { enabled ->
            if (!rendering) request(AudioSettingsCommand.ConfigureLive(clearSpeech = enabled))
        }

        ui.section(root, ui.s("audio_home_fish_section"))
        val fish = ui.card(root)
        fishState = ui.text("", 13, AudioUi.INK).apply { id = ui.id("audio_fish_state") }
        ui.add(fish, fishState, bottom = 14)
        saveFishKey = ui.action(fish, ui.s("audio_home_add_fish_key"), "audio_save_fish_key", primary = true) { editFishKey() }
        removeFishKey = ui.action(fish, ui.s("audio_home_remove_fish_key"), "audio_remove_fish_key") { confirmRemoveFishKey() }
        ui.rule(fish)
        fishVoice = ui.action(fish, ui.s("audio_home_fish_voice"), "audio_fish_voice") { selectFishVoice() }
        fishModel = ui.text("", 12).apply { id = ui.id("audio_fish_model") }
        ui.add(fish, fishModel, 4)

        ui.section(root, ui.s("audio_home_features_section"))
        val features = ui.card(root)
        ui.navigation(features, ui.s("audio_home_dictation"), ui.s("audio_home_dictation_summary"), "audio_dictation") { openPage("dictation") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_media"), ui.s("audio_home_media_summary"), "audio_media") { openPage("media") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_call"), ui.s("audio_home_call_summary"), "audio_call") { openPage("call") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_reading"), ui.s("audio_home_reading_summary"), "audio_reading") { openPage("reading") }
        ui.rule(features)
        ui.navigation(features, ui.s("audio_home_status"), ui.s("audio_home_status_summary"), "audio_status") { openPage("status") }
        render()
        if (savedInstanceState == null) intent.getStringExtra("page")?.let { openPage(it) }
    }

    override fun onResume() {
        super.onResume()
        render()
        if (!busy && failure == null) request(AudioSettingsCommand.Read)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10) {
            if (grantResults.isNotEmpty()) getPreferences(MODE_PRIVATE).edit().putBoolean("microphoneAsked", true).apply()
            render()
        }
    }

    override fun onNewIntent(next: Intent) {
        super.onNewIntent(next)
        setIntent(next)
        next.getStringExtra("page")?.let { openPage(it) }
    }

    private fun openPage(page: String) {
        val destination = when (page) {
            "dictation" -> Intent(this, DictationSettingsActivity::class.java)
            "media", "call" -> Intent(this, MediaTranslationActivity::class.java).putExtra("page", page)
            "reading" -> Intent(this, AudioSettingsActivity::class.java)
            "status" -> Intent(this, AudioStatusActivity::class.java)
            else -> return
        }
        startActivity(destination)
    }

    private fun request(command: AudioSettingsCommand) {
        if (busy || isFinishing || isDestroyed) return
        busy = true
        failure = null
        notice = ui.s(if (command === AudioSettingsCommand.Read) "audio_home_loading" else "audio_home_saving")
        render()
        io.execute {
            try {
                val next = AudioSettings.execute(applicationContext, command)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    busy = false
                    snapshot = next
                    notice = ui.s(if (command === AudioSettingsCommand.Read) "audio_home_refreshed" else "audio_home_saved")
                    render()
                }
            } catch (error: AudioSettingsFailure) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    busy = false
                    snapshot = null
                    failure = error
                    notice = ui.s("audio_home_retry_notice")
                    render()
                }
            }
        }
    }

    private fun render() {
        val current = snapshot
        val editable = current != null && !busy && failure == null
        rendering = true
        state.text = failure?.let { "${it.message}\n$notice" } ?: notice
        state.setTextColor(if (failure != null) AudioUi.ORANGE else AudioUi.MUTED)
        refresh.isEnabled = !busy
        audioEnabled.isChecked = current?.audioEnabled == true
        audioEnabled.isEnabled = editable
        val microphoneGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        microphone.text = ui.s(if (microphoneGranted) "audio_home_microphone_granted" else "audio_home_microphone_allow")
        globalState.text = when {
            current == null -> ui.s("audio_home_global_pending")
            !current.enabled -> ui.s("audio_home_system_paused")
            current.audioEnabled && !microphoneGranted -> ui.s("audio_home_microphone_required")
            current.audioEnabled -> ui.s("audio_home_voice_enabled")
            else -> ui.s("audio_home_voice_paused")
        }
        falState.text = current?.fal?.let { fal ->
            val status = if (fal.configured) ui.s("audio_home_key_saved", fal.masked ?: ui.s("audio_home_key_hidden")) else ui.s("audio_home_key_missing")
            val problem = when (fal.error) {
                AudioFalError.KEY_UNREADABLE -> "\n" + ui.s("audio_home_key_unreadable")
                AudioFalError.MODEL_UNREADABLE -> "\n" + ui.s("audio_home_model_unreadable")
                null -> ""
            }
            status + problem
        } ?: ui.s("audio_home_key_pending")
        saveKey.text = ui.s(if (current?.fal?.configured == true || current?.fal?.error == AudioFalError.KEY_UNREADABLE) "audio_home_replace_key" else "audio_home_add_key")
        saveKey.isEnabled = editable
        removeKey.isEnabled = editable && (current?.fal?.configured == true || current?.fal?.error == AudioFalError.KEY_UNREADABLE)
        model.text = current?.fal?.let { fal -> ui.s("audio_home_default_model_value", fal.models.firstOrNull { it.id == fal.model }?.name ?: fal.model) } ?: ui.s("audio_home_default_model")
        model.isEnabled = editable && current?.fal?.let { it.configured && it.models.isNotEmpty() } == true
        val live = current?.live
        liveProvider.text = live?.let { ui.s("audio_home_live_provider_value", providerName(it.provider)) } ?: ui.s("audio_home_live_provider")
        liveProvider.isEnabled = editable
        liveService.text = when (live?.provider) {
            AudioLiveProvider.GROK -> ui.s(if (live.configured) "audio_home_live_grok_summary" else "audio_home_live_grok_missing")
            AudioLiveProvider.GEMINI -> ui.s(if (live.configured) "audio_home_live_gemini_summary" else "audio_home_live_gemini_missing")
            null -> ui.s("audio_home_live_pending")
        }
        val gemini = live?.gemini
        val geminiHasKey = gemini?.configured == true || gemini?.error == AudioGeminiError.KEY_UNREADABLE
        geminiState.text = when {
            gemini == null -> ui.s("audio_home_gemini_key_pending")
            gemini.configured -> ui.s("audio_home_gemini_key_saved", gemini.masked ?: ui.s("audio_home_key_hidden"))
            gemini.error == AudioGeminiError.KEY_UNREADABLE -> ui.s("audio_home_key_unreadable")
            else -> ui.s("audio_home_gemini_key_missing")
        }
        saveGeminiKey.text = ui.s(if (geminiHasKey) "audio_home_replace_gemini_key" else "audio_home_add_gemini_key")
        saveGeminiKey.isEnabled = editable
        removeGeminiKey.isEnabled = editable && geminiHasKey
        liveModel.text = gemini?.let { ui.s("audio_home_live_model_value", it.model) } ?: ui.s("audio_home_live_model")
        liveModel.isEnabled = editable
        liveVoice.text = gemini?.let { ui.s("audio_home_live_voice_value", it.voice.ifEmpty { ui.s("audio_home_live_voice_default") }) } ?: ui.s("audio_home_live_voice")
        liveVoice.isEnabled = editable
        liveProactive.isChecked = gemini?.proactive ?: true
        liveProactive.isEnabled = editable
        liveClearSpeech.isChecked = gemini?.clearSpeech ?: true
        liveClearSpeech.isEnabled = editable
        val fish = current?.fish
        val fishHasKey = fish?.configured == true || fish?.error == AudioFishError.KEY_UNREADABLE
        fishState.text = when {
            fish == null -> ui.s("audio_home_fish_key_pending")
            fish.configured -> ui.s("audio_home_fish_key_saved", fish.masked ?: ui.s("audio_home_key_hidden"))
            fish.error == AudioFishError.KEY_UNREADABLE -> ui.s("audio_home_key_unreadable")
            else -> ui.s("audio_home_fish_key_missing")
        }
        saveFishKey.text = ui.s(if (fishHasKey) "audio_home_replace_fish_key" else "audio_home_add_fish_key")
        saveFishKey.isEnabled = editable
        removeFishKey.isEnabled = editable && fishHasKey
        fishVoice.text = fish?.let { ui.s("audio_home_fish_voice_value", it.voiceLabel) } ?: ui.s("audio_home_fish_voice")
        fishVoice.isEnabled = editable
        fishModel.text = ui.s("audio_home_fish_model_value", fish?.model ?: FishTtsProtocol.MODEL_DEFAULT)
        rendering = false
    }

    private fun editKey(provider: AudioLiveProvider) {
        if (busy || snapshot == null || keyDialog != null) return
        val gemini = provider == AudioLiveProvider.GEMINI
        val hint = ui.s(if (gemini) "audio_home_gemini_key_hint" else "audio_home_key_hint")
        keyDialog = ui.keyDialog(
            title = (if (gemini) saveGeminiKey else saveKey).text.toString(),
            privacy = ui.s("audio_home_key_privacy"),
            hint = hint,
            required = hint,
            cancel = ui.s("audio_home_cancel"),
            save = ui.s("audio_home_save"),
            inputId = if (gemini) "audio_gemini_key_input" else "audio_fal_key_input",
            onDismiss = { keyDialog = null }
        ) { value -> request(if (gemini) AudioSettingsCommand.SaveLiveKey(value) else AudioSettingsCommand.SaveFalKey(value)) }
    }

    private fun confirmRemoveKey(provider: AudioLiveProvider) {
        if (busy || snapshot == null) return
        val gemini = provider == AudioLiveProvider.GEMINI
        AlertDialog.Builder(this).setTitle(ui.s(if (gemini) "audio_home_remove_gemini_key_title" else "audio_home_remove_key_title"))
            .setMessage(ui.s(if (gemini) "audio_home_remove_gemini_key_summary" else "audio_home_remove_key_summary"))
            .setNegativeButton(ui.s("audio_home_cancel"), null).setPositiveButton(ui.s("audio_home_remove")) { _, _ ->
                request(if (gemini) AudioSettingsCommand.RemoveLiveKey else AudioSettingsCommand.RemoveFalKey)
            }.show()
    }

    private fun providerName(provider: AudioLiveProvider): String = ui.s(when (provider) {
        AudioLiveProvider.GROK -> "audio_home_live_grok"
        AudioLiveProvider.GEMINI -> "audio_home_live_gemini"
    })

    private fun selectLiveProvider() {
        val selected = snapshot?.live?.provider ?: return
        if (busy) return
        val providers = AudioLiveProvider.entries
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_live_provider"))
            .setSingleChoiceItems(providers.map(::providerName).toTypedArray(), providers.indexOf(selected)) { dialog, index ->
                dialog.dismiss()
                if (providers[index] != selected) request(AudioSettingsCommand.SelectLiveProvider(providers[index]))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    private fun selectLiveModel() {
        val gemini = snapshot?.live?.gemini ?: return
        if (busy) return
        val options = gemini.models
        val currentIdx = options.indexOf(gemini.model).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_live_model"))
            .setSingleChoiceItems(options.toTypedArray(), currentIdx) { dialog, index ->
                dialog.dismiss()
                if (options[index] != gemini.model) request(AudioSettingsCommand.ConfigureLive(model = options[index]))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    private fun selectLiveVoice() {
        val gemini = snapshot?.live?.gemini ?: return
        if (busy) return
        val options = gemini.voices + ""
        val labels = (gemini.voices + ui.s("audio_home_live_voice_default")).toTypedArray()
        val currentIdx = options.indexOf(gemini.voice).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_live_voice"))
            .setSingleChoiceItems(labels, currentIdx) { dialog, index ->
                dialog.dismiss()
                if (options[index] != gemini.voice) request(AudioSettingsCommand.ConfigureLive(voice = options[index]))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    private fun editFishKey() {
        if (busy || snapshot == null || keyDialog != null) return
        val hint = ui.s("audio_home_fish_key_hint")
        keyDialog = ui.keyDialog(
            title = saveFishKey.text.toString(),
            privacy = ui.s("audio_home_key_privacy"),
            hint = hint,
            required = hint,
            cancel = ui.s("audio_home_cancel"),
            save = ui.s("audio_home_save"),
            inputId = "audio_fish_key_input",
            onDismiss = { keyDialog = null },
        ) { value -> request(AudioSettingsCommand.SaveFishKey(value)) }
    }

    private fun confirmRemoveFishKey() {
        if (busy || snapshot == null) return
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_remove_fish_key_title"))
            .setMessage(ui.s("audio_home_remove_fish_key_summary"))
            .setNegativeButton(ui.s("audio_home_cancel"), null).setPositiveButton(ui.s("audio_home_remove")) { _, _ ->
                request(AudioSettingsCommand.RemoveFishKey)
            }.show()
    }

    private fun selectFishVoice() {
        val fish = snapshot?.fish ?: return
        if (busy) return
        val options = fish.voices
        val labels = options.map { it.label }.toTypedArray()
        val currentIdx = options.indexOfFirst { it.id == fish.voiceId }.coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_fish_voice"))
            .setSingleChoiceItems(labels, currentIdx) { dialog, index ->
                dialog.dismiss()
                if (options[index].id != fish.voiceId) request(AudioSettingsCommand.ConfigureFish(voiceId = options[index].id))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    private fun selectModel() {
        val fal = snapshot?.fal ?: return
        if (busy || !fal.configured) return
        AlertDialog.Builder(this).setTitle(ui.s("audio_home_default_model"))
            .setSingleChoiceItems(fal.models.map { it.name }.toTypedArray(), fal.models.indexOfFirst { it.id == fal.model }) { dialog, index ->
                dialog.dismiss()
                if (fal.models[index].id != fal.model || fal.error == AudioFalError.MODEL_UNREADABLE)
                    request(AudioSettingsCommand.SelectFalModel(fal.models[index].id))
            }.setNegativeButton(ui.s("audio_home_cancel"), null).show()
    }

    override fun onDestroy() {
        keyDialog?.dismiss()
        io.shutdownNow()
        super.onDestroy()
    }
}
