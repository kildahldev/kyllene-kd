package dev.hermeskotlin.core.voice

import android.telecom.DisconnectCause
import androidx.core.telecom.CallEndpointCompat
import dev.hermeskotlin.core.voice.TelecomCallAction.Disconnect
import dev.hermeskotlin.core.voice.TelecomCallAction.HangUp
import dev.hermeskotlin.core.voice.TelecomCallAction.Mute
import dev.hermeskotlin.core.voice.TelecomCallAction.Release
import dev.hermeskotlin.core.voice.TelecomCallAction.RouteDirectly
import dev.hermeskotlin.core.voice.TelecomCallAction.SetActive
import dev.hermeskotlin.core.voice.TelecomCallEvent.AddFailed
import dev.hermeskotlin.core.voice.TelecomCallEvent.Added
import dev.hermeskotlin.core.voice.TelecomCallEvent.Connected
import dev.hermeskotlin.core.voice.TelecomCallEvent.Ended
import dev.hermeskotlin.core.voice.TelecomCallEvent.TelecomDisconnected
import dev.hermeskotlin.core.voice.TelecomCallEvent.TelecomHold
import dev.hermeskotlin.core.voice.TelecomCallEvent.TelecomMuted
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TelecomCallStateTest {
    private fun run(vararg events: TelecomCallEvent): List<List<TelecomCallAction>> {
        val state = TelecomCallState()
        return events.map(state::on)
    }

    @Test
    fun aCallGoesActiveWhenItConnectsAndDisconnectsWhenHungUpInHerald() {
        assertEquals(
            listOf(emptyList(), listOf(SetActive), listOf(Disconnect(LiveCallEnd.Local))),
            run(Added, Connected, Ended(LiveCallEnd.Local)),
        )
    }

    @Test
    fun aCallThatConnectsBeforeTelecomAddedItGoesActiveOnceAdded() {
        assertEquals(listOf(emptyList(), listOf(SetActive)), run(Connected, Added))
    }

    @Test
    fun aCallThatEndsBeforeTelecomAddedItIsDisconnectedOnceAdded() {
        assertEquals(
            listOf(emptyList(), listOf(Disconnect(LiveCallEnd.Failed)), emptyList()),
            run(Ended(LiveCallEnd.Failed), Added, Connected),
        )
    }

    @Test
    fun theCarsHangUpEndsTheCallInHeraldOnceAndTelecomIsNotToldAgain() {
        assertEquals(
            listOf(emptyList(), listOf(SetActive), listOf(HangUp), emptyList(), listOf(Release)),
            run(Added, Connected, TelecomDisconnected, TelecomDisconnected, Ended(LiveCallEnd.Local)),
        )
    }

    @Test
    fun holdingForAPhoneCallEndsTheLiveCall() {
        assertEquals(
            listOf(emptyList(), listOf(SetActive), listOf(HangUp), emptyList(), listOf(Disconnect(LiveCallEnd.Local))),
            run(Added, Connected, TelecomHold, TelecomHold, Ended(LiveCallEnd.Local)),
        )
    }

    @Test
    fun telecomEndingACallThatAlreadyEndedDoesNothing() {
        assertEquals(
            listOf(emptyList(), listOf(Disconnect(LiveCallEnd.Remote)), emptyList(), emptyList()),
            run(Added, Ended(LiveCallEnd.Remote), TelecomDisconnected, TelecomHold),
        )
    }

    @Test
    fun aCallTelecomRefusedIsRoutedDirectlyAndNeverToldToTelecom() {
        assertEquals(
            listOf(listOf(RouteDirectly), emptyList(), emptyList(), emptyList(), emptyList()),
            run(AddFailed, Connected, TelecomDisconnected, TelecomMuted(true), Ended(LiveCallEnd.Local)),
        )
    }

    @Test
    fun aRefusalAfterTheCallEndedRoutesNothing() {
        assertEquals(listOf(emptyList(), emptyList()), run(Ended(LiveCallEnd.Local), AddFailed))
    }

    @Test
    fun telecomsMuteReachesTheCallOnlyWhenItChanges() {
        assertEquals(
            listOf(emptyList(), emptyList(), listOf(Mute(true)), emptyList(), listOf(Mute(false))),
            run(Added, TelecomMuted(false), TelecomMuted(true), TelecomMuted(true), TelecomMuted(false)),
        )
    }

    @Test
    fun theCauseTelecomIsGivenSaysWhoEndedIt() {
        assertEquals(LiveCallEnd.Local, liveCallEnd(failed = false, remote = false))
        assertEquals(LiveCallEnd.Remote, liveCallEnd(failed = false, remote = true))
        assertEquals(LiveCallEnd.Failed, liveCallEnd(failed = true, remote = true))
        assertEquals(DisconnectCause.LOCAL, disconnectCode(LiveCallEnd.Local))
        assertEquals(DisconnectCause.REMOTE, disconnectCode(LiveCallEnd.Remote))
        assertEquals(DisconnectCause.ERROR, disconnectCode(LiveCallEnd.Failed))
    }

    @Test
    fun telecomEndpointsMapToAudioOutputKinds() {
        assertEquals(LiveAudioRouteKind.Earpiece, telecomRouteKind(CallEndpointCompat.TYPE_EARPIECE))
        assertEquals(LiveAudioRouteKind.Speaker, telecomRouteKind(CallEndpointCompat.TYPE_SPEAKER))
        assertEquals(LiveAudioRouteKind.Bluetooth, telecomRouteKind(CallEndpointCompat.TYPE_BLUETOOTH))
        assertEquals(LiveAudioRouteKind.Headset, telecomRouteKind(CallEndpointCompat.TYPE_WIRED_HEADSET))
        assertEquals(LiveAudioRouteKind.Other, telecomRouteKind(CallEndpointCompat.TYPE_STREAMING))
        assertEquals(LiveAudioRouteKind.Other, telecomRouteKind(CallEndpointCompat.TYPE_UNKNOWN))
    }

    @Test
    fun aCallStartsOnTheCarOrHeadsetElseTheSpeakerNeverTheEarpiece() {
        val (earpiece, speaker, bluetooth, headset) = listOf(
            LiveAudioRouteKind.Earpiece, LiveAudioRouteKind.Speaker, LiveAudioRouteKind.Bluetooth, LiveAudioRouteKind.Headset,
        )
        assertEquals(2, startingRoute(listOf(earpiece, speaker, bluetooth)))
        assertEquals(2, startingRoute(listOf(speaker, headset, bluetooth)))
        assertEquals(1, startingRoute(listOf(speaker, headset)))
        assertEquals(1, startingRoute(listOf(earpiece, speaker)))
        assertNull(startingRoute(listOf(earpiece)))
        assertNull(startingRoute(emptyList()))
    }

    @Test
    fun anEndpointKeepsItsRouteIdAndIdsAreFoundAgain() {
        val ids = RouteIds()
        val car = "car-uuid"
        val speaker = "speaker-uuid"
        val carId = ids.of(car)
        val speakerId = ids.of(speaker)
        assertTrue(carId != speakerId)
        assertEquals(carId, ids.of(car))
        assertEquals(speaker, ids.find(speakerId))
        assertNull(ids.find(99))
    }
}
