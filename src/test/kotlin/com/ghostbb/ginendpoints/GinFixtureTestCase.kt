package com.ghostbb.ginendpoints

import com.ghostbb.ginendpoints.analysis.GinRoute
import com.ghostbb.ginendpoints.analysis.GinRouteIndex
import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.goide.project.GoModuleSettings
import com.goide.project.GoProjectLibrariesService
import com.goide.sdk.GoSdk
import com.goide.sdk.GoSdkService
import com.goide.vgo.configuration.VgoProjectSettings
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.VfsTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * 整合測試的共用基底：建立一個「真的會被 Go plugin 解析」的 Go 專案，再跑路由分析。
 *
 * Go plugin 沒有公開它自己的測試框架，所以用平台通用的 [BasePlatformTestCase]，
 * 再用 GOPATH 模式把 import 接起來（Go modules 模式需要執行 go 指令下載相依，測試環境做不到）：
 *
 *   testData/goroot/                    ← Go SDK（GOROOT）：fmt、net/http、path 的假套件
 *   testData/gopath/                    ← GOPATH 1（外部函式庫）：gin 假套件，只有型別與方法簽章
 *   <暫存目錄>/                          ← GOPATH 2
 *     src/<importPath>/                 ← 被分析的專案（例如直接複製 samples/gin-demo），設為 content root
 *
 * 專案放在 GOPATH 2 下、路徑等於它的 import path，所以
 * `import "example.com/gin-demo/internal/user"` 也能解析。
 *
 * 為什麼用真實的暫存目錄：BasePlatformTestCase 預設的記憶體檔案系統（temp://）
 * 在 GOPATH 模式下無法解析跨 package 的成員（例如 `user.RegisterRoutes`）。
 */
abstract class GinFixtureTestCase : BasePlatformTestCase() {

    private var workDir: Path? = null
    private var contentRoot: VirtualFile? = null

    /** Gradle 執行測試時，工作目錄是專案根目錄。 */
    override fun getTestDataPath(): String = Path.of("src/test/testData").toAbsolutePath().toString()

    override fun setUp() {
        super.setUp()
        GoModuleSettings.getInstance(module).isGoSupportEnabled = true
    }

    /** 測試共用同一個輕量專案，所以每個測試結束都要把設定還原。 */
    override fun tearDown() {
        try {
            contentRoot?.let { PsiTestUtil.removeContentEntry(module, it) }
            GoProjectLibrariesService.getInstance(project).apply {
                setLibraryRootUrls(emptyList())
                isIndexEntireGopath = false
            }
            GoSdkService.getInstance(project).setSdk(GoSdk.NULL)
            VgoProjectSettings.getInstance(project).isIntegrationEnabled = true
            workDir?.toFile()?.deleteRecursively()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /**
     * 建立測試專案並設定 SDK / GOPATH。
     *
     * @param importPath 專案的 import path，例如 `example.com/gin-demo`
     * @param sample 要複製的 samples/ 子目錄；null 代表建立空專案，再用 [addGoFile] 加檔案
     * @return 專案根目錄
     */
    protected fun setUpProject(importPath: String, sample: String? = null): VirtualFile {
        val work = FileUtil.createTempDirectory("gin-endpoints-test", null, true).toPath()
        workDir = work
        val projectDir = work.resolve("src").resolve(importPath).createDirectories()
        if (sample != null) copySample(Path.of("samples", sample).toAbsolutePath(), projectDir)

        val local = LocalFileSystem.getInstance()
        val goroot = local.refreshAndFindFileByNioFile(Path.of(testDataPath, "goroot"))!!
        val libraries = local.refreshAndFindFileByNioFile(Path.of(testDataPath, "gopath"))!!
        val gopath = local.refreshAndFindFileByNioFile(work)!!
        // 虛擬檔案系統會快取檔案內容；強制重新讀取，避免改了 testData 卻讀到舊內容
        VfsUtil.markDirtyAndRefresh(false, true, true, goroot, libraries, gopath)
        val root = local.findFileByNioFile(projectDir)!!

        GoSdkService.getInstance(project).setSdk(GoSdk.fromUrl(goroot.url))
        // 關掉 Go modules 整合，import 才會照 GOPATH 解析
        VgoProjectSettings.getInstance(project).isIntegrationEnabled = false
        GoProjectLibrariesService.getInstance(project).apply {
            // 對應 Settings → Go → GOPATH →「Index entire GOPATH」；不開的話 GOPATH 裡的套件不會被索引
            isIndexEntireGopath = true
            setLibraryRootUrls(libraries.url, gopath.url)
        }
        PsiTestUtil.addContentRoot(module, root)
        contentRoot = root
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        return root
    }

    /** 複製範例專案（略過 go.mod / go.sum：留著會讓 Go plugin 改走 Go modules 模式）。 */
    private fun copySample(source: Path, target: Path) {
        Files.walk(source).use { paths ->
            for (path in paths) {
                if (path.name == "go.mod" || path.name == "go.sum") continue
                val dest = target.resolve(source.relativize(path).toString())
                if (path.isDirectory()) dest.createDirectories() else path.copyTo(dest, overwrite = true)
            }
        }
    }

    /** 在專案裡新增一個 Go 檔（路徑相對於專案根目錄）。 */
    protected fun addGoFile(relativePath: String, text: String): VirtualFile {
        val root = contentRoot ?: error("call setUpProject() first")
        val file = VfsTestUtil.createFile(root, relativePath, text.trimIndent())
        IndexingTestUtil.waitUntilIndexesAreReady(project)
        return file
    }

    protected fun analyse(): GinRouteIndex = GinRouteService.getInstance(project).getIndex()

    /** 路由轉成好比對的字串集合，例如 `GET /api/v1/users/:id`。 */
    protected fun GinRouteIndex.signatures(): Set<String> =
        routes.map { it.signature() }.toSortedSet()

    protected fun GinRoute.signature(): String = "$method $path"
}
