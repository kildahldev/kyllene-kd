package dev.hermeskotlin.core.voice

import android.telecom.DisconnectCause
import androidx.core.telecom.CallEndpointCompat

/** How a live call ended, for the cause Telecom (and a car showing the call) is told. */
enum class LiveCallEnd {
    /** Hung up in Herald: End, "stop", the notification, or a car's button. */
    Local,
    /** The voice's side ended it (the vendor closed the call, or its time ran out). */
    Remote,
    /** It couldn't start, or the connection failed. */
    Failed,
}

/** [LiveCallEnd] from what the call saw: a failure wins over the other side closing it. */
internal fun liveCallEnd(failed: Boolean, remote: Boolean): LiveCallEnd = when {
    failed -> LiveCallEnd.Failed
    remote -> LiveCallEnd.Remote
    else -> LiveCallEnd.Local
}

/** The [DisconnectCause] code Telecom is given for [end]. */
internal fun disconnectCode(end: LiveCallEnd): Int = when (end) {
    LiveCallEnd.Local -> DisconnectCause.LOCAL
    LiveCallEnd.Remote -> DisconnectCause.REMOTE
    LiveCallEnd.Failed -> DisconnectCause.ERROR
}

/** What happened to a live call registered with Telecom: in the call itself, or in Telecom (a car's buttons, another call). */
internal sealed interface TelecomCallEvent {
    /** Telecom took the call; it shows as dialing until [Connected]. */
    data object Added : TelecomCallEvent

    /** Telecom wouldn't take the call (refused, timed out). */
    data object AddFailed : TelecomCallEvent

    /** The call is up: it connected to the voice. */
    data object Connected : TelecomCallEvent

    /** The call ended in Herald. */
    data class Ended(val how: LiveCallEnd) : TelecomCallEvent

    /** Telecom ended it: a car's or headset's hang-up button, or another call taking over. */
    data object TelecomDisconnected : TelecomCallEvent

    /** Telecom wants it on hold, for a phone call that came in. A live call doesn't hold: it ends. */
    data object TelecomHold : TelecomCallEvent

    /** Telecom's mute, set from a car, a watch or the system. */
    data class TelecomMuted(val muted: Boolean) : TelecomCallEvent
}

internal sealed interface TelecomCallAction {
    data object SetActive : TelecomCallAction

    data class Disconnect(val how: LiveCallEnd) : TelecomCallAction

    /** Telecom already ended the call: let its session go. */
    data object Release : TelecomCallAction

    /** Ends the call in Herald, as its End button does. */
    data object HangUp : TelecomCallAction

    /** Telecom didn't take the call: route its audio directly, as without Telecom. */
    data object RouteDirectly : TelecomCallAction

    data class Mute(val muted: Boolean) : TelecomCallAction
}

/**
 * A live call's life in Telecom, as a pure state machine: each [TelecomCallEvent] gives what to do. Events can come in
 * any order (the call can connect, or end, before Telecom has added it), and each action is given once.
 */
internal class TelecomCallState {
    private var added = false
    private var failed = false
    private var connected = false
    private var ended: LiveCallEnd? = null
    /** Telecom no longer has the call: it was disconnected, by either side. */
    private var gone = false
    private var hungUp = false
    private var muted = false

    fun on(event: TelecomCallEvent): List<TelecomCallAction> = when (event) {
        TelecomCallEvent.Added -> if (added || failed) emptyList() else {
            added = true
            val end = ended
            when {
                end != null -> {
                    gone = true
                    listOf(TelecomCallAction.Disconnect(end))
                }
                connected -> listOf(TelecomCallAction.SetActive)
                else -> emptyList()
            }
        }
        TelecomCallEvent.AddFailed -> if (added || failed) emptyList() else {
            failed = true
            if (ended == null) listOf(TelecomCallAction.RouteDirectly) else emptyList()
        }
        TelecomCallEvent.Connected -> if (connected || ended != null) emptyList() else {
            connected = true
            if (added && !gone) listOf(TelecomCallAction.SetActive) else emptyList()
        }
        is TelecomCallEvent.Ended -> if (ended != null) emptyList() else {
            ended = event.how
            when {
                added && !gone -> {
                    gone = true
                    listOf(TelecomCallAction.Disconnect(event.how))
                }
                added -> listOf(TelecomCallAction.Release)
                else -> emptyList()
            }
        }
        TelecomCallEvent.TelecomDisconnected -> if (!added || gone) emptyList() else {
            gone = true
            hangUp()
        }
        TelecomCallEvent.TelecomHold -> if (!added || gone) emptyList() else hangUp()
        is TelecomCallEvent.TelecomMuted -> if (!added || gone || event.muted == muted) emptyList() else {
            muted = event.muted
            listOf(TelecomCallAction.Mute(event.muted))
        }
    }

    private fun hangUp(): List<TelecomCallAction> = if (hungUp || ended != null) emptyList() else {
        hungUp = true
        listOf(TelecomCallAction.HangUp)
    }
}

/** The Audio output kind of a Telecom endpoint type ([CallEndpointCompat.type]). */
internal fun telecomRouteKind(type: Int): LiveAudioRouteKind = when (type) {
    CallEndpointCompat.TYPE_EARPIECE -> LiveAudioRouteKind.Earpiece
    CallEndpointCompat.TYPE_SPEAKER -> LiveAudioRouteKind.Speaker
    CallEndpointCompat.TYPE_BLUETOOTH -> LiveAudioRouteKind.Bluetooth
    CallEndpointCompat.TYPE_WIRED_HEADSET -> LiveAudioRouteKind.Headset
    else -> LiveAudioRouteKind.Other
}

/**
 * Where a call starts, by index in [kinds]: a car or headset over Bluetooth, else a wired one, else the speaker, as
 * without Telecom. The earpiece only when it's all there is (null: leave Telecom's choice).
 */
internal fun startingRoute(kinds: List<LiveAudioRouteKind>): Int? =
    STARTING_ORDER.firstNotNullOfOrNull { kind -> kinds.indexOf(kind).takeIf { it >= 0 } }

private val STARTING_ORDER = listOf(LiveAudioRouteKind.Bluetooth, LiveAudioRouteKind.Headset, LiveAudioRouteKind.Speaker)

/** Small stable ids for Telecom's endpoints (UUIDs), as Audio output's routes have: the same endpoint keeps its id. */
internal class RouteIds {
    private val ids = HashMap<Any, Int>()

    @Synchronized
    fun of(key: Any): Int = ids.getOrPut(key) { ids.size + 1 }

    @Synchronized
    fun find(id: Int): Any? = ids.entries.firstOrNull { it.value == id }?.key
}
