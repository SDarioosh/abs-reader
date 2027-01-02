package com.absreader.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt

/** Scrolls a header away with the list below it, and back as soon as the list is pulled down. */
class CollapsingHeaderState : NestedScrollConnection {
    internal var height by mutableIntStateOf(0)
    internal var offset by mutableFloatStateOf(0f)

    fun expand() {
        offset = 0f
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        val before = offset
        offset = (before + available.y).coerceIn(-height.toFloat(), 0f)
        return Offset(0f, offset - before)
    }
}

/** A header that scrolls away with [state]. The status bar above it stays clear. */
@Composable
fun CollapsingHeader(state: CollapsingHeaderState, content: @Composable () -> Unit) {
    Column {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
        Column(
            Modifier
                .clipToBounds()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    state.height = placeable.height
                    val shift = state.offset.roundToInt().coerceIn(-placeable.height, 0)
                    layout(placeable.width, placeable.height + shift) { placeable.place(0, shift) }
                },
        ) { content() }
    }
}
