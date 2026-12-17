package app.organicmaps.maplayer.overpass

import android.content.Context
import android.widget.Toast
import app.organicmaps.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Configures Overpass hidden-layer presets and triggers viewport download / layer cleanup.
 */
object OsmHiddenLayerDialog {

    @JvmStatic
    @JvmOverloads
    fun show(
        context: Context,
        onStateChanged: Runnable? = null,
    ) {
        val appContext = context.applicationContext
        val presets = OsmHiddenLayerManager.Preset.entries
        val labels = Array(presets.size) { idx -> context.getString(presets[idx].titleRes) }
        val checked = BooleanArray(presets.size) { idx ->
            OsmHiddenLayerManager.isPresetEnabled(context, presets[idx])
        }

        val count = OsmHiddenLayerManager.getLastCount(context)
        val hasLoaded = OsmHiddenLayerManager.isCategoryLoaded()
        val title = if (hasLoaded && count > 0) {
            context.getString(R.string.osm_hidden_dialog_title_count, count)
        } else {
            context.getString(R.string.osm_hidden_dialog_title)
        }

        val builder = MaterialAlertDialogBuilder(context, R.style.MwmTheme_AlertDialog)
            .setTitle(title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
                OsmHiddenLayerManager.setPresetEnabled(appContext, presets[which], isChecked)
            }
            .setPositiveButton(R.string.osm_hidden_btn_load) { _, _ ->
                if (OsmHiddenLayerManager.isLoading()) {
                    Toast.makeText(appContext, R.string.osm_hidden_loading, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(appContext, R.string.osm_hidden_loading, Toast.LENGTH_SHORT).show()
                OsmHiddenLayerManager.fetchForCurrentViewport(appContext) { result ->
                    val message = when (result) {
                        is OsmHiddenLayerManager.FetchResult.Success ->
                            appContext.getString(
                                R.string.osm_hidden_loaded_summary,
                                result.pointsCount,
                                result.linesCount,
                            )
                        OsmHiddenLayerManager.FetchResult.TooLargeArea ->
                            appContext.getString(R.string.osm_hidden_error_zoom_in)
                        OsmHiddenLayerManager.FetchResult.NoPresetsSelected ->
                            appContext.getString(R.string.osm_hidden_error_no_presets)
                        OsmHiddenLayerManager.FetchResult.EmptyResult ->
                            appContext.getString(R.string.osm_hidden_empty_result)
                        is OsmHiddenLayerManager.FetchResult.Error ->
                            appContext.getString(R.string.osm_hidden_error_network, result.message)
                    }
                    Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                    onStateChanged?.run()
                }
            }
            .setNeutralButton(R.string.cancel, null)

        if (hasLoaded) {
            builder.setNegativeButton(R.string.osm_hidden_btn_clear) { _, _ ->
                OsmHiddenLayerManager.clearLayer(appContext)
                Toast.makeText(appContext, R.string.osm_hidden_cleared, Toast.LENGTH_SHORT).show()
                onStateChanged?.run()
            }
        }

        builder.show()
    }
}
