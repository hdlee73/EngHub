package com.hdlee73.englishstudy.docvoice.core

import android.content.Context

/** Downloads a speaking (Whisper) model in the background for the settings screen; one download at a time, progress is polled. */
object SpeakingModelDownloads {
    @Volatile var current: SpeakingModel? = null
        private set
    @Volatile var progress = 0f
        private set
    @Volatile var error: String? = null
        private set

    val downloading: Boolean get() = current != null

    fun start(context: Context, model: SpeakingModel) {
        if (current != null) return
        val app = context.applicationContext
        val store = ModelStore(app)
        if (store.speakingReady(model)) return
        current = model
        progress = 0f
        error = null
        Thread {
            try {
                store.ensureSpeaking(model, { true }) { progress = it }
            } catch (e: Throwable) {
                error = e.message ?: "음성 인식 모델을 내려받지 못했어요."
            } finally {
                current = null
            }
        }.start()
    }
}
