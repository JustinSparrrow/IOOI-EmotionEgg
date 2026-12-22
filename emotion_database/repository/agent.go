package repository

import (
	"context"
	"errors"
	"time"

	"emotion_database/agent"
	"emotion_database/model"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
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

func (r Reader) Search(ctx context.Context, query string) ([]string, error) {
	notes := []string{}
	err := r.activeMemories(ctx, r.Event.UserID).
		Where("EXISTS (SELECT 1 FROM users WHERE id = ? AND NOT memory_paused)", r.Event.UserID).
		Where("strpos(lower(content),lower(?)) > 0", query).Limit(3).Pluck("content", &notes).Error
	return notes, err
}

func (s Store) activeMemories(ctx context.Context, user uint) *gorm.DB {
	return s.DB.WithContext(ctx).Model(&model.Memory{}).Where("user_id = ? AND expires_at > ?", user, time.Now()).Order("id DESC")
}
func (s Store) Memories(ctx context.Context, user uint) ([]model.Memory, error) {
	notes := []model.Memory{}
	err := s.activeMemories(ctx, user).Find(&notes).Error
	return notes, err
}
func (s Store) Remember(ctx context.Context, user, id uint, content string) (model.Memory, error) {
	var source model.EmotionInteraction
	if err := s.records(ctx, user).Select("id").Where("id = ?", id).Take(&source).Error; err != nil {
		return model.Memory{}, err
	}
	note := model.Memory{UserID: user, InteractionID: id, Content: content, ExpiresAt: time.Now().Add(30 * 24 * time.Hour)}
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

// WithSession serializes turns of this device/session. The original interaction
// is already committed. A rollback leaves it available for an idempotent retry.
func (s Store) WithSession(ctx context.Context, d model.Device, id uint, execute func(Reader, []agent.Message) agent.Result) (model.AgentRun, error) {
	var run model.AgentRun
	err := s.DB.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		var event model.EmotionInteraction
		if err := tx.Where("id = ? AND user_id = ? AND device_id = ?", id, d.UserID, d.ID).Take(&event).Error; err != nil {
			return err
		}
		session := model.Session{UserID: d.UserID, DeviceID: d.ID, SessionKey: event.AgentSession}
		if err := tx.Clauses(clause.OnConflict{DoNothing: true}).Create(&session).Error; err != nil {
			return err
		}
		if err := tx.Clauses(clause.Locking{Strength: "UPDATE"}).Where("user_id = ? AND device_id = ? AND session_key = ?", d.UserID, d.ID, event.AgentSession).Take(&session).Error; err != nil {
			return err
		}
		err := tx.Where("interaction_id = ? AND session_id = ?", id, session.ID).
			Preload("Calls", func(q *gorm.DB) *gorm.DB { return q.Order("id") }).Take(&run).Error
		if err == nil {
			return nil
		}
		if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}

		var history []agent.Message
		if err := tx.Model(&model.Message{}).Select("role, left(content,256) AS content").
			Where("session_id = ?", session.ID).Order("id DESC").Limit(8).Scan(&history).Error; err != nil {
			return err
		}
		for i, j := 0, len(history)-1; i < j; i, j = i+1, j-1 {
			history[i], history[j] = history[j], history[i]
		}

		result := execute(Reader{s, event}, history)
		run = model.AgentRun{UserID: d.UserID, SessionID: session.ID, InteractionID: id,
			Status: result.Status, Reason: result.Reason, Steps: result.Steps, Reply: result.Reply.Text,
			Persona: result.Reply.Persona, Tone: result.Reply.Tone, AssetID: result.Reply.Asset, Calls: []model.ToolCall{}}
		for _, call := range result.Calls {
			run.Calls = append(run.Calls, model.ToolCall{Name: call.Name, DurationMS: call.DurationMS, Status: call.Status})
		}
		if err := tx.Create(&run).Error; err != nil {
			return err
		}
		messages := []model.Message{
			{SessionID: session.ID, RunID: run.ID, Role: "user", Content: event.Text},
			{SessionID: session.ID, RunID: run.ID, Role: "assistant", Content: run.Reply},
		}
		if err := tx.Create(&messages).Error; err != nil {
			return err
		}
		return tx.Model(&event).Update("agent_reply", run.Reply).Error
	})
	return run, err
}
