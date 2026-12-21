package com.music.bitchord.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.cleanup.Gemini
import com.music.bitchord.data.cleanup.LibraryCleanup
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** BitChord Audio: the pCloud library cleanup — one album card at a time, swiped. */
object LibraryReview {
    internal val shown = MutableStateFlow(false)
    fun open() {
        shown.value = true
        LibraryCleanup.open()
    }
}

@Composable
fun LibraryReviewHost() {
    val shown by LibraryReview.shown.collectAsStateWithLifecycle()
    if (!shown) return
    Dialog(
        onDismissRequest = { LibraryReview.shown.value = false },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            LibraryReviewContent(onClose = { LibraryReview.shown.value = false })
        }
    }
}

@Composable
private fun LibraryReviewContent(onClose: () -> Unit) {
    val st by LibraryCleanup.state.collectAsStateWithLifecycle()
    val key by Gemini.key.collectAsStateWithLifecycle()
    var hint by remember(st.current?.key) { mutableStateOf("") }
    var keyDraft by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val dx = remember { Animatable(0f) }

    fun swipe(right: Boolean) {
        scope.launch {
            dx.animateTo(if (right) 1500f else -1500f)
            if (right) LibraryCleanup.accept() else LibraryCleanup.reject(hint)
            dx.snapTo(0f)
        }
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.cleanup_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    listOfNotNull(
                        stringResource(R.string.cleanup_left, st.left),
                        st.applying?.let { if (it == "wifi") stringResource(R.string.cleanup_wifi) else stringResource(R.string.cleanup_writing, it) },
                        stringResource(R.string.cleanup_done, st.applied).takeIf { st.applied > 0 },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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
                TextButton(onClick = { Gemini.setKey(keyDraft); st.current?.let { LibraryCleanup.reject(null) } }, enabled = keyDraft.isNotBlank()) {
                    Text(stringResource(R.string.save))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        val g = st.current
        val p = st.proposal
        var editing by remember(g?.key) { mutableStateOf(false) }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                g == null && !st.loading -> Text(stringResource(R.string.cleanup_all_done), Modifier.align(Alignment.Center))
                g == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                else -> Surface(
                    shape = RoundedCornerShape(24.dp),
                    tonalElevation = 3.dp,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = dx.value
                            rotationZ = dx.value / 60f
                        }
                        .pointerInput(g.key, p) {
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    when {
                                        dx.value > 250f && p != null -> swipe(true)
                                        dx.value < -250f -> swipe(false)
                                        else -> scope.launch { dx.animateTo(0f) }
                                    }
                                },
                            ) { _, amount -> scope.launch { dx.snapTo(dx.value + amount) } }
                        },
                ) {
                    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                        Text(g.path, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AsyncImage(
                                model = p?.coverUrl ?: g.cover,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(112.dp).clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.06f)),
                            )
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                if (p == null) {
                                    if (st.loading) {
                                        CircularProgressIndicator(Modifier.size(28.dp))
                                        Text(stringResource(R.string.cleanup_thinking), style = MaterialTheme.typography.bodySmall)
                                    } else {
                                        Text(stringResource(R.string.cleanup_nothing), style = MaterialTheme.typography.bodyMedium)
                                    }
                                } else if (editing) {
                                    OutlinedTextField(p.album, { LibraryCleanup.edit(p.copy(album = it)) }, singleLine = true, label = { Text(stringResource(R.string.cleanup_album)) })
                                    OutlinedTextField(p.artist, { LibraryCleanup.edit(p.copy(artist = it, albumArtist = it)) }, singleLine = true, label = { Text(stringResource(R.string.cleanup_artist)) })
                                    OutlinedTextField(p.year.orEmpty(), { LibraryCleanup.edit(p.copy(year = it.ifBlank { null })) }, singleLine = true, label = { Text(stringResource(R.string.cleanup_year)) })
                                } else {
                                    Text(p.album.ifBlank { stringResource(R.string.cleanup_loose) }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text(p.artist, style = MaterialTheme.typography.bodyMedium)
                                    Text(listOfNotNull(p.year, p.genre, p.source).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TextButton(onClick = { editing = true }) { Text(stringResource(R.string.cleanup_edit)) }
                                }
                            }
                        }
                        if (p != null) {
                            Spacer(Modifier.height(8.dp))
                            Text(p.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (g.files.any { it.ext in setOf("flac", "wav", "aif", "aiff", "alac", "ape", "wv") }) {
                                Text(stringResource(R.string.cleanup_lossless), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            Spacer(Modifier.height(10.dp))
                            p.tracks.forEach { t ->
                                val f = g.files.firstOrNull { it.id == t.id }
                                Row(Modifier.padding(vertical = 3.dp)) {
                                    Text("${t.track ?: "–"}", Modifier.width(28.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Column(Modifier.weight(1f)) {
                                        if (editing) {
                                            OutlinedTextField(t.title, { v ->
                                                LibraryCleanup.edit(p.copy(tracks = p.tracks.map { if (it.id == t.id) it.copy(title = v) else it }))
                                            }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                        } else {
                                            Text(t.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        if (t.album != null) {
                                            Text(listOfNotNull(t.album, t.year).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        if (f != null && (f.title != t.title || f.artist != t.artist)) {
                                            Text(
                                                "${f.title} · ${f.artist}",
                                                style = MaterialTheme.typography.bodySmall.copy(textDecoration = TextDecoration.LineThrough),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Spacer(Modifier.height(10.dp))
                            g.files.forEach { f -> Text("${f.track ?: "–"}  ${f.name}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                }
            }
        }
        if (g != null) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = hint, onValueChange = { hint = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.cleanup_hint)) }, maxLines = 3,
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = { swipe(false) }, modifier = Modifier.size(64.dp), shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cleanup_another))
                }
                FilledIconButton(onClick = { LibraryCleanup.keep() }, modifier = Modifier.size(48.dp), shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = stringResource(R.string.cleanup_keep))
                }
                FilledIconButton(onClick = { swipe(true) }, enabled = p != null, modifier = Modifier.size(64.dp), shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Icon(Icons.Rounded.Check, contentDescription = stringResource(R.string.cleanup_apply))
                }
            }
        }
    }
}
