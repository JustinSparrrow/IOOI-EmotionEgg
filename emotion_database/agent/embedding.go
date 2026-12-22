package agent

import (
	"context"
	"errors"
	"math"
	"strings"
)

// Space identifies a model and its preprocessing version. Only compare
// vectors from the same space, even if two models have the same dimension.
type Embedder interface {
	Space() string
	Embed(context.Context, string) ([]float32, error)
}

var ErrVector = errors.New("invalid embedding")

func Cosine(a, b []float32) (float64, bool) {
	if len(a) == 0 || len(a) != len(b) || len(a) > 8192 {
		return 0, false
	}
	var aa, bb, ab float64
	for i := range a {
		x, y := float64(a[i]), float64(b[i])
		aa += x * x
		bb += y * y
		ab += x * y
	}
	if aa == 0 || bb == 0 {
		return 0, false
	}
	score := ab / math.Sqrt(aa*bb)
	return score, !math.IsNaN(score) && !math.IsInf(score, 0)
}

// MockEmbedder uses fixed concept axes to exercise non-literal matches
// offline. It deliberately makes no general language-understanding claim.
type MockEmbedder struct{}

func (MockEmbedder) Space() string { return "mock:zh-concepts:v2" }
func (MockEmbedder) Embed(ctx context.Context, text string) ([]float32, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	concepts := [][]string{
		{"考试", "测验", "考核", "期中", "期末", "月考", "答题"},
		{"数学", "代数", "几何", "算术"},
		{"朋友", "同伴", "好友", "同学"},
		{"吵架", "争执", "矛盾", "闹别扭"},
		{"担心", "焦虑", "紧张", "压力", "不安"},
		{"开心", "高兴", "快乐", "喜悦"},
		{"失眠", "睡不着", "睡眠", "熬夜"},
		{"跑步", "锻炼", "运动", "健身"},
		{"面试", "求职", "找工作", "实习"},
	}
	v := make([]float32, len(concepts)+64)
	for i, words := range concepts {
		for _, word := range words {
			if strings.Contains(text, word) {
				v[i] = 1
				break
			}
		}
	}
	if _, ok := Cosine(v, v); !ok {
		// Unknown words get a deterministic lexical sketch, not a shared unknown concept.
		for _, ch := range strings.ToLower(text) {
			v[len(concepts)+int(ch)%64]++
		}
	}
	return v, nil
}
