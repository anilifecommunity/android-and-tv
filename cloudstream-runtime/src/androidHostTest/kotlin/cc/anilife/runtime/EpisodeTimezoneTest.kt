package cc.anilife.runtime

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.newEpisode
import java.util.TimeZone
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodeTimezoneTest {
    @Test
    fun localTimesFollowDstAndExplicitOffsetsStayAbsolute() {
        val previous = TimeZone.getDefault()
        val api = object : MainAPI() {}
        try {
            for ((zone, expected) in listOf(
                "Europe/London" to "2026-05-17T09:30:00Z",
                "America/New_York" to "2026-05-17T14:30:00Z",
                "Asia/Kolkata" to "2026-05-17T05:00:00Z",
            )) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val local = api.newEpisode("")
                local.addDate("17/05/2026 10:30", "dd/MM/yyyy HH:mm")
                assertEquals(zone, Instant.parse(expected).toEpochMilliseconds(), local.date)
                val absolute = api.newEpisode("")
                absolute.addDate("17/05/2026 10:30+02:00", "dd/MM/yyyy HH:mmXXX")
                assertEquals(zone, Instant.parse("2026-05-17T08:30:00Z").toEpochMilliseconds(), absolute.date)
            }
        } finally {
            TimeZone.setDefault(previous)
        }
    }
}
