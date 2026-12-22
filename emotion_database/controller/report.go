package controller

import (
	"time"

	"emotion_database/model"
	"emotion_database/service"

	"github.com/gin-gonic/gin"
)

func (h EmotionHandler) Daily(c *gin.Context) {
	date := c.Param("date")
	if _, err := time.Parse(time.DateOnly, date); err != nil {
		failure(c, service.ErrInvalid)
		return
	}
	r, err := h.Service.Store.Daily(c.Request.Context(), c.GetUint("user_id"), date)
	if err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, gin.H{"status": r.Status(), "report": r})
}
func (h EmotionHandler) RetryReport(c *gin.Context) {
	date := c.Param("date")
	if _, err := time.Parse(time.DateOnly, date); err != nil {
		failure(c, service.ErrInvalid)
		return
	}
	if err := h.Service.Store.Replay(c.Request.Context(), c.GetUint("user_id"), date); err != nil {
		failure(c, err)
		return
	}
	c.Status(202)
}
func (h EmotionHandler) DeviceStatus(c *gin.Context) {
	id, ok := parseID(c)
	if !ok {
		return
	}
	var d model.Device
	if err := h.Service.Store.DB.WithContext(c.Request.Context()).Where("user_id=? AND id=?", c.GetUint("user_id"), id).Take(&d).Error; err != nil {
		failure(c, err)
		return
	}
	c.JSON(200, gin.H{"online": d.RevokedAt == nil && h.Hub.Online(id), "revoked": d.RevokedAt != nil})
}
