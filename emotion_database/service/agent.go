package service

import (
	"context"
	"strings"

	"emotion_database/agent"
	"emotion_database/model"
	"emotion_database/repository"
)

// Turn commits before inference so that a failed run never loses the input.
func (s Emotion) Turn(ctx context.Context, d model.Device, key string, event Event, engine agent.Engine) (model.AgentRun, error) {
	key = strings.TrimSpace(key)
	if key == "" || event.Suggestion != "" {
		return model.AgentRun{}, ErrInvalid
	}
	event.session = key
	id, _, err := s.Upload(ctx, d, event)
	if err != nil {
		return model.AgentRun{}, err
	}
	return s.Store.WithSession(ctx, d, id, func(reader repository.Reader, history []agent.Message) agent.Result {
		e := reader.Event
		return engine.Run(ctx, agent.Input{Text: e.Text, Emotion: e.EmotionLabel, History: history}, agent.Tools(reader))
	})
}
