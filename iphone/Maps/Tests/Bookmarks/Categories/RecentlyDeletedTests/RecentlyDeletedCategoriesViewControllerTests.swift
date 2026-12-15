@testable import Organic_Maps__Debug_
import UIKit
import XCTest

final class RecentlyDeletedCategoriesViewControllerTests: XCTestCase {
  @MainActor
  func testToolbarTracksSearchResultsAndSelection() throws {
    let manager = MockRecentlyDeletedCategoriesManager()
    manager.categories = ["Cafe One", "Cafe Two", "Park"].map {
      RecentlyDeletedCategory(title: $0, fileURL: URL(fileURLWithPath: $0), deletionDate: Date())
    }
    let viewModel = RecentlyDeletedCategoriesViewModel(bookmarksManager: manager)
    let toolBar = UIToolbar()
    let controller = RecentlyDeletedCategoriesViewController(viewModel: viewModel, toolBar: toolBar)
    controller.loadViewIfNeeded()
    let searchBar = try XCTUnwrap(controller.navigationItem.searchController?.searchBar)

    XCTAssertFalse(toolBar.isHidden)
    XCTAssertEqual(toolBar.items?.compactMap(\.title), [L("recover_all"), L("delete_all")])

    controller.searchBarTextDidBeginEditing(searchBar)
    controller.searchBarTextDidEndEditing(searchBar)
    XCTAssertFalse(toolBar.isHidden)

    controller.searchBarTextDidBeginEditing(searchBar)
    controller.searchBar(searchBar, textDidChange: "Cafe")
    controller.searchBarTextDidEndEditing(searchBar)
    XCTAssertTrue(toolBar.isHidden)

    viewModel.selectCategory(at: IndexPath(row: 0, section: 0))
    XCTAssertFalse(toolBar.isHidden)
    XCTAssertEqual(toolBar.items?.compactMap(\.title), [L("recover"), L("delete")])

    viewModel.cancelSelecting()
    XCTAssertTrue(toolBar.isHidden)

    controller.searchBarTextDidBeginEditing(searchBar)
    controller.searchBar(searchBar, textDidChange: "Cafe")
    controller.searchBarTextDidEndEditing(searchBar)
    XCTAssertEqual(viewModel.state, .searching)

    manager.categories.removeLast()
    viewModel.onRecentlyDeletedBookmarksCategoriesChanged()
    XCTAssertEqual(viewModel.state, .searching)
    XCTAssertFalse(toolBar.isHidden)
    XCTAssertEqual(toolBar.items?.compactMap(\.title), [L("recover_all"), L("delete_all")])
  }
}
