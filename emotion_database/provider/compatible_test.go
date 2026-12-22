package provider

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"emotion_database/agent"
)

func TestCompatibleToolRoundTrip(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.Header.Get("Authorization") != "Bearer fake-key" {
			t.Error("missing auth")
		}
		switch r.URL.Path {
		case "/v1/embeddings":
			var in map[string]string
			if err := json.NewDecoder(r.Body).Decode(&in); err != nil || in["model"] != "vec" || in["input"] != "测验" {
				t.Error(in, err)
			}
			fmt.Fprint(w, `{"data":[{"embedding":[0.1,0.5]}]}`)
		case "/v1/chat/completions":
			var in struct {
				Model    string
				Messages []message
				Tools    []struct{ Function agent.Spec }
			}
			if err := json.NewDecoder(r.Body).Decode(&in); err != nil || in.Model != "chat" || len(in.Tools) != 4 || !json.Valid(in.Tools[0].Function.Parameters) {
				t.Error("bad request", err)
				return
			}
			switch len(in.Messages) {
			case 3:
				if in.Messages[1].Content != "history" || !strings.Contains(in.Messages[2].Content, "动画") {
					t.Error(in.Messages)
				}
				fmt.Fprint(w, `{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_xyz","type":"function","function":{"name":"list_feedback_assets","arguments":"{}"}}]}}]}`)
			case 5:
				a, b := in.Messages[3], in.Messages[4]
				if len(a.Calls) != 1 || a.Calls[0].ID != "call_xyz" || b.Role != "tool" || b.CallID != "call_xyz" || !strings.Contains(b.Content, "happy_wave") {
					t.Error("tool result or ID lost")
				}
				fmt.Fprint(w, `{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"text\":\"一起看看！\",\"tone\":\"bright\",\"persona\":\"happy\",\"asset_id\":\"happy_wave\"}"}}]}`)
			default:
				t.Error("unexpected messages", len(in.Messages))
			}
		default:
			t.Error(r.URL.Path)
		}
	}))
	defer server.Close()
	client, err := New(server.URL+"/v1/", "fake-key", "chat", "vec")
	if err != nil {
		t.Fatal(err)
	}
	got := (agent.Engine{Model: client, Timeout: time.Second}).Run(context.Background(), agent.Input{Text: "动画", History: []agent.Message{{Role: "user", Content: "history"}}}, agent.Tools(nil))
	if got.Status != "completed" || got.Steps != 2 || got.Reply.Text != "一起看看！" {
		t.Fatal(got)
	}
	v, err := client.Embed(context.Background(), "测验")
	if err != nil || len(v) != 2 {
		t.Fatal(v, err)
	}
}

func TestInvalidProvider(t *testing.T) {
	if _, err := New("http://example.org/v1", "", "chat", "vec"); err == nil {
		t.Fatal("unencrypted remote URL accepted")
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/embeddings" {
			fmt.Fprint(w, `{"data":[{"embedding":[0,0]}]}`)
			return
		}
		http.Error(w, "private body", 429)
	}))
	defer server.Close()
	c, err := New(server.URL, "fake-key", "chat", "vec")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := c.Embed(context.Background(), "x"); err == nil {
		t.Fatal("accepted zero vector")
	}
	if _, err := c.Next(context.Background(), agent.Input{}); err == nil || strings.Contains(err.Error(), "private") || !strings.Contains(err.Error(), "429") {
		t.Fatal(err)
	}
}
