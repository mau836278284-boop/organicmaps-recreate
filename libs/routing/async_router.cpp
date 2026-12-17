#include "routing/async_router.hpp"

#include "platform/platform.hpp"
#include "platform/settings.hpp"

#include "geometry/mercator.hpp"

#include "base/logging.hpp"
#include "base/macros.hpp"
#include "base/scope_guard.hpp"
#include "base/stl_helpers.hpp"
#include "base/string_utils.hpp"
#include "base/timer.hpp"

#include <algorithm>
#include <functional>
#include <thread>
#include <unordered_set>

namespace routing
{
using std::lock_guard;
// ----------------------------------------------------------------------------------------------------------------------------

AsyncRouter::RouterDelegateProxy::RouterDelegateProxy(ReadyCallbackOwnership const & onReady,
                                                      AlternativeReadyCallback const & onAltReady,
                                                      NeedMoreMapsCallback const & onNeedMoreMaps,
                                                      RemoveRouteCallback const & onRemoveRoute,
                                                      PointCheckCallback const & onPointCheck,
                                                      ProgressCallback const & onProgress, uint32_t timeoutSec,
                                                      std::optional<RoutingOptions> routingOptions)
  : m_onReadyOwnership(onReady)
  , m_onAltReady(onAltReady)
  , m_onNeedMoreMaps(onNeedMoreMaps)
  , m_onRemoveRoute(onRemoveRoute)
  , m_onPointCheck(onPointCheck)
  , m_onProgress(onProgress)
  , m_delegate(routingOptions)
{
  m_delegate.Reset();
  m_delegate.SetPointCheckCallback(std::bind(&RouterDelegateProxy::OnPointCheck, this, std::placeholders::_1));
  m_delegate.SetProgressCallback(std::bind(&RouterDelegateProxy::OnProgress, this, std::placeholders::_1));
  m_delegate.SetTimeout(timeoutSec);
}

void AsyncRouter::RouterDelegateProxy::OnReady(std::shared_ptr<RoutesResult> result, RouterResultCode resultCode)
{
  if (!m_onReadyOwnership)
    return;
  {
    lock_guard l(m_guard);
    if (m_delegate.IsCancelled())
      return;
  }
  m_onReadyOwnership(std::move(result), resultCode);
}

void AsyncRouter::RouterDelegateProxy::OnAlternativeReady(uint64_t routeId, std::shared_ptr<RouteBase> altRoute)
{
  if (!m_onAltReady || !altRoute)
    return;
  {
    lock_guard l(m_guard);
    if (m_delegate.IsCancelled())
      return;
  }
  m_onAltReady(routeId, std::move(altRoute));
}

void AsyncRouter::RouterDelegateProxy::OnNeedMoreMaps(uint64_t routeId, std::set<std::string> const & absentCounties)
{
  if (!m_onNeedMoreMaps)
    return;
  {
    lock_guard l(m_guard);
    if (m_delegate.IsCancelled())
      return;
  }
  m_onNeedMoreMaps(routeId, absentCounties);
}

void AsyncRouter::RouterDelegateProxy::OnRemoveRoute(RouterResultCode resultCode)
{
  if (!m_onRemoveRoute)
    return;
  {
    lock_guard l(m_guard);
    if (m_delegate.IsCancelled())
      return;
  }
  m_onRemoveRoute(resultCode);
}

void AsyncRouter::RouterDelegateProxy::Cancel()
{
  lock_guard l(m_guard);
  m_delegate.Cancel();
}

bool AsyncRouter::RouterDelegateProxy::IsCancelled()
{
  lock_guard l(m_guard);
  return m_delegate.IsCancelled();
}

bool AsyncRouter::FindClosestProjectionToRoad(m2::PointD const & point, m2::PointD const & direction, double radius,
                                              EdgeProj & proj)
{
  lock_guard ul(m_guard);
  // Calculations mutate the road graph caches. GPS updates can return the session to OnRoute
  // before a rebuild finishes, so guard projection by worker activity, not session state.
  if (!m_router || m_isCalculating)
    return false;

  return m_router->FindClosestProjectionToRoad(point, direction, radius, proj);
}

void AsyncRouter::RouterDelegateProxy::OnProgress(float progress)
{
  {
    lock_guard l(m_guard);
    if (!m_onProgress || m_delegate.IsCancelled())
      return;
  }

  GetPlatform().RunTask(Platform::Thread::Gui, [self = shared_from_this(), progress]()
  {
    // Cancellation can happen after the worker queues a progress update.
    if (self->m_delegate.IsCancelled())
      return;
    self->m_onProgress(progress);
  });
}

void AsyncRouter::RouterDelegateProxy::OnPointCheck(ms::LatLon const & pt)
{
#ifdef SHOW_ROUTE_DEBUG_MARKS
  PointCheckCallback onPointCheck = nullptr;
  m2::PointD point;
  {
    lock_guard<mutex> l(m_guard);
    CHECK(m_onPointCheck, ());

    if (m_delegate.IsCancelled())
      return;

    onPointCheck = m_onPointCheck;
    point = mercator::FromLatLon(pt);
  }

  GetPlatform().RunTask(Platform::Thread::Gui, [onPointCheck, point]() { onPointCheck(point); });
#else
  UNUSED_VALUE(pt);
#endif
}

// -------------------------------------------------------------------------------------------------

AsyncRouter::AsyncRouter(PointCheckCallback const & pointCheckCallback)
  : m_threadExit(false)
  , m_hasRequest(false)
  , m_clearState(false)
  , m_pointCheckCallback(pointCheckCallback)
{
  m_thread = threads::SimpleThread(&AsyncRouter::ThreadFunc, this);
}

AsyncRouter::~AsyncRouter()
{
  std::vector<std::shared_ptr<AlternativeBatch>> batchesToJoin;
  {
    lock_guard ul(m_guard);

    // Delete AbsentRegionsFinder _before_ the delegate.
    m_absentRegionsFinder.reset();

    ResetDelegate();
    CancelAltBatchesLocked(batchesToJoin);

    m_threadExit = true;
    m_threadCondVar.notify_one();
  }

  m_thread.join();
  JoinAltBatches(batchesToJoin);
}

void AsyncRouter::SetRouter(std::unique_ptr<IRouter> && router, std::unique_ptr<AbsentRegionsFinder> && finder)
{
  std::vector<std::shared_ptr<AlternativeBatch>> batchesToJoin;
  {
    lock_guard ul(m_guard);

    ResetDelegate();
    CancelAltBatchesLocked(batchesToJoin);
    m_cachedRoutesId = 0;
  }

  JoinAltBatches(batchesToJoin);

  lock_guard ul(m_guard);
  m_router = std::move(router);
  m_absentRegionsFinder = std::move(finder);
}

void AsyncRouter::CalculateRoute(Checkpoints const & checkpoints, m2::PointD const & direction, bool adjustToPrevRoute,
                                 bool needAlternatives, ReadyCallbackOwnership const & readyCallback,
                                 NeedMoreMapsCallback const & needMoreMapsCallback,
                                 RemoveRouteCallback const & removeRouteCallback,
                                 ProgressCallback const & progressCallback, uint32_t timeoutSec,
                                 std::optional<RoutingOptions> routingOptions,
                                 AlternativeReadyCallback const & altReadyCallback)
{
  lock_guard ul(m_guard);

  m_checkpoints = checkpoints;
  m_startDirection = direction;
  m_adjustToPrevRoute = adjustToPrevRoute;
  m_needAlternatives = needAlternatives;
  m_cachedRoutesId = 0;

  ResetDelegate();

  m_delegateProxy = std::make_shared<RouterDelegateProxy>(readyCallback, altReadyCallback, needMoreMapsCallback,
                                                          removeRouteCallback, m_pointCheckCallback, progressCallback,
                                                          timeoutSec, routingOptions);

  m_hasRequest = true;
  m_threadCondVar.notify_one();
}

void AsyncRouter::SetGuidesTracks(GuidesTracks && guides)
{
  lock_guard ul(m_guard);
  m_guides = std::move(guides);
}

void AsyncRouter::ClearState()
{
  lock_guard ul(m_guard);

  m_clearState = true;
  m_cachedRoutesId = 0;
  m_threadCondVar.notify_one();

  ResetDelegate();
}

bool AsyncRouter::SwapAltRouteToActive(uint64_t routesId)
{
  lock_guard ul(m_guard);
  // Requests invalidate the generation before the worker can touch its caches. Only a successful
  // completion republishes it together with the idle state.
  if (!m_router || routesId == 0 || routesId != m_cachedRoutesId)
    return false;

  ASSERT(!m_isCalculating, ());
  m_router->SwapAltRouteToActive();
  return true;
}

void AsyncRouter::ResetAdjustCache()
{
  lock_guard ul(m_guard);
  if (m_router && !m_isCalculating)
    m_router->ResetAdjustCache();
}

// static
void AsyncRouter::LogCode(RouterResultCode code, double const elapsedSec)
{
  switch (code)
  {
  case RouterResultCode::StartPointNotFound: LOG(LWARNING, ("Can't find start or end node")); break;
  case RouterResultCode::EndPointNotFound: LOG(LWARNING, ("Can't find end point node")); break;
  case RouterResultCode::PointsInDifferentMWM: LOG(LWARNING, ("Points are in different MWMs")); break;
  case RouterResultCode::RouteNotFound: LOG(LWARNING, ("Route not found")); break;
  case RouterResultCode::NeedMoreMaps:
    LOG(LINFO, ("Routing can find a better way with additional maps, elapsed seconds:", elapsedSec));
    break;
  case RouterResultCode::Cancelled: LOG(LINFO, ("Route calculation cancelled, elapsed seconds:", elapsedSec)); break;
  case RouterResultCode::NoError: LOG(LINFO, ("Route found, elapsed seconds:", elapsedSec)); break;
  case RouterResultCode::NoCurrentPosition: LOG(LINFO, ("No current position")); break;
  case RouterResultCode::InternalError: LOG(LINFO, ("Internal error")); break;
  case RouterResultCode::FileTooOld: LOG(LINFO, ("File too old")); break;
  case RouterResultCode::IntermediatePointNotFound: LOG(LWARNING, ("Can't find intermediate point node")); break;
  case RouterResultCode::TransitRouteNotFoundNoNetwork:
    LOG(LWARNING, ("No transit route is found because there's no transit network in the mwm of "
                   "the route point"));
    break;
  case RouterResultCode::TransitRouteNotFoundTooLongPedestrian:
    LOG(LWARNING, ("No transit route is found because pedestrian way is too long"));
    break;
  case RouterResultCode::RouteNotFoundRedressRouteError:
    LOG(LWARNING, ("Route not found because of a redress route error"));
    break;
  case RouterResultCode::HasWarnings: LOG(LINFO, ("Route has warnings, elapsed seconds:", elapsedSec)); break;
  }
}

void AsyncRouter::ResetDelegate()
{
  if (m_delegateProxy)
  {
    m_delegateProxy->Cancel();
    m_delegateProxy.reset();
  }
  if (m_altBatch)
  {
    m_altBatch->m_cancellable.Cancel();
    {
      lock_guard bl(m_altBatch->m_mutex);
      for (auto const & d : m_altBatch->m_workerDelegates)
        d->Cancel();
    }
    m_retiredBatches.push_back(std::move(m_altBatch));
  }
}

void AsyncRouter::CancelAltBatchesLocked(std::vector<std::shared_ptr<AlternativeBatch>> & toJoin)
{
  if (m_altBatch)
  {
    m_altBatch->m_cancellable.Cancel();
    {
      lock_guard bl(m_altBatch->m_mutex);
      for (auto const & d : m_altBatch->m_workerDelegates)
        d->Cancel();
    }
    toJoin.push_back(std::move(m_altBatch));
  }
  for (auto & b : m_retiredBatches)
  {
    if (!b)
      continue;
    b->m_cancellable.Cancel();
    {
      lock_guard bl(b->m_mutex);
      for (auto const & d : b->m_workerDelegates)
        d->Cancel();
    }
    toJoin.push_back(std::move(b));
  }
  m_retiredBatches.clear();
}

// static
void AsyncRouter::JoinAltBatches(std::vector<std::shared_ptr<AlternativeBatch>> & batches)
{
  for (auto & b : batches)
  {
    if (!b)
      continue;
    for (auto & t : b->m_workers)
    {
      if (t.joinable())
        t.join();
    }
  }
  batches.clear();
}

void AsyncRouter::ThreadFunc()
{
  while (true)
  {
    {
      std::unique_lock ul(m_guard);
      m_threadCondVar.wait(ul, [this]() { return m_threadExit || m_hasRequest || m_clearState; });

      if (m_clearState && m_router)
      {
        m_router->ClearState();
        m_clearState = false;
      }

      if (m_threadExit)
        break;

      if (!m_hasRequest)
        continue;
    }

    CalculateRoute();
  }
}

void AsyncRouter::CalculateRoute()
{
  std::vector<std::shared_ptr<AlternativeBatch>> oldBatches;
  Checkpoints checkpoints;
  std::shared_ptr<RouterDelegateProxy> delegateProxy;
  m2::PointD startDirection;
  bool adjustToPrevRoute = false;
  bool needAlternatives = true;
  std::shared_ptr<AbsentRegionsFinder> absentRegionsFinder;
  std::shared_ptr<IRouter> router;
  GuidesTracks guidesCopy;
  uint64_t routeId = 0;
  std::string routerName;

  {
    lock_guard ul(m_guard);
    CancelAltBatchesLocked(oldBatches);

    bool hasRequest = m_hasRequest;
    m_hasRequest = false;
    if (!hasRequest)
    {
      // Still join any retired batches outside m_guard below.
    }
    else if (m_router && m_delegateProxy)
    {
      checkpoints = m_checkpoints;
      startDirection = m_startDirection;
      adjustToPrevRoute = m_adjustToPrevRoute;
      needAlternatives = m_needAlternatives;
      delegateProxy = m_delegateProxy;
      router = m_router;
      absentRegionsFinder = m_absentRegionsFinder;
      routeId = ++m_routeCounter;
      routerName = router->GetName();
      guidesCopy = m_guides;
      router->SetGuides(std::move(m_guides));
      m_guides.clear();
      m_isCalculating = true;
    }
  }

  JoinAltBatches(oldBatches);
  if (!router || !delegateProxy)
    return;

  auto result = std::make_shared<RoutesResult>(router->GetName(), routeId);
  RouterResultCode code = RouterResultCode::NoError;
  bool const useBackgroundAlts = needAlternatives && router->SupportsBackgroundAlternatives();

  base::Timer timer;
  double elapsedSec = 0.0;

  try
  {
    bool completed = false;
    // Publish the cache generation together with the idle state. A failed or superseded request
    // cannot safely associate the old displayed alternatives with the router's current caches.
    SCOPE_GUARD(routerIdle, [&]
    {
      lock_guard ul(m_guard);
      bool const cacheIsValid = completed && code == RouterResultCode::NoError && result->IsValid() &&
                                m_delegateProxy == delegateProxy && !m_clearState;
      m_cachedRoutesId = cacheIsValid ? routeId : 0;
      m_isCalculating = false;
    });

    LOG(LINFO, ("Calculating the route of direct length", checkpoints.GetSummaryLengthBetweenPointsMeters(),
                "m. checkpoints:", checkpoints, "startDirection:", startDirection, "router name:", router->GetName()));

    // Can be nullptr for the Ruler router.
    if (absentRegionsFinder)
      code = absentRegionsFinder->GenerateAbsentRegions(checkpoints, delegateProxy->GetDelegate());

    if (code == RouterResultCode::NoError)
    {
      bool const syncAlts = needAlternatives && !useBackgroundAlts;
      code = router->CalculateRoute(checkpoints, startDirection, adjustToPrevRoute, syncAlts,
                                    delegateProxy->GetDelegate(), *result);
    }

    router->SetGuides({});
    elapsedSec = timer.ElapsedSeconds();  // routing build time
    LogCode(code, elapsedSec);
    if (result->IsValid())
      LOG(LINFO, ("ETA:", result->GetActive().GetTotalTimeSec(), "sec."));
    completed = true;
  }
  catch (RootException const & e)
  {
    code = RouterResultCode::InternalError;
    LOG(LERROR, ("Exception happened while calculating route:", e.Msg()));
    // Note. After call of this method |result| should be used only on ui thread.
    // And |result| should stop using on routing background thread, in this method.
    GetPlatform().RunTask(Platform::Thread::Gui,
                          [delegateProxy, result, code]() { delegateProxy->OnReady(result, code); });
    return;
  }

  // Draw route without waiting network latency.
  if (code == RouterResultCode::NoError)
  {
    RouteBase mainRouteCopy;
    if (useBackgroundAlts && result->IsValid())
      mainRouteCopy = result->GetActive();

    // Note. After call of this method |result| should be used only on ui thread.
    // And |result| should stop using on routing background thread, in this method.
    GetPlatform().RunTask(Platform::Thread::Gui,
                          [delegateProxy, result, code]() { delegateProxy->OnReady(result, code); });

    if (useBackgroundAlts && mainRouteCopy.IsValid() && !delegateProxy->IsCancelled())
    {
      StartAlternativeBatch(routeId, checkpoints, startDirection, guidesCopy,
                            delegateProxy->GetDelegate().GetRoutingOptions(), router, mainRouteCopy, delegateProxy);
    }
  }

  AbsentRegionsFinder::RegionsSetT absent;
  if (absentRegionsFinder && code != RouterResultCode::Cancelled)
  {
    absent = absentRegionsFinder->GetAbsentRegions();
    if (!absent.empty())
    {
      code = RouterResultCode::NeedMoreMaps;
      LOG(LDEBUG, ("Absent regions:", absent));
    }
  }

  elapsedSec = timer.ElapsedSeconds();  // routing time + absents fetch time
  LogCode(code, elapsedSec);

  // Call callback only if we have some new data.
  if (code != RouterResultCode::NoError)
  {
    if (code == RouterResultCode::NeedMoreMaps)
    {
      /// @todo Move 'absent' regions.
      GetPlatform().RunTask(Platform::Thread::Gui,
                            [delegateProxy, routeId, absent]() { delegateProxy->OnNeedMoreMaps(routeId, absent); });
    }
    else
    {
      GetPlatform().RunTask(Platform::Thread::Gui, [delegateProxy, code]() { delegateProxy->OnRemoveRoute(code); });
    }
  }
}

namespace
{
int ReadIntSetting(std::string_view key, int defaultVal, int minVal, int maxVal)
{
  std::string raw;
  int parsed = defaultVal;
  if (settings::Get(key, raw) && strings::to_int(raw, parsed))
    return std::clamp(parsed, minVal, maxVal);
  return defaultVal;
}

double ReadDoubleSetting(std::string_view key, double defaultVal, double minVal, double maxVal)
{
  std::string raw;
  double parsed = defaultVal;
  if (settings::Get(key, raw) && strings::to_double(raw, parsed))
    return std::clamp(parsed, minVal, maxVal);
  return defaultVal;
}

std::vector<uint64_t> ExtractMiddleFeatureKeys(RouteBase const & route)
{
  std::vector<uint64_t> keys;
  auto const & segs = route.GetRouteSegments();
  keys.reserve(segs.size());
  std::unordered_set<uint64_t> seen;
  seen.reserve(segs.size());
  for (auto const & rs : segs)
  {
    auto const & seg = rs.GetSegment();
    if (!seg.IsRealSegment())
      continue;
    uint64_t const k = EdgeEstimator::MakeFeatureKey(seg.GetMwmId(), seg.GetFeatureId());
    if (seen.insert(k).second)
      keys.push_back(k);
  }
  size_t const margin = std::min<size_t>(3, keys.size() / 12);
  if (keys.size() <= 2 * margin)
    return {};
  return {keys.begin() + margin, keys.end() - margin};
}

std::shared_ptr<EdgeEstimator::FeaturePenaltyMap> BuildSlicePenalties(std::vector<uint64_t> const & keys,
                                                                      double startFrac, double endFrac, double factor,
                                                                      double outerFactor = 1.0)
{
  if (keys.empty())
    return nullptr;
  auto map = std::make_shared<EdgeEstimator::FeaturePenaltyMap>();
  map->reserve(keys.size());
  size_t const beginIdx = static_cast<size_t>(keys.size() * std::clamp(startFrac, 0.0, 1.0));
  size_t const endIdx = static_cast<size_t>(keys.size() * std::clamp(endFrac, 0.0, 1.0));
  for (size_t i = 0; i < keys.size(); ++i)
  {
    double const f = (i >= beginIdx && i < endIdx) ? factor : outerFactor;
    if (f > 1.0)
      (*map)[keys[i]] = f;
  }
  return map->empty() ? nullptr : map;
}

RoadRoutingStrategy OtherRoadStrategy(RoadRoutingStrategy strategy)
{
  return strategy == RoadRoutingStrategy::Normal ? RoadRoutingStrategy::DistanceBiased : RoadRoutingStrategy::Normal;
}
}  // namespace

void AsyncRouter::StartAlternativeBatch(uint64_t routeId, Checkpoints const & checkpoints,
                                          m2::PointD const & startDirection, GuidesTracks const & guides,
                                          std::optional<RoutingOptions> const & routingOptions,
                                          std::shared_ptr<IRouter> const & router, RouteBase const & mainRoute,
                                          std::shared_ptr<RouterDelegateProxy> const & delegateProxy)
{
  int const stdCount = ReadIntSetting("pref_std_routes_count", 2, 0, 5);
  int const deepCount = ReadIntSetting("pref_deep_routes_count", 2, 0, 5);
  double const maxEtaRatio = ReadDoubleSetting("pref_deep_routes_max_eta", 1.6, 1.05, 3.0);

  if (stdCount == 0 && deepCount == 0)
    return;

  VehicleType const vehicleType = router->GetVehicleTypeForAlternatives();
  double const altMaxDistanceM = (vehicleType == VehicleType::Car) ? 600'000.0 : 150'000.0;
  if (mercator::DistanceOnEarth(checkpoints.GetStart(), checkpoints.GetFinish()) > altMaxDistanceM)
    return;

  RoadRoutingStrategy const activeStrategy = router->GetActiveStrategy();
  bool const isTransit = (vehicleType == VehicleType::Transit);
  auto const mainKeys = ExtractMiddleFeatureKeys(mainRoute);

  std::vector<AltTaskSpec> stdTasks;
  std::vector<AltTaskSpec> deepTasks;

  if (isTransit)
  {
    struct TransitParams { double walkFactor; double boardingPenaltyS; };
    static TransitParams const kStdTransit[] = {
        {3.0, 300.0}, {1.8, 180.0}, {4.5, 420.0}, {1.3, 540.0}, {5.0, 120.0},
    };
    static TransitParams const kDeepTransit[] = {
        {6.5, 60.0}, {0.6, 720.0}, {8.5, 300.0}, {1.0, 900.0}, {10.0, 180.0},
    };
    for (int i = 0; i < stdCount; ++i)
    {
      AltTaskSpec spec;
      spec.m_kind = RouteBase::RouteKind::StandardAlt;
      spec.m_transitWalkFactor = kStdTransit[i].walkFactor;
      spec.m_transitBoardingPenaltyS = kStdTransit[i].boardingPenaltyS;
      stdTasks.push_back(std::move(spec));
    }
    for (int i = 0; i < deepCount; ++i)
    {
      AltTaskSpec spec;
      spec.m_kind = RouteBase::RouteKind::DeepDetour;
      spec.m_transitWalkFactor = kDeepTransit[i].walkFactor;
      spec.m_transitBoardingPenaltyS = kDeepTransit[i].boardingPenaltyS;
      deepTasks.push_back(std::move(spec));
    }
  }
  else
  {
    for (int i = 0; i < stdCount; ++i)
    {
      AltTaskSpec spec;
      spec.m_kind = RouteBase::RouteKind::StandardAlt;
      switch (i)
      {
      case 0:
        spec.m_strategy = OtherRoadStrategy(activeStrategy);
        break;
      case 1:
        spec.m_strategy = activeStrategy;
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.20, 0.80, 1.65);
        break;
      case 2:
        spec.m_strategy = OtherRoadStrategy(activeStrategy);
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.12, 0.58, 1.85);
        break;
      case 3:
        spec.m_strategy = activeStrategy;
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.42, 0.88, 1.85);
        break;
      default:
        spec.m_strategy = OtherRoadStrategy(activeStrategy);
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.10, 0.90, 2.25);
        break;
      }
      stdTasks.push_back(std::move(spec));
    }

    for (int i = 0; i < deepCount; ++i)
    {
      AltTaskSpec spec;
      spec.m_kind = RouteBase::RouteKind::DeepDetour;
      switch (i)
      {
      case 0:
        spec.m_strategy = activeStrategy;
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.05, 0.95, 4.0);
        break;
      case 1:
        spec.m_strategy = OtherRoadStrategy(activeStrategy);
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.05, 0.95, 7.0);
        break;
      case 2:
        spec.m_strategy = activeStrategy;
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.05, 0.65, 6.0, 2.5);
        break;
      case 3:
        spec.m_strategy = OtherRoadStrategy(activeStrategy);
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.35, 0.95, 6.0, 2.5);
        break;
      default:
        spec.m_strategy = activeStrategy;
        spec.m_penalties = BuildSlicePenalties(mainKeys, 0.03, 0.97, 10.0);
        break;
      }
      deepTasks.push_back(std::move(spec));
    }
  }

  // Interleave Standard and Deep tasks so both types stream in early.
  std::vector<AltTaskSpec> tasks;
  tasks.reserve(stdTasks.size() + deepTasks.size());
  size_t const maxPairs = std::max(stdTasks.size(), deepTasks.size());
  for (size_t i = 0; i < maxPairs; ++i)
  {
    if (i < stdTasks.size())
      tasks.push_back(std::move(stdTasks[i]));
    if (i < deepTasks.size())
      tasks.push_back(std::move(deepTasks[i]));
  }
  if (tasks.empty())
    return;

  auto batch = std::make_shared<AlternativeBatch>();
  batch->m_accepted.push_back(mainRoute);

  {
    lock_guard ul(m_guard);
    if (delegateProxy != m_delegateProxy || m_clearState || delegateProxy->IsCancelled())
      return;
    m_altBatch = batch;
  }

  double const mainEtaSec = mainRoute.GetTotalTimeSec();
  auto sharedTasks = std::make_shared<std::vector<AltTaskSpec>>(std::move(tasks));
  auto nextIdx = std::make_shared<std::atomic<size_t>>(0);
  unsigned int const hw = std::thread::hardware_concurrency();
  size_t const workerCount = std::min<size_t>(sharedTasks->size(), std::clamp<size_t>(hw ? hw : 2, 2, 4));

  for (size_t w = 0; w < workerCount; ++w)
  {
    batch->m_workers.emplace_back([batch, router, checkpoints, startDirection, guides, routingOptions, delegateProxy,
                                   routeId, isTransit, mainEtaSec, maxEtaRatio, stdCount, deepCount, sharedTasks,
                                   nextIdx]()
    {
      while (!batch->m_cancellable.IsCancelled() && !delegateProxy->IsCancelled())
      {
        size_t const idx = nextIdx->fetch_add(1);
        if (idx >= sharedTasks->size())
          break;

        AltTaskSpec spec = (*sharedTasks)[idx];
        {
          lock_guard bl(batch->m_mutex);
          if (batch->m_cancellable.IsCancelled())
            break;
          if (spec.m_kind == RouteBase::RouteKind::StandardAlt && batch->m_stdAccepted >= static_cast<size_t>(stdCount))
            continue;
          if (spec.m_kind == RouteBase::RouteKind::DeepDetour && batch->m_deepAccepted >= static_cast<size_t>(deepCount))
            continue;

          // Merge penalties from previously accepted alternatives so parallel waves diverge.
          if (!batch->m_acceptedFeatureKeys.empty())
          {
            auto merged = spec.m_penalties
                              ? std::make_shared<EdgeEstimator::FeaturePenaltyMap>(*spec.m_penalties)
                              : std::make_shared<EdgeEstimator::FeaturePenaltyMap>();
            double const extraFactor = (spec.m_kind == RouteBase::RouteKind::DeepDetour) ? 3.2 : 1.65;
            for (uint64_t k : batch->m_acceptedFeatureKeys)
            {
              auto & slot = (*merged)[k];
              slot = std::max(slot, extraFactor);
            }
            spec.m_penalties = std::move(merged);
          }
        }

        auto worker = router->CloneForAlternative(spec);
        if (!worker)
          break;
        if (!guides.empty())
          worker->SetGuides(GuidesTracks(guides));

        auto workerDelegate = std::make_shared<RouterDelegate>(routingOptions);
        workerDelegate->Reset();
        workerDelegate->SetTimeout(15);
        {
          lock_guard bl(batch->m_mutex);
          if (batch->m_cancellable.IsCancelled())
            break;
          batch->m_workerDelegates.push_back(workerDelegate);
        }

        RoutesResult workerResult(worker->GetName(), routeId);
        RouterResultCode altCode = RouterResultCode::RouteNotFound;
        try
        {
          altCode = worker->CalculateRoute(checkpoints, startDirection, false /* adjustToPrevRoute */,
                                           false /* needAlternatives */, *workerDelegate, workerResult);
        }
        catch (RootException const & e)
        {
          LOG(LWARNING, ("Alternative route calculation exception:", e.Msg()));
          altCode = RouterResultCode::InternalError;
        }

        {
          lock_guard bl(batch->m_mutex);
          base::EraseIf(batch->m_workerDelegates, [&workerDelegate](auto const & d) { return d == workerDelegate; });
        }

        if (batch->m_cancellable.IsCancelled() || delegateProxy->IsCancelled())
          break;
        if ((altCode != RouterResultCode::NoError && altCode != RouterResultCode::HasWarnings) ||
            !workerResult.IsValid())
        {
          continue;
        }

        RouteBase altRoute = std::move(workerResult.m_routes.front());
        double const altEtaSec = altRoute.GetTotalTimeSec();
        if (mainEtaSec > 0.0 && altEtaSec > mainEtaSec * maxEtaRatio)
          continue;

        std::shared_ptr<RouteBase> acceptedPtr;
        {
          lock_guard bl(batch->m_mutex);
          if (batch->m_cancellable.IsCancelled() || delegateProxy->IsCancelled())
            break;
          if (spec.m_kind == RouteBase::RouteKind::StandardAlt && batch->m_stdAccepted >= static_cast<size_t>(stdCount))
            continue;
          if (spec.m_kind == RouteBase::RouteKind::DeepDetour && batch->m_deepAccepted >= static_cast<size_t>(deepCount))
            continue;

          auto const & mainSegs = batch->m_accepted.front().GetRouteSegments();
          auto const diffMidpoint = isTransit ? altRoute.FindMaxDiffMidpointByGeometry(mainSegs, 0.05)
                                              : altRoute.FindMaxDiffMidpoint(mainSegs, 0.05);
          if (!diffMidpoint)
            continue;

          bool duplicate = false;
          for (size_t i = 1; i < batch->m_accepted.size(); ++i)
          {
            auto const & existingSegs = batch->m_accepted[i].GetRouteSegments();
            auto const dupCheck = isTransit ? altRoute.FindMaxDiffMidpointByGeometry(existingSegs, 0.12)
                                            : altRoute.FindMaxDiffMidpoint(existingSegs, 0.12);
            if (!dupCheck)
            {
              duplicate = true;
              break;
            }
          }
          if (duplicate)
            continue;

          altRoute.SetRouteKind(spec.m_kind);
          altRoute.SetDiffMidpoint(*diffMidpoint);
          auto altKeys = ExtractMiddleFeatureKeys(altRoute);
          batch->m_acceptedFeatureKeys.insert(batch->m_acceptedFeatureKeys.end(), altKeys.begin(), altKeys.end());

          if (spec.m_kind == RouteBase::RouteKind::StandardAlt)
            ++batch->m_stdAccepted;
          else
            ++batch->m_deepAccepted;

          batch->m_accepted.push_back(altRoute);
          acceptedPtr = std::make_shared<RouteBase>(std::move(altRoute));
        }

        GetPlatform().RunTask(Platform::Thread::Gui, [delegateProxy, routeId, acceptedPtr]()
        { delegateProxy->OnAlternativeReady(routeId, acceptedPtr); });
      }
    });
  }
}
}  // namespace routing
