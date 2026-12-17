package app.organicmaps.maplayer;

import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.MwmApplication;
import app.organicmaps.R;
import app.organicmaps.maplayer.overpass.OsmHiddenLayerDialog;
import app.organicmaps.maplayer.overpass.OsmHiddenLayerManager;
import app.organicmaps.sdk.bookmarks.data.BookmarkCategory;
import app.organicmaps.sdk.bookmarks.data.BookmarkManager;
import app.organicmaps.sdk.maplayer.Mode;
import app.organicmaps.sdk.util.SharedPropertiesUtils;
import app.organicmaps.util.ThemeSwitcher;
import app.organicmaps.util.Utils;
import app.organicmaps.util.bottomsheet.MenuBottomSheetFragment;
import app.organicmaps.widget.recycler.SpanningLinearLayoutManager;
import com.google.android.material.button.MaterialButton;
import java.util.ArrayList;
import java.util.List;

public class ToggleMapLayerFragment extends Fragment
{
  private static final String LAYERS_MENU_ID = "LAYERS_MENU_BOTTOM_SHEET";
  @Nullable
  private LayersAdapter mAdapter;
  private MapButtonsController mMapButtonsController;
  @Nullable
  private TextView mOsmHiddenStatus;
  @Nullable
  private MaterialButton mOsmHiddenFetchBtn;
  private final BookmarkManager.BookmarksLoadingListener mBookmarksListener =
      new BookmarkManager.BookmarksLoadingListener() {
        @Override
        public void onBookmarksFileImportSuccessful()
        {
          if (!isAdded())
            return;
          refreshLayerUi();
        }
      };

  @Nullable
  @Override
  public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                           @Nullable Bundle savedInstanceState)
  {
    View mRoot = inflater.inflate(R.layout.fragment_toggle_map_layer, container, false);

    mMapButtonsController =
        (MapButtonsController) requireActivity().getSupportFragmentManager().findFragmentById(R.id.map_buttons);
    MaterialButton mCloseButton = mRoot.findViewById(R.id.close_button);
    mCloseButton.setOnClickListener(view -> closeLayerBottomSheet());

    initRecycler(mRoot);
    initOsmHiddenPanel(mRoot);
    return mRoot;
  }

  @Override
  public void onStart()
  {
    super.onStart();
    BookmarkManager.INSTANCE.addLoadingListener(mBookmarksListener);
    refreshLayerUi();
  }

  @Override
  public void onStop()
  {
    BookmarkManager.INSTANCE.removeLoadingListener(mBookmarksListener);
    super.onStop();
  }

  private void initRecycler(@NonNull View root)
  {
    RecyclerView recycler = root.findViewById(R.id.recycler);
    RecyclerView.LayoutManager layoutManager =
        new SpanningLinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false);
    recycler.setLayoutManager(layoutManager);
    mAdapter = new LayersAdapter(getLayersItems());
    recycler.setAdapter(mAdapter);
    recycler.setNestedScrollingEnabled(false);
  }

  private List<LayerBottomSheetItem> getLayersItems()
  {
    List<Mode> availableLayers = LayersUtils.getAvailableLayers();
    List<LayerBottomSheetItem> items = new ArrayList<>();
    for (Mode layer : availableLayers)
    {
      items.add(LayerBottomSheetItem.create(requireContext(), layer, this::onItemClick));
    }
    return items;
  }

  private void initOsmHiddenPanel(@NonNull View root)
  {
    mOsmHiddenStatus = root.findViewById(R.id.osm_hidden_status);
    MaterialButton filtersBtn = root.findViewById(R.id.osm_hidden_filters_btn);
    mOsmHiddenFetchBtn = root.findViewById(R.id.osm_hidden_fetch_btn);

    if (filtersBtn != null)
      filtersBtn.setOnClickListener(v -> OsmHiddenLayerDialog.show(requireContext(), this::refreshLayerUi));

    if (mOsmHiddenFetchBtn != null)
      mOsmHiddenFetchBtn.setOnClickListener(v -> triggerOsmHiddenFetch());

    refreshOsmHiddenStatus();
  }

  private void triggerOsmHiddenFetch()
  {
    final Context appContext = requireContext().getApplicationContext();
    if (OsmHiddenLayerManager.isLoading())
    {
      Toast.makeText(appContext, R.string.osm_hidden_loading, Toast.LENGTH_SHORT).show();
      return;
    }
    if (mOsmHiddenFetchBtn != null)
      mOsmHiddenFetchBtn.setEnabled(false);
    if (mOsmHiddenStatus != null)
      mOsmHiddenStatus.setText(R.string.osm_hidden_loading);

    OsmHiddenLayerManager.fetchForCurrentViewport(appContext, result -> {
      String msg;
      if (result instanceof OsmHiddenLayerManager.FetchResult.Success s)
        msg = appContext.getString(R.string.osm_hidden_loaded_summary, s.getPointsCount(), s.getLinesCount());
      else if (result == OsmHiddenLayerManager.FetchResult.TooLargeArea.INSTANCE)
        msg = appContext.getString(R.string.osm_hidden_error_zoom_in);
      else if (result == OsmHiddenLayerManager.FetchResult.NoPresetsSelected.INSTANCE)
        msg = appContext.getString(R.string.osm_hidden_error_no_presets);
      else if (result == OsmHiddenLayerManager.FetchResult.EmptyResult.INSTANCE)
        msg = appContext.getString(R.string.osm_hidden_empty_result);
      else if (result instanceof OsmHiddenLayerManager.FetchResult.Error err)
        msg = appContext.getString(R.string.osm_hidden_error_network, err.getMessage());
      else
        msg = "";
      if (!msg.isEmpty())
        Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show();
      if (isAdded())
        refreshLayerUi();
      else if (mMapButtonsController != null)
        mMapButtonsController.updateLayerButton();
    });
  }

  private void refreshLayerUi()
  {
    if (mAdapter != null)
      mAdapter.notifyDataSetChanged();
    if (mMapButtonsController != null)
      mMapButtonsController.updateLayerButton();
    refreshOsmHiddenStatus();
  }

  private void refreshOsmHiddenStatus()
  {
    if (mOsmHiddenFetchBtn != null)
      mOsmHiddenFetchBtn.setEnabled(!OsmHiddenLayerManager.isLoading());
    if (mOsmHiddenStatus == null)
      return;
    if (OsmHiddenLayerManager.isLoading())
    {
      mOsmHiddenStatus.setText(R.string.osm_hidden_loading);
      return;
    }
    BookmarkCategory cat = OsmHiddenLayerManager.findCategory();
    if (cat != null)
    {
      int count = OsmHiddenLayerManager.getLastCount(requireContext());
      if (count <= 0)
        count = cat.size();
      mOsmHiddenStatus.setText(getString(R.string.osm_hidden_status_loaded, count));
    }
    else
    {
      mOsmHiddenStatus.setText(R.string.osm_hidden_status_empty);
    }
  }

  private void onItemClick(@NonNull View v, @NonNull LayerBottomSheetItem item)
  {
    Mode mode = item.getMode();
    Context context = v.getContext();
    SharedPropertiesUtils.setLayerMarkerShownForLayerMode(mode);
    if (mode == Mode.OSM_HIDDEN && !OsmHiddenLayerManager.isCategoryLoaded())
    {
      OsmHiddenLayerDialog.show(context, this::refreshLayerUi);
      return;
    }
    mode.setEnabled(context, !mode.isEnabled(context));
    // TODO: dirty hack :(
    if (mode == Mode.OUTDOORS || mode == Mode.STALKER)
      ThemeSwitcher.INSTANCE.synchronizeMapStyle(v.getContext(), true);
    refreshLayerUi();
    if (MwmApplication.from(context).getIsolinesManager().shouldShowNotification())
      Utils.showSnackbar(context, v.getRootView(), R.string.isolines_toast_zooms_1_10);
  }

  private void closeLayerBottomSheet()
  {
    MenuBottomSheetFragment bottomSheet =
        (MenuBottomSheetFragment) requireActivity().getSupportFragmentManager().findFragmentByTag(LAYERS_MENU_ID);
    if (bottomSheet != null)
      bottomSheet.dismiss();
  }
}
