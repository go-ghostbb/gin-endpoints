package user

import "github.com/gin-gonic/gin"

const idParam = "/:id"

type Handler struct{}

func (h *Handler) List(c *gin.Context)   {}
func (h *Handler) Get(c *gin.Context)    {}
func (h *Handler) Create(c *gin.Context) {}

// RegisterRoutes 只拿到 group，看不到前綴：內建 Endpoints 在這裡會顯示成 "/"、"/:id"
func RegisterRoutes(g *gin.RouterGroup) {
	h := &Handler{}
	g.GET("", h.List)        // → /api/v1/users
	g.GET(idParam, h.Get)    // → /api/v1/users/:id
	g.POST("/", h.Create)    // → /api/v1/users/
	registerProfile(g.Group(idParam + "/profile"))
}

func registerProfile(g gin.IRouter) {
	g.PUT("", func(c *gin.Context) {}) // → /api/v1/users/:id/profile
}
