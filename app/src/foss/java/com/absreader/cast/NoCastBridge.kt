package com.absreader.cast

import androidx.media3.common.Player
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** The foss flavor has no Google libraries, so it never casts. */
@Singleton
class NoCastBridge @Inject constructor() : CastBridge {
    override val device: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()
    override fun initialize() = Unit
    override fun setSessionListener(listener: ((available: Boolean) -> Unit)?) = Unit
    override fun remotePlayer(): Player? = null
}
