package com.music.bitchord.ui.player

import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.isSpecified
import com.music.bitchord.data.model.ArtistCredit
import com.music.bitchord.data.model.CreditSegment
import com.music.bitchord.data.model.creditSegments
import com.music.bitchord.data.text.NameText
import com.music.bitchord.sharedui.resources.*
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import dev.chrisbanes.haze.HazeState
import com.music.bitchord.ui.components.liveMenuFrost
import com.music.bitchord.ui.components.MenuFrostDark
import com.music.bitchord.playback.PlaybackPosition
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.Battery3Bar
import androidx.compose.material.icons.rounded.Battery5Bar
import androidx.compose.material.icons.rounded.BatteryFull

import org.jetbrains.compose.resources.DrawableResource
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.draw.alpha
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Image as CoverIcon
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.Alignment
import androidx.compose.ui.zIndex
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.vectorResource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.ui.components.LINE_FADE
import com.music.bitchord.ui.graphics.fadingEdges
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.icons.BitChordIcons
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.listentogether.PartyMember
import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.AutoMixVisualPhase
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * How long the shuffle glyph ignores further taps after one lands.
 *
 * Toggling shuffle replaces the upcoming stretch of the live queue. A second
 * tap while that command is crossing the session boundary could otherwise ask
 * to undo work that has not landed yet. One tap is all a toggle can usefully
 * mean in that window, so the rest are dropped rather than queued behind it.
 */
private const val SHUFFLE_TAP_WINDOW_MS = 400L
/**
 * The same gate for AutoPlay, held longer because its work is heavier: the
 * toggle crosses to the playback service, tears down the in-flight suggestion
 * load, and then either strips AutoPlay's tracks out of the queue or goes back
 * to the network for a fresh set of them.
 */
private const val AUTOPLAY_TAP_WINDOW_MS = 700L

/**
 * "Playing from …", "Played by …" or the radio station — what the player is
 * playing *out of*, in the words the caption uses.
 */
@Composable
internal fun playbackOriginText(song: Song, playedBy: String?): String =
    playedBy?.let {
        stringResource(Res.string.played_by, it)
    } ?: song.radioName?.let {
        stringResource(Res.string.playing_radio, it)
    } ?: stringResource(
        Res.string.playing_from,
        song.playbackSource ?: song.albumName ?: stringResource(Res.string.queue),
    )

/**
 * The small caption naming what the player is playing out of — see
 * [playbackOriginText]. Tappable, back to that place.
 */
@Composable
internal fun PlaybackOriginCaption(
    text: String,
    onClick: () -> Unit,
    textAlign: TextAlign,
    /** Inside the touch target, so it widens what a finger can hit. */
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val chrome = LocalPlayerChrome.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            shadow = Shadow(
                color = Color.Black.copy(alpha = 0.55f),
                offset = Offset(0f, 1f),
                blurRadius = 4f,
            ),
        ),
        color = Color.White.copy(alpha = if (chrome) CHROME_FULL_ALPHA else 1f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = textAlign,
        modifier = modifier
            .additiveChrome(chrome)
            .clickable(onClick = onClick)
            .padding(contentPadding),
    )
}

/** How far [PlayerScrubber] draws its times above the slot they are laid out in. */
internal val SCRUBBER_LABEL_LIFT = 9.dp

/**
 * The seek bar, with elapsed and remaining either side under it and
 * [centerLabel] — the quality badge — between them.
 */
@Composable
internal fun PlayerScrubber(
    /**
     * Where the handle is, read in here so the playhead's tick recomposes the
     * bar and its two times rather than the player the bar sits in.
     */
    shown: () -> Float,
    durationMs: Long,
    /** A version switch's wait, drawn along the bar — see [ThinSlider.loading]. */
    loading: Boolean,
    /** An analysed Automix handoff, drawn as a travelling sheen. */
    mixing: Boolean,
    transitionWindow: ClosedFloatingPointRange<Float>?,
    onScrub: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    centerLabel: @Composable BoxScope.() -> Unit = {},
) {
    val shown = shown()
    val showTotalDuration by PlayerSettings.showTotalDuration.collectAsStateWithLifecycle()
    val totalDuration = durationMs.takeIf { it > 0L }
    // Held as a State and read only inside the bar's draw: the blend republishes
    // every fade tick, and collecting it by value here would recompose the
    // scrubber and its labels thirty times a second for a change only the
    // canvas needs.
    val mixBlend = PlayerSettings.smartMixBlend.collectAsStateWithLifecycle()
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    // One clock for the bar and the "Mixing" label, so they breathe on the same beat.
    val mixPulse = rememberMixPulse({ mixBlend.value }, enabled = !reduceAnimation)
    val lastWave = LocalLastWave.current != null
    // BitChord Audio: LastWave's waves can rise above the bar — drawn behind what is above.
    Column(Modifier.fillMaxWidth().then(if (lastWave) Modifier.zIndex(-1f) else Modifier)) {
        val ink = sliderInk()
        ThinSlider(
            value = shown,
            onValueChange = onScrub,
            onValueChangeFinished = onScrubFinished,
            loading = loading,
            mixing = mixing,
            mixPulse = mixPulse,
            transitionWindow = transitionWindow,
            vibrant = ink != null,
            activeColor = ink?.active ?: Color.White.copy(alpha = 0.92f),
            inactiveColor = ink?.inactive ?: Color.White.copy(alpha = 0.26f),
            markerColor = ink?.marker ?: Color.White.copy(alpha = 0.5f),
            // BitChord Audio: battery saving — a plain bar.
            wave = PowerSaving.on.collectAsState().value[PowerSaving.Feature.WAVES.id] != false,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                // The slider's touch target extends well past the drawn bar,
                // so pull the labels back up under it.
                .offset(y = -SCRUBBER_LABEL_LIFT),
        ) {
            // Dodged like the bottom row's glyphs — see [SCRUBBER_LABELS_DODGED].
            val chrome = LocalPlayerChrome.current
            // LastWave: plain white, never blended with the thumb passing over it.
            val dodged = chrome && SCRUBBER_LABELS_DODGED && !lastWave
            val timeColor = if (lastWave) Color.White.copy(alpha = 0.6f) else if (dodged) brightRowInk() else chromeWhite(0.55f)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (lastWave) Modifier else if (dodged) Modifier.brightRowChrome(true) else Modifier.additiveChrome(chrome)),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatTime((shown * durationMs).toLong()),
                    style = MaterialTheme.typography.labelMedium,
                    color = timeColor,
                )
                Text(
                    text = if (showTotalDuration && totalDuration != null) {
                        formatTime(totalDuration)
                    } else {
                        "-" + formatTime(durationMs - (shown * durationMs).toLong())
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = timeColor,
                )
            }
            // Pinned to the box's own centre rather than squeezed into the gap
            // between the two timestamps: that gap's width changes by a digit's
            // worth every time a minute rolls over. Cross-faded with "Mixing"
            // for as long as a blend holds the bar.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = 1f - mixPulse.cover },
            ) {
                centerLabel()
            }
            val mixingShown by remember { derivedStateOf { mixPulse.cover > 0f } }
            if (mixingShown) {
                MixingLabel(mixPulse, Modifier.align(Alignment.Center))
            }
        }
    }
}

/**
 * "Mixing", in the quality badge's place while an Automix blend runs, breathing on the same
 * beat as the bar above it. Its opacity is read in a graphics layer, so the pulse redraws the
 * label every frame without recomposing it. Plain text in the badge's own type, no icon and
 * no glow: over artwork, a white haze reads as grey fog rather than light.
 */
@Composable
private fun MixingLabel(pulse: MixPulse, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(Res.string.mixing),
        modifier = modifier
            // Opens the mix view. Plain text that takes taps: no padding, no
            // ripple, so it lays out exactly as the label always did and
            // nothing around it moves when it appears.
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
            ) { MixViewRequest.open = true }
            .graphicsLayer {
                alpha = pulse.cover * pulse.alpha(1f, restShare = MIXING_LABEL_REST)
                // A buffer to fade through would cut the blend below off from the backdrop.
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .additiveChrome(LocalPlayerChrome.current),
        style = MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.Medium,
            fontSize = (MaterialTheme.typography.labelMedium.fontSize.value + BADGE_SIZE_BUMP).sp,
        ),
        color = chromeWhite(0.85f),
        maxLines = 1,
    )
}

/** How far "Upgrading quality" fades between breaths, and how long each half takes. */
private const val UPGRADING_PULSE_LOW = 0.4f
private const val UPGRADING_PULSE_MS = 900

/** The label dips only to half between beats: text fading further stops reading as a word. */
private const val MIXING_LABEL_REST = 0.5f

/**
 * Sp over labelMedium for the quality badge and what stands in for it. Was a
 * whole point at SemiBold, which shouted next to the timestamps either side.
 */
private const val BADGE_SIZE_BUMP = 0.5f

/**
 * The quality badge between the timestamps — "Lossless", "Hi-Res", a loading
 * shimmer while a lossless source is still being looked for.
 */
@Composable
internal fun PlaybackQualityLabel(
    song: Song,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
) {
    val wifiQuality by PlayerSettings.audioQualityWifi.collectAsStateWithLifecycle()
    val cellularQuality by PlayerSettings.audioQualityCellular.collectAsStateWithLifecycle()
    val metered by PlayerSettings.meteredConnection.collectAsStateWithLifecycle()
    val ceilingOverride by PlayerSettings.streamCeilingOverride.collectAsStateWithLifecycle()
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    // Whether this playback session is even asking for a lossless stream — the
    // same computation SourceResolver.requestForNow() makes, mirrored here so
    // "Loading lossless" only appears when a lossless fetch is actually in
    // flight, not on every buffering YouTube track. Override included: while
    // the watch caps the stream nothing lossless is being looked for.
    val chosenQuality = if (metered == true) cellularQuality else wifiQuality
    val effectiveQuality = ceilingOverride
        ?.takeIf { it.ordinal < chosenQuality.ordinal }
        ?: chosenQuality
    // Whether a module is still racing YouTube for this exact track — see
    // [NerdStats.racingLossless]. YouTube can win that race and already be
    // playing while the module lookup is still running detached, and the badge
    // should keep saying "loading" through that stretch rather than going
    // blank only to possibly say "loading" again a moment later.
    val racingLossless by NerdStats.racingLossless.collectAsStateWithLifecycle()
    LosslessOrStats(
        isLoading = isLoading,
        stillRacing = song.videoId in racingLossless,
        losslessRequested = effectiveQuality == AudioQuality.LOSSLESS,
        nerdStats = nerdStats,
        modifier = modifier,
    )
}

/**
 * The foot of the sleeve: stats for nerds while that setting is on, and under
 * them the Best Part button while there is one to offer. Either can be there
 * without the other; with neither, nothing is drawn.
 */
@Composable
internal fun SleeveNerdStats(
    song: Song,
    modifier: Modifier = Modifier,
    /** BitChord Audio: where the song is playing from (and the way into choosing another copy of it). */
    withSource: Boolean = true,
    /** The button under the stats; nothing where the player offers none. */
    bestPart: @Composable () -> Unit = {},
) {
    val showNerdStats by PlayerSettings.showNerdStats.collectAsStateWithLifecycle()
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier,
    ) {
        // BitChord Audio: where it plays from, always shown.
        if (showNerdStats) NerdStatsLines(song, withSource) else if (withSource) SourceLine(song)
        bestPart()
    }
}

/**
 * Stats for nerds: the measured stream, and under it what Automix's analysis
 * is doing.
 */
@Composable
private fun NerdStatsLines(song: Song, withSource: Boolean) {
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    val smartFadeOn by PlayerSettings.smartFadeEnabled.collectAsStateWithLifecycle()
    val smartAnalysis by PlayerSettings.smartAnalysis.collectAsStateWithLifecycle()
    val automixDetail by PlayerSettings.automixDetail.collectAsStateWithLifecycle()
    // A party doesn't mix, and doesn't analyse for one either — see
    // [com.music.bitchord.playback.CrossfadeController]. So the two flows above
    // simply stop moving there, and the stats line has to say why rather than
    // leave their last values on screen as if they still described something.
    //
    // Read off the party rather than published as a third flow: it is the same
    // fact the controller and the analyzer each read for themselves, and a
    // mirror of it could only ever disagree.
    val inParty by remember {
        PlayerPlatform.host.party.map { it.inParty }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = PlayerPlatform.host.party.value.inParty)
    // A plain white line reads fine over the usual dark tile, but a light
    // stretch of an animated cover — sky, snow, a pale sleeve — washes it out
    // entirely. The shadow costs nothing on a dark background and is what
    // keeps it legible on a bright one.
    val nerdStyle = MaterialTheme.typography.labelSmall.copy(
        shadow = Shadow(
            color = Color.Black.copy(alpha = 0.55f),
            offset = Offset(0f, 1f),
            blurRadius = 4f,
        ),
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        // BitChord Audio: one line — where it plays from and what it is,
        // measured (codec, rate, bitrate, channels) — not the same facts twice.
        if (withSource) {
            SourceLine(song, detail = nerdStats?.describe())
        } else nerdStats?.describe()?.let { stats ->
            Text(
                text = stats,
                style = nerdStyle,
                color = Color.White.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        // Only when Automix is actually switched on: otherwise this would
        // report on analysis nothing is going to use, which is noise rather
        // than a stat.
        if (smartFadeOn) {
            Text(
                // Both sides always named, even when they agree, so the line
                // reads the same way every time and the eye can find the half
                // it wants without re-parsing the sentence.
                text = when {
                    // Ahead of the video case because it is the broader one:
                    // in a party nothing is analysed for any song, video or
                    // not, so naming the video limitation there would describe
                    // a rule that is not the one in force.
                    inParty -> stringResource(Res.string.automix_stopped_in_party)
                    song.isVideoOrigin ->
                        stringResource(Res.string.automix_not_supported_video)
                    // The detailed line once the controller has one: each song's
                    // grid, then the planned mix — the loops and what cleared them.
                    automixDetail != null -> automixDetail!!
                    else -> stringResource(
                        Res.string.automix_analysis_status,
                        smartAnalysis.current.localizedLabel(),
                        smartAnalysis.next.localizedLabel(),
                    )
                },
                style = nerdStyle,
                // Dimmer than the measured line above it: that one describes
                // the audio, this one describes the app, and the ranking
                // should show.
                color = Color.White.copy(alpha = 0.5f),
                // The detailed line runs long on a phone: a second line rather
                // than an ellipsis through the part that says what the mix is.
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * "Best Part": a glass pill on the artwork that skips to the part of the song
 * people replay most, or failing that to its chorus.
 *
 * Offered only while it is still ahead: once the playhead has reached the best
 * part, by the button or by just listening, it goes for the rest of the track.
 * A track with no best part known (no replay curve, no synced lyrics to find a
 * chorus in) never shows it, rather than guessing.
 *
 * The same material as the ⋯ menu: its frost, blurring the player under it,
 * with a light rim to read as glass over the artwork.
 */
@Composable
internal fun BestPartPill(
    song: Song,
    position: PlaybackPosition,
    /** Blurred under the pill: the player's own haze. Null draws it flat. */
    hazeState: HazeState?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Whether a drawer or the ⋯ menu is up over the player. Those blur the
     * player live themselves, so the pill goes flat under them rather than
     * paying for a second live blur nobody can see.
     */
    overlayOpen: () -> Boolean = { false },
) {
    val enabled by PlayerSettings.showBestPart.collectAsStateWithLifecycle()
    if (!enabled) return
    val start by produceState<Long?>(null, song.videoId) {
        value = runCatching { PlayerPlatform.host.bestPartMs(song) }.getOrNull()
    }
    // Remembered per track: having been heard is what puts the button away.
    var heard by remember(song.videoId) { mutableStateOf(false) }
    val at = start
    // Read through derivedStateOf, so the pill recomposes as the playhead
    // crosses the best part, not on every tick of it.
    val ahead by remember(at, position) {
        derivedStateOf { at != null && position.positionMs < at - AHEAD_SLACK_MS }
    }
    val reaching by remember(at, position) {
        // Only a playhead inside the best part counts as hearing it. Further on
        // is a reading left over from the last track, or a skip past it, and
        // the button should come back for a seek to before it.
        derivedStateOf { at != null && position.positionMs in (at - AHEAD_SLACK_MS)..(at + HEARD_WINDOW_MS) }
    }
    LaunchedEffect(reaching) { if (reaching) heard = true }

    // Not while Automix is mixing into the next track: what is ahead then is
    // the next song, not this one's best part.
    val mixing by PlayerSettings.smartMixInProgress.collectAsStateWithLifecycle()

    val haptics = rememberHaptics()
    val reduceDynamicBlur by PlayerSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val autoMixHold = rememberAutoMixFrostHold()
    AnimatedVisibility(
        visible = at != null && ahead && !heard && !mixing,
        // A fade either way. The room it takes opens and closes around the
        // fade, so the stats over it glide instead of jumping.
        enter = expandVertically(tween(BEST_PART_FADE_MS)) +
            fadeIn(tween(BEST_PART_FADE_MS, delayMillis = BEST_PART_FADE_MS / 2)),
        exit = fadeOut(tween(BEST_PART_FADE_MS)) +
            shrinkVertically(tween(BEST_PART_FADE_MS, delayMillis = BEST_PART_FADE_MS / 2)),
        modifier = modifier,
    ) {
        val shape = CircleShape
        val label = stringResource(Res.string.best_part)
        val description = stringResource(Res.string.best_part_description)
        val chrome = LocalPlayerChrome.current
        Box(
            modifier = Modifier
                .padding(top = 8.dp)
                .clip(shape)
                .glassFrost(hazeState, flat = reduceDynamicBlur || overlayOpen() || autoMixHold())
                .clickable(role = Role.Button) {
                    val target = at ?: return@clickable
                    haptics.play(Haptic.Tap)
                    heard = true
                    onSeek(target)
                }
                .semantics { contentDescription = description },
        ) {
            // The star and ⋯ discs' own fill over the frost, so the three
            // read as one material, then the rim over both.
            Box(
                Modifier
                    .matchParentSize()
                    .vibrantChrome(chrome)
                    .background(discFill(chrome)),
            )
            Box(Modifier.matchParentSize().glassRim(shape))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 12.dp, end = 15.dp, top = 7.dp, bottom = 7.dp),
            ) {
                Icon(
                    imageVector = BitChordIcons.MusicNote,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.W700,
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Just short of the best part already counts as there, so the pill doesn't flash back on a late reading. */
private const val AHEAD_SLACK_MS = 400L

/** How far into the best part a playhead still counts as having heard it. */
private const val HEARD_WINDOW_MS = 20_000L

private const val BEST_PART_FADE_MS = 280

/** Thinner than the menu's slab, so the glass reads as glass over the artwork. */
private const val GLASS_SLAB_ALPHA = 0.38f

/** The slab alone, with no blur under it, thick enough to hold the glyph on any cover. */
private const val GLASS_FLAT_ALPHA = 0.72f

/**
 * Previous, play/pause, next.
 *
 * [compact] is the landscape player on a phone, where the portrait player's
 * 100dp play target is a third of the window's height on its own.
 */
@Composable
internal fun TransportRow(
    isPlaying: Boolean,
    /** While the stream resolves and buffers, the play glyph would be a lie. */
    isLoading: Boolean,
    /**
     * Lit whenever back has something to do — a track to step to, or enough
     * elapsed to restart this one. Faded and inert, not removed, while a party
     * host holds the controls: the transport keeps its shape either way.
     */
    previousEnabled: Boolean,
    nextEnabled: Boolean,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    compact: Boolean = false,
    animationsActive: Boolean = true,
) {
    val playSize = if (compact) 58.dp else 74.dp
    val playTouch = if (compact) 76.dp else 92.dp
    // BitChord Audio: LastWave's transport (glass circles either side of a wide Play pill),
    // in the row our transport occupies, so nothing around it moves.
    if (LocalLastWave.current != null) {
        LastWaveTransport(
            isPlaying = isPlaying,
            isLoading = isLoading,
            previousEnabled = previousEnabled,
            nextEnabled = nextEnabled,
            onPrevious = onPrevious,
            onPlayPause = onPlayPause,
            onNext = onNext,
            rowHeight = playTouch,
        )
        return
    }
    val skipSize = if (compact) 44.dp else PLAYER_SKIP_ICON_SIZE
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    val previousMotion = rememberPlayerSkipMotion(active = animationsActive, reduceMotion = reduceAnimation)
    val nextMotion = rememberPlayerSkipMotion(active = animationsActive, reduceMotion = reduceAnimation)
    val playVector = vectorResource(Res.drawable.ic_player_play)
    val pauseVector = vectorResource(Res.drawable.ic_player_pause)
    val playPauseMotion = rememberExpandedPlayPauseMotion(
        isPlaying = isPlaying,
        active = animationsActive && !isLoading && playVector.root.size > 0 && pauseVector.root.size > 0,
        reduceMotion = reduceAnimation,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        // SpaceAround, not SpaceEvenly: the outer margins take half a gap, so
        // the three buttons spread a little further apart from each other.
        horizontalArrangement = Arrangement.SpaceAround,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransportGlyph(
            icon = Res.drawable.ic_player_previous,
            contentDescription = stringResource(Res.string.widget_previous),
            size = skipSize,
            touchSize = PLAYER_SKIP_TOUCH_SIZE,
            heightScale = PLAYER_SKIP_HEIGHT_SCALE,
            onClick = onPrevious,
            enabled = previousEnabled,
            haptic = Haptic.SkipPrevious,
            skipMotion = previousMotion,
            skipPrevious = true,
        )
        if (isLoading) {
            // Same footprint as the play/pause target — a smaller box here
            // would shunt everything below it on every load.
            Box(
                Modifier.size(playTouch).lastWaveGlass(LocalLastWave.current != null, playSize + 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(if (compact) 30.dp else 38.dp),
                )
            }
        } else {
            TransportGlyph(
                icon = if (isPlaying) Res.drawable.ic_player_pause else Res.drawable.ic_player_play,
                contentDescription = stringResource(if (isPlaying) Res.string.pause else Res.string.play),
                size = playSize,
                touchSize = playTouch,
                onClick = onPlayPause,
                haptic = if (isPlaying) Haptic.Pause else Haptic.Resume,
                playPauseMotion = playPauseMotion,
            )
        }
        TransportGlyph(
            icon = Res.drawable.ic_player_next,
            contentDescription = stringResource(Res.string.widget_next),
            size = skipSize,
            touchSize = PLAYER_SKIP_TOUCH_SIZE,
            heightScale = PLAYER_SKIP_HEIGHT_SCALE,
            onClick = onNext,
            enabled = nextEnabled,
            haptic = Haptic.SkipNext,
            skipMotion = nextMotion,
        )
    }
}

/** ThinSlider's fixed touch target at the volume bar's size: 10dp + 22dp. */
internal val VOLUME_ROW_HEIGHT = 32.dp

/** The volume bar between its two speaker glyphs. */
@Composable
internal fun VolumeRow(
    /**
     * Read inside the row, so the level's tween recomposes the row alone rather
     * than the whole player around it.
     */
    value: () -> Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    val chrome = LocalPlayerChrome.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.AutoMirrored.Rounded.VolumeDown,
            contentDescription = null,
            tint = if (chrome) brightRowInk() else chromeWhite(0.5f),
            modifier = Modifier.size(20.dp).brightRowChrome(chrome),
        )
        Spacer(Modifier.width(10.dp))
        val ink = sliderInk()
        ThinSlider(
            value = value(),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            idleHeight = 6.dp,
            activeHeight = 10.dp,
            modifier = Modifier.weight(1f),
            vibrant = ink != null,
            activeColor = ink?.active ?: Color.White.copy(alpha = 0.92f),
            inactiveColor = ink?.inactive ?: Color.White.copy(alpha = 0.26f),
        )
        Spacer(Modifier.width(10.dp))
        Icon(
            Icons.AutoMirrored.Rounded.VolumeUp,
            contentDescription = null,
            tint = if (chrome) brightRowInk() else chromeWhite(0.5f),
            modifier = Modifier.size(20.dp).brightRowChrome(chrome),
        )
    }
}

/**
 * Lyrics, the capsule, and the queue — the row both layouts end on.
 *
 * The capsule swaps: output and party normally, the three playback modes while
 * the queue is up, since that is when they are what you are about to reach for.
 * It stays centred between the two glyphs either way.
 */
@Composable
internal fun PlayerActionRow(
    lyricsOpen: Boolean,
    queueOpen: Boolean,
    shuffleEnabled: Boolean,
    repeatMode: Int,
    autoplayEnabled: Boolean,
    onToggleLyrics: () -> Unit,
    onToggleQueue: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleAutoplay: () -> Unit,
    onOpenOutput: () -> Unit,
    onListenTogether: () -> Unit,
    /** Opens [ListenTogetherMembersSheet] rather than settings directly. */
    onOpenListenTogetherMembers: () -> Unit,
) {
    val showPartyButton by PlayerSettings.showListenTogetherButton.collectAsStateWithLifecycle()
    val inParty = rememberPartyBadge().inParty
    // BitChord Audio: LastWave's row — one glass button each, centred: lyrics, the
    // device, shuffle, the queue (and repeat and AutoPlay beside shuffle while the
    // queue is up).
    if (LocalLastWave.current != null) {
        val badge = rememberPartyBadge()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassRoundButton(
                icon = BitChordIcons.LyricsQuote,
                contentDescription = stringResource(if (lyricsOpen) Res.string.close_lyrics else Res.string.open_lyrics),
                onClick = onToggleLyrics,
                highlighted = lyricsOpen,
            )
            DeviceButton(onOpenOutput = onOpenOutput)
            if (showPartyButton || inParty) {
                GlassRoundButton(
                    icon = Icons.Rounded.Person,
                    contentDescription = stringResource(Res.string.listen_together_open),
                    onClick = if (badge.inParty) onOpenListenTogetherMembers else onListenTogether,
                    highlighted = badge.inParty,
                )
            }
            // BitChord Audio: a second press makes it smart (marked ✦); a third, in order.
            val smart by PlayerPlatform.host.smartShuffle.collectAsState()
            GlassRoundButton(
                icon = BitChordIcons.Shuffle,
                label = if (shuffleEnabled && smart) "✦" else null,
                contentDescription = stringResource(
                    when {
                        shuffleEnabled && smart -> Res.string.smart_shuffle_on
                        shuffleEnabled -> Res.string.shuffle_on
                        else -> Res.string.shuffle_off
                    },
                ),
                onClick = onToggleShuffle,
                highlighted = shuffleEnabled,
                haptic = if (shuffleEnabled && smart) Haptic.ToggleOff else Haptic.ToggleOn,
            )
            AnimatedVisibility(visible = queueOpen, enter = fadeIn() + expandHorizontally(), exit = fadeOut() + shrinkHorizontally()) {
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    GlassRoundButton(
                        icon = BitChordIcons.Repeat,
                        label = if (repeatMode == RepeatModes.ONE) "1" else null,
                        contentDescription = when (repeatMode) {
                            RepeatModes.ONE -> stringResource(Res.string.repeat_one)
                            RepeatModes.ALL -> stringResource(Res.string.repeat_all)
                            else -> stringResource(Res.string.repeat_off)
                        },
                        onClick = onCycleRepeat,
                        highlighted = repeatMode != RepeatModes.OFF,
                    )
                    GlassRoundButton(
                        icon = BitChordIcons.Infinity,
                        contentDescription = stringResource(if (autoplayEnabled) Res.string.autoplay_on else Res.string.autoplay_off),
                        onClick = onToggleAutoplay,
                        highlighted = autoplayEnabled,
                    )
                }
            }
            GlassRoundButton(
                icon = BitChordIcons.Queue,
                contentDescription = stringResource(Res.string.up_next),
                // In the queue, back to the player.
                onClick = onToggleQueue,
                highlighted = queueOpen,
                haptic = if (queueOpen) Haptic.Tap else Haptic.Expand,
            )
            // BitChord Audio: battery saving — out of the way while the queue's two are up.
            AnimatedVisibility(visible = !queueOpen, enter = fadeIn() + expandHorizontally(), exit = fadeOut() + shrinkHorizontally()) {
                BatteryButton()
            }
        }
        return
    }
    // Just the output glyph in the middle.
    val compact = !queueOpen && !showPartyButton && !inParty
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Sized for the wider of the two capsules — the three-up one — whether
        // that or the output/party one is up, so the lyrics and queue glyphs
        // hold still as they swap. A lone output glyph is spaced as though the
        // two-up capsule held it — closer in, without crowding — and they part
        // again as the queue opens to make room.
        val edgeInset = ((maxWidth - BOTTOM_ACTION_SIZE * 2 - pillWidth(3)) / 4).coerceAtLeast(0.dp)
        val compactInset = ((maxWidth - BOTTOM_ACTION_SIZE * 2 - pillWidth(2)) / 4).coerceAtLeast(0.dp)
        val closeIn = compactInset - edgeInset
        // Held as State and read only in the glyphs' placement, so the slide
        // re-places two glyphs a frame rather than recomposing and remeasuring
        // the row — the capsule's own animation included — on every one.
        val compactness = animateFloatAsState(
            targetValue = if (compact) 1f else 0f,
            // In step with the capsule's own width change.
            animationSpec = tween(220),
            label = "actionRowCompact",
        )
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = edgeInset),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .offset { IntOffset((closeIn.toPx() * compactness.value).roundToInt(), 0) },
            ) {
                BottomGlyph(
                    icon = BitChordIcons.LyricsQuote,
                    contentDescription = stringResource(if (lyricsOpen) Res.string.close_lyrics else Res.string.open_lyrics),
                    // Lyrics and the queue are two things to show in one place, so
                    // opening either closes the other; lit to say which is up.
                    onClick = onToggleLyrics,
                    highlighted = lyricsOpen,
                    vibrant = true,
                )
            }
            AnimatedContent(
                targetState = queueOpen,
                transitionSpec = {
                    (fadeIn(tween(180, delayMillis = 140)) togetherWith fadeOut(tween(140)))
                        // Unclipped: the capsule's own rounded ends are what
                        // the eye follows through the width change, and the
                        // default clip cuts them square while it happens.
                        .using(SizeTransform(clip = false) { _, _ -> tween(220) })
                },
                label = "playerBottomPill",
            ) { showQueueModes ->
                if (showQueueModes) {
                    // Spaced the same as the output/party capsule, so the two
                    // read as one control growing a segment.
                    Pill {
                        PillSegment(
                            icon = BitChordIcons.Shuffle,
                            contentDescription = stringResource(
                                if (shuffleEnabled) Res.string.shuffle_on else Res.string.shuffle_off,
                            ),
                            onClick = onToggleShuffle,
                            highlighted = shuffleEnabled,
                            haptic = if (shuffleEnabled) Haptic.ToggleOff else Haptic.ToggleOn,
                            tapWindowMs = SHUFFLE_TAP_WINDOW_MS,
                        )
                        PillDivider()
                        PillSegment(
                            icon = if (repeatMode == RepeatModes.ONE) null else BitChordIcons.Repeat,
                            label = if (repeatMode == RepeatModes.ONE) "1" else null,
                            contentDescription = when (repeatMode) {
                                RepeatModes.ONE -> stringResource(Res.string.repeat_one)
                                RepeatModes.ALL -> stringResource(Res.string.repeat_all)
                                else -> stringResource(Res.string.repeat_off)
                            },
                            onClick = onCycleRepeat,
                            highlighted = repeatMode != RepeatModes.OFF,
                            // Three states, so the buzz tracks the edges of the
                            // cycle: leaving off rises, returning to off falls,
                            // and the step between the two repeat modes is just
                            // a selection.
                            haptic = when (repeatMode) {
                                RepeatModes.OFF -> Haptic.ToggleOn
                                RepeatModes.ONE -> Haptic.ToggleOff
                                else -> Haptic.Select
                            },
                        )
                        PillDivider()
                        PillSegment(
                            icon = BitChordIcons.Infinity,
                            contentDescription = stringResource(
                                if (autoplayEnabled) Res.string.autoplay_on else Res.string.autoplay_off,
                            ),
                            onClick = onToggleAutoplay,
                            highlighted = autoplayEnabled,
                            haptic = if (autoplayEnabled) Haptic.ToggleOff else Haptic.ToggleOn,
                            tapWindowMs = AUTOPLAY_TAP_WINDOW_MS,
                        )
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutputPartyPill(
                            onOutput = onOpenOutput,
                            onParty = onListenTogether,
                            onOpenMembers = onOpenListenTogetherMembers,
                        )
                        RecentCastGlyph()
                    }
                }
            }
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .offset { IntOffset(-(closeIn.toPx() * compactness.value).roundToInt(), 0) },
            ) {
                BottomGlyph(
                    icon = BitChordIcons.Queue,
                    contentDescription = stringResource(Res.string.up_next),
                    onClick = onToggleQueue,
                    highlighted = queueOpen,
                    haptic = if (queueOpen) Haptic.Tap else Haptic.Expand,
                    vibrant = true,
                )
            }
        }
    }
}

/** How much more of the ink [CircleGlyph]'s disc takes than its plain white — 0.45 at rest, 0.85 lit. */
private const val CIRCLE_DISC_DODGE_GAIN = 2.5f

/** The star and ⋯ discs' fill at rest. */
private const val CIRCLE_DISC_ALPHA = 0.18f

/**
 * The lyrics, output and queue glyphs, and the volume bar's speakers, dodged
 * harder than the rest of the chrome: a thin glyph shows far less of a blend
 * than a filled disc does, and at the usual strength they read as dim on any
 * cover that isn't already bright. More of the cover's own colour, not more
 * white. False puts them back as they were.
 */
private const val BOTTOM_ROW_BRIGHT = true

/**
 * The bottom row's ink: solid, and a lighter grey than [VibrantChromeInk] for
 * a dodge of about 3x rather than 2.5x. Short of the 3.4x that flattened
 * bright, saturated covers to one loud colour.
 */
private val BrightChromeInk = Color(0xFFAAAAAA)

/**
 * The timestamps and the quality badge between them dodged as the bottom row's
 * glyphs are, rather than added in white. False puts them back.
 */
private const val SCRUBBER_LABELS_DODGED = true

/** The volume bar's two speakers, drawn as the bottom row's glyphs are. */
@Composable
@ReadOnlyComposable
private fun brightRowInk(): Color = when {
    !BOTTOM_ROW_BRIGHT -> VibrantChromeInk
    LocalChromeSoftened.current -> SoftenedChromeInk
    else -> BrightChromeInk
}

/** [BrightChromeInk] a touch down, about 2.75x, for [LocalChromeSoftened]. */
private val SoftenedChromeInk = Color(0xFFA2A2A2)

private fun Modifier.brightRowChrome(chrome: Boolean): Modifier = vibrantChrome(chrome)

/**
 * The seek and volume bars dodged as the bottom row's glyphs are, rather than
 * laid over the cover in white. False puts them back.
 */
private const val SLIDERS_DODGED = true

/**
 * The bars' ink: a shade lighter than the bottom row's, for about 3.2x. A bar
 * is a thin line too, and at the glyphs' strength it read as dim.
 */
private val SliderChromeInk = Color(0xFFB0B0B0)

/** [SliderChromeInk] a touch down, about 2.9x, for [LocalChromeSoftened]. */
private val SoftenedSliderInk = Color(0xFFA8A8A8)

@Composable
@ReadOnlyComposable
private fun sliderChromeInk(): Color =
    if (LocalChromeSoftened.current) SoftenedSliderInk else SliderChromeInk

/** The unplayed track's share of [SliderChromeInk]. */
private const val SLIDER_TRACK_ALPHA = 0.6f

/** Played, unplayed and the Automix window, in the bars' ink. */
private data class SliderInk(val active: Color, val inactive: Color, val marker: Color)

/** Null where the bars are drawn as they always were. */
@Composable
private fun sliderInk(): SliderInk? =
    if (LocalPlayerChrome.current && SLIDERS_DODGED) {
        SliderInk(
            active = sliderChromeInk(),
            // Enough of the cover to read as track, well short of the played part.
            inactive = sliderChromeInk().copy(alpha = SLIDER_TRACK_ALPHA),
            marker = sliderChromeInk().copy(alpha = 0.75f),
        )
    } else {
        null
    }

/**
 * Translucent circular button used for the track menu and the like control.
 *
 * [active] brightens the disc rather than only the glyph: this sits on album
 * artwork of any colour, and a white icon on a white-ish sleeve has no tint
 * change left to make. The filled star carries the state as a shape too —
 * see [BitChordIcons.StarFilled].
 */
@Composable
internal fun CircleGlyph(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    active: Boolean = false,
    haptic: Haptic = Haptic.Tap,
    modifier: Modifier = Modifier,
    /** BitChord Audio: what holding the glyph does, if anything. */
    onLongClick: (() -> Unit)? = null,
    /** BitChord Audio: a ring round the glyph while what it started is working. */
    busy: Boolean = false,
    /** BitChord Audio: smaller when many share the row. */
    size: Dp = 34.dp,
    enabled: Boolean = true,
    /** BitChord Audio: a letter drawn in place of [icon] (the translation's "A" / "文"). */
    glyphText: String? = null,
    /** BitChord Audio: how strongly the glyph is drawn (the shade button shows its level). */
    glyphAlpha: Float = 1f,
) {
    val haptics = rememberHaptics()
    val discAlpha by animateFloatAsState(
        targetValue = if (active) 0.34f else CIRCLE_DISC_ALPHA,
        label = "glyphDisc",
    )
    val chrome = LocalPlayerChrome.current
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .clip(CircleShape)
            .combinedClickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onLongClick = onLongClick?.let { long ->
                    {
                        haptics.play(Haptic.Tap)
                        long()
                    }
                },
            ) {
                haptics.play(haptic)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        // The disc carries the blend, dodged as the bottom row's glyphs are, and
        // the glyph sits on it in plain white. The ink is mixed in at a few times
        // the plain disc's strength: a dodge laid on this thinly is next to nothing.
        if (LocalLastWave.current != null) {
            Box(Modifier.matchParentSize().lastWaveButton(CircleShape, active = active))
        } else {
            Box(
                Modifier
                    .matchParentSize()
                    .vibrantChrome(chrome)
                    .background(discFill(chrome, discAlpha)),
            )
            // Outside the blend: the rim is light catching the edge, not ink.
            Box(Modifier.matchParentSize().glassRim(CircleShape))
        }
        Crossfade(
            targetState = glyphText ?: icon,
            animationSpec = tween(durationMillis = 180),
            label = "playerMenuGlyph",
        ) { glyph ->
            if (glyph is String) {
                // BitChord Audio: in the lyrics' own type, extra bold, trimmed to its ink so it sits centred.
                Text(
                    glyph,
                    color = Color.White,
                    style = MaterialTheme.typography.headlineLarge.copy(
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = ((if (glyph.all { it.code < 128 }) 21 else 17) * (size / 34.dp)).sp,
                        lineHeight = ((if (glyph.all { it.code < 128 }) 21 else 17) * (size / 34.dp)).sp,
                        lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                            androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                            androidx.compose.ui.text.style.LineHeightStyle.Trim.Both,
                        ),
                    ),
                    modifier = Modifier.semantics { this.contentDescription = contentDescription }
                        .offset(y = if (glyph.all { it.code < 128 }) (-1).dp else 0.dp),
                )
            } else {
                val shownAlpha by animateFloatAsState(glyphAlpha, tween(300), label = "glyphAlpha")
                Icon(
                    imageVector = glyph as ImageVector,
                    contentDescription = contentDescription,
                    tint = Color.White.copy(alpha = shownAlpha),
                    modifier = Modifier.size(19.dp * (size / 34.dp)),
                )
            }
        }
        if (busy) {
            CircularProgressIndicator(
                color = LocalLastWave.current?.primary ?: Color.White,
                strokeWidth = 1.5.dp,
                modifier = Modifier.matchParentSize(),
            )
        }
    }
}

/**
 * The star and ⋯ discs' fill at [alpha]: under the blend, the ink at a few
 * times that strength, since a dodge laid on this thinly is next to nothing.
 */
private fun discFill(chrome: Boolean, alpha: Float = CIRCLE_DISC_ALPHA): Color =
    if (chrome) {
        VibrantChromeInk.copy(alpha = (alpha * CIRCLE_DISC_DODGE_GAIN).coerceAtMost(1f))
    } else {
        Color.White.copy(alpha = alpha)
    }

/**
 * Whether an AutoMix transition is armed or mixing. The glass goes flat for it, as it
 * does under a drawer: re-blurring a playing Canvas (and, while armed, a standby
 * decoder warming up behind it) every frame cost the GPU most of its frame budget
 * through the handover. Read in composition, but only changes at the phase edges.
 */
@Composable
internal fun rememberAutoMixFrostHold(): () -> Boolean {
    val feed = PlayerPlatform.host.autoMixVisualState ?: return { false }
    val visual = feed.collectAsStateWithLifecycle()
    val hold = remember(visual) {
        derivedStateOf { visual.value?.let { it.mixActive || it.phase == AutoMixVisualPhase.ARMED } == true }
    }
    return { hold.value }
}

/**
 * Glass's body: the ⋯ menu's frost, blurring the player live under a thin
 * charcoal slab. [flat] (dynamic blur reduced, or a drawer or the ⋯ menu up
 * over it, which blur the player live themselves) and a missing [hazeState]
 * draw the slab alone, thicker, and blur nothing.
 */
internal fun Modifier.glassFrost(hazeState: HazeState?, flat: Boolean): Modifier =
    if (flat || hazeState == null) {
        background(MenuFrostDark.copy(alpha = GLASS_FLAT_ALPHA))
    } else {
        liveMenuFrost(hazeState, MenuFrostDark, alpha = GLASS_SLAB_ALPHA)
    }

/**
 * The star and ⋯ discs beside the credits, behind one frost between them.
 *
 * One blur, cut to both circles, rather than one per disc: the two always move
 * together (a skip's slide, the collapse), and each would otherwise be blurred
 * again on every frame of it, side by side, from the same source.
 */
@Composable
internal fun GlassDiscPair(
    hazeState: HazeState?,
    /** See [BestPartPill]'s, which goes flat for the same reason. */
    overlayOpen: () -> Boolean,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val reduceDynamicBlur by PlayerSettings.reduceDynamicBlur.collectAsStateWithLifecycle()
    val autoMixHold = rememberAutoMixFrostHold()
    Box(modifier) {
        Box(
            Modifier
                .matchParentSize()
                .clip(DiscPairShape)
                .glassFrost(hazeState, flat = reduceDynamicBlur || overlayOpen() || autoMixHold()),
        )
        Row(verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/**
 * A disc at each end of a row as tall as one: both glyphs, or the ⋯ alone
 * (a row no wider than it is tall) for a guest, who gets no star.
 */
private val DiscPairShape = GenericShape { size, _ ->
    val d = size.height
    addOval(Rect(0f, 0f, d, d))
    if (size.width >= d * 1.5f) addOval(Rect(size.width - d, 0f, size.width, d))
}

/**
 * Glass's edge: a hairline rim, brighter along the top where the light would
 * catch it. One rim for the Best Part pill and the star and ⋯ discs, so they
 * read as the same material.
 */
internal fun Modifier.glassRim(shape: Shape): Modifier = border(
    width = 1.dp,
    brush = Brush.verticalGradient(
        0f to Color.White.copy(alpha = 0.42f),
        1f to Color.White.copy(alpha = 0.14f),
    ),
    shape = shape,
)

/**
 * Transport / bottom glyphs. The circular clip belongs on the touch target,
 * never on the [Icon] — clipping the icon itself shaves the corners off wide
 * glyphs like fast-forward and the queue list.
 */
@Composable
private fun TransportGlyph(
    icon: DrawableResource,
    contentDescription: String,
    size: androidx.compose.ui.unit.Dp,
    touchSize: androidx.compose.ui.unit.Dp = size,
    onClick: () -> Unit,
    enabled: Boolean = true,
    haptic: Haptic = Haptic.Tap,
    /** Vertical squash of the glyph alone; its width and touch box are untouched. */
    heightScale: Float = 1f,
    skipMotion: PlayerSkipMotion? = null,
    skipPrevious: Boolean = false,
    playPauseMotion: ExpandedPlayPauseMotion? = null,
) {
    val haptics = rememberHaptics()
    val interactionSource = remember { MutableInteractionSource() }
    // Faded rather than hidden: the row keeps its shape at the ends of a queue.
    val alpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.3f,
        label = "transportAlpha",
    )
    Box(
        modifier = Modifier
            .size(touchSize)
            // BitChord Audio: LastWave's liquid glass behind the glyph, same size and place.
            .lastWaveGlass(
                LocalLastWave.current != null,
                if (playPauseMotion != null) size + 8.dp else size + 5.dp,
            )
            .then(
                if (skipMotion != null) Modifier.playerSkipPressCircle(
                    motion = skipMotion,
                    interactionSource = interactionSource,
                    enabled = enabled,
                    tint = Color.White.copy(alpha = alpha),
                    glyphSize = size,
                    diameter = PLAYER_PRESS_CIRCLE_DIAMETER,
                ) else if (playPauseMotion != null) Modifier.expandedPlayPausePressCircle(
                    motion = playPauseMotion,
                    interactionSource = interactionSource,
                    tint = Color.White.copy(alpha = alpha),
                    glyphSize = size,
                    diameter = PLAYER_PRESS_CIRCLE_DIAMETER,
                ) else Modifier,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
            ) {
                haptics.play(haptic)
                skipMotion?.onTap()
                playPauseMotion?.onTap()
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        if (skipMotion != null) {
            PlayerSkipGlyph(
                motion = skipMotion,
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = alpha),
                modifier = Modifier
                    .size(size)
                    .then(if (heightScale != 1f) Modifier.graphicsLayer { scaleY = heightScale } else Modifier),
                previous = skipPrevious,
            )
        } else if (playPauseMotion != null) {
            ExpandedPlayPauseGlyph(
                motion = playPauseMotion,
                interactionSource = interactionSource,
                playPainter = painterResource(Res.drawable.ic_player_play),
                pausePainter = painterResource(Res.drawable.ic_player_pause),
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = alpha),
                modifier = Modifier.size(size),
            )
        } else {
            Icon(
                painter = painterResource(icon),
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = alpha),
                modifier = Modifier
                    .size(size)
                    .then(if (heightScale != 1f) Modifier.graphicsLayer { scaleY = heightScale } else Modifier),
            )
        }
    }
}

/** The skip glyphs' width, and their touch box, beside the larger play button. */
private val PLAYER_SKIP_ICON_SIZE = 53.dp
private val PLAYER_SKIP_TOUCH_SIZE = 53.dp

/** Draw-only diameter shared by expanded playback controls; hit targets stay unchanged. */
private val PLAYER_PRESS_CIRCLE_DIAMETER = 60.dp

/**
 * The skip glyphs are drawn a little flatter than they are wide, so the pair
 * reads lower and longer next to the play button without losing any width.
 */
private const val PLAYER_SKIP_HEIGHT_SCALE = 0.85f

private val BOTTOM_ACTION_SIZE = 44.dp

/** What the lyrics and queue glyphs are drawn at inside [BOTTOM_ACTION_SIZE]. */
private val BOTTOM_ICON_SIZE = 26.dp

/**
 * The lit lyrics/queue tile, measured off Apple Music's: the glyph fills about
 * three quarters of it, its corners about a fifth, and it is the tint at a
 * little over half strength so the artwork still colours it.
 */
private val BOTTOM_ACTIVE_TILE_SIZE = 35.dp
private val BOTTOM_ACTIVE_TILE_CORNER = 7.dp
private const val BOTTOM_ACTIVE_TILE_ALPHA = 0.62f

/**
 * One half of the output capsule — wider than it is tall, so the capsule reads
 * as a capsule rather than as two circles that have been pushed together.
 */
// The count reserve is kept on both halves, so entering a party never makes
// the capsule lopsided or shifts the queue control beside it.
private val PILL_SEGMENT_WIDTH = 64.dp

/**
 * Optical sizes, not equal ones.
 *
 * Headphones is a tall, narrow glyph and Person a taller, narrower one, so
 * drawn at the same nominal size the second reads as the bigger of the two.
 * These are the numbers at which they look like a matched pair. Every other
 * output glyph is fitted to the box Headphones fills at that size — 75% of it
 * tall, at most 85% wide — either in its own drawable or by
 * [PILL_OUTPUT_WIDE_SIZE] / [PILL_OUTPUT_TALL_SIZE] for the Material ones.
 */
private val PILL_OUTPUT_SIZE = 23.dp
private val PILL_PARTY_SIZE = 22.dp

/** Cast and Tv run 92% of their box wide; at 23dp they read bigger than the rest. */
private val PILL_OUTPUT_WIDE_SIZE = 21.dp

/**
 * AirPlay fills its whole box, where the Material glyphs either side leave a
 * margin in theirs, so it is drawn smaller to stand the same height: about
 * 22dp on its own in the bottom row.
 */
private val PILL_OUTPUT_AIRPLAY_SIZE = 19.5.dp

/** Watch is drawn the full height of its box. */
private val PILL_OUTPUT_TALL_SIZE = 17.dp

/**
 * The earphones are half again as wide as they are tall, so at 23dp the width
 * limit leaves them little over half their box tall, well short of the glyphs
 * either side. Past that limit on purpose: the pair is mostly air, and reads no
 * wider than its neighbours do.
 */
private val PILL_OUTPUT_BUDS_SIZE = 29.dp

/** What a segment's glyph is drawn at when it has no optical quirk to correct. */
private val PILL_ICON_SIZE = 24.dp

/** How wide a capsule of [segments] comes out, dividers included. */
private fun pillWidth(segments: Int): Dp =
    PILL_SEGMENT_WIDTH * segments + 1.dp * (segments - 1)

/**
 * A row of controls joined into one capsule.
 *
 * The join is a hairline rather than a gap, which is what makes several
 * controls read as a single object — the shape the player uses for a set of
 * choices that all answer the same question. There are two: where the sound is
 * going, and how the queue is played.
 */
@Composable
private fun Pill(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .height(BOTTOM_ACTION_SIZE)
            .clip(CircleShape)
            .then(
                if (LocalLastWave.current != null) Modifier.lastWaveButton(CircleShape)
                else Modifier.background(Color.White.copy(alpha = 0.12f)),
            )
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = 0.82f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun PillDivider() {
    Box(
        Modifier
            .width(1.dp)
            .fillMaxHeight()
            .background(Color.White.copy(alpha = 0.20f)),
    )
}

/**
 * The two ends of "where is this playing": the output capsule.
 *
 * Both halves answer the same question and so belong to one control rather than
 * two glyphs that happen to sit side by side — the device the sound leaves by
 * (see [rememberOutputGlyph]), the party for which *people* it reaches.
 *
 * Video vs audio-only used to live here as a third segment; it now lives in
 * the player's own three-dot menu, beside Revert to original and Upgrade
 * quality — the same kind of choice, offered the same way. This capsule is
 * back to the two icons it always otherwise had, at their original spacing.
 */
@Composable
private fun OutputPartyPill(
    onOutput: () -> Unit,
    onParty: () -> Unit,
    /** Who's in it, before the settings page — see [ListenTogetherMembersSheet]. */
    onOpenMembers: () -> Unit,
) {
    val badge = rememberPartyBadge()
    val shown by PlayerSettings.showListenTogetherButton.collectAsStateWithLifecycle()
    val output = rememberOutputGlyph()
    // Party half hidden only outside a party: once in one, this is the way to
    // who's in it. Without it the output glyph stands alone, drawn like the
    // lyrics and queue glyphs either side rather than as half a capsule.
    if (!shown && !badge.inParty) {
        BottomGlyph(
            icon = output.icon,
            iconSize = output.size * (BOTTOM_ICON_SIZE / PILL_OUTPUT_SIZE),
            contentDescription = stringResource(Res.string.audio_output),
            onClick = onOutput,
            vibrant = true,
        )
        return
    }
    Pill {
        PillSegment(
            icon = output.icon,
            iconSize = output.size,
            contentDescription = stringResource(Res.string.audio_output),
            onClick = onOutput,
            vibrant = true,
        )
        PillDivider()
        PillSegment(
            // Person rather than Groups: the three-person glyph is drawn half
            // the height of Headphones and wider than the segment holding it,
            // so the two halves of the capsule never looked like a pair.
            icon = Icons.Rounded.Person,
            iconSize = PILL_PARTY_SIZE,
            // The count is here and nowhere else: spoken, it is the whole
            // point of the control; drawn, it would cost the capsule its
            // symmetry for something the caption below already implies.
            contentDescription = if (badge.inParty) {
                stringResource(Res.string.listen_together_open_count, badge.members)
            } else {
                stringResource(Res.string.listen_together_open)
            },
            // Already in a party, this opens who's in it rather than the
            // settings page directly; there is nothing to create or join once
            // there is a party, so [onParty] only ever fires beforehand.
            onClick = if (badge.inParty) onOpenMembers else onParty,
            highlighted = badge.inParty,
            trailingLabel = badge.members.takeIf { badge.inParty }?.toString(),
        )
    }
}

/**
 * BitChord Audio: one tap to cast to the speaker last cast to (a speaker
 * group, say) without opening the output list — drawn like the glyphs beside
 * it. Lit while casting; a tap then brings the music back to the phone.
 */
@Composable
private fun RecentCastGlyph() {
    val cast by PlayerPlatform.host.castState.collectAsStateWithLifecycle()
    val recent = cast.recentName
    if (!cast.supported || recent == null) return
    BottomGlyph(
        icon = Icons.Rounded.SpeakerGroup,
        contentDescription = recent,
        onClick = { PlayerPlatform.host.castToRecent() },
        highlighted = cast.connectedName != null || cast.connecting,
    )
}

/**
 * What the output segment shows: the thing the music is coming out of, the way
 * Apple Music's AirPlay button does — the phone, buds, a speaker — rather than
 * headphones whatever is actually playing it.
 *
 * Off-device first: while casting or on the watch, the phone's own route is
 * not where anybody is listening.
 */
@Composable
private fun rememberOutputGlyph(): OutputGlyph {
    val cast by PlayerPlatform.host.castState.collectAsStateWithLifecycle()
    val watch by PlayerPlatform.host.watchOutput.collectAsStateWithLifecycle()
    val active = rememberAudioOutputs().firstOrNull { it.isActive }
    return when {
        cast.connectedName != null -> OutputGlyph(Icons.Rounded.CastConnected, PILL_OUTPUT_WIDE_SIZE)
        watch.active -> OutputGlyph(Icons.Rounded.Watch, PILL_OUTPUT_TALL_SIZE)
        else -> when (active?.kind) {
            // No active row is the phone too — the caption under the pill
            // says "This phone" in the same case. AirPlay rather than a phone:
            // on the phone itself the button's job is to send it elsewhere.
            null, AudioOutputKind.PHONE -> OutputGlyph(BitChordIcons.AirPlay, PILL_OUTPUT_AIRPLAY_SIZE)
            AudioOutputKind.BLUETOOTH -> when (active.form) {
                BluetoothForm.BUDS -> OutputGlyph(vectorResource(Res.drawable.ic_output_buds), PILL_OUTPUT_BUDS_SIZE)
                BluetoothForm.SPEAKER -> OutputGlyph(vectorResource(Res.drawable.ic_output_speaker))
                BluetoothForm.CAR -> OutputGlyph(Icons.Rounded.DirectionsCar)
                // Headphones doubles as the neutral "some audio device" glyph:
                // a device that won't say what it is gets that, not a guess.
                BluetoothForm.HEADPHONES, BluetoothForm.UNKNOWN -> OutputGlyph(Icons.Rounded.Headphones)
            }
            AudioOutputKind.WIRED, AudioOutputKind.USB -> OutputGlyph(Icons.Rounded.Headphones)
            AudioOutputKind.HDMI -> OutputGlyph(Icons.Rounded.Tv, PILL_OUTPUT_WIDE_SIZE)
            AudioOutputKind.OTHER -> OutputGlyph(vectorResource(Res.drawable.ic_output_speaker))
        }
    }
}

/** An output glyph and the size that makes it match the others — see [PILL_OUTPUT_SIZE]. */
private data class OutputGlyph(val icon: ImageVector, val size: Dp = PILL_OUTPUT_SIZE)

/**
 * One control inside a [Pill] — [BottomGlyph]'s twin, squared off.
 *
 * Same behaviour down to the tap window, and deliberately not the same
 * composable: a glyph's highlight is a circle sized to itself, and a segment's
 * has to fill its share of the capsule edge to edge or the join stops reading
 * as one.
 */
@Composable
private fun PillSegment(
    contentDescription: String,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    iconSize: Dp = PILL_ICON_SIZE,
    label: String? = null,
    trailingLabel: String? = null,
    highlighted: Boolean = false,
    haptic: Haptic = Haptic.Tap,
    loading: Boolean = false,
    /** See [BottomGlyph], where the same window means the same thing. */
    tapWindowMs: Long = 0L,
    /** Per-segment override — see [OutputPartyPill]'s three-up capsule. */
    width: Dp = PILL_SEGMENT_WIDTH,
    /** See [BottomGlyph], where the same flag means the same thing. */
    vibrant: Boolean = false,
) {
    val haptics = rememberHaptics()
    val lastTap = remember { mutableLongStateOf(-tapWindowMs) }
    val chrome = LocalPlayerChrome.current
    Box(
        modifier = Modifier
            .width(width)
            .height(BOTTOM_ACTION_SIZE)
            // Round the highlight and both fades, not inside them — see [CircleGlyph].
            .additiveChrome(chrome && !vibrant)
            .background(if (highlighted) Color.White.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !loading,
            ) {
                val now = uptimeMillis()
                if (now - lastTap.longValue >= tapWindowMs) {
                    lastTap.longValue = now
                    haptics.play(haptic)
                    onClick()
                }
            }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        val tint = when {
            vibrant && chrome -> brightRowInk()
            !highlighted -> chromeWhite(0.75f)
            chrome -> Color.White.copy(alpha = CHROME_FULL_ALPHA)
            else -> Color.White
        }
        Crossfade(
            targetState = loading,
            modifier = Modifier.vibrantChrome(chrome && vibrant),
            animationSpec = tween(durationMillis = 200),
            label = "pillSegmentLoading",
        ) { isLoading ->
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(17.dp),
                    color = Color.White,
                    strokeWidth = 2.dp,
                )
            } else if (icon != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The size travels with the icon, so the outgoing glyph
                    // fades at its own size rather than the incoming one's.
                    Crossfade(
                        targetState = icon to iconSize,
                        animationSpec = tween(durationMillis = 200),
                        label = "pillSegmentIcon",
                    ) { (currentIcon, currentSize) ->
                        Icon(
                            imageVector = currentIcon,
                            contentDescription = null,
                            tint = tint,
                            modifier = Modifier.size(currentSize),
                        )
                    }
                    if (trailingLabel != null) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = trailingLabel,
                            color = tint,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            } else if (label != null) {
                Text(
                    text = label,
                    color = tint,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

/**
 * The line under the transport: normally the output, and the party's name
 * whenever there is one.
 *
 * A party overrides the output rather than sitting beside it because the two
 * are not the same kind of fact. "Kushagra's Phone" answers which speaker in
 * this room; once there are four devices playing the same song, the room is no
 * longer what the listener is checking. The tap follows the label — whichever
 * one is on screen is the thing it opens.
 */
@Composable
internal fun OutputCaption(
    accountName: String?,
    onOpenOutput: () -> Unit,
    /** Who's in it, before the settings page — see [ListenTogetherMembersSheet]. */
    onOpenMembers: () -> Unit,
    /** BitChord Audio: the playing song — its source (place · format · kbps) shares the line. */
    song: Song? = null,
    /** BitChord Audio: "Playing from …" — with LastWave it joins the one line at the foot. */
    origin: String? = null,
    /** BitChord Audio: where a tap on the playlist's name in the foot line goes. */
    onOpenOrigin: () -> Unit = {},
    /** BitChord Audio: just the playlist's (album's, radio's) name, for the foot line. */
    originName: String? = null,
) {
    if (song != null && originName != null && LocalLastWave.current != null) {
        FootLine(song, originName, onOpenOrigin)
        return
    }
    if (song != null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SourceLine(song, Modifier.weight(1f, fill = false), caption = true)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f, fill = false), contentAlignment = Alignment.CenterEnd) {
                OutputCaptionText(accountName, onOpenOutput, onOpenMembers, fill = false)
            }
        }
        return
    }
    OutputCaptionText(accountName, onOpenOutput, onOpenMembers, fill = true)
}

@Composable
private fun OutputCaptionText(
    accountName: String?,
    onOpenOutput: () -> Unit,
    onOpenMembers: () -> Unit,
    fill: Boolean,
) {
    val badge = rememberPartyBadge()
    val outputName = rememberAudioOutputName(accountName)
    val outputFormat by PlayerPlatform.host.outputFormat.collectAsStateWithLifecycle()
    // The shine means one thing: the DAC has this track to itself, bit-perfect
    // or at the most the DAC can take. Anything weaker — a hi-res stream on a
    // float-capable route — still passes through Android's mixer, which may
    // resample it, so it no longer earns the same mark.
    // The host's first name, exactly as the output line already shortens the
    // account's — "Kushagra's Jam" alongside "Kushagra's Phone".
    val jamName = badge.hostFirstName
        ?.let { stringResource(Res.string.listen_together_jam, it) }
        ?: stringResource(Res.string.listen_together_jam_unnamed)
    val captionModifier = (if (fill) Modifier.fillMaxWidth(0.65f) else Modifier)
        .additiveChrome(LocalPlayerChrome.current)
        .clickable { if (badge.inParty) onOpenMembers() else onOpenOutput() }
    if (!badge.inParty && (outputFormat.bitPerfect || outputFormat.dacLimited)) {
        ShimmerText(
            text = outputName,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            ),
            modifier = captionModifier,
        )
    } else {
        Text(
            text = if (badge.inParty) jamName else outputName,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            color = chromeWhite(0.55f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = captionModifier,
        )
    }
}

/** The three fields of a party the player draws — see [OutputPartyPill]. */
private data class PartyBadge(
    val inParty: Boolean,
    val members: Int,
    val hostFirstName: String?,
)

private fun PartyUi.badge(): PartyBadge = PartyBadge(
    inParty = inParty,
    members = members.size,
    hostFirstName = members.firstOrNull(PartyMember::isHost)
        ?.displayName
        ?.trim()
        ?.split(NameText.SPACES)
        ?.firstOrNull()
        ?.takeIf { it.isNotBlank() },
)

/**
 * Whether the host has taken control of the party this device is listening in.
 *
 * Same `distinctUntilChanged` treatment as [rememberPartyBadge], and for the
 * same reason: this answer changes about twice a party, while the state it is
 * read from is replaced every few seconds.
 *
 * @see ListenTogether.State.controlsLocked
 */
@Composable
internal fun rememberControlsLocked(): Boolean {
    val locked = remember {
        PlayerPlatform.host.party.map { it.controlsLocked }.distinctUntilChanged()
    }
    return locked
        .collectAsStateWithLifecycle(initialValue = PlayerPlatform.host.party.value.controlsLocked)
        .value
}

/**
 * [PartyBadge] as it changes, and only when it actually does.
 *
 * `distinctUntilChanged` is the point of this: the party's own state is
 * replaced on every heartbeat and every position report, none of which move any
 * of these three fields.
 */
@Composable
private fun rememberPartyBadge(): PartyBadge {
    val badges = remember {
        PlayerPlatform.host.party.map { it.badge() }.distinctUntilChanged()
    }
    return badges
        .collectAsStateWithLifecycle(initialValue = PlayerPlatform.host.party.value.badge())
        .value
}

@Composable
private fun BottomGlyph(
    icon: ImageVector?,
    contentDescription: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
    haptic: Haptic = Haptic.Tap,
    label: String? = null,
    iconSize: Dp = BOTTOM_ICON_SIZE,
    /**
     * Shortest gap between taps that both reach [onClick]. A tap inside the
     * window of the last one is dropped whole — haptic included, so a swallowed
     * tap doesn't buzz as though something happened. The default lets every tap
     * through: only the glyphs whose work is too heavy to repeat at finger speed
     * ask for a window.
     */
    tapWindowMs: Long = 0L,
    /** Dodged rather than added, for the bottom row's glyphs — see [vibrantChrome]. */
    vibrant: Boolean = false,
) {
    val haptics = rememberHaptics()
    // Read only from the click handler, never during composition, so writing it
    // costs no recomposition. Starts a full window in the past so the first tap
    // is never the one that gets swallowed.
    val lastTap = remember { mutableLongStateOf(-tapWindowMs) }
    val tileChrome = LocalPlayerChrome.current
    // The lit tile dodged like the glyphs around it, so lyrics or the queue
    // being up reads in the cover's colour rather than as a white patch.
    val tileDodged = tileChrome && vibrant && BOTTOM_ROW_BRIGHT
    val tileColor = if (tileDodged) brightRowInk() else chromeWhite(BOTTOM_ACTIVE_TILE_ALPHA)
    Box(
        modifier = Modifier
            .size(BOTTOM_ACTION_SIZE)
            .then(if (LocalLastWave.current != null && !highlighted) Modifier.lastWaveButton(CircleShape) else Modifier)
            // Lit, Apple's way: a rounded tile with the glyph cut out of it, the
            // artwork showing through. The glyph is drawn first and the tile over
            // it with SrcOut, which keeps the tile only where the glyph is not.
            // Offscreen only while lit, so an unlit glyph costs no extra layer.
            // The blend's own layer serves as that offscreen when it is on.
            .then(
                if (highlighted) {
                    (
                        if (tileDodged) {
                            Modifier.vibrantChrome(true)
                        } else if (tileChrome) {
                            Modifier.additiveChrome(true)
                        } else {
                            Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        }
                    )
                        .drawWithContent {
                            drawContent()
                            val side = BOTTOM_ACTIVE_TILE_SIZE.toPx()
                            val corner = BOTTOM_ACTIVE_TILE_CORNER.toPx()
                            drawRoundRect(
                                color = tileColor,
                                topLeft = Offset((size.width - side) / 2f, (size.height - side) / 2f),
                                size = Size(side, side),
                                cornerRadius = CornerRadius(corner, corner),
                                blendMode = BlendMode.SrcOut,
                            )
                        }
                } else {
                    Modifier
                },
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                val now = uptimeMillis()
                if (now - lastTap.longValue >= tapWindowMs) {
                    lastTap.longValue = now
                    haptics.play(haptic)
                    onClick()
                }
            }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        // Not while lit: the tile's cut-out needs the glyph drawn plainly in the
        // layer above, which is blended as a whole.
        val chrome = LocalPlayerChrome.current && !highlighted
        val tint = when {
            vibrant && chrome -> brightRowInk()
            highlighted -> Color.White
            else -> chromeWhite(0.75f)
        }
        val glyphChrome = if (vibrant) Modifier.vibrantChrome(chrome) else Modifier.additiveChrome(chrome)
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(iconSize).then(glyphChrome),
            )
        } else if (label != null) {
            Text(
                text = label,
                color = tint,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                modifier = glyphChrome,
            )
        }
    }
}

/** A credit that links somewhere, when [browseId] is known. */
internal fun Modifier.opensPage(browseId: String?, onOpen: (String) -> Unit): Modifier =
    if (browseId == null) {
        this
    } else {
        clip(LinkPressShape).clickable { onOpen(browseId) }
    }

/**
 * The press shape of anything in the player that links somewhere.
 *
 * Shared with [opensPage] so a credited name inside the artist line and a whole
 * title row above it answer a finger the same way, rather than one drawing a
 * rounded ripple and the other a square one.
 */
private val LinkPressShape = RoundedCornerShape(6.dp)

/** How fast the title/artist marquee crawls — unhurried, not a ticker. */
private const val MARQUEE_DP_PER_SEC = 26f

/** Clear air between the tail of the line and the copy chasing it round. */
private val MARQUEE_GAP = 48.dp

/** How long a line sits back at its start before the next pass — the "5 seconds" rest. */
private const val MARQUEE_REST_MS = 5_000L

/** Artist's head start is ceded to the title when both are scrolling, so they don't start as one block. */
internal const val MARQUEE_ARTIST_STAGGER_MS = 3_000L

/**
 * A single line of text that scrolls in place, only when it is too long for
 * [modifier]'s width to show in full.
 *
 * Idle text never animates — the scroll only kicks in once measurement proves
 * an ellipsis would otherwise be needed. When it does, the line is drawn twice
 * with [MARQUEE_GAP] between the copies and the pair is crawled leftwards by
 * exactly one copy-plus-gap: the trailing copy chases the leading one in from
 * the right and lands precisely where it started, so the offset reset at the
 * end of the pass falls under a copy already in position and cannot be seen.
 * The line therefore only ever travels one way — right to left, round and back
 * to its resting place — rather than bouncing back the way it came.
 *
 * A pass is: wait [startDelayMillis] (used to stagger the artist line behind
 * the title), crawl one full loop, then rest [MARQUEE_REST_MS] at the start
 * before going again. [onOverflowChange] reports whether this line is scrolling
 * at all, so a sibling line can decide whether it needs to stagger behind it.
 *
 * A line too long for its width fades out at its end rather than stopping at
 * a hard edge, as Apple's does, and once it is crawling at its start too — see
 * [marqueeFade]. [leading] and [trailing] sit either side of the line,
 * outside the crawl — the explicit badge goes before the title.
 *
 * With [enabled] false the line holds still at its start — no copies, no
 * animation, nothing left running off screen — and only fades at its end.
 */
@Composable
internal fun MarqueeText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    startDelayMillis: Long = 0L,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onOverflowChange: (Boolean) -> Unit = {},
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(6.dp))
        }
        BoxWithConstraints(Modifier.weight(1f, fill = false).clipToBounds()) {
            val maxWidthPx = constraints.maxWidth
            val layout = remember(text, style, maxWidthPx) {
                textMeasurer.measure(text = text, style = style, maxLines = 1, softWrap = false)
            }
            val overflowing = layout.size.width > maxWidthPx
            val crawls = enabled && overflowing
            LaunchedEffect(crawls) { onOverflowChange(crawls) }

            // One whole copy plus the gap behind it: that is the distance at
            // which the second copy is sitting exactly where the first was.
            val travelPx = if (crawls) {
                layout.size.width + with(density) { MARQUEE_GAP.roundToPx() }
            } else {
                0
            }

            val offsetX = remember { Animatable(0f) }
            LaunchedEffect(text, travelPx, startDelayMillis) {
                offsetX.snapTo(0f)
                if (travelPx <= 0) return@LaunchedEffect
                val pxPerMs = with(density) { MARQUEE_DP_PER_SEC.dp.toPx() } / 1000f
                val scrollMs = (travelPx / pxPerMs).roundToInt().coerceAtLeast(400)
                delay(startDelayMillis)
                while (true) {
                    offsetX.animateTo(-travelPx.toFloat(), tween(scrollMs, easing = LinearEasing))
                    // Invisible: the trailing copy has arrived at the leading
                    // one's starting mark, so the line is already back where
                    // this puts it.
                    offsetX.snapTo(0f)
                    delay(MARQUEE_REST_MS)
                }
            }

            Row(
                // Measured unbounded so the copies actually lay out at their
                // full width, wider than the clipped box around them — bounded,
                // the text is truncated during its own measurement and sliding
                // it sideways just moves an already-cut string.
                modifier = Modifier
                    .marqueeFade(overflowing, travelPx) { offsetX.value }
                    .wrapContentWidth(align = Alignment.Start, unbounded = true)
                    .offset { IntOffset(offsetX.value.roundToInt(), 0) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MarqueeLine(text = text, style = style, color = color)
                if (crawls) {
                    Spacer(Modifier.width(MARQUEE_GAP))
                    MarqueeLine(text = text, style = style, color = color)
                }
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(6.dp))
            trailing()
        }
    }
}

/**
 * A marquee line's fades, where it [overflows] its box: out at its end always,
 * and at its start while it is away from its resting place — in over the first
 * fade's width of a pass of [travelPx] and back out over the last, by when the
 * copy chasing it has arrived where it started. [offset] is read as it draws.
 */
private fun Modifier.marqueeFade(overflows: Boolean, travelPx: Int, offset: () -> Float): Modifier =
    if (!overflows) {
        this
    } else {
        composed {
            val fadePx = with(LocalDensity.current) { LINE_FADE.toPx() }
            fadingEdges(
                LINE_FADE,
                start = {
                    val moved = -offset()
                    minOf(moved, travelPx - moved) / fadePx
                },
                end = { 1f },
            )
        }
    }

/** One copy of a marquee's line, laid out at its full width rather than clipped. */
@Composable
private fun MarqueeLine(text: String, style: TextStyle, color: Color) {
    Text(
        text = text,
        style = style,
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
    )
}

/**
 * The artist line: [MarqueeText] again, with every credited name in it tappable.
 *
 * ## Why not a scrolling row of links
 *
 * It was tried, and it is the obvious thing to reach for. It cannot be made to
 * work: a scroll state has to mutate to move the text, and every mutation
 * cancels whatever the finger was doing. With the crawl advancing the row every
 * frame, a tap that landed was a tap on whatever name the crawl had moved a name
 * into the finger's place — tapping "Blacha 2115" opened "Bedoes 2115". The
 * crawl also ran a scroll mutation per frame, which is what stopped a drag from
 * ever holding the row still.
 *
 * [MarqueeText] has neither problem, because it never scrolls anything. It
 * measures the string, draws it twice, and slides the pair with an
 * `Animatable` — no scroll state, no pointer interaction, and a tap lands on the
 * name that is under it. So this is that component, unchanged in every respect
 * that can be seen: same measurement, same clip, same two copies with the same
 * gap, same travel, same pace, same rest, same stagger, same ellipsis-free
 * clipping.
 *
 * The only difference is inside the copies, where the single line of text is now
 * the stretches [creditSegments] cut it into. The stretches are laid out back to
 * back with no gap of their own, so the line measures and draws the same; only
 * the stretches that are credited carry a tap target, and a credit with no
 * channel behind it carries none.
 */
@Composable
internal fun ArtistCreditsMarquee(
    /** The credit line as the source spelled it — this is what gets drawn. */
    text: String,
    credits: List<ArtistCredit>,
    style: TextStyle,
    color: Color,
    onOpenArtist: (browseId: String?, name: String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    startDelayMillis: Long = 0L,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val segments = remember(text, credits) { creditSegments(text, credits) }

    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f, fill = false).clipToBounds()) {
            val maxWidthPx = constraints.maxWidth
            // Measured as one string, exactly as the single-line version measured
            // it, so the line starts crawling at the same moment and travels the
            // same distance.
            val layout = remember(text, style, maxWidthPx) {
                textMeasurer.measure(text = text, style = style, maxLines = 1, softWrap = false)
            }
            val overflowing = layout.size.width > maxWidthPx
            val crawls = enabled && overflowing
            val travelPx = if (crawls) {
                layout.size.width + with(density) { MARQUEE_GAP.roundToPx() }
            } else {
                0
            }

            val offsetX = remember { Animatable(0f) }
            LaunchedEffect(text, travelPx, startDelayMillis) {
                offsetX.snapTo(0f)
                if (travelPx <= 0) return@LaunchedEffect
                val pxPerMs = with(density) { MARQUEE_DP_PER_SEC.dp.toPx() } / 1000f
                val scrollMs = (travelPx / pxPerMs).roundToInt().coerceAtLeast(400)
                delay(startDelayMillis)
                while (true) {
                    offsetX.animateTo(-travelPx.toFloat(), tween(scrollMs, easing = LinearEasing))
                    // Invisible, for the reason the single-line version's is: the
                    // trailing copy has arrived where the leading one started.
                    offsetX.snapTo(0f)
                    delay(MARQUEE_REST_MS)
                }
            }

            Row(
                modifier = Modifier
                    .marqueeFade(overflowing, travelPx) { offsetX.value }
                    .wrapContentWidth(align = Alignment.Start, unbounded = true)
                    .offset { IntOffset(offsetX.value.roundToInt(), 0) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CreditLine(segments = segments, style = style, color = color, onOpenArtist = onOpenArtist)
                if (crawls) {
                    Spacer(Modifier.width(MARQUEE_GAP))
                    CreditLine(segments = segments, style = style, color = color, onOpenArtist = onOpenArtist)
                }
            }
        }
    }
}

/**
 * One copy of the credit line: its stretches laid end to end, each credited one
 * tappable.
 *
 * No padding and no gap around a name, because any air of the project's own
 * would be air the single-line version never had — a name's tap target is its
 * glyphs, which is what the title above it does too.
 */
@Composable
private fun CreditLine(
    segments: List<CreditSegment>,
    style: TextStyle,
    color: Color,
    onOpenArtist: (browseId: String?, name: String) -> Unit,
) {
    segments.forEach { segment ->
        val credit = segment.credit
        Text(
            text = segment.text,
            style = style,
            color = color,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            modifier = if (credit == null) {
                Modifier
            } else {
                Modifier
                    // The same shape a whole linked row presses with, so a name
                    // answers a finger the way the title above it does.
                    .clip(LinkPressShape)
                    // Tappable even with no channel behind it. YouTube links the
                    // credited artists inconsistently — the same album leaves
                    // one name linked and another not — so a name without an id
                    // is a name the reader still expects to be able to open, and
                    // the host resolves it by asking for that exact name and
                    // opening only what answers to it exactly.
                    .clickable { onOpenArtist(credit.browseId, credit.name) }
            },
        )
    }
}

/**
 * Measure a child wider than its slot by [gutter] on each side and place it back
 * over that margin, still reporting the original width to the parent.
 *
 * The lists are the only things in the player you can scroll, and the side
 * padding left a strip of bare sheet down each edge. A finger that drifted into
 * one scrolled nothing and closed the player instead. Matching content padding
 * puts every row back exactly where it was drawn, so this is invisible.
 */
internal fun Modifier.bleedHorizontally(gutter: Dp): Modifier = layout { measurable, constraints ->
    val extra = gutter.roundToPx() * 2
    val widened = if (constraints.hasBoundedWidth) {
        constraints.copy(
            minWidth = constraints.minWidth + extra,
            maxWidth = constraints.maxWidth + extra,
        )
    } else {
        constraints
    }
    val placeable = measurable.measure(widened)
    val width = (placeable.width - extra).coerceAtLeast(0)
    layout(width, placeable.height) {
        placeable.place(-(placeable.width - width) / 2, 0)
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val minutes = TimeUnit.MILLISECONDS.toMinutes(ms)
    val seconds = TimeUnit.MILLISECONDS.toSeconds(ms) % 60
    return "%d:%02d".format(Locale.ROOT, minutes, seconds)
}

/**
 * The gap between the two timestamps under the seek bar: just the "Lossless"
 * badge when one applies, and nothing otherwise. The stats line that used to
 * fall back to lives inside the sleeve now (see the bottom-centre overlay on
 * the artwork Box above), so there is no tap here to swap it in — the two say
 * the same thing at different resolutions, both read off the stream being
 * decoded rather than off what a source offered to send.
 */
@Composable
private fun LosslessOrStats(
    isLoading: Boolean,
    stillRacing: Boolean,
    losslessRequested: Boolean,
    nerdStats: NerdStats.Snapshot?,
    modifier: Modifier = Modifier,
) {
    when {
        // Still resolving — either the player itself is buffering, or a
        // module is still racing YouTube for this track in the background
        // (see [NerdStats.racingLossless]) even though YouTube already won
        // and is audible. Either way nothing measured yet to confirm with,
        // so this is a statement of intent, not a result — no shimmer, so
        // it never reads as "confirmed" before it is.
        // [stillRacing] on its own, not gated on the lossless preference: a
        // module outranks YouTube on the strength of the source order alone,
        // so the lookup runs — and can come back lossless — with that switch
        // off. Gating this on it left the badge blank through the wait and
        // then jumped straight to "Hi-Res Lossless".
        // The [isLoading] half is gated on `nerdStats == null` rather than
        // `nerdStats?.isLossless != true`: `isLoading` is just
        // `STATE_BUFFERING`, which a seek trips for a track whose quality
        // question was already settled — swallowing back into cache still
        // rebuffers. Gating on `!= true` read that rebuffer as "resolving"
        // again and flashed "Upgrading Quality" over a track already known
        // to be, say, Hi-Quality with no lossless copy anywhere. Once
        // [nerdStats] exists there is something measured to show instead, so
        // only a genuinely unmeasured track — or a real race via
        // [stillRacing] — earns this label.
        (stillRacing && nerdStats?.isLossless != true) ||
            (isLoading && losslessRequested && nerdStats == null) -> LosslessLabel(
            text = stringResource(Res.string.upgrading_quality),
            iconPainter = painterResource(Res.drawable.ic_lossless),
            // Breathes for as long as the search runs: a wait, not a result,
            // and the one badge state that is still going to change.
            pulsing = true,
            animated = false,
            modifier = modifier,
        )
        nerdStats?.isLossless == true -> LosslessLabel(
            // Same line Tidal, Qobuz and Apple Music draw it at — see
            // [NerdStats.Snapshot.isHiRes].
            text = stringResource(if (nerdStats.isHiRes) Res.string.hi_res_lossless else Res.string.lossless),
            iconPainter = painterResource(Res.drawable.ic_lossless),
            // Shimmer is reserved for the thing that was asked for and
            // confirmed. It is what makes the badge read as an achievement
            // rather than a label, which only one of these two is.
            animated = true,
            modifier = modifier,
        )
        nerdStats?.isDolbyAtmos == true -> LosslessLabel(
            text = "Dolby Atmos",
            animated = true,
            iconPainter = painterResource(Res.drawable.ic_dolby_atmos),
            modifier = modifier,
        )
        // Lossy, but the good end of lossy — a module's 320kbps tier, which
        // for a great many tracks is the best copy that exists anywhere the
        // app can reach. See [NerdStats.Snapshot.isHiQuality].
        nerdStats?.isHiQuality == true -> LosslessLabel(
            text = stringResource(Res.string.high_quality),
            animated = false,
            iconPainter = rememberVectorPainter(Icons.Rounded.Headphones),
            // A Material glyph's own size is 24dp; the badge's are drawn small.
            iconSize = 13.dp,
            modifier = modifier,
        )
        // Below that, no badge: "Medium Quality" and "Data Saver" are gone.
        // The space under the bar is kept for what is worth announcing.
        else -> {}
    }
}

/** A quality glyph ahead of the status label. */
@Composable
private fun LosslessLabel(
    text: String,
    animated: Boolean,
    iconPainter: Painter,
    modifier: Modifier = Modifier,
    /** Fades the whole label in and out, for a state that is still in progress. */
    pulsing: Boolean = false,
    /** Unspecified draws [iconPainter] at its own size. */
    iconSize: Dp = Dp.Unspecified,
) {
    // Only while asked for, and not at all under "Reduce animation": the
    // label then just holds still, which says "waiting" well enough.
    val reduceAnimation by PlayerSettings.reduceAnimation.collectAsStateWithLifecycle()
    val pulse = if (pulsing && !reduceAnimation) {
        rememberInfiniteTransition(label = "upgradingPulse").animateFloat(
            initialValue = 1f,
            targetValue = UPGRADING_PULSE_LOW,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = UPGRADING_PULSE_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "upgradingPulseAlpha",
        )
    } else {
        null
    }
    // Dodged like the timestamps either side, but not with the shimmer on:
    // its white highlight would dodge the cover straight to a flat glare.
    val chrome = LocalPlayerChrome.current
    val dodged = chrome && SCRUBBER_LABELS_DODGED && !animated
    Row(
        // Read in the layer, so a frame of the pulse is a redraw of this one
        // label — no recomposition, no relayout. ModulateAlpha fades each draw
        // call in place rather than through an offscreen buffer: the glyph and
        // the word never overlap, so there is nothing a buffer would fix.
        modifier = modifier
            .graphicsLayer {
                alpha = pulse?.value ?: 1f
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .then(if (dodged) Modifier.brightRowChrome(true) else Modifier.additiveChrome(chrome)),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (dodged) brightRowInk() else chromeWhite(if (animated) 0.7f else 0.45f)
        // At the drawable's own size — the wave is wide, the double-D
        // nearly square, and one box squashed one of them.
        Icon(
            painter = iconPainter,
            contentDescription = null,
            tint = tint,
            modifier = if (iconSize.isSpecified) Modifier.size(iconSize) else Modifier,
        )
        Spacer(Modifier.width(4.dp))
        if (animated) {
            ShimmerText(text = text)
        } else {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Medium,
                    fontSize = (MaterialTheme.typography.labelMedium.fontSize.value + BADGE_SIZE_BUMP).sp,
                ),
                color = if (dodged) brightRowInk() else chromeWhite(0.45f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val SHIMMER_NANOS = 3_000_000_000L

/**
 * "Lossless", with a highlight band sweeping left to right across it every
 * three seconds — confirmed, not just claimed, so it's worth the shine.
 *
 * The band's width is measured off the text itself via [onSizeChanged]
 * rather than assumed, so the sweep always clears the word fully at both
 * ends instead of being sized for whatever length happened to be typical.
 *
 * [style] and [baseAlpha] default to the quality badge's own look; the output
 * caption under the transport passes its own so the same sweep can run across
 * a differently-sized, centred line without the badge's styling leaking in.
 */
@Composable
private fun ShimmerText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelMedium.copy(
        fontWeight = FontWeight.Medium,
        fontSize = (MaterialTheme.typography.labelMedium.fontSize.value + BADGE_SIZE_BUMP).sp,
    ),
    baseAlpha: Float = 0.55f,
) {
    // BitChord Audio: on the waves' own frames. An endless animation has the whole player drawn at
    // the screen's 120 a second for as long as the word is there.
    val progress = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        pacedFrames(WAVE_FRAMES_EVERY) { now -> progress.floatValue = (now % SHIMMER_NANOS).toFloat() / SHIMMER_NANOS }
    }
    val tint = Color.White.copy(alpha = if (LocalPlayerChrome.current) CHROME_FULL_ALPHA else 1f)
    val baseColor = chromeWhite(baseAlpha)
    // The glyphs are laid out and drawn once, in the plain tint, and the moving
    // band is painted over them in the draw phase with SrcIn — which keeps the
    // glyphs' coverage and takes the gradient's colour, the same pixels a
    // brush in the text style draws. As a brush the band was part of the
    // style, so every frame of the sweep recomposed the text for the whole
    // length of a lossless track.
    Text(
        text = text,
        style = style,
        color = tint,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val width = size.width
                val band = width * 0.6f
                val center = -band + progress.floatValue * (width + 2 * band)
                drawRect(
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(0f to baseColor, 0.5f to tint, 1f to baseColor),
                        start = Offset(center - band, 0f),
                        end = Offset(center + band, 0f),
                    ),
                    blendMode = BlendMode.SrcIn,
                )
            },
    )
}

/**
 * "FLAC · 24-bit · 96.0 kHz · 4608 kbps · Stereo" — whichever of those the
 * player has actually reported. A figure it hasn't is dropped rather than
 * filled in, so a short line means little was known, never that something was
 * invented.
 *
 * Bitrate is stated for a lossless stream too, and is the rate its samples
 * decode to — 1411 for 16-bit/44.1kHz, 4608 for 24-bit/96kHz. It is the same
 * figure Tidal, Qobuz and Apple Music print next to a lossless track, and the
 * one a listener can carry from track to track; a FLAC's compressed rate
 * cannot, because it says more about how compressible that recording was than
 * about the copy being played.
 */
/**
 * BitChord Audio: "pCloud · MP3 · 320 kbps" — the place the playing copy comes
 * from and what it is. Tapping it opens the source picker.
 */
/**
 * BitChord Audio: LastWave's foot — one centred line, sliding when it doesn't fit:
 * "Playing from <list> on <device> from <place> - <format> <kbps>" and the cover button.
 * The line opens the source picker; held, the outputs.
 */
@Composable
private fun FootLine(song: Song, originName: String, onOpenOrigin: () -> Unit) {
    // BitChord Audio: "Playlist – Source – Format kbps", still and centred. The format
    // goes under, on its own centred line, only when the three don't fit on one.
    // The playlist opens it; the source and the format choose the song's file.
    val (place, format) = sourceParts(song)
    val style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp)
    val tint = Color.White.copy(alpha = 0.6f)
    val choose = { PlayerPlatform.host.chooseSource(song) }
    @Composable
    fun part(text: String, onClick: () -> Unit, ellipsize: Boolean = false) = Text(
        text = text,
        style = style,
        color = tint,
        maxLines = 1,
        overflow = if (ellipsize) TextOverflow.Ellipsis else TextOverflow.Clip,
        softWrap = false,
        modifier = Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick,
        ),
    )
    val hasFormat = format.isNotBlank()
    androidx.compose.ui.layout.Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            part(originName, onOpenOrigin, ellipsize = true)
            part(" – $place", choose)
            part(if (hasFormat) " – $format" else "", choose)
            part(format, choose)
        },
    ) { measurables, constraints ->
        val max = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeP = measurables[1].measure(loose)
        val inlineP = measurables[2].measure(loose)
        val originFull = measurables[0].maxIntrinsicWidth(constraints.maxHeight.coerceAtMost(10_000))
        val oneLine = !hasFormat || originFull + placeP.width + inlineP.width <= max
        val originP = measurables[0].measure(
            loose.copy(maxWidth = (max - placeP.width - if (oneLine) inlineP.width else 0).coerceAtLeast(0)),
        )
        val aloneP = if (oneLine) null else measurables[3].measure(loose)
        val lineH = maxOf(originP.height, placeP.height)
        val height = lineH + (aloneP?.height ?: 0)
        layout(max, height) {
            val rowW = originP.width + placeP.width + if (oneLine) inlineP.width else 0
            var x = (max - rowW) / 2
            originP.placeRelative(x, 0); x += originP.width
            placeP.placeRelative(x, 0); x += placeP.width
            if (oneLine) inlineP.placeRelative(x, 0)
            aloneP?.placeRelative((max - aloneP.width) / 2, lineH)
        }
    }
}

/** Where the playing copy comes from ("pCloud", "Local Storage", "YouTube") and what it is ("MP3 320 kbps"). */
@Composable
private fun sourceParts(song: Song): Pair<String, String> {
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    val snapshot = nerdStats?.takeIf { it.mediaId == null || it.mediaId == song.videoId }
    fun known(name: String?) = name?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
    val place = known(snapshot?.sourceName)
        ?: known(NerdStats.sourceFor(song.videoId))
        ?: when {
            song.videoId.startsWith("webdav:") -> "pCloud"
            song.localUri != null -> "Phone"
            else -> "YouTube"
        }
    val format = listOfNotNull(
        codecLabel(snapshot?.mimeType),
        (snapshot?.claimed?.kbps ?: snapshot?.bitrateKbps)?.let { "$it kbps" },
    ).joinToString(" ")
    return place to format
}

@Composable
internal fun SourceLine(song: Song, modifier: Modifier = Modifier, detail: String? = null, caption: Boolean = false) {
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    val snapshot = nerdStats?.takeIf { it.mediaId == null || it.mediaId == song.videoId }
    // A file of yours is read by a source with no name of its own ("Unknown").
    fun known(name: String?) = name?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
    val place = known(snapshot?.sourceName)
        ?: known(NerdStats.sourceFor(song.videoId))
        ?: when {
            song.videoId.startsWith("webdav:") -> "pCloud"
            song.localUri != null -> "Phone"
            else -> "YouTube"
        }
    val text = if (detail != null) {
        "$place · $detail"
    } else {
        listOfNotNull(
            place,
            codecLabel(snapshot?.mimeType),
            (snapshot?.claimed?.kbps ?: snapshot?.bitrateKbps)?.let { "$it kbps" },
        ).joinToString(" · ")
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .weight(1f, fill = false)
                .clip(RoundedCornerShape(50))
                .clickable { PlayerPlatform.host.chooseSource(song) }
                .padding(horizontal = if (caption) 0.dp else 10.dp, vertical = if (caption) 0.dp else 4.dp),
        ) {
            Text(
                text = if (caption) text else "$text  ›",
                // BitChord Audio: as a caption, the device name's own type and colour.
                style = if (caption) {
                    MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp)
                } else {
                    MaterialTheme.typography.labelSmall.copy(
                        shadow = Shadow(color = Color.Black.copy(alpha = 0.55f), offset = Offset(0f, 1f), blurRadius = 4f),
                    )
                },
                color = if (caption) chromeWhite(0.55f) else Color.White.copy(alpha = 0.8f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // BitChord Audio: the cover picker.
        Icon(
            imageVector = Icons.Rounded.CoverIcon,
            contentDescription = "Cover",
            tint = if (caption) chromeWhite(0.55f) else Color.White.copy(alpha = 0.7f),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { PlayerPlatform.host.chooseCover(song) }
                .padding(horizontal = if (caption) 4.dp else 8.dp, vertical = if (caption) 0.dp else 4.dp)
                .size(if (caption) 13.dp else 16.dp),
        )
    }
}

@Composable
private fun NerdStats.Snapshot.describe(): String? {
    val parts = buildList {
        codecLabel(mimeType)?.let(::add)
        bitDepth?.let { add(stringResource(Res.string.bit_depth, it)) }
        sampleRateHz?.let { add(NerdStats.megahertzLabel(it) ?: "%.1f kHz".format(Locale.ROOT, it / 1000f)) }
        bitrateKbps?.let { add("$it kbps") }
        channels?.let {
            add(
                when (it) {
                    1 -> stringResource(Res.string.mono)
                    2 -> stringResource(Res.string.stereo)
                    else -> stringResource(Res.string.channel_count, it)
                },
            )
        }
    }
    return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
}

/** The codec under its usual name rather than its MIME type. */
private fun codecLabel(mimeType: String?): String? = when {
    mimeType == null -> null
    mimeType.endsWith("opus") -> "Opus"
    mimeType.endsWith("mp4a-latm") -> "AAC"
    mimeType.endsWith("vorbis") -> "Vorbis"
    mimeType.endsWith("mpeg") -> "MP3"
    mimeType.endsWith("flac") -> "FLAC"
    mimeType.endsWith("alac") -> "ALAC"
    else -> mimeType.substringAfter('/').uppercase(Locale.ROOT)
}

/** Wording for the stats line; see [TrackAnalysisState]. */
@Composable
private fun TrackAnalysisState.localizedLabel(): String = when (this) {
    TrackAnalysisState.ANALYSED -> stringResource(Res.string.analysis_complete)
    TrackAnalysisState.REFINING -> stringResource(Res.string.analysis_refining)
    TrackAnalysisState.ANALYSING -> stringResource(Res.string.analysis_in_progress)
    TrackAnalysisState.WAITING -> stringResource(Res.string.waiting)
    TrackAnalysisState.FAILED -> stringResource(Res.string.failed)
}


/**
 * LastWave's MainControls, as it draws them over full-bleed artwork: previous and next as
 * 54 dp glass circles, play as a glass pill (up to 180 dp wide, 56 tall) with the glyph and
 * its word, each shrinking on a spring while held — centred in our transport's row.
 */
@Composable
private fun LastWaveTransport(
    isPlaying: Boolean,
    isLoading: Boolean,
    previousEnabled: Boolean,
    nextEnabled: Boolean,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    rowHeight: Dp,
) {
    val haptics = rememberHaptics()
    val spatial = spring<Float>(dampingRatio = 0.8f, stiffness = 650f)
    val prevInteraction = remember { MutableInteractionSource() }
    val prevPressed by prevInteraction.collectIsPressedAsState()
    val prevScale by animateFloatAsState(if (prevPressed) 0.85f else 1f, spatial, label = "lwPrevScale")
    val playInteraction = remember { MutableInteractionSource() }
    val playPressed by playInteraction.collectIsPressedAsState()
    val playScale by animateFloatAsState(
        if (playPressed) 0.88f else 1f,
        spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "lwPlayScale",
    )
    val nextInteraction = remember { MutableInteractionSource() }
    val nextPressed by nextInteraction.collectIsPressedAsState()
    val nextScale by animateFloatAsState(if (nextPressed) 0.85f else 1f, spatial, label = "lwNextScale")
    val sideSize = LastWaveSide
    val gapSize = 18.dp
    val content = Color.White.copy(alpha = 0.94f)
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().height(rowHeight),
        contentAlignment = Alignment.Center,
    ) {
        val pillWidth = (maxWidth - sideSize * 2 - gapSize * 2).coerceIn(112.dp, 180.dp)
        Row(
            horizontalArrangement = Arrangement.spacedBy(gapSize, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LastWaveGlassSurface(
                onClick = { haptics.play(Haptic.SkipPrevious); onPrevious() },
                shape = CircleShape,
                color = LastWaveVeil,
                contentColor = content,
                interactionSource = prevInteraction,
                enabled = previousEnabled,
                modifier = Modifier.size(sideSize).graphicsLayer {
                    scaleX = prevScale
                    scaleY = prevScale
                    alpha = if (previousEnabled) 1f else 0.4f
                },
            ) {
                Icon(Icons.Filled.SkipPrevious, stringResource(Res.string.widget_previous), Modifier.size(28.dp))
            }
            LastWaveGlassSurface(
                onClick = { haptics.play(if (isPlaying) Haptic.Pause else Haptic.Resume); onPlayPause() },
                shape = RoundedCornerShape(100),
                color = LastWaveVeil,
                contentColor = Color.White,
                interactionSource = playInteraction,
                modifier = Modifier.width(pillWidth).height(56.dp).graphicsLayer {
                    scaleX = playScale
                    scaleY = playScale
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(28.dp))
                    } else {
                        AnimatedContent(
                            targetState = isPlaying,
                            transitionSpec = {
                                (fadeIn(tween(160)) + scaleIn(spring(dampingRatio = 0.8f, stiffness = 650f), initialScale = 0.7f)) togetherWith
                                    (fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.7f))
                            },
                            label = "lwPlayPauseIcon",
                            modifier = Modifier.size(28.dp),
                        ) { playing ->
                            Icon(
                                if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(if (isPlaying) Res.string.pause else Res.string.play),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                        )
                    }
                }
            }
            LastWaveGlassSurface(
                onClick = { haptics.play(Haptic.SkipNext); onNext() },
                shape = CircleShape,
                color = LastWaveVeil,
                contentColor = content,
                interactionSource = nextInteraction,
                enabled = nextEnabled,
                modifier = Modifier.size(sideSize).graphicsLayer {
                    scaleX = nextScale
                    scaleY = nextScale
                    alpha = if (nextEnabled) 1f else 0.4f
                },
            ) {
                Icon(Icons.Filled.SkipNext, stringResource(Res.string.widget_next), Modifier.size(28.dp))
            }
        }
    }
}

/**
 * LastWave's press on a glass control: a spring down to [pressedScale] while held. Its own
 * interaction source, handed to the control's clickable so the press is the control's.
 */
/**
 * BitChord Audio: the battery button — a tap steps through the saving levels (moving
 * pictures off; also the waves and liquid glass; also OLED black; back to all), a long
 * press opens each switch on its own.
 */
/** A horizontal battery with round ends, [fill] of it charged (0–1), as one vector the button tints. */
private fun batteryGlyph(fill: Float): ImageVector {
    fun rr(x: Float, y: Float, w: Float, h: Float, r: Float) =
        "M${x + r},$y H${x + w - r} A$r,$r 0 0 1 ${x + w},${y + r} V${y + h - r} A$r,$r 0 0 1 ${x + w - r},${y + h} " +
            "H${x + r} A$r,$r 0 0 1 $x,${y + h - r} V${y + r} A$r,$r 0 0 1 ${x + r},$y Z "
    val inner = 11.6f * fill.coerceIn(0f, 1f)
    val path = rr(1.5f, 6.5f, 19f, 11f, 4f) + rr(3.2f, 8.2f, 15.6f, 7.6f, 2.6f) +
        (if (inner > 0.4f) rr(5f, 10f, inner, 4f, minOf(2f, inner / 2f)) else "") +
        rr(21.4f, 10f, 1.6f, 4f, 0.8f)
    return ImageVector.Builder("battery", 24.dp, 24.dp, 24f, 24f)
        .addPath(
            pathData = androidx.compose.ui.graphics.vector.addPathNodes(path),
            pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
            fill = androidx.compose.ui.graphics.SolidColor(Color.Black),
        )
        .build()
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun BatteryButton() {
    val level by PowerSaving.level.collectAsState()
    val on by PowerSaving.on.collectAsState()
    var menu by remember { mutableStateOf(false) }
    // BitChord Audio: a rounded battery lying down, its charge easing to the level's.
    val fill by animateFloatAsState(
        targetValue = when (level) { 0 -> 1f; 1 -> 0.66f; 2 -> 0.4f; else -> 0.16f },
        animationSpec = tween(durationMillis = 450, easing = FastOutSlowInEasing),
        label = "batteryFill",
    )
    val icon = remember((fill * 40).toInt()) { batteryGlyph((fill * 40).toInt() / 40f) }
    val label = stringResource(
        when (level) {
            0 -> Res.string.power_level_0
            1 -> Res.string.power_level_1
            2 -> Res.string.power_level_2
            else -> Res.string.power_level_3
        },
    )
    GlassRoundButton(
        icon = icon,
        contentDescription = label,
        onClick = {
            PowerSaving.cycle()
        },
        onLongClick = { menu = true },
        highlighted = level > 0,
    )
    if (menu) {
        androidx.compose.material3.ModalBottomSheet(onDismissRequest = { menu = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                Text(stringResource(Res.string.power_saving), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(Res.string.power_menu_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                for (f in PowerSaving.Feature.entries) {
                    val name = stringResource(
                        when (f) {
                            PowerSaving.Feature.ANIMATED_COVERS -> Res.string.power_f_animated_covers
                            PowerSaving.Feature.BACKGROUND_MOTION -> Res.string.power_f_background_motion
                            PowerSaving.Feature.LYRICS_EFFECTS -> Res.string.power_f_lyrics_effects
                            PowerSaving.Feature.UI_ANIMATIONS -> Res.string.power_f_ui_animations
                            PowerSaving.Feature.WAVES -> Res.string.power_f_waves
                            PowerSaving.Feature.LIQUID_GLASS -> Res.string.power_f_liquid_glass
                            PowerSaving.Feature.SOUND_ANALYSIS -> Res.string.power_f_sound_analysis
                            PowerSaving.Feature.VIDEO_AHEAD -> Res.string.power_f_video_ahead
                            PowerSaving.Feature.OLED_BLACK -> Res.string.power_f_oled_black
                        },
                    )
                    val checked = on[f.id] ?: (f != PowerSaving.Feature.OLED_BLACK)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { PowerSaving.set(f, !checked) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        androidx.compose.material3.Switch(checked = checked, onCheckedChange = { PowerSaving.set(f, it) })
                    }
                }
            }
        }
    }
}

@Composable
internal fun lastWavePressScale(interaction: MutableInteractionSource, pressedScale: Float = 0.88f): Float {
    val pressed by interaction.collectIsPressedAsState()
    // BitChord Audio: battery saving — no bounce.
    val power by PowerSaving.on.collectAsState()
    if (power[PowerSaving.Feature.UI_ANIMATIONS.id] == false) return 1f
    val scale by animateFloatAsState(
        if (pressed) pressedScale else 1f,
        spring(dampingRatio = 0.8f, stiffness = 650f),
        label = "lwPress",
    )
    return scale
}


/**
 * BitChord Audio: a bottom-row button in LastWave's glass — the same look lit or not
 * (lit is the glass brighter, never a different shape), the same size as the classic glyph.
 */
@Composable
private fun GlassRoundButton(
    icon: ImageVector?,
    contentDescription: String,
    onClick: () -> Unit,
    highlighted: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    haptic: Haptic = Haptic.Tap,
    label: String? = null,
    iconSize: Dp = BOTTOM_ICON_SIZE,
    content: (@Composable () -> Unit)? = null,
) {
    val haptics = rememberHaptics()
    val interaction = remember { MutableInteractionSource() }
    val scale = lastWavePressScale(interaction)
    Box(
        modifier = Modifier
            .size(BOTTOM_ACTION_SIZE)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .lastWaveButton(CircleShape, active = highlighted)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onLongClick = onLongClick?.let { long -> { haptics.play(Haptic.Expand); long() } },
            ) {
                haptics.play(haptic)
                onClick()
            }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        when {
            content != null -> content()
            icon != null -> Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(iconSize))
        }
        if (label != null) {
            Text(
                label,
                color = Color.White,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

/**
 * BitChord Audio: the one device button. A tap casts to the speaker last cast to (and,
 * while casting, brings the music back to the phone); holding it opens the list of
 * outputs. It shows where the music is playing: a speaker group while casting, the
 * buds, headphones or speaker it is coming out of, or the phone — with the cast mark
 * on it, since from the phone this is the button that sends it elsewhere.
 */
@Composable
private fun DeviceButton(onOpenOutput: () -> Unit) {
    val cast by PlayerPlatform.host.castState.collectAsStateWithLifecycle()
    val watch by PlayerPlatform.host.watchOutput.collectAsStateWithLifecycle()
    val active = rememberAudioOutputs().firstOrNull { it.isActive }
    val casting = cast.connectedName != null || cast.connecting
    val budsIcon = vectorResource(Res.drawable.ic_output_buds)
    val speakerIcon = vectorResource(Res.drawable.ic_output_speaker)
    val (icon, onPhone) = when {
        casting -> Icons.Rounded.SpeakerGroup to false
        watch.active -> Icons.Rounded.Watch to false
        else -> when (active?.kind) {
            null, AudioOutputKind.PHONE -> Icons.Rounded.PhoneAndroid to true
            AudioOutputKind.BLUETOOTH -> when (active.form) {
                BluetoothForm.BUDS -> budsIcon to false
                BluetoothForm.SPEAKER -> speakerIcon to false
                BluetoothForm.CAR -> Icons.Rounded.DirectionsCar to false
                BluetoothForm.HEADPHONES, BluetoothForm.UNKNOWN -> Icons.Rounded.Headphones to false
            }
            AudioOutputKind.WIRED, AudioOutputKind.USB -> Icons.Rounded.Headphones to false
            AudioOutputKind.HDMI -> Icons.Rounded.Tv to false
            AudioOutputKind.OTHER -> speakerIcon to false
        }
    }
    GlassRoundButton(
        icon = null,
        contentDescription = cast.connectedName ?: active?.name ?: stringResource(Res.string.audio_output),
        highlighted = casting,
        onClick = {
            if (cast.supported && (casting || cast.recentName != null)) PlayerPlatform.host.castToRecent() else onOpenOutput()
        },
        onLongClick = onOpenOutput,
    ) {
        Box(Modifier.size(BOTTOM_ICON_SIZE), contentAlignment = Alignment.Center) {
            if (onPhone) {
                // The phone, with the cast waves rising from its top: from here, this is
                // the button that sends the music elsewhere. Drawn, not two icons stacked.
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    val stroke = 1.9.dp.toPx()
                    val w = size.width
                    val h = size.height
                    val phoneW = w * 0.44f
                    val phoneH = h * 0.58f
                    val left = (w - phoneW) / 2f
                    val top = h - phoneH - stroke / 2f
                    drawRoundRect(
                        color = Color.White,
                        topLeft = androidx.compose.ui.geometry.Offset(left, top),
                        size = androidx.compose.ui.geometry.Size(phoneW, phoneH),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(phoneW * 0.22f),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke),
                    )
                    // The speaker slot.
                    drawLine(
                        Color.White,
                        androidx.compose.ui.geometry.Offset(w / 2f - phoneW * 0.14f, top + phoneH * 0.13f),
                        androidx.compose.ui.geometry.Offset(w / 2f + phoneW * 0.14f, top + phoneH * 0.13f),
                        strokeWidth = stroke * 0.8f,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                    // The waves, centred over the phone's top edge.
                    val cx = w / 2f
                    val cy = top - stroke
                    listOf(0.13f, 0.25f).forEach { r ->
                        val radius = w * r
                        drawArc(
                            color = Color.White,
                            startAngle = -140f,
                            sweepAngle = 100f,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(cx - radius, cy - radius),
                            size = androidx.compose.ui.geometry.Size(radius * 2, radius * 2),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round),
                        )
                    }
                }
            } else {
                Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
