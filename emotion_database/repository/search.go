package repository

import (
	"context"
	"sort"
	"strings"
	"time"

	"emotion_database/agent"
	"emotion_database/model"

	"gorm.io/gorm"
)

func (s Store) memoryEnabled(ctx context.Context, user uint) (bool, error) {
	var enabled bool
	err := s.DB.WithContext(ctx).Model(&model.User{}).Select("NOT memory_paused").Where("id = ?", user).Scan(&enabled).Error
	return enabled, err
}

func (s Store) encode(ctx context.Context, text string) ([]float32, string) {
	if s.Embedder == nil {
		return nil, ""
	}
	// Leave time for lexical fallback when the embedding provider is slow.
	child, cancel := context.WithTimeout(ctx, 900*time.Millisecond)
	defer cancel()
	vector, err := s.Embedder.Embed(child, text)
	if err != nil {
		return nil, ""
	}
	if _, ok := agent.Cosine(vector, vector); !ok {
		return nil, ""
	}
	return vector, s.Embedder.Space()
}

func (r Reader) searchable(ctx context.Context) *gorm.DB {
	return r.activeMemories(ctx, r.Event.UserID).
		Where("EXISTS (SELECT 1 FROM users WHERE id = ? AND NOT memory_paused)", r.Event.UserID)
}

// Search scans this user's active vectors in bounded pages. No SQL cursor
// remains open during embedding. Exact substring matches outrank vector hits.
func (r Reader) Search(ctx context.Context, query string) ([]string, error) {
	out := []string{}
	literal := func() ([]string, error) {
		err := r.searchable(ctx).Where("strpos(lower(content),lower(?)) > 0", query).Limit(3).Pluck("content", &out).Error
		return out, err
	}
	if query == "" || r.Embedder == nil {
		return literal()
	}
	enabled, err := r.memoryEnabled(ctx, r.Event.UserID)
	if err != nil || !enabled {
		return out, err
	}
	v, space := r.encode(ctx, query)
	if len(v) == 0 {
		return literal()
	}
	type hit struct {
		id    uint
		score float64
	}
	best := make([]hit, 0, 4)
	var before uint
	const page = 64
	// Opportunistically repair legacy/missing vectors, without an unbounded
	// number of calls on one request.
	repairs := 2
	for {
		q := r.searchable(ctx)
		if before != 0 {
			q = q.Where("id < ?", before)
		}
		var rows []model.Memory
		if err := q.Limit(page).Find(&rows).Error; err != nil {
			return nil, err
		}
		for _, note := range rows {
			before = note.ID
			if (note.Space != space || len(note.Vector) != len(v)) && repairs > 0 {
				repairs--
				note.Vector, note.Space = r.encode(ctx, note.Content)
				if note.Space == space && len(note.Vector) == len(v) {
					if err := r.searchable(ctx).Where("id = ?", note.ID).Select("vector", "space").Updates(&note).Error; err != nil {
						return nil, err
					}
				}
			}
			score, ok := agent.Cosine(v, note.Vector)
			if strings.Contains(strings.ToLower(note.Content), strings.ToLower(query)) {
				score = 2
			} else if !ok || note.Space != space || score < 0.55 {
				continue
			}
			best = append(best, hit{note.ID, score})
			sort.SliceStable(best, func(i, j int) bool { return best[i].score > best[j].score })
			if len(best) > 3 {
				best = best[:3]
			}
		}
		if len(rows) < page {
			break
		}
	}
	if len(best) == 0 {
		return out, nil
	}
	// Recheck ownership, expiry, deletion and pause after any model calls.
	ids := make([]uint, 0, len(best))
	for _, h := range best {
		ids = append(ids, h.id)
	}
	var selected []model.Memory
	if err := r.searchable(ctx).Select("id", "content").Where("id IN ?", ids).Find(&selected).Error; err != nil {
		return nil, err
	}
	for _, h := range best {
		for _, note := range selected {
			if h.id == note.ID {
				out = append(out, note.Content)
			}
		}
	}
	return out, nil
}
