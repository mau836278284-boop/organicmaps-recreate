package app.organicmaps.sdk;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.TypedArray;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ConfigurationHelper;
import app.organicmaps.sdk.display.DisplayType;
import app.organicmaps.sdk.util.log.Logger;
import java.lang.ref.WeakReference;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * TextureView displaying the process-wide native map so overlay Liquid Glass surfaces can sample,
 * blur, and refract live map frames via Android RenderNode / RenderEffect pipelines.
 */
public class MapView extends TextureView implements TextureView.SurfaceTextureListener
{
  private static final String TAG = MapView.class.getSimpleName();

  @NonNull
  private final Map mMap;
  @Nullable
  private Surface mSurface;
  private final CopyOnWriteArrayList<WeakReference<Runnable>> mFrameListeners = new CopyOnWriteArrayList<>();
  private final CopyOnWriteArrayList<WeakReference<Runnable>> mSurfaceListeners = new CopyOnWriteArrayList<>();

  public MapView(@NonNull Context context)
  {
    this(context, null, 0);
  }

  public MapView(@NonNull Context context, @Nullable AttributeSet attrs)
  {
    this(context, attrs, 0);
  }

  public MapView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr)
  {
    this(context, attrs, defStyleAttr, R.style.MapView);
  }

  public MapView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr, int defStyleRes)
  {
    super(context, attrs, defStyleAttr, defStyleRes);

    try (final TypedArray data =
             context.getTheme().obtainStyledAttributes(attrs, R.styleable.MapView, defStyleAttr, defStyleRes))
    {
      final int displayTypeOrdinal = data.getInt(R.styleable.MapView_display_type, DisplayType.Device.ordinal());
      final DisplayType displayType = DisplayType.values()[displayTypeOrdinal];
      mMap = new Map(displayType);
    }
    setOpaque(true);
    setSurfaceTextureListener(this);
  }

  public void addFrameUpdateListener(@NonNull Runnable listener)
  {
    for (WeakReference<Runnable> ref : mFrameListeners)
    {
      if (ref.get() == listener)
        return;
    }
    mFrameListeners.add(new WeakReference<>(listener));
  }

  public void removeFrameUpdateListener(@NonNull Runnable listener)
  {
    for (WeakReference<Runnable> ref : mFrameListeners)
    {
      Runnable current = ref.get();
      if (current == null || current == listener)
        mFrameListeners.remove(ref);
    }
  }

  public void addSurfaceLifecycleListener(@NonNull Runnable listener)
  {
    for (WeakReference<Runnable> ref : mSurfaceListeners)
    {
      if (ref.get() == listener)
        return;
    }
    mSurfaceListeners.add(new WeakReference<>(listener));
  }

  private void notifySurfaceListeners()
  {
    for (WeakReference<Runnable> ref : mSurfaceListeners)
    {
      Runnable listener = ref.get();
      if (listener != null)
        listener.run();
      else
        mSurfaceListeners.remove(ref);
    }
  }

  private void notifyFrameListeners()
  {
    for (WeakReference<Runnable> ref : mFrameListeners)
    {
      Runnable listener = ref.get();
      if (listener != null)
        listener.run();
      else
        mFrameListeners.remove(ref);
    }
  }

  @Override
  public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surfaceTexture, int width, int height)
  {
    Logger.d(TAG);
    if (mSurface != null)
      mSurface.release();
    mSurface = new Surface(surfaceTexture);
    final Rect frame = new Rect(0, 0, width, height);
    mMap.onSurfaceCreated(getContext(), mSurface, frame, ConfigurationHelper.getDensityDpi(getResources()));
    mMap.onSurfaceChanged(getContext(), mSurface, frame, true);
    notifySurfaceListeners();
    notifyFrameListeners();
  }

  @Override
  public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surfaceTexture, int width, int height)
  {
    Logger.d(TAG);
    if (mSurface == null)
      return;
    mMap.onSurfaceChanged(getContext(), mSurface, new Rect(0, 0, width, height), false);
    notifySurfaceListeners();
    notifyFrameListeners();
  }

  @Override
  public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surfaceTexture)
  {
    Logger.d(TAG);
    mMap.onSurfaceDestroyed(isHostActivityChangingConfigurations());
    if (mSurface != null)
    {
      mSurface.release();
      mSurface = null;
    }
    return true;
  }

  @Override
  public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surfaceTexture)
  {
    notifyFrameListeners();
  }

  /**
   * Forwards the view's touch events to the native gesture handler.
   */
  @Override
  public boolean onTouchEvent(@NonNull MotionEvent event)
  {
    int action = event.getActionMasked();
    int pointerIndex = event.getActionIndex();
    switch (action)
    {
    case MotionEvent.ACTION_POINTER_UP -> action = Map.NATIVE_ACTION_UP;
    case MotionEvent.ACTION_UP ->
    {
      action = Map.NATIVE_ACTION_UP;
      pointerIndex = 0;
    }
    case MotionEvent.ACTION_POINTER_DOWN -> action = Map.NATIVE_ACTION_DOWN;
    case MotionEvent.ACTION_DOWN ->
    {
      action = Map.NATIVE_ACTION_DOWN;
      pointerIndex = 0;
    }
    case MotionEvent.ACTION_MOVE ->
    {
      action = Map.NATIVE_ACTION_MOVE;
      pointerIndex = Map.INVALID_POINTER_MASK;
    }
    case MotionEvent.ACTION_CANCEL -> action = Map.NATIVE_ACTION_CANCEL;
    }
    Map.onTouch(action, event, pointerIndex);
    performClick();
    return true;
  }

  @Override
  public boolean performClick()
  {
    super.performClick();
    return false;
  }

  @NonNull
  Map getMap()
  {
    return mMap;
  }

  private boolean isHostActivityChangingConfigurations()
  {
    Activity activity = findActivity(getContext());
    return activity != null && activity.isChangingConfigurations();
  }

  private static Activity findActivity(Context context)
  {
    while (context instanceof ContextWrapper)
    {
      if (context instanceof Activity)
        return (Activity) context;
      context = ((ContextWrapper) context).getBaseContext();
    }
    return null;
  }
}
