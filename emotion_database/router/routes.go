package router

import (
	"context"
	"time"

	"emotion_database/agent"
	"emotion_database/config"
	"emotion_database/controller"
	"emotion_database/database"
	"emotion_database/middleware"
	"emotion_database/provider"
	"emotion_database/realtime"
	"emotion_database/repository"
	"emotion_database/service"

	"github.com/gin-gonic/gin"
)

func CORSMiddleware() gin.HandlerFunc {
	return func(c *gin.Context) {
		c.Writer.Header().Set("Access-Control-Allow-Origin", "*")
		c.Writer.Header().Set("Access-Control-Allow-Headers", "Content-Type, Authorization")
		c.Writer.Header().Set("Access-Control-Allow-Methods", "POST, GET, OPTIONS, PUT, DELETE")

		if c.Request.Method == "OPTIONS" {
			c.AbortWithStatus(204)
			return
		}

		c.Next()
	}
}

func SetupRouter() *gin.Engine { return WithHub(realtime.New()) }
func WithHub(hub *realtime.Hub) *gin.Engine {
	r := gin.Default()
	r.Use(CORSMiddleware())

	cfg := config.Get()
	var embedder agent.Embedder
	var chat agent.Model
	if cfg.AgentMode == "mock" {
		chat = agent.MockModel{}
	}
	if cfg.EmbeddingMode == "mock" {
		embedder = agent.MockEmbedder{}
	}
	if cfg.AgentMode == "compatible" || cfg.EmbeddingMode == "compatible" {
		client, err := provider.New(cfg.ModelBaseURL, cfg.ModelAPIKey, cfg.ChatModel, cfg.EmbeddingModel)
		if err != nil {
			panic(err)
		}
		if cfg.AgentMode == "compatible" {
			chat = client
		}
		if cfg.EmbeddingMode == "compatible" {
			embedder = client
		}
	}
	h := controller.EmotionHandler{Hub: hub, Service: service.Emotion{Store: repository.Store{DB: database.DB, Embedder: embedder}}}
	r.GET("/healthz", func(c *gin.Context) {
		ctx, cancel := context.WithTimeout(c.Request.Context(), 2*time.Second)
		defer cancel()
		pool, err := database.DB.DB()
		if err != nil || pool.PingContext(ctx) != nil {
			c.Status(503)
			return
		}
		c.JSON(200, gin.H{"status": "ok"})
	})
	r.POST("/api/emotion/upload", h.Upload)
	api := r.Group("/api", middleware.AuthMiddleware())
	engine := agent.Engine{Model: chat, Timeout: 8 * time.Second}
	r.GET("/api/device/ws", h.Socket(engine))
	if chat != nil {
		r.POST("/api/agent/turns", h.Turn(engine))
	}
	api.GET("/agent/runs/:id", h.Run)
	api.GET("/agent/memories", h.Memories)
	api.PUT("/agent/memory-preference", h.MemoryPreference)
	api.POST("/agent/memories", h.Remember)
	api.DELETE("/agent/memories/:id", h.Forget)
	api.POST("/devices", h.Bind)
	api.DELETE("/devices/:id", h.Revoke)
	api.GET("/emotion/all", h.History)
	api.GET("/reports/:date", h.Daily)
	api.POST("/reports/:date/retry", h.RetryReport)
	api.GET("/devices/:id/status", h.DeviceStatus)
	api.GET("/emotion-years", h.Years)
	api.GET("/emotions/dominant", h.Dominant)

	user := r.Group("/user")
	{
		user.POST("/register", controller.Register)
		user.POST("/login", controller.Login)
	}

	protected := r.Group("/log")
	protected.Use(middleware.AuthMiddleware())
	{
		protected.GET("/user/profile", controller.GetProfile)
		protected.PUT("/user/profile", controller.UpdateProfile)
		protected.POST("/community/post", controller.CreateCommunityPost)
		protected.GET("/community/posts", controller.GetCommunityPosts)
		protected.GET("/user/lastInteraction", h.Latest)
	}

	return r
}
