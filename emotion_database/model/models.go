package model

import "time"

type User struct {
	MemoryPaused bool   `gorm:"not null;default:false"`
	ID           uint   `gorm:"primaryKey"`
	Username     string `gorm:"unique;not null"`
	Email        string
	Password     string `gorm:"not null"`
	CreatedAt    time.Time
	Signature    string // Added Signature field
	Avatar       string // Added Avatar field
}

type Device struct {
	ID        uint `gorm:"primaryKey"`
	UserID    uint `gorm:"not null;index"`
	Name      string
	TokenHash string `gorm:"unique;not null" json:"-"`
	CreatedAt time.Time
	RevokedAt *time.Time
}

type EmotionInteraction struct {
	AgentSession string     `json:"-"`
	AgentReply   string     `json:"-"`
	DeviceID     *uint      `gorm:"uniqueIndex:idx_device_event" json:"device_id,omitempty"`
	EventID      *string    `gorm:"uniqueIndex:idx_device_event" json:"event_id,omitempty"`
	ReceivedAt   *time.Time `json:"received_at,omitempty"`
	ID           uint       `gorm:"primaryKey" json:"id"`
	UserID       uint       `gorm:"not null;index:idx_user_time" json:"-"`
	Text         string     `json:"text"`
	VideoPath    string     `json:"video_path"`
	AudioPath    string     `json:"audio_path"`
	EmotionLabel string     `json:"emotion_label"`
	Suggestion   string     `json:"suggestion"`
	NetworkState string     `json:"network_state"`
	Timestamp    time.Time  `gorm:"autoCreateTime;index:idx_user_time,sort:desc" json:"timestamp"`
	WeekInMonth  int        `json:"-"` // 兼容旧表，查询按发生时间计算
}

type CommunityPost struct {
	ID        uint      `gorm:"primaryKey"`
	UserID    uint      `gorm:"not null"`          // 日志发布者
	Content   string    `gorm:"type:text"`         // 日志内容
	Likes     int       `gorm:"default:0"`         // 点赞数
	Comments  []Comment `gorm:"foreignKey:PostID"` // 评论列表
	CreatedAt time.Time `gorm:"autoCreateTime"`    // 创建时间
}

type Comment struct {
	ID        uint      `gorm:"primaryKey"`
	PostID    uint      `gorm:"not null"`       // 所属日志
	AuthorID  uint      `gorm:"not null"`       // 评论者
	Content   string    `gorm:"type:text"`      // 评论内容
	CreatedAt time.Time `gorm:"autoCreateTime"` // 评论时间
}
