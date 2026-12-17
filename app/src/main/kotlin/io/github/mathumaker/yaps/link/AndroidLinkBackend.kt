package io.github.mathumaker.yaps.link

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.mathumaker.yaps.BuildConfig
import io.github.mathumaker.yaps.core.link.LinkFileStore
import io.github.mathumaker.yaps.core.link.ManifestTx
import io.github.mathumaker.yaps.core.link.PhoneLinkBackend
import io.github.mathumaker.yaps.core.link.PhoneProject
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.domain.PagePipelineOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** The phone app's side of PC Link: projects come from [ProjectRepository], hooks from the editor. */
@Singleton
class AndroidLinkBackend @Inject constructor(
    @ApplicationContext private val context: Context,
    private val projectRepository: ProjectRepository,
    private val editorRegistry: LinkEditorRegistry,
    // Provider: the link server starts with the app; build the CV pipeline only when a PC checks in.
    private val orchestrator: Provider<PagePipelineOrchestrator>,
) : PhoneLinkBackend {

    /** Random per-install id (no hardware identifiers), so the PC can tell phones apart. */
    override val deviceId: String by lazy {
        val f = File(context.filesDir, "link_device_id")
        f.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: UUID.randomUUID().toString().also { f.writeText(it) }
    }

    override val appVersion: String = BuildConfig.VERSION_NAME

    override val files: LinkFileStore get() = projectRepository.linkFileStore

    override suspend fun listProjects(): List<PhoneProject> =
        projectRepository.listLinkProjects().map { PhoneProject(it.projectId, it.folderName, it.manifest) }

    override suspend fun findProject(projectId: String): PhoneProject? =
        projectRepository.findLinkProject(projectId)?.let { PhoneProject(it.projectId, it.folderName, it.manifest) }

    override suspend fun quiesce(projectId: String) {
        editorRegistry.quiesce(projectId)
    }

    override suspend fun <T> transact(
        projectId: String,
        block: suspend (ProjectManifest) -> ManifestTx<T>,
    ): T = projectRepository.transactManifest(projectId) { current ->
        val tx = block(current)
        tx.write to tx.result
    }

    override suspend fun createProject(name: String): PhoneProject {
        val manifest = projectRepository.createProject(name)
        val folder = projectRepository.getProjectFolderName(manifest.projectId)
            ?: error("New scan ${manifest.projectId} has no folder")
        return PhoneProject(manifest.projectId, folder, manifest)
    }

    override suspend fun afterCheckin(projectId: String) {
        orchestrator.get().clearEphemeralRefinedCache(projectId)
        projectRepository.refreshAfterExternalChange(projectId)
        withContext(Dispatchers.Main) { editorRegistry.afterCheckin(projectId) }
    }

    override fun nowIso(): String = Instant.now().toString()
}
