package com.absreader.feature.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.absreader.feature.hardcover.StarRow
import com.absreader.feature.hardcover.formatRating
import com.absreader.trackers.hardcover.HardcoverGoal
import com.absreader.trackers.hardcover.HardcoverStats
import com.absreader.trackers.hardcover.HardcoverStatus
import com.absreader.ui.components.BookCover
import com.absreader.ui.theme.einkCardBorder
import java.time.Month
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/** The Hardcover half of the Stats screen. */
@Composable
internal fun HardcoverStatsContent(stats: HardcoverStats, openShelf: (Int) -> Unit) {
    stats.username?.let {
        Text("@$it on Hardcover", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    stats.goals.forEach { GoalCard(it) }

    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        StatCard("Books in ${stats.year}", stats.booksThisYear.toString(), Modifier.weight(1f))
        StatCard("Pages in ${stats.year}", "%,d".format(stats.pagesThisYear), Modifier.weight(1f))
    }
    MonthChart(stats)

    stats.counts?.let { c ->
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCard("Read, all time", "%,d".format(c.read), Modifier.weight(1f))
            StatCard(
                "Average rating",
                c.averageRating?.let { formatRating(Math.round(it * 10) / 10.0) + " ★" } ?: "–",
                Modifier.weight(1f),
            )
        }
    }

    Card(border = einkCardBorder()) {
        Column {
            ListItem(
                headlineContent = { Text("Currently Reading") },
                trailingContent = { Text((stats.counts?.reading ?: stats.currentlyReading.size).toString()) },
                modifier = Modifier.clickable { openShelf(HardcoverStatus.CURRENTLY_READING) },
            )
            HorizontalDivider()
            ListItem(
                headlineContent = { Text("Want to Read") },
                trailingContent = { stats.counts?.let { Text("%,d".format(it.wantToRead)) } },
                modifier = Modifier.clickable { openShelf(HardcoverStatus.WANT_TO_READ) },
            )
        }
    }

    if (stats.finishedThisYear.isNotEmpty()) {
        Text("Finished in ${stats.year}", style = MaterialTheme.typography.titleMedium)
        val fmt = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        Column {
            stats.finishedThisYear.take(12).forEach { r ->
                ListItem(
                    leadingContent = { BookCover(r.book.coverUrl, r.book.title, Modifier.width(36.dp)) },
                    headlineContent = { Text(r.book.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Text(listOfNotNull(r.book.author, r.finishedAt.format(fmt)).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    trailingContent = { r.rating?.let { StarRow(it, size = 12.dp) } },
                )
                HorizontalDivider()
            }
        }
    } else {
        Text(
            "Books you finish show up here, along with any you mark read on Hardcover from other devices.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun GoalCard(goal: HardcoverGoal) {
    val fmt = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    Card(Modifier.fillMaxWidth(), border = einkCardBorder()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(goal.description ?: "Reading goal", style = MaterialTheme.typography.titleSmall)
            Text(
                "${"%,d".format(goal.progress.toInt())} of ${"%,d".format(goal.goal)} ${goal.unit}",
                style = MaterialTheme.typography.headlineSmall,
            )
            LinearProgressIndicator(progress = { goal.fraction }, modifier = Modifier.fillMaxWidth())
            goal.endDate?.let {
                Text("Ends ${it.format(fmt)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Books finished in each month of the year. */
@Composable
private fun MonthChart(stats: HardcoverStats) {
    val months = stats.perMonth
    val max = (months.maxOrNull() ?: 0).coerceAtLeast(1)
    Card(border = einkCardBorder()) {
        Column(Modifier.padding(16.dp)) {
            Text("Books per month", style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                months.forEachIndexed { i, count ->
                    val label = Month.of(i + 1).getDisplayName(TextStyle.NARROW, locale)
                    val full = Month.of(i + 1).getDisplayName(TextStyle.FULL, locale)
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .semantics { contentDescription = "$full: $count books" },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom,
                    ) {
                        if (count > 0) Text("$count", style = MaterialTheme.typography.labelSmall)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .fillMaxHeight((count.toFloat() / max * 0.7f).coerceAtLeast(0.02f))
                                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)),
                        )
                        Text(label, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}
