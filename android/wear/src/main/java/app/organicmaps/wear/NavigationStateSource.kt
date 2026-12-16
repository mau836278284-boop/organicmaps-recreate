package app.organicmaps.wear

import android.net.Uri
import android.util.Log
import app.organicmaps.wear.protocol.WearNavigationData
import app.organicmaps.wear.protocol.WearNavigationMode
import app.organicmaps.wear.protocol.gms.WearNavigationDataMapCodec
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataRequest

internal object NavigationStateSource {
    // State items of every node. Lazy keeps plain JVM tests of this object free of android.net.Uri.
    val NAVIGATION_STATE_URI: Uri by lazy { navigationStateUri("*") }

    private val TAG = NavigationStateSource::class.java.simpleName

    fun navigationStateUri(nodeId: String): Uri = Uri
        .Builder()
        .scheme(PutDataRequest.WEAR_URI_SCHEME)
        .authority(nodeId)
        .path(WearNavigationData.PATH_NAVIGATION_STATE)
        .build()

    fun selectCompanion(nodes: Collection<Node>): Node? =
        nodes.minWithOrNull(compareByDescending<Node> { it.isNearby }.thenBy { it.id })

    fun requiresRefresh(events: Iterable<DataEvent>): Boolean = events.any {
        it.type == DataEvent.TYPE_CHANGED || it.type == DataEvent.TYPE_DELETED
    }

    fun decodeMode(dataItem: DataItem): WearNavigationMode? = try {
        WearNavigationDataMapCodec.decode(DataMapItem.fromDataItem(dataItem).dataMap)
    } catch (exception: IllegalStateException) {
        Log.w(TAG, "Failed to decode Wear navigation state", exception)
        null
    }

    /** Releases [dataItems]. Navigation runs while any node publishes it. */
    fun isNavigating(dataItems: DataItemBuffer): Boolean = try {
        (0 until dataItems.count).any { decodeMode(dataItems[it]) == WearNavigationMode.NAVIGATION }
    } finally {
        dataItems.release()
    }
}
