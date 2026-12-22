package router_test

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"os"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"

	"emotion_database/database"
	"emotion_database/queue"
	"emotion_database/repository"
	"emotion_database/service"

	"github.com/gin-gonic/gin"
	"github.com/gorilla/websocket"
	"gorm.io/gorm/logger"
)

func dialDevice(t *testing.T, url, token string) *websocket.Conn {
	t.Helper()
	header := http.Header{"Authorization": []string{"Bearer " + token}}
	c, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(url, "http")+"/api/device/ws", header)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

func TestSocketReconnect(t *testing.T) {
	s := httptest.NewServer(testRouter(t, false))
	defer s.Close()
	url := "ws" + strings.TrimPrefix(s.URL, "http") + "/api/device/ws"
	if c, r, err := websocket.DefaultDialer.Dial(url, nil); err == nil || r == nil || r.StatusCode != 401 {
		if c != nil {
			c.Close()
		}
		t.Fatal(err)
	}
	call := func(method, path, token, body string, status int) map[string]any {
		t.Helper()
		req, _ := http.NewRequest(method, s.URL+path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+token)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		if res.StatusCode != status {
			t.Fatal(path, res.Status)
		}
		var m map[string]any
		if status != 204 {
			if err := json.NewDecoder(res.Body).Decode(&m); err != nil {
				t.Fatal(err)
			}
		}
		return m
	}
	account := `{"username":"socket","password":"testing123"}`
	call("POST", "/user/register", "", account, 200)
	jwt := call("POST", "/user/login", "", account, 200)["token"].(string)
	device := call("POST", "/api/devices", jwt, `{"name":"test"}`, 201)
	token := device["device_token"].(string)
	path := fmt.Sprintf("/api/devices/%.0f", device["device_id"])
	exchange := func(c *websocket.Conn, body string) map[string]any {
		t.Helper()
		c.SetReadDeadline(time.Now().Add(3 * time.Second))
		if err := c.WriteMessage(websocket.TextMessage, []byte(body)); err != nil {
			t.Fatal(err)
		}
		var msg map[string]any
		if err := c.ReadJSON(&msg); err != nil {
			t.Fatal(err)
		}
		if msg["type"] != "ack" {
			t.Fatal(msg)
		}
		return msg["data"].(map[string]any)
	}
	body := `{"type":"upload","event_id":"one","text":"hello","emotion_label":"happy","occurred_at":"2025-01-01T00:10:00+08:00"}`
	first := dialDevice(t, s.URL, token)
	a := exchange(first, body)
	second := dialDevice(t, s.URL, token)
	b := exchange(second, body)
	if a["id"] != b["id"] || b["duplicate"] != true {
		t.Fatal(a, b)
	}
	if _, _, err := first.ReadMessage(); err == nil {
		t.Fatal("old connection still alive")
	}
	if call("GET", path+"/status", jwt, "", 200)["online"] != true {
		t.Fatal("not online")
	}
	run := exchange(second, `{"type":"turn","session_key":"ws","event_id":"two","text":"最近趋势","emotion_label":"sad","occurred_at":"2025-01-01T00:20:00+08:00"}`)
	if run["status"] != "completed" || !strings.Contains(run["reply"].(string), "2 次互动") {
		t.Fatal(run)
	}
	if call("GET", "/api/reports/2025-01-01", jwt, "", 200)["status"] != "pending" {
		t.Fatal("missing report")
	}
	call("DELETE", path, jwt, "", 204)
	if _, _, err := second.ReadMessage(); err == nil {
		t.Fatal("revoked connection still alive")
	}
}

// TestSocketLoad is opt-in. It always targets an isolated local test server.
// Timings exclude registration, connection handshakes and queue draining.
func TestSocketLoad(t *testing.T) {
	if os.Getenv("EGG_LOAD") != "1" {
		t.Skip("set EGG_LOAD=1")
	}
	prev := gin.DefaultWriter
	gin.DefaultWriter = io.Discard
	defer func() { gin.DefaultWriter = prev }()
	r := testRouter(t, false)
	database.DB.Logger = logger.Default.LogMode(logger.Silent)
	server := httptest.NewServer(r)
	defer server.Close()
	pool, _ := database.DB.DB()
	pool.SetMaxOpenConns(24)
	pool.SetMaxIdleConns(8)
	q := testQueue(t)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { q.Run(ctx, 2); close(done) }()
	defer func() { cancel(); <-done }()
	for _, kind := range []string{"upload", "turn"} {
		for _, clients := range []int{1, 8, 32} {
			runLoad(t, server.URL, q, kind, clients)
		}
	}
}

func runLoad(t *testing.T, url string, q *queue.Queue, kind string, clients int) {
	t.Helper()
	rounds := 24
	if os.Getenv("EGG_SOAK") == "1" {
		rounds = 240
	}
	ctx := context.Background()
	svc := service.Emotion{Store: repository.Store{DB: database.DB}}
	sockets := make([]*websocket.Conn, clients)
	first := uint(clients * 100)
	if kind == "turn" {
		first += 10000
	}
	for i := range sockets {
		_, token, err := svc.Bind(ctx, first+uint(i), "load")
		if err != nil {
			t.Fatal(err)
		}
		sockets[i] = dialDevice(t, url, token)
		defer sockets[i].Close()
	}
	results := make(chan time.Duration, clients*rounds)
	start := make(chan struct{})
	var wg sync.WaitGroup
	for _, c := range sockets {
		wg.Add(1)
		go func(c *websocket.Conn) {
			defer wg.Done()
			<-start
			for i := 0; i < rounds; i++ {
				body := fmt.Sprintf(`{"type":"%s","session_key":"test","event_id":"event-%d","occurred_at":"2025-01-01T10:%02d:%02d+08:00","text":"最近趋势","emotion_label":"happy"}`, kind, i, i/60, i%60)
				var reply struct {
					Type string
					ID   string `json:"event_id"`
					Data struct{ Status string }
				}
				now := time.Now()
				c.SetWriteDeadline(now.Add(5 * time.Second))
				c.SetReadDeadline(now.Add(12 * time.Second))
				if c.WriteMessage(websocket.TextMessage, []byte(body)) != nil || c.ReadJSON(&reply) != nil {
					return
				}
				if reply.Type == "ack" && reply.ID == fmt.Sprintf("event-%d", i) && (kind != "turn" || reply.Data.Status == "completed") {
					results <- time.Since(now)
				}
			}
		}(c)
	}
	begin := time.Now()
	close(start)
	wg.Wait()
	elapsed := time.Since(begin)
	close(results)
	var samples []time.Duration
	for d := range results {
		samples = append(samples, d)
	}
	sort.Slice(samples, func(i, j int) bool { return samples[i] < samples[j] })
	if len(samples) == 0 {
		t.Fatal("no acknowledgments")
	}
	quantile := func(p float64) float64 {
		return float64(samples[int(math.Ceil(float64(len(samples))*p))-1]) / float64(time.Millisecond)
	}
	errors := clients*rounds - len(samples)
	t.Logf("LOAD type=%s clients=%d success=%d errors=%d ops/s=%.1f p50=%.2fms p95=%.2fms p99=%.2fms", kind, clients, len(samples), errors, float64(len(samples))/elapsed.Seconds(), quantile(.5), quantile(.95), quantile(.99))
	if errors != 0 {
		t.Fatal("missing or invalid acknowledgements")
	}
	deadline := time.Now().Add(20 * time.Second)
	for {
		var n int64
		if err := database.DB.Table("daily_reports").Where("user_id>=? AND user_id<? AND completed=? AND version=completed", first, first+uint(clients), rounds).Count(&n).Error; err != nil {
			t.Fatal(err)
		}
		if n == int64(clients) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("only %d/%d reports complete", n, clients)
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Logf("DRAIN %s redis_errors=%d", time.Since(begin.Add(elapsed)).Round(time.Millisecond), q.Errors.Load())
}
