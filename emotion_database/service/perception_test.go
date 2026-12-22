package service

import (
	"context"
	"testing"
)

func TestPerception(t *testing.T) {
	p := MockPerception()
	sample := Sample{Transcript: "hello"}
	text, label, err := p.Recognize(context.Background(), sample)
	if err != nil || text != "hello" || label != "neutral" {
		t.Fatal(text, label, err)
	}
	ctx, stop := context.WithCancel(context.Background())
	stop()
	if _, _, err := p.Recognize(ctx, sample); err == nil {
		t.Fatal("cancel ignored")
	}
	if _, _, err := p.Recognize(context.Background(), Sample{}); err == nil {
		t.Fatal("missing speech")
	}
}

func BenchmarkRecognition(b *testing.B) {
	ctx := context.Background()
	p := MockPerception()
	sample := Sample{"hello", "happy"}
	b.Run("serial", func(b *testing.B) {
		for i := 0; i < b.N; i++ {
			if _, err := p.Speech(ctx, sample); err != nil {
				b.Fatal(err)
			}
			if _, err := p.Emotion(ctx, sample); err != nil {
				b.Fatal(err)
			}
		}
	})
	b.Run("parallel", func(b *testing.B) {
		for i := 0; i < b.N; i++ {
			if _, _, err := p.Recognize(ctx, sample); err != nil {
				b.Fatal(err)
			}
		}
	})
}
