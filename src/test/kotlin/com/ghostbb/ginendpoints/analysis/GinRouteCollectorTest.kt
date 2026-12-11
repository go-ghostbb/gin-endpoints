package com.ghostbb.ginendpoints.analysis

import com.ghostbb.ginendpoints.GinFixtureTestCase
import com.goide.psi.GoCallExpr
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil

/**
 * 路由分析的整合測試：在真的 Go 專案上跑 [GinRouteCollector]，比對推導出的完整路徑。
 *
 * 執行：`./gradlew test`，或在 IDE 中點類別旁的綠色箭頭。
 */
class GinRouteCollectorTest : GinFixtureTestCase() {

    /**
     * samples/gin-demo 涵蓋所有支援的寫法，每一行註冊旁的註解就是預期結果。
     * 改了範例專案，記得同步更新這份清單。
     */
    fun testGinDemoSample() {
        setUpProject("example.com/gin-demo", sample = "gin-demo")
        val index = analyse()

        assertEquals(
            sortedSetOf(
                // 1. 直接在 engine 上註冊
                "GET /health",
                // 2. 區域變數 group
                "GET /api/v1/ping",
                // 3. group 透過函式參數傳到其他 package，再往下傳 IRouter
                "GET /api/v1/users",
                "GET /api/v1/users/:id",
                "POST /api/v1/users/",
                "PUT /api/v1/users/:id/profile",
                // 4. 同一個註冊函式掛在兩個 group 下
                "GET /api/v1/version",
                "GET /api/v2/version",
                // 5. struct 欄位保存 group
                "GET /admin/dashboard",
                "DELETE /admin/users/:id",
                // 6. 透過 interface 呼叫（fmt.Sprintf 組出前綴）
                "GET /internal/v1/orders",
                "POST /internal/v1/pay/notify",
                // 7. 函式回傳 group；Handle / Match 指定 method
                "POST /ops/restart",
                "GET /ops/status",
                "HEAD /ops/status",
                // 8. 串接 Use
                "GET /chain/x",
                // 9. 靜態檔案（gin 同時註冊 GET 與 HEAD）
                "GET /assets/*filepath",
                "HEAD /assets/*filepath",
                "GET /favicon.ico",
                "HEAD /favicon.ico",
                // 10. 匿名函式
                "DELETE /debug/cache",
                "POST /hooks/github",
            ),
            index.signatures(),
        )
        assertTrue("every prefix should be resolved", index.routes.all { it.complete })
    }

    /**
     * 同名、同參數數量、但參數型別不同的 interface 方法（範例中的 Seeder.Register(name string)）
     * 不能被當成 Controller.Register 的呼叫點。
     * 舊的「名稱 + 參數數量」比對會把 `s.Register("/decoy")` 也算進來，多出 `/{?}/orders`、`/{?}/pay/notify`。
     */
    fun testInterfaceCallsAreMatchedByType() {
        setUpProject("example.com/gin-demo", sample = "gin-demo")
        val routes = analyse().routes
        assertEquals(listOf("/internal/v1/orders"), routes.map { it.path }.filter { it.endsWith("/orders") })
        assertEquals(listOf("/internal/v1/pay/notify"), routes.map { it.path }.filter { it.endsWith("/notify") })
    }

    /** 行尾提示靠 routesFor(call) 查「這一行註冊出哪些路由」；同一行可能對應多條。 */
    fun testRoutesForRegistrationCall() {
        val root = setUpProject("example.com/gin-demo", sample = "gin-demo")
        val index = analyse()
        val main = PsiManager.getInstance(project).findFile(root.findChild("main.go")!!)!!
        val calls = PsiTreeUtil.findChildrenOfType(main, GoCallExpr::class.java)

        val ping = calls.single { it.text == """v1.GET("/ping", health)""" }
        assertEquals(listOf("GET /api/v1/ping"), index.routesFor(ping).map { it.signature() })

        val version = calls.single { it.text == """g.GET("/version", health)""" }
        assertEquals(
            setOf("GET /api/v1/version", "GET /api/v2/version"),
            index.routesFor(version).map { it.signature() }.toSet(),
        )
    }

    /** 常數、字串相加、path.Join、fmt.Sprintf 組出的路徑。 */
    fun testStringExpressions() {
        setUpProject("example.com/app")
        addGoFile(
            "main.go",
            """
            package main

            import (
                "fmt"
                "path"

                "github.com/gin-gonic/gin"
            )

            const version = "v2"

            var base = "/api"

            func main() {
                r := gin.New()
                a := r.Group(base + "/" + version)
                a.GET(path.Join("/users", "list"), h)
                b := r.Group(fmt.Sprintf("/%s/%s", "svc", version))
                b.PATCH("/x", h)
            }

            func h(c *gin.Context) {}
            """,
        )
        assertEquals(sortedSetOf("GET /api/v2/users/list", "PATCH /svc/v2/x"), analyse().signatures())
    }

    /** 推導不出前綴時不丟掉路由，而是用 {?} 標示並設 complete = false。 */
    fun testUnresolvablePrefixIsMarkedIncomplete() {
        setUpProject("example.com/app")
        addGoFile(
            "routes.go",
            """
            package app

            import "github.com/gin-gonic/gin"

            // 沒有任何地方呼叫，所以不知道 g 的前綴
            func Register(g *gin.RouterGroup) {
                g.GET("/orphan", h)
            }

            func h(c *gin.Context) {}
            """,
        )
        val route = analyse().routes.single()
        assertEquals("GET", route.method)
        assertTrue(route.path, route.path.endsWith("/orphan") && route.path.contains("{"))
        assertFalse(route.complete)
    }

    /** 自己寫的同名方法（不是 gin 的）不算路由。 */
    fun testNonGinMethodsAreIgnored() {
        setUpProject("example.com/app")
        addGoFile(
            "main.go",
            """
            package main

            import "github.com/gin-gonic/gin"

            type client struct{}

            func (client) GET(url string, handler func()) {}

            func main() {
                var c client
                c.GET("/not-gin", nil)
                gin.Default().GET("/gin", nil)
            }
            """,
        )
        assertEquals(sortedSetOf("GET /gin"), analyse().signatures())
    }
}
