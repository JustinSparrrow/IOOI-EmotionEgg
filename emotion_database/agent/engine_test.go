package agent

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"
)

type modelFunc func(context.Context, Input) (Decision, error)

func (f modelFunc) Next(ctx context.Context, in Input) (Decision, error) { return f(ctx, in) }

func TestGuardrails(t *testing.T) {
	call := func(name, args string) Decision {
		return Decision{Call: &Call{Name: name, Arguments: json.RawMessage(args)}}
	}
	for _, tc := range []struct {
		reason   string
		decision Decision
	}{
		{"invalid_output", Decision{}},
		{"invalid_output", Decision{Reply: &Reply{"ok", "neutral", "calm", "unlisted"}}},
		{"unknown_tool", call("write_memory", "{}")},
		{"tool_error", call("get_emotion_trend", `{"days":7,"user_id":2}`)},
		{"tool_error", call("get_recent_interactions", `{"limit":6}`)},
		{"tool_error", call("get_emotion_trend", `{"days":0}`)},
		{"tool_error", call("search_memory", `{"query":" "}`)},
		{"step_limit", call("list_feedback_assets", "{}")},
		{"budget", Decision{Reply: &Reply{Text: strings.Repeat("a", budget)}}},
	} {
		e := Engine{Model: modelFunc(func(context.Context, Input) (Decision, error) { return tc.decision, nil }), Timeout: time.Second}
		got := e.Run(context.Background(), Input{}, Tools(nil))
		if got.Status != "degraded" || got.Reason != tc.reason || got.Reply.Asset != "neutral_idle" || len(got.Calls) > maxCalls {
			t.Fatal(tc, got)
		}
	}
}
func TestTimeoutAndErrors(t *testing.T) {
	for reason, model := range map[string]modelFunc{
		"timeout": func(ctx context.Context, _ Input) (Decision, error) { <-ctx.Done(); return Decision{}, ctx.Err() },
		"model_error": func(context.Context, Input) (Decision, error) {
			return Decision{}, errors.New("private provider error")
		},
	} {
		got := (Engine{Model: model, Timeout: 20 * time.Millisecond}).Run(context.Background(), Input{}, nil)
		if got.Reason != reason || got.Status != "degraded" {
			t.Fatal(got)
		}
	}
}
func TestObservationFeedsDecision(t *testing.T) {
	steps := 0
	e := Engine{Timeout: time.Second, Model: modelFunc(func(_ context.Context, in Input) (Decision, error) {
		steps++
		if len(in.Tools) != 4 || in.RemainingBudget <= 0 {
			t.Fatal("missing tool metadata or budget")
		}
		if steps == 1 {
			return Decision{Call: &Call{Name: "list_feedback_assets", Arguments: json.RawMessage("{}")}}, nil
		}
		if len(in.Observations) != 1 || !strings.Contains(string(in.Observations[0].Data), "happy_wave") {
			t.Fatal(in)
		}
		return Decision{Reply: &Reply{"好呀", "happy", "bright", "happy_wave"}}, nil
	})}
	result := e.Run(context.Background(), Input{}, Tools(nil))
	if result.Status != "completed" || len(result.Calls) != 1 || steps != 2 {
		t.Fatal(result)
	}
}
