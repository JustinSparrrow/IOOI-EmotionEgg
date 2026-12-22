package repository

import (
	"context"
	"time"

	"emotion_database/agent"
	"emotion_database/model"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

type Store struct {
	DB       *gorm.DB
	Embedder agent.Embedder
}

func (s Store) CreateDevice(ctx context.Context, d *model.Device) error {
	return s.DB.WithContext(ctx).Create(d).Error
}

func (s Store) Device(ctx context.Context, hash string) (model.Device, error) {
	var d model.Device
	err := s.DB.WithContext(ctx).Where("token_hash = ? AND revoked_at IS NULL", hash).Take(&d).Error
	return d, err
}

func (s Store) Revoke(ctx context.Context, user, id uint) error {
	result := s.DB.WithContext(ctx).Model(&model.Device{}).Where("user_id = ? AND id = ?", user, id).Update("revoked_at", time.Now())
	if result.Error == nil && result.RowsAffected == 0 {
		return gorm.ErrRecordNotFound
	}
	return result.Error
}

// 数据库裁决并发写入。冲突后的新语句可读到先提交的事件。
func (s Store) Insert(ctx context.Context, event model.EmotionInteraction) (model.EmotionInteraction, bool, error) {
	db := s.DB.WithContext(ctx)
	inserted := false
	err := db.Transaction(func(tx *gorm.DB) error {
		result := tx.Clauses(clause.OnConflict{Columns: []clause.Column{{Name: "device_id"}, {Name: "event_id"}}, DoNothing: true}).Create(&event)
		if result.Error != nil || result.RowsAffected == 0 {
			return result.Error
		}
		inserted = true
		return schedule(tx, event)
	})
	if err != nil || inserted {
		return event, false, err
	}
	var previous model.EmotionInteraction
	err = db.Where("device_id = ? AND event_id = ?", *event.DeviceID, *event.EventID).Take(&previous).Error
	return previous, true, err
}

func (s Store) records(ctx context.Context, user uint) *gorm.DB {
	return s.DB.WithContext(ctx).Model(&model.EmotionInteraction{}).Where("user_id = ?", user)
}

func (s Store) History(ctx context.Context, user uint, start, end time.Time, offset, limit int) ([]model.EmotionInteraction, error) {
	q := s.records(ctx, user)
	if !start.IsZero() {
		q = q.Where("timestamp >= ? AND timestamp < ?", start, end)
	}
	rows := []model.EmotionInteraction{}
	err := q.Order("timestamp DESC, id DESC").Limit(limit).Offset(offset).Find(&rows).Error
	return rows, err
}

const localTime = "(timestamp AT TIME ZONE 'Asia/Shanghai')"

func (s Store) Years(ctx context.Context, user uint) ([]int, error) {
	years := []int{}
	err := s.records(ctx, user).Select("DISTINCT EXTRACT(YEAR FROM " + localTime + ")::int AS year").Order("year DESC").Scan(&years).Error
	return years, err
}

// 标签别名须在聚合前合并，避免同一情绪被拆票。
const canonical = "CASE lower(trim(emotion_label)) WHEN 'calm' THEN 'neutral' WHEN 'disgusted' THEN 'disgust' ELSE lower(trim(emotion_label)) END"

func (s Store) Dominant(ctx context.Context, user uint, start, end time.Time, filter string) (map[string]map[string]string, error) {
	buckets := map[string]string{
		"year":  "to_char(" + localTime + ", 'YYYY-MM')",
		"month": "concat('Week ', 1 + (extract(day from " + localTime + ")::int - 1 + extract(isodow from date_trunc('month', " + localTime + "))::int - 1) / 7)",
		"week":  "to_char(" + localTime + ", 'YYYY-MM-DD')",
		"day":   "to_char(" + localTime + ", 'HH24:00')",
	}
	var rows []struct{ Label, EmotionLabel string }
	err := s.records(ctx, user).Where("timestamp >= ? AND timestamp < ? AND trim(emotion_label) <> ''", start, end).
		Select(buckets[filter] + " AS label, mode() WITHIN GROUP (ORDER BY " + canonical + ") AS emotion_label").Group("label").Scan(&rows).Error
	out := make(map[string]map[string]string, len(rows))
	for _, row := range rows {
		out[row.Label] = map[string]string{"emotion_label": row.EmotionLabel}
	}
	return out, err
}
