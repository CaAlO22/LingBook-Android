package com.lingji.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lingji.app.R
import com.lingji.app.data.db.entities.ImpressionEntity

/** 透明、可纠正、可关闭的 ambient 印象卡；不显示为通知，也不参与推理。 */
@Composable
fun ImpressionCard(
    impression: ImpressionEntity,
    onDismiss: () -> Unit,
    onCorrect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var showCorrect by remember { mutableStateOf(false) }
    var draft by remember(impression.id, impression.text) { mutableStateOf(impression.text) }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = stringResource(R.string.impression_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary
            )
            Text(
                text = impression.text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 6.dp)
            )
            Text(
                text = stringResource(R.string.impression_isolation),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
            val evidence = Regex("\"([^\"]+)\"").findAll(impression.evidenceJson)
                .map { it.groupValues[1] }
                .filter { Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(it) }
                .distinct()
                .joinToString("、")
            if (evidence.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.impression_evidence, evidence),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.impression_dismiss))
                }
                TextButton(onClick = {
                    draft = impression.text
                    showCorrect = true
                }) {
                    Text(stringResource(R.string.impression_correct))
                }
            }
        }
    }

    if (showCorrect) {
        AlertDialog(
            onDismissRequest = { showCorrect = false },
            title = { Text(stringResource(R.string.impression_correct_title)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text(stringResource(R.string.impression_correct_hint)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (draft.isNotBlank()) {
                        onCorrect(draft)
                        showCorrect = false
                    }
                }) { Text(stringResource(R.string.impression_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showCorrect = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}
