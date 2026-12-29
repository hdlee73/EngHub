package com.hdlee73.englishstudy.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hdlee73.englishstudy.docvoice.core.ModelStore
import com.hdlee73.englishstudy.docvoice.core.SpeakingModel
import com.hdlee73.englishstudy.docvoice.core.SpeakingModelDownloads

/** Which Whisper model recognizes what the learner says (follow-along, role-play, free talk): faster or more accurate. */
@Composable
fun SpeakingModelContent(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val store = remember { ModelStore(ctx) }
    var choice by remember { mutableStateOf(store.speakingChoice()) }
    var ready by remember { mutableStateOf(SpeakingModel.values().filter { store.speakingReady(it) }.toSet()) }
    var busy by remember { mutableStateOf(SpeakingModelDownloads.current) }
    var progress by remember { mutableStateOf(SpeakingModelDownloads.progress) }
    var error by remember { mutableStateOf(SpeakingModelDownloads.error) }
    LaunchedEffect(busy) {
        while (busy != null) {
            kotlinx.coroutines.delay(400)
            progress = SpeakingModelDownloads.progress
            error = SpeakingModelDownloads.error
            busy = SpeakingModelDownloads.current
            ready = SpeakingModel.values().filter { store.speakingReady(it) }.toSet()
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("음성 인식 정확도", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Text("클수록 정확하지만 인식이 오래 걸립니다. 처음 고를 때 한 번 내려받습니다(와이파이 권장). 받는 동안은 지금 쓰는 모델로 계속 인식해요.", fontSize = 12.sp, color = androidx.compose.ui.graphics.Color.Gray)
        SpeakingModel.values().forEach { m ->
            val installed = m in ready
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = choice == m,
                    onClick = {
                        choice = m
                        store.setSpeakingChoice(m)
                        if (!installed) { SpeakingModelDownloads.start(ctx, m); busy = SpeakingModelDownloads.current; error = null }
                    },
                    label = { Text("${m.label}${if (installed) " ✓" else ""}") },
                )
                Text(m.hint, fontSize = 11.sp, color = androidx.compose.ui.graphics.Color.Gray, modifier = Modifier.padding(top = 10.dp))
            }
        }
        busy?.let {
            Text("${it.label} 모델을 내려받는 중… ${(progress * 100).toInt()}%", fontSize = 12.sp)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
        error?.let { Text(it, fontSize = 12.sp, color = androidx.compose.ui.graphics.Color.Gray) }
    }
}
