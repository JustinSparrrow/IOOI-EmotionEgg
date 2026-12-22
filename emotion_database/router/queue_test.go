package router_test

import (
	"context"
	"fmt"
	"os"
	"testing"
	"time"

	"emotion_database/database"
	"emotion_database/model"
	"emotion_database/queue"
	"emotion_database/repository"
	"emotion_database/service"

	"github.com/redis/go-redis/v9"
)

func testQueue(t *testing.T) *queue.Queue {
	t.Helper()
	addr := os.Getenv("EGG_TEST_REDIS")
	if addr == "" {
		t.Skip("set EGG_TEST_REDIS to run Redis integration tests")
	}
	c := redis.NewClient(&redis.Options{Addr: addr, MaxRetries: -1})
	key := fmt.Sprintf("egg:test:%d", time.Now().UnixNano())
	t.Cleanup(func() { c.Del(context.Background(), key); c.Close() })
	return &queue.Queue{Redis: c, Key: key, Store: repository.Store{DB: database.DB}}
}

func TestQueueRecovery(t *testing.T) {
	testRouter(t, false)
	q := testQueue(t)
	ctx := context.Background()
	svc := service.Emotion{Store: q.Store}
	d := model.Device{UserID: 1, ID: 1}
	day := "2025-04-02"
	evt := service.Event{EventID: "001", OccurredAt: time.Date(2025, 4, 1, 16, 10, 0, 0, time.UTC), Text: "local only", EmotionLabel: "happy"}
	upload := func() {
		if _, _, err := svc.Upload(ctx, d, evt); err != nil {
			t.Fatal(err)
		}
	}
	report := func() model.DailyReport {
		r, err := q.Store.Daily(ctx, d.UserID, day)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	dispatch := func() {
		if err := q.Dispatch(ctx); err != nil {
			t.Fatal(err)
		}
	}
	// Redis unavailable: the upload path cannot depend on the broker.
	offline := redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", MaxRetries: -1, DialTimeout: time.Second})
	defer offline.Close()
	if err := (&queue.Queue{Redis: offline, Store: q.Store, Key: q.Key}).Dispatch(ctx); err == nil {
		t.Fatal("expected offline redis")
	}
	upload()
	upload()
	evt.EventID = "002"
	evt.EmotionLabel = "sad"
	upload()
	r := report()
	if r.Version != 2 || r.Status() != "pending" {
		t.Fatal(r)
	}
	if _, err := q.Store.Daily(ctx, 2, day); err == nil {
		t.Fatal("wrong owner")
	}
	dispatch()
	ids, err := q.Redis.ZRange(ctx, q.Key, 0, -1).Result()
	if err != nil || len(ids) != 1 || ids[0] != fmt.Sprint(r.ID) {
		t.Fatal(ids, err)
	}
	// Simulate crash immediately after the destructive pop; advance the lease.
	if err := q.Redis.ZPopMin(ctx, q.Key).Err(); err != nil {
		t.Fatal(err)
	}
	if err := database.DB.Exec("UPDATE daily_reports SET available_at=now() WHERE id=?", r.ID).Error; err != nil {
		t.Fatal(err)
	}
	dispatch()
	if ok, err := q.Consume(ctx); !ok || err != nil {
		t.Fatal(ok, err)
	}
	if err := q.Store.Materialize(ctx, r.ID); err != nil {
		t.Fatal(err)
	}
	r = report()
	if r.Status() != "ready" || r.Counts["happy"] != 1 || r.Counts["sad"] != 1 {
		t.Fatal(r)
	}
	// A malformed date deliberately fails the calculation. Verify capped
	// attempts and owner-scoped replay without sleeping through the backoff.
	if err := database.DB.Exec("UPDATE daily_reports SET day='bad',version=3 WHERE id=?", r.ID).Error; err != nil {
		t.Fatal(err)
	}
	for i := 0; i < model.MaxFailures; i++ {
		if err := q.Store.Materialize(ctx, r.ID); err == nil {
			t.Fatal("failure not recorded")
		}
	}
	if err := database.DB.Exec("UPDATE daily_reports SET day=? WHERE id=?", day, r.ID).Error; err != nil {
		t.Fatal(err)
	}
	if r = report(); r.Status() != "failed" || r.Failures != model.MaxFailures {
		t.Fatal(r)
	}
	if err := q.Store.Replay(ctx, 2, day); err == nil {
		t.Fatal("cross-user replay")
	}
	if err := q.Store.Replay(ctx, d.UserID, day); err != nil {
		t.Fatal(err)
	}
	dispatch()
	if ok, err := q.Consume(ctx); !ok || err != nil {
		t.Fatal(ok, err)
	}
	if r = report(); r.Status() != "ready" {
		t.Fatal(r)
	}
}
