package io.github.mathumaker.yaps.ui.navigation

object YapsRoutes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val SETTINGS = "settings"
    const val PROJECT_DETAIL = "project/{projectId}"
    const val CLEAR_STORAGE = "project/{projectId}/clear"
    const val SCANNER = "scanner/{projectId}?replacePageId={replacePageId}"
    const val EDITOR = "editor/{projectId}?tab={tab}&pageId={pageId}"

    fun projectDetail(projectId: String) = "project/$projectId"
    fun clearStorage(projectId: String) = "project/$projectId/clear"
    fun scanner(projectId: String, replacePageId: String = "") =
        if (replacePageId.isBlank()) "scanner/$projectId" else "scanner/$projectId?replacePageId=$replacePageId"
    fun editor(projectId: String, tab: String = "CROP", pageId: String = "") =
        "editor/$projectId?tab=$tab&pageId=$pageId"
}
