// Package agent isolates the bounded model/tool loop from HTTP and persistence.
package agent

import (
	"context"
	"encoding/json"
	"strings"
	"time"
	"unicode/utf8"
)

type Model interface {
	Next(context.Context, Input) (Decision, error)
}

type Input struct {
	Text            string
	Emotion         string
	History         []Message
	Tools           []Spec
	Observations    []Observation
	RemainingBudget int
}

type Message struct {
	Role    string `json:"role"`
	Content string `json:"content"`
}

type Spec struct {
	Name        string          `json:"name"`
	Description string          `json:"description"`
	Parameters  json.RawMessage `json:"parameters"`
}
type Call struct {
	ID        string `json:"id,omitempty"`
	Name      string
	Arguments json.RawMessage
}
type Observation struct {
	Call Call
	Data json.RawMessage
}
type Decision struct {
	Call  *Call
	Reply *Reply
}
type Reply struct {
	Text    string `json:"text"`
	Persona string `json:"persona"`
	Tone    string `json:"tone"`
	Asset   string `json:"asset_id"`
}

type Trace struct {
	Name       string `json:"name"`
	Status     string `json:"status"`
	DurationMS int64  `json:"duration_ms"`
}

type Result struct {
	Reply  Reply   `json:"reply"`
	Status string  `json:"status"`
	Reason string  `json:"reason,omitempty"`
	Calls  []Trace `json:"tools"`
	Steps  int     `json:"steps"`
}

type Engine struct {
	Model   Model
	Timeout time.Duration
}

const (
	maxCalls = 3
	// 模拟模型没有 tokenizer。累计限制每次往返的 JSON 字节数，真实适配器另行核算 token。
	budget = 64 * 1024
)

func (e Engine) Run(parent context.Context, in Input, tools Registry) Result {
	ctx, cancel := context.WithTimeout(parent, e.Timeout)
	defer cancel()
	result := Result{Status: "degraded", Calls: []Trace{}, Reply: Reply{"我在听。你愿意再说一点吗？", "neutral", "gentle", "neutral_idle"}}
	fail := func(reason string) Result {
		if ctx.Err() != nil {
			reason = "timeout"
		}
		result.Reason = reason
		return result
	}
	in.Tools = tools.Specs()
	in.Observations = nil
	remaining := budget
	for step := 1; step <= maxCalls+1; step++ {
		if ctx.Err() != nil {
			return fail("timeout")
		}
		raw, err := json.Marshal(in)
		remaining -= len(raw)
		if err != nil || remaining <= 0 {
			return fail("budget")
		}
		in.RemainingBudget = remaining
		result.Steps = step
		d, err := e.Model.Next(ctx, in)
		if err != nil || ctx.Err() != nil {
			return fail("model_error")
		}
		raw, err = json.Marshal(d)
		if err != nil {
			return fail("invalid_output")
		}
		remaining -= len(raw)
		if remaining < 0 {
			return fail("budget")
		}
		if (d.Call == nil) == (d.Reply == nil) {
			return fail("invalid_output")
		}
		if d.Reply != nil {
			r := *d.Reply
			if strings.TrimSpace(r.Text) == "" || utf8.RuneCountInString(r.Text) > 512 || assets[r.Persona] == "" || assets[r.Persona] != r.Asset || !tones[r.Tone] {
				return fail("invalid_output")
			}
			result.Reply = r
			result.Status = "completed"
			return result
		}
		if step > maxCalls {
			return fail("step_limit")
		}
		call := *d.Call
		tool, ok := tools[call.Name]
		if !ok {
			return fail("unknown_tool")
		}
		started := time.Now()
		data, err := tool.Execute(ctx, call.Arguments)
		trace := Trace{Name: call.Name, Status: "ok", DurationMS: time.Since(started).Milliseconds()}
		if err != nil || ctx.Err() != nil || !json.Valid(data) {
			trace.Status = "failed"
			result.Calls = append(result.Calls, trace)
			return fail("tool_error")
		}
		result.Calls = append(result.Calls, trace)
		in.Observations = append(in.Observations, Observation{call, data})
	}
	return fail("step_limit")
}
