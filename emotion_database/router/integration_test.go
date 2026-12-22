package router_test

import (
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"

	"emotion_database/config"
	"emotion_database/database"
	"emotion_database/router"

	"github.com/gin-gonic/gin"
	"github.com/golang-jwt/jwt/v5"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
)

func testRouter(t *testing.T, legacy bool) *gin.Engine {
	t.Helper()
	dsn := os.Getenv("EGG_TEST_DSN")
	if dsn == "" {
		t.Skip("set EGG_TEST_DSN to a PostgreSQL keyword DSN")
	}
	open := func(d string) *gorm.DB {
		db, err := gorm.Open(postgres.Open(d), &gorm.Config{})
		if err != nil {
			t.Fatal(err)
		}
		pool, err := db.DB()
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { pool.Close() })
		return db
	}
	admin := open(dsn)
	schema := fmt.Sprintf("egg_test_%d", time.Now().UnixNano())
	if err := admin.Exec("CREATE SCHEMA " + schema).Error; err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := admin.Exec("DROP SCHEMA " + schema + " CASCADE").Error; err != nil {
			t.Error(err)
		}
	})
	db := open(dsn + " search_path=" + schema)
	if legacy {
		// 模拟旧表已有多条没有设备编号的记录。
		if err := db.Exec("CREATE TABLE emotion_interactions (id bigserial PRIMARY KEY, user_id bigint NOT NULL, timestamp timestamptz, emotion_label text)").Error; err != nil {
			t.Fatal(err)
		}
		if err := db.Exec("INSERT INTO emotion_interactions(user_id,timestamp,emotion_label) VALUES(1,'2023-01-01T01:00:00Z','calm'),(1,'2023-01-01T02:00:00Z','happy')").Error; err != nil {
			t.Fatal(err)
		}
	}
	if err := database.Migrate(db); err != nil {
		t.Fatal(err)
	}
	if err := database.Migrate(db); err != nil {
		t.Fatal(err)
	}
	for _, index := range []string{"idx_user_time", "idx_device_event"} {
		if !db.Migrator().HasIndex("emotion_interactions", index) {
			t.Fatalf("missing index %s", index)
		}
	}
	database.DB = db
	t.Setenv("AGENT_MODE", "mock")
	t.Setenv("EMBEDDING_MODE", "mock")
	t.Setenv("JWT_SECRET", "temporary-integration-test-signing-secret")
	config.Load()
	gin.SetMode(gin.TestMode)
	return router.SetupRouter()
}

func TestDeviceAndHistory(t *testing.T) {
	r := testRouter(t, true)
	request := func(method, path, token, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		return w
	}
	call := func(method, path, token, body string, status int) string {
		t.Helper()
		w := request(method, path, token, body)
		if w.Code != status {
			t.Fatalf("%s got %d want %d: %s", path, w.Code, status, w.Body.String())
		}
		return w.Body.String()
	}
	field := func(data, key string) string {
		t.Helper()
		var result map[string]any
		if err := json.Unmarshal([]byte(data), &result); err != nil || result[key] == nil {
			t.Fatalf("missing %s", key)
		}
		return fmt.Sprint(result[key])
	}
	login := func(name string) string {
		body := fmt.Sprintf(`{"username":"%s","password":"test-password"}`, name)
		call("POST", "/user/register", "", body, 200)
		return field(call("POST", "/user/login", "", body, 200), "token")
	}
	call("GET", "/healthz", "", "", 200)
	a, b := login("alice"), login("bob")
	const all = "/api/emotion/all"
	const upload = "/api/emotion/upload"
	const stats = "/api/emotions/dominant?filter="
	for _, path := range []string{all, "/api/emotion-years", stats + "year&year=2024"} {
		call("GET", path, "", "", 401)
	}
	expired, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"user_id": 1, "exp": 1}).SignedString([]byte(config.Get().JWT.Secret))
	call("GET", all, expired, "", 401)
	bind := call("POST", "/api/devices", a, `{"name":"demo"}`, 201)
	device := field(bind, "device_token")
	revoke := "/api/devices/" + field(bind, "device_id")
	call("DELETE", revoke, b, "", 404)
	call("GET", all, device, "", 401)
	const event = `{"event_id":"a","occurred_at":"2024-12-31T16:01:00.123456789Z","text":"one","emotion_label":"calm","user_id":2}`
	call("POST", upload, "", event, 401)
	call("POST", upload, a, event, 401)
	call("POST", upload, device, strings.Replace(event, "calm", "invalid", 1), 400)
	responses := make(chan *httptest.ResponseRecorder, 8)
	for i := 0; i < cap(responses); i++ {
		go func() { responses <- request("POST", upload, device, event) }()
	}
	created := 0
	var eventID string
	for i := 0; i < cap(responses); i++ {
		w := <-responses
		if w.Code != 200 {
			t.Fatal(w.Body.String())
		}
		id := field(w.Body.String(), "id")
		if eventID != "" && eventID != id {
			t.Fatal("retry returned a different id")
		}
		eventID = id
		if field(w.Body.String(), "duplicate") == "false" {
			created++
		}
	}
	if created != 1 {
		t.Fatal("created", created)
	}
	call("POST", upload, device, strings.Replace(event, "one", "changed", 1), 409)
	call("POST", upload, device, `{"event_id":"b","occurred_at":"2025-01-01T00:20:00+08:00","text":"two","emotion_label":"sad"}`, 200)
	call("POST", upload, device, `{"event_id":"c","occurred_at":"2024-12-31T12:20:00+08:00","text":"three","emotion_label":"happy"}`, 200)
	call("POST", upload, device, `{"event_id":"d","occurred_at":"2024-12-01T12:20:00+08:00","text":"four","emotion_label":"fear"}`, 200)
	get := func(path string) string { return call("GET", path, a, "", 200) }
	if got := call("GET", all+"?user_id=1", b, "", 200); got != "[]" {
		t.Fatal(got)
	}
	if got := call("GET", "/api/emotion-years", b, "", 200); got != "[]" {
		t.Fatal(got)
	}
	if got := get("/api/emotion-years"); got != "[2025,2024,2023]" {
		t.Fatal(got)
	}
	if field(get("/log/user/profile"), "log_count") != "6" {
		t.Fatal("count")
	}
	if field(get("/log/user/lastInteraction"), "text") != "two" {
		t.Fatal("latest")
	}
	if got := get(all + "?date=2025-01-01"); strings.Count(got, "\"timestamp\"") != 2 || !strings.Contains(got, "neutral") {
		t.Fatal(got)
	}
	if got := get(all + "?date=2025-01-01&page_size=1&page=2"); strings.Count(got, "\"timestamp\"") != 1 || !strings.Contains(got, "\"one\"") {
		t.Fatal(got)
	}
	for query, want := range map[string]string{
		"year&year=2024":                 "2024-12",
		"week&year=2024&month=12&week=1": "2024-12-01",
		"week&year=2024&month=12&week=6": "2024-12-31",
		"day&year=2025&month=1&day=1":    "00:00",
	} {
		got := get(stats + query)
		if strings.Count(got, "emotion_label") != 1 || !strings.Contains(got, want) {
			t.Fatal(got)
		}
	}
	if got := get(stats + "month&year=2024&month=12"); !strings.Contains(got, "Week 6") || !strings.Contains(got, "Week 1") {
		t.Fatal(got)
	}
	call("GET", stats+"day&year=2025&month=2&day=29", a, "", 400)
	call("GET", all+"?page_size=101", a, "", 400)
	call("DELETE", revoke, a, "", 204)
	call("POST", upload, device, event, 401)
}

func TestSimulator(t *testing.T) {
	server := httptest.NewServer(testRouter(t, false))
	defer server.Close()
	for _, flags := range [][]string{nil, {"-agent"}, {"-ws"}} {
		cmd := exec.Command("go", append([]string{"run", "../cmd/simulator", "-url", server.URL}, flags...)...)
		// 模拟器会输出一次性演示密码，测试日志只保留错误。
		cmd.Stderr = os.Stderr
		if err := cmd.Run(); err != nil {
			t.Fatal(err)
		}
	}
}
