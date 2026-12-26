package com.hdlee73.englishstudy.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hdlee73.englishstudy.tts.NeuralTts

/** The natural English reading voice for Speaking practice: download it once (about 100 MB), then switch it on or off. */
@Composable
fun NeuralVoiceContent(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var installed by remember { mutableStateOf(NeuralTts.installed(ctx)) }
    var on by remember { mutableStateOf(NeuralTts.enabled(ctx)) }
    var downloading by remember { mutableStateOf(NeuralTts.downloading) }
    var progress by remember { mutableStateOf(NeuralTts.progress) }
    var error by remember { mutableStateOf(NeuralTts.lastError) }
    LaunchedEffect(downloading) {
        while (downloading) {
            kotlinx.coroutines.delay(400)
            progress = NeuralTts.progress
            downloading = NeuralTts.downloading
            error = NeuralTts.lastError
            installed = NeuralTts.installed(ctx)
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("자연스러운 읽기 음성", fontWeight = FontWeight.Bold, color = Ink, fontSize = 15.sp)
        when {
            installed -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (on) "예문과 롤플레잉 상대의 말을 사람 목소리에 가까운 기기 안 음성으로 읽어 줘요. 인터넷 없이 되고, 문장 읽기를 시작할 때 1초쯤 걸릴 수 있어요."
                        else "꺼져 있어요. 기기 기본(기계음) 음성으로 읽어요.",
                        color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f)
                    )
                    Switch(checked = on, onCheckedChange = { on = it; NeuralTts.setEnabled(ctx, it); if (it) NeuralTts.warmUp(ctx) })
                }
                if (on) {
                    var us by remember { mutableStateOf(NeuralTts.usSpeaker(ctx)) }
                    Text("미국식 목소리(발음이 어색하게 들리면 다른 목소리를 골라 보세요)", color = Muted, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        NeuralTts.US_VOICES.forEach { (label, id) ->
                            androidx.compose.material3.FilterChip(selected = us == id, onClick = { us = id; NeuralTts.setUsSpeaker(ctx, id) }, label = { Text(label) })
                        }
                    }
                }
            }
            downloading -> {
                Text("음성 모델을 내려받는 중… ${(progress * 100).toInt()}%", color = Muted, fontSize = 12.sp)
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            else -> {
                Text(
                    "지금은 기기 기본(기계음) 음성으로 읽어요. 음성 모델(약 100MB, 와이파이 권장)을 한 번 받으면 훨씬 자연스러운 영어 음성으로 읽어 줘요.",
                    color = Muted, fontSize = 12.sp
                )
                error?.let { Text(it, color = Muted, fontSize = 12.sp) }
                Button(onClick = { NeuralTts.download(ctx); downloading = true; error = null }, modifier = Modifier.padding(top = 2.dp)) { Text("음성 모델 받기") }
            }
        }
    }
}
