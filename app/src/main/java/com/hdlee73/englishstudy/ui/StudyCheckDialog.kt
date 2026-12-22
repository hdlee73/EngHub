package com.hdlee73.englishstudy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hdlee73.englishstudy.study.DailyStudy
import com.hdlee73.englishstudy.study.StudyArea
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/** Today's progress toward the daily check (10 min of speaking, listening or reading) and a month calendar of checked days. */
@Composable
fun StudyCheckDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val today = remember { LocalDate.now() }
    val checked = remember { DailyStudy.flush(ctx); DailyStudy.checkedDates(ctx) }
    val day = remember { DailyStudy.day(ctx, today) }
    val streak = remember { DailyStudy.streak(ctx) }
    var month by remember { mutableStateOf(YearMonth.from(today)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (day.checked) "오늘 학습 완료 ✓" else "오늘 학습 체크", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("스피킹·리스닝·리딩 중 하나를 10분 이상 하면 그날은 학습한 날로 체크돼요.", fontSize = 13.sp, color = Muted)
                Text("연속 ${streak}일 · 총 ${checked.size}일", fontWeight = FontWeight.Bold, color = Blue)
                StudyArea.values().forEach { area ->
                    val sec = day.seconds(area)
                    Column {
                        Row(Modifier.fillMaxWidth()) {
                            Text(area.label, Modifier.weight(1f), fontSize = 14.sp)
                            Text("${sec / 60}분 ${sec % 60}초 / 10분", fontSize = 13.sp, color = Muted)
                        }
                        LinearProgressIndicator(progress = { (sec.toFloat() / DailyStudy.GOAL_SECONDS).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 4.dp), color = Blue, trackColor = SoftBlue)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { month = month.minusMonths(1) }) { Text("‹") }
                    Text("${month.year}년 ${month.monthValue}월", Modifier.weight(1f), fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    TextButton(onClick = { month = month.plusMonths(1) }, enabled = month < YearMonth.from(today)) { Text("›") }
                }
                val lead = (month.atDay(1).dayOfWeek.value % 7) // Sunday first
                val cells = lead + month.lengthOfMonth()
                for (week in 0 until (cells + 6) / 7) {
                    Row(Modifier.fillMaxWidth()) {
                        for (col in 0 until 7) {
                            val n = week * 7 + col - lead + 1
                            Box(Modifier.weight(1f).aspectRatio(1f).padding(2.dp), contentAlignment = Alignment.Center) {
                                if (n in 1..month.lengthOfMonth()) {
                                    val date = month.atDay(n)
                                    val on = date.toString() in checked
                                    Box(
                                        Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape)
                                            .background(if (on) Blue else if (date == today) SoftBlue else Color.Transparent),
                                        contentAlignment = Alignment.Center
                                    ) { Text("$n", fontSize = 12.sp, color = if (on) Color.White else Ink) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("닫기") } },
    )
}
