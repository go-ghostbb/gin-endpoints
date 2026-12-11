package router

import "github.com/gin-gonic/gin"

// ---- struct 欄位保存 group ----

type AdminRouter struct {
	group *gin.RouterGroup
}

func NewAdminRouter(g *gin.RouterGroup) *AdminRouter {
	return &AdminRouter{group: g}
}

func (a *AdminRouter) Register() {
	a.group.GET("/dashboard", a.dashboard) // → /admin/dashboard
	users := a.group.Group("/users")
	users.DELETE("/:id", a.dashboard) // → /admin/users/:id
}

func (a *AdminRouter) dashboard(c *gin.Context) {}

// ---- 透過 interface 註冊 ----

type Controller interface {
	Register(g *gin.RouterGroup)
}

type orderController struct{}

func (orderController) Register(g *gin.RouterGroup) {
	g.GET("/orders", func(c *gin.Context) {}) // → /internal/v1/orders
}

type payController struct{}

func (payController) Register(g *gin.RouterGroup) {
	pay := g.Group("/pay")
	pay.POST("/notify", func(c *gin.Context) {}) // → /internal/v1/pay/notify
}

func Controllers() []Controller {
	return []Controller{orderController{}, payController{}}
}

// ---- 干擾項：同名、同參數數量，但參數型別不同的 interface ----
// orderController / payController 沒有實作 Seeder，
// 所以 s.Register("/decoy") 不能被當成 Controller.Register 的呼叫點（不應出現 /decoy/... 路由）。

type Seeder interface {
	Register(name string)
}

type dbSeeder struct{}

func (dbSeeder) Register(name string) {}

func Seed(s Seeder) {
	s.Register("/decoy")
}
