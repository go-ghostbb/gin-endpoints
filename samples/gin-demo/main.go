package main

import (
	"fmt"
	"net/http"

	"github.com/gin-gonic/gin"

	"example.com/gin-demo/internal/router"
	"example.com/gin-demo/internal/user"
)

const apiPrefix = "/api"

func main() {
	r := gin.Default()

	// 1. 直接在 engine 上註冊
	r.GET("/health", health) // → /health

	// 2. 區域變數 group + block 寫法
	api := r.Group(apiPrefix)
	{
		v1 := api.Group("/v1")
		v1.GET("/ping", health) // → /api/v1/ping

		// 3. group 透過函式參數傳入其他 package
		user.RegisterRoutes(v1.Group("/users")) // → /api/v1/users/...

		// 4. 同一個註冊函式掛在多個 group 下
		registerCommon(v1)
		registerCommon(api.Group("/v2"))
	}

	// 5. 經由 struct 欄位 + constructor 保存 group
	admin := router.NewAdminRouter(r.Group("/admin"))
	admin.Register() // → /admin/...

	// 6. 經由 interface 呼叫（for range controllers）
	internal := r.Group(fmt.Sprintf("/%s/%s", "internal", "v1"))
	for _, c := range router.Controllers() {
		c.Register(internal) // → /internal/v1/...
	}

	// 7. 函式回傳 group
	ops := newOpsGroup(r)
	ops.Handle(http.MethodPost, "/restart", health) // → /ops/restart
	ops.Match([]string{http.MethodGet, http.MethodHead}, "/status", health)

	// 8. 串接 + Use
	r.Group("/chain").Use(gin.Logger()).GET("/x", health) // → /chain/x

	// 9. 靜態檔案
	r.Static("/assets", "./assets") // → /assets/*filepath
	r.StaticFile("/favicon.ico", "./favicon.ico")

	// 10. 匿名函式（立即呼叫 / 指派給變數）
	func(g *gin.RouterGroup) {
		g.DELETE("/cache", health) // → /debug/cache
	}(r.Group("/debug"))

	registerHooks := func(g *gin.RouterGroup) {
		g.POST("/github", health) // → /hooks/github
	}
	registerHooks(r.Group("/hooks"))

	_ = r.Run(":8080")
}

func registerCommon(g *gin.RouterGroup) {
	g.GET("/version", health) // → /api/v1/version, /api/v2/version
}

func newOpsGroup(e *gin.Engine) *gin.RouterGroup {
	return e.Group("/ops")
}

func health(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{"ok": true})
}
