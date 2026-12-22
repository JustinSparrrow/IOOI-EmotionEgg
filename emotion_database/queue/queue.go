// Package queue delivers only opaque report IDs via Redis. PostgreSQL
// retains the work until a matching version is successfully committed.
package queue

import (
	"context"
	"log"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"emotion_database/repository"
	"github.com/redis/go-redis/v9"
)

type Queue struct {
	Redis                       *redis.Client
	Key                         string
	Store                       repository.Store
	Published, Consumed, Errors atomic.Uint64
}

func (q *Queue) Dispatch(ctx context.Context) error {
	if err := q.Redis.Ping(ctx).Err(); err != nil {
		return err
	}
	ids, err := q.Store.Reserve(ctx)
	if err != nil || len(ids) == 0 {
		return err
	}
	now := time.Now().UnixMilli()
	items := make([]redis.Z, len(ids))
	for i, id := range ids {
		items[i] = redis.Z{Score: float64(now), Member: strconv.FormatUint(uint64(id), 10)}
	}
	n, err := q.Redis.ZAddNX(ctx, q.Key, items...).Result()
	if err == nil {
		q.Published.Add(uint64(n))
	}
	return err
}

func (q *Queue) Consume(ctx context.Context) (bool, error) {
	jobs, err := q.Redis.ZPopMin(ctx, q.Key, 1).Result()
	if err != nil || len(jobs) == 0 {
		return false, err
	}
	id, err := strconv.ParseUint(jobs[0].Member.(string), 10, 63)
	if err != nil || id == 0 {
		return true, strconv.ErrSyntax
	}
	err = q.Store.Materialize(ctx, uint(id))
	if err == nil {
		q.Consumed.Add(1)
	}
	return true, err
}

func (q *Queue) Run(ctx context.Context, workers int) {
	var wg sync.WaitGroup
	loop := func(dispatch bool) {
		defer wg.Done()
		delay := time.Duration(0)
		for ctx.Err() == nil {
			if delay > 0 {
				select {
				case <-ctx.Done():
					return
				case <-time.After(delay):
				}
			}
			child, stop := context.WithTimeout(ctx, 5*time.Second)
			var err error
			if dispatch {
				err = q.Dispatch(child)
				delay = 250 * time.Millisecond
			} else {
				var found bool
				found, err = q.Consume(child)
				delay = 100 * time.Millisecond
				if found {
					delay = 0
				}
			}
			stop()
			if err != nil && ctx.Err() == nil {
				n := q.Errors.Add(1)
				if n == 1 || n%30 == 0 {
					log.Printf("日报队列暂时失败，自动重试，累计错误 %d", n)
				}
				delay = time.Second
			}
		}
	}
	wg.Add(1 + workers)
	go loop(true)
	for i := 0; i < workers; i++ {
		go loop(false)
	}
	wg.Wait()
}
