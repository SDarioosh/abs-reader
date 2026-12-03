package com.absreader.feature.stats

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
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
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
) : ViewModel() {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(openBook: (String) -> Unit, modifier: Modifier = Modifier, viewModel: StatsViewModel = hiltViewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val s = ui.stats
    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text("Reading stats") }) }) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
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
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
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
                days.forEach { day ->
                    val label = day.date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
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
