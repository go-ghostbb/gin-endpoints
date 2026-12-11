package com.ghostbb.ginendpoints.analysis

import com.ghostbb.ginendpoints.GinFixtureTestCase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.openapi.command.WriteCommandAction

/**
 * 效能測試：產生一個「N 個 package、每個 package 有 M 條路由」的合成專案，量測完整分析耗時。
 *
 * 每個 package 的寫法刻意涵蓋最花時間的情況：
 *   - group 從 main 透過函式參數傳進來（需要 Find Usages 找呼叫點）
 *   - 再往下傳給私有函式，參數型別是 interface（gin.IRouter）
 *   - 一個 controller 透過 interface 呼叫註冊（需要 implements 搜尋）
 *
 * 一般 `./gradlew test` 只跑中等規模（[testMediumProject]）當作回歸檢查；
 * 規模曲線要另外開：`./gradlew test --tests '*GinPerformanceTest*' -PginPerfScaling=true`
 * 結果以 `PERF|...` 開頭印在 stdout（存在 build/test-results/test 目錄下的 XML 報告裡）。
 */
class GinPerformanceTest : GinFixtureTestCase() {

    fun testMediumProject() {
        val root = setUpProject("example.com/perf")
        generate(root, packages = 50, routesPerPackage = 10)

        val index = analyse()
        report("medium", index.stats)
        assertEquals(50 * (10 + 2), index.routes.size)
        val incomplete = index.routes.filter { !it.complete }
        assertTrue("all prefixes should resolve, but: ${incomplete.take(5).map { "${it.method} ${it.path}" }}", incomplete.isEmpty())
        assertTrue(index.routes.any { it.path == "/api/mod7/r3" })
        assertTrue(index.routes.any { it.path == "/api/mod7/sub/x" })
        assertTrue(index.routes.any { it.path == "/api/ctl/ctl7" })
    }

    fun testScaling() {
        if (System.getProperty("gin.perf.scaling") != "true") return
        val root = setUpProject("example.com/perf")
        for (packages in listOf(25, 50, 100, 200, 400)) {
            generate(root, packages, routesPerPackage = 10)

            // 1) 冷啟動：程式碼剛變動過，整份重算
            val coldIndex = analyse()
            report("cold n=$packages", coldIndex.stats)
            assertEquals(packages * (10 + 2), coldIndex.routes.size)
            assertTrue(coldIndex.routes.all { it.complete })

            // 2) 快取命中：程式碼沒變，直接拿快取
            val warmStart = System.nanoTime()
            analyse()
            println("PERF|cached n=$packages|${(System.nanoTime() - warmStart) / 1_000}us")

            // 3) 編輯一個檔案後重算（模擬使用者打字後停下來）
            touch(root.findFileByRelativePath("mod0/routes.go")!!)
            val edited = analyse()
            report("after-edit n=$packages", edited.stats)
            assertEquals(coldIndex.signatures(), edited.signatures())
        }
    }

    // ------------------------------------------------------------ 合成專案

    private fun generate(root: VirtualFile, packages: Int, routesPerPackage: Int) {
        for (i in 0 until packages) {
            if (root.findFileByRelativePath("mod$i/routes.go") != null) continue
            val routes = (0 until routesPerPackage).joinToString("\n") { j -> "\tgrp.GET(\"/r$j\", h.List)" }
            addGoFile(
                "mod$i/routes.go",
                """
                |package mod$i
                |
                |import "github.com/gin-gonic/gin"
                |
                |type Handler struct{}
                |
                |func (h *Handler) List(c *gin.Context) {}
                |
                |func Register(g *gin.RouterGroup) {
                |	h := &Handler{}
                |	grp := g.Group("/mod$i")
                |$routes
                |	registerSub(grp.Group("/sub"))
                |}
                |
                |func registerSub(g gin.IRouter) {
                |	g.POST("/x", func(c *gin.Context) {})
                |}
                |
                |type Controller struct{}
                |
                |func (Controller) Register(g *gin.RouterGroup) {
                |	g.GET("/ctl$i", func(c *gin.Context) {})
                |}
                """.trimMargin(),
            )
        }

        val imports = (0 until packages).joinToString("\n") { "\tm$it \"example.com/perf/mod$it\"" }
        val registers = (0 until packages).joinToString("\n") { "\tm$it.Register(api)" }
        val controllers = (0 until packages).joinToString(", ") { "m$it.Controller{}" }
        val main = """
            |package main
            |
            |import (
            |	"github.com/gin-gonic/gin"
            |$imports
            |)
            |
            |type Controller interface {
            |	Register(g *gin.RouterGroup)
            |}
            |
            |func main() {
            |	r := gin.Default()
            |	api := r.Group("/api")
            |$registers
            |	for _, c := range []Controller{$controllers} {
            |		c.Register(api.Group("/ctl"))
            |	}
            |}
        """.trimMargin()
        val existing = root.findChild("main.go")
        if (existing == null) addGoFile("main.go", main) else replaceText(existing, main)
    }

    private fun replaceText(file: VirtualFile, text: String) {
        val document = PsiDocumentManager.getInstance(project)
            .getDocument(PsiManager.getInstance(project).findFile(file)!!)!!
        WriteCommandAction.runWriteCommandAction(project) { document.setText(text) }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
    }

    /** 在檔案結尾加一行註解：會讓 Go 的修改計數增加，快取因此失效。 */
    private fun touch(file: VirtualFile) {
        val document = PsiDocumentManager.getInstance(project)
            .getDocument(PsiManager.getInstance(project).findFile(file)!!)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(document.textLength, "\n// edited\n")
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
    }

    private fun report(label: String, s: GinStats) {
        println(
            "PERF|$label|files=${s.candidateFiles}|routes=${s.routes}|total=${s.totalMillis}ms|scan=${s.scanMillis}ms" +
                "|searches=${s.searches}|search=${s.searchMillis}ms ${s.searchBreakdown}|steps=${s.resolverSteps}" +
                "|memo=${s.memoEntries}",
        )
    }
}
