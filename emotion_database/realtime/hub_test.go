package realtime

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestCancelBackpressureAndShutdown(t *testing.T) {
	hub := New()
	started := make(chan struct{})
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hub.Serve(w, r, 1, func(ctx context.Context, req Request) Response {
			if req.EventID == "slow" {
				close(started)
				<-ctx.Done()
			}
			return Response{Type: "ack"}
		})
	}))
	defer s.Close()
	conn, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(s.URL, "http"), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetReadDeadline(time.Now().Add(4 * time.Second))
	send := func(kind, id string) {
		if err := conn.WriteJSON(Request{Type: kind, EventID: id}); err != nil {
			t.Fatal(err)
		}
	}
	read := func() Response {
		var r Response
		if err := conn.ReadJSON(&r); err != nil {
			t.Fatal(err)
		}
		return r
	}
	send("upload", "slow")
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("not started")
	}
	for _, id := range []string{"a", "b", "c", "d", "e", "f", "g", "h", "i"} {
		send("upload", id)
	}
	if r := read(); r.EventID != "i" || r.Error != "busy" {
		t.Fatal(r)
	}
	send("ping", "")
	if r := read(); r.Type != "pong" {
		t.Fatal(r)
	}
	send("cancel", "slow")
	if r := read(); r.Type != "cancelled" {
		t.Fatal(r)
	}
	for _, id := range []string{"a", "b", "c", "d", "e", "f", "g", "h"} {
		if r := read(); r.EventID != id || r.Type != "ack" {
			t.Fatal(r)
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := hub.Shutdown(ctx); err != nil || hub.Online(1) {
		t.Fatal(err)
	}
}

func TestMissingPong(t *testing.T) {
	h := New()
	h.ping = 40 * time.Millisecond
	done := make(chan struct{})
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h.Serve(w, r, 1, nil)
		close(done)
	}))
	defer s.Close()
	c, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(s.URL, "http"), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("idle connection not removed")
	}
}
