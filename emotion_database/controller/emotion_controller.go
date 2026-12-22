package controller

import (
	"context"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"emotion_database/model"
	"emotion_database/realtime"
	"emotion_database/repository"
	"emotion_database/service"

	"github.com/gin-gonic/gin"
	"gorm.io/gorm"
)

type EmotionHandler struct {
	Service service.Emotion
	Hub     *realtime.Hub
}

func failure(c *gin.Context, err error) {
	switch {
	case errors.Is(err, repository.ErrLeaseLost), errors.Is(err, context.DeadlineExceeded):
		c.Header("Retry-After", "1")
		c.JSON(503, gin.H{"error": "处理超时，请用原事件编号重试"})
	case errors.Is(err, service.ErrInvalid):
		c.JSON(400, gin.H{"error": service.ErrInvalid.Error()})
	case errors.Is(err, service.ErrConflict):
		c.JSON(409, gin.H{"error": service.ErrConflict.Error()})
	case errors.Is(err, gorm.ErrRecordNotFound):
		c.JSON(404, gin.H{"error": "记录不存在"})
	default:
		c.JSON(500, gin.H{"error": "数据处理失败"})
	}
}

func (h EmotionHandler) Bind(c *gin.Context) {
	var input struct {
		Name string `json:"name" binding:"required,max=80"`
	}
	if c.ShouldBindJSON(&input) != nil {
		failure(c, service.ErrInvalid)
		return
	}
	id, token, err := h.Service.Bind(c.Request.Context(), c.GetUint("user_id"), input.Name)
	if err != nil {
		failure(c, err)
		return
	}
	c.Header("Cache-Control", "no-store")
	c.JSON(201, gin.H{"device_id": id, "device_token": token})
}

func (h EmotionHandler) Revoke(c *gin.Context) {
	id, err := strconv.ParseUint(c.Param("id"), 10, 63)
	if err != nil || id == 0 {
		failure(c, service.ErrInvalid)
		return
	}
	if err := h.Service.Revoke(c.Request.Context(), c.GetUint("user_id"), uint(id)); err != nil {
		failure(c, err)
		return
	}
	h.Hub.Disconnect(uint(id))
	c.Status(http.StatusNoContent)
}

func (h EmotionHandler) Upload(c *gin.Context) {
	ctx, cancel := context.WithTimeout(c.Request.Context(), 10*time.Second)
	defer cancel()
	d, ok := h.device(c, ctx)
	if !ok {
		return
	}
	var input service.Event
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 128<<10)
	if c.ShouldBindJSON(&input) != nil {
		failure(c, service.ErrInvalid)
		return
	}
	id, duplicate, err := h.Service.Upload(ctx, d, input)
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, gin.H{"id": id, "duplicate": duplicate})
}

func (h EmotionHandler) History(c *gin.Context) {
	var input struct {
		Date string `form:"date"`
		Page int    `form:"page,default=1"`
		Size int    `form:"page_size,default=50"`
	}
	if c.ShouldBindQuery(&input) != nil {
		failure(c, service.ErrInvalid)
		return
	}
	rows, err := h.Service.History(c.Request.Context(), c.GetUint("user_id"), input.Date, input.Page, input.Size)
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, rows)
}

func (h EmotionHandler) Latest(c *gin.Context) {
	rows, err := h.Service.History(c.Request.Context(), c.GetUint("user_id"), "", 1, 1)
	if err != nil {
		failure(c, err)
		return
	}
	if len(rows) == 0 {
		failure(c, gorm.ErrRecordNotFound)
		return
	}
	c.JSON(200, rows[0])
}

func (h EmotionHandler) Years(c *gin.Context) {
	years, err := h.Service.Years(c.Request.Context(), c.GetUint("user_id"))
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, years)
}

func (h EmotionHandler) Dominant(c *gin.Context) {
	var p service.Period
	if c.ShouldBindQuery(&p) != nil {
		failure(c, service.ErrInvalid)
		return
	}
	data, err := h.Service.Dominant(c.Request.Context(), c.GetUint("user_id"), p)
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, gin.H{"data": data})
}
func (h EmotionHandler) device(c *gin.Context, ctx context.Context) (model.Device, bool) {
	token, ok := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
	if !ok || !strings.HasPrefix(token, "egg_") {
		c.JSON(401, gin.H{"error": "需要设备凭证"})
		return model.Device{}, false
	}
	d, err := h.Service.Device(ctx, token)
	if errors.Is(err, gorm.ErrRecordNotFound) {
		c.JSON(401, gin.H{"error": "设备凭证无效"})
		return model.Device{}, false
	}
	if err != nil {
		failure(c, err)
		return model.Device{}, false
	}
	return d, true
}
