// Package realtime owns device sockets. Business logic runs outside the read
// loop, so control frames and user cancellation work during slow turns.
package realtime

import (
	"context"
	"encoding/json"
	"net/http"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

type Request struct {
	Type    string          `json:"type"`
	EventID string          `json:"event_id"`
	Raw     json.RawMessage `json:"-"`
}
type Response struct {
	Type    string `json:"type"`
	EventID string `json:"event_id,omitempty"`
	Data    any    `json:"data,omitempty"`
	Error   string `json:"error,omitempty"`
}
type Handler func(context.Context, Request) Response

type Hub struct {
	mu      sync.Mutex
	devices map[uint]*peer
	stopped bool
	wg      sync.WaitGroup
	ping    time.Duration
}

func New() *Hub { return &Hub{devices: make(map[uint]*peer), ping: 15 * time.Second} }
func (h *Hub) Online(id uint) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.devices[id] != nil
}
func (h *Hub) Disconnect(id uint) {
	h.mu.Lock()
	p := h.devices[id]
	h.mu.Unlock()
	if p != nil {
		p.cancel()
	}
}
func (h *Hub) Shutdown(ctx context.Context) error {
	h.mu.Lock()
	h.stopped = true
	for _, p := range h.devices {
		p.cancel()
	}
	h.mu.Unlock()
	done := make(chan struct{})
	go func() { h.wg.Wait(); close(done) }()
	select {
	case <-done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

type job struct {
	Request
	ctx    context.Context
	cancel context.CancelFunc
}
type peer struct {
	conn    *websocket.Conn
	ctx     context.Context
	cancel  context.CancelFunc
	out     chan Response
	in      chan job
	mu      sync.Mutex
	pending map[string]context.CancelFunc
}

func (h *Hub) Serve(w http.ResponseWriter, r *http.Request, id uint, handle Handler) {
	upgrader := websocket.Upgrader{HandshakeTimeout: 5 * time.Second}
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	p := &peer{conn: conn, ctx: ctx, cancel: cancel, in: make(chan job, 8), out: make(chan Response, 16), pending: make(map[string]context.CancelFunc)}
	h.mu.Lock()
	if h.stopped {
		h.mu.Unlock()
		cancel()
		conn.Close()
		return
	}
	h.wg.Add(1)
	previous := h.devices[id]
	h.devices[id] = p
	h.mu.Unlock()
	if previous != nil {
		previous.cancel()
	}
	defer func() {
		h.mu.Lock()
		if h.devices[id] == p {
			delete(h.devices, id)
		}
		h.mu.Unlock()
		h.wg.Done()
	}()
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); p.write(h.ping) }()
	go func() { defer wg.Done(); p.process(handle) }()
	p.read(3 * h.ping)
	cancel()
	wg.Wait()
}

// A slow reader must not cause unbounded buffering. Unacknowledged events
// can be replayed using the same event_id after reconnecting.
func (p *peer) send(v Response) {
	select {
	case p.out <- v:
	default:
		p.cancel()
	}
}
func (p *peer) write(interval time.Duration) {
	defer p.cancel()
	defer p.conn.Close()
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-p.ctx.Done():
			_ = p.conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseGoingAway, "closing"), time.Now().Add(time.Second))
			return
		case <-ticker.C:
			if p.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)) != nil {
				return
			}
		case msg := <-p.out:
			if p.ctx.Err() != nil {
				return
			}
			p.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
			if p.conn.WriteJSON(msg) != nil {
				return
			}
		}
	}
}
func (p *peer) read(timeout time.Duration) {
	p.conn.SetReadLimit(128 << 10)
	renew := func(string) error { return p.conn.SetReadDeadline(time.Now().Add(timeout)) }
	_ = renew("")
	p.conn.SetPongHandler(renew)
	for p.ctx.Err() == nil {
		kind, data, err := p.conn.ReadMessage()
		if err != nil {
			return
		}
		var req Request
		if kind != websocket.TextMessage || json.Unmarshal(data, &req) != nil || len(req.EventID) > 512 {
			p.send(Response{Type: "error", Error: "invalid_frame"})
			continue
		}
		if req.Type == "ping" {
			p.send(Response{Type: "pong", EventID: req.EventID})
			continue
		}
		if req.EventID == "" {
			p.send(Response{Type: "error", Error: "missing_event_id"})
			continue
		}
		req.Raw = data
		p.enqueue(req)
	}
}

func (p *peer) enqueue(req Request) {
	p.mu.Lock()
	defer p.mu.Unlock()
	stop, exists := p.pending[req.EventID]
	fail := func(code string) { p.send(Response{Type: "error", EventID: req.EventID, Error: code}) }
	if req.Type == "cancel" {
		if !exists {
			fail("not_pending")
			return
		}
		stop()
		return
	}
	if exists {
		fail("in_progress")
		return
	}
	ctx, cancel := context.WithCancel(p.ctx)
	select {
	case p.in <- job{req, ctx, cancel}:
		p.pending[req.EventID] = cancel
	default:
		cancel()
		fail("busy")
	}
}

func (p *peer) process(handle Handler) {
	for {
		select {
		case <-p.ctx.Done():
			return
		case j := <-p.in:
			if p.ctx.Err() != nil {
				return
			}
			var reply Response
			if j.ctx.Err() == nil {
				ctx, stop := context.WithTimeout(j.ctx, 10*time.Second)
				reply = handle(ctx, j.Request)
				stop()
			}
			p.mu.Lock()
			if j.ctx.Err() != nil {
				reply = Response{Type: "cancelled"}
			}
			delete(p.pending, j.EventID)
			j.cancel()
			reply.EventID = j.EventID
			p.send(reply)
			p.mu.Unlock()
		}
	}
}
