final class RecentlyDeletedCategoriesViewModel: NSObject {
  typealias BookmarksManager = BookmarksObservable & RecentlyDeletedCategoriesManager

  struct Section: Equatable {
    var content: [RecentlyDeletedCategory]
  }

  enum State {
    case searching
    case nothingSelected
    case someSelected
  }

  private var recentlyDeletedCategoriesManager: BookmarksManager
  private var dataSource: [Section] = []

  private(set) var state: State = .nothingSelected
  private(set) var filteredDataSource: [Section] = []
  private(set) var selectedIndexPaths: [IndexPath] = []
  private(set) var searchText = String()

  var showsAllCategories: Bool {
    // Filtering only drops rows, so equal counts mean every list is visible.
    filteredDataSource.elementsEqual(dataSource) { $0.content.count == $1.content.count }
  }

  var stateDidChange: ((State) -> Void)?
  var filteredDataSourceDidChange: (([Section]) -> Void)?
  var onCategoriesIsEmpty: (() -> Void)?

  init(bookmarksManager: BookmarksManager) {
    recentlyDeletedCategoriesManager = bookmarksManager
    super.init()
    subscribeOnBookmarksManagerNotifications()
    fetchRecentlyDeletedCategories()
  }

  deinit {
    unsubscribeFromBookmarksManagerNotifications()
  }

  // MARK: - Private methods

  private func subscribeOnBookmarksManagerNotifications() {
    recentlyDeletedCategoriesManager.add(self)
  }

  private func unsubscribeFromBookmarksManagerNotifications() {
    recentlyDeletedCategoriesManager.remove(self)
  }

  private func updateState(to newState: State) {
    guard state != newState else { return }
    state = newState
    stateDidChange?(state)
  }

  private func updateFilteredDataSource() {
    filteredDataSource = dataSource.filtered(using: searchText)
    filteredDataSourceDidChange?(filteredDataSource)
  }

  private func replaceDataSource(with sections: [Section]) {
    let becameEmpty = !dataSource.isEmpty && sections.isEmpty
    if !selectedIndexPaths.isEmpty {
      cancelSelecting()
    }
    dataSource = sections
    updateFilteredDataSource()
    if becameEmpty {
      onCategoriesIsEmpty?()
    }
  }

  private func removeCategories(at indexPaths: [IndexPath], completion: ([URL]) -> Void) {
    let removedURLs: [URL]
    let remainingSections: [Section]
    if indexPaths.isEmpty {
      removedURLs = dataSource.flatMap { $0.content.map(\.fileURL) }
      remainingSections = []
    } else {
      removedURLs = indexPaths.map { filteredDataSource[$0.section].content[$0.row].fileURL }
      let removed = Set(removedURLs)
      remainingSections = dataSource.compactMap { section in
        let remaining = section.content.filter { !removed.contains($0.fileURL) }
        return remaining.isEmpty ? nil : Section(content: remaining)
      }
    }
    guard !removedURLs.isEmpty else { return }

    replaceDataSource(with: remainingSections)
    completion(removedURLs)
  }

  private func removeSelectedCategories(completion: ([URL]) -> Void) {
    guard !selectedIndexPaths.isEmpty || showsAllCategories else { return }
    removeCategories(at: selectedIndexPaths, completion: completion)
  }
}

// MARK: - Public methods

extension RecentlyDeletedCategoriesViewModel {
  func fetchRecentlyDeletedCategories() {
    let categories = recentlyDeletedCategoriesManager.getRecentlyDeletedCategories()
    replaceDataSource(with: categories.isEmpty ? [] : [Section(content: categories)])
  }

  func deleteCategory(at indexPath: IndexPath) {
    removeCategories(at: [indexPath]) { recentlyDeletedCategoriesManager.deleteRecentlyDeletedCategory(at: $0) }
  }

  func deleteSelectedCategories() {
    removeSelectedCategories { recentlyDeletedCategoriesManager.deleteRecentlyDeletedCategory(at: $0) }
  }

  func recoverCategory(at indexPath: IndexPath) {
    removeCategories(at: [indexPath]) { recentlyDeletedCategoriesManager.recoverRecentlyDeletedCategories(at: $0) }
  }

  func recoverSelectedCategories() {
    removeSelectedCategories { recentlyDeletedCategoriesManager.recoverRecentlyDeletedCategories(at: $0) }
  }

  func selectCategory(at indexPath: IndexPath) {
    selectedIndexPaths.append(indexPath)
    updateState(to: .someSelected)
  }

  func deselectCategory(at indexPath: IndexPath) {
    selectedIndexPaths.removeAll { $0 == indexPath }
    if selectedIndexPaths.isEmpty {
      updateState(to: state == .searching ? .searching : .nothingSelected)
    }
  }

  func deselectAllCategories() {
    selectedIndexPaths.removeAll()
    updateState(to: state == .searching ? .searching : .nothingSelected)
  }

  func cancelSelecting() {
    selectedIndexPaths.removeAll()
    updateState(to: .nothingSelected)
  }

  func startSearching() {
    selectedIndexPaths.removeAll()
    updateState(to: .searching)
  }

  func cancelSearching() {
    searchText.removeAll()
    selectedIndexPaths.removeAll()
    updateFilteredDataSource()
    updateState(to: .nothingSelected)
  }

  func search(_ searchText: String) {
    startSearching()
    guard !searchText.isEmpty else {
      cancelSearching()
      return
    }
    self.searchText = searchText
    updateFilteredDataSource()
  }
}

// MARK: - BookmarksObserver

extension RecentlyDeletedCategoriesViewModel: BookmarksObserver {
  func onBookmarksLoadFinished() {
    fetchRecentlyDeletedCategories()
  }

  func onRecentlyDeletedBookmarksCategoriesChanged() {
    fetchRecentlyDeletedCategories()
  }
}

private extension Array where Element == RecentlyDeletedCategoriesViewModel.Section {
  func filtered(using searchText: String) -> [Element] {
    map { section in
      let filteredContent = section.content.filter {
        guard !searchText.isEmpty else { return true }
        return $0.title.localizedCaseInsensitiveContains(searchText)
      }
      return RecentlyDeletedCategoriesViewModel.Section(content: filteredContent)
    }
  }
}
