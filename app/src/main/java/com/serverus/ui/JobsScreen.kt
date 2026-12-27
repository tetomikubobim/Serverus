package com.serverus.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.serverus.core.Job
import com.serverus.core.Jobs

@Composable
fun JobsScreen() {
    val ctx = LocalContext.current
    fun size(b: Long) = Formatter.formatFileSize(ctx, b)
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(500); tick++ } }
    val l = remember(tick) { Jobs.list.toList().asReversed() }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("작업", Modifier.weight(1f).padding(vertical = 14.dp), style = MaterialTheme.typography.headlineSmall)
            if (l.any { it.state != Job.State.RUN && it.state != Job.State.WAIT }) TextButton({ Jobs.clear() }) { Text("끝난 작업 지우기") }
        }
        if (l.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) { Text("진행 중인 작업이 없습니다", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) { items(l) { j -> key(tick) {
            Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(j.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val run = j.state == Job.State.RUN
                if (run) { val part = j.part; if (part != null) LinearProgressIndicator({ part }, Modifier.fillMaxWidth(), drawStopIndicator = {}) else LinearProgressIndicator(Modifier.fillMaxWidth()) }
                val left = if (run && j.speed > 0 && j.total > j.done) ((j.total - j.done) / j.speed).let { " · %d분 %02d초 남음".format(it / 60, it % 60) } else ""
                Text(when (j.state) {
                    Job.State.WAIT -> "기다리는 중"; Job.State.CANCEL -> "취소됨"; Job.State.FAIL -> "실패: ${j.note}"
                    Job.State.DONE -> "완료" + if (j.total > 0) " · ${size(j.total)}" else if (j.files > 0) " · ${j.files}개" else ""
                    Job.State.RUN -> j.note.ifEmpty { (if (j.files > 0) "${j.count}개" else "준비 중…") + (if (j.total > 0) " · ${size(j.done)} / ${size(j.total)}" else "") + (if (j.speed > 0) " · ${size(j.speed)}/s" else "") + left }
                }, style = MaterialTheme.typography.bodySmall, color = if (j.state == Job.State.FAIL) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (run && j.current.isNotEmpty()) Text(j.current, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row { if (run || j.state == Job.State.WAIT) TextButton({ j.cancelled = true }) { Text("취소") }; if (j.state == Job.State.FAIL) TextButton({ Jobs.retry(j) }) { Text("이어서 다시 시도") } }
            } }
        } } }
    }
}
