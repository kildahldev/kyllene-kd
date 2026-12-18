package dev.hermeskotlin.android.notify

import android.content.pm.ServiceInfo
import org.junit.Test
import kotlin.test.assertEquals

class VoiceCallTypesTest {
    @Test
    fun aVoiceChatIsAPhoneCallServiceOnlyOnAndroid14AndOnlyWithManageOwnCalls() {
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val call = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        assertEquals(0, voiceCallTypes(sdk = 29, manageOwnCalls = true))
        assertEquals(mic, voiceCallTypes(sdk = 30, manageOwnCalls = true))
        assertEquals(mic, voiceCallTypes(sdk = 33, manageOwnCalls = true))
        assertEquals(mic or call, voiceCallTypes(sdk = 34, manageOwnCalls = true))
        assertEquals(mic or call, voiceCallTypes(sdk = 36, manageOwnCalls = true))
        assertEquals(mic, voiceCallTypes(sdk = 36, manageOwnCalls = false))
    }
}
