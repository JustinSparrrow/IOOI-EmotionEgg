package service

import (
	"context"
	"time"

	"golang.org/x/sync/errgroup"
)

// A simulated clip carries the fixtures that the two model endpoints would return.
type Sample struct {
	Transcript string `json:"transcript" binding:"max=8192"`
	Label      string `json:"label" binding:"max=32"`
}
type Recognizer func(context.Context, Sample) (string, error)
type Perception struct {
	Speech, Emotion Recognizer
	slots           chan struct{}
}

func delayed(delay time.Duration, extract func(Sample) string) Recognizer {
	return func(ctx context.Context, s Sample) (string, error) {
		timer := time.NewTimer(delay)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return "", ctx.Err()
		case <-timer.C:
			value := extract(s)
			if value == "" {
				return "", ErrInvalid
			}
			return value, nil
		}
	}
}

func MockPerception() *Perception {
	return &Perception{
		Speech:  delayed(60*time.Millisecond, func(s Sample) string { return s.Transcript }),
		Emotion: delayed(40*time.Millisecond, func(s Sample) string { return normalize(s.Label) }),
		slots:   make(chan struct{}, 16),
	}
}

func (p *Perception) Recognize(ctx context.Context, s Sample) (string, string, error) {
	select {
	case p.slots <- struct{}{}:
		defer func() { <-p.slots }()
	case <-ctx.Done():
		return "", "", ctx.Err()
	}
	group, work := errgroup.WithContext(ctx)
	var text, label string
	group.Go(func() error {
		child, stop := context.WithTimeout(work, 2*time.Second)
		defer stop()
		var err error
		text, err = p.Speech(child, s)
		return err
	})
	group.Go(func() error {
		child, stop := context.WithTimeout(work, time.Second)
		defer stop()
		var err error
		label, err = p.Emotion(child, s)
		if err != nil {
			label = "neutral"
		}
		return nil
	})
	if err := group.Wait(); err != nil {
		return "", "", err
	}
	return text, label, ctx.Err()
}
