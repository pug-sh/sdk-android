package sh.pug.android.internal.logging

import android.util.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
class LogcatLoggerTest {
    @Test
    fun `info goes to Logcat at the info level`() {
        LogcatLogger.info("caught up")

        assertEquals(Log.INFO, ShadowLog.getLogsForTag(LOG_TAG).single { it.msg == "caught up" }.type)
    }
}
