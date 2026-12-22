package model

import "time"

type Session struct {
	LeaseVersion int64 `gorm:"not null;default:0"`
	LeaseUntil   *time.Time
	ID           uint
	UserID       uint   `gorm:"not null;uniqueIndex:idx_session_owner"`
	DeviceID     uint   `gorm:"not null;uniqueIndex:idx_session_owner"`
	SessionKey   string `gorm:"not null;uniqueIndex:idx_session_owner"`
	CreatedAt    time.Time
}

type Message struct {
	ID        uint
	SessionID uint `gorm:"not null;index"`
	RunID     uint `gorm:"not null"`
	Role      string
	Content   string
	CreatedAt time.Time
}

type AgentRun struct {
	ID            uint       `json:"run_id"`
	UserID        uint       `json:"-" gorm:"not null;index"`
	SessionID     uint       `json:"session_id"`
	InteractionID uint       `json:"interaction_id" gorm:"not null;uniqueIndex"`
	Status        string     `json:"status"`
	Reason        string     `json:"reason,omitempty"`
	Steps         int        `json:"steps"`
	Reply         string     `json:"reply"`
	Persona       string     `json:"persona"`
	Tone          string     `json:"tone"`
	AssetID       string     `json:"asset_id"`
	CreatedAt     time.Time  `json:"created_at"`
	Calls         []ToolCall `gorm:"foreignKey:RunID" json:"tools"`
}

// Only store metadata, never raw arguments or tool results.
type ToolCall struct {
	ID         uint   `json:"-"`
	RunID      uint   `gorm:"not null;index" json:"-"`
	Name       string `json:"name"`
	Status     string `json:"status"`
	DurationMS int64  `json:"duration_ms"`
}

type Memory struct {
	Vector        []float32 `json:"-" gorm:"serializer:json;type:jsonb"`
	Space         string    `json:"-"`
	ID            uint      `json:"id"`
	UserID        uint      `json:"-" gorm:"not null;index"`
	InteractionID uint      `json:"interaction_id"`
	Content       string    `json:"content"`
	ExpiresAt     time.Time `json:"expires_at"`
}
