package service

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strings"
	"time"
	_ "time/tzdata"

	"emotion_database/model"
	"emotion_database/repository"
)

var (
	ErrInvalid  = errors.New("参数不合法")
	ErrConflict = errors.New("事件编号已用于不同内容")
	shanghai    = loadLocation()
)

func loadLocation() *time.Location {
	loc, err := time.LoadLocation("Asia/Shanghai")
	if err != nil {
		panic(err)
	}
	return loc
}

type Emotion struct{ Store repository.Store }

func digest(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func (s Emotion) Bind(ctx context.Context, user uint, name string) (uint, string, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		return 0, "", ErrInvalid
	}
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		return 0, "", err
	}
	token := "egg_" + hex.EncodeToString(b[:])
	d := model.Device{UserID: user, Name: name, TokenHash: digest(token)}
	err := s.Store.CreateDevice(ctx, &d)
	return d.ID, token, err
}

func (s Emotion) Device(ctx context.Context, token string) (model.Device, error) {
	return s.Store.Device(ctx, digest(token))
}

func (s Emotion) Revoke(ctx context.Context, user, id uint) error {
	return s.Store.Revoke(ctx, user, id)
}

func normalize(label string) string {
	switch v := strings.ToLower(strings.TrimSpace(label)); v {
	case "calm":
		return "neutral"
	case "disgusted":
		return "disgust"
	case "happy", "sad", "angry", "neutral", "fear", "disgust", "surprise":
		return v
	default:
		return ""
	}
}

type Event struct {
	session      string
	EventID      string    `json:"event_id" binding:"required,max=128"`
	OccurredAt   time.Time `json:"occurred_at" binding:"required"`
	Text         string    `json:"text" binding:"required,max=8192"`
	EmotionLabel string    `json:"emotion_label" binding:"required"`
	Suggestion   string    `json:"suggestion" binding:"max=8192"`
	AudioPath    string    `json:"audio_path" binding:"max=1024"`
	VideoPath    string    `json:"video_path" binding:"max=1024"`
	NetworkState string    `json:"network_state" binding:"max=32"`
}

func (s Emotion) Upload(ctx context.Context, d model.Device, in Event) (uint, bool, error) {
	label := normalize(in.EmotionLabel)
	t := in.OccurredAt.In(shanghai).Truncate(time.Microsecond)
	if label == "" || strings.TrimSpace(in.EventID) == "" || strings.TrimSpace(in.Text) == "" || t.Year() < 1 || t.Year() > 9999 {
		return 0, false, ErrInvalid
	}
	now := time.Now()
	event := model.EmotionInteraction{
		AgentSession: in.session, DeviceID: &d.ID, UserID: d.UserID, EventID: &in.EventID,
		Timestamp: t, ReceivedAt: &now, WeekInMonth: weekNumber(t),
		Text: in.Text, EmotionLabel: label, Suggestion: in.Suggestion,
		AudioPath: in.AudioPath, VideoPath: in.VideoPath, NetworkState: in.NetworkState,
	}
	saved, duplicate, err := s.Store.Insert(ctx, event)
	if err != nil {
		return 0, false, err
	}
	if duplicate && (!saved.Timestamp.Equal(t) ||
		saved.AgentSession != in.session || saved.Text != in.Text || saved.EmotionLabel != label ||
		saved.Suggestion != in.Suggestion || saved.AudioPath != in.AudioPath ||
		saved.VideoPath != in.VideoPath || saved.NetworkState != in.NetworkState) {
		return 0, false, ErrConflict
	}
	return saved.ID, duplicate, nil
}

func (s Emotion) History(ctx context.Context, user uint, date string, page, size int) ([]model.EmotionInteraction, error) {
	if page < 1 || page > 1000000 || size < 1 || size > 100 {
		return nil, ErrInvalid
	}
	var start, end time.Time
	if date != "" {
		t, err := time.ParseInLocation("2006-01-02", date, shanghai)
		if err != nil || t.Year() < 1 {
			return nil, ErrInvalid
		}
		start, end = t, t.AddDate(0, 0, 1)
	}
	rows, err := s.Store.History(ctx, user, start, end, (page-1)*size, size)
	for i := range rows {
		if rows[i].AgentReply != "" {
			rows[i].Suggestion = rows[i].AgentReply
		}
		if v := normalize(rows[i].EmotionLabel); v != "" {
			rows[i].EmotionLabel = v
		}
		rows[i].Timestamp = rows[i].Timestamp.In(shanghai)
	}
	return rows, err
}

func (s Emotion) Years(ctx context.Context, user uint) ([]int, error) {
	return s.Store.Years(ctx, user)
}

func (s Emotion) Dominant(ctx context.Context, user uint, p Period) (map[string]map[string]string, error) {
	start, end, err := p.Bounds()
	if err != nil {
		return nil, err
	}
	return s.Store.Dominant(ctx, user, start, end, p.Filter)
}
