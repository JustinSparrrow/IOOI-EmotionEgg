package service

import (
	"context"
	"strings"

	"emotion_database/agent"
	"emotion_database/model"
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
	turn, prior, err := s.Store.ClaimTurn(ctx, d, id)
	if err != nil {
		return model.AgentRun{}, err
	}
	if prior != nil {
		return *prior, nil
	}
	defer turn.Release()
	// No transaction or dedicated connection is held across model calls.
	e := turn.Event
	result := engine.Run(ctx, agent.Input{Text: e.Text, Emotion: e.EmotionLabel, History: turn.History}, agent.Tools(turn.Reader))
	return turn.Complete(ctx, result)
}
