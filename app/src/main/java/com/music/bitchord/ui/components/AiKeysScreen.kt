package com.music.bitchord.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.cleanup.Gemini
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** BitChord Audio: the keys of the AI services that "Clean with the assistant" asks. */
object AiKeys {
    internal val shown = MutableStateFlow(false)
    fun open() { shown.value = true }
}

@Composable
fun AiKeysHost() {
    val shown by AiKeys.shown.collectAsStateWithLifecycle()
    if (!shown) return
    Dialog(onDismissRequest = { AiKeys.shown.value = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            AiKeysContent(onClose = { AiKeys.shown.value = false })
        }
    }
}

@Composable
private fun AiKeysContent(onClose: () -> Unit) {
    val key by Gemini.key.collectAsStateWithLifecycle()
    var keyDraft by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.ai_keys_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        }
        if (key.isNotBlank()) {
            // BitChord Audio: the key you saved, how it is doing, and a way to change it.
            val err by Gemini.lastError.collectAsStateWithLifecycle()
            var testing by remember { mutableStateOf(false) }
            var tested by remember { mutableStateOf<String?>(null) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                Text(
                    when {
                        testing -> stringResource(R.string.gemini_testing)
                        tested == "" -> stringResource(R.string.gemini_ok) + (Gemini.model?.let { " · $it" } ?: "")
                        tested != null -> stringResource(R.string.gemini_error, tested!!)
                        err != null -> stringResource(R.string.gemini_error, err!!)
                        else -> stringResource(R.string.gemini_saved)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if ((tested ?: err).isNullOrEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { testing = true; scope.launch { tested = Gemini.test() ?: ""; testing = false } }, enabled = !testing) {
                    Text(stringResource(R.string.gemini_test))
                }
                TextButton(onClick = { Gemini.setKey("") }) { Text(stringResource(R.string.gemini_change)) }
            }
        }
        // BitChord Audio: other services for when Gemini has no allowance left.
        var others by remember { mutableStateOf(false) }
        val used by com.music.bitchord.data.cleanup.OtherBrains.lastUsed.collectAsStateWithLifecycle()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                used?.let { stringResource(R.string.ai_last_used, it) } ?: "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { others = !others }) { Text(stringResource(R.string.ai_other_services)) }
        }
        if (others) {
            Text(stringResource(R.string.ai_other_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            com.music.bitchord.data.cleanup.OtherBrains.Provider.entries.forEach { prov ->
                val saved by com.music.bitchord.data.cleanup.OtherBrains.key(prov).collectAsStateWithLifecycle()
                var draft by remember(prov) { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (saved.isNotBlank()) {
                        var result by remember(prov) { mutableStateOf<String?>(null) }
                        var busy by remember(prov) { mutableStateOf(false) }
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.ai_key_saved, prov.label), style = MaterialTheme.typography.bodySmall)
                            when {
                                busy -> Text(stringResource(R.string.gemini_testing), style = MaterialTheme.typography.labelSmall)
                                result == "" -> Text(stringResource(R.string.gemini_ok).replace("Gemini", prov.label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                result != null -> Text(result!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                            // The model: chosen by the app (a free one) or by you.
                            val chosenModel by com.music.bitchord.data.cleanup.OtherBrains.chosenModel(prov).collectAsStateWithLifecycle()
                            var menu by remember(prov) { mutableStateOf(false) }
                            var list by remember(prov) { mutableStateOf<List<String>>(emptyList()) }
                            Box {
                                TextButton(onClick = {
                                    menu = true
                                    scope.launch(kotlinx.coroutines.Dispatchers.IO) { list = com.music.bitchord.data.cleanup.OtherBrains.listModels(prov) }
                                }) { Text(stringResource(R.string.ai_model, chosenModel ?: stringResource(R.string.ai_model_auto))) }
                                androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    androidx.compose.material3.DropdownMenuItem(text = { Text(stringResource(R.string.ai_model_auto)) }, onClick = {
                                        com.music.bitchord.data.cleanup.OtherBrains.setModel(prov, null); menu = false
                                    })
                                    if (list.isEmpty()) androidx.compose.material3.DropdownMenuItem(text = { Text(stringResource(R.string.gemini_testing)) }, onClick = {}, enabled = false)
                                    list.sortedByDescending { com.music.bitchord.data.cleanup.OtherBrains.isFree(prov, it) }.forEach { id ->
                                        val free = com.music.bitchord.data.cleanup.OtherBrains.isFree(prov, id)
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(if (free) "$id · " + stringResource(R.string.ai_free) else id) },
                                            onClick = { com.music.bitchord.data.cleanup.OtherBrains.setModel(prov, id); menu = false },
                                        )
                                    }
                                }
                            }
                        }
                        TextButton(onClick = {
                            busy = true
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) { result = com.music.bitchord.data.cleanup.OtherBrains.test(prov) ?: ""; busy = false }
                        }, enabled = !busy) { Text(stringResource(R.string.gemini_test)) }
                        TextButton(onClick = { com.music.bitchord.data.cleanup.OtherBrains.setKey(prov, "") }) { Text(stringResource(R.string.gemini_change)) }
                    } else {
                        OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.ai_key_label, prov.label)) })
                        TextButton(onClick = { com.music.bitchord.data.cleanup.OtherBrains.setKey(prov, draft) }, enabled = draft.isNotBlank()) { Text(stringResource(R.string.save)) }
                    }
                }
            }
        }
        if (key.isBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.cleanup_gemini_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(keyDraft, { keyDraft = it }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.cleanup_gemini_key)) })
                TextButton(onClick = { Gemini.setKey(keyDraft) }, enabled = keyDraft.isNotBlank()) {
                    Text(stringResource(R.string.save))
                }
            }
        }
    }
}
