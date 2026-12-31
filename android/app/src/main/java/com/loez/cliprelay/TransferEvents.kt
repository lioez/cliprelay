package com.loez.cliprelay

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

internal data class TransferEvent(
    val id: String,
    val event: String,
    val ts: Long,
)

/** In-memory broadcast bus for directed relay `transfer_event` hints. */
internal object TransferEvents {
    private val _flow = MutableSharedFlow<TransferEvent>(extraBufferCapacity = 32)
    val flow: SharedFlow<TransferEvent> = _flow.asSharedFlow()

    fun emit(id: String, event: String, ts: Long = System.currentTimeMillis()) {
        _flow.tryEmit(TransferEvent(id = id, event = event, ts = ts))
    }
}
