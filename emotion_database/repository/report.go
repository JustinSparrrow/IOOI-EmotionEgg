package repository

import (
	"context"
	"errors"
	"time"

	"emotion_database/model"
	"gorm.io/gorm"
)

// The event and its durable scheduling intent commit in the same transaction.
func schedule(tx *gorm.DB, event model.EmotionInteraction) error {
	return tx.Exec(`INSERT INTO daily_reports (user_id,day,version,available_at)
 VALUES (?, ?, 1, now())
 ON CONFLICT (user_id,day) DO UPDATE SET version=daily_reports.version+1,
 available_at=CASE WHEN daily_reports.completed=daily_reports.version OR daily_reports.failures>=?
 THEN now() ELSE daily_reports.available_at END, failures=0`,
		event.UserID, event.Timestamp.Format("2006-01-02"), model.MaxFailures).Error
}

func (s Store) Daily(ctx context.Context, user uint, date string) (model.DailyReport, error) {
	var report model.DailyReport
	err := s.DB.WithContext(ctx).Where("user_id=? AND day=?", user, date).Take(&report).Error
	return report, err
}
func (s Store) Replay(ctx context.Context, user uint, date string) error {
	res := s.DB.WithContext(ctx).Model(&model.DailyReport{}).
		Where("user_id=? AND day=? AND failures>=?", user, date, model.MaxFailures).
		Updates(map[string]any{"failures": 0, "available_at": gorm.Expr("now()")})
	if res.Error == nil && res.RowsAffected == 0 {
		return gorm.ErrRecordNotFound
	}
	return res.Error
}

// Reserve briefly before publishing. A lost Redis entry, process crash or
// failed publish leaves a dirty version that will become eligible again.
func (s Store) Reserve(ctx context.Context) ([]uint, error) {
	var ids []uint
	err := s.DB.WithContext(ctx).Raw(`UPDATE daily_reports SET available_at=now()+interval '10 seconds'
 WHERE id IN (SELECT id FROM daily_reports WHERE completed<version AND failures<?
 AND available_at<=now() ORDER BY available_at,id LIMIT 128 FOR UPDATE SKIP LOCKED)
 RETURNING id`, model.MaxFailures).Scan(&ids).Error
	return ids, err
}

func (s Store) Materialize(ctx context.Context, id uint) error {
	var report model.DailyReport
	db := s.DB.WithContext(ctx)
	err := db.Where("id=? AND completed<version AND failures<?", id, model.MaxFailures).Take(&report).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return nil
	}
	if err != nil {
		return err
	}
	err = s.calculate(ctx, &report)
	if err != nil && ctx.Err() == nil {
		delay := 1 << report.Failures
		failure := db.Model(&model.DailyReport{}).Where("id=? AND version=? AND completed<version AND failures=?", id, report.Version, report.Failures).
			Updates(map[string]any{"failures": report.Failures + 1, "available_at": gorm.Expr("now()+? * interval '1 second'", delay)})
		if failure.Error != nil {
			return failure.Error
		}
	}
	return err
}

func (s Store) calculate(ctx context.Context, r *model.DailyReport) error {
	loc, err := time.LoadLocation("Asia/Shanghai")
	if err != nil {
		return err
	}
	start, err := time.ParseInLocation("2006-01-02", r.Day, loc)
	if err != nil {
		return err
	}
	var counts []struct {
		Label string
		N     int64
	}
	if err := s.records(ctx, r.UserID).Where("timestamp>=? AND timestamp<?", start, start.AddDate(0, 0, 1)).
		Select(canonical + " AS label, count(*) AS n").Group("label").Scan(&counts).Error; err != nil {
		return err
	}
	r.Counts = map[string]int64{}
	for _, item := range counts {
		r.Counts[item.Label] = item.N
	}
	now := time.Now()
	r.Completed, r.GeneratedAt, r.Failures = r.Version, &now, 0
	// A concurrent upload has a new version. Never publish its predecessor
	// as current, and make it eligible for another pass without waiting 10s.
	res := s.DB.WithContext(ctx).Model(&model.DailyReport{}).Where("id=? AND version=? AND completed<version", r.ID, r.Version).
		Select("counts", "generated_at", "completed", "failures").Updates(r)
	if res.Error == nil && res.RowsAffected == 0 {
		return s.DB.WithContext(ctx).Model(&model.DailyReport{}).Where("id=? AND completed<version AND version>?", r.ID, r.Version).Update("available_at", gorm.Expr("now()")).Error
	}
	return res.Error
}
