package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
)

// MockModel implements the same call/observation protocol as a model adapter.
// Only the choice of action is scripted. All observations come from real tools.
type MockModel struct{}

func (MockModel) Next(ctx context.Context, in Input) (Decision, error) {
	if err := ctx.Err(); err != nil {
		return Decision{}, err
	}
	request := func(name, args string) (Decision, error) {
		return Decision{Call: &Call{Name: name, Arguments: json.RawMessage(args)}}, nil
	}
	has := func(s string) bool { return strings.Contains(in.Text, s) }
	persona, tone := "neutral", "gentle"
	text := "我在听，你想从哪里说起？"
	switch in.Emotion {
	case "happy":
		persona, tone, text = "happy", "bright", "听起来这件事让你很开心！想分享一下吗？"
	case "angry":
		tone, text = "calm", "听起来你有些生气。我们可以慢慢说。"
	case "sad":
		persona, text = "sad", "我在这里陪你，愿意说说发生了什么吗？"
	case "fear":
		tone, text = "calm", "我们先慢慢呼吸，你想说说担心的事吗？"
	case "disgust":
		text = "听起来这件事让你不太舒服。"
	case "surprise":
		persona, text = "surprise", "听起来有点意外，后来呢？"
	}
	var asset string
	if len(in.Observations) == 0 {
		switch {
		case has("趋势") || has("最近") || has("这周"):
			return request("get_emotion_trend", `{"days":7}`)
		case has("上次") || has("之前说"):
			return request("get_recent_interactions", `{"limit":1}`)
		case has("不是"):
			text = "谢谢你告诉我。你愿意聊聊真正让你烦恼的事吗？"
		case has("记得") || has("烦"):
			if !has("记得") {
				for _, msg := range in.History {
					if msg.Role == "user" && strings.Contains(msg.Content, "不是") {
						return Decision{Reply: &Reply{"我们接着聊你现在的感受吧。", "neutral", "gentle", "neutral_idle"}}, nil
					}
				}
				return request("search_memory", `{"latest":true}`)
			}
			query := ""
			if _, after, ok := strings.Cut(in.Text, "记得"); ok && strings.Trim(after, " 吗？?") != "" {
				query = strings.Trim(after, " 吗？?")
			}
			if query == "" {
				return request("search_memory", `{"latest":true}`)
			}
			args, _ := json.Marshal(map[string]string{"query": query})
			return request("search_memory", string(args))
		case has("接着说") && len(in.History) >= 2:
			text = "刚才你提到「" + in.History[len(in.History)-2].Content + "」，后来呢？"
		}
	}
	for _, obs := range in.Observations {
		switch obs.Call.Name {
		case "get_emotion_trend":
			var t Trend
			if err := json.Unmarshal(obs.Data, &t); err != nil {
				return Decision{}, err
			}
			text = fmt.Sprintf("截至这次对话，近 %d 天共记录了 %d 次互动，其中 %d 次是开心，%d 次是难过。", t.Days, t.Total, t.Counts["happy"], t.Counts["sad"])
		case "get_recent_interactions":
			var rows []Recent
			if err := json.Unmarshal(obs.Data, &rows); err != nil {
				return Decision{}, err
			}
			text = "还没有更早的互动记录。"
			if len(rows) > 0 {
				text = "上一次你提到「" + rows[0].Text + "」。"
			}
		case "search_memory":
			var notes []string
			if err := json.Unmarshal(obs.Data, &notes); err != nil {
				return Decision{}, err
			}
			if len(notes) > 0 {
				text = "你之前记录过「" + notes[0] + "」，和这件事有关吗？"
			}
		case "list_feedback_assets":
			var options map[string]string
			if err := json.Unmarshal(obs.Data, &options); err != nil {
				return Decision{}, err
			}
			asset = options[persona]
			if asset == "" {
				return Decision{}, errors.New("asset unavailable")
			}
		}
	}
	if has("动画") && asset == "" {
		return request("list_feedback_assets", "{}")
	}
	if asset == "" {
		asset = assets[persona]
	}
	return Decision{Reply: &Reply{text, persona, tone, asset}}, nil
}
