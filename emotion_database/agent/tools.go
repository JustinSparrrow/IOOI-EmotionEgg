package agent

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"sort"
	"strings"
	"unicode/utf8"
)

var assets = map[string]string{"happy": "happy_wave", "neutral": "neutral_idle", "sad": "sad_listen", "angry": "angry_pause", "fear": "fear_breathe", "disgust": "disgust_pause", "surprise": "surprise_wave"}
var tones = map[string]bool{"gentle": true, "calm": true, "bright": true}

type Recent struct {
	Text    string `json:"text"`
	Emotion string `json:"emotion"`
}
type Trend struct {
	Days   int            `json:"days"`
	Total  int            `json:"total"`
	Counts map[string]int `json:"counts"`
}

// Reader 由服务端绑定本轮的用户与时间。模型无权选择数据所有者。
type Reader interface {
	Recent(context.Context, int) ([]Recent, error)
	Trend(context.Context, int) (Trend, error)
	Search(context.Context, string) ([]string, error)
}

type Tool struct {
	Description, Parameters string
	Execute                 func(context.Context, json.RawMessage) (json.RawMessage, error)
}
type Registry map[string]Tool

func (r Registry) Specs() []Spec {
	specs := make([]Spec, 0, len(r))
	for name, t := range r {
		specs = append(specs, Spec{name, t.Description, json.RawMessage(t.Parameters)})
	}
	sort.Slice(specs, func(i, j int) bool { return specs[i].Name < specs[j].Name })
	return specs
}

var errArguments = errors.New("invalid arguments")

func typed[A any](description, params string, run func(context.Context, A) (any, error)) Tool {
	return Tool{description, params, func(ctx context.Context, raw json.RawMessage) (json.RawMessage, error) {
		raw = bytes.TrimSpace(raw)
		if len(raw) == 0 || len(raw) > 512 || raw[0] != '{' {
			return nil, errArguments
		}
		decoder := json.NewDecoder(bytes.NewReader(raw))
		decoder.DisallowUnknownFields()
		var args A
		if decoder.Decode(&args) != nil || decoder.Decode(new(any)) != io.EOF {
			return nil, errArguments
		}
		value, err := run(ctx, args)
		if err != nil {
			return nil, err
		}
		return json.Marshal(value)
	}}
}
func Tools(reader Reader) Registry {
	type recent struct {
		Limit int `json:"limit"`
	}
	type trend struct {
		Days int `json:"days"`
	}
	type search struct {
		Query  string `json:"query"`
		Latest bool   `json:"latest"`
	}
	return Registry{
		"get_recent_interactions": typed("查看本轮之前的互动", `{"type":"object","properties":{"limit":{"type":"integer","minimum":1,"maximum":5}},"required":["limit"],"additionalProperties":false}`, func(ctx context.Context, a recent) (any, error) {
			if a.Limit < 1 || a.Limit > 5 {
				return nil, errArguments
			}
			return reader.Recent(ctx, a.Limit)
		}),
		"get_emotion_trend": typed("统计截至本轮的情绪分布", `{"type":"object","properties":{"days":{"type":"integer","minimum":1,"maximum":30}},"required":["days"],"additionalProperties":false}`, func(ctx context.Context, a trend) (any, error) {
			if a.Days < 1 || a.Days > 30 {
				return nil, errArguments
			}
			return reader.Trend(ctx, a.Days)
		}),
		"search_memory": typed("查询用户主动保存的记忆", `{"type":"object","properties":{"query":{"type":"string","minLength":1,"maxLength":32},"latest":{"const":true}},"oneOf":[{"required":["query"]},{"required":["latest"]}],"additionalProperties":false}`, func(ctx context.Context, a search) (any, error) {
			q := strings.TrimSpace(a.Query)
			if (q == "") != a.Latest || utf8.RuneCountInString(q) > 32 {
				return nil, errArguments
			}
			return reader.Search(ctx, q)
		}),
		"list_feedback_assets": typed("列出可播放的角色动画", `{"type":"object","properties":{},"additionalProperties":false}`, func(context.Context, struct{}) (any, error) { return assets, nil }),
	}
}
