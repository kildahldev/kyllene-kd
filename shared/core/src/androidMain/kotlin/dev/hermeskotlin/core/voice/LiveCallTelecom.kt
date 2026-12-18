package dev.hermeskotlin.core.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallEndpointCompat
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * A live call as a phone call to Android: registered with Telecom as a self-managed call, so a car or a headset over
 * Bluetooth takes it as one (hands-free call audio, the call on the car's display, its hang-up button). Without
 * Telecom (the permission missing, no Telecom on the device, registration refused) calls go on as before, routed
 * directly; that's logged once.
 */
class LiveCallTelecom(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Ends the live call the way its End button does; set by the app. Runs on the main thread. */
    @Volatile var hangUp: (() -> Unit)? = null

    /** Registered once, on the first call; null when calls go without Telecom. */
    private val manager: CallsManager? by lazy { register() }

    @SuppressLint("MissingPermission") // Checked first.
    private fun register(): CallsManager? {
        val pm = appContext.packageManager
        val telecom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.hasSystemFeature(PackageManager.FEATURE_TELECOM)
        } else {
            @Suppress("DEPRECATION")
            pm.hasSystemFeature(PackageManager.FEATURE_CONNECTION_SERVICE)
        }
        val why = when {
            !telecom -> "no Telecom on this device"
            appContext.checkSelfPermission(Manifest.permission.MANAGE_OWN_CALLS) != PackageManager.PERMISSION_GRANTED -> "no MANAGE_OWN_CALLS"
            else -> null
        }
        if (why != null) {
            Log.i(TAG, "Live calls go without Telecom: $why")
            return null
        }
        return try {
            CallsManager(appContext).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
        } catch (e: Exception) {
            Log.w(TAG, "Live calls go without Telecom: registration failed", e)
            null
        }
    }

    /** Adds a call for [owner] to Telecom; null when there's no Telecom, so the call routes its audio itself. */
    internal fun start(owner: TelecomCallOwner): TelecomLiveSession? {
        val manager = manager ?: return null
        return TelecomLiveSession(manager, scope, owner).also { it.start() }
    }

    /** [hangUp] on the main thread; false when the app set none. */
    internal fun postHangUp(): Boolean {
        val hangUp = hangUp ?: return false
        main.post(hangUp)
        return true
    }

    internal companion object {
        const val TAG = "LiveCallTelecom"
        const val DISPLAY_NAME = "Hermes"
        /** Not a number: a scheme of the app's own, so nothing takes it for one to dial back. */
        val ADDRESS: Uri = Uri.fromParts("herald", DISPLAY_NAME, null)
    }
}

/** What a [TelecomLiveSession] needs of the call it registered ([LiveCallRouting]). */
internal interface TelecomCallOwner {
    /** Telecom didn't take the call: its audio is routed directly, as without Telecom. */
    fun routeDirectly()

    /** Telecom has the call, and these are its audio routes. */
    fun telecomRoutes(routes: LiveAudioRoutes)

    /** Telecom's mute (a car's or watch's button); the microphone follows it. */
    fun telecomMuted(muted: Boolean)

    /** Telecom ended the call or wants it held: it ends in Herald. */
    fun hangUp()
}

/** One live call in Telecom, from added to disconnected: [TelecomCallState] says what to do, this does it. */
internal class TelecomLiveSession(
    private val manager: CallsManager,
    private val scope: CoroutineScope,
    private val owner: TelecomCallOwner,
) {
    private val state = TelecomCallState()
    private val ids = RouteIds()
    @Volatile private var control: CallControlScope? = null
    @Volatile private var job: Job? = null
    @Volatile private var endpoints: List<CallEndpointCompat> = emptyList()
    private var startPicked = false

    @SuppressLint("MissingPermission") // Only made once registration, which checks it, went through.
    fun start() {
        job = scope.launch {
            var added = false
            try {
                manager.addCall(
                    CallAttributesCompat(
                        LiveCallTelecom.DISPLAY_NAME,
                        LiveCallTelecom.ADDRESS,
                        CallAttributesCompat.DIRECTION_OUTGOING,
                        CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                        // No hold: a phone call coming in offers to end this one, and declining it carries on.
                        0,
                    ),
                    onAnswer = { },
                    onDisconnect = { on(TelecomCallEvent.TelecomDisconnected) },
                    onSetActive = { },
                    onSetInactive = { on(TelecomCallEvent.TelecomHold) },
                ) {
                    added = true
                    control = this
                    launch { isMuted.collect { on(TelecomCallEvent.TelecomMuted(it)) } }
                    launch {
                        combine(availableEndpoints, currentCallEndpoint) { available, current -> available to current }
                            .collect { (available, current) -> endpoints(available, current) }
                    }
                    on(TelecomCallEvent.Added)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!added) {
                    Log.w(LiveCallTelecom.TAG, "Telecom didn't take the live call; routing it directly", e)
                    on(TelecomCallEvent.AddFailed)
                } else {
                    Log.w(LiveCallTelecom.TAG, "Telecom call ended with an error", e)
                }
            }
        }
    }

    /** The call connected to the voice. */
    fun connected() = on(TelecomCallEvent.Connected)

    /** The call ended in Herald. */
    fun ended(how: LiveCallEnd) = on(TelecomCallEvent.Ended(how))

    /** Audio output's choice, through Telecom. */
    suspend fun select(id: Int): Boolean {
        val control = control ?: return false
        val endpoint = endpoints.firstOrNull { ids.of(it.identifier) == id } ?: return false
        return control.requestEndpointChange(endpoint) is CallControlResult.Success
    }

    private fun on(event: TelecomCallEvent) {
        val actions = synchronized(state) { state.on(event) }
        actions.forEach(::act)
    }

    private fun act(action: TelecomCallAction) {
        when (action) {
            TelecomCallAction.SetActive -> control?.let { control ->
                control.launch {
                    val result = control.setActive()
                    if (result is CallControlResult.Error) Log.w(LiveCallTelecom.TAG, "Telecom didn't make the call active: ${result.errorCode}")
                }
            }
            is TelecomCallAction.Disconnect -> {
                val control = control
                if (control == null) job?.cancel() else control.launch {
                    try {
                        control.disconnect(DisconnectCause(disconnectCode(action.how)))
                    } finally {
                        job?.cancel()
                    }
                }
            }
            TelecomCallAction.Release -> job?.cancel()
            TelecomCallAction.HangUp -> owner.hangUp()
            TelecomCallAction.RouteDirectly -> owner.routeDirectly()
            is TelecomCallAction.Mute -> owner.telecomMuted(action.muted)
        }
    }

    private fun endpoints(available: List<CallEndpointCompat>, current: CallEndpointCompat) {
        endpoints = available
        // Once, as the call starts: a car or headset when one is there, else the speaker, as without Telecom. Telecom
        // itself would start on the earpiece.
        if (!startPicked && available.isNotEmpty()) {
            startPicked = true
            val pick = startingRoute(available.map { telecomRouteKind(it.type) })?.let(available::get)
            if (pick != null && pick.identifier != current.identifier) control?.let { control ->
                control.launch { control.requestEndpointChange(pick) }
            }
        }
        owner.telecomRoutes(
            LiveAudioRoutes(
                routes = available.map { endpoint ->
                    val kind = telecomRouteKind(endpoint.type)
                    // Telecom names the phone's own routes in words of its own; only a device's name says more.
                    val name = endpoint.name.toString().trim().takeIf { kind == LiveAudioRouteKind.Bluetooth && it.isNotEmpty() }
                    LiveAudioRoute(ids.of(endpoint.identifier), kind, name)
                },
                selectedId = ids.of(current.identifier),
            ),
        )
    }
}
