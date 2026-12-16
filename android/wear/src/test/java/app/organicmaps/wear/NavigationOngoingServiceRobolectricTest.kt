package app.organicmaps.wear

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.wear.ongoing.OngoingActivity
import app.organicmaps.wear.protocol.WearNavigationData
import app.organicmaps.wear.protocol.WearNavigationMode
import app.organicmaps.wear.protocol.gms.WearNavigationDataMapCodec
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataMapRequest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.any
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [35])
class NavigationOngoingServiceRobolectricTest {
    private lateinit var dataClient: DataClient
    private lateinit var messageClient: MessageClient
    private lateinit var capabilityClient: CapabilityClient
    private lateinit var activeOwner: ActiveWearUiCapabilityOwner
    private var publishedMode: WearNavigationMode? = WearNavigationMode.NAVIGATION
    private var heldStateRead: TaskCompletionSource<DataItemBuffer>? = null
    private var phoneReachable = true
    private lateinit var phone: Node
    private val mainLooper get() = shadowOf(Looper.getMainLooper())
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        dataClient = mock(DataClient::class.java)
        messageClient = mock(MessageClient::class.java)
        capabilityClient = mock(CapabilityClient::class.java)
        stubClientTasks()
        activeOwner = ActiveWearUiCapabilityRegistry.create(capabilityClient)
    }

    private fun startService(): ServiceController<NavigationOngoingService> = Robolectric
        .buildService(NavigationOngoingService::class.java)
        .apply {
            get().dataClientFactory = { dataClient }
            get().capabilityClientFactory = { capabilityClient }
        }
        .create()
        .startCommand(0, 1)

    @Test
    fun runsInForegroundWithOngoingActivity() {
        val controller = startService()
        mainLooper.idle()

        val service = shadowOf(controller.get())
        assertNotNull(service.lastForegroundNotification)
        assertEquals(context.getString(R.string.wear_navigation_active_message), ongoingStatus())
        val openIntent = shadowOf(service.lastForegroundNotification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, openIntent.component?.className)
        assertTrue(openIntent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertFalse(service.isStoppedBySelf)

        controller.destroy()
        mainLooper.idle()
        verify(dataClient).removeListener(controller.get())
        verify(capabilityClient).removeListener(controller.get(), WearNavigationData.CAPABILITY_PHONE_APP)
    }

    @Test
    fun pausedScreenStopsDetailsWhileServiceRuns() {
        val activity =
            Robolectric
                .buildActivity(MainActivity::class.java)
                .apply {
                    get().wearClientsFactory = {
                        WearClients(dataClient, messageClient, capabilityClient, activeOwner)
                    }
                }.setup()
        val service = startService()
        mainLooper.idle()
        verify(capabilityClient).addLocalCapability(WearNavigationData.CAPABILITY_ACTIVE_WATCH_UI)

        // The phone sends details only to an advertised watch, so nothing is sent while the screen is off.
        activity.pause().stop()
        mainLooper.idle()
        verify(capabilityClient).removeLocalCapability(WearNavigationData.CAPABILITY_ACTIVE_WATCH_UI)
        assertFalse(shadowOf(service.get()).isStoppedBySelf)

        service.destroy()
        activity.destroy()
    }

    @Test
    fun stopsWhenPhoneEndsNavigation() {
        val controller = startService()
        mainLooper.idle()
        assertFalse(shadowOf(controller.get()).isStoppedBySelf)

        publishedMode = WearNavigationMode.NORMAL
        controller.get().onDataChanged(changedState())
        mainLooper.idle()

        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun stopsWhenNavigationEndedBeforeStartWasDelivered() {
        publishedMode = null
        val controller = startService()
        mainLooper.idle()

        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun failedStateReadDoesNotStopService() {
        val failedRead = TaskCompletionSource<DataItemBuffer>()
        heldStateRead = failedRead
        val controller = startService()

        // A failed read says nothing about navigation, so it must not end it.
        failedRead.setException(RuntimeException("Data Layer unavailable"))
        mainLooper.idle()

        assertFalse(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun registrationsCompletedAfterDestroyRemoveListeners() {
        val dataRegistration = TaskCompletionSource<Void>()
        val phoneRegistration = TaskCompletionSource<Void>()
        `when`(
            dataClient.addListener(
                any(DataClient.OnDataChangedListener::class.java),
                any(Uri::class.java),
                eq(DataClient.FILTER_LITERAL),
            ),
        ).thenReturn(dataRegistration.task)
        `when`(
            capabilityClient.addListener(
                any(CapabilityClient.OnCapabilityChangedListener::class.java),
                eq(WearNavigationData.CAPABILITY_PHONE_APP),
            ),
        ).thenReturn(phoneRegistration.task)
        val controller = startService()
        mainLooper.idle()
        controller.destroy()

        dataRegistration.setResult(null)
        phoneRegistration.setResult(null)
        mainLooper.idle()

        // The removal in onDestroy() may run before the registration completes, so it is repeated.
        verify(dataClient, times(2)).removeListener(controller.get())
        verify(capabilityClient, times(2)).removeListener(controller.get(), WearNavigationData.CAPABILITY_PHONE_APP)
        // Only the start reads the state and checks the phone; the late registrations do not.
        verify(dataClient).getDataItems(any(Uri::class.java), eq(DataClient.FILTER_LITERAL))
        verify(capabilityClient).getCapability(
            WearNavigationData.CAPABILITY_PHONE_APP,
            CapabilityClient.FILTER_REACHABLE,
        )
    }

    @Test
    fun staleReadCannotStopNewerStart() {
        val controller = startService()
        mainLooper.idle()

        val staleRead = TaskCompletionSource<DataItemBuffer>()
        heldStateRead = staleRead
        controller.get().onDataChanged(changedState())
        controller.startCommand(0, 2)
        mainLooper.idle()

        publishedMode = WearNavigationMode.NORMAL
        staleRead.setResult(publishedState())
        mainLooper.idle()

        // Android ignores stopSelf() with an older start id.
        assertEquals(1, shadowOf(controller.get()).stopSelfId)
        controller.destroy()
    }

    @Test
    fun stopsWhenPhoneIsUnreachableFromStart() {
        phoneReachable = false
        val controller = startService()
        mainLooper.idleFor(59, TimeUnit.SECONDS)
        assertFalse(shadowOf(controller.get()).isStoppedBySelf)

        mainLooper.idleFor(1, TimeUnit.SECONDS)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun shortPhoneLossKeepsServiceButLongLossStopsIt() {
        val controller = startService()
        mainLooper.idle()

        setPhoneReachable(controller.get(), false)
        mainLooper.idleFor(30, TimeUnit.SECONDS)
        setPhoneReachable(controller.get(), true)
        mainLooper.idleFor(60, TimeUnit.SECONDS)
        assertFalse(shadowOf(controller.get()).isStoppedBySelf)

        setPhoneReachable(controller.get(), false)
        mainLooper.idleFor(60, TimeUnit.SECONDS)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun startFromScreenRestartsPhoneLossCheck() {
        val controller = startService()
        mainLooper.idle()

        setPhoneReachable(controller.get(), false)
        mainLooper.idleFor(59, TimeUnit.SECONDS)
        // The screen saw the phone again before the service received the capability change.
        phoneReachable = true
        controller.startCommand(0, 2)
        mainLooper.idleFor(60, TimeUnit.SECONDS)
        assertFalse(shadowOf(controller.get()).isStoppedBySelf)

        // The phone is lost again before the next start is delivered: the start's own check notices it.
        phoneReachable = false
        controller.startCommand(0, 3)
        mainLooper.idleFor(59, TimeUnit.SECONDS)
        assertFalse(shadowOf(controller.get()).isStoppedBySelf)
        mainLooper.idleFor(1, TimeUnit.SECONDS)
        assertEquals(3, shadowOf(controller.get()).stopSelfId)
        controller.destroy()
    }

    private fun setPhoneReachable(service: NavigationOngoingService, reachable: Boolean) {
        phoneReachable = reachable
        service.onCapabilityChanged(phoneCapability())
        mainLooper.idle()
    }

    private fun phoneCapability(): CapabilityInfo {
        val capability = mock(CapabilityInfo::class.java)
        `when`(capability.name).thenReturn(WearNavigationData.CAPABILITY_PHONE_APP)
        `when`(capability.nodes).thenReturn(if (phoneReachable) setOf(phone) else emptySet())
        return capability
    }

    private fun ongoingStatus(): String {
        val ongoingActivity = OngoingActivity.recoverOngoingActivity(context)
        assertNotNull(ongoingActivity)
        return ongoingActivity!!.status!!.getText(context, 0L).toString()
    }

    private fun stubClientTasks() {
        phone = mock(Node::class.java)
        `when`(phone.id).thenReturn("phone-id")
        `when`(phone.isNearby).thenReturn(true)
        val successful = TaskCompletionSource<Void>().apply { setResult(null) }.task
        `when`(messageClient.addListener(any(MessageClient.OnMessageReceivedListener::class.java)))
            .thenReturn(successful)
        `when`(messageClient.removeListener(any(MessageClient.OnMessageReceivedListener::class.java)))
            .thenReturn(Tasks.forResult(true))
        `when`(messageClient.sendMessage(any(), any(), any())).thenReturn(Tasks.forResult(0))
        `when`(
            dataClient.addListener(
                any(DataClient.OnDataChangedListener::class.java),
                any(Uri::class.java),
                eq(DataClient.FILTER_LITERAL),
            ),
        ).thenReturn(successful)
        `when`(dataClient.removeListener(any(DataClient.OnDataChangedListener::class.java)))
            .thenReturn(Tasks.forResult(true))
        `when`(dataClient.getDataItems(any(Uri::class.java), eq(DataClient.FILTER_LITERAL))).thenAnswer {
            nextStateRead()
        }
        `when`(
            capabilityClient.addListener(
                any(CapabilityClient.OnCapabilityChangedListener::class.java),
                eq(WearNavigationData.CAPABILITY_PHONE_APP),
            ),
        ).thenReturn(successful)
        `when`(
            capabilityClient.removeListener(
                any(CapabilityClient.OnCapabilityChangedListener::class.java),
                eq(WearNavigationData.CAPABILITY_PHONE_APP),
            ),
        ).thenReturn(Tasks.forResult(true))
        `when`(
            capabilityClient.getCapability(
                WearNavigationData.CAPABILITY_PHONE_APP,
                CapabilityClient.FILTER_REACHABLE,
            ),
        ).thenAnswer { Tasks.forResult(phoneCapability()) }
        `when`(capabilityClient.addLocalCapability(WearNavigationData.CAPABILITY_ACTIVE_WATCH_UI))
            .thenReturn(successful)
        `when`(capabilityClient.removeLocalCapability(WearNavigationData.CAPABILITY_ACTIVE_WATCH_UI))
            .thenReturn(successful)
    }

    private fun nextStateRead(): Task<DataItemBuffer> {
        val held = heldStateRead ?: return Tasks.forResult(publishedState())
        heldStateRead = null
        return held.task
    }

    private fun publishedState(): DataItemBuffer {
        val buffer = mock(DataItemBuffer::class.java)
        val mode = publishedMode
        if (mode == null) {
            `when`(buffer.count).thenReturn(0)
            return buffer
        }

        val request = PutDataMapRequest.create(WearNavigationData.PATH_NAVIGATION_STATE)
        WearNavigationDataMapCodec.encode(request.dataMap, mode)
        val dataItem = mock(DataItem::class.java)
        `when`(dataItem.uri).thenReturn(request.asPutDataRequest().uri)
        `when`(dataItem.data).thenReturn(request.asPutDataRequest().data)
        `when`(dataItem.assets).thenReturn(emptyMap())
        `when`(dataItem.freeze()).thenReturn(dataItem)
        `when`(buffer.count).thenReturn(1)
        `when`(buffer[0]).thenReturn(dataItem)
        return buffer
    }

    private fun changedState(): DataEventBuffer {
        val event = mock(DataEvent::class.java)
        `when`(event.type).thenReturn(DataEvent.TYPE_CHANGED)
        val events = mock(DataEventBuffer::class.java)
        `when`(events.iterator()).thenAnswer { mutableListOf(event).iterator() }
        return events
    }
}
