package app.stepwise.data

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** Time source that can be replaced in tests. */
interface AppClock {
    fun nowMs(): Long
    fun zone(): ZoneId
    fun today(): LocalDate = Instant.ofEpochMilli(nowMs()).atZone(zone()).toLocalDate()
}

@Singleton
class SystemAppClock @Inject constructor() : AppClock {
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun zone(): ZoneId = ZoneId.systemDefault()
}
