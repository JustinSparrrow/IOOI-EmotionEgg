package model

import "time"

// DailyReport is also a coalescing outbox. Version advances only for new
// interactions. Completed tracks the latest version materialized by a worker.
type DailyReport struct {
	ID          uint             `json:"-"`
	UserID      uint             `gorm:"uniqueIndex:idx_report_day;not null" json:"-"`
	Day         string           `gorm:"uniqueIndex:idx_report_day;not null" json:"date"`
	Version     int64            `gorm:"not null" json:"version"`
	Completed   int64            `gorm:"not null;default:0" json:"completed_version"`
	AvailableAt time.Time        `gorm:"index;not null" json:"-"`
	Failures    int              `gorm:"not null;default:0" json:"failures"`
	Counts      map[string]int64 `gorm:"type:jsonb;serializer:json" json:"counts"`
	GeneratedAt *time.Time       `json:"generated_at,omitempty"`
}

const MaxFailures = 5

func (r DailyReport) Status() string {
	if r.Completed == r.Version {
		return "ready"
	}
	if r.Failures >= MaxFailures {
		return "failed"
	}
	return "pending"
}
