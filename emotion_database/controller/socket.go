package controller

import (
	"context"
	"encoding/json"
	"errors"
	"strings"

	"emotion_database/agent"
	"emotion_database/realtime"
	"emotion_database/service"

	"github.com/gin-gonic/gin"
	"github.com/gin-gonic/gin/binding"
	"gorm.io/gorm"
)

func (h EmotionHandler) Socket(engine agent.Engine) gin.HandlerFunc {
	perception := service.MockPerception()
	_, mock := engine.Model.(agent.MockModel)
	return func(c *gin.Context) {
		d, ok := h.device(c, c.Request.Context())
		if !ok {
			return
		}
		token := strings.TrimPrefix(c.GetHeader("Authorization"), "Bearer ")
		h.Hub.Serve(c.Writer, c.Request, d.ID, func(ctx context.Context, req realtime.Request) realtime.Response {
			fail := func(code string) realtime.Response { return realtime.Response{Type: "error", Error: code} }
			// Revalidate on every business message, including after reconnect/revoke races.
			device, err := h.Service.Device(ctx, token)
			if errors.Is(err, gorm.ErrRecordNotFound) {
				return fail("unauthorized")
			}
			if err != nil {
				return fail("retry")
			}
			var input struct {
				service.Event
				Sample     service.Sample `json:"sample"`
				SessionKey string         `json:"session_key" binding:"max=80"`
			}
			if json.Unmarshal(req.Raw, &input) != nil {
				return fail("invalid_event")
			}
			if req.Type == "sample" {
				if !mock {
					return fail("disabled")
				}
				if binding.Validator.ValidateStruct(&input.Sample) != nil {
					return fail("invalid_sample")
				}
				input.Text, input.EmotionLabel, err = perception.Recognize(ctx, input.Sample)
				if err != nil {
					return fail("invalid_sample")
				}
			}
			if binding.Validator.ValidateStruct(&input) != nil {
				return fail("invalid_event")
			}
			var data any
			switch req.Type {
			case "upload":
				var id uint
				var duplicate bool
				id, duplicate, err = h.Service.Upload(ctx, device, input.Event)
				data = gin.H{"id": id, "duplicate": duplicate}
			case "turn", "sample":
				if engine.Model == nil {
					return fail("disabled")
				}
				data, err = h.Service.Turn(ctx, device, input.SessionKey, input.Event, engine)
			default:
				return fail("unsupported")
			}
			switch {
			case errors.Is(err, service.ErrInvalid):
				return fail("invalid_event")
			case errors.Is(err, service.ErrConflict):
				return fail("conflict")
			case err != nil:
				return fail("retry")
			}
			return realtime.Response{Type: "ack", Data: data}
		})
	}
}
