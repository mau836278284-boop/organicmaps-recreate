#pragma once

#include "routing/absent_regions_finder.hpp"
#include "routing/checkpoints.hpp"
#include "routing/route.hpp"
#include "routing/router.hpp"
#include "routing/router_delegate.hpp"
#include "routing/routing_callbacks.hpp"

#include "base/thread.hpp"

#include <atomic>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <string>
#include <thread>
#include <vector>

namespace routing
{

/// Dispatches a route calculation on a worker thread
class AsyncRouter final
{
public:
  /// AsyncRouter is a wrapper class to run routing routines in the different thread
  AsyncRouter(PointCheckCallback const & pointCheckCallback);
  ~AsyncRouter();

  /// Sets a synchronous router, current route calculation will be cancelled
  /// @param router pointer to a router implementation
  /// @param finder pointer to a router for generated absent wmwms.
  void SetRouter(std::unique_ptr<IRouter> && router, std::unique_ptr<AbsentRegionsFinder> && finder);

  /// Call on the same thread as SetRouter(). Safe during route calculation.
  bool IsTrafficSensitive() const { return m_router && m_router->IsTrafficSensitive(); }

  /// Main method to calculate new route from startPt to finalPt with start direction
  /// Processed result will be passed to callback. Callback will be called at the GUI thread.
  ///
  /// @param checkpoints start, finish and intermadiate points
  /// @param direction start direction for routers with high cost of the turnarounds
  /// @param adjustToPrevRoute adjust route to the previous one if possible
  /// @param needAlternatives compute alternative routes; false while navigating, they aren't drawn
  /// @param readyCallback function to return routing result
  /// @param progressCallback function to update the router progress
  /// @param timeoutSec timeout to cancel routing. 0 is infinity.
  /// @param routingOptions avoidance options for this request. If unset, IndexRouter loads the saved settings.
  // @TODO(bykoianko) Gather |readyCallback|, |needMoreMapsCallback| and |removeRouteCallback|
  // to one delegate. No need to add |progressCallback| to the delegate.
  void CalculateRoute(Checkpoints const & checkpoints, m2::PointD const & direction, bool adjustToPrevRoute,
                      bool needAlternatives, ReadyCallbackOwnership const & readyCallback,
                      NeedMoreMapsCallback const & needMoreMapsCallback,
                      RemoveRouteCallback const & removeRouteCallback, ProgressCallback const & progressCallback,
                      uint32_t timeoutSec = RouterDelegate::kNoTimeout,
                      std::optional<RoutingOptions> routingOptions = std::nullopt,
                      AlternativeReadyCallback const & altReadyCallback = nullptr);

  void SetGuidesTracks(GuidesTracks && guides);
  /// Interrupt routing and clear buffers
  void ClearState();
  /// Forward to the underlying IRouter. See IRouter::SwapAltRouteToActive.
  /// Refuses pending/running calculations and result IDs that do not match the cached adjustment state.
  bool SwapAltRouteToActive(uint64_t routesId);
  void ResetAdjustCache();

  bool FindClosestProjectionToRoad(m2::PointD const & point, m2::PointD const & direction, double radius,
                                   EdgeProj & proj);

private:
  /// Worker thread function
  void ThreadFunc();

  /// This function is called in worker thread
  void CalculateRoute();
  void ResetDelegate();
  static void LogCode(RouterResultCode code, double const elapsedSec);

  /// Blocks callbacks when routing has been cancelled
  class RouterDelegateProxy : public std::enable_shared_from_this<RouterDelegateProxy>
  {
  public:
    RouterDelegateProxy(ReadyCallbackOwnership const & onReady, AlternativeReadyCallback const & onAltReady,
                        NeedMoreMapsCallback const & onNeedMoreMaps, RemoveRouteCallback const & onRemoveRoute,
                        PointCheckCallback const & onPointCheck, ProgressCallback const & onProgress,
                        uint32_t timeoutSec, std::optional<RoutingOptions> routingOptions);

    void OnReady(std::shared_ptr<RoutesResult> result, RouterResultCode resultCode);
    void OnAlternativeReady(uint64_t routeId, std::shared_ptr<RouteBase> altRoute);
    void OnNeedMoreMaps(uint64_t routeId, std::set<std::string> const & absentCounties);
    void OnRemoveRoute(RouterResultCode resultCode);
    void Cancel();
    bool IsCancelled();

    RouterDelegate const & GetDelegate() const { return m_delegate; }

  private:
    void OnProgress(float progress);
    void OnPointCheck(ms::LatLon const & pt);

    std::mutex m_guard;
    ReadyCallbackOwnership const m_onReadyOwnership;
    AlternativeReadyCallback const m_onAltReady;
    // |m_onNeedMoreMaps| may be called after |m_onReadyOwnership| if
    // - it's possible to build route only if to load some maps
    // - there's a faster route, but it's necessary to load some more maps to build it
    NeedMoreMapsCallback const m_onNeedMoreMaps;
    RemoveRouteCallback const m_onRemoveRoute;
    PointCheckCallback const m_onPointCheck;
    ProgressCallback const m_onProgress;
    RouterDelegate m_delegate;
  };

  struct AlternativeBatch
  {
    base::Cancellable m_cancellable;
    std::mutex m_mutex;
    std::vector<RouteBase> m_accepted;
    std::vector<uint64_t> m_acceptedFeatureKeys;
    size_t m_stdAccepted = 0;
    size_t m_deepAccepted = 0;
    std::vector<std::shared_ptr<RouterDelegate>> m_workerDelegates;
    std::vector<std::thread> m_workers;
  };

  void CancelAltBatchesLocked(std::vector<std::shared_ptr<AlternativeBatch>> & toJoin);
  static void JoinAltBatches(std::vector<std::shared_ptr<AlternativeBatch>> & batches);
  void StartAlternativeBatch(uint64_t routeId, Checkpoints const & checkpoints, m2::PointD const & startDirection,
                             GuidesTracks const & guides, std::optional<RoutingOptions> const & routingOptions,
                             std::shared_ptr<IRouter> const & router, RouteBase const & mainRoute,
                             std::shared_ptr<RouterDelegateProxy> const & delegateProxy);

private:
  std::mutex m_guard;

  /// Thread which executes routing calculation
  threads::SimpleThread m_thread;
  std::condition_variable m_threadCondVar;
  bool m_threadExit;
  bool m_hasRequest;

  /// Current request parameters
  bool m_clearState = false;
  Checkpoints m_checkpoints;
  GuidesTracks m_guides;

  m2::PointD m_startDirection = m2::PointD::Zero();
  bool m_adjustToPrevRoute = false;
  bool m_needAlternatives = true;
  /// True while the routing thread has exclusive ownership of the router for a calculation request.
  bool m_isCalculating = false;
  /// Id of the valid result represented by the router's adjustment caches. Requests and state
  /// clearing invalidate it immediately; only successful completion can publish a nonzero id.
  uint64_t m_cachedRoutesId = 0;
  std::shared_ptr<RouterDelegateProxy> m_delegateProxy;
  std::shared_ptr<AbsentRegionsFinder> m_absentRegionsFinder;
  std::shared_ptr<IRouter> m_router;
  std::shared_ptr<AlternativeBatch> m_altBatch;
  std::vector<std::shared_ptr<AlternativeBatch>> m_retiredBatches;

  PointCheckCallback const m_pointCheckCallback;
  uint64_t m_routeCounter = 0;
};
}  // namespace routing
