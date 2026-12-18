package dev.hermeskotlin.core.voice

import dev.hermeskotlin.core.di.platformModule
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLiveCallsTest {
    @AfterTest fun tearDown() { stopKoin() }

    /** With native audio, a voice chat on an ElevenLabs profile gets the desktop's realtime call; without, none. */
    @Test fun theDesktopGraphMakesRealtimeCallsWhereItHasNativeAudio() {
        val calls = startKoin { modules(platformModule) }.koin.get<LiveCalls>()
        // Made, not connected: nothing opens a device or a socket until the session connects it.
        val call = calls.createRealtime()
        try {
            if (nativeDesktopAudio()) assertTrue(call is LinuxRealtimeCall, "got $call") else assertNull(call)
        } finally { call?.close() }
    }
}
