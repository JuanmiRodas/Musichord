package com.music.bitchord.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.catalog.SeriesCatalog
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.MainViewModel

/**
 * BitChord Audio: the series body of a catalog v3 page ([SeriesBody]) for the page [browseId],
 * or null when it isn't one. Kept out of MainActivity's composable, which is near the JVM's
 * method size limit.
 */
@Composable
fun rememberSeriesBody(viewModel: MainViewModel, browseId: String, play: (List<Song>, Int) -> Unit): SeriesBody? {
    if (!SeriesCatalog.isPage(browseId) || "#album/" in browseId) return null
    val views by viewModel.seriesViews.collectAsStateWithLifecycle()
    val view = views[browseId] ?: return null
    return SeriesBody(
        view = view,
        onTab = { viewModel.selectSeriesTab(browseId, it) },
        onShow = { viewModel.selectSeriesShow(browseId, it) },
        onAlbum = { album ->
            // Only in YouTube Music: its album page there; else the album as the catalog lists it.
            val ytm = album.ytmBrowseId
            if (ytm != null) {
                viewModel.openDetail(ytm, album.title, album.subtitle, album.cover, BrowseType.ALBUM)
            } else {
                viewModel.openDetail("$browseId#album/${album.id}", album.title, album.subtitle, album.cover, BrowseType.ALBUM)
            }
        },
        onVideo = { video -> viewModel.seriesVideo(browseId, video) { song -> play(listOf(song), 0) } },
        onRelated = { kind, id ->
            val entry = SeriesCatalog.entryOf(SeriesCatalog.PREFIX + "$kind/$id")
            viewModel.openDetail(SeriesCatalog.PREFIX + "$kind/$id", entry?.title ?: id, entry?.detail.orEmpty(), entry?.image, BrowseType.ARTIST)
        },
        onFocusShown = { viewModel.seriesFocusShown(browseId) },
        onLang = { viewModel.selectSeriesLang(browseId, it) },
        onJp = { viewModel.toggleSeriesJp(browseId, it) },
        onCollapse = { viewModel.toggleSeriesCollapsed(browseId, it) },
        onLoadAll = { viewModel.loadAllSeriesSections(browseId) },
        onShuffle = { viewModel.shuffleSeries(browseId) { songs -> play(songs, 0) } },
    )
}
