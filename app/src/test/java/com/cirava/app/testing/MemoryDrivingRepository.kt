package com.cirava.app.testing

import com.cirava.app.domain.driving.DeviceInteractionSource
import com.cirava.app.domain.driving.DrivingEvent
import com.cirava.app.domain.driving.DrivingRecord
import com.cirava.app.domain.driving.DrivingRepository
import com.cirava.app.domain.driving.DrivingStorageException
import com.cirava.app.domain.driving.DrivingStoreStatus
import com.cirava.app.domain.driving.InteractionKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** The driving repository contract in memory, for JVM tests of everything above it. */
class MemoryDrivingRepository : DrivingRepository {
    private val stored = MutableStateFlow(DrivingRecord.Empty)
    private val mutableStatus = MutableStateFlow<DrivingStoreStatus>(DrivingStoreStatus.Ready)
    override val status: StateFlow<DrivingStoreStatus> = mutableStatus.asStateFlow()
    override val record: Flow<DrivingRecord> = stored.asStateFlow()

    val appended = mutableListOf<DrivingEvent>()
    private val eventFlow = MutableSharedFlow<DrivingEvent>(extraBufferCapacity = 64)
    override val events: Flow<DrivingEvent> = eventFlow.asSharedFlow()

    var failNextWrites: Int = 0
    var writes: Int = 0

    fun setStatus(status: DrivingStoreStatus) { mutableStatus.value = status }

    override suspend fun get(): DrivingRecord = stored.value

    override suspend fun update(transform: (DrivingRecord) -> DrivingRecord) {
        if (mutableStatus.value != DrivingStoreStatus.Ready) throw DrivingStorageException()
        if (failNextWrites > 0) { failNextWrites -= 1; throw DrivingStorageException() }
        writes += 1
        stored.value = transform(stored.value)
    }

    override suspend fun appendEvent(event: DrivingEvent) {
        appended += event
        eventFlow.emit(event)
    }

    override suspend fun reset() {
        stored.value = DrivingRecord.Empty
        mutableStatus.value = DrivingStoreStatus.Ready
    }
}

/** A test-controlled interaction source: emits what the test sends, and counts collectors. */
class FakeInteractionSource : DeviceInteractionSource {
    private val flow = MutableSharedFlow<InteractionKind>(extraBufferCapacity = 16)
    var collectors = 0
        private set

    override fun interactions(): Flow<InteractionKind> = kotlinx.coroutines.flow.flow {
        collectors += 1
        try {
            flow.collect { emit(it) }
        } finally {
            collectors -= 1
        }
    }

    suspend fun emit(kind: InteractionKind) = flow.emit(kind)
}
