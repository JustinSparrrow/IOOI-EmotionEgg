package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"emotion_database/config"
	"emotion_database/database"
	"emotion_database/queue"
	"emotion_database/realtime"
	"emotion_database/repository"
	"emotion_database/router"

	"github.com/redis/go-redis/v9"
)

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}

func run() error {
	cfg := config.Load()
	database.InitDB()
	pool, err := database.DB.DB()
	if err != nil {
		return err
	}
	defer pool.Close()
	hub := realtime.New()
	r := router.WithHub(hub)
	if err := r.SetTrustedProxies(cfg.Server.TrustedProxies); err != nil {
		return err
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	done := make(chan struct{})
	if cfg.RedisAddr != "" {
		client := redis.NewClient(&redis.Options{Addr: cfg.RedisAddr, Password: cfg.RedisPassword, DialTimeout: time.Second, ReadTimeout: time.Second, WriteTimeout: time.Second, MaxRetries: -1, ContextTimeoutEnabled: true})
		defer client.Close()
		q := &queue.Queue{Redis: client, Key: cfg.QueueKey, Store: repository.Store{DB: database.DB}}
		go func() { defer close(done); q.Run(ctx, 2) }()
	} else {
		log.Print("未设置 REDIS_ADDR，保留待处理日报，暂停队列")
		close(done)
	}
	server := &http.Server{Addr: ":" + cfg.Server.Port, Handler: r, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, WriteTimeout: 30 * time.Second, IdleTimeout: 60 * time.Second}
	stopped := make(chan error, 1)
	go func() {
		log.Printf("服务启动于 http://localhost%s", server.Addr)
		stopped <- server.ListenAndServe()
	}()
	select {
	case err = <-stopped:
		cancel()
	case <-ctx.Done():
	}
	shutdown, stop := context.WithTimeout(context.Background(), 12*time.Second)
	defer stop()
	drain := make(chan error, 1)
	go func() { drain <- hub.Shutdown(shutdown) }()
	err = errors.Join(err, server.Shutdown(shutdown), <-drain)
	select {
	case <-done:
	case <-shutdown.Done():
		return errors.Join(err, shutdown.Err())
	}
	return err
}
