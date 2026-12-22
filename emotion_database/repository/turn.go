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

var ErrLeaseLost = errors.New("session lease expired")

type Turn struct {
	Reader
	History  []agent.Message
	session  model.Session
	released bool
}

// ClaimTurn uses PostgreSQL's clock for both acquisition and fencing. Waiting
// requests sleep without holding a connection. The HTTP deadline is 10s.
func (s Store) ClaimTurn(ctx context.Context, d model.Device, id uint) (*Turn, *model.AgentRun, error) {
	db := s.DB.WithContext(ctx)
	var event model.EmotionInteraction
	if err := db.Where("id = ? AND user_id = ? AND device_id = ?", id, d.UserID, d.ID).Take(&event).Error; err != nil {
		return nil, nil, err
	}
	session := model.Session{UserID: d.UserID, DeviceID: d.ID, SessionKey: event.AgentSession}
	if err := db.Clauses(clause.OnConflict{DoNothing: true}).Create(&session).Error; err != nil {
		return nil, nil, err
	}
	t := &Turn{Reader: Reader{s, event}}
	delay := 20 * time.Millisecond
	for {
		claimed := db.Raw(`UPDATE sessions SET lease_version=lease_version+1,
 lease_until=clock_timestamp()+interval '15 seconds'
 WHERE user_id=? AND device_id=? AND session_key=?
 AND (lease_until IS NULL OR lease_until <= clock_timestamp())
 RETURNING id, lease_version`, d.UserID, d.ID, event.AgentSession).Scan(&t.session)
		if claimed.Error != nil {
			return nil, nil, claimed.Error
		}
		if claimed.RowsAffected == 1 {
			break
		}
		select {
		case <-ctx.Done():
			return nil, nil, ctx.Err()
		case <-time.After(delay):
			if delay < 160*time.Millisecond {
				delay *= 2
			}
		}
	}
	var prior model.AgentRun
	err := db.Where("interaction_id = ? AND session_id = ?", id, t.session.ID).
		Preload("Calls", func(q *gorm.DB) *gorm.DB { return q.Order("id") }).Take(&prior).Error
	if err == nil {
		t.Release()
		return nil, &prior, nil
	}
	if !errors.Is(err, gorm.ErrRecordNotFound) {
		t.Release()
		return nil, nil, err
	}
	if err := db.Model(&model.Message{}).Select("role, left(content,256) AS content").
		Where("session_id = ?", t.session.ID).Order("id DESC").Limit(8).Scan(&t.History).Error; err != nil {
		t.Release()
		return nil, nil, err
	}
	for i, j := 0, len(t.History)-1; i < j; i, j = i+1, j-1 {
		t.History[i], t.History[j] = t.History[j], t.History[i]
	}
	return t, nil, nil
}

func (t *Turn) owned(db *gorm.DB) *gorm.DB {
	return db.Model(&model.Session{}).Where("id = ? AND lease_version = ?", t.session.ID, t.session.LeaseVersion)
}

// Cancellation must not prevent best-effort release. A crashed owner expires.
func (t *Turn) Release() {
	if t.released {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	t.owned(t.DB.WithContext(ctx)).Update("lease_until", nil)
	t.released = true
}

func (t *Turn) Complete(ctx context.Context, result agent.Result) (model.AgentRun, error) {
	run := model.AgentRun{UserID: t.Event.UserID, SessionID: t.session.ID, InteractionID: t.Event.ID,
		Status: result.Status, Reason: result.Reason, Steps: result.Steps, Reply: result.Reply.Text,
		Persona: result.Reply.Persona, Tone: result.Reply.Tone, AssetID: result.Reply.Asset, Calls: []model.ToolCall{}}
	for _, call := range result.Calls {
		run.Calls = append(run.Calls, model.ToolCall{Name: call.Name, DurationMS: call.DurationMS, Status: call.Status})
	}
	err := t.DB.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		// This row stays locked only until the writes below commit.
		guard := t.owned(tx).Where("lease_until > clock_timestamp()").Update("lease_until", nil)
		if guard.Error != nil {
			return guard.Error
		}
		if guard.RowsAffected != 1 {
			return ErrLeaseLost
		}
		if err := tx.Create(&run).Error; err != nil {
			return err
		}
		messages := []model.Message{
			{SessionID: t.session.ID, RunID: run.ID, Role: "user", Content: t.Event.Text},
			{SessionID: t.session.ID, RunID: run.ID, Role: "assistant", Content: run.Reply},
		}
		if err := tx.Create(&messages).Error; err != nil {
			return err
		}
		return tx.Model(&t.Event).Update("agent_reply", run.Reply).Error
	})
	t.released = err == nil
	return run, err
}
