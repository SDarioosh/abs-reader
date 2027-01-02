package com.absreader.feature.stats

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import com.absreader.ui.theme.einkCardBorder
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.db.AnnotationDao
import com.absreader.data.db.AnnotationType
import com.absreader.data.db.BookReading
import com.absreader.data.db.ProgressDao
import com.absreader.data.db.ReadingSessionDao
import com.absreader.stats.ReadingStats
import com.absreader.stats.ReadingStatsCalculator
import com.absreader.stats.ReadingStatsCalculator.formatDuration
import com.absreader.ui.components.readableWidth
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

data class StatsUi(
    val stats: ReadingStats = ReadingStats(),
    val perBook: List<BookReading> = emptyList(),
    val finishedBooks: Int = 0,
    val highlights: Int = 0,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class StatsViewModel @Inject constructor(
    accounts: AccountRepository,
    sessions: ReadingSessionDao,
    progress: ProgressDao,
    annotations: AnnotationDao,
    private val hardcover: com.absreader.trackers.hardcover.HardcoverService,
) : ViewModel() {
    private val _hardcover = kotlinx.coroutines.flow.MutableStateFlow<HardcoverStatsState>(HardcoverStatsState.Loading)
    /** Stats from Hardcover, the same on every device. */
    val hardcoverStats: StateFlow<HardcoverStatsState> = _hardcover

    /** Called when the screen shows; cached stats make repeat visits cheap. */
    fun refresh(force: Boolean = false) {
        viewModelScope.launch {
            if (!hardcover.isConnected()) {
                _hardcover.value = HardcoverStatsState.NotConnected
                return@launch
            }
            val previous = (_hardcover.value as? HardcoverStatsState.Loaded)?.stats
            _hardcover.value = if (previous != null) HardcoverStatsState.Loaded(previous, refreshing = true) else HardcoverStatsState.Loading
            _hardcover.value = try {
                HardcoverStatsState.Loaded(hardcover.stats(refresh = force))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                previous?.let { HardcoverStatsState.Loaded(it, error = e.message) }
                    ?: HardcoverStatsState.Failed(e.message ?: "Couldn't load your Hardcover stats.")
            }
        }
    }

    val ui: StateFlow<StatsUi> = accounts.activeAccount.flatMapLatest { a ->
        if (a == null) return@flatMapLatest flowOf(StatsUi())
        combine(
            sessions.observeAll(a.id),
            sessions.observePerBook(a.id),
            progress.observeAll(a.id),
            annotations.observeCount(a.id, AnnotationType.Highlight),
        ) { all, perBook, p, highlights ->
            val zone = ZoneId.systemDefault()
            StatsUi(
                stats = ReadingStatsCalculator.compute(all, LocalDate.now(zone), zone),
                perBook = perBook,
                finishedBooks = p.count { it.isFinished },
                highlights = highlights,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), StatsUi())
}

sealed interface HardcoverStatsState {
    data object NotConnected : HardcoverStatsState
    data object Loading : HardcoverStatsState
    data class Loaded(
        val stats: com.absreader.trackers.hardcover.HardcoverStats,
        val refreshing: Boolean = false,
        val error: String? = null,
    ) : HardcoverStatsState
    data class Failed(val message: String) : HardcoverStatsState
}

/**
 * Reading stats. With Hardcover connected they come from Hardcover (books and pages this year,
 * goals, shelves, ratings), so every device shows the same numbers; reading time is only measured
 * on this device and is shown below them. Without Hardcover, this device's own stats.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(
    openBook: (String) -> Unit,
    openShelf: (statusId: Int) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: StatsViewModel = hiltViewModel(),
) {
    val hc by viewModel.hardcoverStats.collectAsStateWithLifecycle()
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Reading stats") },
                actions = {
                    if (hc !is HardcoverStatsState.NotConnected) {
                        androidx.compose.material3.IconButton(onClick = { viewModel.refresh(force = true) }) {
                            androidx.compose.material3.Icon(Icons.Outlined.Refresh, "Refresh")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .readableWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (val state = hc) {
                HardcoverStatsState.NotConnected -> {
                    Text(
                        "Connect Hardcover in Settings to see stats that match on all your devices: books and pages " +
                            "read this year, your reading goal, shelves and ratings.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DeviceStats(viewModel, compact = false)
                }
                HardcoverStatsState.Loading -> {
                    com.absreader.ui.components.IndeterminateProgressBar(Modifier.fillMaxWidth())
                    DeviceStats(viewModel, compact = true)
                }
                is HardcoverStatsState.Failed -> {
                    Text(state.message, color = MaterialTheme.colorScheme.error)
                    androidx.compose.material3.TextButton(onClick = { viewModel.refresh(force = true) }) { Text("Try again") }
                    DeviceStats(viewModel, compact = true)
                }
                is HardcoverStatsState.Loaded -> {
                    if (state.refreshing) com.absreader.ui.components.IndeterminateProgressBar(Modifier.fillMaxWidth())
                    HardcoverStatsContent(state.stats, openShelf)
                    (listOfNotNull(state.error) + state.stats.problems).forEach {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    DeviceStats(viewModel, compact = true)
                }
            }
        }
    }
}

/** This device's own reading time, which Hardcover doesn't track. */
@Composable
private fun DeviceStats(viewModel: StatsViewModel, compact: Boolean) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val s = ui.stats
    if (compact) {
        Text("Reading time on this device", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCard("Today", formatDuration(s.todayMs), Modifier.weight(1f))
            StatCard("Streak", days(s.currentStreak), Modifier.weight(1f))
            StatCard("Total", formatDuration(s.totalMs), Modifier.weight(1f))
        }
        WeekChart(s)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("Today", formatDuration(s.todayMs), Modifier.weight(1f))
                StatCard("Streak", days(s.currentStreak), Modifier.weight(1f))
                StatCard("Total", formatDuration(s.totalMs), Modifier.weight(1f))
            }
            WeekChart(s)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("Books finished", ui.finishedBooks.toString(), Modifier.weight(1f))
                StatCard("Longest streak", days(s.longestStreak), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCard("Avg per reading day", formatDuration(s.averagePerReadingDayMs), Modifier.weight(1f))
                StatCard("Highlights", ui.highlights.toString(), Modifier.weight(1f))
            }
            if (ui.perBook.isNotEmpty()) {
                Text("Time per book", style = MaterialTheme.typography.titleMedium)
                Column {
                    ui.perBook.forEach { b ->
                        ListItem(
                            headlineContent = { Text(b.title ?: "Unknown book") },
                            trailingContent = { Text(formatDuration(b.durationMs)) },
                            modifier = Modifier.semantics { contentDescription = "${b.title}: ${formatDuration(b.durationMs)}" },
                        )
                        HorizontalDivider()
                    }
                }
            } else {
                Text(
                    "Reading time is recorded while a book is open. Idle time with the screen on isn't counted.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
    }
}

@Composable
internal fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, border = einkCardBorder()) {
        Column(Modifier.padding(12.dp)) {
            Text(value, style = MaterialTheme.typography.titleLarge)
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Minutes read on each of the last seven days. */
@Composable
private fun WeekChart(stats: ReadingStats) {
    val days = stats.last7Days
    val max = (days.maxOfOrNull { it.durationMs } ?: 0).coerceAtLeast(60_000)
    Card {
        Column(Modifier.padding(16.dp)) {
            Text("Last 7 days", style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                days.forEach { day ->
                    val label = day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .semantics { contentDescription = "$label: ${formatDuration(day.durationMs)}" },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom,
                    ) {
                        val minutes = day.durationMs / 60_000
                        if (minutes > 0) Text("$minutes", style = MaterialTheme.typography.labelSmall)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .fillMaxHeight((day.durationMs.toFloat() / max * 0.75f).coerceAtLeast(0.02f))
                                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)),
                        )
                        Text(label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                    }
                }
            }
            Text("Minutes per day", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun days(n: Int) = if (n == 1) "1 day" else "$n days"
