package router_test

import (
	"context"
	"errors"
	"testing"
	"time"

	"emotion_database/agent"
	"emotion_database/database"
	"emotion_database/model"
	"emotion_database/repository"
	"emotion_database/service"
)

type blockingModel struct{ entered, resume chan struct{} }

func (m blockingModel) Next(ctx context.Context, in agent.Input) (agent.Decision, error) {
	if len(in.Observations) == 0 {
		close(m.entered)
		select {
		case <-m.resume:
		case <-ctx.Done():
			return agent.Decision{}, ctx.Err()
		}
	}
	return (agent.MockModel{}).Next(ctx, in)
}

func TestTurnReleasesConnectionAndFencesStaleOwner(t *testing.T) {
	testRouter(t, false)
	db := database.DB
	pool, err := db.DB()
	if err != nil {
		t.Fatal(err)
	}
	pool.SetMaxOpenConns(1)
	store := repository.Store{DB: db}
	svc := service.Emotion{Store: store}
	d := model.Device{ID: 1, UserID: 1}
	evt := service.Event{EventID: "blocked", Text: "最近的趋势", OccurredAt: time.Now(), EmotionLabel: "sad"}
	m := blockingModel{make(chan struct{}), make(chan struct{})}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() {
		run, err := svc.Turn(ctx, d, "s", evt, agent.Engine{Model: m, Timeout: 4 * time.Second})
		if err == nil && (run.Status != "completed" || len(run.Calls) != 1) {
			err = errors.New("tool failed with single connection")
		}
		done <- err
	}()
	select {
	case <-m.entered:
	case err := <-done:
		t.Fatal(err)
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	if pool.Stats().InUse != 0 {
		t.Fatal("model holds a connection")
	}
	probe, stop := context.WithTimeout(ctx, time.Second)
	defer stop()
	if err := pool.PingContext(probe); err != nil {
		t.Fatal(err)
	}
	close(m.resume)
	if err := <-done; err != nil {
		t.Fatal(err)
	}

	evt.EventID = "stale"
	id, _, err := svc.Upload(ctx, d, evt)
	if err != nil {
		t.Fatal(err)
	}
	old, _, err := store.ClaimTurn(ctx, d, id)
	if err != nil {
		t.Fatal(err)
	}
	if err := db.Exec("UPDATE sessions SET lease_until=now()-interval '1 second' WHERE device_id=?", d.ID).Error; err != nil {
		t.Fatal(err)
	}
	fresh, _, err := store.ClaimTurn(ctx, d, id)
	if err != nil {
		t.Fatal(err)
	}
	defer fresh.Release()
	if _, err := old.Complete(ctx, agent.Result{}); !errors.Is(err, repository.ErrLeaseLost) {
		t.Fatal("stale writer", err)
	}
	old.Release()
	if _, err := fresh.Complete(ctx, agent.Result{Status: "completed"}); err != nil {
		t.Fatal(err)
	}
}
