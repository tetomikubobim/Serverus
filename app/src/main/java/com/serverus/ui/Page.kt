package com.serverus.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 파일 탭을 뺀 화면의 공통 틀. 넓은 화면에서는 내용을 가운데로 모은다. 옆 여백도 밀 수 있게 여백 크기를 넘겨준다. */
@Composable
fun Page(body: @Composable (Dp) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) { body(maxOf(16.dp, (maxWidth - 760.dp) / 2)) }

/** 화면 제목 */
@Composable
fun Title(text: String, note: String = "", active: Boolean = false, end: @Composable () -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
        Text(text, style = MaterialTheme.typography.headlineSmall)
        if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodyMedium, color = if (active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    end()
}
