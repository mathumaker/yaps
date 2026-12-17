package io.github.mathumaker.yaps.core.model

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Test

class ScannerModelsTest {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun normalizedQuad_areaConvexityAndIou() {
        val outer = NormalizedQuad(
            topLeft = NormalizedPoint(0.1f, 0.1f),
            topRight = NormalizedPoint(0.9f, 0.1f),
            bottomRight = NormalizedPoint(0.9f, 0.9f),
            bottomLeft = NormalizedPoint(0.1f, 0.9f),
        )
        val inner = NormalizedQuad(
            topLeft = NormalizedPoint(0.3f, 0.3f),
            topRight = NormalizedPoint(0.7f, 0.3f),
            bottomRight = NormalizedPoint(0.7f, 0.7f),
            bottomLeft = NormalizedPoint(0.3f, 0.7f),
        )
        assertThat(outer.isConvex()).isTrue()
        assertThat(outer.area()).isWithin(0.001f).of(0.64f)
        assertThat(outer.iouWith(outer)).isWithin(0.001f).of(1.0f)
        // Inner area = 0.16, outer area = 0.64 -> IoU = 0.16 / 0.64 = 0.25
        assertThat(outer.iouWith(inner)).isWithin(0.005f).of(0.25f)
    }

    @Test
    fun pageEntry_pipelineHashChangesOnAnyRelevantEdit() {
        val base = PageEntry(
            pageId = "pg_1",
            order = 0,
            sourceFile = "source/img_1.jpg",
            crop = CropData(
                activeCandidateId = "c0",
                candidates = listOf(
                    CropCandidate("c0", CandidateSource.MULTI_CHANNEL_PRIMARY, CandidateColorToken.CANDIDATE_CYAN, 0.95f, NormalizedQuad.DEFAULT_INSET),
                ),
            ),
        )
        val h1 = base.computePipelineHash()
        val hFilter = base.copy(filter = FilterConfig(DocumentFilterId.WHITEBOARD)).computePipelineHash()
        val hDeshadow = base.copy(filter = FilterConfig(DocumentFilterId.ORIGINAL, deshadowEnabled = true)).computePipelineHash()
        val hRefine = base.copy(refine = FingerRefineData(enabled = true, maskVersion = 1)).computePipelineHash()
        val hRot = base.copy(rotationDegrees = 90).computePipelineHash()
        assertThat(h1).isNotEqualTo(hFilter)
        assertThat(h1).isNotEqualTo(hDeshadow)
        assertThat(h1).isNotEqualTo(hRefine)
        assertThat(h1).isNotEqualTo(hRot)
        assertThat(base.computePipelineHash()).isEqualTo(h1)
        assertThat(DocumentFilterId.primaryFilters).doesNotContain(DocumentFilterId.DEEP_DESHADOW)
    }

    @Test
    fun legacyManifestJson_withoutNewFields_deserializesCleanlyWithDefaults() {
        val legacyJson = """
            {
              "schemaVersion": 1,
              "projectId": "proj_legacy",
              "name": "Legacy Scan",
              "createdAt": "2026-12-06T20:51:00+05:30",
              "updatedAt": "2026-12-06T20:55:00+05:30",
              "pages": [
                {
                  "pageId": "pg_0001",
                  "order": 0,
                  "sourceFile": "source/img_0001.jpg",
                  "refine": { "enabled": true, "method": "FAST_PAPER_FILL", "maskFile": "processed/masks/m1.png", "maskVersion": 2 },
                  "filter": { "filterId": "MAGIC_COLOR", "intensity": 1.0 }
                }
              ]
            }
        """.trimIndent()
        val decoded = json.decodeFromString(ProjectManifest.serializer(), legacyJson)
        assertThat(decoded.pages).hasSize(1)
        val page = decoded.pages.first()
        assertThat(page.refine.maskManuallyEdited).isFalse()
        assertThat(page.refine.maskQuad).isNull()
        // Not recorded on legacy pages: callers fall back to the page's own rotation.
        assertThat(page.refine.maskRotationDegrees).isNull()
        // Pages from before Isolate Content have an empty content mask.
        assertThat(page.content).isEqualTo(FingerRefineData())
        assertThat(page.filter.deshadowEnabled).isFalse()
        assertThat(page.crop.dewarpMesh).isNull()
    }

    @Test
    fun dewarpMeshData_cropUvSlidingRotationAndPipelineHash() {
        val baseQuad = NormalizedQuad(
            topLeft = NormalizedPoint(0.10f, 0.10f),
            topRight = NormalizedPoint(0.90f, 0.10f),
            bottomRight = NormalizedPoint(0.90f, 0.90f),
            bottomLeft = NormalizedPoint(0.10f, 0.90f),
        )
        val mesh = DewarpMeshData.fromQuad(baseQuad, rotationDegrees = 0, cols = 5, rows = 7)
        assertThat(mesh.isValid()).isTrue()

        // Midpoint evaluates to (0.5, 0.5)
        val center = mesh.evaluateCropped(0.5f, 0.5f)
        assertThat(center.x).isWithin(0.001f).of(0.50f)
        assertThat(center.y).isWithin(0.001f).of(0.50f)

        // Sliding top edge v0 = 0.25 trims top boundary inward along the mesh
        val trimmed = mesh.copy(cropUv = NormalizedUvRect(0f, 0.25f, 1f, 1f))
        assertThat(trimmed.evaluateCropped(0.5f, 0f).y).isWithin(0.002f).of(0.30f)

        // Sliding edges OUTWARD (u0 = -0.10, u1 = 1.10) extrapolates cleanly past [0, 1] into outer margins!
        val expanded = mesh.copy(cropUv = NormalizedUvRect(-0.10f, -0.05f, 1.10f, 1.05f))
        assertThat(expanded.evaluateCropped(0f, 0.5f).x).isWithin(0.005f).of(0.02f)
        assertThat(expanded.evaluateCropped(1f, 0.5f).x).isWithin(0.005f).of(0.98f)
        assertThat(expanded.evaluateCropped(0.5f, 0f).y).isWithin(0.005f).of(0.06f)
        assertThat(expanded.evaluateCropped(0.5f, 1f).y).isWithin(0.005f).of(0.94f)

        // Manual topBend bows midpoint downward while keeping corners fixed
        val bent = mesh.copy(topBend = NormalizedPoint(0f, 0.05f))
        assertThat(bent.evaluateCropped(0.5f, 0f).y).isWithin(0.002f).of(0.15f)
        assertThat(bent.evaluateCropped(0f, 0f).y).isWithin(0.002f).of(0.10f)
        assertThat(bent.evaluateCropped(1f, 0f).y).isWithin(0.002f).of(0.10f)

        // 90 CW rotation maps old bottom-left to new top-left
        val rot90 = mesh.rotated90Cw()
        assertThat(rot90.cols).isEqualTo(7)
        assertThat(rot90.rows).isEqualTo(5)
        assertThat(rot90.evaluateCropped(0f, 0f).x).isWithin(0.002f).of(0.10f)
        assertThat(rot90.evaluateCropped(0f, 0f).y).isWithin(0.002f).of(0.90f)

        // Pipeline hash reacts to dewarpMesh and cropUv edits
        val entry = PageEntry(pageId = "pg_1", order = 0, sourceFile = "source/a.jpg")
        val hFlat = entry.computePipelineHash()
        val hMesh = entry.copy(crop = entry.crop.copy(dewarpMesh = mesh)).computePipelineHash()
        val hTrim = entry.copy(crop = entry.crop.copy(dewarpMesh = trimmed)).computePipelineHash()
        assertThat(hMesh).isNotEqualTo(hFlat)
        assertThat(hTrim).isNotEqualTo(hMesh)
    }

    @Test
    fun projectManifest_roundTripSerializationWith1200Pages() {
        val pages = (0 until 1200).map { i ->
            PageEntry(
                pageId = "pg_%04d".format(i),
                order = i,
                isDeleted = i % 50 == 0,
                sourceFile = "source/img_%04d.jpg".format(i),
            )
        }
        val manifest = ProjectManifest(
            projectId = "proj_large",
            name = "Large Book Scan",
            createdAt = "2026-12-06T19:00:00+05:30",
            updatedAt = "2026-12-06T19:05:00+05:30",
            pages = pages,
        )
        val encoded = json.encodeToString(ProjectManifest.serializer(), manifest)
        val decoded = json.decodeFromString(ProjectManifest.serializer(), encoded)
        assertThat(decoded.pages).hasSize(1200)
        assertThat(decoded.activePages()).hasSize(1176)
        assertThat(decoded.deletedPages()).hasSize(24)
    }

    @Test
    fun maskLayers_shareOnePageModel_andOnlyAUsedContentMaskChangesTheHash() {
        val page = PageEntry(pageId = "pg_0001_ab12cd", order = 0, sourceFile = "source/a.jpg")
        assertThat(MaskLayer.FINGERS.maskRelPath(page.pageId)).isEqualTo("processed/masks/mask_pg_0001_ab12cd.png")
        assertThat(MaskLayer.CONTENT.maskRelPath(page.pageId)).isEqualTo("processed/masks/content_pg_0001_ab12cd.png")

        val withContent = page.updateMask(MaskLayer.CONTENT) {
            it.copy(enabled = true, maskFile = MaskLayer.CONTENT.maskRelPath(page.pageId), maskVersion = 1)
        }
        assertThat(withContent.refine).isEqualTo(page.refine)
        assertThat(withContent.mask(MaskLayer.CONTENT).enabled).isTrue()
        assertThat(withContent.maskFiles()).containsExactly("processed/masks/content_pg_0001_ab12cd.png")

        // Existing renders stay valid: an unused content mask leaves the pipeline hash unchanged.
        assertThat(page.copy(content = FingerRefineData()).computePipelineHash()).isEqualTo(page.computePipelineHash())
        assertThat(withContent.computePipelineHash()).isNotEqualTo(page.computePipelineHash())
        assertThat(withContent.updateMask(MaskLayer.CONTENT) { it.copy(maskVersion = 2) }.computePipelineHash())
            .isNotEqualTo(withContent.computePipelineHash())
    }
}
