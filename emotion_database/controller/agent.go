package controller

import (
	"context"
	"net/http"
	"strconv"
	"strings"
	"time"

	"emotion_database/agent"
	"emotion_database/service"

	"github.com/gin-gonic/gin"
)

func (h EmotionHandler) Turn(engine agent.Engine) gin.HandlerFunc {
	return func(c *gin.Context) {
		ctx, cancel := context.WithTimeout(c.Request.Context(), 10*time.Second)
		defer cancel()
		d, ok := h.device(c, ctx)
		if !ok {
			return
		}
		var input struct {
			service.Event
			SessionKey string `json:"session_key" binding:"required,max=80"`
		}
		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 128<<10)
		if c.ShouldBindJSON(&input) != nil {
			failure(c, service.ErrInvalid)
			return
		}
		run, err := h.Service.Turn(ctx, d, input.SessionKey, input.Event, engine)
		if err != nil {
			failure(c, err)
			return
		}
		c.JSON(200, run)
	}
}

func parseID(c *gin.Context) (uint, bool) {
	id, err := strconv.ParseUint(c.Param("id"), 10, 63)
	if err != nil || id == 0 {
		failure(c, service.ErrInvalid)
		return 0, false
	}
	return uint(id), true
}

func (h EmotionHandler) Run(c *gin.Context) {
	id, ok := parseID(c)
	if !ok {
		return
	}
	run, err := h.Service.Store.Run(c.Request.Context(), c.GetUint("user_id"), id)
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, run)
}

func (h EmotionHandler) Remember(c *gin.Context) {
	var input struct {
		InteractionID uint   `json:"interaction_id" binding:"required"`
		Content       string `json:"content" binding:"required,max=160"`
	}
	if c.ShouldBindJSON(&input) != nil || strings.TrimSpace(input.Content) == "" {
		failure(c, service.ErrInvalid)
		return
	}
	note, err := h.Service.Store.Remember(c.Request.Context(), c.GetUint("user_id"), input.InteractionID, strings.TrimSpace(input.Content))
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(201, note)
}

func (h EmotionHandler) Memories(c *gin.Context) {
	notes, err := h.Service.Store.Memories(c.Request.Context(), c.GetUint("user_id"))
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, notes)
}

func (h EmotionHandler) Forget(c *gin.Context) {
	id, ok := parseID(c)
	if !ok {
		return
	}
	if err := h.Service.Store.Forget(c.Request.Context(), c.GetUint("user_id"), id); err != nil {
		failure(c, err)
		return
	}
	c.Status(204)
}
func (h EmotionHandler) MemoryPreference(c *gin.Context) {
	var input struct {
		Paused *bool `json:"paused" binding:"required"`
	}
	if c.ShouldBindJSON(&input) != nil {
		failure(c, service.ErrInvalid)
		return
	}
	if err := h.Service.Store.PauseMemory(c.Request.Context(), c.GetUint("user_id"), *input.Paused); err != nil {
		failure(c, err)
		return
	}
	c.Status(204)
}
