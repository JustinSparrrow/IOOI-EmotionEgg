package router_test

import (
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"

	"emotion_database/config"
	"emotion_database/database"
	"emotion_database/model"
	"emotion_database/router"
)

func TestAgentTurns(t *testing.T) {
	r := testRouter(t, false)
	req := func(method, path, token, body string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		q := httptest.NewRequest(method, path, strings.NewReader(body))
		q.Header.Set("Authorization", "Bearer "+token)
		r.ServeHTTP(w, q)
		return w
	}
	call := func(method, path, token, body string, status int) string {
		t.Helper()
		w := req(method, path, token, body)
		if w.Code != status {
			t.Fatalf("%s got %d: %s", path, w.Code, w.Body.String())
		}
		return w.Body.String()
	}
	field := func(body, key string) string {
		var out map[string]any
		if err := json.Unmarshal([]byte(body), &out); err != nil || out[key] == nil {
			t.Fatal(key, err)
		}
		return fmt.Sprint(out[key])
	}
	login := func(user string) string {
		body := fmt.Sprintf(`{"username":"%s","password":"test12345"}`, user)
		call("POST", "/user/register", "", body, 200)
		return field(call("POST", "/user/login", "", body, 200), "token")
	}
	bind := func(token string) string {
		return field(call("POST", "/api/devices", token, `{"name":"egg"}`, 201), "device_token")
	}
	a, b := login("alice"), login("bob")
	da, db, other := bind(a), bind(b), bind(a)
	const turns = "/api/agent/turns"
	const notes = "/api/agent/memories"
	body := func(i int, key, text string) string {
		return fmt.Sprintf(`{"session_key":"%s","event_id":"e%d","occurred_at":"2025-04-02T12:%02d:00+08:00","emotion_label":"sad","text":"%s"}`, key, i, i, text)
	}
	call("POST", turns, a, body(1, "s", "hi"), 401)
	first := call("POST", turns, da, body(1, "s", "数学考试"), 200)
	if field(first, "status") != "completed" || field(first, "steps") != "1" {
		t.Fatal(first)
	}
	note := fmt.Sprintf(`{"interaction_id":%s,"content":"数学考试"}`, field(first, "interaction_id"))
	call("POST", notes, b, note, 404)
	saved := call("POST", notes, a, note, 201)
	if got := call("GET", notes, b, "", 200); got != "[]" {
		t.Fatal(got)
	}
	for _, d := range []string{db, other} {
		if got := call("POST", turns, d, body(2, "s", "接着说"), 200); strings.Contains(got, "数学考试") {
			t.Fatal(got)
		}
	}
	if got := call("POST", turns, db, body(3, "s", "我好烦"), 200); strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	if got := call("POST", turns, da, body(2, "s", "接着说"), 200); !strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	if got := call("POST", turns, da, body(3, "new", "我好烦"), 200); !strings.Contains(got, "数学考试") || !strings.Contains(got, "search_memory") {
		t.Fatal(got)
	}
	if got := call("POST", turns, da, strings.Replace(body(25, "semantic", "你记得测验吗？"), "12:25", "12:03", 1), 200); !strings.Contains(got, "数学考试") || !strings.Contains(got, "search_memory") {
		t.Fatal(got)
	}
	if got := call("POST", turns, da, body(4, "new", "不是，是和朋友吵架了"), 200); strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	if got := call("POST", turns, da, body(5, "new", "还是烦"), 200); strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	call("PUT", "/api/agent/memory-preference", a, `{"paused":true}`, 204)
	if got := call("POST", turns, da, body(6, "new", "记得数学吗"), 200); strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	call("PUT", "/api/agent/memory-preference", a, `{"paused":false}`, 204)
	if got := call("POST", turns, da, body(7, "new", "记得数学吗"), 200); !strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	path := notes + "/" + field(saved, "id")
	call("DELETE", path, b, "", 404)
	call("DELETE", path, a, "", 204)
	if got := call("POST", turns, da, body(8, "other", "我好烦"), 200); strings.Contains(got, "数学考试") {
		t.Fatal(got)
	}
	if got := call("POST", turns, da, body(9, "new", "上次说了什么"), 200); !strings.Contains(got, "我好烦") {
		t.Fatal(got)
	}

	input := body(10, "new", "最近趋势如何，播放动画")
	responses := make(chan *httptest.ResponseRecorder, 6)
	for i := 0; i < cap(responses); i++ {
		go func() { responses <- req("POST", turns, da, input) }()
	}
	var run string
	for i := 0; i < cap(responses); i++ {
		w := <-responses
		if w.Code != 200 {
			t.Fatal(w.Body.String())
		}
		got := w.Body.String()
		if run != "" && field(run, "run_id") != field(got, "run_id") {
			t.Fatal("duplicate run")
		}
		run = got
	}
	if field(run, "steps") != "3" || !strings.Contains(run, "get_emotion_trend") || !strings.Contains(run, "list_feedback_assets") || !strings.Contains(run, "12 次互动") {
		t.Fatal(run)
	}
	path = "/api/agent/runs/" + field(run, "run_id")
	call("GET", path, b, "", 404)
	if got := call("GET", path, a, "", 200); field(got, "reply") != field(run, "reply") {
		t.Fatal(got)
	}
	if got := call("GET", "/log/user/lastInteraction", a, "", 200); field(got, "suggestion") != field(run, "reply") {
		t.Fatal(got)
	}
	call("POST", turns, da, body(10, "different", "最近趋势如何，播放动画"), 409)
	for table, want := range map[any]int64{&model.Message{}: 2, &model.ToolCall{}: 2} {
		var n int64
		if err := database.DB.Model(table).Where("run_id = ?", field(run, "run_id")).Count(&n).Error; err != nil || n != want {
			t.Fatal(n, err)
		}
	}

	// 不合法的工具参数触发降级；原始事件和降级结果仍可回放。
	longQuery := body(23, "limits", "记得"+strings.Repeat("字", 40))
	degraded := call("POST", turns, da, longQuery, 200)
	if field(degraded, "status") != "degraded" || field(degraded, "reason") != "tool_error" {
		t.Fatal(degraded)
	}
	if got := call("POST", turns, da, longQuery, 200); field(got, "run_id") != field(degraded, "run_id") {
		t.Fatal(got)
	}
	if got := call("GET", "/log/user/lastInteraction", a, "", 200); field(got, "suggestion") != field(degraded, "reply") {
		t.Fatal(got)
	}

	t.Setenv("AGENT_MODE", "off")
	config.Load()
	r = router.SetupRouter()
	call("POST", turns, da, body(24, "disabled", "hi"), 404)
	call("POST", "/api/emotion/upload", da, body(24, "disabled", "hi"), 200)
	if got := call("GET", "/log/user/lastInteraction", a, "", 200); field(got, "text") != "hi" {
		t.Fatal(got)
	}
}
