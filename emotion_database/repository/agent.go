package repository

import (
	"context"

	"time"

	"emotion_database/agent"
	"emotion_database/model"

	"gorm.io/gorm"
)

// The scoped reader is never serialized into the model's input.
type Reader struct {
	Store
	Event model.EmotionInteraction
}

func (r Reader) Recent(ctx context.Context, limit int) ([]agent.Recent, error) {
	e := r.Event
	rows := []agent.Recent{}
	err := r.records(ctx, e.UserID).Where("device_id = ? AND (timestamp,id) < (?,?)", *e.DeviceID, e.Timestamp, e.ID).
		Select("left(text,160) AS text, " + canonical + " AS emotion").Order("timestamp DESC, id DESC").Limit(limit).Scan(&rows).Error
	return rows, err
}

func (r Reader) Trend(ctx context.Context, days int) (agent.Trend, error) {
	e := r.Event
	start := e.Timestamp.AddDate(0, 0, -days)
	var rows []struct {
		Label string
		N     int
	}
	err := r.records(ctx, e.UserID).Where("timestamp > ? AND (timestamp,id) <= (?,?)", start, e.Timestamp, e.ID).
		Select(canonical + " AS label, count(*) AS n").Group("label").Scan(&rows).Error
	t := agent.Trend{Days: days, Counts: make(map[string]int)}
	for _, row := range rows {
		t.Counts[row.Label] = row.N
		t.Total += row.N
	}
	return t, err
}

func (s Store) activeMemories(ctx context.Context, user uint) *gorm.DB {
	return s.DB.WithContext(ctx).Model(&model.Memory{}).Where("user_id = ? AND expires_at > ?", user, time.Now()).Order("id DESC")
}

func (s Store) Memories(ctx context.Context, user uint) ([]model.Memory, error) {
	notes := []model.Memory{}
	err := s.activeMemories(ctx, user).Omit("vector", "space").Find(&notes).Error
	return notes, err
}

func (s Store) Remember(ctx context.Context, user, id uint, content string) (model.Memory, error) {
	var source model.EmotionInteraction
	if err := s.records(ctx, user).Select("id").Where("id = ?", id).Take(&source).Error; err != nil {
		return model.Memory{}, err
	}
	note := model.Memory{UserID: user, InteractionID: id, Content: content, ExpiresAt: time.Now().Add(30 * 24 * time.Hour)}
	if s.Embedder != nil {
		enabled, err := s.memoryEnabled(ctx, user)
		if err != nil {
			return model.Memory{}, err
		}
		if enabled {
			note.Vector, note.Space = s.encode(ctx, content)
		}
	}
	err := s.DB.WithContext(ctx).Create(&note).Error
	return note, err
}

func (s Store) PauseMemory(ctx context.Context, user uint, paused bool) error {
	return s.DB.WithContext(ctx).Model(&model.User{}).Where("id = ?", user).Update("memory_paused", paused).Error
}

func (s Store) Forget(ctx context.Context, user, id uint) error {
	result := s.DB.WithContext(ctx).Where("user_id = ? AND id = ?", user, id).Delete(&model.Memory{})
	if result.Error == nil && result.RowsAffected == 0 {
		return gorm.ErrRecordNotFound
	}
	return result.Error
}

func (s Store) Run(ctx context.Context, user, id uint) (model.AgentRun, error) {
	var run model.AgentRun
	err := s.DB.WithContext(ctx).Where("user_id = ? AND id = ?", user, id).
		Preload("Calls", func(q *gorm.DB) *gorm.DB { return q.Order("id") }).Take(&run).Error
	return run, err
}
