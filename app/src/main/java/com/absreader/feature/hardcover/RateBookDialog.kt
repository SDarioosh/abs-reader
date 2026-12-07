package com.absreader.feature.hardcover

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.StarHalf
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** "4.5" for half stars, "4" for whole ones. */
fun formatRating(rating: Double): String =
    if (rating % 1.0 == 0.0) rating.toInt().toString() else String.format(java.util.Locale.getDefault(), "%.1f", rating)

/** Five stars showing [rating] (0 to 5, halves shown as half stars). */
@Composable
fun StarRow(rating: Double?, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    val r = rating ?: 0.0
    Row(modifier.semantics { contentDescription = if (rating == null) "Not rated" else "${formatRating(rating)} out of 5 stars" }) {
        for (i in 1..5) {
            val icon = when {
                r >= i -> Icons.Filled.Star
                r >= i - 0.5 -> Icons.AutoMirrored.Filled.StarHalf
                else -> Icons.Filled.StarBorder
            }
            Icon(icon, null, Modifier.size(size), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

/**
 * Picks a rating in half stars: tapping a star gives that many stars, tapping the same star again
 * takes off half.
 */
@Composable
fun StarPicker(rating: Double?, onChange: (Double?) -> Unit) {
    val r = rating ?: 0.0
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics {
            stateDescription = if (rating == null) "Not rated" else "${formatRating(rating)} stars"
        },
    ) {
        for (i in 1..5) {
            val icon = when {
                r >= i -> Icons.Filled.Star
                r >= i - 0.5 -> Icons.AutoMirrored.Filled.StarHalf
                else -> Icons.Filled.StarBorder
            }
            IconButton(onClick = { onChange(if (r == i.toDouble()) i - 0.5 else i.toDouble()) }) {
                Icon(icon, "$i stars", Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/**
 * Rating and review for Hardcover. [markFinished] shows the "reached the end" wording, where
 * confirming also marks the book finished.
 *
 * The initial values may arrive after the dialog opens (Hardcover is slow or offline): they fill it
 * in only until the user changes something. [onConfirm] gets what changed compared with what the
 * dialog showed, or null when nothing did, so untouched stars never clear a rating.
 */
@Composable
fun RateBookDialog(
    title: String,
    initialRating: Double?,
    initialReview: String?,
    initialSpoilers: Boolean,
    markFinished: Boolean,
    onConfirm: (com.absreader.trackers.hardcover.RatingUpdate?) -> Unit,
    onDismiss: () -> Unit,
) {
    // Saveable, so rotating the screen keeps what was typed.
    var touched by rememberSaveable { mutableStateOf(false) }
    var shownRating by rememberSaveable { mutableStateOf(initialRating) }
    var shownReview by rememberSaveable { mutableStateOf(initialReview.orEmpty()) }
    var shownSpoilers by rememberSaveable { mutableStateOf(initialSpoilers) }
    var rating by rememberSaveable { mutableStateOf(initialRating) }
    var review by rememberSaveable { mutableStateOf(initialReview.orEmpty()) }
    var spoilers by rememberSaveable { mutableStateOf(initialSpoilers) }
    LaunchedEffect(initialRating, initialReview, initialSpoilers) {
        if (touched) return@LaunchedEffect
        shownRating = initialRating; rating = initialRating
        shownReview = initialReview.orEmpty(); review = initialReview.orEmpty()
        shownSpoilers = initialSpoilers; spoilers = initialSpoilers
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (markFinished) "Finished $title?" else "Rate $title") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (markFinished) "Mark it finished and rate it on Hardcover. Leave the stars empty to skip rating."
                    else "Your rating and review go to Hardcover, so they show on every device.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StarPicker(rating) { rating = it; touched = true }
                    if (rating != null) TextButton(onClick = { rating = null; touched = true }) { Text("Clear") }
                }
                OutlinedTextField(
                    value = review,
                    onValueChange = { review = it; touched = true },
                    label = { Text("Review (optional)") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                )
                if (review.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = spoilers, onCheckedChange = { spoilers = it; touched = true })
                        Text("Contains spoilers")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(
                    com.absreader.trackers.hardcover.RatingUpdate.of(shownRating, shownReview, shownSpoilers, rating, review, spoilers),
                )
            }) {
                Text(if (markFinished) "Mark finished" else "Save")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (markFinished) "Not now" else "Cancel") } },
    )
}
