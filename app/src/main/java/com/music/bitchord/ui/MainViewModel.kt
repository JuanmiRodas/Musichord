package com.music.bitchord.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.music.bitchord.R
import com.music.bitchord.auth.AuthStore
import com.music.bitchord.auth.SignedIn
import com.music.bitchord.auth.GoogleAccountSession
import com.music.bitchord.auth.YouTubeProfile
import com.music.bitchord.auth.profileId
import com.music.bitchord.auth.sessionId
import com.music.bitchord.auth.adjacentProfile
import com.music.bitchord.data.AppUpdateChecker
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.LikedMusicCache
import com.music.bitchord.data.TopPicks
import com.music.bitchord.data.AppleArtistPhotos
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.ReplayPeriod
import android.util.Log
import com.music.bitchord.data.text.NameText
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlin.coroutines.cancellation.CancellationException
import com.music.bitchord.data.model.SPOTIFY_MISSING_PREFIX
import com.music.bitchord.data.model.SPOTIFY_PENDING_PREFIX
import com.music.bitchord.data.spotify.SPOTIFY_PAGE_PREFIX
import com.music.bitchord.data.spotify.SpotifyImporter
import com.music.bitchord.data.spotify.SpotifyLibrary
import com.music.bitchord.data.spotify.SpotifyTrack
import com.music.bitchord.data.lyrics.EmbeddedLyrics
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.navigation.AppNavigator
import com.music.bitchord.data.innertube.Innertube
import com.music.bitchord.data.innertube.PlaybackTracker
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.auth.CapturedSession
import com.music.bitchord.auth.WebSessionMode
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.model.AccountChannel
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.withoutRepeatsOf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.LibraryState
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.MoodGenre
import com.music.bitchord.data.model.MoodGenreSection
import com.music.bitchord.data.model.PlaylistPrivacy
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.KeyedMix
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.SongMenu
import com.music.bitchord.data.model.SubscriptionState
import com.music.bitchord.data.model.UiState
import com.music.bitchord.data.model.UserPlaylist
import com.music.bitchord.data.model.SearchHistoryEntity
import com.music.bitchord.data.model.EntityType
import com.music.bitchord.data.settings.SearchHistory
import com.music.bitchord.download.Downloads
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.music.bitchord.data.sources.AddonSource
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.BoundedContextRequests
import com.music.bitchord.playback.DirectSourceGate
import com.music.bitchord.playback.contextEntryKey
import com.music.bitchord.playback.StreamChoice
import com.music.bitchord.ui.screens.CACHE_FOLDER_BROWSE_ID
import com.music.bitchord.data.LocalGroup
import com.music.bitchord.data.LocalGroups
import com.music.bitchord.data.OfflinePlaylists
import com.music.bitchord.data.matchesSearch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** What the Search tab searches: YouTube Music, or the Local Music folder on this device. */
enum class SearchSource { YOUTUBE, LIBRARY, ADDONS }

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val authStore = AuthStore(app)

    // Process-wide, so the playback service offers Like on the same tracks.
    private val _signedIn = SignedIn.state(app)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    private val _home = MutableStateFlow<UiState<List<HomeShelf>>>(UiState.Loading)
    /**
     * BitChord Audio: the one card of "Liked Music" as BitChord has it (YouTube's likes and the
     * ones kept here), with the app's star: first of Home's recent plays, and in the Library on the
     * shelf of this device. Both open the same list.
     * YouTube's own list ("Me gusta", beside the playlists) has its thumbs-up.
     */
    val likedMusicCard: ShelfItem by lazy {
        ShelfItem(
            title = text(R.string.liked_music_pin_title),
            subtitle = text(R.string.liked_music_pin_subtitle),
            thumbnailUrl = bitchordLikesArt(),
            videoId = null,
            browseId = YtMusicRepository.LIKED_MUSIC,
        )
    }

    /** BitChord Audio: artists and liked songs known from Biblioteca, likes, YTM subscriptions and Replay (for filtering & explaining "New albums & singles"). */
    private val releaseContext = MutableStateFlow(com.music.bitchord.data.library.NewReleasesFilter.Context())
    private val ytmSubscribedArtists = MutableStateFlow<Set<String>>(emptySet())
    private var ytmSubscribedFetched = false
    private var releaseContextJob: Job? = null

    /** Home as drawn. BitChord Audio: without YouTube's cards of Liked Music; BitChord's is put in by [com.music.bitchord.data.HomeSections.withFavorites]. */
    val home: StateFlow<UiState<List<HomeShelf>>> = combine(
        _home,
        com.music.bitchord.data.catalog.ListedNames.version,
        com.music.bitchord.data.library.NewReleasesFilter.version,
        releaseContext,
    ) { state, _, _, ctx ->
        // An upload under its song's names, not its channel's, then local filtering & recommendation reasons.
        if (state is UiState.Success) {
            val cleaned = withoutYouTubeLikedCards(com.music.bitchord.data.catalog.ListedNames.shelves(state.data))
            UiState.Success(com.music.bitchord.data.library.NewReleasesFilter.filter(cleaned, ctx))
        } else {
            state
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, _home.value)

    @OptIn(FlowPreview::class)
    private fun observeReleaseContext() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                LikedMusicCache.likedSongs,
                com.music.bitchord.data.LocalLikes.liked,
                com.music.bitchord.data.library.LibraryLinks.version,
                _library,
                ytmSubscribedArtists,
            ) { _, _, _, _, _ -> Unit }
                .debounce(300)
                .collectLatest {
                    computeReleaseContext()
                }
        }
    }

    private fun refreshKnownReleaseArtists() {
        releaseContextJob?.cancel()
        releaseContextJob = viewModelScope.launch(Dispatchers.IO) {
            computeReleaseContext()
        }
    }

    private suspend fun computeReleaseContext() {
        val followed = LinkedHashSet<String>()
        val subscribed = LinkedHashSet<String>(ytmSubscribedArtists.value)
        val listened = LinkedHashSet<String>()
        val likedByArtist = LinkedHashMap<String, String>()
        runCatching<Unit> {
            val page = (_library.value as? UiState.Success)?.data
            page?.shelves?.forEach { shelf ->
                val t = shelf.title.trim().lowercase()
                if (t == "subscriptions" || t == "artists" || t == "suscripciones" || t == "artistas") {
                    shelf.items.forEach { item ->
                        if (item.title.isNotBlank()) subscribed += item.title
                    }
                }
            }
        }
        if (subscribed.isEmpty() && _signedIn.value && !ytmSubscribedFetched) {
            ytmSubscribedFetched = true
            runCatching<Unit> {
                val items = YtMusicRepository.subscribedArtists()
                val names = items.mapNotNull { it.title.takeIf(String::isNotBlank) }.toSet()
                if (names.isNotEmpty()) {
                    subscribed += names
                    ytmSubscribedArtists.value = names
                }
            }
        }
        runCatching {
            val folders = com.music.bitchord.data.webdav.LibraryIndex.folders() +
                com.music.bitchord.data.library.LibraryLinks.folders()
            com.music.bitchord.data.library.LibraryFiling.artistFolders(
                folders,
                com.music.bitchord.data.library.LibraryNames::isSeries,
            ).forEach { f ->
                val leaf = f.substringAfterLast('/')
                if (leaf.isNotBlank()) followed += leaf
            }
        }
        runCatching<Unit> {
            val allLiked = LikedMusicCache.likedSongs.value + com.music.bitchord.data.LocalLikes.liked.value.values
            allLiked.forEach { song ->
                if (song.artist.isBlank() || song.title.isBlank()) return@forEach
                val parts = com.music.bitchord.data.library.LibraryFiling.credited(song.artist)
                    .ifEmpty { listOf(song.artist) }
                parts.forEach { part ->
                    com.music.bitchord.data.library.NewReleasesFilter.artistKeys(part).forEach { k ->
                        if (k.isNotEmpty() && k !in likedByArtist) {
                            likedByArtist[k] = song.title
                        }
                    }
                }
            }
        }
        runCatching<Unit> {
            ListeningStats.summary(ReplayPeriod.THIS_MONTH).artists.forEach { a ->
                if (a.title.isNotBlank()) listened += a.title
            }
            ListeningStats.summary(ReplayPeriod.ALL_TIME).artists.forEach { a ->
                if (a.title.isNotBlank()) listened += a.title
            }
        }
        val app = getApplication<android.app.Application>()
        val nextCtx = com.music.bitchord.data.library.NewReleasesFilter.Context(
            followedArtists = followed,
            subscribedArtists = subscribed,
            likedSongByArtist = likedByArtist,
            listenedArtists = listened,
            reasonLikedSong = { title -> app.getString(R.string.new_releases_reason_liked_song, title) },
            reasonFollowed = { artist -> app.getString(R.string.new_releases_reason_followed, artist) },
            reasonLibrary = { artist -> app.getString(R.string.new_releases_reason_library, artist) },
            reasonListened = { artist -> app.getString(R.string.new_releases_reason_listened, artist) },
            reasonNewYtm = app.getString(R.string.new_releases_reason_ytm),
        )
        // Warm O(1) lookup index on Dispatchers.IO so filtering never builds it on UI thread.
        nextCtx.allKnownKeys
        releaseContext.value = nextCtx
    }


    /**
     * Token for the next page of Home shelves; null once there's nothing
     * more. Declared here rather than by [loadMoreHome] because [init] calls
     * [loadHome] synchronously up to its first suspension point — a property
     * declared after [init] would still be null when that runs.
     */
    private var homeContinuation: String? = null

    /** Titles already on screen, so a later page can't repeat a shelf. */
    private val homeSeenTitles = mutableSetOf<String>()

    private val _homeLoadingMore = MutableStateFlow(false)

    /**
     * Requests still filling out the first Play page. The core feed and each
     * supplement browse run in parallel and publish as they land, so the list
     * goes Success while several shelves are still on the wire — counted here
     * so the feed can say more is coming instead of just ending mid-load.
     */
    private val _homePendingShelves = MutableStateFlow(0)

    /** True whenever shelves are still due at the end of the feed, from either source. */
    val homeLoadingMore: StateFlow<Boolean> =
        combine(_homeLoadingMore, _homePendingShelves) { paging, pending -> paging || pending > 0 }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _homeRecentlyPlayedLoading = MutableStateFlow(false)
    val homeRecentlyPlayedLoading: StateFlow<Boolean> = _homeRecentlyPlayedLoading.asStateFlow()
    private val homeLoadGeneration = AtomicLong(0L)

    /**
     * Home's "Top Picks for You" row: null until built, empty if there was
     * nothing to build it from. Declared ahead of [init] for the same reason
     * as [homeContinuation] — [loadHome] reaches it synchronously.
     */
    private val _topPicks = MutableStateFlow<List<TopPick>?>(null)
    val topPicks: StateFlow<List<TopPick>?> = combine(
        _topPicks,
        com.music.bitchord.data.library.NewReleasesFilter.version,
    ) { picks, _ ->
        com.music.bitchord.data.library.NewReleasesFilter.filterTopPicks(picks)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val _topPicksLoading = MutableStateFlow(false)
    val topPicksLoading: StateFlow<Boolean> = _topPicksLoading.asStateFlow()
    private var topPicksJob: Job? = null

    private val _explore = MutableStateFlow<UiState<List<MoodGenreSection>>>(UiState.Loading)
    val explore: StateFlow<UiState<List<MoodGenreSection>>> = _explore.asStateFlow()

    /** The signed-in "Mixed for you" cards: My Mixes, Supermix, the mood mixes. */
    private val _mixes = MutableStateFlow<UiState<List<KeyedMix>>>(UiState.Loading)
    val mixes: StateFlow<UiState<List<KeyedMix>>> = _mixes.asStateFlow()

    private val _selectedMoodGenre = MutableStateFlow<MoodGenre?>(null)
    val selectedMoodGenre: StateFlow<MoodGenre?> = _selectedMoodGenre.asStateFlow()

    private val _moodGenreShelves = MutableStateFlow<UiState<List<HomeShelf>>>(UiState.Loading)
    val moodGenreShelves: StateFlow<UiState<List<HomeShelf>>> = _moodGenreShelves.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _results = MutableStateFlow<UiState<List<SearchResult>>?>(null)
    val results: StateFlow<UiState<List<SearchResult>>?> = _results.asStateFlow()

    /** The mixed YouTube Music result page is the fast, useful default. */
    private val _filter = MutableStateFlow(SearchFilter.ALL)
    val filter: StateFlow<SearchFilter> = _filter.asStateFlow()

    private val _searchLoadingMore = MutableStateFlow(false)
    val searchLoadingMore: StateFlow<Boolean> = _searchLoadingMore.asStateFlow()

    /** Increments once per first-page request so the UI can reset its list. */
    private val _searchScrollReset = MutableStateFlow(0)
    val searchScrollReset: StateFlow<Int> = _searchScrollReset.asStateFlow()

    /** True while a committed search is in flight — gates suggestion/media callbacks. */
    private var searchSubmitted = false

    /**
     * What the search page offers while a query is being typed, led by the
     * query itself.
     *
     * Non-empty *is* the signal that the field is mid-edit, so the screen
     * needs no second flag: these rows are shown in place of the results
     * whenever there are any, and cleared the moment a search is actually run
     * — see [submitSearch], [searchFor].
     *
     * Element 0 is always the raw text as typed. It's put there by the
     * keystroke itself rather than taken from the response, so the row the
     * thumb is already heading for is correct before the network answers, and
     * stays correct if it never does — YouTube's list never contains the
     * half-typed text, only completions of it.
     */
    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions: StateFlow<List<String>> = _suggestions.asStateFlow()

    /**
     * Live media results shown alongside typeahead suggestions. Populated by a
     * lightweight search that runs in parallel with text completions; the UI
     * renders these as playable track cards and browse items below the text
     * suggestion rows. Cleared when the user commits to a search or empties
     * the field.
     */
    private val _typeaheadResults = MutableStateFlow<List<SearchResult>>(emptyList())

    /** BitChord Audio: the library's series named like what is being typed, above YouTube's rows. */
    private val _typeaheadSeries = MutableStateFlow<List<SearchResult>>(emptyList())

    /** BitChord Audio: your liked songs, and your library's artists, albums and songs, named like it. */
    private val _typeaheadOwn = MutableStateFlow<com.music.bitchord.data.TypedSearch.Found?>(null)
    val typeaheadResults: StateFlow<List<SearchResult>> =
        combine(_typeaheadOwn, _typeaheadSeries, _typeaheadResults) { own, series, media ->
            com.music.bitchord.data.TypedSearch.rows(own, series, media)
        }.flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Where the Search tab looks — see [setSearchSource]. */
    private val _searchSource = MutableStateFlow(SearchSource.YOUTUBE)
    val searchSource: StateFlow<SearchSource> = _searchSource.asStateFlow()

    /**
     * The Addons source's answer for the submitted query: every enabled addon
     * searched at once and their rows interleaved. Null until something has
     * been submitted. These songs carry source track keys, so a tap plays the
     * addon's own stream with no YouTube lookup in between.
     */
    private val _addonResults = MutableStateFlow<UiState<List<Song>>?>(null)
    val addonResults: StateFlow<UiState<List<Song>>?> = _addonResults.asStateFlow()
    private var addonSearchJob: Job? = null

    /** The words typed into the Addons search before, newest first. */
    val addonSearchHistory: StateFlow<List<String>> = SearchHistory.addonRecent

    fun removeAddonSearch(query: String) = SearchHistory.removeAddonQuery(query)

    fun clearAddonSearchHistory() = SearchHistory.clearAddonQueries()

    /** Every track in the Local Music folder, read when the Library source is picked. */
    private val _librarySongs = MutableStateFlow<UiState<List<Song>>>(UiState.Loading)

    /**
     * The Library source's answer for the current query: the Local Music
     * folder narrowed by the same match its own filter box uses, so the two
     * places never disagree about what is on the device. Null while the field
     * is empty — there is nothing asked yet.
     */
    val libraryResults: StateFlow<UiState<List<Song>>?> = combine(_librarySongs, _query) { state, query ->
        val term = query.trim()
        when {
            term.isEmpty() -> null
            state is UiState.Success -> UiState.Success(state.data.filter { it.matchesSearch(term) })
            else -> state
        }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // The search pipeline's own state. Declared here, above [init], because
    // that is where the collector is started from and a property declared
    // below it would still be null when it runs. See [startSearchPipeline].

    /**
     * Buffered so an emission is never lost to a collector that happens to be
     * mid-search, and [BufferOverflow.DROP_OLDEST] because when two arrive
     * together the later one is the one meant.
     */
    private val searchRequests = MutableSharedFlow<SearchRequest>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * The same arrangement as [searchRequests], for the typeahead — where the
     * drop policy earns its keep rather than just being safe: this one really
     * does take a keystroke each, and a fast typist's backlog should collapse
     * to the prefix they ended on instead of being worked through a letter at
     * a time.
     */
    private val suggestRequests = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val newestRequestId = AtomicLong(0L)

    /**
     * Results of recent searches, so a query searched before is answered
     * without asking again. That covers the two ways a query is repeated most:
     * a filter tab, which re-runs the same text against a different tab and
     * then usually goes back, and a term tapped out of the recent searches.
     *
     * Its other half is [prefixMatch], which is what the typeahead makes worth
     * keeping: picking "coldplay yellow" off a list is normally preceded by
     * having searched "coldplay", and those results are close enough to leave
     * up for the moment the narrower one takes rather than blanking the page
     * to a spinner.
     */
    private data class SearchCacheEntry(
        val rows: List<SearchResult>,
        val continuation: String?,
    )

    private data class SearchSession(
        val key: String,
        val requestId: Long,
        val filter: SearchFilter,
        val continuation: String?,
    )

    private val searchCache = LruCache<String, SearchCacheEntry>(SEARCH_CACHE_ENTRIES)
    private var searchSession: SearchSession? = null

    /** Synced lyrics for whatever is playing; null while unknown or absent. */
    private val _lyrics = MutableStateFlow<List<LyricLine>?>(null)
    val lyrics: StateFlow<List<LyricLine>?> = _lyrics.asStateFlow()

    /** Which of the four databases [lyrics] came from, for the panel's credit. */
    private val _lyricsSource = MutableStateFlow<LyricsSource?>(null)
    val lyricsSource: StateFlow<LyricsSource?> = _lyricsSource.asStateFlow()

    /**
     * Whether the lookup for the current track has finished. [lyrics] alone
     * can't tell "still looking" apart from "looked, found nothing" — both
     * are null — and the player needs that distinction to show "Lyrics not
     * available" only once it actually means that.
     */
    private val _lyricsChecked = MutableStateFlow(false)
    val lyricsChecked: StateFlow<Boolean> = _lyricsChecked.asStateFlow()

    private var lyricsJob: Job? = null
    private val manualLyricsJobs = mutableMapOf<LyricsSource, Job>()

    private val _lyricsProviderStates = MutableStateFlow(
        LyricsSource.entries.associateWith { LyricsProviderState.NOT_FETCHED },
    )
    val lyricsProviderStates: StateFlow<Map<LyricsSource, LyricsProviderState>> =
        _lyricsProviderStates.asStateFlow()

    /** Completed hits are retained for the playing track so choosing one is instant. */
    private val lyricsProviderResults = ConcurrentHashMap<LyricsSource, LyricsRepository.Result>()

    private data class LyricsRequest(
        val videoId: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val album: String?,
    )

    private var currentLyricsRequest: LyricsRequest? = null
    private var lyricsGeneration = 0L
    private var selectedLyricsSource: LyricsSource? = null

    /**
     * What the loaded lyrics are for. Both the track *and* the settings that
     * chose them, so switching a source on or off re-runs the lookup rather
     * than leaving the last answer sitting on a player that would now find a
     * different one.
     */
    private var lyricsFor: List<Any>? = null

    /**
     * Called as the playing track changes; cheap no-op when already loaded.
     *
     * [localUri] is the file this track plays from when it is on the device,
     * and it is tried before the network: a downloaded track had its lyrics
     * fetched once already and written into its own file (see `LyricsTag`), so
     * asking the same servers again is a round trip to arrive at a string that
     * is on disk — and one that fails outright with the connection off, which
     * is what made a downloaded song show nothing offline.
     */
    /**
     * BitChord Audio: after a like or un-like, Liked Music's first page is read again (a few
     * seconds later — YouTube is not instant) and merged in, so the change shows at once; a
     * like YouTube doesn't list yet is asked for once more. Every outcome is logged.
     */
    private val likeSeq = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun verifyLike(videoId: String, status: LikeStatus) {
        // Only the latest tap on a song is checked: a like right after an un-like (or the
        // other way round) must never be undone by the older tap's check.
        val seq = likeSeq.merge(videoId, 1, Int::plus) ?: 1
        viewModelScope.launch {
            for (attempt in 1..2) {
                kotlinx.coroutines.delay(if (attempt == 1) 4_000 else 15_000)
                if (likeSeq[videoId] != seq) return@launch
                val fresh = LikedMusicCache.refreshNewest(_activeProfileId.value) ?: return@launch
                val listed = fresh.any { it.videoId == videoId }
                val ok = (status == LikeStatus.LIKE) == listed
                com.music.bitchord.data.TrackLog.d(
                    "BitChord",
                    "like: $videoId ${if (status == LikeStatus.LIKE) "liked" else "un-liked"} — " +
                        if (ok) "Liked Music agrees" else "Liked Music doesn't show it yet (try $attempt)",
                )
                if (ok) return@launch
                if (attempt == 1 && likeSeq[videoId] == seq && LikeState.overrides.value[videoId].let { it == null || it == status }) {
                    YtMusicRepository.rate(videoId, status)
                }
            }
        }
    }

    /** BitChord Audio: Liked Music as shown — YouTube's list with your local likes placed in. */
    private fun withLocalLikes(list0: List<Song>): List<Song> {
        // BitChord Audio: worked out once for the same likes: five places asked for it in the
        // first minute, some 4000 songs each time.
        val from = listOf<Any>(
            com.music.bitchord.data.LikeState.overrides.value,
            com.music.bitchord.data.LocalLikes.liked.value,
            com.music.bitchord.data.library.LikeBook.version.value,
        )
        val now = android.os.SystemClock.elapsedRealtime()
        likesPlaced?.takeIf { p -> now - p.at < LIKES_PLACED_MS && p.list == list0 && p.from.indices.all { p.from[it] === from[it] || it == 2 && p.from[it] == from[it] } }
            ?.let { return it.shown }
        return placeLocalLikes(list0).also { likesPlaced = LikesPlaced(list0, from, now, it) }
    }

    private class LikesPlaced(val list: List<Song>, val from: List<Any>, val at: Long, val shown: List<Song>)
    @Volatile private var likesPlaced: LikesPlaced? = null

    private fun placeLocalLikes(list0: List<Song>): List<Song> {
        val local = com.music.bitchord.data.LocalLikes
        val list = starredOnly(list0)
        val ids = list.mapTo(HashSet()) { it.videoId }
        val mine = local.liked.value.values.filter { m -> m.videoId !in ids }.map(local::withCover)
        return if (mine.isEmpty()) list else local.placeAmong(mine, list)
    }

    /**
     * BitChord Audio: the liked page holds only what has a star — YouTube's likes and your
     * likes here. A song un-liked (here, by the reviewer's «sustituir»/«quitar», or with
     * its star turned off this session) leaves the page, and each song is there once.
     */
    private fun starredOnly(list: List<Song>): List<Song> {
        val overrides = com.music.bitchord.data.LikeState.overrides.value
        val seen = HashSet<String>(list.size * 2)
        val local = com.music.bitchord.data.LocalLikes.liked.value
        return LikedMusicCache.starred(list).filter { s ->
            val o = overrides[s.videoId]
            val mine = local.containsKey(s.videoId)
            (o == null || o == LikeStatus.LIKE || mine) &&
                // BitChord Audio: a song the one list of likes holds is never hidden by a name
                // the reviewer replaced (the replacement often has that same name).
                (mine || com.music.bitchord.data.library.LikeBook.holds(s.videoId) ||
                    !com.music.bitchord.data.library.LikesImport.hides(s)) &&
                seen.add(s.videoId)
        }.let(com.music.bitchord.data.catalog.ListedNames::uploads)
    }

    /** BitChord Audio: Liked Music as last worked out, and whose: on screen the moment its page opens. */
    @Volatile private var likedShown: Pair<String?, List<Song>>? = null

    /** [withLocalLikes], away from the screen's thread (thousands of rows, covers looked up), and kept. */
    private suspend fun likedMusicShown(profile: String?, songs: List<Song>): List<Song> =
        withContext(Dispatchers.Default) { withLocalLikes(songs) }.also { if (it.isNotEmpty()) likedShown = profile to it }

    @Volatile private var likedDownloadsTold = false

    /** BitChord Audio: downloads of Liked Music that are not in the list, once a run: un-liked since, or unknown to it. */
    private fun tellLikedDownloads(shown: List<Song>) {
        if (likedDownloadsTold) return
        likedDownloadsTold = true
        val record = Downloads.collections.value.values.firstOrNull { it.id in LikedMusicCache.IDS } ?: return
        val saved = Downloads.saved.value
        val ids = shown.mapTo(HashSet()) { it.videoId }
        val files = ids.mapNotNullTo(HashSet()) { saved[it] }
        val others = record.videoIds.filter { it in saved && it !in ids && saved[it] !in files }.distinctBy { saved[it] }
        val (gone, rest) = others.partition(LikedMusicCache::isUnliked)
        // Liked under another copy (your file for a YouTube song, a song for its video) is no like missing.
        val unknown = rest.filter { id ->
            Downloads.recordedSong(id)?.let { runCatching { com.music.bitchord.data.AlbumAppearances.likedCopy(it) }.getOrNull() } == null
        }
        com.music.bitchord.data.TrackLog.d(
            "BitChord",
            "liked music: ${shown.size} songs, ${ids.count { it !in saved }} without a download of their own id; " +
                "downloaded for it and no longer in it: ${gone.size} un-liked here, ${rest.size - unknown.size} liked as another copy, ${unknown.size} others" +
                unknown.take(40).joinToString(transform = { id -> Downloads.recordedSong(id)?.let { "'${it.title}' · ${it.artist} $id" } ?: id }, prefix = " (", postfix = ")").takeIf { unknown.isNotEmpty() }.orEmpty(),
        )
    }

    private var lyricsShownFor: String? = null
    private val lyricsUpgradedThisRun = java.util.Collections.synchronizedSet(HashSet<String>())
    /** BitChord Audio: songs given a full lyrics search this run — see the kept-lyrics shortcut. */
    private val lyricsSearchedThisRun = java.util.Collections.synchronizedSet(HashSet<String>())

    fun loadLyrics(
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
        album: String? = null,
        localUri: String? = null,
        localPath: String? = null,
    ) {
        // BitChord Audio: a source whose lyrics were flagged wrong for this song isn't asked.
        val flaggedLyrics = com.music.bitchord.data.lyrics.BadLyrics.flagged(videoId)
        val sources = if (AppSettings.syncedLyrics.value) {
            // BitChord Audio: every source the lyric search offers — the automatic
            // pick chooses among the same answers you see there (your order still
            // breaks ties), not only the sources ticked in Settings.
            com.music.bitchord.data.lyrics.LyricsSource.offered.filterTo(LinkedHashSet()) { it.name !in flaggedLyrics }
        } else {
            emptySet()
        }
        val key = lyricsLookupKey(
            videoId, sources, AppSettings.lyricsSourceOrder.value, AppSettings.prioritizeSyllableSync.value,
        ) + com.music.bitchord.data.lyrics.LyricAliases.version.value +
            // BitChord Audio: this song's saved and flagged lyrics, not the
            // global counters: the background keeper saves lyrics for other
            // songs every few seconds, and each save restarted — so never let
            // finish — the lookup of the song playing.
            "/" + com.music.bitchord.data.lyrics.EditedLyrics.savedAt(videoId) +
            "/" + flaggedLyrics.sorted().joinToString(",")
        if (lyricsFor == key) return
        // The duration lands a beat after the track, and a database match needs
        // it. Turned away here rather than inside the job below: claiming the
        // lookup first and giving it up asynchronously means the very re-trigger
        // that carries the duration can arrive while the claim still stands, be
        // dropped as a duplicate, and leave the track marked as being looked up
        // by nobody — which is what left a paused track loading for ever, since
        // pausing is when the duration is most likely to arrive a frame late.
        if (localUri == null && durationMs <= 0L &&
            !com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(videoId)
        ) return
        lyricsFor = key
        lyricsGeneration += 1
        val generation = lyricsGeneration
        currentLyricsRequest = LyricsRequest(videoId, title, artist, durationMs, album)
        selectedLyricsSource = null
        manualLyricsJobs.values.forEach(Job::cancel)
        manualLyricsJobs.clear()
        lyricsProviderResults.clear()
        _lyricsProviderStates.value =
            LyricsSource.entries.associateWith { LyricsProviderState.NOT_FETCHED }
        // BitChord Audio: the same song looked up again (its kept lyrics were just saved,
        // a name changed) keeps what is on screen until something else is decided —
        // blanking it first flashed the lyrics away and back.
        if (lyricsShownFor != videoId) {
            _lyrics.value = null
            _lyricsSource.value = null
        }
        lyricsShownFor = videoId
        lyricsJob?.cancel()
        if (sources.isEmpty()) {
            // Switched off, or every source unticked. Nothing to look up, and
            // nothing to say about it — the player drops the lyric strip
            // rather than reporting a track with no lyrics.
            _lyricsChecked.value = true
            return
        }
        _lyricsChecked.value = false
        lyricsJob = viewModelScope.launch {
            // BitChord Audio: lyrics you timed yourself come before everything.
            // BitChord Audio: lyrics the app kept earlier (not ones you picked or
            // timed) are shown at once, but a better version is still looked for.
            var keptAuto: List<com.music.bitchord.data.lyrics.LyricLine>? = null
            // BitChord Audio: playing your file of a liked song (or the other way round) — the
            // lyrics kept for the other copy count too, so an upgrade there shows here.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    com.music.bitchord.data.lyrics.LyricsKeeper.adoptTwin(
                        Song(videoId = videoId, title = title, artist = artist, thumbnailUrl = null, albumName = album,
                            durationText = (durationMs / 1000).takeIf { it > 0 }?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }),
                    )
                }
            }
            com.music.bitchord.data.lyrics.EditedLyrics.get(videoId)?.let { mine ->
                _lyrics.value = mine
                _lyricsSource.value = null
                _lyricsChecked.value = true
                val japanese = com.music.bitchord.data.lyrics.LyricsQuality.looksJapanese(mine)
                // BitChord Audio: kept word by word (and the song as sung, not a translation) is
                // final — no new search, no new check.
                val already = com.music.bitchord.data.lyrics.LyricsQuality.score(mine, japanese, durationMs) >=
                    com.music.bitchord.data.lyrics.LyricsQuality.WORD
                // BitChord Audio: lyrics you picked from the search are looked over too —
                // replaced only by word-by-word lyrics of the same song (and can be put back).
                if (!com.music.bitchord.data.lyrics.LyricsKeeper.mayUpgrade(videoId) || already || durationMs <= 0L) {
                    com.music.bitchord.data.TrackLog.d("BitChord", "lyrics for '$title': kept ones stay (" +
                        (if (already) "already word by word" else if (durationMs <= 0L) "no length yet" else if (com.music.bitchord.data.lyrics.EditedLyrics.isHandTimed(videoId)) "timed by you" else "picked by you") + ")")
                    // Asked again once the length is known, so the better version is still looked for.
                    if (durationMs <= 0L && !already) lyricsFor = null
                    return@launch
                }
                keptAuto = mine
                // BitChord Audio: already searched in full this run and what was kept is timed —
                // saving it brought the song back here; no second search. Untimed lyrics are
                // still searched again, in case timed ones turn up.
                if ((videoId in lyricsSearchedThisRun || com.music.bitchord.data.lyrics.LyricsKeeper.lookedAhead(videoId)) && mine.any { it.timeMs > 0 }) {
                    com.music.bitchord.data.TrackLog.d("BitChord", "lyrics for '$title': kept ones stay (searched already, timed)")
                    return@launch
                }
            }
            // BitChord Audio: kept and found lyrics are weighed on the same scale — the lines
            // alone. A search's own score carries bonuses (its source, the name it was found
            // under) that the kept copy can't, so found lyrics always "beat" the very same lines
            // kept: they were kept again, which restarted the lookup, which found them again —
            // every couple of seconds, flipping the screen between script and romaji.
            // BitChord Audio: one scale for every comparison here and in the background
            // (LyricsSearchAll.score), with the song judged Japanese by its names or by any
            // lyrics found for it — so an English version or a translation of a Japanese song
            // never outranks the lyrics as sung, and two places never swap them back and forth.
            val fullAnswers = java.util.Collections.synchronizedList(ArrayList<LyricsRepository.Result>())
            fun japaneseSong(): Boolean {
                val jp = com.music.bitchord.data.lyrics.LyricsQuality::looksJapanese
                return com.music.bitchord.data.lyrics.CrossScript.hasJapanese(title) ||
                    com.music.bitchord.data.lyrics.CrossScript.hasJapanese(artist) ||
                    com.music.bitchord.data.lyrics.CrossScript.hasJapanese(album.orEmpty()) ||
                    keptAuto?.let(jp) == true ||
                    lyricsProviderResults.values.any { jp(it.lines) } ||
                    synchronized(fullAnswers) { fullAnswers.any { jp(it.lines) } }
            }
            fun linesScore(lines: List<com.music.bitchord.data.lyrics.LyricLine>) =
                com.music.bitchord.data.lyrics.LyricsSearchAll.score(lines, durationMs, japaneseSong())
            // What is on screen, and how good: anything shown before the end only ever
            // replaces it with something strictly better — never back and forth.
            // Kept lyrics (the app's own choice) count as shown: something strictly better
            // replaces them as soon as it arrives, and the end never goes back.
            var shownScore = keptAuto?.let(::linesScore) ?: -1
            fun showIfBetter(lines: List<com.music.bitchord.data.lyrics.LyricLine>, source: LyricsSource?) {
                if (generation != lyricsGeneration || selectedLyricsSource != null) return
                if (keptAuto != null && videoId in lyricsUpgradedThisRun) return
                if (lines.none { it.timeMs > 0 } && keptAuto != null) return
                val sc = linesScore(lines)
                if (sc <= shownScore || lines == _lyrics.value) return
                shownScore = sc
                _lyrics.value = lines
                _lyricsSource.value = source
                _lyricsChecked.value = true
            }
            // BitChord Audio: your own lyrics files — beside the track, or in a
            // lyrics folder, found by any of the song's names (see
            // [SidecarLyrics]). First unless Settings says online goes first.
            // BitChord Audio: also by the romaji / Japanese spelling of the names.
            val lookupStarted = System.currentTimeMillis()
            com.music.bitchord.data.TrackLog.d("Lyrics", "lyrics: looking up '$title' · '$artist'")
            // BitChord Audio: where a lookup that never ends got stuck.
            var stage = "names"
            val watchdog = launch {
                kotlinx.coroutines.delay(30_000)
                if (!_lyricsChecked.value && lyricsGeneration == generation) {
                    com.music.bitchord.data.TrackLog.w("Lyrics", "lyrics for '$title' still looking after 30 s (at: $stage)")
                }
            }
            // BitChord Audio: "Unknown artist" is nobody's name — the file's, or yours.
            val lookupArtist = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.music.bitchord.data.lyrics.LyricNames.lookupArtist(videoId, title, artist) }.getOrDefault(artist)
            }
            // What a single provider is asked with from the sheet, until a
            // better spelling wins: the title as catalogues file it.
            currentLyricsRequest = LyricsRequest(
                videoId,
                com.music.bitchord.data.lyrics.LyricNames.cleanTitles(title).firstOrNull() ?: title,
                com.music.bitchord.data.lyrics.BilingualName.matching(
                    lookupArtist, com.music.bitchord.data.lyrics.LyricNames.cleanTitles(title).firstOrNull() ?: title,
                ),
                durationMs,
                album,
            )
            val spellings = runCatching {
                com.music.bitchord.data.lyrics.LyricNames.variants(title, lookupArtist, durationMs)
            }.getOrDefault(emptyList())
            val nameQueries = com.music.bitchord.data.lyrics.LyricAliases.queries(videoId, title, lookupArtist, spellings)
            suspend fun ownLyrics() = if (com.music.bitchord.data.lyrics.BadLyrics.OWN in flaggedLyrics) null else com.music.bitchord.data.lyrics.SidecarLyrics.forSong(
                getApplication(), videoId, localUri, localPath,
                titles = nameQueries.map { it.title }.distinct(),
                artists = nameQueries.map { it.artist }.distinct(),
            )
            val ownFirst = AppSettings.ownLyricsFirst.value && keptAuto == null
            stage = "your lyrics files"
            if (ownFirst) {
                ownLyrics()?.let { own ->
                    _lyrics.value = own
                    _lyricsSource.value = null
                    _lyricsChecked.value = true
                    return@launch
                }
            }
            // The file first, and without the duration gate below: a length is
            // only needed to *match* a track against a stranger's database, and
            // nothing is being matched here — these lyrics were written into
            // this exact file, for this exact recording.
            stage = "lyrics in the file"
            // Plain words from the file: shown at once, but they only stand in
            // until a source answers with timing. Most taggers store lyrics
            // untimed (an MP3's USLT nearly always is), and ending the lookup
            // on them would cost every such file the synced lyrics it got
            // before the file's own words were read at all.
            var embeddedPlain: List<LyricLine>? = null
            if (keptAuto == null && localUri != null && com.music.bitchord.data.lyrics.BadLyrics.OWN !in flaggedLyrics) {
                EmbeddedLyrics.forUri(getApplication(), localUri)?.let { embedded ->
                    _lyrics.value = embedded
                    // No source to name: what the file records is the lyrics,
                    // not which of the eight services they came from months ago.
                    _lyricsSource.value = null
                    _lyricsChecked.value = true
                    if (EmbeddedLyrics.isSynced(embedded)) return@launch
                    embeddedPlain = embedded
                }
            }
            if (durationMs <= 0L) {
                // Duration arrives a beat after the track does; wait for it.
                lyricsFor = null
                return@launch
            }
            // BitChord Audio: the names the listener gave the song come first,
            // then the shown one, then the file's own alternatives — see
            // [com.music.bitchord.data.lyrics.LyricAliases].
            // BitChord Audio: the best lyrics under any of the names — by quality
            // (word sync > line sync > none; a Japanese song's own romaji first),
            // not merely the first to answer. Shown as soon as something is found
            // and upgraded when something better comes in. See LyricsRepository.best.
            stage = "the lyrics services"
            // BitChord Audio: the manual search ("Search all") runs alongside, exactly as
            // it does by hand — same names, same sources — and the best of everything wins.
            // BitChord Audio: started only once the usual sources have answered without word-by-word
            // lyrics — not alongside them, which asked every source twice at each song.
            // BitChord Audio: with timed lyrics kept, only the sources that give words are asked.
            val timedKept = keptAuto?.any { it.timeMs > 0 } == true
            val withWords = com.music.bitchord.data.lyrics.LyricsSource.withWords
            val fullSearch = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                val asSong = Song(
                    videoId = videoId, title = title, artist = artist, thumbnailUrl = null, albumName = album,
                    durationText = (durationMs / 1000).let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
                )
                // Each answer is weighed as it arrives, not after the slowest source.
                runCatching {
                    com.music.bitchord.data.lyrics.LyricsSearchAll.answers(
                        asSong,
                        sources = if (timedKept) withWords else com.music.bitchord.data.lyrics.LyricsSource.offered,
                    ) { r ->
                        fullAnswers += r
                        viewModelScope.launch { showIfBetter(r.lines, r.source) }
                    }
                }.getOrDefault(emptyList())
            }
            val bestAuto = LyricsRepository.best(
                videoId = videoId,
                spellings = nameQueries.map { LyricsRepository.Spelling(it.title, it.artist) },
                durationMs = durationMs,
                album = album,
                sources = if (timedKept) sources.filterTo(LinkedHashSet()) { it in withWords } else sources,
                order = AppSettings.lyricsSourceOrder.value,
                onSourceStarted = { source -> providerStarted(generation, source) },
                onSourceResult = { source, result -> providerFinished(generation, source, result) },
                onBetter = { leader ->
                    // Kept lyrics stay on screen until the end decides; otherwise only better replaces.
                    viewModelScope.launch { showIfBetter(leader.result.lines, leader.result.source) }
                },
            )
            // BitChord Audio: not word by word yet — the manual search ("Search all") is run
            // as it is by hand, the same names and sources, and the best of everything is
            // taken: a word-by-word copy only the manual search turned up was being missed.
            var best = bestAuto
            val wordByWord = bestAuto != null && linesScore(bestAuto.result.lines) >= com.music.bitchord.data.lyrics.LyricsQuality.WORD
            if (wordByWord) {
                fullSearch.cancel()
                com.music.bitchord.data.TrackLog.d("BitChord", "lyrics for '$title': word by word from ${bestAuto?.result?.source?.label}; no full search")
            }
            if (generation == lyricsGeneration && !wordByWord) {
                stage = "the full search"
                val all = fullSearch.await()
                val manual = all.maxByOrNull { linesScore(it.lines) }
                com.music.bitchord.data.TrackLog.d("BitChord", "lyrics for '$title': full search gave ${all.size} answers" +
                    (manual?.let { " — best ${it.source.label} (score ${linesScore(it.lines)}, word by word: ${it.lines.any { l -> l.isWordSynced }})" } ?: ""))
                if (manual != null && (best == null || linesScore(manual.lines) > linesScore(best.result.lines))) {
                    best = LyricsRepository.Best(manual, LyricsRepository.Spelling(title, artist), linesScore(manual.lines))
                    com.music.bitchord.data.TrackLog.d("BitChord", "lyrics for '$title': the full search found better — ${manual.source.label}")
                    showIfBetter(manual.lines, manual.source)
                }
                // Offered in the lyrics menu like the rest.
                all.groupBy { it.source }.forEach { (source, results) ->
                    val top = results.maxByOrNull { linesScore(it.lines) } ?: return@forEach
                    if (lyricsProviderResults[source] == null) providerFinished(generation, source, top)
                }
            }
            // A lazy search never started would hold this lookup open.
            fullSearch.cancel()
            val found: LyricsRepository.Result? = best?.result
            best?.let { currentLyricsRequest = LyricsRequest(videoId, it.spelling.title, it.spelling.artist, durationMs, album) }
            com.music.bitchord.data.TrackLog.d(
                "BitChord",
                "lyrics for '$title': " + (best?.let { "${it.result.source.label} under '${it.spelling.title}' · '${it.spelling.artist}' (score ${it.score})" } ?: "none") +
                    " · in ${System.currentTimeMillis() - lookupStarted}ms" +
                    " · asked as ${com.music.bitchord.data.lyrics.BilingualName.expand(nameQueries.map { LyricsRepository.Spelling(it.title, it.artist) }).take(4).joinToString { "'${it.title}' · '${it.artist}'" }}" +
                    com.music.bitchord.data.lyrics.LyricsHealth.failures().takeIf { it.isNotEmpty() }?.let { " · failing: ${it.joinToString()}" }.orEmpty(),
            )
            lyricsSearchedThisRun += videoId
            if (keptAuto != null) {
                // Only a strictly better version replaces what was kept.
                // Anything not the app's own last choice (a pick, or kept before
                // that was told apart) gives way only to word-by-word lyrics of the same song.
                // Only the app's own choice gets here (mayUpgrade): your picks are final.
                val keptScore = linesScore(keptAuto!!)
                val pickedByYou = !com.music.bitchord.data.lyrics.LyricsKeeper.mayUpgrade(videoId)
                val sameSong = best != null && sameLyrics(best.result.lines, keptAuto!!)
                val wordByWord = best != null && best.result.lines.any { it.isWordSynced }
                if (best != null && !pickedByYou && videoId !in lyricsUpgradedThisRun &&
                    best.result.lines.map { it.text } != keptAuto!!.map { it.text } &&
                    linesScore(best.result.lines) > keptScore && selectedLyricsSource == null
                ) {
                    // Once per song per run: an upgrade saves, the save looks the song up again,
                    // and that second look must never undo or redo it.
                    lyricsUpgradedThisRun += videoId
                    _lyrics.value = best.result.lines
                    _lyricsSource.value = best.result.source
                    com.music.bitchord.data.lyrics.LyricsKeeper.keep(
                        Song(videoId = videoId, title = title, artist = artist, thumbnailUrl = null, albumName = album),
                        best.result.lines,
                        upgrade = true,
                    )
                    com.music.bitchord.data.TrackLog.d("BitChord", "lyrics for '$title' upgraded (score $keptScore → ${linesScore(best.result.lines)})")
                } else if (selectedLyricsSource == null && _lyrics.value == null) {
                    _lyrics.value = keptAuto
                    _lyricsSource.value = null
                    if (best != null) {
                        com.music.bitchord.data.TrackLog.d(
                            "BitChord",
                            "lyrics for '$title': the kept ones stay (kept ${keptScore}, ${best.result.source.label} ${linesScore(best.result.lines)}" +
                                ", picked by you: $pickedByYou, same song: $sameSong, word by word: $wordByWord)",
                        )
                    }
                }
                _lyricsChecked.value = true
                return@launch
            }
            // The file's own words beat a stranger's untimed copy; only timing,
            // or a provider the listener picked by hand, displaces them.
            val selected = selectedLyricsSource?.let(lyricsProviderResults::get)
                ?: found?.takeIf { embeddedPlain == null || EmbeddedLyrics.isSynced(it.lines) }
            if (selected == null && !ownFirst) {
                // Online found nothing: your own files are the fallback.
                ownLyrics()?.let { own ->
                    _lyrics.value = own
                    _lyricsSource.value = null
                    _lyricsChecked.value = true
                    return@launch
                }
            }
            if (selected == null && embeddedPlain != null) {
                _lyrics.value = embeddedPlain
                _lyricsSource.value = null
            } else if (_lyrics.value != selected?.lines) {
                _lyrics.value = selected?.lines
                _lyricsSource.value = selected?.source
            }
            _lyricsChecked.value = true
            // BitChord Audio: found once, kept — not looked up again.
            selected?.let { r ->
                com.music.bitchord.data.lyrics.LyricsKeeper.keep(
                    Song(videoId = videoId, title = title, artist = artist, thumbnailUrl = null, albumName = album),
                    r.lines,
                )
            }
        }
    }

    /**
     * Selects a provider from the player drawer. Completed hits are applied
     * from memory; misses are inert; only an untouched provider goes online.
     */
    fun selectLyricsProvider(source: LyricsSource) {
        val request = currentLyricsRequest ?: return
        when (_lyricsProviderStates.value[source]) {
            LyricsProviderState.FOUND -> {
                selectedLyricsSource = source
                lyricsProviderResults[source]?.let { r ->
                    showLyricsResult(r)
                    // BitChord Audio: your pick is the one kept for the song.
                    com.music.bitchord.data.lyrics.LyricsKeeper.keep(
                        Song(videoId = request.videoId, title = request.title, artist = request.artist, thumbnailUrl = null, albumName = request.album),
                        r.lines,
                        picked = true,
                    )
                }
            }
            LyricsProviderState.FETCHING -> {
                // Apply it as soon as the already-running automatic attempt completes.
                selectedLyricsSource = source
            }
            LyricsProviderState.NOT_FETCHED, null -> {
                selectedLyricsSource = source
                fetchLyricsProvider(request, lyricsGeneration, source)
            }
            LyricsProviderState.NOT_FOUND -> Unit
        }
    }

    private fun fetchLyricsProvider(
        request: LyricsRequest,
        generation: Long,
        source: LyricsSource,
    ) {
        if (manualLyricsJobs[source]?.isActive == true) return
        manualLyricsJobs[source] = viewModelScope.launch {
            LyricsRepository.lyrics(
                videoId = request.videoId,
                title = request.title,
                artist = request.artist,
                durationMs = request.durationMs,
                album = request.album,
                sources = setOf(source),
                order = listOf(source),
                prioritizeSyllableSync = false,
                onSourceStarted = { provider -> providerStarted(generation, provider) },
                onSourceResult = { provider, result ->
                    providerFinished(generation, provider, result)
                },
                onSourceCancelled = { provider -> providerCancelled(generation, provider) },
            )
        }
    }

    /**
     * BitChord Audio: whether two sets of lyrics are the same song's — most of
     * the letter pairs of one found in the other (spacing, punctuation and
     * case ignored), so a different song under the same name isn't taken.
     */
    private fun sameLyrics(a: List<com.music.bitchord.data.lyrics.LyricLine>, b: List<com.music.bitchord.data.lyrics.LyricLine>): Boolean {
        // BitChord Audio: Chinese-sourced copies of Japanese lyrics (KuGou, NetEase) write some
        // kanji in their simplified forms (梦 for 夢, 远 for 遠) and break lines elsewhere; both
        // sides are brought to traditional forms first, so the same song is still the same song
        // and its word-by-word copy can replace the line-synced one.
        val toTraditional = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            runCatching { android.icu.text.Transliterator.getInstance("Hans-Hant") }.getOrNull()
        } else {
            null
        }
        fun pairs(lines: List<com.music.bitchord.data.lyrics.LyricLine>): Set<String> {
            val raw = lines.joinToString("") { it.text }
            val t = (toTraditional?.transliterate(raw) ?: raw).lowercase().filter { it.isLetterOrDigit() }
            return (0 until (t.length - 1).coerceAtLeast(0)).map { t.substring(it, it + 2) }.toSet()
        }
        val x = pairs(a)
        val y = pairs(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x.count { it in y }.toDouble() / minOf(x.size, y.size) >= 0.6
    }

    private fun providerStarted(generation: Long, source: LyricsSource) {
        if (generation != lyricsGeneration) return
        _lyricsProviderStates.update { it + (source to LyricsProviderState.FETCHING) }
    }

    private fun providerFinished(
        generation: Long,
        source: LyricsSource,
        result: LyricsRepository.Result?,
    ) {
        if (generation != lyricsGeneration) return
        if (result == null) {
            _lyricsProviderStates.update { it + (source to LyricsProviderState.NOT_FOUND) }
            return
        }
        lyricsProviderResults[source] = result
        _lyricsProviderStates.update { it + (source to LyricsProviderState.FOUND) }
        if (selectedLyricsSource == source) showLyricsResult(result)
    }

    private fun providerCancelled(generation: Long, source: LyricsSource) {
        if (generation != lyricsGeneration) return
        _lyricsProviderStates.update { states ->
            if (states[source] == LyricsProviderState.FETCHING) {
                states + (source to LyricsProviderState.NOT_FETCHED)
            } else {
                states
            }
        }
        // A tap may have selected a provider while the priority race was still
        // using it. If that race then cancels the loser, honour the tap with a
        // dedicated request instead of leaving the row stuck at "Fetching".
        if (selectedLyricsSource == source) {
            currentLyricsRequest?.let { fetchLyricsProvider(it, generation, source) }
        }
    }

    private fun showLyricsResult(result: LyricsRepository.Result) {
        _lyrics.value = result.lines
        _lyricsSource.value = result.source
        _lyricsChecked.value = true
    }

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()

    /**
     * The channels this login can act as. Empty until the picker asks for
     * them — it is one more request per sign-in and nothing else on the
     * settings page needs the answer.
     */
    private val _channels = MutableStateFlow<List<AccountChannel>>(emptyList())
    val channels: StateFlow<List<AccountChannel>> = _channels.asStateFlow()

    private val _channelsLoading = MutableStateFlow(false)
    val channelsLoading: StateFlow<Boolean> = _channelsLoading.asStateFlow()

    /**
     * The chosen channel's [AccountChannel.key], or null while the app is
     * acting as whichever channel YouTube Music serves by default.
     */
    private val _selectedChannelKey = MutableStateFlow(
        authStore.activeSession?.activeProfileId ?: authStore.channelPageId ?: authStore.channelDataSyncId,
    )
    val selectedChannelKey: StateFlow<String?> = _selectedChannelKey.asStateFlow()

    private val _selectedChannelName = MutableStateFlow(
        authStore.activeSession?.profiles?.firstOrNull { it.profileId == authStore.activeProfileId }?.name
            ?: authStore.channelName,
    )
    val selectedChannelName: StateFlow<String?> = _selectedChannelName.asStateFlow()

    /** Source of truth for Google sessions and their YouTube identities. */
    private val _googleAccounts = MutableStateFlow(authStore.sessions)
    val googleAccounts: StateFlow<List<GoogleAccountSession>> = _googleAccounts.asStateFlow()
    private val _activeAccountId = MutableStateFlow(authStore.activeSession?.accountId)
    val activeAccountId: StateFlow<String?> = _activeAccountId.asStateFlow()
    private val _activeProfileId = MutableStateFlow(authStore.activeProfileId)
    val activeProfileId: StateFlow<String?> = _activeProfileId.asStateFlow()

    private val _history = MutableStateFlow<UiState<List<Song>>>(UiState.Loading)
    val history: StateFlow<UiState<List<Song>>> = combine(_history, com.music.bitchord.data.catalog.ListedNames.version) { state, _ ->
        if (state is UiState.Success) UiState.Success(com.music.bitchord.data.catalog.ListedNames.songs(state.data)) else state
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, _history.value)

    /** BitChord Audio: the uploads on Home and in the history get their songs' names, looked up behind them. */
    private fun nameUploads() {
        viewModelScope.launch {
            _home.collect { state ->
                val shelves = (state as? UiState.Success)?.data ?: return@collect
                com.music.bitchord.data.catalog.ListedNames.lookUp(
                    shelves.flatMap { s -> s.items.filter { it.isVideo || s.title == YtMusicRepository.RECENT_TITLE }.mapNotNull { it.videoId } },
                )
            }
        }
        viewModelScope.launch {
            _history.collect { state ->
                (state as? UiState.Success)?.data?.take(100)?.map { it.videoId }?.let(com.music.bitchord.data.catalog.ListedNames::lookUp)
            }
        }
    }

    private val _library = MutableStateFlow<UiState<LibraryPage>>(UiState.Loading)
    val library: StateFlow<UiState<LibraryPage>> = _library.asStateFlow()

    /** In-memory cache is partitioned by account and profile; it is never shared. */
    private data class ListenerSnapshot(
        val account: Account?, val library: UiState<LibraryPage>,
        val history: UiState<List<Song>>, val playlists: List<UserPlaylist>,
        val owned: Map<String, Boolean>,
    )
    private val listenerCache = mutableMapOf<String, ListenerSnapshot>()

    /**
     * Album / artist / playlist pages, as a stack — opening an artist from an
     * album page and pressing back returns to the album, not to search.
     */
    private val _detailStack = MutableStateFlow<List<DetailPage>>(emptyList())
    val detailStack: StateFlow<List<DetailPage>> = _detailStack.asStateFlow()

    /**
     * The app's back stack: the routes pushed over the tabs, interleaved with
     * [detailStack]. Held here so it survives a configuration change along
     * with the release pages it is ordered against.
     */
    val navigator = AppNavigator(
        detailDepth = { _detailStack.value.size },
        popDetail = ::closeDetail,
        clearDetails = ::clearDetail,
    )

    /** UI-side continuation fetches that can be handed to the playback service. */
    private val fillInJobs = mutableMapOf<String, Job>()

    private val _releaseLibrary = MutableStateFlow<Map<String, LibraryState>>(emptyMap())

    /**
     * Library state of releases that are only a card on some page — the artist
     * page's top release — keyed by browse id. They have no page of their own on
     * the stack to carry it, so it is read off the release and kept here.
     */
    val releaseLibrary: StateFlow<Map<String, LibraryState>> = _releaseLibrary.asStateFlow()

    /** Reads whether the release [browseId] is saved, once; a no-op if already known. */
    fun loadReleaseLibrary(browseId: String) {
        if (browseId in _releaseLibrary.value) return
        viewModelScope.launch {
            YtMusicRepository.releaseLibraryState(browseId).getOrNull()?.let { state ->
                _releaseLibrary.value += (browseId to state)
            }
        }
    }

    /** Saves the release [browseId] to the library or takes it out, as [toggleLibrary] does for a page. */
    fun toggleReleaseLibrary(browseId: String) {
        if (!requireSignIn()) return
        viewModelScope.launch {
            val current = _releaseLibrary.value[browseId]
                ?: YtMusicRepository.releaseLibraryState(browseId).getOrNull()
                ?: return@launch
            val target = !current.saved
            _releaseLibrary.value += (browseId to current.copy(saved = target))
            if (YtMusicRepository.setSaved(current.playlistId, target).isSuccess) {
                libraryStale = true
            } else {
                _releaseLibrary.value += (browseId to current)
            }
        }
    }


    /** Set once per launch if GitHub has a release newer than this build. */
    val updateAvailable: StateFlow<AppUpdateChecker.UpdateInfo?> = AppUpdateChecker.available

    // ---- Ratings, library and playlists -------------------------------------

    /**
     * Ratings this session has set, which win over whatever the library feed
     * last said.
     *
     * Kept apart from the library rather than folded into it because the two
     * answer different questions: Liked Music is what YouTube knew when the
     * page was fetched, and this is what the user has done since. Layering
     * them ([likeStatuses]) means a tap shows immediately without the library
     * having to be re-fetched, and a later refresh can't undo it.
     */
    /** Every rating known for this account: the library's, then this session's. */
    val likeStatuses: StateFlow<Map<String, LikeStatus>> =
        combine(
            _library,
            LikeState.overrides,
            com.music.bitchord.data.LocalLikes.links,
            com.music.bitchord.data.LocalLikes.liked,
            com.music.bitchord.data.LikedMusicCache.likedIds,
        ) { library, overrides, links, localLiked, cachedLiked ->
            // BitChord Audio: the whole saved Liked Music, not only its first page.
            val libLiked = (library as? UiState.Success)?.data?.likedSongs
            val known = HashMap<String, LikeStatus>((cachedLiked.size + (libLiked?.size ?: 0) + overrides.size) * 2)
            for (id in cachedLiked) known[id] = LikeStatus.LIKE
            if (libLiked != null) {
                for (s in libLiked) known[s.videoId] = LikeStatus.LIKE
            }
            known.putAll(overrides)
            // BitChord Audio: your file shows the heart of the YouTube song it
            // plays for, and songs only you have show their own.
            // (BitChord Audio: or the song liked only here it is linked to.)
            val out = HashMap<String, LikeStatus>((known.size + links.size + localLiked.size) * 2)
            for ((file, yt) in links) {
                val status = known[yt] ?: if (yt in localLiked) LikeStatus.LIKE else null
                if (status != null) out[file] = status
            }
            for (id in localLiked.keys) out[id] = LikeStatus.LIKE
            out.putAll(known)
            out as Map<String, LikeStatus>
        }.flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    fun likeStatusOf(videoId: String): LikeStatus =
        likeStatuses.value[videoId] ?: LikeStatus.INDIFFERENT

    /**
     * Sets (or clears) the thumbs rating on [videoId].
     *
     * Written to the screen first and rolled back if YouTube refuses. A rating
     * is a one-tap, low-stakes action taken while a song is playing; waiting
     * on a round trip before the heart fills reads as the tap not having
     * registered, and people tap again.
     */
    private val KARAOKE_TITLE = Regex("""(?i)カラオケ|\bkaraoke\b|\boff[\s-]?vocal\b|オフ・?ボーカル|オリジナル・?カラオケ""")
    @Volatile private var karaokeSweep: kotlinx.coroutines.Job? = null

    /**
     * BitChord Audio: takes the karaoke versions (カラオケ, Karaoke, Off Vocal) out of your
     * liked songs, once — later likes of one are yours to keep.
     */
    private fun dropKaraokeLikes() {
        if (karaokeSweep?.isActive == true) return
        val prefs = getApplication<android.app.Application>().getSharedPreferences("bitchord_cleanup", android.content.Context.MODE_PRIVATE)
        if (prefs.getBoolean("karaoke_likes_v1", false)) return
        karaokeSweep = viewModelScope.launch {
            kotlinx.coroutines.delay(30_000)
            val liked = LikedMusicCache.likedSongs.value
            if (liked.size < 50) return@launch // not loaded yet: next time
            val karaoke = liked.filter { KARAOKE_TITLE.containsMatchIn(it.title) }
            com.music.bitchord.data.TrackLog.d("BitChord", "cleanup: ${karaoke.size} karaoke versions in your likes")
            for (s in karaoke) {
                com.music.bitchord.data.TrackLog.d("BitChord", "cleanup: un-liking karaoke '${s.title}' by ${s.artist}")
                setLike(s.videoId, LikeStatus.INDIFFERENT)
                kotlinx.coroutines.delay(1_500)
            }
            prefs.edit().putBoolean("karaoke_likes_v1", true).apply()
        }
    }

    fun setLike(videoId: String, status: LikeStatus, shown: LikeStatus? = null) = setLike(videoId, status, shown, itself = false)

    /** [itself]: on [videoId] and no other — the song a star's heart was found to be ([com.music.bitchord.data.LocalLikes.heartOf]). */
    private fun setLike(videoId: String, status: LikeStatus, shown: LikeStatus?, itself: Boolean) {
        val local = com.music.bitchord.data.LocalLikes
        // Capture metadata and current status before markUnliked drops this song from LikedMusicCache:
        // downstream artist checks and BitChordLikes need the song's title/artist even if never played,
        // and previous must not race with LikedMusicCache.likedIds updating.
        val wasInLikedCache = videoId in LikedMusicCache.likedIds.value
        val targetSong = LikedMusicCache.songOf(videoId) ?: local.known(videoId)
        targetSong?.let(local::saw)
        // BitChord Audio: another copy of a liked song (your file, another upload) — the heart is
        // the liked one's, the very one the star goes by. Never from a song that is itself in
        // Liked Music: un-liking it would leave it liked and take the other away.
        val heart = if (itself || (status != LikeStatus.LIKE && wasInLikedCache)) null else local.heartOf(videoId, targetSong)
        // Asked before the book is told: the stars read it.
        val previous = shown ?: likeStatusOf(videoId)
        val heartLiked = heart != null && local.hasLike(heart)
        com.music.bitchord.data.library.LikeBook.tap(videoId, targetSong, status == LikeStatus.LIKE)
        if (status == LikeStatus.LIKE) {
            // Whatever kept a copy of it un-liked no longer does.
            (local.heartCopiesOf(videoId) + runCatching { com.music.bitchord.data.library.LibraryLinks.membersOf(videoId, targetSong) }.getOrDefault(emptySet()).filter(LikedMusicCache::wasUnliked))
                .forEach(LikedMusicCache::clearUnliked)
            com.music.bitchord.data.TrackLog.d("BitChord", "like: liked $videoId" + if (heart != null) " — its heart is $heart's" else "")
        } else {
            unlikeCopies(videoId, targetSong, status)
        }
        // A like goes to another copy only when that one is liked already; else to this one.
        if (heart != null && (status != LikeStatus.LIKE || heartLiked)) {
            LikeState.set(videoId, status)
            com.music.bitchord.data.library.LikeBook.link(heart, videoId)
            setLike(heart, status, previous, itself = true)
            return
        }
        // BitChord Audio: a song that isn't YouTube's (your pCloud file, a
        // JioSaavn copy) is liked on YouTube when it's there — so Liked Music
        // stays the one list — and here, on the device, when it isn't.
        if (!local.isYouTubeId(videoId)) {
            setLikeOfOwn(videoId, status, previous, heart?.takeIf(local::isYouTubeId))
            return
        }
        if (!requireSignIn()) return
        if (previous == status) return
        LikeState.set(videoId, status)
        viewModelScope.launch {
            YtMusicRepository.rate(videoId, status).fold(
                onSuccess = {
                    // Liked Music is now out of date either way.
                    libraryStale = true
                    // BitChord Audio: shared with the Mac through BitChord Likes (likes/phone-<model>.jsonl).
                    if (!com.music.bitchord.data.library.LikeBook.leads && (status == LikeStatus.LIKE || previous == LikeStatus.LIKE)) {
                        val song = targetSong
                            ?: local.seenSong(videoId)
                            ?: com.music.bitchord.data.model.Song(videoId, "", "", null)
                        com.music.bitchord.data.library.BitChordLikes.record(song, status == LikeStatus.LIKE)
                    }
                    // BitChord Audio: checked against Liked Music itself, and shown there at once.
                    verifyLike(videoId, status)
                    if (status != LikeStatus.LIKE) dropFromLikedLists(videoId)
                    // Clearing the heart means forgetting the song, not
                    // demoting it — see [forgetFromLibrary].
                    val unliked = previous == LikeStatus.LIKE &&
                        status == LikeStatus.INDIFFERENT
                    if (unliked) forgetFromLibrary(videoId)
                },
                onFailure = {
                    // BitChord Audio: kept here all the same; YouTube is told when it can be.
                    if (!com.music.bitchord.data.library.LikeBook.leads || status == LikeStatus.DISLIKE) LikeState.set(videoId, previous)
                },
            )
        }
    }

    /**
     * BitChord Audio: an un-like takes the song out everywhere it is liked, and it stays out (see
     * [LikedMusicCache.alive]): taken out of only the copy playing, the others brought it back.
     * Its copies are your files and likes here of it, its twins in Liked Music ([likedTwinsOf]:
     * the video a song stands in for), and every id the song links give the recording — never a
     * cover, another version, or a YouTube song only tied to it by a link kept here.
     */
    private fun unlikeCopies(videoId: String, song: Song?, status: LikeStatus) {
        val local = com.music.bitchord.data.LocalLikes
        val book = com.music.bitchord.data.library.LikeBook
        val linked = runCatching { com.music.bitchord.data.library.LibraryLinks.membersOf(videoId, song) }.getOrDefault(emptySet())
            .filterNot(com.music.bitchord.data.library.LibraryLinks::isReference)
        val told = local.heartCopiesOf(videoId).filterTo(LinkedHashSet()) { !local.isYouTubeId(it) && !com.music.bitchord.data.library.LibraryLinks.isReference(it) }
        told += likedTwinsOf(videoId)
        val copies = told + linked - videoId
        com.music.bitchord.data.TrackLog.d("BitChord", "like: un-liked $videoId" + if (copies.isEmpty()) "" else " and its copies: ${copies.joinToString()}")
        val onYouTube = copies.filter { local.isYouTubeId(it) && it in LikedMusicCache.likedIds.value }
        LikedMusicCache.markUnliked(copies + videoId)
        for (id in copies) {
            // The recording's own ids go with the tap itself.
            if (id !in linked) book.tap(id, null, false)
            local.liked.value[id]?.let { local.setLocal(it, false) }
            LikeState.set(id, status)
            dropFromLikedLists(id)
        }
        if (onYouTube.isNotEmpty()) viewModelScope.launch {
            for (id in onYouTube) {
                YtMusicRepository.rate(id, LikeStatus.INDIFFERENT)
                kotlinx.coroutines.delay(4_000)
            }
        }
    }

    /**
     * Takes an un-liked track out of the library as well, and reports whether
     * it did.
     *
     * Liking and saving are two independent flags on YouTube's side, and
     * clearing only the first leaves the song saved — still feeding the
     * Library tab's Artists shelf, still in the library feeds, with nowhere
     * left in this app to reach it and finish the job. Clearing the heart
     * reads as "forget this song", so it clears both.
     *
     * The token is fetched here rather than taken from [songMenu] because the
     * heart in the player never opens a menu, so there is often nothing
     * cached to take. One extra request, on an action nobody performs in bulk.
     * A song that was never saved has no removal token and this is a no-op.
     */
    private suspend fun forgetFromLibrary(videoId: String): Boolean {
        val menu = YtMusicRepository.songMenu(videoId).getOrNull() ?: return false
        val token = menu.removeFromLibraryToken?.takeIf { menu.inLibrary } ?: return false
        if (YtMusicRepository.setLibraryStatus(token).isFailure) return false
        // The menu may be the one on screen; don't leave it offering a
        // removal that has already happened.
        _songMenu.value = _songMenu.value?.copy(inLibrary = false)
        return true
    }

    /**
     * Takes an un-liked track out of the lists that exist *because* it was
     * liked — the Library tab's Liked Music section, and the Liked Music page
     * itself if it happens to be open.
     *
     * Marking the library stale isn't enough on its own: that only acts when
     * the tab is next opened, and un-liking is nearly always done from inside
     * one of these two lists, looking straight at the row. Leaving it there
     * reads as the tap not having worked — the menu says "Like" again while
     * the song sits in Liked Music.
     *
     * Only ever removes. A track liked from somewhere else doesn't get spliced
     * into a list that YouTube orders for itself; the next fetch places it.
     */
    /** Liked Music's other ids for the song [videoId] is (see [setLike]). */
    private fun likedTwinsOf(videoId: String): Set<String> {
        val liked = LikedMusicCache.likedSongs.value
        val versions = com.music.bitchord.data.SongVersions
        val out = HashSet<String>()
        // The conversion's other half, whichever way round.
        versions.originalOf(videoId)?.videoId?.let { out += it }
        versions.conversionOf(videoId)?.takeIf { it.startsWith("song:") }?.let { out += it.removePrefix("song:") }
        val me = liked.firstOrNull { it.videoId == videoId }
            ?: com.music.bitchord.data.LocalLikes.liked.value[videoId]
            ?: runCatching { com.music.bitchord.download.Downloads.savedMetadataSongs().firstOrNull { it.videoId == videoId } }.getOrNull()
            ?: com.music.bitchord.data.LocalLikes.seenSong(videoId)
        if (me != null) {
            val keys = com.music.bitchord.data.sources.OwnFileMatcher.allKeys(me.title)
            liked.filter { t ->
                t.videoId != videoId &&
                    (t.isVideo || me.isVideo || versions.looksLikeVideo(t) || versions.looksLikeVideo(me)) &&
                    com.music.bitchord.data.sources.OwnFileMatcher.allKeys(t.title).any { it in keys } &&
                    com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(me.artist, t.artist)
            }.forEach { out += it.videoId }
        }
        return out.filter { it in LikedMusicCache.likedIds.value }.toSet()
    }

    private fun dropFromLikedLists(videoId: String) {
        LikedMusicCache.remove(_activeProfileId.value, videoId)
        val library = (_library.value as? UiState.Success)?.data
        if (library != null && library.likedSongs.any { it.videoId == videoId }) {
            _library.value = UiState.Success(
                library.copy(likedSongs = library.likedSongs.filterNot { it.videoId == videoId }),
            )
        }
        _detailStack.value = _detailStack.value.map { page ->
            val songs = (page.songs as? UiState.Success)?.data
            if (page.browseId != YtMusicRepository.LIKED_MUSIC || songs == null) {
                page
            } else {
                page.copy(songs = UiState.Success(songs.filterNot { it.videoId == videoId }))
            }
        }
    }

    /** [tied]: the YouTube song the links tie it to, liked only once YouTube says it is this one. */
    private fun setLikeOfOwn(id: String, status: LikeStatus, shown: LikeStatus?, tied: String?) {
        val local = com.music.bitchord.data.LocalLikes
        // Liked here (YouTube hasn't it): un-liked here, and gone from Liked Music.
        if (status != LikeStatus.LIKE && id in local.liked.value) {
            LikeState.set(id, status)
            local.liked.value[id]?.let { local.setLocal(it, false) }
            dropFromLikedLists(id)
            return
        }
        val song = local.known(id) ?: return
        LikeState.set(id, status)
        viewModelScope.launch {
            val yt = if (_signedIn.value) runCatching { tied?.let { local.likeableOnYouTube(song, it) } ?: local.findOnYouTube(song) }.getOrNull() else null
            if (yt != null) {
                local.link(song, yt)
                com.music.bitchord.data.library.LikeBook.link(yt.videoId, id)
                setLike(yt.videoId, status, shown, itself = true)
            } else {
                local.setLocal(song, status == LikeStatus.LIKE)
                if (status != LikeStatus.LIKE) dropFromLikedLists(id)
                libraryStale = true
            }
        }
    }

    /**
     * BitChord Audio: un-likes exactly these songs (the Liked Music cleaner) —
     * each one itself, not the liked song it may stand in for, so a duplicate
     * goes and the copy you keep stays. One every half second; [onProgress]
     * says how many are done. Returns how many YouTube accepted.
     */
    suspend fun unlikeExactly(ids: List<String>, onProgress: (Int) -> Unit = {}): Int {
        var done = 0
        var ok = 0
        for (id in ids) {
            if (com.music.bitchord.data.LocalLikes.isYouTubeId(id)) {
                LikeState.set(id, LikeStatus.INDIFFERENT)
                if (YtMusicRepository.rate(id, LikeStatus.INDIFFERENT).isSuccess) {
                    ok++
                    com.music.bitchord.data.library.LikeBook.dropCopy(id)
                    dropFromLikedLists(id)
                    runCatching { forgetFromLibrary(id) }
                } else {
                    LikeState.set(id, LikeStatus.LIKE)
                }
            } else {
                com.music.bitchord.data.LocalLikes.liked.value[id]?.let { com.music.bitchord.data.LocalLikes.setLocal(it, false) }
                LikeState.set(id, LikeStatus.INDIFFERENT)
                com.music.bitchord.data.library.LikeBook.dropCopy(id)
                dropFromLikedLists(id)
                ok++
            }
            done++
            onProgress(done)
            kotlinx.coroutines.delay(500)
        }
        libraryStale = true
        return ok
    }

    /**
     * BitChord Audio: a liked music video swapped for its song version — the
     * song liked, the video un-liked, in the video's place in Liked Music. See
     * [com.music.bitchord.data.SongVersions]. Returns the song version, or null
     * when there is none (or YouTube refused).
     */
    private suspend fun swapLikeForSong(video: Song): Song? {
        if (!com.music.bitchord.data.LocalLikes.isYouTubeId(video.videoId)) return null
        // YouTube's own pairing; else its song by the name the video has (corrected by you or not).
        val song = runCatching { YtMusicRepository.resolveAudio(video.copy(isVideo = true)) }.getOrNull()
            ?.takeIf { it.videoId != video.videoId && !it.isVideo }
            ?: runCatching {
                com.music.bitchord.data.LocalLikes.findOnYouTube((com.music.bitchord.data.edits.MetadataEdits.applied(video) ?: video).copy(isVideo = true))
            }.getOrNull()
            ?: return null
        return swapLike(video, song)
    }

    /** BitChord Audio: [song] liked in [video]'s place (the like moved, its spot in Liked Music kept). */
    private suspend fun swapLike(video: Song, song: Song): Song? {
        if (song.videoId == video.videoId) return null
        // A song you un-liked is never liked again on its own.
        if (LikedMusicCache.isUnliked(song.videoId)) return null
        if (YtMusicRepository.rate(song.videoId, LikeStatus.LIKE).isFailure) return null
        LikeState.set(song.videoId, LikeStatus.LIKE)
        com.music.bitchord.data.library.LikeBook.move(video.videoId, song, refused = true)
        if (YtMusicRepository.rate(video.videoId, LikeStatus.INDIFFERENT).isSuccess) {
            LikeState.set(video.videoId, LikeStatus.INDIFFERENT)
        }
        android.util.Log.i("BitChord", "song version: liked '${song.title}' (${song.videoId}) in place of the video '${video.title}' (${video.videoId})")
        // BitChord Audio: playing now — it becomes the version you chose, title and heart included.
        withContext(Dispatchers.Main) { onLikeMoved?.invoke(video, song) }
        // In the video's place, wherever Liked Music is shown or kept.
        fun swapIn(list: List<Song>): List<Song> {
            val at = list.indexOfFirst { it.videoId == video.videoId }
            val without = list.filterNot { it.videoId == song.videoId }
            if (at < 0) return list
            return without.map { if (it.videoId == video.videoId) song else it }
        }
        val profile = _activeProfileId.value
        // Where the video was, for when YouTube's order (new like on top) comes back.
        // Off the main thread: 4,000 songs read and written every few seconds froze taps.
        withContext(Dispatchers.Default) {
            LikedMusicCache.load(profile)?.songs?.let { list ->
                val at = list.indexOfFirst { it.videoId == video.videoId }
                // The next few likes after it: when one is un-liked later, the next one still holds the place.
                if (at >= 0) LikedMusicCache.place(song.videoId, com.music.bitchord.data.LikePlaces.above(list, at + 1, song.videoId))
                LikedMusicCache.save(profile, swapIn(list))
            }
        }
        (_library.value as? UiState.Success)?.data?.let { library ->
            _library.value = UiState.Success(library.copy(likedSongs = swapIn(library.likedSongs)))
        }
        _detailStack.value = _detailStack.value.map { page ->
            val songs = (page.songs as? UiState.Success)?.data
            if (page.browseId !in LikedMusicCache.IDS || songs == null) page else page.copy(songs = UiState.Success(swapIn(songs)))
        }
        libraryStale = true
        return song
    }

    /** BitChord Audio: the song menu's "Use the song version", for any liked song. */
    /**
     * BitChord Audio: a liked video made into its song version — YouTube Music's song (the
     * like moves to it, album cover and details included); else your pCloud file of it
     * (shown and played in its place); else another source's copy. Undone by
     * [restoreVideoVersion].
     */
    fun convertToSongVersion(video: Song) {
        val app = getApplication<Application>()
        fun say(text: String) = android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show()
        viewModelScope.launch {
            say(app.getString(R.string.convert_song_looking, video.title))
            val shown = com.music.bitchord.data.edits.MetadataEdits.applied(video) ?: video
            // 1. YouTube Music's song: its own pairing, then a search by the (corrected) name.
            if (_signedIn.value && com.music.bitchord.data.LocalLikes.isYouTubeId(video.videoId)) {
                val song = runCatching { swapLikeForSong(video) }.getOrNull()
                if (song != null) {
                    com.music.bitchord.data.SongVersions.remember(video, "song:" + song.videoId, song.videoId)
                    say(app.getString(R.string.convert_song_done_yt, song.title, song.albumName ?: song.artist))
                    return@launch
                }
            }
            // 2. Your pCloud file (or upload) of it.
            val file = withContext(Dispatchers.Default) {
                val wanted = com.music.bitchord.data.sources.OwnFileMatcher.allKeys(shown.title)
                fun same(f: Song) = com.music.bitchord.data.sources.OwnFileMatcher.allKeys(f.title).any { it in wanted } &&
                    shown.artist.split(",", "&", "·").any { a -> com.music.bitchord.data.sources.OwnFileMatcher.sameArtist(a.trim(), f.artist) }
                com.music.bitchord.data.webdav.WebDavRepository.findFirst(::same)
                    ?: com.music.bitchord.data.OwnLibrary.uploads.value.firstOrNull(::same)
            }
            if (file != null) {
                com.music.bitchord.data.sources.PreferredSource.chooseFile(video, file, shown)
                com.music.bitchord.data.SongVersions.remember(video, "file:" + file.videoId, file.videoId)
                say(app.getString(R.string.convert_song_done_file, file.title, file.albumName ?: file.artist))
                return@launch
            }
            // 3. Another source's copy: the version picker, searched with the corrected name.
            say(app.getString(R.string.convert_song_none))
            com.music.bitchord.ui.components.LikeVersionPicker.open(shown)
        }
    }

    /** BitChord Audio: back to the video as it was liked (the like moves back; your file stops standing in). */
    fun restoreVideoVersion(song: Song) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val versions = com.music.bitchord.data.SongVersions
            val video = versions.originalOf(song.videoId) ?: return@launch
            when (val did = versions.conversionOf(video.videoId)) {
                null -> return@launch
                else -> if (did.startsWith("song:")) {
                    val songId = did.removePrefix("song:")
                    LikedMusicCache.clearUnliked(video.videoId)
                    com.music.bitchord.data.library.LikeBook.allow(video.videoId)
                    val current = LikedMusicCache.likedSongs.value.firstOrNull { it.videoId == songId } ?: song.copy(videoId = songId)
                    if (runCatching { swapLike(current, video) }.getOrNull() == null) {
                        android.widget.Toast.makeText(app, app.getString(R.string.convert_restore_failed), android.widget.Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    versions.markTried(video.videoId)
                    versions.forget(video.videoId, songId)
                } else {
                    com.music.bitchord.data.sources.PreferredSource.clear(video)
                    versions.forget(video.videoId, did.removePrefix("file:"))
                }
            }
            android.widget.Toast.makeText(app, app.getString(R.string.convert_restored, video.title), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    fun useSongVersion(video: Song) {
        if (!requireSignIn()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val song = swapLikeForSong(video)
            com.music.bitchord.data.SongVersions.markTried(video.videoId)
            android.widget.Toast.makeText(
                app,
                if (song != null) app.getString(R.string.song_version_done, song.title) else app.getString(R.string.song_version_none),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** BitChord Audio: the like of [from] moved to the version you picked ([to]). */
    fun linkLikeTo(from: Song, to: Song) {
        if (!requireSignIn()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val done = swapLike(from, to)
            com.music.bitchord.data.SongVersions.markTried(from.videoId)
            android.widget.Toast.makeText(
                app,
                if (done != null) app.getString(R.string.song_version_done, to.title) else app.getString(R.string.like_version_failed),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** BitChord Audio: set by the activity — the playing item switched to the version a like moved to. */
    @Volatile var onLikeMoved: ((from: Song, to: Song) -> Unit)? = null

    private var songVersionPass: kotlinx.coroutines.Job? = null

    /**
     * BitChord Audio: liked songs that are music videos swapped on their own —
     * likes made here, or on YouTube and seen when Liked Music refreshes. Each
     * video is looked at once; a few seconds apart, so YouTube isn't hurried.
     */
    private fun swapLikedVideos(liked: List<Song>) {
        if (!com.music.bitchord.data.SongVersions.automatic) return
        if (!_signedIn.value || songVersionPass?.isActive == true) return
        val versions = com.music.bitchord.data.SongVersions
        val names = com.music.bitchord.data.cleanup.UploadNames
        // An upload nobody is known to sing waits for its names, and takes nobody's turn; a fan's edit, a
        // dub or a cover keeps its like: the released song is another recording.
        val todo = liked.filter { versions.looksLikeVideo(it) && !versions.tried(it.videoId) && com.music.bitchord.data.LocalLikes.isYouTubeId(it.videoId) && !names.waiting(it) && !names.alone(it) }
        if (todo.isEmpty()) return
        songVersionPass = viewModelScope.launch {
            for (video in todo.take(30)) {
                if (!_signedIn.value) break
                runCatching { swapLikeForSong(video) }
                versions.markTried(video.videoId)
                kotlinx.coroutines.delay(3_000)
            }
        }
    }

    /** The heart: liked becomes neutral, anything else becomes liked. */
    fun toggleLike(videoId: String) {
        // BitChord Audio: as the star shows it ([com.music.bitchord.data.LikeLookup] also knows the
        // links looked up per song): a full star is always un-liked by the tap, never liked again.
        val previous = likeStatuses.value[videoId]
            ?: runCatching { com.music.bitchord.data.LikeLookup.status(videoId) }.getOrNull()
            ?: LikeStatus.INDIFFERENT
        setLike(
            videoId,
            if (previous == LikeStatus.LIKE) LikeStatus.INDIFFERENT else LikeStatus.LIKE,
            previous,
        )
    }

    /** As [toggleLike], for the thumb-down. */
    fun toggleDislike(videoId: String): LikeStatus? {
        if (!requireSignIn()) return null
        val previous = likeStatusOf(videoId)
        setLike(
            videoId,
            if (previous == LikeStatus.DISLIKE) {
                LikeStatus.INDIFFERENT
            } else {
                LikeStatus.DISLIKE
            },
        )
        return previous
    }

    /**
     * Saves the album or playlist [browseId] to the library, or takes it out.
     *
     * Written to the screen first and rolled back if YouTube refuses, for the
     * same reason [setLike] is: it is one tap on a page the user is looking at,
     * and a control that waits on a round trip before it changes reads as a tap
     * that missed.
     *
     * A page with no [DetailPage.library] is one YouTube never offered to save
     * — a local page, an auto-playlist, a generated mix — and the UI has no
     * control on it to have been tapped, so this is a no-op rather than a guess.
     */
    fun toggleLibrary(browseId: String) {
        if (!requireSignIn()) return
        val current = _detailStack.value.firstOrNull { it.browseId == browseId }?.library ?: return
        val target = !current.saved
        setSavedOnPage(browseId, target)
        viewModelScope.launch {
            if (YtMusicRepository.setSaved(current.playlistId, target).isSuccess) {
                // The Library tab's Albums/Playlists shelf is now out of date.
                libraryStale = true
                // BitChord Audio: an album saved to your library is copied to your pCloud too.
                val page = _detailStack.value.firstOrNull { it.browseId == browseId }
                val songs = (page?.songs as? UiState.Success)?.data.orEmpty()
                if (target && page?.type == com.music.bitchord.data.model.BrowseType.ALBUM && songs.isNotEmpty() &&
                    com.music.bitchord.data.webdav.WebDavRepository.isConfigured()
                ) {
                    com.music.bitchord.data.webdav.CloudCopies.copy(getApplication(), songs, songs.first().artist, page.title, playlist = false)
                }
            } else {
                setSavedOnPage(browseId, current.saved)
            }
        }
    }

    /**
     * Subscribes to the artist page [browseId]'s channel, or unsubscribes.
     *
     * The release equivalent is [toggleLibrary], and this behaves the same way:
     * optimistic, rolled back on refusal, and a no-op on a page whose header
     * never offered a subscribe button — a signed-out response among them.
     */
    fun toggleSubscription(browseId: String) {
        if (!requireSignIn()) return
        val current = _detailStack.value
            .firstOrNull { it.browseId == browseId }?.subscription ?: return
        val target = !current.subscribed
        setSubscribedOnPage(browseId, target)
        viewModelScope.launch {
            if (YtMusicRepository.setSubscribed(current.channelId, target).isSuccess) {
                // The Library tab's Subscriptions shelf is now out of date.
                libraryStale = true
            } else {
                setSubscribedOnPage(browseId, current.subscribed)
            }
        }
    }

    /** As [setSavedOnPage], for the artist header's subscribe button. */
    private fun setSubscribedOnPage(browseId: String, subscribed: Boolean) {
        _detailStack.value = _detailStack.value.map { page ->
            val subscription = page.subscription
            if (page.browseId != browseId || subscription == null) {
                page
            } else {
                page.copy(subscription = subscription.copy(subscribed = subscribed))
            }
        }
    }

    /**
     * Restates whether a page is saved. By id rather than by index: the user may
     * have pushed or popped pages while the write was in flight.
     */
    private fun setSavedOnPage(browseId: String, saved: Boolean) {
        _detailStack.value = _detailStack.value.map { page ->
            val library = page.library
            if (page.browseId != browseId || library == null) {
                page
            } else {
                page.copy(library = library.copy(saved = saved))
            }
        }
    }

    /**
     * The open track menu's account state, or null while it is still being
     * fetched. Only one menu can be open at a time, so one slot is enough.
     */
    private val _songMenu = MutableStateFlow<SongMenu?>(null)
    val songMenu: StateFlow<SongMenu?> = _songMenu.asStateFlow()

    private var songMenuJob: Job? = null

    /** In-flight liked-library continuation sync — see [syncLikedMusic]. */
    private var likedSyncJob: Job? = null

    /**
     * Loads the account state behind an opening track menu — the library
     * tokens, and any rating the response happens to state.
     *
     * The rating is only ever taken when it *adds* something: a LIKE or a
     * DISLIKE the library couldn't have told us, such as a disliked track or
     * one liked past the tenth page of Liked Music. An INDIFFERENT is
     * discarded.
     *
     * That asymmetry is not fussiness. This lookup reads a watch queue, and a
     * watch queue routinely renders a liked track with no rating on it at all;
     * believing that silence downgraded songs sitting in Liked Music to
     * "not liked" a beat after their menu opened — the label changing under
     * the user, with no request sent and nothing removed.
     */
    fun loadSongMenu(videoId: String?) {
        songMenuJob?.cancel()
        _songMenu.value = null
        if (videoId == null || !_signedIn.value) return
        songMenuJob = viewModelScope.launch {
            val menu = YtMusicRepository.songMenu(videoId).getOrNull() ?: return@launch
            _songMenu.value = menu
            // BitChord Audio: a like still there of a song un-liked here is one to take off, not a star.
            if (!com.music.bitchord.data.LikedMusicCache.wasUnliked(videoId)) LikeState.rememberStated(videoId, menu.likeStatus)
        }
    }

    /** The account's own playlists, for the picker and the library tab. */
    private val _playlists = MutableStateFlow<List<UserPlaylist>>(emptyList())
    val playlists: StateFlow<List<UserPlaylist>> = _playlists.asStateFlow()

    private val _playlistsLoading = MutableStateFlow(false)
    val playlistsLoading: StateFlow<Boolean> = _playlistsLoading.asStateFlow()

    /** Re-fetched rather than cached for the session: playlists are edited here. */
    fun loadPlaylists() {
        if (!_signedIn.value || _playlistsLoading.value) return
        val identity = listenerKey()
        _playlistsLoading.value = true
        viewModelScope.launch {
            YtMusicRepository.userPlaylists().onSuccess { if (identity == listenerKey()) _playlists.value = it }
            if (identity == listenerKey()) _playlistsLoading.value = false
        }
    }

    /**
     * The library feed's Playlists shelf, rewritten by [edit].
     *
     * Every playlist edit has to do this by hand, because the library tab reads
     * `_library` and nothing else — [playlists] is the picker's list, not the
     * tab's — so a rename that only updated that list left the card on screen
     * still bearing the old name.
     *
     * Re-fetching instead is what this replaces, and it did not work: YouTube's
     * `FEmusic_liked_playlists` is eventually consistent, and a fetch fired the
     * moment an edit returns reliably answers with the state from *before* it.
     * So the edit was applied, the feed denied it, and the denial is what
     * reached the screen — the bug this exists to fix. The re-fetch still
     * happens, via [libraryStale], once the tab is next opened and the feed has
     * caught up.
     *
     * A shelf that isn't there yet is created by [edit] returning rows for it
     * (a first playlist has no shelf to add to), and one left empty is dropped —
     * see [LibraryScreen], which draws the create tile with or without a shelf.
     */
    private fun editPlaylistShelf(edit: (List<ShelfItem>) -> List<ShelfItem>) {
        val page = (_library.value as? UiState.Success)?.data ?: return
        val existing = page.shelves.firstOrNull { it.title == YtMusicRepository.PLAYLISTS_SHELF }
        val items = edit(existing?.items.orEmpty())
        if (items == existing?.items) return
        val shelves = when {
            existing == null && items.isEmpty() -> return
            // No shelf yet: this is the account's first playlist, so the feed
            // has never had one to send. Leads the page, as the feed orders it.
            existing == null ->
                listOf(HomeShelf(YtMusicRepository.PLAYLISTS_SHELF, items)) + page.shelves
            // Emptied by deleting the last playlist. Dropped rather than left as
            // a heading over nothing; the create tile is drawn either way.
            items.isEmpty() -> page.shelves.filterNot { it === existing }
            else -> page.shelves.map { if (it === existing) existing.copy(items = items) else it }
        }
        _library.value = UiState.Success(page.copy(shelves = withYouTubeLikesCard(shelves)))
    }

    /**
     * Restates a playlist's name everywhere it is currently drawn: its card in
     * the library, the picker's list, and its own open page — header and top
     * bar both, which read [DetailPage.title].
     */
    private fun setPlaylistTitle(playlist: UserPlaylist, title: String) {
        _playlists.value = _playlists.value.map {
            if (it.playlistId == playlist.playlistId) it.copy(title = title) else it
        }
        editPlaylistShelf { items ->
            items.map { if (it.browseId == playlist.browseId) it.copy(title = title) else it }
        }
        _detailStack.value = _detailStack.value.map {
            if (it.browseId == playlist.browseId) it.copy(title = title) else it
        }
    }

    /**
     * Adds [song] to every playlist in [playlists] — the picker's ticked rows —
     * and reports how each went, once, when they all have.
     *
     * Not optimistic, unlike a rating: the picker closes on the tap and there is
     * nothing left of it to update, and a playlist that shows a track it turned
     * out not to have taken is worse than one that shows it a moment late. The
     * playlist's own page is the exception — see [addOne].
     *
     * YouTube itself has no objection to a duplicate row, so whether the track
     * is already there is checked here, against the playlist's open page or a
     * fresh fetch of it, and a real duplicate is never sent.
     *
     * One at a time rather than all at once: each check reads the playlist it
     * is about, and a burst of parallel edits is exactly what YouTube answers
     * with a rate limit. The duplicate check is per playlist, so a track
     * already in one of them is skipped there and still added to the rest.
     */
    fun addToPlaylists(
        playlists: List<UserPlaylist>,
        song: Song,
        onResult: (added: Int, alreadyThere: Int, failed: Int) -> Unit = { _, _, _ -> },
    ) {
        if (!requireSignIn() || playlists.isEmpty()) return
        viewModelScope.launch {
            val outcomes = playlists.map { addOne(it, song) }
            onResult(
                outcomes.count { it == AddOutcome.ADDED },
                outcomes.count { it == AddOutcome.ALREADY_THERE },
                outcomes.count { it == AddOutcome.FAILED },
            )
        }
    }

    /** Adds every distinct song in [songs] to each selected playlist, serially. */
    fun addSongsToPlaylists(
        playlists: List<UserPlaylist>,
        songs: List<Song>,
        onResult: (added: Int, alreadyThere: Int, failed: Int) -> Unit = { _, _, _ -> },
    ) {
        if (songs.isEmpty()) return onResult(0, 0, 0)
        // Answered either way: the queue's picker waits on this to close.
        if (!requireSignIn() || playlists.isEmpty()) return onResult(0, 0, songs.size)
        viewModelScope.launch {
            var addedCount = 0
            var alreadyThereCount = 0
            var failedCount = 0
            val uniqueSongs = songs.distinctBy { it.videoId }
            playlists.forEach { playlist ->
                val openSongs = (_detailStack.value.firstOrNull { it.browseId == playlist.browseId }
                    ?.songs as? UiState.Success)?.data
                val known = openSongs ?: YtMusicRepository.allSongs(playlist.browseId).getOrNull()
                val knownIds = known?.mapTo(HashSet()) { it.videoId }
                val missing = uniqueSongs.filterNot { it.videoId in knownIds.orEmpty() }
                alreadyThereCount += uniqueSongs.size - missing.size
                missing.chunked(50).forEach { chunk ->
                    YtMusicRepository.addToPlaylist(playlist.playlistId, chunk.map { it.videoId }).fold(
                        onSuccess = { returned ->
                            libraryStale = true
                            addedCount += chunk.size
                            chunk.forEach { song ->
                                appendToOpenPlaylist(playlist.browseId, song, returned[song.videoId])
                            }
                        },
                        onFailure = { failedCount += chunk.size },
                    )
                }
            }
            onResult(addedCount, alreadyThereCount, failedCount)
        }
    }

    private enum class AddOutcome { ADDED, ALREADY_THERE, FAILED }

    private suspend fun addOne(playlist: UserPlaylist, song: Song): AddOutcome {
        val openSongs = (_detailStack.value.firstOrNull { it.browseId == playlist.browseId }
            ?.songs as? UiState.Success)?.data
        val known = openSongs
            ?: YtMusicRepository.allSongs(playlist.browseId).getOrNull()
        if (known?.any { it.videoId == song.videoId } == true) return AddOutcome.ALREADY_THERE
        return YtMusicRepository.addToPlaylist(playlist.playlistId, listOf(song.videoId)).fold(
            onSuccess = { added ->
                libraryStale = true
                // The playlist's page may be open behind the picker — it is
                // reachable from a row's own menu on it — so the track goes
                // into it for the same reason [addSuggestedSong] does.
                appendToOpenPlaylist(playlist.browseId, song, added[song.videoId])
                AddOutcome.ADDED
            },
            onFailure = { AddOutcome.FAILED },
        )
    }

    /**
     * Creates a playlist, seeded with [song] when the flow started from a
     * track's menu — one request, so it can't half-succeed into an empty
     * playlist the user has to add to again.
     */
    fun createPlaylist(title: String, privacy: PlaylistPrivacy, song: Song? = null) {
        if (!requireSignIn()) return
        val name = title.trim().ifBlank { text(R.string.new_playlist) }
        viewModelScope.launch {
            YtMusicRepository.createPlaylist(
                title = name,
                privacy = privacy,
                videoIds = listOfNotNull(song?.videoId),
            ).fold(
                onSuccess = { playlistId ->
                    publishCreatedPlaylist(
                        playlistId = playlistId,
                        title = name,
                        subtitle = if (song != null) "1 song" else "",
                        thumbnailUrl = song?.thumbnailUrl,
                    )
                },
                onFailure = {},
            )
        }
    }

    /** Account-only batch create; never falls back to a different destination. */
    fun createPlaylist(
        title: String,
        privacy: PlaylistPrivacy,
        songs: List<Song>,
        onResult: (added: Int, alreadyThere: Int, failed: Int) -> Unit,
    ) {
        if (songs.isEmpty()) {
            onResult(0, 0, 0)
            return
        }
        if (!requireSignIn()) {
            onResult(0, 0, songs.size)
            return
        }
        val name = title.trim().ifBlank { text(R.string.new_playlist) }
        val uniqueSongs = songs.distinctBy { it.videoId }
        viewModelScope.launch {
            val initial = uniqueSongs.take(50)
            val playlistId = YtMusicRepository.createPlaylist(
                title = name,
                privacy = privacy,
                videoIds = initial.map { it.videoId },
            ).getOrNull()
            if (playlistId == null) {
                onResult(0, 0, songs.size)
                return@launch
            }
            val accepted = initial.mapTo(HashSet()) { it.videoId }
            // Each later chunk has its own acknowledgement; a rejected chunk
            // cannot be counted merely because the initial create succeeded.
            uniqueSongs.drop(50).chunked(50).forEach { chunk ->
                if (YtMusicRepository.addToPlaylist(playlistId, chunk.map { it.videoId }).isSuccess) {
                    accepted.addAll(chunk.map { it.videoId })
                }
            }
            publishCreatedPlaylist(
                playlistId = playlistId,
                title = name,
                subtitle = getApplication<Application>().resources.getQuantityString(
                    R.plurals.song_count_plural, accepted.size, accepted.size,
                ),
                thumbnailUrl = uniqueSongs.firstOrNull { it.videoId in accepted }?.thumbnailUrl,
            )
            val counted = HashSet<String>()
            var added = 0
            var alreadyThere = 0
            var failed = 0
            songs.forEach { song ->
                when {
                    song.videoId !in accepted -> failed++
                    counted.add(song.videoId) -> added++
                    else -> alreadyThere++
                }
            }
            onResult(added, alreadyThere, failed)
        }
    }

    /** Publish only metadata established by an acknowledged account create. */
    private fun publishCreatedPlaylist(
        playlistId: String,
        title: String,
        subtitle: String,
        thumbnailUrl: String?,
    ) {
        // The account owns a playlist it has just created; no lookup needed.
        setPlaylistOwned("VL$playlistId", true)
        libraryStale = true
        val created = UserPlaylist(
            playlistId = playlistId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
        )
        _playlists.value = listOf(created) +
            _playlists.value.filterNot { it.playlistId == created.playlistId }
        editPlaylistShelf { items ->
            listOf(
                ShelfItem(
                    title = created.title,
                    subtitle = created.subtitle,
                    thumbnailUrl = created.thumbnailUrl,
                    videoId = null,
                    browseId = created.browseId,
                ),
            ) + items.filterNot { it.browseId == created.browseId }
        }
    }

    fun createPlaylistWithVideoIds(
        title: String,
        privacy: PlaylistPrivacy,
        videoIds: List<String>,
        songs: List<Song> = emptyList(),
        /** [savedLocally] is true when the playlist went to this device, not YouTube Music. */
        onResult: ((browseId: String?, title: String, savedLocally: Boolean) -> Unit)? = null,
    ) {
        val name = title.trim().ifBlank { text(R.string.new_playlist) }
        viewModelScope.launch {
            if (authStore.isSignedIn) {
                val initialBatch = videoIds.take(50)
                YtMusicRepository.createPlaylist(
                    title = name,
                    privacy = privacy,
                    videoIds = initialBatch,
                ).fold(
                    onSuccess = { playlistId ->
                        if (videoIds.size > 50) {
                            videoIds.drop(50).chunked(50).forEach { chunk ->
                                YtMusicRepository.addToPlaylist(playlistId, chunk)
                            }
                        }
                        setPlaylistOwned("VL$playlistId", true)
                        libraryStale = true
                        val created = UserPlaylist(
                            playlistId = playlistId,
                            title = name,
                            subtitle = "${videoIds.size} songs",
                            thumbnailUrl = null,
                        )
                        _playlists.value = listOf(created) +
                            _playlists.value.filterNot { it.playlistId == created.playlistId }
                        editPlaylistShelf { items ->
                            listOf(
                                ShelfItem(
                                    title = created.title,
                                    subtitle = created.subtitle,
                                    thumbnailUrl = created.thumbnailUrl,
                                    videoId = null,
                                    browseId = created.browseId,
                                ),
                            ) + items.filterNot { it.browseId == created.browseId }
                        }
                        onResult?.invoke(created.browseId, created.title, false)
                    },
                    onFailure = {
                        val local = com.music.bitchord.data.spotify.LocalPlaylistStore.savePlaylist(name, songs)
                        onResult?.invoke(local.browseId, local.title, true)
                    },
                )
            } else {
                val local = com.music.bitchord.data.spotify.LocalPlaylistStore.savePlaylist(name, songs)
                onResult?.invoke(local.browseId, local.title, true)
            }
        }
    }

    /**
     * Drops [song] from the playlist page it is being read on, and takes the
     * row out from under the reader rather than waiting for a re-fetch.
     */
    fun removeFromPlaylist(browseId: String, song: Song) {
        val setVideoId = song.setVideoId ?: return
        if (!requireSignIn()) return
        val playlistId = browseId.removePrefix("VL")
        viewModelScope.launch {
            YtMusicRepository.removeFromPlaylist(
                playlistId,
                listOf(setVideoId to song.videoId),
            ).fold(
                onSuccess = {
                    libraryStale = true
                    _detailStack.value = _detailStack.value.map { page ->
                        val songs = (page.songs as? UiState.Success)?.data
                        if (page.browseId != browseId || songs == null) {
                            page
                        } else {
                            page.copy(
                                songs = UiState.Success(
                                    songs.filterNot { it.setVideoId == setVideoId },
                                ),
                            )
                        }
                    }
                },
                onFailure = {},
            )
        }
    }

    /**
     * Adds one of [DetailPage.suggestedSongs] to the playlist it was suggested
     * for: out of that section, and into the track list above it.
     *
     * Both halves, because either alone is a worse answer than doing nothing.
     * Only removing it — which is what this used to do — reads as the track
     * having been discarded rather than added: it leaves the Suggested list and
     * turns up nowhere, and the playlist it was added to looks unchanged until
     * the page is closed and reopened. Only adding it would leave YouTube still
     * suggesting a track that is now in the playlist.
     *
     * The row goes in complete, per-entry id included, because
     * [YtMusicRepository.addToPlaylist] reports the one it was just filed
     * under — so "Remove from this playlist" works on it immediately rather
     * than after a re-fetch. A response that named no id still adds the row;
     * it just can't offer to take it back out yet.
     */
    fun addSuggestedSong(browseId: String, song: Song) {
        if (!requireSignIn()) return
        val playlistId = browseId.removePrefix("VL")
        viewModelScope.launch {
            YtMusicRepository.addToPlaylist(playlistId, listOf(song.videoId)).fold(
                onSuccess = { added ->
                    libraryStale = true
                    _detailStack.value = _detailStack.value.map { page ->
                        if (page.browseId != browseId) {
                            page
                        } else {
                            page.copy(
                                suggestedSongs = page.suggestedSongs
                                    .filterNot { it.videoId == song.videoId },
                            )
                        }
                    }
                    appendToOpenPlaylist(browseId, song, added[song.videoId])
                },
                onFailure = {},
            )
        }
    }

    /**
     * Puts [song] at the end of the playlist page at [browseId], if that page
     * is open — where YouTube itself puts it, so the order survives the next
     * fetch.
     *
     * An empty playlist counts as open: it renders as an empty-state message, and the
     * first track added to one has to replace that message rather than be
     * dropped for want of a list to join. Only that message, though — any other
     * error is a page that failed to load, whose real contents are unknown, and
     * answering it with a one-track listing would be a playlist invented out of
     * a network failure. A page still loading is left alone too: the fetch in
     * flight is newer than this and will land with the addition already in it.
     */
    private fun appendToOpenPlaylist(browseId: String, song: Song, setVideoId: String?) {
        val added = song.copy(setVideoId = setVideoId)
        _detailStack.value = _detailStack.value.map { page ->
            if (page.browseId != browseId) return@map page
            val songs = when (val state = page.songs) {
                is UiState.Success -> state.data
                is UiState.Error -> if (state.message == text(R.string.no_tracks_here)) emptyList() else return@map page
                UiState.Loading -> return@map page
            }
            // Already there — a track added twice is two real entries on
            // YouTube's side, but a duplicate row from a double tap is not
            // something the user asked for.
            if (songs.any { it.videoId == song.videoId }) return@map page
            page.copy(
                songs = UiState.Success(
                    songs + added.copy(
                        thumbnailUrl = added.thumbnailUrl ?: page.thumbnailUrl,
                    ),
                ),
            )
        }
    }

    /**
     * Renames a playlist, and says so everywhere it is named — see
     * [setPlaylistTitle]. Renaming is nearly always done from the playlist's
     * own page or its card, so there is always something on screen still
     * showing the old name.
     */
    fun renamePlaylist(playlist: UserPlaylist, title: String) {
        if (!requireSignIn()) return
        val name = title.trim()
        if (name.isBlank() || name == playlist.title) return
        viewModelScope.launch {
            YtMusicRepository.renamePlaylist(playlist.playlistId, name).fold(
                onSuccess = {
                    setPlaylistTitle(playlist, name)
                    libraryStale = true
                },
                onFailure = {},
            )
        }
    }

    /**
     * The playlist's entries as they stand on YouTube, for the reorder page —
     * see [YtMusicRepository.playlistEntries] for why not the open page's list.
     */
    fun loadPlaylistEntries(playlist: UserPlaylist, onResult: (Result<List<Song>>) -> Unit) {
        if (!requireSignIn()) return onResult(Result.failure(IllegalStateException("signed out")))
        viewModelScope.launch {
            onResult(YtMusicRepository.playlistEntries(playlist.browseId))
        }
    }

    /**
     * Saves a new running order for [playlist], sent as the fewest moves that
     * get from [original] to [reordered], and puts the open page — if this
     * playlist's is — into that order straight away rather than after a
     * re-fetch the feed may answer with the old order.
     */
    fun reorderPlaylist(
        playlist: UserPlaylist,
        original: List<Song>,
        reordered: List<Song>,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (!requireSignIn()) return onResult(false)
        viewModelScope.launch {
            YtMusicRepository.reorderPlaylist(
                playlist.playlistId,
                current = original.mapNotNull { it.setVideoId },
                target = reordered.mapNotNull { it.setVideoId },
            ).fold(
                onSuccess = {
                    libraryStale = true
                    _detailStack.value = _detailStack.value.map { page ->
                        if (page.browseId != playlist.browseId || page.songs !is UiState.Success) {
                            page
                        } else {
                            page.copy(songs = UiState.Success(reordered.withArtwork(page.thumbnailUrl)))
                        }
                    }
                    onResult(true)
                },
                onFailure = { onResult(false) },
            )
        }
    }

    fun deletePlaylist(playlist: UserPlaylist) {
        if (!requireSignIn()) return
        viewModelScope.launch {
            YtMusicRepository.deletePlaylist(playlist.playlistId).fold(
                onSuccess = {
                    _playlists.value = _playlists.value
                        .filterNot { it.playlistId == playlist.playlistId }
                    // The card in the library tab, which is the surface the
                    // deletion was almost certainly ordered from — and which the
                    // re-fetch that used to stand in for this left in place; see
                    // [editPlaylistShelf].
                    editPlaylistShelf { items ->
                        items.filterNot { it.browseId == playlist.browseId }
                    }
                    // Its page may be the one open; a deleted playlist has
                    // nothing left to show.
                    _detailStack.value = _detailStack.value
                        .filterNot { it.browseId == playlist.browseId }
                    navigator.onDetailStackShrunk(_detailStack.value.size)
                    libraryStale = true
                },
                onFailure = {},
            )
        }
    }

    /**
     * Whether [browseId] is a playlist this account can be asked to edit.
     *
     * Only ever yes for a playlist [playlistOwned] has confirmed the account
     * made. "In this account's library" is not the same thing and cannot stand
     * in for it: `FEmusic_liked_playlists` lists a playlist saved from someone
     * else in exactly the shape it lists one this account created, so a lookup
     * in [playlists] alone called a stranger's playlist editable and the menus
     * offered Rename and Delete on it — neither of which YouTube would have
     * honoured.
     *
     * Strict rather than permissive-until-proven, so that every surface gives
     * the same answer for the same playlist. The permissive version was right on
     * a playlist's own page — where the page load supplies the answer — and
     * wrong on a card until that page had been opened once, which is a menu that
     * changes its mind about what a playlist is depending on where it is held.
     */
    fun editablePlaylist(browseId: String?): UserPlaylist? {
        if (browseId == null || _playlistOwned.value[browseId] != true) return null
        return _playlists.value.firstOrNull { it.browseId == browseId }
    }

    /**
     * Which playlists in this account's library the account actually made, by
     * browse id — see
     * [com.music.bitchord.data.innertube.InnertubeParser.parsePlaylistOwned].
     * An id absent from the map is one nothing has asked about yet, which is not
     * the same as a no.
     *
     * Observable, because the answer routinely arrives after whatever wanted it
     * is already on screen: a card's menu opens with nothing fetched, and the
     * rows that depend on this appear as [resolvePlaylistOwnership] answers.
     */
    private val _playlistOwned = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val playlistOwned: StateFlow<Map<String, Boolean>> = _playlistOwned.asStateFlow()

    /**
     * Finds out who made the playlist at [browseId], if it isn't already known.
     *
     * Only the playlist's own page states this, so a surface that has no page —
     * a card in the library, a search result — has to ask for one. Which is why
     * this is on demand rather than swept up front: the alternative is a request
     * per playlist every time the library loads, for a question most of them
     * will never be asked.
     *
     * Silent about anything that isn't a playlist in this account's library.
     * Nothing else can be renamed or deleted whatever the answer, so asking
     * would be a request spent to rule out what was never on offer.
     */
    fun resolvePlaylistOwnership(browseId: String?) {
        if (!_signedIn.value || browseId == null) return
        if (browseId in _playlistOwned.value || browseId in ownershipInFlight) return
        if (_playlists.value.none { it.browseId == browseId }) return
        ownershipInFlight += browseId
        viewModelScope.launch {
            YtMusicRepository.playlistOwned(browseId).onSuccess { owned ->
                if (owned != null) setPlaylistOwned(browseId, owned)
            }
            // Released either way. A failed lookup that stayed marked would
            // never be retried, leaving Rename off the user's own playlist for
            // the rest of the session over one dropped request.
            ownershipInFlight -= browseId
        }
    }

    /** Guards against a second lookup while the first is still out. */
    private val ownershipInFlight = mutableSetOf<String>()

    private fun setPlaylistOwned(browseId: String, owned: Boolean) {
        _playlistOwned.value = _playlistOwned.value + (browseId to owned)
    }


    /**
     * Guards every account write. All of them are signed-in-only, and the UI
     * hides them for guests — this is the backstop for a session that expired
     * between the menu opening and the tap.
     */
    private fun requireSignIn(): Boolean = _signedIn.value

    /**
     * Whether the library needs re-fetching. Set by every write above and
     * acted on when the tab is next opened, for the same reason [homeStale]
     * exists: rearranging a page under whoever is reading it is worse than
     * showing it a moment out of date.
     */
    private var libraryStale = false

    /** Call when the library tab becomes visible. */
    fun onLibraryShown() {
        loadPlaylists()
        if (!libraryStale) return
        libraryStale = false
        if (_library.value is UiState.Success) refresh(Feed.LIBRARY)
    }

    override fun onCleared() {
        com.music.bitchord.data.LikeLookup.toggle = null
        keepScreens()
        super.onCleared()
    }

    @Volatile private var backgroundJobsStarted = false

    private suspend fun startBackgroundJobs(liked: List<Song>) {
        // The first minute is for opening the app and playing.
        delay(60_000)
        suspend fun step(block: suspend () -> Unit) {
            runCatching { block() }
            delay(5_000)
        }
        // BitChord Audio: every song's other performances, mapped in the background.
        step { com.music.bitchord.data.SongFamily.mapAll() }
        // BitChord Audio: the songs' DNA for your whole library, at night.
        step { com.music.bitchord.data.dna.SongDna.fillAll() }
        // BitChord Audio: downloads replaced by your library's MP3 320 / lossless, and the
        // phone's to-do for the Mac app (at night).
        step { com.music.bitchord.data.webdav.LibraryQuality.start(getApplication()) }
        // BitChord Audio: covers for your local likes shown without one.
        step { withContext(Dispatchers.IO) { com.music.bitchord.data.LocalLikes.fillCovers() } }
        // BitChord Audio: karaoke versions out of your likes (asked for once).
        step { dropKaraokeLikes() }
        // BitChord Audio: missing details (album, artist, cover) filled into your files.
        step { com.music.bitchord.data.covers.MetadataFill.start(getApplication()) }
        // BitChord Audio: the links to your files made by the older matcher, checked once.
        step { withContext(Dispatchers.Default) { com.music.bitchord.data.sources.SourceMap.audit(LikedMusicCache.likedSongs.value.ifEmpty { liked }) } }
    }

    // BitChord Audio: songs un-liked here that YouTube still lists — un-liked there again, once a run.
    private val unlikedAgain = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * BitChord Audio: Home and the Library as the last screen left them. The music goes on when the
     * app is closed, and with it the app; opening it again made both from nothing, with some
     * twenty requests and every album compared with your likes, minutes after the last time.
     */
    private class Kept(
        val identity: String?,
        val home: List<HomeShelf>,
        val continuation: String?,
        val titles: Set<String>,
        val library: UiState<LibraryPage>,
        val albums: Pair<String?, HomeShelf?>?,
        val playlists: List<UserPlaylist>,
        val account: Account?,
        val loadedAt: Long,
    ) {
        /** Shown all the same, and read again behind it. */
        val old: Boolean get() = android.os.SystemClock.elapsedRealtime() - loadedAt > KEPT_FRESH_MS
    }

    private var screensLoadedAt = 0L
    private val createdAt = android.os.SystemClock.elapsedRealtime()

    private fun screensFile() = File(getApplication<Application>().filesDir, SCREENS_FILE)

    /** BitChord Audio: Home and the Library as last shown, from an earlier run: on screen until they are read again. */
    private val fromBefore = kotlinx.coroutines.CompletableDeferred<Boolean>()

    private fun showFromBefore() = viewModelScope.launch {
        var shown = false
        try {
            val identity = listenerKey()
            val started = android.os.SystemClock.elapsedRealtime()
            val (screens, picks) = withContext(Dispatchers.IO) {
                com.music.bitchord.data.ScreensStore.load(screensFile()) to
                    runCatching { File(getApplication<Application>().filesDir, TOP_PICKS_FILE).takeIf { it.exists() }?.readText() }.getOrNull()?.let(TopPicks::decode)
            }
            // Another account's, or something newer is there already.
            if (screens == null || screens.identity != identity || identity != listenerKey() || homeLoadGeneration.get() != 0L) return@launch
            if (screens.home.isEmpty() || (screens.library != null) != _signedIn.value || _library.value is UiState.Success) return@launch
            picks?.takeIf { it.listener == identity && it.picks.isNotEmpty() && _topPicks.value == null }?.let {
                AppleArtistPhotos.seed(it.photos)
                _topPicks.value = it.picks
                topPicksSlotShown = it.day
            }
            homeSeenTitles += screens.home.map { it.title.lowercase(Locale.ROOT) }
            _home.value = UiState.Success(screens.home)
            screens.library?.let { _library.value = UiState.Success(it) }
            if (_playlists.value.isEmpty()) _playlists.value = screens.playlists
            shown = true
            com.music.bitchord.data.TrackLog.d(
                "BitChord",
                "home and library as last shown (${screens.home.size} and ${screens.library?.shelves?.size ?: 0} shelves, " +
                    "${(System.currentTimeMillis() - screens.savedAt) / 60_000} min old), in ${android.os.SystemClock.elapsedRealtime() - started} ms; read again behind",
            )
        } finally {
            fromBefore.complete(shown)
        }
    }

    /** What is on screen now, for the next time the app is opened: a few seconds after it last changed. */
    private suspend fun keepForNextTime() {
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        combine(_home, _library, _playlists, _homePendingShelves) { home, library, playlists, pending ->
            val page = (library as? UiState.Success)?.data
            val shelves = (home as? UiState.Success)?.data
            // Only whole, as in [keepScreens].
            if (shelves.isNullOrEmpty() || pending > 0 || _signedIn.value && page == null) null
            else com.music.bitchord.data.ScreensStore.Screens(listenerKey(), shelves, page?.takeIf { _signedIn.value }, playlists)
        }.debounce(5_000).collect { screens ->
            // Between two accounts: neither's.
            if (screens == null || screens.identity != listenerKey()) return@collect
            withContext(Dispatchers.IO) { runCatching { com.music.bitchord.data.ScreensStore.save(screensFile(), screens) } }
        }
    }

    private fun keepScreens() {
        val home = (_home.value as? UiState.Success)?.data ?: return
        // Only whole: a page still arriving is asked for again.
        if (_homePendingShelves.value > 0 || _signedIn.value && _library.value !is UiState.Success) return
        lastScreens = Kept(
            listenerKey(), home, homeContinuation, homeSeenTitles.toSet(), _library.value, savedAlbumsShelf,
            _playlists.value, _account.value, screensLoadedAt,
        )
    }

    private val kept: Kept? = lastScreens.also { lastScreens = null }
        ?.takeIf { it.identity == listenerKey() && (it.library is UiState.Success) == _signedIn.value }

    init {
        kept?.let { k ->
            _home.value = UiState.Success(k.home)
            homeContinuation = k.continuation
            homeSeenTitles += k.titles
            _library.value = k.library
            _playlists.value = k.playlists
            _account.value = k.account
            screensLoadedAt = k.loadedAt
            com.music.bitchord.data.TrackLog.d("BitChord", "home and library as they were left${if (k.old) ", read again behind" else ""}")
        }
        if (kept == null) showFromBefore() else fromBefore.complete(false)
        viewModelScope.launch { keepForNextTime() }
        // BitChord Audio: an un-like is only hidden while YouTube catches up (see
        // LikedMusicCache.markUnliked) — never un-liked again behind your back: a song
        // you liked once more elsewhere stays liked.
        LikedMusicCache.onStillLiked = null
        // BitChord Audio: liked music videos become their songs, on their own and by hand.
        com.music.bitchord.data.SongVersions.manual = { useSongVersion(it) }
        nameUploads()
        observeReleaseContext()
        com.music.bitchord.data.SongVersions.convert = { convertToSongVersion(it) }
        com.music.bitchord.data.SongVersions.restore = { restoreVideoVersion(it) }
        com.music.bitchord.ui.components.LikeVersionPicker.onPick = { from, to -> linkLikeTo(from, to) }
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            LikedMusicCache.likedSongs.debounce(8_000).collect {
                // BitChord Audio: liked uploads whose artist isn't known are looked for in the mapping.
                it.filter(com.music.bitchord.data.catalog.ListedNames::nameless).take(200).map { s -> s.videoId }
                    .let(com.music.bitchord.data.catalog.ListedNames::lookUp)
                // And those the mapping hasn't are found out; then a like may go to the song released.
                com.music.bitchord.data.cleanup.UploadNames.onNamed = { viewModelScope.launch { swapLikedVideos(LikedMusicCache.likedSongs.value) } }
                com.music.bitchord.data.cleanup.UploadNames.look(it)
                swapLikedVideos(it)
                // BitChord Audio: official Latin names for your likes, in the background.
                com.music.bitchord.data.names.OfficialNames.enqueue(it)
                // BitChord Audio: the library's background jobs start once a run, one after
                // another (they all ran at once, on every change of your likes, and took the
                // memory to 498 of 512 MB in the first half minute).
                if (!backgroundJobsStarted) {
                    backgroundJobsStarted = true
                    val liked = it
                    launch { startBackgroundJobs(liked) }
                }
            }
        }
        // BitChord Audio: the Library's albums follow your likes and its filter.
        viewModelScope.launch {
            AppSettings.libraryAllAlbums.drop(1).collect { albumsAgain() }
        }
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            kotlinx.coroutines.flow.combine(
                LikedMusicCache.likedIds,
                com.music.bitchord.data.LocalLikes.liked,
                com.music.bitchord.data.LocalLikes.links,
            ) { a, b, c -> Triple(a, b.keys, c.size) }
                .distinctUntilChanged().debounce(5_000).collect { if (!AppSettings.libraryAllAlbums.value) albumsAgain() }
        }
        // BitChord Audio: lists kept downloaded (the switch at the top of a playlist, Liked Music
        // included; off until turned on): Liked Music follows your likes as they change, and every
        // kept list is topped up when the connection allows it again.
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            kotlinx.coroutines.flow.combine(
                LikedMusicCache.likedSongs,
                com.music.bitchord.data.LocalLikes.liked,
                com.music.bitchord.download.KeptPlaylists.on,
                com.music.bitchord.data.settings.AppSettings.meteredConnection,
                com.music.bitchord.data.settings.AppSettings.wifiOnlyDownloads,
            ) { songs, _, on, _, _ -> songs to on }
                // BitChord Audio: while the app opens they arrive one after another: joined into one.
                .debounce { if (android.os.SystemClock.elapsedRealtime() - createdAt < 60_000L) 15_000L else 5_000L }
                .collect { (youtube, on) ->
                    val kept = com.music.bitchord.download.KeptPlaylists
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        // Liked Music as shown: YouTube's likes plus your local likes (pCloud
                        // files, downloads). Without them a "complete" list lacked every local
                        // like, so those downloads were deleted 30 s after being saved.
                        val profile = _activeProfileId.value
                        val songs = if (LikedMusicCache.lastProfile == profile) likedMusicShown(profile, youtube) else withLocalLikes(youtube)
                        if (songs.isNotEmpty()) kept.sync(kept.LIKED, songs, complete = true, title = getApplication<Application>().getString(R.string.liked_music_pin_title))
                        for (k in on - kept.LIKED) {
                            val list = com.music.bitchord.data.PlaylistPageCache.load("VL$k") ?: com.music.bitchord.data.PlaylistPageCache.load(k) ?: continue
                            kept.sync(k, list, complete = false, title = null)
                        }
                    }
                }
        }
        // BitChord Audio: covers of downloaded songs kept for offline, as likes and downloads change.
        viewModelScope.launch {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            kotlinx.coroutines.flow.combine(LikedMusicCache.likedSongs, com.music.bitchord.download.Downloads.saved) { a, b -> a.size to b.size }
                .debounce(30_000)
                .collect { com.music.bitchord.data.covers.OfflineCovers.sweep(getApplication(), afterMs = 0) }
        }
        // BitChord Audio: the lyrics shown here go to the LG TV too, when the music is on it.
        viewModelScope.launch {
            _lyrics.collect { lines -> com.music.bitchord.playback.tv.TvLink.offerLyrics(currentLyricsRequest?.videoId, lines) }
        }
        // BitChord Audio: the notification's star uses the screen's heart.
        com.music.bitchord.data.LikeLookup.toggle = { id ->
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) { toggleLike(id) }
        }
        // BitChord Audio: lyrics on screen for a song known by its romaji —
        // its Japanese title is read off the words when it is sung in them.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            _lyrics.collect { lines ->
                val request = currentLyricsRequest ?: return@collect
                // The always-on music screen shows the same words.
                com.music.bitchord.data.lyrics.CurrentLyrics.set(request.videoId, lines)
                if (lines.isNullOrEmpty()) return@collect
                runCatching {
                    com.music.bitchord.data.sources.JapaneseNames.lyricsSeen(request.title, request.artist, lines.map { it.text })
                }
            }
        }
        // BitChord Audio: a search result that is a liked song — another
        // YouTube upload, your file, JioSaavn's copy, but the same recording
        // (not a live or other version) — shows liked too.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            _results.collectLatest { state ->
                val songs = (state as? UiState.Success)?.data.orEmpty().mapNotNull {
                    when (it) {
                        is SearchResult.Track -> it.song
                        is SearchResult.TopTrack -> it.song
                        else -> null
                    }
                }
                if (songs.isEmpty()) return@collectLatest
                val statuses = likeStatuses.value
                val batch = HashMap<String, String>()
                for ((i, song) in songs.withIndex()) {
                    if (i % 10 == 9) kotlinx.coroutines.yield()
                    if (statuses[song.videoId] != null) continue
                    val liked = runCatching { com.music.bitchord.data.AlbumAppearances.likedCopy(song) }.getOrNull() ?: continue
                    if (liked.videoId != song.videoId) batch[song.videoId] = liked.videoId
                }
                if (batch.isNotEmpty()) com.music.bitchord.data.LocalLikes.aliasFound(batch)
            }
        }
        // BitChord Audio: an album or playlist page's songs that are a liked song — the same
        // recording on another release (an extended edition, a best-of), your file, JioSaavn's
        // copy — show liked too, like search results. Only the page on top, once per page.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val done = HashSet<String>()
            combine(_detailStack, com.music.bitchord.data.sources.HeardLinks.version) { stack, hv -> stack to hv }
                .collectLatest { (stack, hv) ->
                    val page = stack.lastOrNull() ?: return@collectLatest
                    if (page.browseId in com.music.bitchord.data.LikedMusicCache.IDS) return@collectLatest
                    val songs = (page.songs as? UiState.Success)?.data.orEmpty()
                    if (songs.isEmpty() || !done.add(page.browseId + "#" + songs.size + "#" + hv)) return@collectLatest
                    val statuses = likeStatuses.value
                    val batch = HashMap<String, String>()
                    val matchedLikedIds = HashSet<String>()
                    for ((i, song) in songs.withIndex()) {
                        if (i % 10 == 9) kotlinx.coroutines.yield()
                        if (statuses[song.videoId] == com.music.bitchord.data.model.LikeStatus.LIKE) {
                            matchedLikedIds += song.videoId
                            com.music.bitchord.data.LocalLikes.links.value[song.videoId]?.let { matchedLikedIds += it }
                        }
                        if (statuses[song.videoId] != null) continue
                        val liked = runCatching { com.music.bitchord.data.AlbumAppearances.likedCopy(song) }.getOrNull() ?: continue
                        if (liked.videoId != song.videoId) {
                            batch[song.videoId] = liked.videoId
                            matchedLikedIds += liked.videoId
                        }
                    }
                    if (batch.isNotEmpty()) {
                        com.music.bitchord.data.LocalLikes.aliasFound(batch)
                        com.music.bitchord.data.TrackLog.d("BitChord", "hearts: ${batch.size} song(s) of '${page.title}' are liked songs from another release")
                    }
                    // BitChord Audio: on album pages over Wi-Fi, verify trailing-silence (5–12 s)
                    // and CD hidden-track (+60 s) candidates against liked recordings by ear.
                    if (page.type == BrowseType.ALBUM && AppSettings.meteredConnection.value == false) {
                        var asked = 0
                        for (song in songs) {
                            if (statuses[song.videoId] != null || song.videoId in batch) continue
                            val cand = runCatching { com.music.bitchord.data.AlbumAppearances.audioCheckCandidate(song, matchedLikedIds) }.getOrNull() ?: continue
                            val (liked, copyId) = cand
                            com.music.bitchord.data.TrackLog.d(
                                "BitChord",
                                "hearts: checking '${song.title}' (${song.durationText}) against '${liked.albumName ?: liked.videoId}' (${liked.durationText}) by ear",
                            )
                            com.music.bitchord.data.sources.HeardLinks.ask(song.videoId, song.title, copyId)
                            asked++
                            if (asked >= 3) break
                        }
                    }
                }
        }
        // BitChord Audio: the library's songs, for "the rest of the album from this source".
        viewModelScope.launch {
            _library.collect { state ->
                (state as? UiState.Success)?.data?.let {
                    com.music.bitchord.data.sources.AlbumSources.librarySongs = it.likedSongs + it.librarySongs
                }
            }
        }
        // BitChord Audio: the saved Liked Music, so every liked song shows its heart.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.music.bitchord.data.LikedMusicCache.load(_activeProfileId.value)
        }
        startSearchPipeline()
        startSuggestPipeline()
        startTypeaheadSeriesPipeline()
        startTypeaheadOwnPipeline()
        startTypeaheadMediaPipeline()
        // BitChord Audio: YouTube Music's home page once the music is playing (4 s at most),
        // not in the same seconds as everything the song needs to start.
        viewModelScope.launch {
            com.music.bitchord.data.StartupGate.awaitMusic()
            if (kept == null && !fromBefore.await()) loadHome() else {
                loadTopPicks(listenerKey(), rebuild = false)
                if (kept?.old != false) refreshHome(listenerKey())
            }
        }
        // Explore waits for its tab (see [onExploreShown]): its category list
        // and the dozen-odd artwork browses after it went out at launch with
        // Home's own requests, to the same host, for a page not yet opened.
        if (_signedIn.value) {
            if (kept == null) {
                loadAccount()
                viewModelScope.launch {
                    if (!fromBefore.await()) loadLibrary() else {
                        com.music.bitchord.data.StartupGate.awaitMusic()
                        fetchLibrary(listenerKey(), keepOnError = true, likesIn = true)
                    }
                    loadPlaylists()
                }
            } else if (kept.old) viewModelScope.launch {
                com.music.bitchord.data.StartupGate.awaitMusic()
                fetchLibrary(kept.identity, keepOnError = true)
                loadPlaylists()
            }
        }
        viewModelScope.launch {
            // drop(1): the current value is just the count so far, not a play.
            PlaybackTracker.registeredPlays.drop(1).collect { homeStale = true }
        }
        // BitChord Audio: an open Liked Music page follows the list: a song liked from another
        // page (a version put in another's place) is there on the way back.
        viewModelScope.launch {
            combine(LikedMusicCache.likedSongs, com.music.bitchord.data.LocalLikes.liked) { liked, _ -> liked }
                .drop(1).debounce(400).collectLatest { liked ->
                    fun open(p: DetailPage) = p.browseId in LikedMusicCache.IDS && p.continuation == null &&
                        p.songs is UiState.Success && fillInJobs[p.browseId]?.isActive != true
                    if (liked.isEmpty() || _detailStack.value.none(::open)) return@collectLatest
                    val shown = withContext(Dispatchers.Default) { withLocalLikes(liked) }
                    _detailStack.value = _detailStack.value.map { p ->
                        if (open(p) && (p.songs as UiState.Success).data != shown) p.copy(songs = UiState.Success(shown)) else p
                    }
                }
        }
        viewModelScope.launch {
            BoundedContextRequests.snapshot.collect { snapshot ->
                snapshot?.let(::applyBoundedContextSnapshot)
            }
        }
        viewModelScope.launch {
            AppSettings.filterNonMusicAudio.drop(1).collect {
                if (_detailStack.value.any { page -> page.browseId == "local:all" }) {
                    reloadLocalDetail("local:all")
                }
            }
        }
        viewModelScope.launch {
            // Emptied from Settings while the folder sits open underneath.
            AudioCache.contentsChanged.drop(1).collect {
                if (_detailStack.value.any { page -> page.browseId == CACHE_FOLDER_BROWSE_ID }) {
                    reloadLocalDetail(CACHE_FOLDER_BROWSE_ID)
                }
            }
        }
        viewModelScope.launch {
            AppSettings.webdavUrl.drop(1).collect {
                reloadRemoteDetail(com.music.bitchord.data.webdav.WebDavConfig.BROWSE_ID)
            }
        }
        viewModelScope.launch {
            // BitChord Audio: tags read in the background fill in an open
            // WebDAV/pCloud page without listing the server again.
            com.music.bitchord.data.webdav.WebDavRepository.changes.drop(1).collect {
                val id = com.music.bitchord.data.webdav.WebDavConfig.BROWSE_ID
                if (_detailStack.value.none { it.browseId == id }) return@collect
                val songs = com.music.bitchord.data.webdav.WebDavRepository.relabeled() ?: return@collect
                if (songs.isEmpty()) return@collect
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == id && it.songs is UiState.Success) it.copy(songs = UiState.Success(songs)) else it
                }
            }
        }
        viewModelScope.launch {
            combine(
                AppSettings.smbHost,
                AppSettings.smbShare,
                AppSettings.smbBasePath,
                AppSettings.smbUsername,
                AppSettings.smbPassword,
            ) { fields -> fields.toList() }
                .drop(1)
                .debounce(300)
                .collect { reloadRemoteDetail(com.music.bitchord.data.smb.SmbConfig.BROWSE_ID) }
        }
        viewModelScope.launch {
            // A leftover APK only means "Install Now" for the session that
            // downloaded it — see AppUpdateChecker.clearCache.
            AppUpdateChecker.clearCache(getApplication())
            AppUpdateChecker.check()
        }
    }

    /**
     * Whether a play has been registered since the home feed was last fetched.
     *
     * The feed leads with listening history, so it's out of date the moment a
     * track starts — but re-fetching there would rearrange the page under
     * whoever is reading it, and the tab is usually in the background anyway.
     * It's re-fetched when the tab is next opened instead.
     */
    private var homeStale = kept != null

    /** Call when the home tab becomes visible. */
    fun onHomeShown() {
        if (!homeStale) return
        homeStale = false
        // A first load already in flight will pick the new play up by itself.
        if (_home.value is UiState.Success) refreshHomeRecents()
    }

    /**
     * Re-fetches only the Recents shelf, swapping it in place. The rest of
     * Home stays exactly as it was, so a shelf someone was eyeing doesn't
     * vanish because a track started playing.
     */
    private fun refreshHomeRecents() {
        if (!_signedIn.value) return
        val identity = listenerKey()
        val generation = homeLoadGeneration.get()
        viewModelScope.launch {
            YtMusicRepository.homeRecentlyPlayed().onSuccess { shelf ->
                // A full load that started meanwhile fetches Recents itself.
                if (!isCurrentHomeLoad(identity, generation)) return@onSuccess
                shelf?.let { publishHomeShelves(listOf(it), prepend = true) }
            }
        }
    }

    private fun loadAccount() {
        val identity = listenerKey()
        viewModelScope.launch {
            val account = YtMusicRepository.account().getOrNull()
            if (identity != listenerKey()) return@launch
            _account.value = account
            // A channel picked in the in-app browser arrives as ids and nothing
            // else — the page's `ytcfg` never says what the channel is called.
            // The account menu, asked *as* that channel, answers with its name,
            // which is what the settings row needs to show.
            if (account != null && _selectedChannelKey.value != null) {
                _selectedChannelName.value = account.name
                val accountId = _activeAccountId.value
                val profileId = _activeProfileId.value
                val session = accountId?.let { id -> authStore.sessions.firstOrNull { it.accountId == id } }
                val updated = session?.let { saved -> saved.copy(
                    name = account.name, email = account.email,
                    profiles = saved.profiles.map { profile ->
                        if (profile.profileId == profileId) profile.copy(
                            name = account.name, handle = account.email, avatar = account.thumbnailUrl,
                        ) else profile
                    },
                ) }
                if (updated != null) {
                    authStore.upsertSession(updated, activate = false)
                    _googleAccounts.value = authStore.sessions
                }
            }
        }
    }

    /**
     * A feed that can be pulled down to refresh. Tracked per feed rather than
     * as one flag: a pull on Library while Home is still refreshing in the
     * background shouldn't leave the wrong tab showing a loader.
     */
    enum class Feed { HOME, EXPLORE, LIBRARY, MIXES }

    private val _refreshing = MutableStateFlow(emptySet<Feed>())
    val refreshing: StateFlow<Set<Feed>> = _refreshing.asStateFlow()

    /**
     * Re-fetches [feed] in place. Unlike the `load*` entry points this leaves
     * the current content on screen rather than dropping back to the loading
     * state — a refresh that swapped the page for a spinner would be a worse
     * experience than the stale content it replaces.
     */
    fun refresh(feed: Feed) {
        if (feed in _refreshing.value) return
        if ((feed == Feed.LIBRARY || feed == Feed.MIXES) && !_signedIn.value) return
        val identity = listenerKey()
        _refreshing.value = _refreshing.value + feed
        viewModelScope.launch {
            when (feed) {
                Feed.HOME -> refreshHome(identity)
                Feed.EXPLORE -> fetchExplore()
                Feed.LIBRARY -> fetchLibrary(identity)
                Feed.MIXES -> fetchMixes(identity)
            }
            _refreshing.value = _refreshing.value - feed
        }
    }

    fun loadExplore() {
        exploreRequested = true
        _explore.value = UiState.Loading
        viewModelScope.launch { fetchExplore() }
    }

    private var exploreRequested = false

    /** Call when the Explore tab becomes visible; loads it the first time. */
    fun onExploreShown() {
        if (!exploreRequested) loadExplore()
    }

    /** Whose mixes are on screen, so an account switch loads the new listener's. */
    private var mixesRequestedFor: String? = null
    private var mixesRequested = false

    fun loadMixes() {
        mixesRequested = true
        val identity = listenerKey()
        mixesRequestedFor = identity
        _mixes.value = UiState.Loading
        viewModelScope.launch { fetchMixes(identity) }
    }

    /**
     * Call when the mixes page becomes visible, and again whenever the account
     * may have changed; loads only the first time, or for a different listener.
     */
    fun onMixesShown() {
        if (!_signedIn.value) return
        if (!mixesRequested || mixesRequestedFor != listenerKey()) loadMixes()
    }

    private suspend fun fetchMixes(identity: String?) {
        val state: UiState<List<KeyedMix>> = YtMusicRepository.mixedForYouKeyed().fold(
            onSuccess = { UiState.Success(it) },
            onFailure = { UiState.Error(it.friendly()) },
        )
        // A switch while this was in flight has already asked for the new
        // listener's; this answer is for someone who is no longer here.
        if (identity == listenerKey()) _mixes.value = state
    }

    private suspend fun fetchExplore() {
        val state = YtMusicRepository.moodAndGenres().fold(
            onSuccess = { sections ->
                if (sections.isEmpty()) {
                    UiState.Error(text(R.string.nothing_to_explore))
                } else {
                    UiState.Success(sections)
                }
            },
            onFailure = { UiState.Error(it.friendly()) },
        )
        _explore.value = state
        (state as? UiState.Success)?.data?.let(::loadMoodGenreArtwork)
    }

    /**
     * Category buttons do not carry thumbnails themselves. Resolve a small
     * number at a time from the shelves they open, so the grid gains real art
     * without saturating the browse client or delaying the category list.
     */
    private fun loadMoodGenreArtwork(sections: List<MoodGenreSection>) {
        viewModelScope.launch {
            val limiter = Semaphore(4)
            coroutineScope {
                sections.flatMap(MoodGenreSection::items).forEach { item ->
                    launch {
                        val artwork = limiter.withPermit {
                            YtMusicRepository.moodGenreArtwork(item.browseId, item.params).getOrNull()
                        } ?: return@launch
                        val current = (_explore.value as? UiState.Success)?.data ?: return@launch
                        _explore.value = UiState.Success(current.map { section ->
                            section.copy(items = section.items.map { currentItem ->
                                if (currentItem.browseId == item.browseId && currentItem.params == item.params) {
                                    currentItem.copy(thumbnailUrl = artwork)
                                } else {
                                    currentItem
                                }
                            })
                        })
                    }
                }
            }
        }
    }

    fun openMoodGenre(item: MoodGenre) {
        _selectedMoodGenre.value = item
        _moodGenreShelves.value = UiState.Loading
        viewModelScope.launch {
            _moodGenreShelves.value = YtMusicRepository.moodGenreShelves(item.browseId, item.params).fold(
                onSuccess = { shelves ->
                    if (shelves.isEmpty()) UiState.Error(text(R.string.nothing_to_explore))
                    else UiState.Success(shelves)
                },
                onFailure = { UiState.Error(it.friendly()) },
            )
        }
    }

    fun closeMoodGenre(): Boolean {
        if (_selectedMoodGenre.value == null) return false
        _selectedMoodGenre.value = null
        return true
    }

    /** Tapping a tab should leave any pushed page behind. */
    fun clearDetail() {
        if (_detailStack.value.isNotEmpty()) _detailStack.value = emptyList()
        navigator.onDetailStackShrunk(0)
    }

    fun loadHome() {
        val identity = listenerKey()
        val generation = homeLoadGeneration.incrementAndGet()
        _home.value = UiState.Loading
        homeContinuation = null
        screensLoadedAt = android.os.SystemClock.elapsedRealtime()
        homeSeenTitles.clear()
        _homeLoadingMore.value = false
        _homeRecentlyPlayedLoading.value = _signedIn.value
        // The core feed plus one browse per supplement. Recently played is left
        // out: it has its own skeleton at the head of the page rather than the
        // one at the tail.
        _homePendingShelves.value = 1 + YtMusicRepository.HOME_SUPPLEMENT_BROWSE_IDS.size
        loadTopPicks(identity, rebuild = false)
        refreshKnownReleaseArtists()
        viewModelScope.launch {
            launch {
                try {
                    YtMusicRepository.home()
                        .onSuccess { feed ->
                            if (!isCurrentHomeLoad(identity, generation)) return@onSuccess
                            homeContinuation = feed.continuation
                            publishHomeShelves(feed.shelves)
                        }
                        .onFailure { failure ->
                            if (isCurrentHomeLoad(identity, generation) && _home.value !is UiState.Success) {
                                _home.value = UiState.Error(failure.friendly())
                            }
                        }
                } finally {
                    homeShelfRequestSettled(identity, generation)
                }
            }
            if (_signedIn.value) {
                launch {
                    YtMusicRepository.homeRecentlyPlayed()
                        .onSuccess { shelf ->
                            if (isCurrentHomeLoad(identity, generation)) {
                                _homeRecentlyPlayedLoading.value = false
                                shelf?.let { publishHomeShelves(listOf(it), prepend = true) }
                            }
                        }
                        .onFailure {
                            if (isCurrentHomeLoad(identity, generation)) _homeRecentlyPlayedLoading.value = false
                        }
                }
            }
            YtMusicRepository.HOME_SUPPLEMENT_BROWSE_IDS.forEach { browseId ->
                launch {
                    try {
                        YtMusicRepository.homeSupplement(browseId).onSuccess { shelves ->
                            if (isCurrentHomeLoad(identity, generation)) publishHomeShelves(shelves)
                        }
                    } finally {
                        homeShelfRequestSettled(identity, generation)
                    }
                }
            }
        }
    }

    /**
     * Puts the Top Picks row on screen. A row lasts one hour of the clock —
     * 3:00 to 4:00, not sixty minutes from whenever it was first built — and
     * the first open in a new hour builds the next one. Until that's ready the
     * last row stays up, so Home never waits on it; within the hour an open
     * makes no requests for it at all. [rebuild] builds one regardless.
     */
    private fun loadTopPicks(identity: String?, rebuild: Boolean) {
        topPicksJob?.cancel()
        val file = File(getApplication<Application>().filesDir, TOP_PICKS_FILE)
        val slot = topPicksSlot()
        topPicksJob = viewModelScope.launch {
            val stored = withContext(Dispatchers.IO) {
                runCatching { file.takeIf { it.exists() }?.readText() }.getOrNull()?.let(TopPicks::decode)
            }?.takeIf { it.listener == identity && it.picks.isNotEmpty() }
            stored?.let { AppleArtistPhotos.seed(it.photos) }
            if (stored != null) {
                _topPicks.value = stored.picks
                topPicksSlotShown = stored.day
            } else if (!rebuild) {
                _topPicks.value = null
            }
            if (!rebuild && stored?.day == slot) {
                _topPicksLoading.value = false
                return@launch
            }
            _topPicksLoading.value = _topPicks.value == null
            val picks = buildTopPicks()?.takeIf { it.isNotEmpty() }
            if (identity != listenerKey()) return@launch
            _topPicksLoading.value = false
            if (picks == null) {
                if (_topPicks.value == null) _topPicks.value = emptyList()
                return@launch
            }
            _topPicks.value = picks
            topPicksSlotShown = slot
            withContext(Dispatchers.IO) {
                runCatching {
                    file.writeText(TopPicks.encode(TopPicks.Stored(identity, slot, picks, AppleArtistPhotos.snapshot())))
                }
            }
        }
    }

    /** The hour the row on screen was built in, e.g. `2026-10-21T15`. */
    private var topPicksSlotShown: String? = null

    /**
     * Called when the app comes back to the foreground: if the clock has
     * crossed into a new hour since the row on screen was built, build the
     * next one. A no-op otherwise, and while one is building.
     */
    fun refreshTopPicksIfStale() {
        if (topPicksJob?.isActive == true) return
        if (topPicksSlotShown == null || topPicksSlotShown == topPicksSlot()) return
        loadTopPicks(listenerKey(), rebuild = false)
    }

    /** Which hour of the clock [now] falls in: the date and the hour, 00 to 23. */
    private fun topPicksSlot(now: LocalDateTime = LocalDateTime.now()): String =
        "${now.toLocalDate()}T%02d".format(now.hour)

    private suspend fun buildTopPicks(): List<TopPick>? {
        // Home's first page may already hold the account's mixes; give it a
        // moment to land so the builder reads them off it instead of asking.
        val shelves = withTimeoutOrNull(8_000L) { _home.first { it !is UiState.Loading } }
            .let { (it as? UiState.Success)?.data.orEmpty() }
        return try {
            TopPicks.build(shelves, localTaste())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("BitChord", "topPicks failed: ${e.message}")
            null
        }
    }

    /** This app's own Replay chart for the month — Top Picks' second opinion, and all it has signed out. */
    private suspend fun localTaste(): TopPicks.LocalTaste {
        val month = runCatching { ListeningStats.summary(ReplayPeriod.THIS_MONTH) }.getOrNull()
            ?: return TopPicks.LocalTaste()
        return TopPicks.LocalTaste(
            artists = month.artists.take(10).map { ArtistRef(name = it.title, browseId = it.browseId) },
            songs = month.songs.take(5).map { it.song },
            genres = month.genres.take(3).map { it.title },
        )
    }

    /**
     * One of the parallel first-page requests has finished. Ignored once a newer
     * load has taken over, which has already reset the count for its own fan-out.
     */
    private fun homeShelfRequestSettled(identity: String?, generation: Long) {
        if (!isCurrentHomeLoad(identity, generation)) return
        _homePendingShelves.value = (_homePendingShelves.value - 1).coerceAtLeast(0)
    }

    private fun isCurrentHomeLoad(identity: String?, generation: Long) =
        identity == listenerKey() && generation == homeLoadGeneration.get()

    private fun publishHomeShelves(shelves: List<HomeShelf>, prepend: Boolean = false) {
        val existing = (_home.value as? UiState.Success)?.data.orEmpty()
        if (prepend) {
            // YouTube's core home can also contain a stale "Recently played"
            // shelf. The dedicated history endpoint wins and replaces it.
            val replacing = shelves.map { it.title.lowercase(Locale.ROOT) }.toSet()
            homeSeenTitles.addAll(replacing)
            _home.value = UiState.Success(shelves + existing.filterNot {
                it.title.lowercase(Locale.ROOT) in replacing
            })
            return
        }
        val added = shelves.withoutRepeatsOf(existing)
            .filter { homeSeenTitles.add(it.title.lowercase(Locale.ROOT)) }
        if (added.isNotEmpty()) _home.value = UiState.Success(existing + added)
    }

    /** Refreshes the core feed without blanking the current Play page first. */
    private suspend fun refreshHome(identity: String?) = coroutineScope {
        val recent = if (_signedIn.value) async { YtMusicRepository.homeRecentlyPlayed() } else null
        // BitChord Audio: the shelves of the other pages too: a refresh left Home without them.
        val more = YtMusicRepository.HOME_SUPPLEMENT_BROWSE_IDS.map { id -> async { YtMusicRepository.homeSupplement(id) } }
        // Top Picks keeps to its hour; a pull refreshes the feed, not the
        // picks, unless the hour has already turned over.
        if (topPicksJob?.isActive != true) loadTopPicks(identity, rebuild = false)
        YtMusicRepository.home().onSuccess { feed ->
            val others = more.flatMap { it.await().getOrNull().orEmpty() }
            val played = recent?.await()?.getOrNull()
            if (identity != listenerKey()) return@onSuccess
            // In one go: what is on screen stays until all of it is here.
            val titles = HashSet<String>()
            val shelves = (listOfNotNull(played) + feed.shelves.withoutRepeatsOf(emptyList()))
                .filter { titles.add(it.title.lowercase(Locale.ROOT)) }
                .let { core -> core + others.withoutRepeatsOf(core).filter { titles.add(it.title.lowercase(Locale.ROOT)) } }
            if (shelves.isEmpty()) return@onSuccess
            homeContinuation = feed.continuation
            homeSeenTitles.clear()
            homeSeenTitles += titles
            screensLoadedAt = android.os.SystemClock.elapsedRealtime()
            _home.value = UiState.Success(shelves)
        }
    }

    /**
     * Called as the Home list nears its end. A no-op while a page is already
     * in flight, once the feed is exhausted, or before the first page has
     * loaded — [homeContinuation] covers all three by construction.
     */
    fun loadMoreHome() {
        val token = homeContinuation ?: return
        if (_homeLoadingMore.value) return
        val identity = listenerKey()
        _homeLoadingMore.value = true
        viewModelScope.launch {
            YtMusicRepository.moreHome(token).onSuccess { feed ->
                if (identity == listenerKey()) {
                    val existing = (_home.value as? UiState.Success)?.data ?: emptyList()
                    val added = feed.shelves.withoutRepeatsOf(existing)
                        .filter { homeSeenTitles.add(it.title.lowercase(Locale.ROOT)) }
                    // A page with nothing new signals the feed has looped back on
                    // itself rather than run dry with a token still attached —
                    // treat it the same as exhausted so scrolling can't spin here.
                    homeContinuation = feed.continuation.takeIf { added.isNotEmpty() }
                    if (added.isNotEmpty()) _home.value = UiState.Success(existing + added)
                }
            }
            if (identity == listenerKey()) _homeLoadingMore.value = false
        }
    }

    /**
     * BitChord Audio: YouTube Music's own liked list, as the library feed lists it, becomes
     * "Me gusta" — YouTube's likes only — apart from BitChord's "Música que te gusta".
     */
    /**
     * BitChord Audio: Home's own cards for YouTube's Liked Music ("Música que te gusta" in
     * YouTube's feed) are left out: BitChord's list leads the recent plays, and YouTube's own
     * one ("Me gusta") is in the Library. Two cards with the same name read as a third list.
     */
    private fun withoutYouTubeLikedCards(shelves: List<HomeShelf>): List<HomeShelf> =
        if (shelves.none { s -> s.items.any { it.browseId in LikedMusicCache.IDS } }) shelves
        else shelves.mapNotNull { shelf ->
            if (shelf.items.none { it.browseId in LikedMusicCache.IDS }) shelf
            else shelf.copy(items = shelf.items.filterNot { it.browseId in LikedMusicCache.IDS }).takeIf { it.items.isNotEmpty() }
        }

    private fun withYouTubeLikesCard(shelves: List<HomeShelf>): List<HomeShelf> = shelves.map { shelf ->
        if (shelf.items.none { it.browseId in LikedMusicCache.IDS }) shelf
        else shelf.copy(items = shelf.items.map { item ->
            if (item.browseId in LikedMusicCache.IDS) item.copy(title = text(R.string.youtube_likes_title), browseId = YOUTUBE_LIKES)
            else item
        })
    }

    // BitChord Audio: a picture of its own (the star of a BitChord like on a warm gradient), so the
    // page has a cover and its colours like YouTube's has; the launcher icon is an adaptive
    // icon, which no picture loader draws, and left the page grey.
    private fun bitchordLikesArt(): String =
        "android.resource://${getApplication<Application>().packageName}/${R.drawable.bitchord_likes_cover}"

    /**
     * BitChord Audio: YouTube Music's liked songs alone — without the likes kept here for songs
     * YouTube doesn't have — read from the copy kept of Liked Music, else from YouTube.
     */
    private fun openYouTubeLikes(title: String, thumbnailUrl: String?) {
        _detailStack.value += DetailPage(
            browseId = YOUTUBE_LIKES,
            title = title,
            subtitle = text(R.string.youtube_likes_subtitle),
            thumbnailUrl = thumbnailUrl ?: LIKED_MUSIC_ART,
            songs = UiState.Loading,
            type = BrowseType.PLAYLIST,
        )
        viewModelScope.launch {
            val local = com.music.bitchord.data.LocalLikes.liked.value.keys
            val songs = LikedMusicCache.likedSongs.value.takeIf { it.isNotEmpty() }
                ?: withContext(Dispatchers.IO) { LikedMusicCache.load(_activeProfileId.value)?.songs }
                ?: withContext(Dispatchers.IO) { YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull()?.songs }
            val state: UiState<List<Song>> = songs?.filterNot { it.videoId in local }?.takeIf { it.isNotEmpty() }
                ?.let { UiState.Success(it) } ?: UiState.Error(text(R.string.no_tracks_here))
            _detailStack.value = _detailStack.value.map {
                if (it.browseId == YOUTUBE_LIKES && it.songs is UiState.Loading) it.copy(songs = state) else it
            }
        }
    }

    fun loadLibrary() {
        if (!_signedIn.value) return
        val identity = listenerKey()
        _library.value = UiState.Loading
        viewModelScope.launch { fetchLibrary(identity) }
    }

    /** BitChord Audio: YouTube Music's albums shelf as it came, and whose it is. */
    @Volatile private var savedAlbumsShelf: Pair<String?, HomeShelf?>? = kept?.albums

    /** BitChord Audio: the Library's albums again, after your likes or the filter changed. */
    private suspend fun albumsAgain() {
        val identity = listenerKey()
        val saved = savedAlbumsShelf?.takeIf { it.first == identity } ?: return
        val before = (_library.value as? UiState.Success)?.data?.shelves ?: return
        val made = withContext(Dispatchers.Default) {
            runCatching { com.music.bitchord.data.OwnLibrary.withAlbums(before, saved.second, text(R.string.albums)) }.getOrNull()
        } ?: return
        // Onto the page as it is now: a playlist may have changed meanwhile.
        val page = (_library.value as? UiState.Success)?.data ?: return
        if (identity != listenerKey() || made == before) return
        val own = com.music.bitchord.data.OwnLibrary
        val shelves = if (page.shelves === before) made else {
            val albums = own.savedAlbums(made)
            if (albums == null || own.savedAlbums(page.shelves) == null) return
            page.shelves.map { if (own.isAlbumShelf(it.title)) albums else it }
        }
        _library.value = UiState.Success(page.copy(shelves = shelves))
    }

    /**
     * BitChord Audio: your likes and the links to your files as they come in while the app opens,
     * all of them: your albums worked out before were worked out again for each (three times).
     */
    private suspend fun awaitLikes() {
        com.music.bitchord.data.OwnLibrary.awaitUploads()
        withTimeoutOrNull(15_000L) {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            combine(LikedMusicCache.likedIds, com.music.bitchord.data.LocalLikes.liked, com.music.bitchord.data.LocalLikes.links) { a, b, c -> Triple(a.size, b.size, c.size) }
                .debounce(3_000).first()
        }
    }

    /** [likesIn]: a library is on screen already, so your albums wait for all your likes ([awaitLikes]). */
    private suspend fun fetchLibrary(identity: String?, keepOnError: Boolean = false, likesIn: Boolean = false) {
        val next = YtMusicRepository.library().fold(
            onSuccess = { page ->
                // Liked Music is published with just its first page on the tab;
                // the rest of the collection is synced into LikeState here, in
                // this ViewModel's scope, so it is cancelled with the screen and
                // a liked track past the first page still reads as liked.
                page.likedContinuation?.let { token -> syncLikedMusic(identity, token) }
                // BitChord Audio: your own albums and artists among YouTube Music's.
                if (likesIn) awaitLikes()
                savedAlbumsShelf = identity to com.music.bitchord.data.OwnLibrary.savedAlbums(page.shelves)
                val shelves = withContext(Dispatchers.Default) {
                    runCatching { com.music.bitchord.data.OwnLibrary.mergeLibrary(page.shelves, text(R.string.albums), text(R.string.artists)) }.getOrDefault(page.shelves)
                }
                    .let(::withYouTubeLikesCard)
                if (page.isEmpty && shelves.isEmpty()) UiState.Error(text(R.string.library_empty))
                else UiState.Success(page.copy(likedContinuation = null, shelves = shelves))
            },
            onFailure = { UiState.Error(it.friendly()) },
        )
        if (identity == listenerKey() && !(keepOnError && next is UiState.Error)) _library.value = next
    }

    /**
     * Follows Liked Music's continuation chain to exhaustion, seeding each
     * page's ids into [LikeState] so every liked track reads as liked.
     *
     * Scoped to [viewModelScope] — a re-fetch of the library cancels and
     * replaces it, and it dies with the screen. It only ever seeds ids, never
     * retaining the full songs for pages already behind the tab.
     *
     * [identity] is the listener this token belongs to, checked before every
     * page: [LikeState] is a single shared map, not scoped per account, so a
     * sync still in flight when the listener switches must stop rather than
     * go on seeding the old account's likes into the new one's session.
     */
    private fun syncLikedMusic(identity: String?, token: String) {
        // BitChord Audio: the saved Liked Music (kept up to date by its first page after every
        // like) already holds every liked id, so it seeds the hearts instead of walking all
        // ~40 pages again. That walk ran on every library refresh — five in a minute after a
        // few likes changed — and took the memory to 508/512 MB. Without a saved list it is
        // walked once per run.
        val saved = LikedMusicCache.likedIds.value
        if (saved.isNotEmpty()) {
            com.music.bitchord.data.LikeState.seedLiked(saved)
            return
        }
        if (likedWalkedThisRun || likedSyncJob?.isActive == true) return
        likedSyncJob = viewModelScope.launch {
            YtMusicRepository.syncLikedMusic(token) { next ->
                if (identity != listenerKey()) null else YtMusicRepository.moreSongs(next).getOrNull()
            }
            likedWalkedThisRun = true
        }
    }

    @Volatile private var likedWalkedThisRun = false

    /**
     * The account's listening history.
     *
     * Loaded on each visit rather than cached: it is a page whose whole subject
     * is what happened most recently, and one that opened showing the state it
     * was in last time would be answering a different question. Guests get the
     * signed-out message straight away, since there is no account to have a
     * history on.
     */
    fun loadHistory() {
        if (!_signedIn.value) {
            _history.value = UiState.Error(text(R.string.history_sign_in_required))
            return
        }
        val identity = listenerKey()
        _history.value = UiState.Loading
        viewModelScope.launch {
            val next = YtMusicRepository.history().fold(
                onSuccess = { songs ->
                    if (songs.isEmpty()) UiState.Error(text(R.string.history_empty))
                    else UiState.Success(songs)
                },
                onFailure = { UiState.Error(it.friendly()) },
            )
            if (identity == listenerKey()) _history.value = next
        }
    }

    /** Removes a track from the account's listening history via its feedback token. Optimistically removes it from the in-memory list on success; leaves the list untouched on failure. */
    fun removeFromHistory(token: String, onSuccess: () -> Unit = {}, onFailure: (Throwable) -> Unit = {}) {
        viewModelScope.launch {
            YtMusicRepository.removeFromHistory(token).onSuccess {
                // Optimistically remove only the first entry whose feedbackToken matches, so the list updates immediately without a loading flash
                val current = _history.value
                if (current is UiState.Success) {
                    _history.value = current.copy(data = current.data.filterNot { it.feedbackToken == token })
                }
                // Invalidate the in-memory history cache so the next load fetches fresh data from YouTube
                YtMusicRepository.invalidateHistoryCache()
                onSuccess()
            }.onFailure {
                // Keep the existing history list untouched — do NOT replace it with an error
                Log.w("BitChord", "removeFromHistory failed: ${it.message}")
                onFailure(it)
            }
        }
    }

    /** Recent searches, kept on device as rich entity records. */
    // BitChord Audio: a series opened before is listed with the title and icon it has now.
    val searchHistory: StateFlow<List<SearchHistoryEntity>> =
        combine(SearchHistory.recent, com.music.bitchord.data.catalog.SeriesDisplay.version) { recent, _ ->
            recent.map { e ->
                if (!com.music.bitchord.data.catalog.SeriesCatalog.isPage(e.id) || "#album/" in e.id) return@map e
                val entry = com.music.bitchord.data.catalog.SeriesCatalog.entryOf(e.id) ?: return@map e
                e.copy(title = entry.title, artworkUrl = entry.icon ?: entry.image ?: e.artworkUrl)
            }
        }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.Eagerly, SearchHistory.recent.value)

    /**
     * Records a full entity payload in the history — used when the user taps
     * a suggestion, result row, or typeahead card so the recents list shows
     * real artwork and metadata instead of raw text.
     */
    fun recordEntity(entity: SearchHistoryEntity) = SearchHistory.record(entity)

    /**
     * Records a track entity from a search hit.
     * Checks _typeaheadResults first (live media while typing), then _results
     * (committed search). Falls back to recording the raw query if no song data
     * is available.
     */
    fun recordSearch() {
        val q = _query.value.trim()
        if (q.isEmpty()) return
        // Prefer typeahead results — they are live and always available while typing.
        val fromTypeahead = _typeaheadResults.value.firstOrNull {
            it is SearchResult.TopTrack || it is SearchResult.Track
        }
        if (fromTypeahead is SearchResult.Track) {
            recordEntity(SearchHistoryEntity(
                id = fromTypeahead.song.videoId,
                title = fromTypeahead.song.title,
                subtitle = listOfNotNull(fromTypeahead.song.artist).joinToString(" · "),
                artworkUrl = fromTypeahead.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
            return
        }
        if (fromTypeahead is SearchResult.TopTrack) {
            recordEntity(SearchHistoryEntity(
                id = fromTypeahead.song.videoId,
                title = fromTypeahead.song.title,
                subtitle = listOfNotNull(fromTypeahead.song.artist).joinToString(" · "),
                artworkUrl = fromTypeahead.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
            return
        }
        // Fall back to committed search results.
        val topResult = (_results.value as? UiState.Success)?.data?.firstOrNull {
            it is SearchResult.TopTrack || it is SearchResult.Track
        }
        if (topResult is SearchResult.Track) {
            recordEntity(SearchHistoryEntity(
                id = topResult.song.videoId,
                title = topResult.song.title,
                subtitle = listOfNotNull(topResult.song.artist).joinToString(" · "),
                artworkUrl = topResult.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
        } else if (topResult is SearchResult.TopTrack) {
            recordEntity(SearchHistoryEntity(
                id = topResult.song.videoId,
                title = topResult.song.title,
                subtitle = listOfNotNull(topResult.song.artist).joinToString(" · "),
                artworkUrl = topResult.song.thumbnailUrl,
                entityType = EntityType.TRACK,
            ))
        } else {
            // Fallback: record as a raw-text entity for backwards compatibility
            recordEntity(SearchHistoryEntity(
                id = "q:$q",
                title = q,
                subtitle = "",
                artworkUrl = null,
                entityType = EntityType.TRACK,
            ))
        }
    }

    /**
     * Runs a term the user picked out of a list rather than typed — a recent
     * search, or one of [suggestions] — and floats it to the top of the
     * history. Picking is as deliberate as submitting, so it searches on the
     * spot.
     *
     * Recording happens downstream via [recordSearch] when the user actually
     * interacts with a result (taps a song, album, or artist card), which
     * ensures the saved entity carries real artwork and metadata instead of
     * a blank placeholder.
     */
    fun searchFor(term: String) {
        _query.value = term
        searchSubmitted = true
        _suggestions.value = emptyList()
        _typeaheadResults.value = emptyList()
        _typeaheadSeries.value = emptyList()
        _typeaheadOwn.value = null
        // Signed in, like any search the user commits to: an anonymous search
        // ranks by what is popular, not by what this account listens to. A
        // term picked here is a whole query, the same one YouTube Music's own
        // app files in history when its suggestion is tapped.
        runSearch()
    }

    fun removeSearch(id: String) = SearchHistory.remove(id)

    fun clearSearchHistory() = SearchHistory.clear()

    fun onQueryChange(newValue: String) {
        _query.value = newValue
        if (newValue.isBlank()) {
            searchSubmitted = false
            _suggestions.value = emptyList()
            _typeaheadResults.value = emptyList()
            _typeaheadSeries.value = emptyList()
            _typeaheadOwn.value = null
            _results.value = null
            addonSearchJob?.cancel()
            _addonResults.value = null
            // The list is about to switch from search results to recent
            // searches (or the empty state) — without this it can keep
            // whatever scroll offset the results list was left at, landing
            // the new, much shorter list somewhere other than the top.
            _searchScrollReset.value += 1
            return
        }
        // Reset the submission gate so typeahead pipelines fire again.
        searchSubmitted = false
        // The Library source answers from the device on every keystroke (see
        // [libraryResults]); YouTube's completions have nothing to add to it.
        if (_searchSource.value != SearchSource.YOUTUBE) return
        // While typing, surface text completions — the pipeline already feeds
        // them through [suggestRequests] and publishes results via typeahead.
        suggestRequests.tryEmit(newValue)
    }

    /**
     * Commits the current query text: clears suggestions/typeahead, runs the
     * full search, and records the term in history for future recall.
     */
    fun submitSearch() {
        val q = _query.value.trim()
        if (q.isEmpty() || _searchSource.value == SearchSource.LIBRARY) return
        searchSubmitted = true
        _suggestions.value = emptyList()
        _typeaheadResults.value = emptyList()
        _typeaheadSeries.value = emptyList()
        _typeaheadOwn.value = null
        if (_searchSource.value == SearchSource.ADDONS) {
            runAddonSearch(q)
            return
        }
        runSearch(refresh = true)
    }

    /**
     * Asks every enabled addon for [q] in parallel. A slow or failing addon
     * only costs its own rows; the list is the rest of them, round-robin so
     * no single catalogue buries the others.
     */
    private fun runAddonSearch(q: String) {
        SearchHistory.recordAddonQuery(q)
        addonSearchJob?.cancel()
        _searchScrollReset.value += 1
        // Every enabled addon, including ones the connection's quality setting
        // skips for playback: their rows are still worth seeing, and the
        // search page dims them and says why on a tap — see `isBlocked` there.
        val addons = SourceRegistry.active().filterIsInstance<AddonSource>()
        if (addons.isEmpty()) {
            _addonResults.value = UiState.Error(text(R.string.search_addons_none))
            return
        }
        _addonResults.value = UiState.Loading
        addonSearchJob = viewModelScope.launch {
            val perAddon = coroutineScope {
                addons.map { addon ->
                    async {
                        withTimeoutOrNull(ADDON_SEARCH_TIMEOUT_MS) {
                            runCatching { addon.search(q, limit = ADDON_SEARCH_LIMIT) }.getOrDefault(emptyList())
                        } ?: emptyList()
                    }
                }.map { it.await() }
            }
            val merged = buildList {
                val longest = perAddon.maxOfOrNull { it.size } ?: 0
                for (i in 0 until longest) perAddon.forEach { rows -> rows.getOrNull(i)?.let(::add) }
            }
            _addonResults.value = UiState.Success(merged)
        }
    }

    /**
     * Points the Search tab at YouTube Music or at the Local Music folder.
     *
     * The query carries over: whatever is in the field is answered again by
     * the source just picked, so flipping is a way to compare the two rather
     * than a reset.
     */
    fun setSearchSource(source: SearchSource) {
        if (_searchSource.value == source) return
        _searchSource.value = source
        _suggestions.value = emptyList()
        _typeaheadResults.value = emptyList()
        _typeaheadSeries.value = emptyList()
        _typeaheadOwn.value = null
        _searchScrollReset.value += 1
        when (source) {
            SearchSource.LIBRARY -> loadLibrarySongs()
            SearchSource.YOUTUBE -> submitSearch()
            SearchSource.ADDONS -> if (_query.value.isNotBlank()) submitSearch()
        }
    }

    /**
     * Reads the Local Music folder for the Library source. Re-read on every
     * switch to it, so files added since — or a permission granted since —
     * are in the next answer; the last list stays up meanwhile.
     */
    fun loadLibrarySongs() {
        viewModelScope.launch {
            val context = getApplication<Application>()
            _librarySongs.value = if (!LocalMediaRepository.hasStoragePermission(context)) {
                UiState.Error(text(R.string.storage_required_read))
            } else {
                runCatching { LocalMediaRepository.getLocalMusic(context) }.fold(
                    onSuccess = { songs ->
                        if (songs.isEmpty()) UiState.Error(text(R.string.no_local_audio_found))
                        else UiState.Success(songs)
                    },
                    onFailure = { UiState.Error(text(R.string.no_local_audio_found)) },
                )
            }
        }
    }

    fun onFilterChange(value: SearchFilter) {
        if (_filter.value == value) return
        _filter.value = value
        searchSubmitted = true
        // A tab already fetched for this query is shown from the cache rather
        // than asked again; one that has not been is fetched signed in, so its
        // ranking is the account's like the rest of the search.
        runSearch()
    }

    /**
     * A search asked for, as a request the pipeline below decides what to do
     * with.
     *
     * [requestId] is what makes a late answer harmless: a response is only
     * written to the screen if its id is still the newest one asked for.
     *
     * [refresh] sends the request even when this exact query is cached: an
     * explicit submit is what files the query in the account's history, and
     * what the user reaches for to get a fresh answer.
     */
    private data class SearchRequest(
        val query: String,
        val filter: SearchFilter,
        val requestId: Long,
        val refresh: Boolean = false,
    )

    private fun cacheKey(query: String, filter: SearchFilter) = "${filter.name}:$query"

    /**
     * The results of the longest earlier query this one starts with — near
     * enough to leave up while the narrower search runs.
     */
    private fun prefixMatch(query: String, filter: SearchFilter): List<SearchResult>? {
        val prefix = "${filter.name}:"
        return searchCache.snapshot()
            .filterKeys { it.startsWith(prefix) && query.startsWith(it.removePrefix(prefix), true) }
            .maxByOrNull { it.key.length }
            ?.value
            ?.rows
    }

    private fun runSearch(refresh: Boolean = false) {
        val query = _query.value
        if (query.isBlank()) {
            // Nothing in flight can still be waiting to overwrite this: the
            // id it would be checked against has already moved past it.
            newestRequestId.incrementAndGet()
            searchSession = null
            _searchLoadingMore.value = false
            _results.value = null
            return
        }
        val id = newestRequestId.incrementAndGet()
        _searchScrollReset.value += 1
        searchSession = null
        _searchLoadingMore.value = false
        searchRequests.tryEmit(SearchRequest(query, _filter.value, id, refresh))
    }

    /**
     * The search pipeline, started once and left running for the lifetime of
     * the view model.
     *
     * The point of it being one long-lived collector is that a new search no
     * longer cancels the request before it out of a fresh coroutine.
     * Cancelling a call mid-flight tears down its socket, and on a pooled HTTP
     * client that is felt by whatever picks that connection up next — which is
     * how one search could end in "Software caused connection abort" for a
     * request that was never itself in any trouble.
     *
     * There is no debounce here any more, and nothing to absorb: a search is
     * only ever asked for by a deliberate act — the search button, a
     * suggestion or history row, a filter tab — so the request that arrives is
     * already the one the user meant, and making them wait out a timer for it
     * would be a delay with nothing behind it. Typing asks
     * [startSuggestPipeline] for completions instead and leaves the results
     * alone.
     */
    private fun startSearchPipeline() = viewModelScope.launch {
        searchRequests
            .collectLatest { request ->
                val key = cacheKey(request.query, request.filter)
                // Something to look at immediately: the exact answer if this
                // query has been run before, otherwise the closest earlier
                // one. Only fall back to a spinner with neither.
                val exact = searchCache.get(key)
                val cached = exact?.rows ?: prefixMatch(request.query, request.filter)
                _results.value = cached?.let { UiState.Success(it) } ?: UiState.Loading
                // An explicit submit still has to reach the server even when
                // the same query is cached: that call is what records it in
                // the account's history.
                if (exact != null && !request.refresh) {
                    searchSession = SearchSession(key, request.requestId, request.filter, exact.continuation)
                    return@collectLatest
                }

                if (request.filter.requiresAuth && !_signedIn.value) {
                    _results.value = UiState.Error(text(R.string.library_sign_in_description))
                    return@collectLatest
                }

                // Search is YouTube's alone. A module is a *substitution*
                // layer, not a catalogue to browse: it never has cover art,
                // radio, related tracks or an album page, so its rows arrived
                // in the results list looking like YouTube's and then behaved
                // nothing like them. Every track found here takes the ordinary
                // YouTube path and is handed to the module at playback time —
                // see [SourceResolver.substituteForYouTube] — which upgrades
                // the ones it holds without any of them having to be a
                // separate row to pick between.
                // BitChord Audio: your own music searched at the same time, not after YouTube.
                // BitChord Audio: the series, games and artists of your library's catalog.
                val seriesAsync = viewModelScope.async(Dispatchers.IO) {
                    runCatching {
                        withTimeoutOrNull(3_000) { com.music.bitchord.data.catalog.SeriesCatalog.refresh() }
                        com.music.bitchord.data.catalog.SeriesCatalog.search(request.query)
                    }.getOrDefault(emptyList())
                }
                val ownAsync = viewModelScope.async(Dispatchers.Default) {
                    runCatching {
                        val downloaded = com.music.bitchord.download.Downloads.savedMetadataSongs()
                        com.music.bitchord.data.OwnLibrary.search(request.query, downloaded)
                    }.getOrNull()
                }
                // Signed in whenever there is an account: YouTube ranks a
                // search by the listener's history, and an anonymous one is
                // what filled results with songs the user never plays.
                val result = YtMusicRepository.searchPage(request.query, request.filter, anonymous = false)
                // A search that has been superseded shouldn't land on screen,
                // whether it succeeded or failed.
                if (request.requestId != newestRequestId.get()) return@collectLatest
                // BitChord Audio: your own music answers too (pCloud, uploads, downloads) — in
                // the same list, after the top result, each only when YouTube Music hasn't it
                // already; and on its own when YouTube can't be reached.
                val own = kotlinx.coroutines.withTimeoutOrNull(4_000) { ownAsync.await() }.also { if (it == null) ownAsync.cancel() }
                if (request.requestId != newestRequestId.get()) return@collectLatest
                val series = if (request.filter == SearchFilter.ALL || request.filter == SearchFilter.ARTISTS) {
                    kotlinx.coroutines.withTimeoutOrNull(2_500) { seriesAsync.await() }.orEmpty()
                } else emptyList()
                val seriesRows = series.map(::seriesRow)
                // YouTube Music's albums that are yours too are one row, among yours.
                fun ownAlbums(yt: List<SearchResult>) = com.music.bitchord.data.SearchAlbums.merge(
                    own?.albums.orEmpty().takeIf { request.filter == SearchFilter.ALL || request.filter == SearchFilter.ALBUMS }.orEmpty(),
                    yt.mapNotNull { (it as? SearchResult.Browse)?.item },
                )
                fun ownRows(albums: List<com.music.bitchord.data.model.BrowseItem>): List<SearchResult> {
                    if (own == null) return seriesRows
                    // BitChord Audio: "All" is SearchFilter.ALL, not null — your music was left out of it.
                    val all = request.filter == SearchFilter.ALL
                    val wantSongs = all || request.filter == SearchFilter.SONGS
                    val songs = if (wantSongs) own.songs.take(if (all) 8 else 40).map { SearchResult.Track(it) } else emptyList()
                    return seriesRows + albums.map { SearchResult.Browse(it) } + songs
                }
                _results.value = result.fold(
                    onSuccess = { page ->
                        val albums = withContext(Dispatchers.Default) { ownAlbums(page.rows) }
                        val extra = ownRows(albums.mine)
                        if (extra.isEmpty()) {
                            published(page, key, request.requestId)
                        } else {
                            // Yours first; YouTube's copies of the same songs left out below.
                            val mine = extra.mapNotNull { (it as? SearchResult.Track)?.song }
                            val rest = page.rows.filter { r ->
                                if (r is SearchResult.Browse) return@filter r.item.browseId !in albums.taken
                                val s = (r as? SearchResult.Track)?.song ?: (r as? SearchResult.TopTrack)?.song
                                s == null || mine.none { m -> m.videoId == s.videoId || com.music.bitchord.data.OwnLibrary.sameSong(m, s) }
                            }.map { r ->
                                // YouTube's top song is not on top of yours: it joins the songs after them.
                                if (mine.isNotEmpty() && r is SearchResult.TopTrack) SearchResult.Track(r.song) else r
                            }
                            published(page.copy(rows = extra + rest), key, request.requestId)
                        }
                    },
                    onFailure = { failure ->
                        val extra = ownRows(ownAlbums(emptyList()).mine)
                        if (extra.isNotEmpty()) UiState.Success(extra) else UiState.Error(failure.friendly())
                    },
                )
            }
    }

    /**
     * Continues the visible search only when the list reaches its end. This is
     * deliberately separate from the first-page request: waiting for every
     * continuation was the reason a search sat on a spinner for seconds.
     */
    fun loadMoreSearchResults() {
        val session = searchSession ?: return
        val token = session.continuation ?: return
        if (_searchLoadingMore.value) return
        _searchLoadingMore.value = true
        viewModelScope.launch {
            val next = YtMusicRepository.searchContinuation(token, session.filter)
            val stillCurrent = searchSession == session && session.requestId == newestRequestId.get()
            if (stillCurrent) {
                next.onSuccess { page ->
                    val current = (_results.value as? UiState.Success)?.data.orEmpty()
                    val merged = (current + page.rows).distinctBy(::searchResultKey)
                    searchCache.put(session.key, SearchCacheEntry(merged, page.continuation))
                    searchSession = session.copy(continuation = page.continuation)
                    _results.value = UiState.Success(merged)
                }
                _searchLoadingMore.value = false
            }
        }
    }

    /**
     * The typeahead pipeline, alongside [startSearchPipeline] and for the same
     * structural reason — one long-lived collector rather than a coroutine per
     * keystroke, so a lookup the user has typed past doesn't take a pooled
     * socket down with it.
     *
     * This one *does* debounce, and that isn't the timer that was taken off the
     * search. It's two orders of magnitude shorter, and it's paid for by the
     * request behind it being a few hundred bytes rather than a full page of
     * results — a burst of keystrokes shouldn't each cost a round trip, but the
     * gap has to be short enough that the list is up before the next letter is
     * typed. Nothing is waiting on it either way: the row the user typed is
     * already on screen from the keystroke itself.
     *
     * A failure is left on the floor. There is no worthwhile way to report
     * "couldn't suggest anything" in a list of suggestions, and the typed text
     * is standing there as a working first row regardless.
     */
    @OptIn(FlowPreview::class)
    private fun startSuggestPipeline() = viewModelScope.launch {
        // Whether a list for [input] is still wanted. False once the field has
        // moved on: typed further, or searched — which empties [_suggestions],
        // and a late answer writing to it would reopen the suggestions over
        // the results the user is by then reading.
        fun stillWanted(input: String) = _query.value == input && !searchSubmitted

        suggestRequests
            .debounce(SUGGEST_DEBOUNCE_MS)
            .collectLatest { input ->
                if (!stillWanted(input)) return@collectLatest
                val fetched = YtMusicRepository.searchSuggestions(input).getOrNull()
                    ?: return@collectLatest
                // Asked again on the way back; the field is live throughout.
                if (!stillWanted(input)) return@collectLatest
                _suggestions.value = listOf(input) +
                    fetched.filterNot { it.equals(input, ignoreCase = true) }
            }
    }

    /**
     * Parallel pipeline that fetches live media results (tracks, artists,
     * albums) for the current query text. Runs alongside [startSuggestPipeline]
     * with its own debounce so a fast typist doesn't saturate the network.
     */
    @OptIn(FlowPreview::class)
    private fun startTypeaheadMediaPipeline() = viewModelScope.launch {
        suggestRequests
            .debounce(TYPEAHEAD_MEDIA_DEBOUNCE_MS)
            .collectLatest { input ->
                if (input.isBlank()) {
                    _typeaheadResults.value = emptyList()
                    return@collectLatest
                }
                // Only show media results while the user is still typing — not
                // reading committed search results. The query-text check on its
                // own isn't enough: a late suggestion callback can repopulate
                // _suggestions after submission, and we must not re-open the
                // typeahead dropdown under an already-committed search.
                if (searchSubmitted) {
                    _typeaheadResults.value = emptyList()
                    return@collectLatest
                }
                val result = YtMusicRepository.searchTypeahead(input).getOrNull()
                // If the field moved on, drop the result silently.
                if (_query.value != input) {
                    _typeaheadResults.value = emptyList()
                    return@collectLatest
                }
                // Cap results so the dropdown doesn't grow unbounded.
                _typeaheadResults.value = result?.rows.orEmpty().take(TYPEAHEAD_MAX_RESULTS)
            }
    }

    /**
     * BitChord Audio: the library's series, listed while their name is typed. What the phone
     * keeps answers at once, without waiting for YouTube (or without a connection); then again
     * if pCloud had a newer index, title or icon.
     */
    @OptIn(FlowPreview::class)
    private fun startTypeaheadSeriesPipeline() = viewModelScope.launch {
        var warmUp: Job? = null
        suggestRequests
            .debounce(TYPEAHEAD_SERIES_DEBOUNCE_MS)
            .collectLatest { input ->
                suspend fun show() {
                    val rows = com.music.bitchord.data.catalog.SeriesCatalog.searchTyped(input).map(::seriesRow)
                    if (_query.value != input || searchSubmitted) return
                    _typeaheadSeries.value = rows
                    // The dropdown is up while there are suggestions; the text as typed is the first of them.
                    if (rows.isNotEmpty() && _suggestions.value.isEmpty()) _suggestions.value = listOf(input)
                }
                show()
                // On its own, so that the next letter doesn't cut it short.
                val warming = warmUp?.takeIf { it.isActive }
                    ?: viewModelScope.launch(Dispatchers.IO) { com.music.bitchord.data.catalog.SeriesCatalog.warmUp() }
                        .also { warmUp = it }
                warming.join()
                show()
            }
    }

    /**
     * BitChord Audio: your own music, listed while its name is typed: all of it is on the phone, so
     * it doesn't wait for YouTube. The library's names first, then your likes as soon as they are ready.
     */
    @OptIn(FlowPreview::class)
    private fun startTypeaheadOwnPipeline() = viewModelScope.launch {
        suggestRequests
            .debounce(TYPEAHEAD_SERIES_DEBOUNCE_MS)
            .collectLatest { input ->
                suspend fun show() {
                    val found = withContext(Dispatchers.IO) {
                        runCatching { com.music.bitchord.data.TypedSearch.find(input, text(R.string.series_kind_artist)) }
                            .onFailure { com.music.bitchord.data.TrackLog.w("BitChord", "typed '$input': $it") }.getOrNull()
                    }
                    if (_query.value != input || searchSubmitted) return
                    _typeaheadOwn.value = found
                    if (found != null && _suggestions.value.isEmpty()) _suggestions.value = listOf(input)
                }
                val ready = com.music.bitchord.data.TypedSearch.ready
                if (!ready) show()
                withContext(Dispatchers.Default) { com.music.bitchord.data.TypedSearch.warmUp() }
                show()
            }
    }

    /** BitChord Audio: a series, game or artist of the catalog as a search row, with its round icon (or its cover). */
    private fun seriesRow(e: com.music.bitchord.data.catalog.SeriesCatalog.Entry): SearchResult.Browse =
        SearchResult.Browse(
            com.music.bitchord.data.model.BrowseItem(
                e.browseId, e.title,
                // The native name, years and seasons, as an artist's row has its own line.
                listOfNotNull(seriesLabel("kind:${e.kind}"), e.detail ?: text(R.string.series_in_library)).joinToString(" · "),
                e.icon ?: e.image, BrowseType.ARTIST, e.names,
            ),
        )

    /** Caches and publishes the initial result page without waiting for later pages. */
    private fun published(
        page: YtMusicRepository.SearchPage,
        key: String,
        requestId: Long,
    ): UiState<List<SearchResult>> {
        val rows = page.rows
        if (rows.isEmpty()) return UiState.Error(text(R.string.no_results))
        searchCache.put(key, SearchCacheEntry(rows, page.continuation))
        searchSession = SearchSession(key, requestId, _filter.value, page.continuation)
        prefetchTopResult(rows)
        return UiState.Success(rows)
    }

    private fun searchResultKey(row: SearchResult): String = when (row) {
        is SearchResult.TopTrack -> "v:${row.song.videoId}"
        is SearchResult.Track -> "v:${row.song.videoId}"
        is SearchResult.Browse -> "b:${row.item.browseId}"
    }

    /**
     * The enabled non-YouTube sources, asked at the same time and returned
     * split at YouTube's own place in the order.
     *
     * The split is what makes the Sources screen's ordering visible where it
     * matters most. A library server ranked above YouTube puts its own copies
     * at the top of the results — which is the whole point of ranking it there —
     * and one ranked below appears under them instead.
     *
     * Only the Songs filter fans out: albums, artists and playlists are
     * browse-shaped, and [MusicSource] deliberately answers for tracks only.
     *
     * Asked of the playback list rather than every enabled source, so a result
     * offered here is one this connection's ceiling would actually let play —
     * a row that can only be tapped into a YouTube stream is a lie about where
     * the track is coming from.
     */
    private suspend fun sourceResults(
        query: String,
        filter: SearchFilter,
    ): Pair<List<SearchResult>, List<SearchResult>> = coroutineScope {
        if (filter != SearchFilter.SONGS) return@coroutineScope emptyList<SearchResult>() to emptyList()
        val active = SourceRegistry.activeForPlayback()
        val youtubeRank = active.indexOfFirst { it.kind == SourceKind.YOUTUBE }
            .let { if (it < 0) active.size else it }

        val answers = active
            .filter { it.kind != SourceKind.YOUTUBE }
            .map { source ->
                source to async {
                    // Per-source, so one slow or unreachable server delays the
                    // results by at most this much rather than for as long as
                    // its socket takes to give up.
                    runCatching {
                        withTimeout(SOURCE_SEARCH_TIMEOUT_MS) { source.search(query, SOURCE_SEARCH_LIMIT) }
                    }.getOrDefault(emptyList())
                }
            }

        val above = mutableListOf<SearchResult>()
        val below = mutableListOf<SearchResult>()
        answers.forEach { (source, job) ->
            val rows = job.await().map { SearchResult.Track(it) }
            val rank = active.indexOfFirst { it.configId == source.configId }
            if (rank in 0 until youtubeRank) above += rows else below += rows
        }
        above to below
    }

    /**
     * Warms the stream URL for the top song result the instant results land,
     * not when it's tapped. [AudioCache] gives a head start to whatever's
     * already queued; a fresh search has nothing queued yet, and the top
     * result is overwhelmingly what gets tapped — see [play][MainActivity.play].
     * The exact search result is warmed because video tracks now play their
     * own audio by default; catalogue matching is only requested manually.
     */
    private fun prefetchTopResult(rows: List<SearchResult>) {
        val song = rows.firstNotNullOfOrNull {
            when (it) {
                is SearchResult.TopTrack -> it.song
                is SearchResult.Track -> it.song
                is SearchResult.Browse -> null
            }
        } ?: return
        // Direct Source Stream fetches nothing before it is played. Warming
        // here would also pin JioSaavn's quick answer ahead of the addon.
        if (DirectSourceGate.isActive()) return
        viewModelScope.launch {
            runCatching {
                val audio = song
                // A source-backed row resolves through its own source already
                // and never takes the YouTube path — warming either half of
                // this for one would be work nothing asks for.
                if (SourceRegistry.parseTrackKey(audio.videoId) != null) return@runCatching
                // JioSaavn first, on the same reasoning as the queue's
                // read-ahead: it is the copy that will actually be played if it
                // has the track, so warming YouTube's URL instead warms the one
                // that loses. Pinned through [StreamChoice] so playback opens
                // this very stream rather than racing for it again — see
                // [SourceResolver.prefetchSubstitute], which requires it.
                val warmed = SourceResolver.prefetchSubstitute(
                    TrackMatcher.Target(
                        title = audio.title,
                        artist = audio.artist,
                        durationSec = TrackMatcher.secondsOf(audio.durationText),
                        album = audio.albumName,
                        isExplicit = audio.isExplicit,
                        isVideo = audio.isVideo,
                    ),
                )
                if (warmed != null) {
                    StreamChoice.remember(audio.videoId, warmed, substituted = true)
                    return@runCatching
                }
                // Disabled, or hasn't got it: the tap path falls back to
                // YouTube, so that is what is worth having ready.
                StreamResolver.resolve(audio.videoId)
            }
        }
    }

    companion object {
        /** BitChord Audio: Home and the Library of the screen last closed, while the app lives on. */
        @Volatile private var lastScreens: Kept? = null
        private const val SERIES_KEPT = 4
        private const val LIKES_PLACED_MS = 60_000L
        private const val SCREENS_FILE = "screens.bin"
        private const val KEPT_FRESH_MS = 10 * 60_000L

        /** YouTube Music's own Liked Music cover. */
        /** BitChord Audio: the page of YouTube Music's own liked songs ("Me gusta"). */
        const val YOUTUBE_LIKES = "bitchord:youtube-likes"
        private const val LIKED_MUSIC_ART = "https://www.gstatic.com/youtube/media/ytm/images/pbg/liked-music-@576.png"
        /** Today's Top Picks row, kept so the next launch paints it before any request. */
        private const val TOP_PICKS_FILE = "top_picks_v4.json"

        /** Per-addon budget for the Addons search tab; a slow addon is left out, not waited on. */
        private const val ADDON_SEARCH_TIMEOUT_MS = 12_000L
        private const val ADDON_SEARCH_LIMIT = 20

        /** How many Spotify tracks are looked up on YouTube Music at once. */
        private const val SPOTIFY_MATCH_PARALLELISM = 6

        /**
         * How long a keystroke waits before the typeahead is asked about it.
         *
         * Not the search's timer — searches aren't on a timer any more. This
         * one only stops a fast typist spending a round trip per letter, so it
         * wants to be as short as it can be while still collapsing a burst:
         * long enough that "cold" isn't four lookups, short enough that the
         * list is up by the time the thumb has left the key.
         */
        const val SUGGEST_DEBOUNCE_MS = 180L

        /**
         * Debounce for the parallel media-search pipeline. Slightly longer than
         * text suggestions so it doesn't fire on every single keystroke — a
         * full search is heavier than a suggestion request, and the UI only
         * needs a few results to fill the dropdown.
         */
        const val TYPEAHEAD_MEDIA_DEBOUNCE_MS = 350L

        /** BitChord Audio: the series are read from the phone, so they hardly wait. */
        const val TYPEAHEAD_SERIES_DEBOUNCE_MS = 60L

        /**
         * Maximum number of live media results shown in the typeahead dropdown.
         * Enough to give variety without making the list unscrollable.
         */
        const val TYPEAHEAD_MAX_RESULTS = 15

        const val SEARCH_CACHE_ENTRIES = 100

        /**
         * How long any one source gets to answer a search.
         *
         * Short on purpose: these run alongside the YouTube search, and their
         * only job is to be *there* when it lands. A home server reached over
         * a VPN that takes eight seconds has effectively not answered, and
         * holding the whole result list for it would make search feel worse
         * for the sake of results the user can still get by searching again.
         */
        const val SOURCE_SEARCH_TIMEOUT_MS = 4000L

        /** Enough to be worth scrolling, short enough not to bury YouTube's own rows. */
        const val SOURCE_SEARCH_LIMIT = 12

        /**
         * What a page with an empty listing says.
         *
         * Named because it is a state one can be got *out* of, not just a
         * message: an own playlist with nothing in it lands here, and adding the
         * first track to it has to be able to tell "this page is empty" apart
         * from "this page failed to load" — see [appendToOpenPlaylist].
         */

        /**
         * What a downloaded playlist's page says once the files under it are
         * gone.
         *
         * A record here outlives the folder it names — the user is expected to
         * manage Downloads with a file manager — so this is a state its page has
         * to be able to reach, not an error. Named because three places say it:
         * the page, its refresh, and the long-press menu that queues it without
         * opening it.
         */

        fun browseTypeOf(browseId: String, fallback: BrowseType = BrowseType.OTHER): BrowseType = when {
            // Built for playlists, but an album downloaded whole opens through
            // the same prefix, and its page should read as the album it is.
            browseId.startsWith(Downloads.PLAYLIST_PREFIX) ->
                Downloads.recordIdOf(browseId)
                    ?.let { Downloads.collections.value[it] }
                    ?.takeIf { !it.playlist }
                    ?.let { BrowseType.ALBUM }
                    ?: BrowseType.PLAYLIST
            browseId.startsWith(LocalGroups.PREFIX) -> LocalGroups.typeOf(browseId) ?: fallback
            browseId.startsWith(OfflinePlaylists.PREFIX) -> BrowseType.PLAYLIST
            browseId.startsWith("UC") -> BrowseType.ARTIST
            com.music.bitchord.data.library.Releases.isFolderAlbum(browseId) -> BrowseType.ALBUM
            browseId.startsWith("MPREb") || browseId.startsWith("VLOLAK") || browseId.startsWith("OLAK") -> BrowseType.ALBUM
            browseId.startsWith("VL") || browseId.startsWith("PL") -> BrowseType.PLAYLIST
            else -> fallback
        }
    }

    /**
     * A remote file library behind a `local:` page: how to list it and what
     * an empty listing says. One entry per library keeps the detail loader,
     * the refresher and the queue collector from each repeating the switch —
     * a third library adds one line here and nothing anywhere else.
     */
    private data class RemoteLibrary(
        val emptyRes: Int,
        val songs: suspend () -> List<Song>,
    )

    private fun remoteLibrary(browseId: String): RemoteLibrary? = when (browseId) {
        com.music.bitchord.data.webdav.WebDavConfig.BROWSE_ID ->
            RemoteLibrary(
                R.string.webdav_empty,
                com.music.bitchord.data.webdav.WebDavRepository::getSongs,
            )
        com.music.bitchord.data.smb.SmbConfig.BROWSE_ID ->
            RemoteLibrary(
                R.string.smb_empty,
                com.music.bitchord.data.smb.SmbRepository::getSongs,
            )
        // BitChord Audio: pCloud, the phone and YouTube in one list.
        com.music.bitchord.data.MergedLibrary.BROWSE_ID ->
            RemoteLibrary(R.string.merged_empty) {
                com.music.bitchord.data.MergedLibrary.songs(getApplication(), youtubeLibrarySongs())
            }
        else -> null
    }

    /** BitChord Audio: your YouTube Music side of the merged library — Liked Music and library songs. */
    private fun youtubeLibrarySongs(): List<Song> {
        val liked = LikedMusicCache.load(_activeProfileId.value)?.songs.orEmpty()
        val library = (_library.value as? UiState.Success)?.data
        return liked + library?.likedSongs.orEmpty() + library?.librarySongs.orEmpty()
    }

    private suspend fun remoteSongsState(remote: RemoteLibrary): UiState<List<Song>> =
        com.music.bitchord.data.remote.RemoteListing.state(runCatching { remote.songs() }, text(remote.emptyRes))

    /**
     * Re-reads an open remote-library page after its server settings change.
     * A no-op when the page isn't open — the next visit lists fresh anyway.
     */
    private fun reloadRemoteDetail(browseId: String) {
        if (_detailStack.value.any { page -> page.browseId == browseId }) {
            reloadLocalDetail(browseId)
        }
    }

    /**
     * BitChord Audio: the album [id] that [song] was found on. A song that names no album leaves the
     * title empty until the page says its own: the song's title is never an album's.
     */
    fun openAlbumOf(id: String, song: Song) {
        // BitChord Audio: an album page keeps its own fixed release cover, never the cover
        // of the currently playing song (which may be a single's cover or a song override).
        val albumCover = runCatching { com.music.bitchord.data.library.Releases.cachedAlbum(id)?.thumbnail }.getOrNull()
        openDetail(id, song.albumName.orEmpty().trim(), song.artist, albumCover, BrowseType.ALBUM)
    }

    fun openDetail(
        browseId: String,
        title: String,
        subtitle: String = "",
        thumbnailUrl: String? = null,
        type: BrowseType = BrowseType.OTHER,
    ) {
        // BitChord Audio: an album of yours the artist's page lays out: that page, whatever id it came by.
        runCatching { com.music.bitchord.data.library.ArtistPages.pageOf(browseId) }.getOrNull()?.let { page ->
            openDetail(page, title, subtitle, thumbnailUrl, type)
            return
        }
        // A fast double tap used to push two identical loading pages and launch
        // two identical browse requests. Besides wasting the connection, both
        // completions then raced to update every matching browse id in the
        // stack. The page is pushed synchronously, so this closes that window
        // without suppressing a deliberate revisit after the first page loads.
        if (_detailStack.value.lastOrNull()?.let {
                it.browseId == browseId && it.songs is UiState.Loading
            } == true
        ) return
        // BitChord Audio: the downloads of Liked Music are not a second list: only the songs with a
        // file, un-liked ones too, every file looked for at each opening. It is the one list.
        if (_signedIn.value && Downloads.recordIdOf(browseId) in LikedMusicCache.IDS) {
            openDetail(YtMusicRepository.LIKED_MUSIC, likedMusicCard.title, likedMusicCard.subtitle, likedMusicCard.thumbnailUrl, type)
            return
        }
        if (browseId.startsWith(SPOTIFY_PAGE_PREFIX)) {
            openSpotifyPage(browseId, title, subtitle, thumbnailUrl)
            return
        }
        if (browseId == YOUTUBE_LIKES) {
            openYouTubeLikes(title, thumbnailUrl)
            return
        }
        if (com.music.bitchord.data.catalog.SeriesCatalog.isPage(browseId)) {
            openSeriesPage(browseId, title, subtitle, thumbnailUrl)
            return
        }
        if (com.music.bitchord.data.library.ArtistPages.isPage(browseId)) {
            openLaidOutPage(browseId, title, subtitle, thumbnailUrl)
            return
        }
        val resolved = browseTypeOf(browseId, type)
        val likedNow = likedShown?.takeIf { browseId in LikedMusicCache.IDS && _signedIn.value && it.first == _activeProfileId.value }?.second
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = likedNow?.let { UiState.Success(it) } ?: UiState.Loading,
            type = resolved,
        )
        viewModelScope.launch {
            var sections = emptyList<HomeShelf>()
            // Callers that open an artist from a track — the player, the
            // long-press menu — only have that track's cover art and its full
            // credit ("A, B & C") to hand, so the page swaps in the artist's
            // own picture and name once they arrive.
            var artwork: String? = null
            var name: String? = null
            /**
             * The credit line, when the page had to supply its own.
             *
             * Only a link tapped outside the app arrives with neither — see
             * [com.music.bitchord.playback.MusicLink]. Every other caller was
             * looking at a card that already said this.
             */
            var credit: String? = null
            /** Set when the track list carries on past its first response. */
            var more: String? = null
            /** Tracks YouTube offers to round the playlist out — see [DetailPage.suggestedSongs]. */
            var suggested: List<Song> = emptyList()
            /** Whether this release is already saved — see [DetailPage.library]. */
            var library: LibraryState? = null
            /** YouTube's own "About" blurb — see [DetailPage.description]. */
            var description: String? = null
            /** Artist header stats — see [DetailPage.subscriberCountText]. */
            var subscriberCountText: String? = null
            var monthlyListenerCount: String? = null
            /** Whether this artist is subscribed to — see [DetailPage.subscription]. */
            var subscription: SubscriptionState? = null
            /** BitChord Audio: deferred until after `_detailStack` receives this page so fillArtistPage never races UiState.Loading. */
            var pendingArtistPage: com.music.bitchord.data.model.ArtistPage? = null
            val localPlaylist = com.music.bitchord.data.spotify.LocalPlaylistStore.getPlaylist(browseId)
            val remote = remoteLibrary(browseId)
            // A release downloaded whole and opened by its YouTube id — the
            // Playlists shelf, a search hit — used to wait on the network for
            // tracks already on the device, and showed an error with no
            // connection at all. Its downloaded copy goes up first; the
            // online listing replaces it if and when that arrives.
            // BitChord Audio: not Liked Music, which has its own saved copy (all
            // of it, in order) — a downloaded Liked Music used to take this path
            // instead, skip that copy and walk all 4,000 songs again on every open.
            val onDevice = if (localPlaylist == null && remote == null && !browseId.startsWith("local:") && browseId !in LikedMusicCache.IDS) {
                downloadedCopyOf(browseId)
            } else {
                emptyList()
            }
            if (onDevice.isNotEmpty()) {
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId && it.songs is UiState.Loading) it.copy(songs = UiState.Success(onDevice)) else it
                }
            }
            // BitChord Audio: Liked Music as last seen goes up straight away;
            // only its first page is fetched below — see [LikedMusicCache].
            val likedProfile = _activeProfileId.value
            val likedSaved = if (browseId in LikedMusicCache.IDS && onDevice.isEmpty()) {
                withContext(Dispatchers.IO) { LikedMusicCache.load(likedProfile) }
            } else {
                null
            }
            if (likedSaved != null) {
                val shown = likedMusicShown(likedProfile, likedSaved.songs)
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId && (it.songs as? UiState.Success)?.data != shown) it.copy(songs = UiState.Success(shown)) else it
                }
                launch(Dispatchers.Default) {
                    tellLikedDownloads(shown)
                    runCatching { com.music.bitchord.data.LocalLikes.tellLikesOfOthers() }
                }
            }
            // BitChord Audio: any other playlist or album as last seen goes up at
            // once (and is what shows offline); the listing below replaces it.
            val pageSaved = if (
                (resolved == BrowseType.PLAYLIST || resolved == BrowseType.ALBUM) &&
                browseId !in LikedMusicCache.IDS && onDevice.isEmpty() && localPlaylist == null &&
                !browseId.startsWith("local:")
            ) {
                withContext(Dispatchers.IO) { com.music.bitchord.data.PlaylistPageCache.load(browseId) }
            } else {
                null
            }
            if (pageSaved != null) {
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId && it.songs is UiState.Loading) it.copy(songs = UiState.Success(pageSaved)) else it
                }
            }
            // BitChord Audio: the WebDAV/pCloud library as last listed goes up
            // at once; the server is listed again behind it.
            val remoteSaved = if (browseId == com.music.bitchord.data.webdav.WebDavConfig.BROWSE_ID) {
                com.music.bitchord.data.webdav.WebDavRepository.saved()
            } else {
                null
            }
            if (remoteSaved != null) {
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId && it.songs is UiState.Loading) it.copy(songs = UiState.Success(remoteSaved)) else it
                }
            }
            if (localPlaylist != null) {
                name = localPlaylist.title
                credit = getApplication<Application>().getString(R.string.local_playlist_subtitle, localPlaylist.songs.size)
                artwork = localPlaylist.songs.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            }
            // Named by the store rather than by whatever opened it, which
            // may be a "Playing from" label from before a rename.
            OfflinePlaylists.get(browseId)?.let { name = it.title }
            val local = localPageState(browseId)
            // Reopened by id alone — the player's "Playing from" — a page off
            // the device arrives with only its title, and offline nothing from
            // YouTube or Apple ever lends it a cover. It takes the cover and
            // credit its own card had instead.
            if (local is UiState.Success) {
                val record = Downloads.recordIdOf(browseId)?.let { Downloads.collections.value[it] }
                val group = LocalGroups.groupOf(browseId, local.data)
                if (thumbnailUrl == null || resolved == BrowseType.ALBUM) artwork = record?.thumbnailUrl ?: group?.thumbnailUrl ?: artwork
                if (subtitle.isBlank()) credit = (record?.subtitle ?: group?.subtitle)?.ifBlank { null }
                // BitChord Audio: an album of your pCloud files: the cover you
                // picked, else the one inside its first file.
                // The album's real cover from the catalogues (unless you picked one): a file's
                // art is often another release's, or a single's.
                // BitChord Audio: the album the Mac linked the folder to: its cover first.
                val linked = runCatching { com.music.bitchord.data.library.Releases.cachedAlbumOfPage(browseId, com.music.bitchord.data.OwnLibrary.albumNameOf(browseId) ?: LocalGroups.albumNameOf(browseId), local.data) }.getOrNull()
                // Else the one the library chose for its folder (covers.json), as its card has.
                val chosen = linked?.thumbnail ?: if (resolved != BrowseType.ALBUM) null else local.data
                    .firstOrNull { com.music.bitchord.data.webdav.WebDavConfig.isWebDavId(it.videoId) }
                    ?.let { com.music.bitchord.data.library.LibraryCovers.coverFor(it.videoId) }
                chosen?.let { artwork = it }
                if (chosen == null) (com.music.bitchord.data.OwnLibrary.albumNameOf(browseId) ?: LocalGroups.albumNameOf(browseId))?.let { album ->
                    com.music.bitchord.data.AlbumReference.coverOf(album, group?.songs ?: local.data)?.let { artwork = it }
                }
                if (thumbnailUrl == null && artwork == null) {
                    val first = (group?.songs ?: local.data).firstOrNull()
                    if (first != null) {
                        artwork = com.music.bitchord.data.covers.CoverOverrides.get(first)
                            ?: runCatching {
                                com.music.bitchord.data.remote.RemoteArtworkStore.resolveArt(getApplication(), first)
                            }.getOrNull()
                    }
                }
            }
            val state = when {
                local != null -> local
                resolved == BrowseType.ARTIST -> {
                    YtMusicRepository.artistPage(browseId).fold(
                        onSuccess = { page0 ->
                            // BitChord Audio: your own music by them (pCloud, your uploads) blended in —
                            // launched after the page is pushed into _detailStack below.
                            if (_signedIn.value) com.music.bitchord.data.OwnLibrary.refreshUploads()
                            pendingArtistPage = page0
                            val page = page0
                            // BitChord Audio: as this phone last had the layout, so the page doesn't
                            // open with YouTube Music's shelves and then change.
                            sections = withContext(Dispatchers.IO) { laidOutShelves(browseId, page) } ?: page.sections
                            artwork = page.thumbnailUrl
                            name = page.name
                            description = page.description
                            subscriberCountText = page.subscriberCountText
                            monthlyListenerCount = page.monthlyListenerCount
                            subscription = page.subscription
                            if (page.songs.isEmpty()) {
                                UiState.Error(text(R.string.no_tracks_here))
                            } else {
                                UiState.Success(page.songs.withArtwork(thumbnailUrl ?: artwork))
                            }
                        },
                        onFailure = { UiState.Error(it.friendly()) },
                    )
                }
                else -> {
                    YtMusicRepository.browseSongs(browseId).fold(
                        onSuccess = { page ->
                            // Free here — the page that returned these rows is
                            // the one thing that states who made the playlist,
                            // so its own menu never has to go and ask. Recorded
                            // even when the listing came back empty.
                            page.owned?.let { setPlaylistOwned(browseId, it) }
                            // Only for the caller that had nothing: a card's own
                            // title is what the user just tapped, and must not
                            // be swapped for the header's wording underneath them.
                            page.header?.let { header ->
                                if (title.isBlank()) name = header.title
                                // Album cards often only carry the artist, while
                                // the page header also carries the release year.
                                // Prefer that richer line so the year appears
                                // directly below the artist on the album page.
                                if (resolved == BrowseType.ALBUM && header.subtitle.isNotBlank()) {
                                    credit = header.subtitle
                                } else if (subtitle.isBlank()) {
                                    credit = header.subtitle
                                }
                                // BitChord Audio: an album page always shows the release's own fixed cover from its header,
                                // never a track thumbnail passed in by whoever opened it.
                                if (thumbnailUrl == null || (resolved == BrowseType.ALBUM && !header.thumbnailUrl.isNullOrBlank())) {
                                    artwork = header.thumbnailUrl
                                }
                            }
                            description = page.description
                            if (page.songs.isEmpty()) {
                                UiState.Error(text(R.string.no_tracks_here))
                            } else {
                                more = page.continuation
                                suggested = page.suggested.withArtwork(thumbnailUrl ?: artwork)
                                library = page.library
                                // BitChord Audio: on an album's page every track shows the album's
                                // cover (a compilation's track came with its music video's frame).
                                val albumArt = (page.header?.thumbnailUrl ?: thumbnailUrl ?: artwork)
                                    ?.takeIf { resolved == BrowseType.ALBUM && browseId.startsWith("MPREb") }
                                UiState.Success(
                                    if (albumArt != null) page.songs.map { it.copy(thumbnailUrl = albumArt) }
                                    else page.songs.withArtwork(thumbnailUrl ?: artwork),
                                )
                            }
                        },
                        onFailure = { UiState.Error(it.friendly()) },
                    )
                }
            }
            // BitChord Audio: when the first page overlaps the saved Liked
            // Music, the two are merged and the remaining pages aren't walked.
            // No overlap (or a week old) and the page fills in as upstream does.
            var pageState = state
            if (browseId in LikedMusicCache.IDS && state is UiState.Success) {
                // BitChord Audio: with a saved list the page never walks YouTube's pages (that
                // walk, mirrored by the player, doubled the list to 8,000): the newest likes go
                // in front of the saved list, and the whole list is walked at night.
                val merged = likedSaved?.let { saved ->
                    LikedMusicCache.merge(state.data, saved.songs)
                        ?: (LikedMusicCache.alive(state.data) + saved.songs).distinctBy { it.videoId }
                }
                if (likedSaved != null) LikedMusicCache.walkAtNight(if (likedSaved.stale) "a week old or out of date" else "kept in step")
                if (merged != null) {
                    pageState = UiState.Success(merged)
                    more = null
                    LikedMusicCache.save(likedProfile, merged)
                } else {
                    pageState = UiState.Success(LikedMusicCache.alive(state.data))
                    if (more == null) LikedMusicCache.save(likedProfile, state.data)
                }
                // BitChord Audio: songs liked here because YouTube doesn't have
                // them — added after the merge, which would otherwise drop them.
                val shown = (pageState as? UiState.Success)?.data ?: state.data
                // Each where it was liked (not all on top), with your file's cover.
                pageState = UiState.Success(likedMusicShown(likedProfile, shown))
            } else if (browseId in LikedMusicCache.IDS && likedSaved == null) {
                // Never read on this phone and no answer now: what is downloaded of it.
                downloadedCopyOf(browseId).takeIf { it.isNotEmpty() }?.let { pageState = UiState.Success(it) }
            }
            // BitChord Audio: trust YouTube Music's official album tracklist when it returns one —
            // never append extra local/pCloud tracks or alter its order (romanization and playback
            // redirection to pCloud/local files still apply). Only fall back to your own songs when
            // YouTube Music returns no tracks at all (region-blocked, taken down, or unavailable).
            if (resolved == BrowseType.ALBUM && browseId.startsWith("MPREb")) {
                runCatching {
                    val shown = (pageState as? UiState.Success)?.data.orEmpty()
                    if (shown.isEmpty()) {
                        val artistName = (credit ?: subtitle).substringBefore(" • ").substringBefore(",")
                        val albumName = (name ?: title).trim()
                        if (artistName.isNotBlank() && albumName.isNotBlank()) {
                            // Only this very release (strict name: an edition at most — never the live
                            // album or another that starts alike), and never a live take of a studio album.
                            val liveAlbum = LIVE_WORD.containsMatchIn(albumName)
                            val own = com.music.bitchord.data.OwnLibrary.songsBy(artistName)
                                .filter { s -> com.music.bitchord.data.sources.OwnFileMatcher.sameAlbum(albumName, s.albumName) }
                                .filter { s -> liveAlbum || !LIVE_WORD.containsMatchIn(s.title) }
                            val missing = ArrayList<Song>()
                            for (o in own) {
                                if (missing.none { sameTrack(it, o) }) missing += o
                            }
                            if (missing.isNotEmpty()) {
                                // When the Mac mapped this exact release, prefer the tracks it placed on it.
                                val releases = com.music.bitchord.data.library.Releases
                                val linked = releases.albumsById(listOf(browseId))[browseId]
                                val mapped = linked?.folders?.map { it.trim('/') }.orEmpty().toHashSet()
                                val files = linked?.tracks?.mapNotNull { it.file?.trim('/') }.orEmpty().toHashSet()
                                if (mapped.isNotEmpty() || files.isNotEmpty()) {
                                    val sure = missing.filter { m ->
                                        releases.folderOf(m.videoId)?.trim('/') in mapped ||
                                            com.music.bitchord.data.library.LibraryNames.pathOf(m.videoId) in files
                                    }
                                    if (sure.isNotEmpty() && sure.size < missing.size) {
                                        com.music.bitchord.data.TrackLog.d("BitChord", "album '$albumName' ($browseId): ${missing.size - sure.size} songs of yours on an album of that name are not of this release")
                                        missing.retainAll(sure.toSet())
                                    }
                                }
                                com.music.bitchord.data.TrackLog.d("BitChord", "album '$albumName': YouTube Music returned no tracks, using ${missing.size} of your songs")
                                pageState = UiState.Success(missing)
                            }
                        }
                    }
                }
            }
            if (pageSaved != null || resolved == BrowseType.PLAYLIST || resolved == BrowseType.ALBUM) {
                if (browseId !in LikedMusicCache.IDS && !browseId.startsWith("local:") && localPlaylist == null) {
                    (pageState as? UiState.Success)?.data?.takeIf { more == null || pageSaved == null || it.size >= pageSaved.size }?.let { songs ->
                        launch(Dispatchers.IO) {
                            com.music.bitchord.data.PlaylistPageCache.save(browseId, songs)
                            com.music.bitchord.download.KeptPlaylists.sync(browseId, songs, complete = false, title = null)
                        }
                    }
                }
            }
            // BitChord Audio: opened with no title and none came with the page (offline, one of
            // yours): the name the album goes by here.
            if (title.isBlank() && name.isNullOrBlank() && resolved == BrowseType.ALBUM) {
                name = com.music.bitchord.data.OwnLibrary.albumNameOf(browseId)
                    ?: LocalGroups.albumNameOf(browseId)
                    ?: withContext(Dispatchers.IO) { runCatching { com.music.bitchord.data.library.Releases.cachedAlbum(browseId)?.title }.getOrNull() }
                    ?: com.music.bitchord.data.webdav.PcloudAlbums.nameOn((pageState as? UiState.Success)?.data.orEmpty())
            }
            // Update by id — the user may have pushed another page meanwhile.
            // A page showing its downloaded copy takes only a real listing: a
            // failed or empty fetch leaves the downloaded tracks up.
            _detailStack.value = _detailStack.value.map {
                if (it.browseId == browseId &&
                    (it.songs is UiState.Loading ||
                        ((onDevice.isNotEmpty() || likedSaved != null || remoteSaved != null || pageSaved != null) &&
                            pageState is UiState.Success))
                ) {
                    it.copy(
                        songs = pageState,
                        sections = sections,
                        // BitChord Audio: BitChord's liked list keeps its own name and icon.
                        thumbnailUrl = if (browseId in LikedMusicCache.IDS && it.thumbnailUrl != null) it.thumbnailUrl else artwork ?: it.thumbnailUrl,
                        title = if (browseId in LikedMusicCache.IDS && it.title.isNotBlank()) it.title else name ?: it.title,
                        subtitle = credit ?: it.subtitle,
                        suggestedSongs = suggested,
                        continuation = more,
                        library = library,
                        description = description,
                        subscriberCountText = subscriberCountText,
                        monthlyListenerCount = monthlyListenerCount,
                        subscription = subscription,
                    )
                } else {
                    it
                }
            }
            // BitChord Audio: run artist enrichment only once the page is in _detailStack (no UiState.Loading race).
            pendingArtistPage?.let { page0 ->
                viewModelScope.launch(Dispatchers.Default) { fillArtistPage(browseId, page0, thumbnailUrl) }
            }
            // BitChord Audio: local pCloud artist pages also show laid-out or Álbumes / Singles shelves,
            // and rank top songs by external popularity (Last.fm / ListenBrainz / Deezer / iTunes).
            if (local is UiState.Success && LocalGroups.isArtist(browseId)) {
                val localArtistName = LocalGroups.artistNameOf(browseId) ?: name ?: title
                val localSongs = local.data
                viewModelScope.launch(Dispatchers.Default) {
                    val artistPages = com.music.bitchord.data.library.ArtistPages
                    runCatching { artistPages.refresh() }
                    val laidOutArtist = runCatching { artistPages.artistByName(localArtistName) }.getOrNull()
                    val laidOut = laidOutArtist?.let { a ->
                        runCatching {
                            val p = artistPages.pages() ?: return@runCatching null
                            artistPages.shelvesOf(a, p, emptyList(), laidOutLabels(), thumbnailUrl)
                        }.onFailure {
                            com.music.bitchord.data.TrackLog.w("BitChord", "artist pages: local '$localArtistName' couldn't be laid out (${it.message})")
                        }.getOrNull()?.takeIf { it.isNotEmpty() }
                    }
                    val sections = laidOut ?: runCatching {
                        com.music.bitchord.data.OwnLibrary.mergeArtist(
                            localArtistName,
                            localSongs,
                            emptyList(),
                            com.music.bitchord.data.OwnLibrary.Labels(
                                albums = text(R.string.albums),
                                singles = text(R.string.series_shelf_singles),
                                appears = text(R.string.artist_shelf_appears),
                                album = text(R.string.album).replaceFirstChar { it.uppercase() },
                            ),
                        )
                    }.getOrNull()?.sections.orEmpty()
                    if (sections.isNotEmpty()) {
                        _detailStack.update { stack ->
                            stack.map { p ->
                                if (p.browseId == browseId) p.copy(sections = sections) else p
                            }
                        }
                    }
                    val laidOutSongs = laidOutArtist?.let { a ->
                        runCatching { artistPages.songsOf(a.sections.flatMap { s -> s.items.map { it.id } }) }.getOrDefault(emptyList())
                    }.orEmpty()
                    val pool = (localSongs + laidOutSongs).distinctBy { it.videoId }
                    val ranked = runCatching {
                        com.music.bitchord.data.ArtistTopTracks.topSongsFor(localArtistName, pool)
                    }.getOrDefault(emptyList())
                    if (ranked.isNotEmpty()) {
                        _detailStack.update { stack ->
                            stack.map { p ->
                                if (p.browseId == browseId) p.copy(songs = UiState.Success(ranked.withArtwork(thumbnailUrl))) else p
                            }
                        }
                    }
                }
            }
            // Only once the first page is on screen: [fillIn] appends to it,
            // and has nothing to append to before this.
            more?.let { fillIn(browseId, it, thumbnailUrl ?: artwork) }
        }
    }

    /**
     * A Spotify playlist opened as an ordinary playlist page.
     *
     * Spotify's rows go up as soon as they are read, each marked as still
     * waiting on its YouTube Music version (see [isMatchPending]); the matches
     * then arrive in order and swap the rows in place, so the page is usable
     * before the last song has been found.
     */
    /** BitChord Audio: the opening last shown in each series page's header, so the next visit shows another. */
    private val lastSeriesVideo = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * BitChord Audio: a series, game or artist page of your library's catalog (see
     * [com.music.bitchord.data.catalog.SeriesCatalog]): its header (background, logo and, on
     * Wi-Fi, one of its openings from a random moment), its shelves and all its songs.
     */
    private fun openSeriesPage(browseId: String, title: String, subtitle: String, thumbnailUrl: String?) {
        // BitChord Audio: an album of a catalog v3 page ("series:anime/pokemon#album/rel:…").
        if ("#album/" in browseId) {
            openSeriesAlbum(browseId, title, subtitle, thumbnailUrl)
            return
        }
        // The header waits with the cover: a search row's picture may be the small round icon.
        val entry = com.music.bitchord.data.catalog.SeriesCatalog.entryOf(browseId)
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = entry?.title ?: title,
            subtitle = subtitle,
            thumbnailUrl = entry?.image ?: thumbnailUrl,
            songs = UiState.Loading,
            type = BrowseType.ARTIST,
        )
        // BitChord Audio: opened a while ago: as it was, at once, while its files are checked.
        val kept = _seriesViews.value[browseId]?.takeIf { browseId in seriesMarks }
        if (kept != null) showSeriesV3(browseId, kept.page, kept.content.filterValues { it is UiState.Success })
        viewModelScope.launch {
            val (kind, slug) = browseId.removePrefix(com.music.bitchord.data.catalog.SeriesCatalog.PREFIX).split('/', limit = 2)
                .let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
            fun update(f: (DetailPage) -> DetailPage) {
                _detailStack.value = _detailStack.value.map { if (it.browseId == browseId) f(it) else it }
            }
            // BitChord Audio: the catalog v3 page (SERIES_PAGES_SPEC.md) when the series has one;
            // its v2 page (anime/<id>.json) until then.
            runCatching { com.music.bitchord.data.catalog.CatalogStore.sync() }
            val v3 = if (kind == "anime" || kind == "games") {
                runCatching { com.music.bitchord.data.catalog.SeriesV3.page(kind, slug) }.getOrNull()
            } else null
            if (v3 != null) {
                val mark = withContext(Dispatchers.IO) { com.music.bitchord.data.catalog.SeriesV3.markOf("$kind/$slug") }
                val same = kept != null && seriesMarks[browseId] == mark
                com.music.bitchord.data.TrackLog.d("BitChord", "series page '${v3.title}': " + if (same) "as it was, its files are the same" else if (kept != null) "read again, its files changed" else "read")
                keepSeries(browseId, mark)
                if (!same) showSeriesV3(browseId, v3, emptyMap(), _seriesViews.value[browseId]?.takeIf { kept != null })
                seriesHeader(browseId, v3)
                return@launch
            }
            if (kept != null) return@launch
            val json = com.music.bitchord.data.catalog.SeriesCatalog.page(kind, slug)
            if (json == null) {
                update { it.copy(songs = UiState.Error(text(R.string.series_page_missing))) }
                return@launch
            }
            val built = withContext(Dispatchers.Default) {
                com.music.bitchord.data.catalog.SeriesPages.build(
                    com.music.bitchord.data.catalog.SeriesCatalog.entryOf(browseId), kind, slug, json, ::seriesLabel,
                )
            }
            com.music.bitchord.data.canvas.AppleArtistArtRepository.put(browseId, built.art)
            update {
                it.copy(
                    title = built.title,
                    subtitle = built.subtitle,
                    thumbnailUrl = built.art?.heroUrl ?: it.thumbnailUrl,
                    songs = if (built.songs.isEmpty()) UiState.Error(text(R.string.series_page_empty)) else UiState.Success(built.songs),
                    sections = built.sections,
                    description = built.description,
                )
            }
            // The header's opening: on Wi-Fi only (as the catalog asks), one not shown last time.
            val art = built.art ?: return@launch
            if (built.videos.isEmpty() || (built.wifiOnly && AppSettings.meteredConnection.value != false)) return@launch
            val pick = built.videos.filterNot { it.videoId == lastSeriesVideo[browseId] }.ifEmpty { built.videos }.random()
            val stream = withContext(Dispatchers.IO) {
                runCatching { com.music.bitchord.data.innertube.InnerTubeXResolver.extractVideo(pick.videoId, 1080) }.getOrNull()
            } ?: run {
                com.music.bitchord.data.TrackLog.d("BitChord", "series page '${built.title}': no stream for the opening ${pick.videoId}")
                return@launch
            }
            val start = pick.startWindowSec?.let { w -> w.random() * 1000L } ?: 0L
            lastSeriesVideo[browseId] = pick.videoId
            com.music.bitchord.data.TrackLog.d("BitChord", "series page '${built.title}': header plays '${pick.title ?: pick.videoId}' from ${start / 1000}s")
            com.music.bitchord.data.canvas.AppleArtistArtRepository.put(browseId, art.copy(videoUrl = stream.url, videoStartMs = start))
        }
    }

    /** BitChord Audio: a catalog v3 page as it is shown — its tabs' contents, the tab and the season chosen. */
    data class SeriesView(
        val page: com.music.bitchord.data.catalog.SeriesV3.Page,
        val tab: String,
        /** The season chosen, or the saga on a page that has them; null for all of them. */
        val show: String?,
        val content: Map<String, UiState<List<com.music.bitchord.data.catalog.SeriesV3.Item>>>,
        /** The song the page was opened on (from the player's series button), until a tab or season is chosen. */
        val focus: SeriesFocus? = null,
        /** Tabs tapped again: shown the other way (albums ↔ songs; discography by date ↔ by type). */
        val alt: Set<String> = emptySet(),
        /** The dub language chosen; null for the phone's. */
        val lang: String? = null,
        /** Releases whose names are shown in Japanese script (their name tapped). */
        val jp: Set<String> = emptySet(),
        /** Kinds of release folded away in the discography by type. */
        val collapsed: Set<String> = emptySet(),
    ) {
        /** Where [focus] is in [visible]: its row by `rec`, else by its slot (OP1) in its season; -1 when not there. */
        val focusIndex: Int
            get() {
                val f = focus ?: return -1
                val rows = visible
                f.rec?.let { rec -> rows.indexOfFirst { it is com.music.bitchord.data.catalog.SeriesV3.Item.Track && it.key == rec }.takeIf { it >= 0 }?.let { return it } }
                val slot = f.slot ?: return -1
                return rows.indexOfFirst { it is com.music.bitchord.data.catalog.SeriesV3.Item.Track && it.slot == slot && (f.show == null || it.show == f.show) }
            }
        /** The seasons [show] stands for: itself, or those of the saga chosen; null for all. */
        val chosen: Set<String>?
            get() = show?.let { com.music.bitchord.data.catalog.Sagas.showsOf(it, page.shows) }
        /** What the chosen tab lists for the chosen season. */
        val visible: List<com.music.bitchord.data.catalog.SeriesV3.Item>
            get() = (content[tab] as? UiState.Success)?.data
                ?.let { com.music.bitchord.data.catalog.SeriesV3.filtered(it, chosen, lang) }.orEmpty()
    }

    /** BitChord Audio: a song to open a series page on — its `rec`, slot and season. */
    data class SeriesFocus(val rec: String?, val slot: String?, val show: String?)

    /** Pages about to open on a song: its section and the song itself, by browse id. */
    private val pendingSeriesFocus = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, SeriesFocus>>()

    /**
     * BitChord Audio: a series page opened on a song (the player's series button): the song's
     * tab and season chosen, and the list taken to its row.
     */
    fun openSeriesAt(tag: com.music.bitchord.data.catalog.SongSeries.Tag) {
        pendingSeriesFocus[tag.page] = tag.section to SeriesFocus(tag.rec, tag.slot, tag.show)
        val entry = com.music.bitchord.data.catalog.SeriesCatalog.entryOf(tag.page)
        openDetail(tag.page, tag.title, entry?.detail.orEmpty(), entry?.image, BrowseType.ARTIST)
    }

    private val _seriesViews = kotlinx.coroutines.flow.MutableStateFlow<Map<String, SeriesView>>(emptyMap())
    /** BitChord Audio: the catalog v3 pages open, by browse id. */
    val seriesViews: kotlinx.coroutines.flow.StateFlow<Map<String, SeriesView>> = _seriesViews

    init {
        // BitChord Audio: openings or endings changed in the app: the page open shows them at once.
        viewModelScope.launch {
            com.music.bitchord.data.catalog.SeriesEdits.changed.collect { series ->
                val browseId = com.music.bitchord.data.catalog.SeriesCatalog.PREFIX + series
                com.music.bitchord.data.catalog.SeriesV3.forget(browseId)
                if (browseId in _seriesViews.value) readThemesAgain(browseId)
            }
        }
    }

    /** BitChord Audio: the page [browseId] and its openings and endings read again, the rest left as it is. */
    private suspend fun readThemesAgain(browseId: String) {
        val old = _seriesViews.value[browseId] ?: return
        val (page, read) = withContext(Dispatchers.IO) {
            runCatching {
                val page = com.music.bitchord.data.catalog.SeriesV3.page(old.page.kind, old.page.id) ?: return@runCatching null
                val themes = page.sections.filter { it.id == "openings" || it.id == "endings" }
                    // Those shown already; the others are read when their tab is chosen.
                    .filter { old.content[it.id] != null || old.tab.isEmpty() }
                page to themes.associate { it.id to com.music.bitchord.data.catalog.SeriesV3.section(page, it) }
            }.getOrNull()
        } ?: return
        updateSeriesView(browseId) { v ->
            val ids = page.sections.map { it.id }
            v.copy(
                page = page,
                tab = v.tab.takeIf { it in ids } ?: ids.firstOrNull().orEmpty(),
                show = v.show?.takeIf { chosen -> page.shows.any { it.id == chosen || it.saga == chosen } },
                content = v.content + read.mapNotNull { (id, items) -> items?.let { id to UiState.Success(it) } },
            )
        }
        val now = _seriesViews.value[browseId] ?: return
        if (now.tab.isNotEmpty() && now.content[now.tab] == null) loadSeriesSection(browseId, now.tab)
    }

    private fun updateSeriesView(browseId: String, f: (SeriesView) -> SeriesView) {
        val view = _seriesViews.value[browseId] ?: return
        _seriesViews.value = _seriesViews.value + (browseId to f(view))
        // The page's Play and Shuffle play what the tab shows.
        val songs = _seriesViews.value[browseId]?.visible.orEmpty().flatMap {
            when (it) {
                is com.music.bitchord.data.catalog.SeriesV3.Item.Track -> listOfNotNull(it.song)
                is com.music.bitchord.data.catalog.SeriesV3.Item.Album -> it.songs.orEmpty().mapNotNull { t -> t.song }
                else -> emptyList()
            }
        }
        _detailStack.value = _detailStack.value.map { if (it.browseId == browseId) it.copy(songs = UiState.Success(songs)) else it }
    }

    /** BitChord Audio: what each page of [seriesViews] was made from ([com.music.bitchord.data.catalog.SeriesV3.markOf]), the last opened last. */
    private val seriesMarks = LinkedHashMap<String, String>()

    /** The last [SERIES_KEPT] pages stay as they were shown, for the next time they are opened; the ones before are let go of. */
    private fun keepSeries(browseId: String, mark: String) {
        seriesMarks.remove(browseId)
        seriesMarks[browseId] = mark
        val open = _detailStack.value.mapTo(HashSet()) { it.browseId }
        val old = seriesMarks.keys.filter { it !in open && it != browseId }.dropLast(SERIES_KEPT - 1)
        if (old.isEmpty()) return
        seriesMarks -= old.toSet()
        _seriesViews.value = _seriesViews.value - old.toSet()
    }

    /** The page [page] on screen with what is known of its tabs ([content]); [now]: the tab and season chosen stay as they are there. */
    private fun showSeriesV3(
        browseId: String,
        page: com.music.bitchord.data.catalog.SeriesV3.Page,
        content: Map<String, UiState<List<com.music.bitchord.data.catalog.SeriesV3.Item>>>,
        now: SeriesView? = null,
    ) {
        // Opened on a song (the player's series button): its tab and season, else the first tab.
        val (wanted, focus) = pendingSeriesFocus.remove(browseId) ?: (null to null)
        // An ending is in the openings' tab when the series lists both together.
        val first = (if (wanted == "endings" && page.sections.none { it.id == "endings" }) "openings" else wanted)
            ?.takeIf { w -> page.sections.any { it.id == w } } ?: page.sections.firstOrNull()?.id.orEmpty()
        val show = page.shows.firstOrNull { it.id == focus?.show }?.let { it.saga ?: it.id }
        val view = now?.takeIf { v -> page.sections.any { it.id == v.tab } && focus == null }?.copy(page = page, content = content)
            ?: SeriesView(page, first, show, content, focus)
        _seriesViews.value = _seriesViews.value + (browseId to view)
        com.music.bitchord.data.canvas.AppleArtistArtRepository.put(browseId, page.art)
        _detailStack.value = _detailStack.value.map {
            if (it.browseId != browseId) it else it.copy(
                title = page.title,
                subtitle = (page.otherNames + listOfNotNull(page.years)).joinToString(" · "),
                thumbnailUrl = page.art?.heroUrl ?: it.thumbnailUrl,
                songs = UiState.Success(emptyList()),
                sections = emptyList(),
            )
        }
        com.music.bitchord.data.TrackLog.d("BitChord", "series page '${page.title}' (v3): ${page.shows.size} seasons, tabs ${page.sections.joinToString { "${it.id} ${it.count}" }}")
        // What is known of it already, for the page's Play and Shuffle.
        if (content.isNotEmpty()) updateSeriesView(browseId) { it }
        if (view.tab.isEmpty()) return
        if (view.content[view.tab] == null) loadSeriesSection(browseId, view.tab) else loadSeriesAlbums(browseId, view.tab)
        if (view.tab == "discography") loadAllSeriesSections(browseId)
    }

    private fun seriesHeader(browseId: String, page: com.music.bitchord.data.catalog.SeriesV3.Page) {
        // Its new openings and endings, once a week at most: they show the next time it is opened.
        com.music.bitchord.data.catalog.SeriesNews.visited(getApplication(), page)
        // The header: one of your videos of the series, muted, from a random moment — on Wi-Fi only.
        val art = page.art ?: return
        if (page.heroVideos.isEmpty() || AppSettings.meteredConnection.value != false) return
        val pick = page.heroVideos.filter { "creditless" in it.lowercase() }.ifEmpty { page.heroVideos }
            .filterNot { it == lastSeriesVideo[browseId] }.ifEmpty { page.heroVideos }.random()
        lastSeriesVideo[browseId] = pick
        val start = (5..40).random() * 1000L
        com.music.bitchord.data.TrackLog.d("BitChord", "series page '${page.title}': header plays ${java.net.URLDecoder.decode(pick.substringAfterLast('/'), "UTF-8")} from ${start / 1000}s")
        com.music.bitchord.data.canvas.AppleArtistArtRepository.put(browseId, art.copy(videoUrl = pick, videoStartMs = start))
    }

    /** BitChord Audio: a tab of a catalog v3 page chosen; its files read the first time. */
    fun selectSeriesTab(browseId: String, tab: String) {
        val view = _seriesViews.value[browseId] ?: return
        // The tab shown tapped again: shown the other way.
        if (view.tab == tab) {
            updateSeriesView(browseId) { it.copy(alt = if (tab in it.alt) it.alt - tab else it.alt + tab, focus = null) }
            return
        }
        updateSeriesView(browseId) { it.copy(tab = tab, focus = null) }
        if (view.content[tab] == null) loadSeriesSection(browseId, tab) else loadSeriesAlbums(browseId, tab)
        // The discography lists every release of the page: every tab is read for it.
        if (tab == "discography") loadAllSeriesSections(browseId)
    }

    /** BitChord Audio: every tab of a series page read (for its discography, search and shuffle). */
    fun loadAllSeriesSections(browseId: String) {
        val view = _seriesViews.value[browseId] ?: return
        view.page.sections.filter { view.content[it.id] == null }.forEach { loadSeriesSection(browseId, it.id) }
    }

    private suspend fun awaitAllSeriesSections(browseId: String) {
        loadAllSeriesSections(browseId)
        withTimeoutOrNull(30_000) {
            _seriesViews.first { v ->
                val view = v[browseId] ?: return@first true
                view.page.sections.all { s -> view.content[s.id].let { it != null && it !is UiState.Loading } }
            }
        }
    }

    fun selectSeriesLang(browseId: String, lang: String) = updateSeriesView(browseId) { it.copy(lang = lang, focus = null) }

    /** BitChord Audio: a release's name tapped: it and its songs shown in Japanese script, or back. */
    fun toggleSeriesJp(browseId: String, releaseId: String) =
        updateSeriesView(browseId) { it.copy(jp = if (releaseId in it.jp) it.jp - releaseId else it.jp + releaseId) }

    fun toggleSeriesCollapsed(browseId: String, kind: String) =
        updateSeriesView(browseId) { it.copy(collapsed = if (kind in it.collapsed) it.collapsed - kind else it.collapsed + kind) }

    // ── BitChord Audio: what Shuffle leaves out, per artist or series page ──

    private val shufflePrefs by lazy { getApplication<android.app.Application>().getSharedPreferences("bitchord_shuffle_exclusions", android.content.Context.MODE_PRIVATE) }
    private val _shuffleExclusions = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val shuffleExclusions: kotlinx.coroutines.flow.StateFlow<Map<String, Set<String>>> = _shuffleExclusions

    /** What Shuffle leaves out on the page [browseId]: "v:instrumental", "s:soundtracks", "l:en"… */
    fun shuffleExclusionsOf(browseId: String): Set<String> =
        _shuffleExclusions.value[browseId] ?: shufflePrefs.getStringSet(browseId, null).orEmpty().toSet().also {
            _shuffleExclusions.value = _shuffleExclusions.value + (browseId to it)
        }

    fun setShuffleExclusions(browseId: String, keys: Set<String>) {
        shufflePrefs.edit().putStringSet(browseId, keys).apply()
        _shuffleExclusions.value = _shuffleExclusions.value + (browseId to keys)
    }

    /** [songs] without what Shuffle is set to leave out on [browseId] (versions only: an artist page). */
    fun forShuffle(browseId: String, songs: List<Song>): List<Song> {
        val out = shuffleExclusionsOf(browseId)
        if (out.isEmpty()) return songs
        return songs.filter { s -> com.music.bitchord.data.ShuffleFilter.versionOf(s)?.let { "v:$it" !in out } ?: true }
            .ifEmpty { songs }
    }

    /**
     * BitChord Audio: Shuffle on a series page: every song of every tab (each read as needed),
     * less the versions, tabs and languages it is set to leave out, in a random order.
     */
    fun shuffleSeries(browseId: String, play: (List<Song>) -> Unit) {
        viewModelScope.launch {
            awaitAllSeriesSections(browseId)
            val view = _seriesViews.value[browseId] ?: return@launch
            val out = shuffleExclusionsOf(browseId)
            val songs = view.page.sections.flatMap { section ->
                if ("s:${section.id}" in out) return@flatMap emptyList<Song>()
                (view.content[section.id] as? UiState.Success)?.data.orEmpty()
                    .filterIsInstance<com.music.bitchord.data.catalog.SeriesV3.Item.Track>()
                    .filter { t ->
                        val v = t.version ?: t.song?.let { com.music.bitchord.data.ShuffleFilter.versionOf(it) }
                        (v == null || "v:${com.music.bitchord.data.ShuffleFilter.categoryOf(v)}" !in out) &&
                            (t.lang == null || "l:${t.lang}" !in out)
                    }
                    .mapNotNull { it.song }
            }.distinctBy { it.videoId }
            if (songs.isNotEmpty()) play(songs.shuffled())
        }
    }

    /** BitChord Audio: a season of a catalog v3 page chosen (null: all of them). */
    fun selectSeriesShow(browseId: String, show: String?) = updateSeriesView(browseId) { it.copy(show = show, focus = null) }

    /** BitChord Audio: the page has been taken to the song it was opened on. */
    fun seriesFocusShown(browseId: String) {
        val view = _seriesViews.value[browseId] ?: return
        if (view.focus != null) _seriesViews.value = _seriesViews.value + (browseId to view.copy(focus = null))
    }

    private fun loadSeriesSection(browseId: String, tab: String) {
        val view = _seriesViews.value[browseId] ?: return
        val section = view.page.sections.firstOrNull { it.id == tab } ?: return
        updateSeriesView(browseId) { it.copy(content = it.content + (tab to UiState.Loading)) }
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                runCatching { com.music.bitchord.data.catalog.SeriesV3.section(view.page, section) }.getOrNull()
            }
            updateSeriesView(browseId) {
                it.copy(content = it.content + (tab to (items?.let { list -> UiState.Success(list) } ?: UiState.Error(text(R.string.series_section_unavailable)))))
            }
            loadSeriesAlbums(browseId, tab)
            // Likes of this series' files renamed in pCloud follow them (the old file answering 404).
            val songs = items.orEmpty().mapNotNull { (it as? com.music.bitchord.data.catalog.SeriesV3.Item.Track)?.song }
            if (songs.isNotEmpty()) withContext(Dispatchers.IO) {
                runCatching {
                    com.music.bitchord.data.LocalLikes.relinkGone(songs) { url ->
                        com.music.bitchord.data.webdav.WebDavClient.readHead(url, AppSettings.webdavUsername.value, AppSettings.webdavPassword.value, 1)
                            .fold(onSuccess = { true }, onFailure = { e -> e.message?.contains("404") != true })
                    }
                }
            }
        }
    }

    /** The tabs whose albums are being read, by browse id and tab. */
    private val seriesAlbumJobs = HashMap<String, Job>()

    /**
     * BitChord Audio: the songs of the albums the tab shown lists (singles, albums), so they come
     * under each one's cover. Only for the tab shown: each album is a file of its own in pCloud.
     */
    private fun loadSeriesAlbums(browseId: String, tab: String) {
        if (tab != "singles" && tab != "albums") return
        val view = _seriesViews.value[browseId]?.takeIf { it.tab == tab } ?: return
        val items = (view.content[tab] as? UiState.Success)?.data ?: return
        val job = "$browseId $tab"
        if (seriesAlbumJobs[job]?.isActive == true) return
        if (items.none { it is com.music.bitchord.data.catalog.SeriesV3.Item.Album && it.songs == null }) return
        seriesAlbumJobs[job] = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                com.music.bitchord.data.catalog.SeriesV3.readAlbums(view.page, items) { read ->
                    withContext(Dispatchers.Main) {
                        // Another tab chosen: what is read is kept, the rest waits until this one is back.
                        updateSeriesView(browseId) { it.copy(content = it.content + (tab to UiState.Success(read))) }
                        _seriesViews.value[browseId]?.tab == tab
                    }
                }
            }
        }
    }

    /**
     * BitChord Audio: a video of a catalog v3 page's gallery tapped: its song (found in the
     * page's sections, read as needed) with that video linked to it, for [play]; null when the
     * song is in neither your library nor YouTube Music.
     */
    fun seriesVideo(browseId: String, item: com.music.bitchord.data.catalog.SeriesV3.Item.Video, play: (Song) -> Unit) {
        val view = _seriesViews.value[browseId] ?: return
        viewModelScope.launch {
            val rec = item.rec
            var song = rec?.let { com.music.bitchord.data.catalog.CatalogSongs.songOfRec(it) }
                ?: rec?.let { runCatching { com.music.bitchord.data.catalog.SongSeries.songOfRec(it) }.getOrNull() }
            if (song == null && rec != null) {
                val ids = view.page.sections.map { it.id }
                val wanted = listOf("openings", "endings", "movies", "inserts", "characters", "dubs").filter { it in ids } +
                    ids.filter { com.music.bitchord.data.catalog.SeriesV3.isDubLanguage(it) }
                for (id in wanted) {
                    if (view.content[id] is UiState.Success) continue
                    loadSeriesSection(browseId, id)
                    withTimeoutOrNull(15_000) {
                        _seriesViews.first { v -> v[browseId]?.content?.get(id).let { it != null && it !is UiState.Loading } }
                    }
                    song = com.music.bitchord.data.catalog.CatalogSongs.songOfRec(rec)
                    if (song != null) break
                }
            }
            val ref = com.music.bitchord.data.video.VideoRef.decode(item.ref)?.let { com.music.bitchord.data.catalog.SeriesV3.playable(it) }
            // A video of yours in pCloud with no song of its own: its sound is the song.
            if (song == null && ref?.site == com.music.bitchord.data.video.VideoRef.Site.PCLOUD) {
                song = com.music.bitchord.data.webdav.WebDavConfig.songFor(ref.id, view.page.title).copy(title = item.title)
            }
            if (song == null) com.music.bitchord.data.TrackLog.w("BitChord", "series page ${view.page.id}: video '${item.title}' (${item.rec ?: "no rec"}) has no song to play with")
            val found = song
            if (found == null || ref == null) {
                android.widget.Toast.makeText(getApplication(), text(R.string.series_video_no_song), android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            com.music.bitchord.data.video.VideoMode.link(found, ref)
            play(found)
        }
    }

    private fun laidOutLabels() = com.music.bitchord.data.library.ArtistPages.Labels(
        albums = text(R.string.series_shelf_albums),
        singles = text(R.string.series_shelf_singles),
        soundtracks = text(R.string.artist_shelf_soundtracks),
        projects = text(R.string.artist_shelf_projects),
        lives = text(R.string.artist_shelf_lives),
        events = text(R.string.artist_shelf_events),
        compilations = text(R.string.artist_shelf_compilations),
        videos = text(R.string.series_shelf_videos),
        releases = { n -> getApplication<Application>().resources.getQuantityString(R.plurals.artist_release_count, n, n) },
    )

    /** BitChord Audio: the shelves of a YouTube Music artist page laid out by hand (see [com.music.bitchord.data.library.ArtistPages]), or null. */
    private fun laidOutShelves(browseId: String, page: com.music.bitchord.data.model.ArtistPage): List<HomeShelf>? = runCatching {
        com.music.bitchord.data.library.ArtistPages.shelvesFor(browseId, page.name.orEmpty(), page.sections, laidOutLabels(), page.thumbnailUrl)
    }.onFailure { com.music.bitchord.data.TrackLog.w("BitChord", "artist pages: ${page.name} couldn't be laid out (${it.message})") }.getOrNull()

    /** BitChord Audio: counts YouTube Music release cards vs non-YTM/pCloud release cards on an artist page. */
    private fun releaseCountsForTopTracks(
        laidOut: List<HomeShelf>?,
        ytSections: List<HomeShelf>,
        effectiveSections: List<HomeShelf>,
    ): Pair<Int, Int> {
        val ytReleases = ytSections.filter { it.layout == com.music.bitchord.data.model.ShelfLayout.CARDS }.flatMap { it.items }
            .count { it.browseId?.startsWith("MPRE") == true }
        val nonYtReleases = (laidOut ?: effectiveSections).filter { it.layout == com.music.bitchord.data.model.ShelfLayout.CARDS }.flatMap { it.items }
            .count { item ->
                val id = item.browseId
                id != null && !id.startsWith("MPRE") && !id.startsWith("UC") && !id.startsWith("VL") && !item.isVideo
            }
        return ytReleases to nonYtReleases
    }

    /**
     * BitChord Audio: the rest of an artist's page once YouTube Music's part, [page0], is up: the
     * layout and your own music; then what is new in pCloud in their folders, and the pictures of
     * their projects, each shown as it comes.
     */
    private suspend fun fillArtistPage(browseId: String, page0: com.music.bitchord.data.model.ArtistPage, thumbnailUrl: String?) = coroutineScope {
        val pages = com.music.bitchord.data.library.ArtistPages
        val portraits = com.music.bitchord.data.library.ArtistPortraits
        val artist = page0.name.orEmpty()
        fun open() = _detailStack.value.any { it.browseId == browseId }
        suspend fun blend() {
            // An artist laid out by hand: pCloud's newest layout in place of the
            // shelves; only their songs are still blended in.
            val laidOut = laidOutShelves(browseId, page0)
            val laidOutArtist = pages.artistOf(browseId, artist)
            val merged = runCatching {
                com.music.bitchord.data.OwnLibrary.mergeArtist(
                    artist, page0.songs, page0.sections,
                    com.music.bitchord.data.OwnLibrary.Labels(
                        albums = text(R.string.albums),
                        singles = text(R.string.series_shelf_singles),
                        appears = text(R.string.artist_shelf_appears),
                        album = text(R.string.album).replaceFirstChar { it.uppercase() },
                    ),
                )
            }.getOrNull()?.let { m -> if (laidOut != null) m.copy(sections = laidOut) else m }
                ?: laidOut?.let { com.music.bitchord.data.OwnLibrary.Merged(page0.songs, it) }
                ?: return
            delay(300)
            _detailStack.update { stack ->
                stack.map { p ->
                    // BitChord Audio: update even when YTM returned 0 songs (UiState.Error),
                    // so streaming-absent artists like Tatsuro Yamashita still show their local albums and songs.
                    if (p.browseId == browseId && p.songs !is UiState.Loading) {
                        val nextSongs = if (merged.songs.isNotEmpty()) {
                            UiState.Success(merged.songs.withArtwork(thumbnailUrl ?: page0.thumbnailUrl))
                        } else {
                            p.songs
                        }
                        p.copy(songs = nextSongs, sections = merged.sections)
                    } else p
                }
            }
            // BitChord Audio: when most of an artist's discography isn't on YouTube Music, rank
            // "Top songs" via Last.fm → ListenBrainz → Deezer → iTunes across all playable tracks.
            val (ytReleases, ownReleases) = releaseCountsForTopTracks(laidOut, page0.sections, merged.sections)
            val ownSongs = runCatching { com.music.bitchord.data.OwnLibrary.songsBy(artist) }.getOrDefault(emptyList())
            if (com.music.bitchord.data.ArtistTopTracks.needsExternalTopTracks(
                    ytSongCount = page0.songs.size,
                    ytReleaseCount = ytReleases,
                    ownReleaseCount = ownReleases,
                    ownSongCount = ownSongs.size,
                    isLocalArtist = false,
                )
            ) {
                val laidOutSongs = laidOutArtist?.let { a ->
                    runCatching { pages.songsOf(a.sections.flatMap { s -> s.items.map { it.id } }) }.getOrDefault(emptyList())
                }.orEmpty()
                val pool = (merged.songs + laidOutSongs + ownSongs).distinctBy { it.videoId }
                val ranked = runCatching {
                    com.music.bitchord.data.ArtistTopTracks.topSongsFor(artist, pool)
                }.getOrDefault(emptyList())
                if (ranked.isNotEmpty()) {
                    _detailStack.update { stack ->
                        stack.map { p ->
                            if (p.browseId == browseId && p.songs !is UiState.Loading) {
                                p.copy(songs = UiState.Success(ranked.withArtwork(thumbnailUrl ?: page0.thumbnailUrl)))
                            } else p
                        }
                    }
                }
            }
        }
        pages.refresh()
        val projects = pages.artistOf(browseId, artist)?.let(pages::projectsOf).orEmpty()
        launch {
            if (projects.isNotEmpty() && portraits.refresh(projects)) _detailStack.update { stack ->
                stack.map { p -> if (p.browseId == browseId) p.copy(sections = portraits.on(p.sections, projects)) else p }
            }
        }
        blend()
        if (open() && lookInPcloud(artist) && open()) blend()
    }

    /** BitChord Audio: whether pCloud has something new, or something less, in [artist]'s folders. */
    private suspend fun lookInPcloud(artist: String): Boolean =
        runCatching { com.music.bitchord.data.webdav.WebDavRepository.lookFor(artist) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(false)

    /**
     * BitChord Audio: a page of a laid-out artist: a series with its albums and singles, a release
     * with its songs, or one of the artist's projects.
     */
    private fun openLaidOutPage(browseId: String, title: String, subtitle: String, thumbnailUrl: String?) {
        val pages = com.music.bitchord.data.library.ArtistPages
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = UiState.Loading,
            type = if (pages.isRelease(browseId)) BrowseType.ALBUM else BrowseType.ARTIST,
        )
        fun show(change: (DetailPage) -> DetailPage) {
            _detailStack.value = _detailStack.value.map { if (it.browseId == browseId) change(it) else it }
        }
        viewModelScope.launch {
            val artistKey = pages.artistKeyOf(browseId)
            if (artistKey != null) {
                openProject(browseId, artistKey, ::show)
                return@launch
            }
            fun read() = runCatching {
                if (pages.isRelease(browseId)) pages.release(browseId, laidOutLabels()) else pages.group(browseId, laidOutLabels())
            }.getOrNull()
            // Here already, but for a page opened from elsewhere before the layout ever came.
            val view = withContext(Dispatchers.IO) { read() ?: run { pages.refresh(); read() } }
            show { page ->
                if (view == null) page.copy(songs = UiState.Error(text(R.string.series_section_unavailable)))
                else page.copy(
                    title = view.title.ifBlank { page.title },
                    subtitle = view.subtitle.ifBlank { page.subtitle },
                    thumbnailUrl = view.cover ?: page.thumbnailUrl,
                    songs = if (view.songs.isEmpty() && pages.isRelease(browseId)) UiState.Error(text(R.string.no_tracks_here)) else UiState.Success(view.songs.withArtwork(view.cover ?: page.thumbnailUrl)),
                    sections = view.sections,
                )
            }
        }
    }

    /**
     * BitChord Audio: a project whose YouTube Music page the layout doesn't name: found by its
     * name there for its songs, picture and videos; else what the layout has of it.
     */
    private suspend fun openProject(browseId: String, key: String, show: ((DetailPage) -> DetailPage) -> Unit) {
        val pages = com.music.bitchord.data.library.ArtistPages
        val artist = withContext(Dispatchers.IO) { pages.artist(key) }
        if (artist == null) {
            show { it.copy(songs = UiState.Error(text(R.string.series_section_unavailable))) }
            return
        }
        val found = withTimeoutOrNull(12_000) {
            YtMusicRepository.findArtistPageId(artist.name).getOrNull()?.let { YtMusicRepository.artistPage(it).getOrNull() }
        }
        val (songs, sections) = withContext(Dispatchers.IO) {
            val shelves = pages.pages()?.let { pages.shelvesOf(artist, it, found?.sections.orEmpty(), laidOutLabels(), found?.thumbnailUrl) }.orEmpty()
            val own = runCatching { com.music.bitchord.data.OwnLibrary.songsBy(artist.name) }.getOrDefault(emptyList())
            val laidOutSongs = pages.songsOf(artist.sections.flatMap { s -> s.items.map { it.id } })
            val ytSongs = found?.songs.orEmpty()
            val top = if (ytSongs.size < 5) {
                val pool = (ytSongs + own + laidOutSongs).distinctBy { it.videoId }
                runCatching { com.music.bitchord.data.ArtistTopTracks.topSongsFor(artist.name, pool) }.getOrDefault(emptyList())
                    .ifEmpty { pool }
            } else {
                ytSongs
            }
            top to shelves
        }
        show {
            it.copy(
                title = artist.name,
                thumbnailUrl = found?.thumbnailUrl ?: it.thumbnailUrl,
                songs = UiState.Success(songs.withArtwork(found?.thumbnailUrl ?: it.thumbnailUrl)),
                sections = sections,
                description = found?.description,
                subscriberCountText = found?.subscriberCountText,
                monthlyListenerCount = found?.monthlyListenerCount,
                subscription = found?.subscription,
            )
        }
        // Then what is new in pCloud.
        if (lookInPcloud(artist.name)) {
            val fresh = withContext(Dispatchers.IO) {
                pages.pages()?.let { pages.shelvesOf(artist, it, found?.sections.orEmpty(), laidOutLabels(), found?.thumbnailUrl) }
            } ?: return
            show { it.copy(sections = fresh) }
        }
    }

    /** BitChord Audio: an album of a catalog v3 page, its tracks from its files (each disc a part). */
    private fun openSeriesAlbum(browseId: String, title: String, subtitle: String, thumbnailUrl: String?) {
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = UiState.Loading,
            type = BrowseType.ALBUM,
        )
        viewModelScope.launch {
            val (pagePart, release) = browseId.removePrefix(com.music.bitchord.data.catalog.SeriesCatalog.PREFIX).split("#album/", limit = 2)
                .let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
            val (kind, slug) = pagePart.split('/', limit = 2).let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
            val got = withContext(Dispatchers.IO) {
                runCatching { com.music.bitchord.data.catalog.SeriesV3.album(kind, slug, release) }.getOrNull()
            }
            _detailStack.value = _detailStack.value.map { page ->
                if (page.browseId != browseId) page else if (got == null) {
                    page.copy(songs = UiState.Error(text(R.string.series_section_unavailable)))
                } else {
                    val (o, songs) = got
                    page.copy(
                        title = o.optString("title").ifBlank { page.title },
                        subtitle = listOfNotNull(o.optString("date").take(4).takeIf { it.isNotBlank() }, o.optString("type").takeIf { it.isNotBlank() })
                            .joinToString(" · ").ifBlank { page.subtitle },
                        thumbnailUrl = com.music.bitchord.data.catalog.SeriesCatalog.anyUrl(o.optString("cover").takeIf { it.isNotBlank() }) ?: page.thumbnailUrl,
                        songs = if (songs.isEmpty()) UiState.Error(text(R.string.series_page_empty)) else UiState.Success(songs),
                    )
                }
            }
        }
    }

    private fun seriesLabel(key: String): String = when (key) {
        "kind:anime" -> text(R.string.series_kind_anime)
        "kind:games" -> text(R.string.series_kind_game)
        "kind:artists" -> text(R.string.series_kind_artist)
        "albums" -> text(R.string.series_shelf_albums)
        "shelf:openings" -> text(R.string.series_shelf_openings)
        "shelf:endings" -> text(R.string.series_shelf_endings)
        "shelf:movies" -> text(R.string.series_shelf_movies)
        "shelf:insertAndOther" -> text(R.string.series_shelf_insert)
        "shelf:albumsAndSingles" -> text(R.string.series_shelf_albums_singles)
        "shelf:singles" -> text(R.string.series_shelf_singles)
        "shelf:albums" -> text(R.string.series_shelf_albums)
        "shelf:soundtracks" -> text(R.string.series_shelf_soundtracks)
        "shelf:characterSongs" -> text(R.string.series_shelf_character)
        "shelf:localizedVersions" -> text(R.string.series_shelf_localized)
        "shelf:games" -> text(R.string.series_shelf_games)
        "shelf:videos" -> text(R.string.series_shelf_videos)
        else -> key.substringAfter(':').replace(Regex("([a-z])([A-Z])"), "$1 $2").replaceFirstChar { it.uppercase() }
    }

    private fun openSpotifyPage(browseId: String, title: String, subtitle: String, thumbnailUrl: String?) {
        _detailStack.value += DetailPage(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnailUrl,
            songs = UiState.Loading,
            type = BrowseType.PLAYLIST,
        )
        viewModelScope.launch {
            val playlistId = browseId.removePrefix(SPOTIFY_PAGE_PREFIX)
            fun open() = _detailStack.value.any { it.browseId == browseId }
            fun setSongs(songs: UiState<List<Song>>) {
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId) it.copy(songs = songs) else it
                }
            }
            // The list only had a thumbnail; the full-size cover replaces it
            // once this page has asked for it.
            launch {
                val cover = runCatching { SpotifyLibrary.cover(playlistId) }.getOrNull() ?: return@launch
                _detailStack.value = _detailStack.value.map {
                    if (it.browseId == browseId) it.copy(thumbnailUrl = cover) else it
                }
            }
            val tracks = runCatching {
                SpotifyLibrary.tracks(playlistId) { soFar ->
                    setSongs(UiState.Success(soFar.map { it.asPendingSong() }))
                }
            }.getOrElse {
                setSongs(UiState.Error(it.message?.takeUnless(::isTechnical) ?: text(R.string.failed)))
                return@launch
            }
            if (tracks.isEmpty()) {
                setSongs(UiState.Error(text(R.string.spotify_empty_tracks)))
                return@launch
            }
            val gate = Semaphore(SPOTIFY_MATCH_PARALLELISM)
            coroutineScope {
                tracks.forEachIndexed { index, track ->
                    launch {
                        gate.withPermit {
                            if (!open()) return@withPermit
                            val match = runCatching { SpotifyImporter.matchTrack(track) }.getOrNull()
                            val found = match?.copy(thumbnailUrl = match.thumbnailUrl ?: track.imageUrl)
                                ?: track.asPendingSong().let {
                                    it.copy(videoId = SPOTIFY_MISSING_PREFIX + track.id)
                                }
                            _detailStack.value = _detailStack.value.map { page ->
                                val list = (page.songs as? UiState.Success<List<Song>>)?.data
                                if (page.browseId == browseId && list != null && index < list.size) {
                                    page.copy(songs = UiState.Success(list.toMutableList().also { it[index] = found }))
                                } else page
                            }
                        }
                    }
                }
            }
        }
    }

    private fun SpotifyTrack.asPendingSong() = Song(
        videoId = SPOTIFY_PENDING_PREFIX + id,
        title = title,
        artist = artist,
        thumbnailUrl = imageUrl,
        durationText = durationMs.takeIf { it > 0 }?.let { ms ->
            "%d:%02d".format(ms / 60000, ms / 1000 % 60)
        },
        albumName = album,
    )

    /**
     * Pushes one album, playlist or artist out of a device folder as a page of
     * its own, with the rows the folder already had in hand — so it opens on
     * its tracks rather than on a skeleton while the folder is read again.
     * [reloadLocalDetail] keeps it current from there, like any `local:` page.
     */
    fun openLocalGroup(group: LocalGroup) {
        if (_detailStack.value.lastOrNull()?.browseId == group.browseId) return
        _detailStack.value += DetailPage(
            browseId = group.browseId,
            title = group.title,
            subtitle = group.subtitle,
            thumbnailUrl = group.thumbnailUrl,
            songs = if (group.songs.isEmpty()) UiState.Error(text(R.string.no_tracks_here)) else UiState.Success(group.songs),
            type = group.type,
        )
    }

    /** Renames an open page in place — a device playlist, whose title is the store's. */
    fun retitleDetail(browseId: String, title: String) {
        if (title.isBlank()) return
        _detailStack.value = _detailStack.value.map { if (it.browseId == browseId) it.copy(title = title) else it }
    }

    fun reloadLocalDetail(browseId: String) {
        viewModelScope.launch {
            val state = localPageState(browseId) ?: return@launch
            _detailStack.value = _detailStack.value.map {
                if (it.browseId == browseId) {
                    it.copy(songs = state)
                } else it
            }
        }
    }

    /**
     * The listing behind a page whose tracks come from this device or a file
     * server rather than YouTube — a device folder, a release downloaded whole,
     * a playlist in the app's own store, a remote library, or one album or
     * artist grouped out of a folder — or null for every other page.
     *
     * The one place each of those is read, so opening a page, refreshing it
     * and queueing it from a menu can't disagree about what is on it.
     */
    /** BitChord Audio: [songs]' album as the Mac linked it (releases/albums/), or null when it hasn't. */
    private suspend fun linkedAlbumSongs(songs: List<Song>, name: String?): List<Song>? = runCatching {
        val album = com.music.bitchord.data.library.Releases.albumFor(songs, name) ?: return@runCatching null
        withContext(Dispatchers.Default) { com.music.bitchord.data.library.Releases.run { songsOf(album).withAnyToPlay() } }
    }.getOrNull()

    private suspend fun localPageState(browseId: String): UiState<List<Song>>? {
        val context = getApplication<Application>()
        fun nonEmpty(songs: List<Song>, empty: () -> String): UiState<List<Song>> =
            if (songs.isEmpty()) UiState.Error(empty()) else UiState.Success(songs)

        // BitChord Audio: an album of yours (pCloud and your YouTube Music uploads joined).
        com.music.bitchord.data.OwnLibrary.albumSongs(browseId)?.let { songs ->
            // With the album's whole list from the catalogues when one has it: the songs
            // you lack greyed in their places.
            // BitChord Audio: the album the Mac linked this folder to — YouTube Music's tracklist,
            // order and cover with your files in their places — when it has one.
            linkedAlbumSongs(songs, com.music.bitchord.data.OwnLibrary.albumNameOf(browseId))?.let { return nonEmpty(it) { text(R.string.no_tracks_here) } }
            val name = com.music.bitchord.data.OwnLibrary.albumNameOf(browseId)
            val full = if (name != null) runCatching { com.music.bitchord.data.AlbumReference.complete(name, songs) }.getOrDefault(songs) else songs
            return nonEmpty(full) { text(R.string.no_tracks_here) }
        }
        // BitChord Audio: an album only your library has, as the Mac mapped it: never YouTube Music's to open.
        if (com.music.bitchord.data.library.Releases.isFolderAlbum(browseId)) {
            withContext(Dispatchers.IO) { com.music.bitchord.data.library.ArtistPages.pageOf(browseId)?.let(com.music.bitchord.data.library.ArtistPages::releaseSongs) }
                ?.takeIf { it.isNotEmpty() }?.let { return UiState.Success(it) }
            val songs = withContext(Dispatchers.IO) { runCatching { com.music.bitchord.data.library.Releases.folderAlbumSongs(browseId) }.getOrDefault(emptyList()) }
            return nonEmpty(songs) { text(R.string.no_tracks_here) }
        }
        // BitChord Audio: a release of a laid-out artist page.
        if (com.music.bitchord.data.library.ArtistPages.isPage(browseId)) {
            val songs = withContext(Dispatchers.IO) {
                com.music.bitchord.data.library.ArtistPages.releaseSongs(browseId) ?: com.music.bitchord.data.library.ArtistPages.group(browseId, laidOutLabels())?.songs
            }
            return nonEmpty(songs.orEmpty()) { text(R.string.no_tracks_here) }
        }
        // BitChord Audio: an artist page's "Liked songs".
        com.music.bitchord.data.LikedByArtist.parse(browseId)?.let { (artistId, name) ->
            return nonEmpty(com.music.bitchord.data.LikedByArtist.songs(name, artistId)) { text(R.string.liked_by_artist_empty) }
        }
        if (OfflinePlaylists.isOfflinePlaylist(browseId)) {
            // A playlist deleted while its page was still reachable — from
            // "Playing from", say — is an empty page, not a YouTube lookup.
            val playlist = OfflinePlaylists.get(browseId) ?: return UiState.Error(text(R.string.no_tracks_here))
            return nonEmpty(LocalMediaRepository.present(context, playlist.songs)) {
                text(if (playlist.isLiked) R.string.offline_liked_empty else R.string.offline_playlist_empty)
            }
        }
        com.music.bitchord.data.spotify.LocalPlaylistStore.getPlaylist(browseId)?.let { playlist ->
            return nonEmpty(playlist.songs) { text(R.string.spotify_import_empty_playlist) }
        }
        remoteLibrary(browseId)?.let { return remoteSongsState(it) }
        LocalGroups.folderOf(browseId)?.let { folderId ->
            // Read off a fresh listing of the folder it came from: a grouping
            // has nothing of its own to read, and whatever the folder says
            // when it can't be listed is what this page says too.
            // BitChord Audio: an album of your pCloud files is read off the
            // library already listed, not a fresh listing of the whole server
            // (which takes minutes on a big one).
            if (folderId == com.music.bitchord.data.webdav.WebDavConfig.BROWSE_ID) {
                if (com.music.bitchord.data.webdav.WebDavRepository.count() > 0 || com.music.bitchord.data.webdav.WebDavRepository.library().isNotEmpty()) {
                    val songs = LocalGroups.songsInLibrary(browseId)
                    linkedAlbumSongs(songs, LocalGroups.albumNameOf(browseId))?.let { return nonEmpty(it) { text(R.string.no_tracks_here) } }
                    val name = LocalGroups.albumNameOf(browseId)
                    val full = if (name != null) runCatching { com.music.bitchord.data.AlbumReference.complete(name, songs) }.getOrDefault(songs) else songs
                    return nonEmpty(full) { text(R.string.no_tracks_here) }
                }
            }
            return when (val folder = localPageState(folderId)) {
                is UiState.Success -> nonEmpty(LocalGroups.songsOf(browseId, folder.data)) { text(R.string.no_tracks_here) }
                null -> UiState.Error(text(R.string.no_tracks_here))
                else -> folder
            }
        }
        return when {
            Downloads.recordIdOf(browseId) != null ->
                nonEmpty(downloadedPlaylist(browseId)) { text(R.string.downloaded_playlist_empty) }
            browseId == "local:downloads" ->
                nonEmpty(Downloads.getDownloadedSongs(context)) { "No downloaded tracks" }
            browseId == CACHE_FOLDER_BROWSE_ID -> cachedSongsState()
            browseId == "local:all" -> if (!LocalMediaRepository.hasStoragePermission(context)) {
                UiState.Error(text(R.string.storage_required_read))
            } else {
                nonEmpty(LocalMediaRepository.getLocalMusic(context)) { text(R.string.no_local_audio_found) }
            }
            else -> null
        }
    }

    /**
     * The tracks of the downloaded playlist [browseId] names that are still on
     * disk, in the order the playlist had.
     *
     * The download record already names those files, so opening this page must
     * not scan every unrelated download first. [Downloads.getCollectionSongs]
     * verifies only this collection and still collapses aliases that point to
     * the same saved file.
     *
     * Empty is the honest answer for a record whose files have all been deleted
     * from under it, and callers turn that into an empty-state message rather than
     * into a blank page.
     */
    private suspend fun downloadedPlaylist(browseId: String): List<Song> {
        val id = Downloads.recordIdOf(browseId) ?: return emptyList()
        return Downloads.getCollectionSongs(getApplication(), id)
    }

    /**
     * The downloaded copy of the release YouTube calls [browseId], if there
     * is one. A playlist is filed under whichever id it was downloaded from,
     * which may or may not carry the `VL` its page id does.
     */
    private suspend fun downloadedCopyOf(browseId: String): List<Song> {
        val bare = browseId.removePrefix("VL")
        val id = Downloads.collections.value.keys.firstOrNull { it.removePrefix("VL") == bare } ?: return emptyList()
        return Downloads.getCollectionSongs(getApplication(), id)
    }

    /**
     * The Cached songs folder: the YouTube and JioSaavn tracks the song cache
     * is holding, most recently played first. See [AudioCache.cachedSongs].
     */
    private suspend fun cachedSongsState(): UiState<List<Song>> {
        val songs = AudioCache.cachedSongs().map { it.song }
        return if (songs.isEmpty()) UiState.Error(text(R.string.cached_songs_empty)) else UiState.Success(songs)
    }

    /**
     * Follows a detail page's continuations in the background, appending each
     * page to what is already being read.
     *
     * A playlist of a few hundred tracks is several round trips, and taking
     * them before showing anything meant a spinner for all of them. Growing
     * the list underneath the reader is also what makes it safe to keep
     * following continuations however deep the playlist runs — nobody is
     * waiting on the last one — so a playlist past YouTube's ~1000-track,
     * ten-page shelf still loads to the end instead of stopping there.
     *
     * Stops the moment the page leaves the stack: there is no one to append
     * for. A page that adds nothing new (below) is the other exit, for a feed
     * that loops back on itself instead of running dry.
     */
    private fun fillIn(browseId: String, token: String, artworkFallback: String?) {
        fillInJobs[browseId]?.cancel()
        fillInJobs[browseId] = viewModelScope.launch {
            // Publish and draw the first response before spending the shared
            // connection on page two. On a long playlist the continuation can
            // otherwise start in the same main-loop turn as the state update,
            // making a ready first screen feel as if it were still loading.
            delay(150)
            var next: String? = token
            while (next != null) {
                val token = next
                // One dropped request used to end the walk for good, leaving a
                // long playlist cut short on screen and in its menu (#1178).
                val fetched = retryingOrNull(FILL_IN_RETRIES_MS) {
                    YtMusicRepository.moreSongs(token).getOrNull()
                } ?: return@launch
                // Repository calls may finish after cancellation. Do not let
                // an in-flight UI page append after the playback service has
                // taken the continuation over.
                currentCoroutineContext().ensureActive()
                // The same page can be on the stack twice (opened again from
                // inside itself). One walk per browseId grows every copy; a
                // second walk replaces the first, so each copy merges by key
                // and only takes a token from a page that taught it something.
                val stack = _detailStack.value
                if (stack.none { it.browseId == browseId }) return@launch
                var progressed = false
                val updated = stack.map { current ->
                    if (current.browseId != browseId) return@map current
                    val existing = (current.songs as? UiState.Success)?.data ?: return@map current
                    val known = existing.mapTo(HashSet()) { it.contextEntryKey() }
                    // BitChord Audio: a liked song is in Liked Music once (the saved copy and the
                    // fetched pages can disagree on setVideoId, which doubled the list).
                    val likedIds = if (browseId in LikedMusicCache.IDS) existing.mapTo(HashSet()) { it.videoId } else null
                    val added = fetched.songs
                        .filter { known.add(it.contextEntryKey()) && (likedIds == null || likedIds.add(it.videoId)) }
                        .withArtwork(artworkFallback)
                    val knownVideoIds = (existing + added).mapTo(HashSet()) { it.videoId }
                    // Suggestions can arrive on a later page than the real
                    // tracks, once the playlist's own continuation runs dry —
                    // see parsePlaylistShelf — so they're tracked separately
                    // rather than folded into [known].
                    val knownSuggested = current.suggestedSongs.mapTo(HashSet()) { it.videoId }
                    val addedSuggested = fetched.suggested
                        .filter { it.videoId !in knownVideoIds && knownSuggested.add(it.videoId) }
                        .withArtwork(artworkFallback)
                    if (added.isEmpty() && addedSuggested.isEmpty()) return@map current
                    progressed = true
                    current.copy(
                        songs = UiState.Success(existing + added),
                        suggestedSongs = current.suggestedSongs + addedSuggested,
                        continuation = fetched.continuation,
                    )
                }
                // A page with nothing new for any copy means the feed has looped
                // back rather than run dry with a token still attached.
                if (!progressed) break
                _detailStack.value = updated
                next = fetched.continuation
            }
            // BitChord Audio: a complete walk of any other playlist is kept too.
            val walked = _detailStack.value.lastOrNull { it.browseId == browseId }
            if (walked != null && browseId !in LikedMusicCache.IDS && (walked.type == BrowseType.PLAYLIST || walked.type == BrowseType.ALBUM)) {
                (walked.songs as? UiState.Success)?.data?.let { songs ->
                    withContext(Dispatchers.IO) {
                        com.music.bitchord.data.PlaylistPageCache.save(browseId, songs)
                        // The whole list: songs no longer in it are let go of too.
                        com.music.bitchord.download.KeptPlaylists.sync(browseId, songs, complete = true, title = walked.title)
                    }
                }
            }
            // BitChord Audio: a complete walk of Liked Music is what gets saved.
            if (browseId in LikedMusicCache.IDS) {
                (_detailStack.value.lastOrNull { it.browseId == browseId }?.songs as? UiState.Success)
                    ?.data?.let { walked ->
                        LikedMusicCache.save(_activeProfileId.value, walked)
                        // Walked to its end: the saved list is YouTube's whole list again.
                        if (next == null) LikedMusicCache.walkedWhole()
                        // Your local likes stay in the page shown, wherever they were liked.
                        val shown = withLocalLikes(walked)
                        if (shown != walked) {
                            _detailStack.value = _detailStack.value.map { p ->
                                if (p.browseId == browseId) p.copy(songs = UiState.Success(shown)) else p
                            }
                        }
                    }
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (fillInJobs[browseId] === job) fillInJobs.remove(browseId)
            }
        }
    }

    /**
     * Applies the service-owned canonical context to its matching open page.
     *
     * The service only materialises a small queue window, while its registry
     * keeps the complete canonical list. Mirroring that registry here avoids a
     * page that appears to stop growing as soon as playback starts.
     */
    private fun applyBoundedContextSnapshot(snapshot: BoundedContextRequests.Snapshot) {
        val browseId = snapshot.request.source.id ?: return
        val stack = _detailStack.value
        val index = stack.indexOfLast { it.browseId == browseId }
        if (index < 0) return
        val page = stack[index]
        if (page.type != BrowseType.ALBUM && page.type != BrowseType.PLAYLIST) return
        // BitChord Audio: Liked Music is all here already, from its saved list. What plays is a
        // copy whose rows YouTube numbered differently: added in, it doubled the list to 7,800.
        if (browseId in LikedMusicCache.IDS && LikedMusicCache.likedSongs.value.isNotEmpty()) return
        // Exactly one loader walks the continuation. While the service owns
        // it the page's own fill-in stops; when the service gives up (or never
        // took it — a party, a Cast race) the page resumes from the newest token.
        if (snapshot.serviceOwned) {
            if (snapshot.continuationToken != null) fillInJobs.remove(browseId)?.cancel()
        } else if (snapshot.released && snapshot.continuationToken != null &&
            fillInJobs[browseId]?.isActive != true
        ) {
            fillIn(browseId, snapshot.continuationToken, page.thumbnailUrl)
        }
        val existing = (page.songs as? UiState.Success)?.data ?: return
        val known = existing.mapTo(HashSet()) { it.contextEntryKey() }
        val added = snapshot.songs
            .filter { known.add(it.contextEntryKey()) }
            .withArtwork(page.thumbnailUrl)
        // Never move the page's token backwards: a page whose own fill-in is
        // ahead of the service would otherwise hand a later tap a token for
        // songs it already has, which the registry rejects as a duplicate page.
        val continuation = if (snapshot.songs.size >= existing.size) snapshot.continuationToken else page.continuation
        if (added.isEmpty() && page.continuation == continuation) return
        _detailStack.value = stack.toMutableList().also {
            it[index] = page.copy(
                songs = UiState.Success(existing + added),
                continuation = continuation,
            )
        }
    }

    /**
     * Returns the newest page snapshot for a bounded playback handoff. The
     * page's own fill-in keeps running until the service reports that it has
     * taken the continuation over (see [applyBoundedContextSnapshot]); the
     * tap may yet go down another path, and cancelling here left the page
     * permanently cut short whenever it did.
     */
    fun takePlaybackContext(browseId: String): DetailPage? {
        val stack = _detailStack.value
        val index = stack.indexOfLast { it.browseId == browseId }
        if (index < 0) return null
        val mirrored = BoundedContextRequests.snapshot.value
            ?.takeIf { it.request.source.id == browseId }
        if (mirrored != null) {
            applyBoundedContextSnapshot(mirrored)
            return _detailStack.value.getOrNull(index)
        }
        return stack[index]
    }

    /**
     * An album's track listing doesn't repeat the cover on every row — the
     * page carries it once — so rows arrive with no artwork and stay blank
     * through to the queue and the notification. Fall back to the page's.
     */
    private fun List<Song>.withArtwork(fallback: String?): List<Song> {
        // BitChord Audio: the liked list's own star is no song's cover.
        if (fallback == null || fallback.startsWith("android.resource://")) return this
        return map { if (it.thumbnailUrl == null) it.copy(thumbnailUrl = fallback) else it }
    }

    /**
     * Home and Explore cards don't say what they point at, and an artist
     * fetched as an album only yields the five songs on its landing page.
     * YouTube's browse ids are prefixed by kind, so use that.
     *
     * Public because the long-press menus ask the same question of a card
     * before offering to queue what is behind it — an artist is not a running
     * order, so it gets no queue actions.
     */
    fun browseTypeOf(browseId: String, fallback: BrowseType = BrowseType.OTHER): BrowseType =
        Companion.browseTypeOf(browseId, fallback)

    /**
     * Every track behind an album or playlist, handed to [onResult] once it is
     * all in.
     *
     * What a long-press on a card is acting on. A card has nothing but a browse
     * id — its page was never opened, so there is no track list anywhere to
     * read — and "add this album to the queue" means the whole album, so this
     * follows continuations to the end rather than taking the first page.
     *
     * Runs in [viewModelScope], not the caller's: the sheet the tap came from
     * closes immediately, and a three-hundred-track playlist must not be
     * abandoned halfway because of it.
     */
    fun collectSongs(
        browseId: String,
        artworkFallback: String? = null,
        onResult: (Result<List<Song>>) -> Unit,
    ) {
        viewModelScope.launch {
            val result = when (val local = localPageState(browseId)) {
                is UiState.Success -> Result.success(local.data)
                is UiState.Error -> Result.failure(IllegalStateException(local.message))
                UiState.Loading -> Result.failure(IllegalStateException(text(R.string.no_tracks_here)))
                // BitChord Audio: Liked Music is the list its page shows, not YouTube's read again.
                null -> (if (browseId in LikedMusicCache.IDS) {
                    val profile = _activeProfileId.value
                    withContext(Dispatchers.IO) { LikedMusicCache.load(profile) }?.let { Result.success(likedMusicShown(profile, it.songs)) }
                } else null) ?: YtMusicRepository.allSongs(browseId)
            }
            onResult(result.map { it.withArtwork(artworkFallback) })
        }
    }

    /** Pops one page; returns false when there was nothing to pop. */
    fun closeDetail(): Boolean {
        val stack = _detailStack.value
        if (stack.isEmpty()) return false
        _detailStack.value = stack.dropLast(1)
        navigator.onDetailStackShrunk(_detailStack.value.size)
        return true
    }

    /**
     * Loads the channel list, unless it is already in hand.
     *
     * @param force refetch even if it is — after a switch, since the list
     *   itself reports which channel is active.
     */
    fun loadChannels(force: Boolean = false) {
        if (!_signedIn.value) return
        if (_channelsLoading.value) return
        if (!force && _channels.value.isNotEmpty()) return
        viewModelScope.launch {
            _channelsLoading.value = true
            YtMusicRepository.accountChannels()
                .onSuccess {
                    _channels.value = it
                    persistDetectedProfiles(it)
                }
            _channelsLoading.value = false
        }
    }

    /**
     * Acts as [channel] from here on.
     *
     * Everything already on screen belongs to the channel being left — its
     * library, its hearts, its playlists — so the switch clears them and
     * refetches rather than letting the new identity's pages arrive one at a
     * time on top of the old one's.
     */
    fun selectChannel(channel: AccountChannel) {
        val accountId = _activeAccountId.value ?: return
        val profile = YouTubeProfile(
            profileId = profileId(channel.pageId, channel.dataSyncId, channel.name),
            name = channel.name, handle = channel.subtitle, avatar = channel.thumbnailUrl,
            pageId = channel.pageId, dataSyncId = channel.dataSyncId,
            isBrandAccount = channel.pageId != null,
        )
        selectProfile(accountId, profile.profileId, profile)
    }

    /**
     * A session lifted out of the in-app browser — a fresh sign-in, or the same
     * login now pointed at a different channel.
     *
     * One path for both because they differ in exactly one thing: whether the
     * cookie is new. What follows — adopt the identity the captured page
     * reported, remember it, and refetch everything that belongs to a listener
     * — is the same work either way.
     */
    fun onWebSession(
        session: CapturedSession,
        mode: WebSessionMode,
        onComplete: (Boolean) -> Unit = {},
    ) {
        if (!session.loggedIn) {
            onComplete(false)
            return
        }
        val oldAccountId = _activeAccountId.value
        val oldProfileId = _activeProfileId.value
        viewModelScope.launch {
            // Validate the exact cookie/profile pair before writing any of it.
            // The old implementation persisted first and unconditionally set
            // signedIn=true; a half-finished channel chooser therefore became
            // a durable broken "Personal" account.
            Innertube.cookie = session.cookie
            Innertube.adoptSessionScope(
                pageId = session.pageId,
                dataSyncId = session.dataSyncId,
                authUser = session.authUser,
                visitorData = session.visitorData,
                clientVersion = session.clientVersion,
                loggedIn = true,
            )
            Innertube.selectChannel(session.pageId, session.dataSyncId, session.authUser)

            val account = withTimeoutOrNull(20_000L) {
                var result = YtMusicRepository.account()
                if (result.isFailure) {
                    delay(750L)
                    result = YtMusicRepository.account()
                }
                result.getOrNull()
            }
            if (account == null) {
                restoreActiveSession(oldAccountId, oldProfileId)
                onComplete(false)
                return@launch
            }

            // A channel switch is another identity under the same Google
            // login, never a new Google account. For a fresh sign-in, matching
            // a non-empty email upgrades the existing entry instead of adding
            // a duplicate after cookies rotate.
            val accountId = when (mode) {
                WebSessionMode.SWITCH_CHANNEL -> oldAccountId
                WebSessionMode.SIGN_IN -> authStore.sessions.firstOrNull {
                    account.email.isNotBlank() && it.email.equals(account.email, ignoreCase = true)
                }?.accountId ?: sessionId(session.cookie, null)
            }
            if (accountId == null) {
                restoreActiveSession(oldAccountId, oldProfileId)
                onComplete(false)
                return@launch
            }
            val previous = authStore.sessions.firstOrNull { it.accountId == accountId }
            val selectedProfileId = profileId(session.pageId, session.dataSyncId, account.name)
            val profile = YouTubeProfile(
                profileId = selectedProfileId,
                name = account.name,
                handle = account.email,
                avatar = account.thumbnailUrl,
                pageId = session.pageId,
                dataSyncId = session.dataSyncId,
                authUser = session.authUser,
                isBrandAccount = session.pageId != null,
            )
            val hasRealIdentity = profile.pageId != null || profile.dataSyncId != null
            val profiles = previous?.profiles.orEmpty().filterNot { known ->
                known.profileId == profile.profileId ||
                    (hasRealIdentity && known.profileId.startsWith("profile:"))
            } + profile
            val stored = GoogleAccountSession(
                accountId = accountId,
                cookie = session.cookie,
                name = account.name,
                email = account.email,
                profiles = profiles,
                activeProfileId = profile.profileId,
            )

            val wasSignedIn = _signedIn.value
            if (wasSignedIn) cacheCurrentListener()
            authStore.upsertSession(stored)
            authStore.cookie = session.cookie // legacy compatibility only
            _googleAccounts.value = authStore.sessions
            _activeAccountId.value = accountId
            _activeProfileId.value = profile.profileId
            _selectedChannelKey.value = profile.profileId
            _selectedChannelName.value = account.name
            _account.value = account
            _channels.value = emptyList()
            _signedIn.value = true

            // Every resolver verdict and personalised page belongs to the
            // identity that was active before validation succeeded.
            StreamResolver.onSessionChanged()
            if (wasSignedIn) clearListenerState()
            reloadForAccount()
            loadChannels(force = true)
            onComplete(true)
        }
    }

    /** Put request signing back exactly as it was after a rejected candidate. */
    private fun restoreActiveSession(accountId: String?, selectedProfileId: String?) {
        val account = authStore.sessions.firstOrNull { it.accountId == accountId }
        val profile = account?.profiles?.firstOrNull { it.profileId == selectedProfileId }
        Innertube.cookie = account?.cookie
        Innertube.selectChannel(profile?.pageId, profile?.dataSyncId, profile?.authUser)
    }

    /** Selects an identity without ever allowing a response to replace it. */
    fun selectProfile(accountId: String, selectedProfileId: String, supplied: YouTubeProfile? = null) {
        val source = _googleAccounts.value.firstOrNull { it.accountId == accountId } ?: return
        val profile = supplied ?: source.profiles.firstOrNull { it.profileId == selectedProfileId } ?: return
        if (accountId == _activeAccountId.value && profile.profileId == _activeProfileId.value) return
        cacheCurrentListener()
        val index = source.profiles.indexOfFirst { it.profileId == profile.profileId }
        val updatedProfiles = if (index >= 0) {
            source.profiles.toMutableList().apply { set(index, profile) }
        } else {
            source.profiles + profile
        }
        val updated = source.copy(
            profiles = updatedProfiles,
            activeProfileId = profile.profileId,
        )
        authStore.upsertSession(updated)
        authStore.select(accountId, profile.profileId)
        _googleAccounts.value = authStore.sessions
        _activeAccountId.value = accountId
        _activeProfileId.value = profile.profileId
        authStore.cookie = updated.cookie
        Innertube.cookie = updated.cookie
        Innertube.selectChannel(profile.pageId, profile.dataSyncId, profile.authUser)
        _selectedChannelKey.value = profile.profileId
        _selectedChannelName.value = profile.name
        StreamResolver.onSessionChanged()
        clearListenerState(restoreCached = true)
        reloadForAccount()
    }

    /** Returns false at an edge, allowing the avatar to play its elastic cue. */
    fun stepProfile(forward: Boolean): Boolean {
        val target = adjacentProfile(_googleAccounts.value, _activeAccountId.value, _activeProfileId.value, forward)
            ?: return false
        selectProfile(target.first, target.second)
        return true
    }

    fun removeAccount(accountId: String) {
        val fallback = authStore.removeAccount(accountId)
        _googleAccounts.value = authStore.sessions
        if (fallback == null) { signOut(); return }
        selectProfile(fallback.accountId, fallback.activeProfileId ?: fallback.profiles.firstOrNull()?.profileId ?: return)
    }

    private fun persistDetectedProfiles(channels: List<AccountChannel>) {
        val accountId = _activeAccountId.value ?: return
        val current = authStore.sessions.firstOrNull { it.accountId == accountId } ?: return
        val detected = channels.map { channel -> YouTubeProfile(
            profileId(channel.pageId, channel.dataSyncId, channel.name), channel.name, channel.subtitle,
            channel.thumbnailUrl, channel.pageId, channel.dataSyncId,
            isBrandAccount = channel.pageId != null,
        ) }
        // A profile captured before its channel existed carries a provisional,
        // name-hash id (see profileId()) rather than the pageId/dataSyncId Google
        // reports here once the channel is live. Once Google actually reports a
        // channel, that placeholder is stale — it would have been listed here
        // too if it still lacked real ids — and it's dropped rather than kept
        // alongside the identity it was standing in for. An empty response
        // (channel not created yet, or a transient miss) must never drop it.
        val stalePlaceholder = if (detected.isEmpty()) emptySet() else current.profiles
            .filter { it.profileId.startsWith("profile:") }
            .map { it.profileId }
            .toSet()
        // Keep the captured active identity if Google's endpoint temporarily
        // omits it; an empty/partial response must never erase a selection.
        val profiles = (current.profiles.filter { known ->
            known.profileId !in stalePlaceholder && detected.none { it.profileId == known.profileId }
        } + detected)
        val selected = when {
            current.activeProfileId != null && current.activeProfileId !in stalePlaceholder -> current.activeProfileId
            current.activeProfileId in stalePlaceholder -> detected.singleOrNull()?.profileId
            else -> null
        } ?: profiles.firstOrNull()?.profileId
        authStore.upsertSession(current.copy(profiles = profiles, activeProfileId = selected), activate = false)
        _googleAccounts.value = authStore.sessions
    }

    /**
     * Drops everything on screen that belongs to the identity being left.
     *
     * The hearts, the playlists and the library are all answers to "who is
     * asking", so keeping them across a switch shows the new channel the old
     * one's music until each page happens to be refetched.
     */
    private fun cacheCurrentListener() {
        val key = listenerKey() ?: return
        listenerCache[key] = ListenerSnapshot(
            _account.value, _library.value, _history.value, _playlists.value, _playlistOwned.value,
        )
    }

    private fun listenerKey(): String? = _activeAccountId.value?.let { accountId ->
        _activeProfileId.value?.let { profileId -> "$accountId:$profileId" }
    }

    private fun clearListenerState(restoreCached: Boolean = false) {
        _account.value = null
        likedSyncJob?.cancel()
        LikeState.clear()
        _playlistsLoading.value = false
        _playlists.value = emptyList()
        _playlistOwned.value = emptyMap()
        ownershipInFlight.clear()
        _songMenu.value = null
        _library.value = UiState.Loading
        _history.value = UiState.Loading
        if (restoreCached) listenerCache[listenerKey()]?.let { cached ->
            _account.value = cached.account
            _library.value = cached.library
            _history.value = cached.history
            _playlists.value = cached.playlists
            _playlistOwned.value = cached.owned
        }
    }

    /**
     * Everything that is "the signed-in listener's", refetched.
     *
     * The scope comes first, and inside one coroutine rather than beside them:
     * which channel the session acts as decides what "the library" and "the
     * history" even refer to, so loading them first and scoping second shows
     * the listener the wrong account's music and then silently disagrees with
     * itself.
     */
    private fun reloadForAccount() {
        viewModelScope.launch {
            Innertube.ensureSessionScope()
            loadHome()
            loadLibrary()
            loadAccount()
            loadPlaylists()
        }
    }

    fun signOut() {
        // In a multi-account install, sign out removes only the current Google
        // session and restores another one. A legacy single-account install
        // retains the familiar full sign-out behaviour.
        val current = _activeAccountId.value
        if (current != null && authStore.sessions.size > 1) {
            removeAccount(current)
            return
        }
        authStore.signOut()
        Innertube.cookie = null
        // The mirror image: verdicts reached with a session in hand say nothing
        // about what an anonymous walk will be told, and the clients stood down
        // for refusing the session deserve a fresh hearing without it.
        StreamResolver.onSessionChanged()
        _signedIn.value = false
        _account.value = null
        Innertube.selectChannel(null, null)
        _channels.value = emptyList()
        _selectedChannelKey.value = null
        _selectedChannelName.value = null
        _googleAccounts.value = emptyList()
        _activeAccountId.value = null
        _activeProfileId.value = null
        _library.value = UiState.Loading
        // Ratings and playlists belong to the account that just left; keeping
        // them would show the next signed-in user someone else's hearts.
        likedSyncJob?.cancel()
        LikeState.clear()
        _playlists.value = emptyList()
        _playlistOwned.value = emptyMap()
        ownershipInFlight.clear()
        _songMenu.value = null
        loadHome()
    }

    private fun Throwable.friendly(): String = when {
        message?.contains("resolve host", true) == true ||
            message?.contains("Unable to resolve", true) == true -> text(R.string.no_internet_connection)
        message?.contains("401") == true || message?.contains("403") == true ->
            text(R.string.youtube_request_rejected)
        else -> message?.takeUnless(::isTechnical) ?: text(R.string.something_went_wrong)
    }

    private fun text(id: Int): String = getApplication<Application>().getString(id)
}

/** BitChord Audio: whether [message] is a server's or the program's own words, for the log and not for a page. */
internal fun isTechnical(message: String): Boolean =
    message.length > 160 || TECHNICAL.containsMatchIn(message)

private val TECHNICAL = Regex("""https?://|[{}]|Exception|\b(?:java|kotlin|kotlinx|android|io\.ktor|okhttp3)\.|\binvalid: \d{3}\b|\bHTTP \d{3}\b""")

/** Waits before each retry of a page's fill-in, as the service's own loader waits. */
private val FILL_IN_RETRIES_MS = longArrayOf(2_000L, 5_000L, 15_000L)

/** [attempt], then again after each of [waitsMs] while it answers null; null if it never answers. */
internal suspend fun <T : Any> retryingOrNull(waitsMs: LongArray, attempt: suspend () -> T?): T? {
    attempt()?.let { return it }
    for (wait in waitsMs) {
        delay(wait)
        attempt()?.let { return it }
    }
    return null

}

/**
 * What one lyrics lookup for the playing track was made under. The order and
 * the syllable preference pick a different answer from the same providers, so
 * a change in either is a new lookup, as switching a source on or off is.
 */
internal fun lyricsLookupKey(
    videoId: String,
    sources: Set<LyricsSource>,
    order: List<LyricsSource>,
    prioritizeSyllableSync: Boolean,
): List<Any> = listOf(videoId, sources, order, prioritizeSyllableSync)

    // BitChord Audio: for adding your own songs to an album page.
private val LIVE_WORD = Regex("""(?i)\blive\b|ライブ|\bconcert\b|\bin concert\b""")

    /** The same track: same song by its titles in any script, or a shared title word and the same length (±3 s). */
private fun sameTrack(a: Song, b: Song): Boolean {
        if (com.music.bitchord.data.OwnLibrary.sameSong(a, b)) return true
        fun secs(s: Song) = s.durationText?.split(':')?.mapNotNull { it.trim().toIntOrNull() }?.fold(0) { acc, p -> acc * 60 + p }
        val da = secs(a) ?: return false
        val db = secs(b) ?: return false
        if (kotlin.math.abs(da - db) > 3) return false
        fun words(t: String) = t.lowercase().split(NameText.NOT_WORD).filter { it.length >= 3 }.toSet()
        val wa = words(a.title) + com.music.bitchord.data.sources.OwnFileMatcher.allKeys(a.title)
        val wb = words(b.title) + com.music.bitchord.data.sources.OwnFileMatcher.allKeys(b.title)
        return wa.any { it in wb }
    }
