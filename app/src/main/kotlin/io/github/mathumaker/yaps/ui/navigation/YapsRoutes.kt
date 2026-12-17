package io.github.mathumaker.yaps.ui.navigation

object YapsRoutes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val SETTINGS = "settings"
    const val PROJECT_DETAIL = "project/{projectId}"
    const val CLEAR_STORAGE = "project/{projectId}/clear"
    const val SCANNER = "scanner/{projectId}?replacePageId={replacePageId}&insertAt={insertAt}"
    const val EDITOR = "editor/{projectId}?tab={tab}&pageId={pageId}"

    fun projectDetail(projectId: String) = "project/$projectId"
    fun clearStorage(projectId: String) = "project/$projectId/clear"
    fun scanner(projectId: String, replacePageId: String = "", insertAt: Int = -1): String {
        val params = buildList {
            if (replacePageId.isNotBlank()) add("replacePageId=$replacePageId")
            if (insertAt >= 0) add("insertAt=$insertAt")
        }
        return if (params.isEmpty()) "scanner/$projectId" else "scanner/$projectId?${params.joinToString("&")}"
    }
    fun editor(projectId: String, tab: String = "CROP", pageId: String = "") =
        "editor/$projectId?tab=$tab&pageId=$pageId"
}
